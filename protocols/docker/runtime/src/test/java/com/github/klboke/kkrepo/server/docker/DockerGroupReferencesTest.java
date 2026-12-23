package com.github.klboke.kkrepo.server.docker;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.github.klboke.kkrepo.persistence.jdbc.api.DockerRegistryDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.AssetBlobRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.docker.DockerManifestRecord;
import com.github.klboke.kkrepo.protocol.docker.DockerDigest;
import com.github.klboke.kkrepo.protocol.docker.DockerManifestDescriptor;
import com.github.klboke.kkrepo.protocol.docker.DockerManifestMetadata;
import com.github.klboke.kkrepo.server.runtime.RepositoryPathPolicy;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import java.io.ByteArrayInputStream;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;

class DockerGroupReferencesTest {
  private final RepositoryRuntime group = mock(RepositoryRuntime.class);
  private final RepositoryRuntime writer = mock(RepositoryRuntime.class);
  private final RepositoryRuntime proxy = mock(RepositoryRuntime.class);
  private final RepositoryPathPolicy routing = mock(RepositoryPathPolicy.class);
  private final DockerRegistryDao registry = mock(DockerRegistryDao.class);
  private final DockerManifestStore manifests = mock(DockerManifestStore.class);
  private final DockerBlobStore blobs = mock(DockerBlobStore.class);
  private final DockerGroupReferences references = new DockerGroupReferences(routing, registry, manifests, blobs);
  private final DockerDigest layer = DockerDigest.sha256(new byte[]{1});
  private final String blobPath = "/v2/team/app/blobs/" + layer.value();

  DockerGroupReferencesTest() {
    when(group.isGroup()).thenReturn(true);
    when(group.online()).thenReturn(true);
    when(group.members()).thenReturn(List.of(writer, proxy));
    when(writer.id()).thenReturn(1L);
    when(writer.online()).thenReturn(true);
    when(proxy.id()).thenReturn(2L);
    when(proxy.online()).thenReturn(true);
    when(routing.forInternalRead(eq(group), any())).thenReturn(group);
  }

  @Test
  void filteredMembersCannotSupplyMissingContentOrCrossImageMounts() {
    when(routing.forInternalRead(group, blobPath)).thenReturn(writer);
    references.importMissing(group, writer, "team/app", metadata("LAYER", layer), "ci", "remote");
    assertNull(references.mountSource(group, "team/app", layer));
    verify(manifests, never()).referencesBlob(proxy, "team/app", layer);
    verifyNoInteractions(blobs);
  }

  @Test
  void mountRequiresAnImageReferenceAndChecksTheSourceReadPolicy() {
    when(manifests.referencesBlob(proxy, "team/app", layer)).thenReturn(true);
    when(blobs.findBlob(proxy, layer)).thenReturn(Optional.of(mock(DockerBlobStore.StoredBlob.class)));
    assertEquals(proxy, references.mountSource(group, "team/app", layer));
    verify(manifests).beforeBlobRead(proxy, "team/app", layer);
    verify(blobs, never()).findBlob(writer, layer);
  }

  @Test
  void indexImportsCachedChildByDigestAndItsDependenciesWithSeparateRoutingChecks() {
    byte[] body = {2};
    DockerDigest child = DockerDigest.sha256(body);
    var record = mock(DockerManifestRecord.class);
    var stored = new DockerManifestStore.StoredManifest(record, null, mock(AssetBlobRecord.class));
    when(registry.findManifestByDigest(2L, "team/app", child.value())).thenReturn(Optional.of(record));
    when(manifests.getManifest(proxy, "team/app", child.value())).thenReturn(stored);
    when(blobs.openBlob(stored.blob())).thenReturn(new ByteArrayInputStream(body));
    var source = mock(DockerBlobStore.StoredBlob.class);
    when(blobs.findBlob(proxy, layer)).thenReturn(Optional.of(source));
    when(manifests.putManifest(eq(writer), eq("team/app"), eq(child.value()), eq(body), any(), eq("ci"),
        eq("remote"), eq(true), eq(List.of()), any())).thenAnswer(call -> {
          call.<Consumer<DockerManifestMetadata>>getArgument(9).accept(metadata("LAYER", layer));
          return stored;
        });
    references.importMissing(group, writer, "team/app", metadata("MANIFEST", child), "ci", "remote");
    verify(routing).forInternalRead(group, "/v2/team/app/manifests/" + child.value());
    verify(manifests).beforeRead(stored);
    verify(routing).forInternalRead(group, blobPath);
    verify(manifests).beforeBlobRead(proxy, "team/app", layer);
    verify(blobs).importGroupBlob(writer, source, layer, "team/app", "ci", "remote");
  }

  private static DockerManifestMetadata metadata(String kind, DockerDigest digest) {
    var reference = new DockerManifestDescriptor(kind, digest.value(), null, 1L, Map.of(), Map.of());
    return new DockerManifestMetadata("type", null, null, Map.of(), List.of(reference));
  }
}
