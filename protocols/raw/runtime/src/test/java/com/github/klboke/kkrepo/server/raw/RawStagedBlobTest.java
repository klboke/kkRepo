package com.github.klboke.kkrepo.server.raw;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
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
import com.github.klboke.kkrepo.server.cache.AssetMetadataCache;
import com.github.klboke.kkrepo.server.runtime.BlobStorageRegistry;
import com.github.klboke.kkrepo.server.runtime.RepositoryExceptions;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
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
    AssetBlobRecord blob = stage(runtime(RepositoryType.HOSTED));

    assertEquals("text/plain", blob.contentType());
    assertEquals(4L, blob.size());
    assertEquals("alice", blob.createdBy());
    verify(storage).putFile(anyString(), eq("docs/file.txt"), any(Path.class), anyString());
    verify(assets, never()).tryInsertAsset(any());
    verifyNoInteractions(components, browse);
  }

  @Test
  void bytesThatAreAlreadyStoredAreNotUploadedAgain() {
    when(assets.findReusableBlobBySha256(eq(1L), anyString(), eq(4L)))
        .thenReturn(Optional.of(blob(5L, 1L)));

    assertEquals(5L, stage(runtime(RepositoryType.HOSTED)).id());

    verify(assets, never()).insertBlobOrFindExisting(any());
    verify(storage, never()).putFile(anyString(), anyString(), any(Path.class), anyString());
  }

  @Test
  void aStagedFileThatCannotBeRecordedIsRemovedFromTheObjectStore() {
    doThrow(new IllegalStateException("insert failed"))
        .when(assets).insertBlobOrFindExisting(any());

    assertThrows(IllegalStateException.class, () -> stage(runtime(RepositoryType.HOSTED)));

    verify(storage).delete(any());
  }

  @Test
  void onlyHostedRepositoriesAcceptStagedBytes() {
    assertThrows(RepositoryExceptions.MethodNotAllowed.class,
        () -> stage(runtime(RepositoryType.GROUP)));
    verifyNoInteractions(storage);
  }

  @Test
  void promotionBindsTheStagedBlobWithoutReadingIt() {
    AssetBlobRecord staged = blob(5L, 1L);
    when(assets.findReusableBlobBySha256(eq(1L), anyString(), anyLong()))
        .thenReturn(Optional.of(staged));
    when(assets.tryInsertAsset(any())).thenReturn(OptionalLong.of(11L));

    assertTrue(service.publishStagedBlob(
        runtime(RepositoryType.HOSTED), "demo.txt", staged, "text/plain", false));

    ArgumentCaptor<AssetRecord> asset = ArgumentCaptor.forClass(AssetRecord.class);
    verify(assets).tryInsertAsset(asset.capture());
    assertEquals("demo.txt", asset.getValue().path());
    assertEquals(5L, asset.getValue().assetBlobId());
    verifyNoInteractions(storage);
  }

  @Test
  void promotionRefusesABlobFromAnotherBlobStore() {
    assertThrows(IllegalArgumentException.class, () -> service.publishStagedBlob(
        runtime(RepositoryType.HOSTED), "demo.txt", blob(5L, 2L), "text/plain", false));
    verify(assets, never()).tryInsertAsset(any());
  }

  private AssetBlobRecord stage(RepositoryRuntime runtime) {
    return service.storeStagedBlob(runtime, "docs/file.txt",
        new ByteArrayInputStream("body".getBytes(StandardCharsets.UTF_8)), "text/plain",
        "alice", "127.0.0.1");
  }

  private static RepositoryRuntime runtime(RepositoryType type) {
    return new RepositoryRuntime(
        1L, "raw", RepositoryFormat.RAW, type, "raw", true, 1L,
        "ALLOW", null, null, true, null, 60, 60, true, "ATTACHMENT", List.of());
  }

  private static AssetBlobRecord blob(Long id, long blobStoreId) {
    return new AssetBlobRecord(
        id, blobStoreId, "blob://bucket/staged", null, "staged", null, "sha1", "sha256", "md5",
        4L, "text/plain", "alice", "127.0.0.1", Instant.EPOCH, Instant.EPOCH,
        Map.of("sha512", "f".repeat(128)));
  }
}
