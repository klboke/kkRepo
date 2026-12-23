package com.github.klboke.kkrepo.server.docker;

import com.github.klboke.kkrepo.persistence.jdbc.api.DockerRegistryDao;
import com.github.klboke.kkrepo.protocol.docker.DockerDigest;
import com.github.klboke.kkrepo.protocol.docker.DockerErrorCode;
import com.github.klboke.kkrepo.protocol.docker.DockerManifestMetadata;
import com.github.klboke.kkrepo.protocol.docker.DockerProtocolException;
import com.github.klboke.kkrepo.server.runtime.RepositoryPathPolicy;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.List;
import org.springframework.stereotype.Component;

/** Resolve layers that clients legitimately skipped after a successful group HEAD. */
@Component
public class DockerGroupReferences {
  private static final int MAX_INDEX_DEPTH = 16;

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
      DockerManifestMetadata metadata, String user, String address) {
    importMissing(group, writer, image, metadata, user, address, 0);
  }

  private void importMissing(RepositoryRuntime group, RepositoryRuntime writer, String image,
      DockerManifestMetadata metadata, String user, String address, int depth) {
    if (depth > MAX_INDEX_DEPTH) {
      throw new DockerProtocolException(DockerErrorCode.MANIFEST_INVALID, "Docker index nesting limit exceeded", 400);
    }
    // Only reuse locally available content. A manifest PUT cannot initiate arbitrary upstream downloads.
    for (var descriptor : metadata.references()) {
      if (registry.referencedDigestExists(writer.id(), image, descriptor.digest())) continue;
      DockerDigest digest = DockerDigest.parse(descriptor.digest());
      boolean child = "MANIFEST".equals(descriptor.kind());
      for (var member : sources(group, image, digest, child)) {
        if (member.id() == writer.id()) continue;
        if (child) {
          if (registry.findManifestByDigest(member.id(), image, digest.value()).isEmpty()) continue;
          var stored = manifests.getManifest(member, image, digest.value());
          manifests.beforeRead(stored);
          try (var body = blobs.openBlob(stored.blob())) {
            manifests.putManifest(writer, image, digest.value(), body.readAllBytes(), stored.manifest().mediaType(),
                user, address, true, List.of(),
                nested -> importMissing(group, writer, image, nested, user, address, depth + 1));
          } catch (IOException e) {
            throw new UncheckedIOException(e);
          }
        } else {
          var blob = blobs.findBlob(member, digest);
          if (blob.isEmpty()) continue;
          manifests.beforeBlobRead(member, image, digest);
          blobs.importGroupBlob(writer, blob.get(), digest, image, user, address);
        }
        break;
      }
    }
    // DockerManifestStore checks the full graph again before and inside the publication transaction.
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
