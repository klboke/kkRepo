package com.github.klboke.kkrepo.server.npm;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.klboke.kkrepo.core.BlobStorage;
import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.persistence.jdbc.api.AssetDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.StagingDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.AssetBlobRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.StagingItemRecord;
import com.github.klboke.kkrepo.server.runtime.BlobStorageRegistry;
import com.github.klboke.kkrepo.server.runtime.RepositoryResponse;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import com.github.klboke.kkrepo.server.raw.RawHostedService;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class NpmStagingContentAdapterTest {
  private final RawHostedService hosted = mock(RawHostedService.class);
  private final NpmHostedService npmHosted = mock(NpmHostedService.class);
  private final StagingDao staging = mock(StagingDao.class);
  private final AssetDao assets = mock(AssetDao.class);
  private final BlobStorageRegistry blobStorageRegistry = mock(BlobStorageRegistry.class);
  private final BlobStorage blobStorage = mock(BlobStorage.class);
  private final NpmStagingContentAdapter adapter =
      new NpmStagingContentAdapter(hosted, npmHosted);
  private final NpmStagingContentAdapter fullAdapter = new NpmStagingContentAdapter(
      hosted, npmHosted, staging, assets, blobStorageRegistry, new ObjectMapper());
  private final RepositoryRuntime runtime = new RepositoryRuntime(
      1L, "npm-hosted", RepositoryFormat.NPM, RepositoryType.HOSTED, "npm-hosted", true,
      1L, "ALLOW", null, null, true, null, null, null, null, null, List.of());
  private final String packagePath = "acme-demo";

  @Test
  void normalizesOnlyPackagePublishPaths() {
    assertTrue(adapter.normalizePath("acme-demo").isPresent());
    assertTrue(adapter.normalizePath("acme-demo/-/acme-demo-1.0.0.tgz").isEmpty());
  }

  @Test
  void promotionReplaysTheNormalNpmPublishWriter() {
    when(npmHosted.putPackage(any(), any(), any(), any(), any(), any()))
        .thenReturn(RepositoryResponse.created());
    StagingItemRecord item = item();

    assertEquals("published", adapter.promote(
        runtime, item, () -> new ByteArrayInputStream(new byte[] {1}), "alice", "127.0.0.1")
        .orElseThrow());
    verify(npmHosted).putPackage(
        eq(runtime), any(), any(), any(), eq("alice"), eq("127.0.0.1"));
  }

  @Test
  void stageRetainsThePublishJson() {
    when(hosted.storeStagedBlob(
        eq(runtime), eq(packagePath), any(), eq("application/json"), any(), any(), any()))
        .thenReturn(blob());
    NpmStagingContentAdapter.StagedUpload upload = adapter.stage(
        runtime, packagePath, new ByteArrayInputStream(new byte[] {1}), "application/json",
        "alice", "127.0.0.1");
    assertEquals(packagePath, upload.logicalPath());
  }

  @Test
  void supportsOnlyNpm() {
    assertTrue(adapter.supports(RepositoryFormat.NPM));
    org.junit.jupiter.api.Assertions.assertFalse(adapter.supports(RepositoryFormat.MAVEN2));
  }

  @Test
  void unparseableAndNonPackagePathsAreNotStagedAssets() {
    assertTrue(adapter.normalizePath("acme-demo/-/acme-demo-1.0.0.tgz").isEmpty());
    assertTrue(adapter.normalizePath("bad%").isEmpty());
    assertTrue(adapter.generatedMetadataPreferred(runtime, "acme-demo"));
    org.junit.jupiter.api.Assertions.assertFalse(
        adapter.generatedMetadataPreferred(runtime, "bad%"));
  }

  @Test
  void stageRejectsNonPublishPaths() {
    org.junit.jupiter.api.Assertions.assertThrows(NpmExceptions.MethodNotAllowed.class,
        () -> adapter.stage(runtime, "acme-demo/-/acme-demo-1.0.0.tgz",
            new ByteArrayInputStream(new byte[] {1}), "application/json", "alice", "127.0.0.1"));
  }

  @Test
  void generatedMetadataNeedsTheFullCollaboratorSet() {
    assertTrue(adapter.generatedMetadata(
        runtime, 1L, "acme-demo", false, "http://localhost/").isEmpty());
    assertTrue(adapter.generatedMetadata(
        runtime, 1L, "acme-demo", false, " ").isEmpty());
  }

  @Test
  void deleteDispatchesByPathKind() {
    when(npmHosted.deletePackage(any(), any(), any()))
        .thenReturn(RepositoryResponse.noBody(200));
    when(npmHosted.deleteTarball(any(), any(), any(), any()))
        .thenReturn(RepositoryResponse.noBody(404));

    assertTrue(adapter.delete(runtime, "acme-demo"));
    org.junit.jupiter.api.Assertions.assertFalse(
        adapter.delete(runtime, "acme-demo/-/acme-demo-1.0.0.tgz"));
  }

  @Test
  void promoteRejectsNonPackageItems() {
    StagingItemRecord tarball = new StagingItemRecord(
        1L, 1L, 1L, RepositoryFormat.NPM, "acme-demo/-/acme-demo-1.0.0.tgz", new byte[32],
        "ADD", "STAGED", 1L, 1L, "application/octet-stream", 1L, "2".repeat(64),
        "3".repeat(32), "1".repeat(40), null, null, null, Map.of(), Instant.now(), Instant.now());

    org.junit.jupiter.api.Assertions.assertThrows(NpmExceptions.MethodNotAllowed.class,
        () -> adapter.promote(runtime, tarball, () -> new ByteArrayInputStream(new byte[] {1}),
            "alice", "127.0.0.1"));
  }

  @Test
  void generatedMetadataStopsForUnstagedDeletedOrBloblessItems() {
    assertTrue(fullAdapter.generatedMetadata(
        runtime, 1L, "acme-demo/-/acme-demo-1.0.0.tgz", false, "http://localhost/").isEmpty());
    when(staging.findItem(anyLong(), anyLong(), any(byte[].class)))
        .thenReturn(Optional.empty());
    assertTrue(fullAdapter.generatedMetadata(
        runtime, 1L, "acme-demo", false, "http://localhost/").isEmpty());
    when(staging.findItem(anyLong(), anyLong(), any(byte[].class)))
        .thenReturn(Optional.of(item(StagingDao.ITEM_DELETE, 7L)));
    assertTrue(fullAdapter.generatedMetadata(
        runtime, 1L, "acme-demo", false, "http://localhost/").isEmpty());
    when(staging.findItem(anyLong(), anyLong(), any(byte[].class)))
        .thenReturn(Optional.of(item("ADD", null)));
    assertTrue(fullAdapter.generatedMetadata(
        runtime, 1L, "acme-demo", false, "http://localhost/").isEmpty());
  }

  @Test
  void generatedMetadataStopsWhenTheStagedBlobIsGone() {
    when(staging.findItem(anyLong(), anyLong(), any(byte[].class)))
        .thenReturn(Optional.of(item("ADD", 7L)));
    when(assets.findBlobById(7L)).thenReturn(Optional.empty());

    assertTrue(fullAdapter.generatedMetadata(
        runtime, 1L, "acme-demo", false, "http://localhost/").isEmpty());
  }

  @Test
  void generatedMetadataMergesTheLivePackument() throws IOException {
    when(staging.findItem(anyLong(), anyLong(), any(byte[].class)))
        .thenReturn(Optional.of(item("ADD", 7L)));
    when(assets.findBlobById(7L)).thenReturn(Optional.of(blob()));
    when(blobStorageRegistry.forBlobStoreId(1L)).thenReturn(blobStorage);
    when(blobStorage.get(any())).thenReturn(Optional.of(stream("{\"name\":\"acme-demo\"}")));
    when(npmHosted.get(eq(runtime), any(), eq("http://localhost/"), eq(false)))
        .thenReturn(RepositoryResponse.ok(
            stream("{\"name\":\"acme-demo\",\"dist-tags\":{\"latest\":\"1.0.0\"}}"),
            48, "application/json", null, Instant.now()));

    RepositoryResponse response = fullAdapter.generatedMetadata(
        runtime, 1L, "acme-demo", false, "http://localhost/").orElseThrow();

    String json = new String(response.body().readAllBytes(), StandardCharsets.UTF_8);
    assertTrue(json.contains("dist-tags"));
  }

  @Test
  void generatedMetadataFallsBackToTheStagedDocumentWhenTheLivePackageIsMissing() throws IOException {
    when(staging.findItem(anyLong(), anyLong(), any(byte[].class)))
        .thenReturn(Optional.of(item("ADD", 7L)));
    when(assets.findBlobById(7L)).thenReturn(Optional.of(blob()));
    when(blobStorageRegistry.forBlobStoreId(1L)).thenReturn(blobStorage);
    when(blobStorage.get(any())).thenReturn(Optional.of(stream("{\"name\":\"acme-demo\"}")));
    when(npmHosted.get(eq(runtime), any(), eq("http://localhost/"), eq(false)))
        .thenThrow(new NpmExceptions.NpmNotFoundException("missing"));

    RepositoryResponse response = fullAdapter.generatedMetadata(
        runtime, 1L, "acme-demo", false, "http://localhost/").orElseThrow();

    String json = new String(response.body().readAllBytes(), StandardCharsets.UTF_8);
    assertTrue(json.contains("acme-demo"));
  }

  @Test
  void generatedMetadataServesHeadWithoutABody() {
    when(staging.findItem(anyLong(), anyLong(), any(byte[].class)))
        .thenReturn(Optional.of(item("ADD", 7L)));
    when(assets.findBlobById(7L)).thenReturn(Optional.of(blob()));
    when(blobStorageRegistry.forBlobStoreId(1L)).thenReturn(blobStorage);
    when(blobStorage.get(any())).thenReturn(Optional.of(stream("{\"name\":\"acme-demo\"}")));
    when(npmHosted.get(eq(runtime), any(), eq("http://localhost/"), eq(false)))
        .thenThrow(new NpmExceptions.NpmNotFoundException("missing"));

    RepositoryResponse head = fullAdapter.generatedMetadata(
        runtime, 1L, "acme-demo", true, "http://localhost/").orElseThrow();

    assertEquals(200, head.status());
    assertNull(head.body());
  }

  @Test
  void generatedMetadataPropagatesInvalidLiveJson() {
    when(staging.findItem(anyLong(), anyLong(), any(byte[].class)))
        .thenReturn(Optional.of(item("ADD", 7L)));
    when(assets.findBlobById(7L)).thenReturn(Optional.of(blob()));
    when(blobStorageRegistry.forBlobStoreId(1L)).thenReturn(blobStorage);
    when(blobStorage.get(any())).thenReturn(Optional.of(stream("{\"name\":\"acme-demo\"}")));
    when(npmHosted.get(eq(runtime), any(), eq("http://localhost/"), eq(false)))
        .thenReturn(RepositoryResponse.ok(
            stream("not-json"), 8, "application/json", null, Instant.now()));

    assertThrows(UncheckedIOException.class, () -> fullAdapter.generatedMetadata(
        runtime, 1L, "acme-demo", false, "http://localhost/"));
  }

  @Test
  void generatedMetadataPropagatesBlobReadFailures() {
    when(staging.findItem(anyLong(), anyLong(), any(byte[].class)))
        .thenReturn(Optional.of(item("ADD", 7L)));
    when(assets.findBlobById(7L)).thenReturn(Optional.of(blob()));
    when(blobStorageRegistry.forBlobStoreId(1L)).thenReturn(blobStorage);
    when(blobStorage.get(any())).thenReturn(Optional.of(new InputStream() {
      @Override
      public int read() throws IOException {
        throw new IOException("broken blob");
      }
    }));

    assertThrows(UncheckedIOException.class, () -> fullAdapter.generatedMetadata(
        runtime, 1L, "acme-demo", false, "http://localhost/"));
  }

  @Test
  void deleteHandlesEveryPathKind() {
    when(npmHosted.deletePackage(any(), any(), any()))
        .thenReturn(RepositoryResponse.noBody(404));
    when(npmHosted.deleteTarball(any(), any(), any(), any()))
        .thenReturn(RepositoryResponse.noBody(200));

    assertFalse(adapter.delete(runtime, "acme-demo"));
    assertTrue(adapter.delete(runtime, "acme-demo/-/acme-demo-1.0.0.tgz"));
    assertFalse(adapter.delete(runtime, "-/package/acme-demo/dist-tags/latest"));
    assertFalse(adapter.delete(runtime, "-/ping"));
  }

  @Test
  void promotePropagatesBlobCloseFailures() {
    StagingItemRecord item = item();
    InputStream failing = new ByteArrayInputStream(new byte[] {1}) {
      @Override
      public void close() throws IOException {
        throw new IOException("close failed");
      }
    };

    assertThrows(UncheckedIOException.class, () -> adapter.promote(
        runtime, item, () -> failing, "alice", "127.0.0.1"));
  }

  private StagingItemRecord item(String action, Long assetBlobId) {
    return new StagingItemRecord(
        1L, 1L, 1L, RepositoryFormat.NPM, packagePath, new byte[32], action, "STAGED",
        1L, assetBlobId, "application/json", 1L, "2".repeat(64), "3".repeat(32), "1".repeat(40),
        packagePath, null, null, Map.of(), Instant.now(), Instant.now());
  }

  private static InputStream stream(String value) {
    return new ByteArrayInputStream(value.getBytes(StandardCharsets.UTF_8));
  }

  private StagingItemRecord item() {
    return new StagingItemRecord(
        1L, 1L, 1L, RepositoryFormat.NPM, packagePath, new byte[32], "ADD", "STAGED",
        1L, 1L, "application/json", 1L, "2".repeat(64), "3".repeat(32), "1".repeat(40),
        packagePath, null, null, Map.of(), Instant.now(), Instant.now());
  }

  private static AssetBlobRecord blob() {
    Instant now = Instant.now();
    return new AssetBlobRecord(
        1L, 1L, "blob", new byte[32], "objects/blob", new byte[32], "1".repeat(40),
        "2".repeat(64), "3".repeat(32), 1L, "application/json", "alice", "127.0.0.1",
        now, now, Map.of());
  }
}
