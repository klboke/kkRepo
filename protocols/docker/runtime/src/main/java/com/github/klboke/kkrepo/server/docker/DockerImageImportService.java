package com.github.klboke.kkrepo.server.docker;

import com.github.klboke.kkrepo.auth.AccessDecisionService;
import com.github.klboke.kkrepo.auth.PermissionAction;
import com.github.klboke.kkrepo.auth.RepositoryPermission;
import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.persistence.jdbc.api.DockerRegistryDao;
import com.github.klboke.kkrepo.protocol.docker.DockerConstants;
import com.github.klboke.kkrepo.protocol.docker.DockerDigest;
import com.github.klboke.kkrepo.protocol.docker.DockerManifestDescriptor;
import com.github.klboke.kkrepo.protocol.docker.DockerManifestMetadata;
import com.github.klboke.kkrepo.protocol.docker.DockerPathParser;
import com.github.klboke.kkrepo.protocol.docker.DockerProtocolException;
import com.github.klboke.kkrepo.server.runtime.RepositoryPathPolicy;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntimeRegistry;
import com.github.klboke.kkrepo.server.security.AuthenticatedSubject;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

/** One synchronous proxy-to-hosted copy. All durable state belongs to the two repositories. */
@Service
public class DockerImageImportService {
  static final int MAX_MANIFEST_BYTES = 8 * 1024 * 1024;
  private static final int MAX_DEPTH = 8;
  private static final int MAX_OBJECTS = 4096;

  private final RepositoryRuntimeRegistry registry;
  private final AccessDecisionService access;
  private final RepositoryPathPolicy routing;
  private final DockerProxyService proxy;
  private final DockerManifestParser parser;
  private final DockerRegistryDao dao;
  private final DockerBlobStore blobs;
  private final DockerManifestStore manifests;
  private final DockerTransferLimiter transfers;

  public DockerImageImportService(
      RepositoryRuntimeRegistry registry, AccessDecisionService access, RepositoryPathPolicy routing,
      DockerProxyService proxy, DockerManifestParser parser, DockerRegistryDao dao,
      DockerBlobStore blobs, DockerManifestStore manifests, DockerTransferLimiter transfers) {
    this.registry = registry;
    this.access = access;
    this.routing = routing;
    this.proxy = proxy;
    this.parser = parser;
    this.dao = dao;
    this.blobs = blobs;
    this.manifests = manifests;
    this.transfers = transfers;
  }

  public record Selection(String sourceRepository, String targetRepository, String image, String tag,
      String targetImage, String digest) {}
  public record Result(String digest, String status) {}
  private record Manifest(byte[] body, DockerManifestMetadata metadata, String digest) {}

  Result run(Selection input, AuthenticatedSubject subject, String address, boolean apply) {
    String image = input.image();
    String target = input.targetImage() == null || input.targetImage().isBlank() ? image : input.targetImage();
    validateImage(image);
    validateImage(target);
    if (input.tag() == null || !input.tag().matches("[A-Za-z0-9_][A-Za-z0-9_.-]{0,127}")
        || (apply && !sha256(input.digest()))) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid tag or preview digest");
    }
    RepositoryRuntime source = repository(input.sourceRepository(), RepositoryType.PROXY);
    RepositoryRuntime writer = repository(input.targetRepository(), RepositoryType.HOSTED);
    var permissions = List.of(
        new RepositoryPermission(source.name(), RepositoryFormat.DOCKER, image, PermissionAction.READ),
        new RepositoryPermission(writer.name(), RepositoryFormat.DOCKER, target, PermissionAction.READ),
        new RepositoryPermission(writer.name(), RepositoryFormat.DOCKER, target, PermissionAction.ADD),
        new RepositoryPermission(writer.name(), RepositoryFormat.DOCKER, target, PermissionAction.EDIT));
    requireAccess(subject, permissions);
    try (var download = transfers.tryAcquire(DockerTransferLimiter.TransferKind.DOWNLOAD);
         var upload = apply ? transfers.tryAcquire(DockerTransferLimiter.TransferKind.UPLOAD) : null) {
      if (!download.acquired() || (upload != null && !upload.acquired())) {
        throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "Docker transfer limit reached");
      }
      DockerHostedService.ensureMutationsAllowed(writer, "importing images");
      var copy = new Copy(source, writer, image, target, subject.userId(), address);
      Manifest root = copy.fetch(input.tag());
      if (apply && !root.digest().equals(input.digest())) {
        throw new ResponseStatusException(HttpStatus.CONFLICT, "Source digest changed. Preview again.");
      }
      var current = dao.findManifestByTag(writer.id(), target, input.tag());
      if (current.isPresent()) {
        return new Result(root.digest(), root.digest().equals(current.get().digest()) ? "UNCHANGED" : "CONFLICT");
      }
      if (!apply) return new Result(root.digest(), "READY");
      copy.dependencies(root, 0);
      // Recheck durable grants and the write policy after a potentially long transfer.
      requireAccess(subject, permissions);
      var currentWriter = repository(input.targetRepository(), RepositoryType.HOSTED);
      if (currentWriter.id() != writer.id() || !currentWriter.blobStoreId().equals(writer.blobStoreId())) {
        throw new ResponseStatusException(HttpStatus.CONFLICT, "Target repository changed. Preview again.");
      }
      DockerHostedService.ensureMutationsAllowed(currentWriter, "importing images");
      manifests.importTag(currentWriter, target, input.tag(), root.body(), root.metadata().mediaType(),
          subject.userId(), address);
      return new Result(root.digest(), "IMPORTED");
    } catch (DockerProtocolException e) {
      // Never echo remote registry messages, challenge URLs or credentials to the UI.
      throw new ResponseStatusException(HttpStatus.valueOf(e.status()), e.code().name());
    } catch (IOException | UncheckedIOException e) {
      throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "Docker image transfer failed");
    }
  }

  private RepositoryRuntime repository(String name, RepositoryType type) {
    if (name == null || name.isBlank()) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Select source and destination repositories");
    }
    return registry.resolve(name).flatMap(repo -> registry.resolveFreshById(repo.id()))
        .filter(r -> r.online() && r.name().equals(name) && r.format() == RepositoryFormat.DOCKER && r.type() == type)
        .orElseThrow(() -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "Select online Docker repositories"));
  }

  private void requireAccess(AuthenticatedSubject subject, List<RepositoryPermission> permissions) {
    var decisions = access.decideAllFresh(subject.permissionSubject(), permissions);
    if (!permissions.stream().allMatch(p -> decisions.containsKey(p) && decisions.get(p).allowed())) {
      throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Docker image import is not permitted");
    }
  }

  private static void validateImage(String image) {
    if (image == null || image.length() > 255
        || !image.matches("[a-z0-9]+(?:(?:[./]|__?|-+)[a-z0-9]+)*")) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid Docker image path");
    }
    DockerPathParser.validateImageName(image);
  }

  private static boolean sha256(String digest) {
    return digest != null && digest.matches("sha256:[a-f0-9]{64}");
  }

  private static void check(boolean valid) {
    if (!valid) throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "Invalid Docker image content");
  }

  private final class Copy {
    private final RepositoryRuntime source;
    private final RepositoryRuntime writer;
    private final String image;
    private final String target;
    private final String user;
    private final String address;
    // Per-request traversal only. A retry on another replica starts from the approved digest.
    private final Map<String, Long> sizes = new HashMap<>();

    Copy(RepositoryRuntime source, RepositoryRuntime writer, String image, String target, String user, String address) {
      this.source = source;
      this.writer = writer;
      this.image = image;
      this.target = target;
      this.user = user;
      this.address = address;
    }

    Manifest fetch(String reference) throws IOException {
      var visible = routing.forInternalRead(source, "/v2/" + image + "/manifests/" + reference);
      var response = proxy.getImportManifest(visible, image, reference);
      check(response.status() == 200 && response.hasBody());
      try (var stream = response.body()) {
        byte[] bytes = stream.readNBytes(MAX_MANIFEST_BYTES + 1);
        check(bytes.length > 0 && bytes.length <= MAX_MANIFEST_BYTES);
        String digest = DockerDigest.sha256(bytes).value();
        check(digest.equals(response.headers().get(DockerConstants.CONTENT_DIGEST_HEADER)));
        var metadata = parser.parseImage(bytes, response.contentType());
        return new Manifest(bytes, metadata, digest);
      }
    }

    void dependencies(Manifest parent, int depth) throws IOException {
      check(depth < MAX_DEPTH);
      for (DockerManifestDescriptor ref : parent.metadata().references()) {
        check(sha256(ref.digest()) && ref.size() != null && ref.size() >= 0);
        boolean child = "MANIFEST".equals(ref.kind());
        String key = (child ? "m:" : "b:") + ref.digest();
        Long seen = sizes.putIfAbsent(key, ref.size());
        if (seen != null) {
          check(seen.equals(ref.size()));
          continue;
        }
        check(sizes.size() <= MAX_OBJECTS);
        if (child) {
          Manifest nested = fetch(ref.digest());
          check(nested.digest().equals(ref.digest()) && nested.body().length == ref.size());
          dependencies(nested, depth + 1);
          if (dao.findManifestByDigest(writer.id(), target, ref.digest()).isEmpty()) {
            manifests.putManifest(writer, target, ref.digest(), nested.body(),
                nested.metadata().mediaType(), user, address, true);
          }
        } else {
          var visible = routing.forInternalRead(source, "/v2/" + image + "/blobs/" + ref.digest());
          var digest = DockerDigest.parse(ref.digest());
          var response = proxy.getBlob(visible, image, digest, false);
          check(response.status() == 200 && response.hasBody());
          try (var stream = response.body()) {
            check(response.contentLength() < 0 || response.contentLength() == ref.size());
            blobs.putVerifiedBlob(writer, digest, stream, ref.size(), response.contentType(), user, address);
          }
        }
      }
    }
  }
}
