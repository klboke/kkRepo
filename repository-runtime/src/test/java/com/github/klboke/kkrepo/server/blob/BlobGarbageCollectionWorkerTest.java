package com.github.klboke.kkrepo.server.blob;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.github.klboke.kkrepo.core.BlobReference;
import com.github.klboke.kkrepo.core.BlobStorage;
import com.github.klboke.kkrepo.persistence.jdbc.api.AssetDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.AssetDao.BlobReconcileWindow;
import com.github.klboke.kkrepo.persistence.jdbc.api.BlobReferenceDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.MaintenanceCursorDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.AssetBlobRecord;
import com.github.klboke.kkrepo.server.runtime.BlobStorageRegistry;
import com.github.klboke.kkrepo.server.runtime.metrics.KkRepoMetrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;

class BlobGarbageCollectionWorkerTest {

  @Test
  void disabledWorkerDoesNotTouchSharedState() {
    AssetDao assetDao = mock(AssetDao.class);
    BlobReferenceDao blobReferences = mock(BlobReferenceDao.class);
    MaintenanceCursorDao cursorDao = mock(MaintenanceCursorDao.class);
    BlobStorageRegistry storageRegistry = mock(BlobStorageRegistry.class);

    worker(
        assetDao, blobReferences, cursorDao, storageRegistry, false, new SimpleMeterRegistry())
        .drain();

    verifyNoInteractions(assetDao, blobReferences, cursorDao, storageRegistry);
  }

  @Test
  void lockedReconcileCursorSkipsScanAndRecordsLockOutcome() {
    AssetDao assetDao = mock(AssetDao.class);
    BlobReferenceDao blobReferences = mock(BlobReferenceDao.class);
    MaintenanceCursorDao cursorDao = mock(MaintenanceCursorDao.class);
    BlobStorageRegistry storageRegistry = mock(BlobStorageRegistry.class);
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    when(cursorDao.tryLockLastSeenId(MaintenanceCursorDao.BLOB_UNREFERENCED_RECONCILE))
        .thenReturn(OptionalLong.empty());
    when(assetDao.claimDeletedBlobsForGc(anyInt(), any(), any())).thenReturn(List.of());

    worker(assetDao, blobReferences, cursorDao, storageRegistry, true, registry).drain();

    verify(assetDao, never()).markUnreferencedBlobsDeletedAfter(anyLong(), anyInt(), anyInt(), any());
    assertNotNull(registry.find("kkrepo_worker_items_total")
        .tags("worker", "blob_gc", "kind", "reconcile", "outcome", "locked")
        .counter());
  }

  @Test
  void reconcileAdvancesCursorAndCollectsUnreferencedBlob() {
    AssetDao assetDao = mock(AssetDao.class);
    BlobReferenceDao blobReferences = mock(BlobReferenceDao.class);
    MaintenanceCursorDao cursorDao = mock(MaintenanceCursorDao.class);
    BlobStorageRegistry storageRegistry = mock(BlobStorageRegistry.class);
    BlobStorage storage = mock(BlobStorage.class);
    AssetBlobRecord blob = blob(11L);
    when(cursorDao.tryLockLastSeenId(MaintenanceCursorDao.BLOB_UNREFERENCED_RECONCILE))
        .thenReturn(OptionalLong.of(7L));
    when(assetDao.markUnreferencedBlobsDeletedAfter(7L, 32, 16, "unreferenced blob reconcile"))
        .thenReturn(new BlobReconcileWindow(1, 4, 12L, false));
    when(assetDao.claimDeletedBlobsForGc(eq(8), any(), any())).thenReturn(List.of(blob));
    when(assetDao.lockDeletedBlobById(11L)).thenReturn(Optional.of(blob));
    when(assetDao.hasLiveBlobForObjectKeyHash(3L, blob.objectKeyHash())).thenReturn(false);
    when(storageRegistry.forBlobStoreId(3L)).thenReturn(storage);
    SimpleMeterRegistry registry = new SimpleMeterRegistry();

    worker(assetDao, blobReferences, cursorDao, storageRegistry, true, registry).drain();

    verify(cursorDao).updateLastSeenId(MaintenanceCursorDao.BLOB_UNREFERENCED_RECONCILE, 12L);
    verify(storage).delete(argThat(reference ->
        "bucket".equals(reference.bucket())
            && blob.objectKey().equals(reference.objectKey())
            && blob.sha256().equals(reference.sha256())
            && blob.size() == reference.size()));
    verify(assetDao).hardDeleteBlobByIdIfDeleted(11L);
    assertEquals(42.0, registry.get("kkrepo_blob_gc_deleted_bytes_total").counter().count());
  }

  @Test
  void liveReferenceKeepsPhysicalObjectButRemovesDeletedBlobRow() {
    AssetDao assetDao = mock(AssetDao.class);
    BlobReferenceDao blobReferences = mock(BlobReferenceDao.class);
    MaintenanceCursorDao cursorDao = mock(MaintenanceCursorDao.class);
    BlobStorageRegistry storageRegistry = mock(BlobStorageRegistry.class);
    BlobStorage storage = mock(BlobStorage.class);
    AssetBlobRecord blob = blob(12L);
    stubLockedReconcile(cursorDao);
    when(assetDao.claimDeletedBlobsForGc(anyInt(), any(), any())).thenReturn(List.of(blob));
    when(assetDao.lockDeletedBlobById(12L)).thenReturn(Optional.of(blob));
    when(assetDao.hasLiveBlobForObjectKeyHash(3L, blob.objectKeyHash())).thenReturn(true);
    when(storageRegistry.forBlobStoreId(3L)).thenReturn(storage);

    worker(
        assetDao, blobReferences, cursorDao, storageRegistry, true, new SimpleMeterRegistry())
        .drain();

    verify(storage, never()).delete(any());
    verify(assetDao).hardDeleteBlobByIdIfDeleted(12L);
  }

  @Test
  void retainedBlobIsRecheckedUnderTheGcRowLockBeforeObjectDeletion() {
    AssetDao assetDao = mock(AssetDao.class);
    BlobReferenceDao blobReferences = mock(BlobReferenceDao.class);
    MaintenanceCursorDao cursorDao = mock(MaintenanceCursorDao.class);
    BlobStorageRegistry storageRegistry = mock(BlobStorageRegistry.class);
    BlobStorage storage = mock(BlobStorage.class);
    AssetBlobRecord blob = blob(14L);
    stubLockedReconcile(cursorDao);
    when(assetDao.claimDeletedBlobsForGc(anyInt(), any(), any())).thenReturn(List.of(blob));
    when(assetDao.lockDeletedBlobById(14L)).thenReturn(Optional.of(blob));
    when(blobReferences.isReferenced(14L)).thenReturn(true);
    when(storageRegistry.forBlobStoreId(3L)).thenReturn(storage);

    worker(
        assetDao, blobReferences, cursorDao, storageRegistry, true, new SimpleMeterRegistry())
        .drain();

    verify(storage, never()).delete(any());
    verify(assetDao).releaseBlobGcClaim(14L);
    verify(assetDao, never()).hardDeleteBlobByIdIfDeleted(14L);
    verify(assetDao, never()).hasLiveBlobForObjectKeyHash(anyLong(), any());
  }

  @Test
  void storageFailureReleasesClaimForRetry() {
    AssetDao assetDao = mock(AssetDao.class);
    BlobReferenceDao blobReferences = mock(BlobReferenceDao.class);
    MaintenanceCursorDao cursorDao = mock(MaintenanceCursorDao.class);
    BlobStorageRegistry storageRegistry = mock(BlobStorageRegistry.class);
    BlobStorage storage = mock(BlobStorage.class);
    AssetBlobRecord blob = blob(13L);
    stubLockedReconcile(cursorDao);
    when(assetDao.claimDeletedBlobsForGc(anyInt(), any(), any())).thenReturn(List.of(blob));
    when(assetDao.lockDeletedBlobById(13L)).thenReturn(Optional.of(blob));
    when(assetDao.hasLiveBlobForObjectKeyHash(3L, blob.objectKeyHash())).thenReturn(false);
    when(storageRegistry.forBlobStoreId(3L)).thenReturn(storage);
    doThrow(new IllegalStateException("storage unavailable")).when(storage).delete(any());

    worker(
        assetDao, blobReferences, cursorDao, storageRegistry, true, new SimpleMeterRegistry())
        .drain();

    verify(assetDao).releaseBlobGcClaim(13L);
    verify(assetDao, never()).hardDeleteBlobByIdIfDeleted(13L);
  }

  @Test
  void resolvesStorageFromLockedRowAfterStoreChange() {
    AssetDao assetDao = mock(AssetDao.class);
    BlobReferenceDao blobReferences = mock(BlobReferenceDao.class);
    MaintenanceCursorDao cursorDao = mock(MaintenanceCursorDao.class);
    BlobStorageRegistry storageRegistry = mock(BlobStorageRegistry.class);
    BlobStorage lockedStorage = mock(BlobStorage.class);
    AssetBlobRecord candidate = blob(15L);
    AssetBlobRecord locked = new AssetBlobRecord(
        15L, 9L, "blob://bucket-new/key-new", candidate.blobRefHash(),
        "key-new", new byte[] {9, 9}, candidate.sha1(), candidate.sha256(), candidate.md5(),
        candidate.size(), candidate.contentType(), candidate.createdBy(), candidate.createdByIp(),
        candidate.blobCreatedAt(), candidate.blobUpdatedAt(), candidate.attributes());
    stubLockedReconcile(cursorDao);
    when(assetDao.claimDeletedBlobsForGc(anyInt(), any(), any())).thenReturn(List.of(candidate));
    when(assetDao.lockDeletedBlobById(15L)).thenReturn(Optional.of(locked));
    when(assetDao.hasLiveBlobForObjectKeyHash(9L, locked.objectKeyHash())).thenReturn(false);
    when(storageRegistry.forBlobStoreId(9L)).thenReturn(lockedStorage);

    worker(
        assetDao, blobReferences, cursorDao, storageRegistry, true, new SimpleMeterRegistry())
        .drain();

    verify(storageRegistry).forBlobStoreId(9L);
    verify(storageRegistry, never()).forBlobStoreId(3L);
    verify(lockedStorage).delete(new BlobReference("bucket-new", "key-new", locked.sha256(), locked.size()));
    verify(assetDao).hardDeleteBlobByIdIfDeleted(15L);
  }

  @Test
  void skipsStorageLookupWhenRowDisappearsOrObjectIsStillLive() {
    AssetDao assetDao = mock(AssetDao.class);
    BlobReferenceDao blobReferences = mock(BlobReferenceDao.class);
    MaintenanceCursorDao cursorDao = mock(MaintenanceCursorDao.class);
    BlobStorageRegistry storageRegistry = mock(BlobStorageRegistry.class);
    AssetBlobRecord missing = blob(16L);
    AssetBlobRecord shared = blob(17L);
    stubLockedReconcile(cursorDao);
    when(assetDao.claimDeletedBlobsForGc(anyInt(), any(), any())).thenReturn(List.of(missing, shared));
    when(assetDao.lockDeletedBlobById(16L)).thenReturn(Optional.empty());
    when(assetDao.lockDeletedBlobById(17L)).thenReturn(Optional.of(shared));
    when(assetDao.hasLiveBlobForObjectKeyHash(3L, shared.objectKeyHash())).thenReturn(true);

    worker(
        assetDao, blobReferences, cursorDao, storageRegistry, true, new SimpleMeterRegistry())
        .drain();

    verify(storageRegistry, never()).forBlobStoreId(anyLong());
    verify(assetDao, never()).hardDeleteBlobByIdIfDeleted(16L);
    verify(assetDao).hardDeleteBlobByIdIfDeleted(17L);
  }

  private static void stubLockedReconcile(MaintenanceCursorDao cursorDao) {
    when(cursorDao.tryLockLastSeenId(MaintenanceCursorDao.BLOB_UNREFERENCED_RECONCILE))
        .thenReturn(OptionalLong.empty());
  }

  private static BlobGarbageCollectionWorker worker(
      AssetDao assetDao,
      BlobReferenceDao blobReferences,
      MaintenanceCursorDao cursorDao,
      BlobStorageRegistry storageRegistry,
      boolean enabled,
      SimpleMeterRegistry registry) {
    return new BlobGarbageCollectionWorker(
        assetDao,
        blobReferences,
        cursorDao,
        storageRegistry,
        new RecordingTransactionManager(),
        enabled,
        8,
        32,
        16,
        0,
        60,
        new KkRepoMetrics(registry));
  }

  private static AssetBlobRecord blob(long id) {
    Instant now = Instant.now();
    return new AssetBlobRecord(
        id,
        3L,
        "blob://bucket/raw/demo.bin",
        new byte[] {1},
        "raw/demo.bin",
        new byte[] {2},
        "sha1",
        "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
        "md5",
        42L,
        "application/octet-stream",
        "alice",
        "127.0.0.1",
        now.minusSeconds(120),
        now.minusSeconds(60),
        Map.of());
  }

  private static final class RecordingTransactionManager implements PlatformTransactionManager {
    @Override
    public TransactionStatus getTransaction(TransactionDefinition definition) throws TransactionException {
      return new SimpleTransactionStatus();
    }

    @Override
    public void commit(TransactionStatus status) throws TransactionException {
    }

    @Override
    public void rollback(TransactionStatus status) throws TransactionException {
    }
  }
}
