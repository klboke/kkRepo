package com.github.klboke.kkrepo.server.docker;

import com.github.klboke.kkrepo.persistence.jdbc.api.DockerRegistryDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.AssetBlobRecord;
import com.github.klboke.kkrepo.protocol.docker.DockerDigest;
import com.github.klboke.kkrepo.protocol.docker.DockerErrorCode;
import com.github.klboke.kkrepo.protocol.docker.DockerManifestDescriptor;
import com.github.klboke.kkrepo.protocol.docker.DockerProtocolException;
import com.github.klboke.kkrepo.server.runtime.RepositoryPathPolicy;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;

/** Resolve layers that clients legitimately skipped after a successful group HEAD. */
@Component
public class DockerGroupReferences {
  private static final int MAX_INDEX_DEPTH = 16;
  private static final int LAYER_BATCH_SIZE = 32;

  private final RepositoryPathPolicy routing;
  private final DockerRegistryDao registry;
  private final DockerManifestStore manifests;
  private final DockerBlobStore blobs;

  public DockerGroupReferences(RepositoryPathPolicy routing, DockerRegistryDao registry,
      DockerManifestStore manifests, DockerBlobStore blobs) {
    this.routing = routing;
    this.registry = registry;
    this.manifests = manifests;
    this.blobs = blobs;
  }

  RepositoryRuntime mountSource(RepositoryRuntime source, String image, DockerDigest digest) {
    for (var member : sources(source, image, digest, false)) {
      if (manifests.referencesBlob(member, image, digest) && blobs.findBlob(member, digest).isPresent()) {
        manifests.beforeBlobRead(member, image, digest);
        return member;
      }
    }
    return null; // A mount miss starts an ordinary resumable upload.
  }

  void importMissing(RepositoryRuntime group, RepositoryRuntime writer, String image,
      List<DockerManifestDescriptor> missing, String user, String address) {
    importMissing(group, writer, image, missing, user, address, 0);
  }

  private void importMissing(RepositoryRuntime group, RepositoryRuntime writer, String image,
      List<DockerManifestDescriptor> missing, String user, String address, int depth) {
    if (depth > MAX_INDEX_DEPTH) {
      throw new DockerProtocolException(DockerErrorCode.MANIFEST_INVALID, "Docker index nesting limit exceeded", 400);
    }
    // Only reuse locally available content. A manifest PUT cannot initiate arbitrary upstream downloads.
    var layers = missing.stream().filter(d -> !"MANIFEST".equals(d.kind()))
        .map(d -> DockerDigest.parse(d.digest())).distinct().toList();
    for (int start = 0; start < layers.size(); start += LAYER_BATCH_SIZE) {
      importLayers(group, writer, image, layers.subList(start, Math.min(layers.size(), start + LAYER_BATCH_SIZE)),
          user, address);
    }
    var children = missing.stream().filter(d -> "MANIFEST".equals(d.kind()))
        .map(d -> DockerDigest.parse(d.digest())).distinct().toList();
    for (var digest : children) {
      for (var member : sources(group, image, digest, true)) {
        if (member.id() == writer.id() || registry.findManifestByDigest(member.id(), image, digest.value()).isEmpty()) {
          continue;
        }
        var stored = manifests.getManifest(member, image, digest.value());
        manifests.beforeRead(stored);
        try (var body = blobs.openBlob(stored.blob())) {
          manifests.putManifest(writer, image, digest.value(), body.readAllBytes(), stored.manifest().mediaType(),
              user, address, true, List.of(),
              nested -> importMissing(group, writer, image, nested, user, address, depth + 1));
        } catch (IOException e) {
          throw new UncheckedIOException(e);
        }
        break;
      }
    }
    // DockerManifestStore checks the full graph again before and inside the publication transaction.
  }

  private void importLayers(RepositoryRuntime group, RepositoryRuntime writer, String image,
      List<DockerDigest> layers, String user, String address) {
    // Each digest has its own routing rules. Look up only eligible paths, in configured member order.
    Map<Long, List<DockerDigest>> eligible = new HashMap<>();
    for (var digest : layers) {
      for (var member : sources(group, image, digest, false)) {
        if (member.id() != writer.id()) {
          eligible.computeIfAbsent(member.id(), ignored -> new ArrayList<>()).add(digest);
        }
      }
    }
    Map<DockerDigest, AssetBlobRecord> selected = new LinkedHashMap<>();
    for (var member : group.members()) {
      var wanted = eligible.get(member.id());
      if (wanted == null) continue;
      wanted.removeAll(selected.keySet());
      if (wanted.isEmpty()) continue;
      var found = blobs.findGroupBlobs(member, wanted);
      for (var digest : wanted) {
        var blob = found.get(digest);
        if (blob == null) continue;
        manifests.beforeBlobRead(member, image, digest);
        selected.put(digest, blob);
      }
      if (selected.size() == layers.size()) break;
    }
    if (!selected.isEmpty()) blobs.importGroupBlobs(writer, selected, image, user, address);
  }

  private List<RepositoryRuntime> sources(
      RepositoryRuntime source, String image, DockerDigest digest, boolean manifest) {
    if (!source.online()) return List.of();
    String path = "/v2/" + image + (manifest ? "/manifests/" : "/blobs/") + digest.value();
    RepositoryRuntime visible = routing.forInternalRead(source, path);
    return (visible.isGroup() ? visible.members() : List.of(visible)).stream()
        .filter(RepositoryRuntime::online)
        .toList();
  }
}
