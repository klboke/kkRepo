package com.github.klboke.kkrepo.server.docker;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.github.klboke.kkrepo.persistence.jdbc.api.DockerRegistryDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.AssetBlobRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.docker.DockerManifestRecord;
import com.github.klboke.kkrepo.protocol.docker.DockerDigest;
import com.github.klboke.kkrepo.protocol.docker.DockerManifestDescriptor;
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
    references.importMissing(group, writer, "team/app", descriptors("LAYER", layer), "ci", "remote");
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
  void batchesDeduplicatedLayersWithoutSharingRoutingDecisionsAcrossPaths() {
    var other = mock(RepositoryRuntime.class);
    when(other.id()).thenReturn(3L);
    when(other.online()).thenReturn(true);
    when(group.members()).thenReturn(List.of(writer, proxy, other));
    var first = DockerDigest.sha256(new byte[]{2});
    var second = DockerDigest.sha256(new byte[]{3});
    var skipped = DockerDigest.sha256(new byte[]{4});
    var a = mock(AssetBlobRecord.class);
    var b = mock(AssetBlobRecord.class);
    var c = mock(AssetBlobRecord.class);
    when(routing.forInternalRead(group, blobPath)).thenReturn(other);
    when(blobs.findGroupBlobs(proxy, List.of(first, second, skipped))).thenReturn(Map.of(first, a));
    when(blobs.findGroupBlobs(other, List.of(layer, second, skipped))).thenReturn(Map.of(layer, b, second, c));
    var missing = List.of(layer, first, second, skipped, layer).stream()
        .map(d -> descriptors("LAYER", d).getFirst()).toList();
    references.importMissing(group, writer, "team/app", missing, "ci", "local");
    verify(routing).forInternalRead(group, blobPath);
    verify(manifests).beforeBlobRead(proxy, "team/app", first);
    verify(manifests).beforeBlobRead(other, "team/app", layer);
    verify(manifests).beforeBlobRead(other, "team/app", second);
    verify(blobs).importGroupBlobs(writer, Map.of(first, a, layer, b, second, c), "team/app", "ci", "local");
  }

  @Test
  void deniedLayerStopsTheBatchBeforeAnyReferenceIsWritten() {
    var other = DockerDigest.sha256(new byte[]{2});
    var blob = mock(AssetBlobRecord.class);
    when(blobs.findGroupBlobs(proxy, List.of(layer, other))).thenReturn(Map.of(layer, blob, other, blob));
    org.mockito.Mockito.doThrow(new RepositoryPathPolicy.Blocked()).when(manifests)
        .beforeBlobRead(proxy, "team/app", other);
    var missing = List.of(descriptors("LAYER", layer).getFirst(), descriptors("LAYER", other).getFirst());
    assertThrows(RepositoryPathPolicy.Blocked.class,
        () -> references.importMissing(group, writer, "team/app", missing, "ci", "local"));
    verify(blobs, never()).importGroupBlobs(any(), any(), any(), any(), any());
  }

  @Test
  void largeManifestsBoundEachLookupAndPublicationTransaction() {
    var layers = java.util.stream.IntStream.range(0, 65).mapToObj(i -> DockerDigest.sha256(new byte[]{(byte) i}))
        .toList();
    var blob = mock(AssetBlobRecord.class);
    when(blobs.findGroupBlobs(eq(proxy), any())).thenAnswer(call -> {
      var digests = call.<List<DockerDigest>>getArgument(1);
      assertTrue(digests.size() <= 32);
      var found = new java.util.LinkedHashMap<DockerDigest, AssetBlobRecord>();
      digests.forEach(d -> found.put(d, blob));
      return found;
    });
    references.importMissing(group, writer, "team/app",
        layers.stream().map(d -> descriptors("LAYER", d).getFirst()).toList(), "ci", "remote");
    verify(blobs, times(3)).findGroupBlobs(eq(proxy), any());
    verify(blobs, times(3)).importGroupBlobs(eq(writer), any(), eq("team/app"), eq("ci"), eq("remote"));
    verify(manifests, times(65)).beforeBlobRead(eq(proxy), eq("team/app"), any());
  }

  @Test
  void unreadableIndexChildCannotBePublished() throws java.io.IOException {
    var record = mock(DockerManifestRecord.class);
    var stored = new DockerManifestStore.StoredManifest(record, null, mock(AssetBlobRecord.class));
    when(registry.findManifestByDigest(2L, "team/app", layer.value())).thenReturn(Optional.of(record));
    when(manifests.getManifest(proxy, "team/app", layer.value())).thenReturn(stored);
    var broken = mock(java.io.InputStream.class);
    when(broken.readAllBytes()).thenThrow(new java.io.IOException("interrupted"));
    when(blobs.openBlob(stored.blob())).thenReturn(broken);
    assertThrows(java.io.UncheckedIOException.class,
        () -> references.importMissing(group, writer, "team/app", descriptors("MANIFEST", layer), "ci", "remote"));
    verify(broken).close();
    verify(blobs, never()).importGroupBlobs(any(), any(), any(), any(), any());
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
    var source = mock(AssetBlobRecord.class);
    when(blobs.findGroupBlobs(proxy, List.of(layer))).thenReturn(Map.of(layer, source));
    when(manifests.putManifest(eq(writer), eq("team/app"), eq(child.value()), eq(body), any(), eq("ci"),
        eq("remote"), eq(true), eq(List.of()), any())).thenAnswer(call -> {
          call.<Consumer<List<DockerManifestDescriptor>>>getArgument(9).accept(descriptors("LAYER", layer));
          return stored;
        });
    references.importMissing(group, writer, "team/app", descriptors("MANIFEST", child), "ci", "remote");
    verify(routing).forInternalRead(group, "/v2/team/app/manifests/" + child.value());
    verify(manifests).beforeRead(stored);
    verify(routing).forInternalRead(group, blobPath);
    verify(manifests).beforeBlobRead(proxy, "team/app", layer);
    verify(blobs).importGroupBlobs(writer, Map.of(layer, source), "team/app", "ci", "remote");
  }

  private static List<DockerManifestDescriptor> descriptors(String kind, DockerDigest digest) {
    var reference = new DockerManifestDescriptor(kind, digest.value(), null, 1L, Map.of(), Map.of());
    return List.of(reference);
  }
}
