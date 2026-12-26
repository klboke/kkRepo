package com.github.klboke.kkrepo.server.raw;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.github.klboke.kkrepo.core.BlobReference;
import com.github.klboke.kkrepo.core.BlobStorage;
import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.persistence.jdbc.api.AssetDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.BrowseNodeDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.ComponentDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.AssetBlobRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.AssetRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.StagingItemRecord;
import com.github.klboke.kkrepo.server.cache.AssetMetadataCache;
import com.github.klboke.kkrepo.server.runtime.BlobStorageRegistry;
import com.github.klboke.kkrepo.server.runtime.RepositoryExceptions;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import com.github.klboke.kkrepo.staging.StagingBlobSource;
import com.github.klboke.kkrepo.staging.raw.PathReplayStagingAdapter;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;

/** Staged writes, their compensation, and the promotion link seen through the hosted service. */
class RawStagedBlobTest {
  private final AssetDao assets = mock(AssetDao.class);
  private final ComponentDao components = mock(ComponentDao.class);
  private final BrowseNodeDao browse = mock(BrowseNodeDao.class);
  private final BlobStorage storage = mock(BlobStorage.class);
  private final BlobStorageRegistry registry = mock(BlobStorageRegistry.class);
  private final RawHostedService service = new RawHostedService(
      assets, registry,
      new RawAssetWriter(assets, components, browse, mock(AssetMetadataCache.class), null),
      null, null);

  @BeforeEach
  void setUp() {
    when(registry.forBlobStoreId(1L)).thenReturn(storage);
    when(storage.putFile(anyString(), anyString(), any(Path.class), anyString()))
        .thenAnswer(call -> new BlobReference(
            "bucket", call.getArgument(1), call.getArgument(3), 4L));
    when(assets.insertBlobOrFindExisting(any()))
        .thenAnswer(call -> ((AssetBlobRecord) call.getArgument(0)).withId(2L));
  }

  @Test
  void aStagedStreamGetsABlobRowButNoLiveRow() {
    AssetBlobRecord blob = service.storeStagedBlob(
        runtime(RepositoryType.HOSTED), "/docs/file.txt",
        new ByteArrayInputStream("body".getBytes(StandardCharsets.UTF_8)), " ", null,
        "alice", "127.0.0.1");

    assertEquals("application/octet-stream", blob.contentType());
    assertEquals(4L, blob.size());
    assertEquals("alice", blob.createdBy());
    verify(storage).putFile(anyString(), eq("docs/file.txt"), any(Path.class), anyString());
    verify(assets, never()).tryInsertAsset(any());
    verifyNoInteractions(components, browse);
  }

  @Test
  void aSharedBlobKeepsItsAttributesAndGainsTheStagedOnes(@TempDir Path directory)
      throws Exception {
    Path file = Files.writeString(directory.resolve("chart.tgz"), "body");
    when(assets.recoverDeletedBlobBySha256(eq(1L), anyString(), eq(4L)))
        .thenReturn(Optional.of(blob(5L, 1L, Map.of("origin", "live"))));

    AssetBlobRecord blob = service.storeStagedBlobFile(
        runtime(RepositoryType.HOSTED), "chart.tgz", file, "application/gzip",
        Map.of("format", "helm"), "alice", "127.0.0.1");

    assertEquals(5L, blob.id());
    assertEquals("helm", blob.attributes().get("format"));
    assertEquals("live", blob.attributes().get("origin"));
    verify(assets).updateBlobAttributes(5L, blob.attributes());
    verify(assets, never()).insertBlobOrFindExisting(any());
  }

  @Test
  void aStagedFileThatCannotBeRecordedIsRemovedFromTheObjectStore(@TempDir Path directory)
      throws Exception {
    Path file = Files.writeString(directory.resolve("chart.tgz"), "body");
    org.mockito.Mockito.doThrow(new IllegalStateException("insert failed"))
        .when(assets).insertBlobOrFindExisting(any());

    assertThrows(IllegalStateException.class, () -> service.storeStagedBlobFile(
        runtime(RepositoryType.HOSTED), "chart.tgz", file, "application/gzip", null,
        "alice", "127.0.0.1"));

    verify(storage).delete(any());
    assertTrue(Files.exists(file), "the caller owns the inspected file");
    assertThrows(UncheckedIOException.class, () -> service.storeStagedBlobFile(
        runtime(RepositoryType.HOSTED), "chart.tgz", directory.resolve("missing"),
        "application/gzip", null, "alice", "127.0.0.1"));
  }

  @Test
  void onlyHostedRepositoriesAcceptStagedBytes(@TempDir Path directory) {
    RepositoryRuntime group = runtime(RepositoryType.GROUP);
    assertThrows(RepositoryExceptions.MethodNotAllowed.class, () -> service.storeStagedBlob(
        group, "file", new ByteArrayInputStream(new byte[0]), null, null, "alice", null));
    assertThrows(RepositoryExceptions.MethodNotAllowed.class, () -> service.storeStagedBlobFile(
        group, "file", directory, null, null, "alice", null));
    verifyNoInteractions(storage);
  }

  @Test
  void promotionLinksAStagedSideFileWithoutUploadingItAgain() {
    AssetBlobRecord staged = blob(5L, 1L, Map.of("sha512", "f".repeat(128)));
    when(assets.findReusableBlobBySha256(eq(1L), anyString(), anyLong()))
        .thenReturn(Optional.of(staged));
    when(assets.tryInsertAsset(any())).thenReturn(OptionalLong.of(11L));

    assertEquals(201, service.linkInternalBlobUnindexed(
        runtime(RepositoryType.HOSTED), "/demo.sig", staged, "text/plain", "alice", null).status());

    ArgumentCaptor<AssetRecord> asset = ArgumentCaptor.forClass(AssetRecord.class);
    verify(assets).tryInsertAsset(asset.capture());
    assertEquals("demo.sig", asset.getValue().path());
    assertEquals(5L, asset.getValue().assetBlobId());
    assertNull(asset.getValue().componentId());
    verifyNoInteractions(storage, components);
  }

  @Test
  void promotionRefusesABlobFromAnotherBlobStore() {
    RepositoryRuntime runtime = runtime(RepositoryType.HOSTED);
    for (AssetBlobRecord foreign : new AssetBlobRecord[] {
        null, blob(null, 1L, Map.of()), blob(5L, 2L, Map.of())}) {
      assertThrows(IllegalArgumentException.class, () -> service.linkInternalBlobUnindexed(
          runtime, "demo.sig", foreign, "text/plain", "alice", null));
    }
    verify(assets, never()).tryInsertAsset(any());
  }

  @Test
  void pathReplayAdaptersValidateReplayAndDelete() {
    List<String> replayed = new ArrayList<>();
    PathReplayStagingAdapter adapter = new PathReplayStagingAdapter(service) {
      @Override
      public boolean supports(RepositoryFormat format) {
        return format == RepositoryFormat.RAW;
      }

      @Override
      public Optional<String> normalizePath(String rawPath) {
        return rawPath.endsWith(".txt") ? Optional.of(rawPath) : Optional.empty();
      }

      @Override
      protected String replay(RepositoryRuntime runtime, StagingItemRecord item,
          StagingBlobSource source, String actor, String ip) {
        return replay(source, body -> replayed.add(item.logicalPath()));
      }
    };
    RepositoryRuntime runtime = runtime(RepositoryType.HOSTED);

    assertThrows(RepositoryExceptions.BadRequestException.class, () -> adapter.stage(
        runtime, "file.exe", new ByteArrayInputStream(new byte[0]), null, "alice", null));
    verifyNoInteractions(storage);
    assertEquals(Optional.of("published"), adapter.promote(
        runtime, item(), () -> new ByteArrayInputStream(new byte[] {1}), "alice", null));
    assertEquals(List.of("file.txt"), replayed);
    assertThrows(UncheckedIOException.class, () -> adapter.promote(runtime, item(), () -> brokenStream(), "alice", null));

    assertFalse(adapter.delete(runtime, "file.txt"), "nothing is published at that path");
    when(assets.findAssetByPath(1L, "file.txt")).thenReturn(Optional.of(new AssetRecord(
        11L, 1L, null, 5L, RepositoryFormat.RAW, "file.txt", null, "file.txt", "raw",
        "text/plain", 4L, null, Instant.EPOCH, Map.of())));
    when(assets.deleteAssetById(11L)).thenReturn(1);
    assertTrue(adapter.delete(runtime, "file.txt"));
    verify(assets).deleteAssetById(11L);
  }

  private static StagingItemRecord item() {
    return new StagingItemRecord(
        1L, 1L, 1L, RepositoryFormat.RAW, "file.txt", new byte[32], "ADD", "STAGED",
        1L, 5L, "text/plain", 1L, "2".repeat(64), "3".repeat(32), "1".repeat(40),
        "file.txt", null, null, Map.of(), Instant.EPOCH, Instant.EPOCH);
  }

  private static RepositoryRuntime runtime(RepositoryType type) {
    return new RepositoryRuntime(
        1L, "raw", RepositoryFormat.RAW, type, "raw", true, 1L,
        "ALLOW", null, null, true, null, 60, 60, true, "ATTACHMENT", List.of());
  }

  private static AssetBlobRecord blob(Long id, long blobStoreId, Map<String, Object> attributes) {
    return new AssetBlobRecord(
        id, blobStoreId, "blob://bucket/staged", null, "staged", null, "sha1", "sha256", "md5",
        4L, "text/plain", "alice", "127.0.0.1", Instant.EPOCH, Instant.EPOCH, attributes);
  }

  /** A blob whose object-store connection breaks while the replay finishes reading it. */
  private static java.io.InputStream brokenStream() {
    return new ByteArrayInputStream(new byte[] {1}) {
      @Override
      public void close() throws java.io.IOException {
        throw new java.io.IOException("connection reset");
      }
    };
  }
}
