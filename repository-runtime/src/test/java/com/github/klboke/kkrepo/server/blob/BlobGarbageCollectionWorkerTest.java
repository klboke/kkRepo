package com.github.klboke.kkrepo.server.blob;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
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
    AssetBlobRecord blob = blob(12L);
    stubLockedReconcile(cursorDao);
    when(assetDao.claimDeletedBlobsForGc(anyInt(), any(), any())).thenReturn(List.of(blob));
    when(assetDao.lockDeletedBlobById(12L)).thenReturn(Optional.of(blob));
    when(assetDao.hasLiveBlobForObjectKeyHash(3L, blob.objectKeyHash())).thenReturn(true);

    worker(
        assetDao, blobReferences, cursorDao, storageRegistry, true, new SimpleMeterRegistry())
        .drain();

    verifyNoInteractions(storageRegistry);
    verify(assetDao).hardDeleteBlobByIdIfDeleted(12L);
  }

  @Test
  void retainedBlobIsRecheckedUnderTheGcRowLockBeforeObjectDeletion() {
    AssetDao assetDao = mock(AssetDao.class);
    BlobReferenceDao blobReferences = mock(BlobReferenceDao.class);
    MaintenanceCursorDao cursorDao = mock(MaintenanceCursorDao.class);
    BlobStorageRegistry storageRegistry = mock(BlobStorageRegistry.class);
    AssetBlobRecord blob = blob(14L);
    stubLockedReconcile(cursorDao);
    when(assetDao.claimDeletedBlobsForGc(anyInt(), any(), any())).thenReturn(List.of(blob));
    when(assetDao.lockDeletedBlobById(14L)).thenReturn(Optional.of(blob));
    when(blobReferences.isReferenced(14L)).thenReturn(true);

    worker(
        assetDao, blobReferences, cursorDao, storageRegistry, true, new SimpleMeterRegistry())
        .drain();

    verifyNoInteractions(storageRegistry);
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
  void resolvesStorageFromLockedRowAfterStoreChangeOutsideTransaction() {
    AssetDao assetDao = mock(AssetDao.class);
    BlobReferenceDao blobReferences = mock(BlobReferenceDao.class);
    MaintenanceCursorDao cursorDao = mock(MaintenanceCursorDao.class);
    BlobStorageRegistry storageRegistry = mock(BlobStorageRegistry.class);
    BlobStorage lockedStorage = mock(BlobStorage.class);
    RecordingTransactionManager txManager = new RecordingTransactionManager();
    AssetBlobRecord candidate = blob(15L);
    AssetBlobRecord locked = blob(15L, 9L, "blob://bucket-new/key-new", "key-new", new byte[] {9, 9});
    stubLockedReconcile(cursorDao);
    when(assetDao.claimDeletedBlobsForGc(anyInt(), any(), any())).thenReturn(List.of(candidate));
    when(assetDao.lockDeletedBlobById(15L)).thenReturn(Optional.of(locked));
    when(assetDao.hasLiveBlobForObjectKeyHash(9L, locked.objectKeyHash())).thenReturn(false);
    doThrow(new IllegalStateException("Blob store not found: 3")).when(storageRegistry).forBlobStoreId(3L);
    when(storageRegistry.forBlobStoreId(9L)).thenAnswer(invocation -> {
      assertFalse(txManager.inTransaction(), "forBlobStoreId must run outside transaction");
      return lockedStorage;
    });

    worker(
        assetDao, blobReferences, cursorDao, storageRegistry, txManager, true, new SimpleMeterRegistry())
        .drain();

    verify(storageRegistry, never()).forBlobStoreId(3L);
    verify(storageRegistry).forBlobStoreId(9L);
    verify(assetDao, times(2)).lockDeletedBlobById(15L);
    verify(lockedStorage).delete(new BlobReference("bucket-new", "key-new", locked.sha256(), locked.size()));
    verify(assetDao).hardDeleteBlobByIdIfDeleted(15L);
  }

  @Test
  void retriesOutsideTransactionWhenStoreChangesBetweenDiscoveryAndDelete() {
    AssetDao assetDao = mock(AssetDao.class);
    BlobReferenceDao blobReferences = mock(BlobReferenceDao.class);
    MaintenanceCursorDao cursorDao = mock(MaintenanceCursorDao.class);
    BlobStorageRegistry storageRegistry = mock(BlobStorageRegistry.class);
    BlobStorage storage9 = mock(BlobStorage.class);
    BlobStorage storage10 = mock(BlobStorage.class);
    RecordingTransactionManager txManager = new RecordingTransactionManager();
    AssetBlobRecord candidate = blob(20L);
    AssetBlobRecord locked9 = blob(20L, 9L, "blob://b9/k9", "k9", new byte[] {9});
    AssetBlobRecord locked10 = blob(20L, 10L, "blob://b10/k10", "k10", new byte[] {10});
    stubLockedReconcile(cursorDao);
    when(assetDao.claimDeletedBlobsForGc(anyInt(), any(), any())).thenReturn(List.of(candidate));
    when(assetDao.lockDeletedBlobById(20L))
        .thenReturn(Optional.of(locked9), Optional.of(locked10), Optional.of(locked10));
    when(assetDao.hasLiveBlobForObjectKeyHash(anyLong(), any())).thenReturn(false);
    when(storageRegistry.forBlobStoreId(9L)).thenAnswer(invocation -> {
      assertFalse(txManager.inTransaction(), "forBlobStoreId must run outside transaction");
      return storage9;
    });
    when(storageRegistry.forBlobStoreId(10L)).thenAnswer(invocation -> {
      assertFalse(txManager.inTransaction(), "forBlobStoreId must run outside transaction");
      return storage10;
    });

    worker(
        assetDao, blobReferences, cursorDao, storageRegistry, txManager, true, new SimpleMeterRegistry())
        .drain();

    verify(storageRegistry, never()).forBlobStoreId(3L);
    verify(storageRegistry).forBlobStoreId(9L);
    verify(storageRegistry).forBlobStoreId(10L);
    verify(assetDao, times(3)).lockDeletedBlobById(20L);
    verify(storage9, never()).delete(any());
    verify(storage10).delete(new BlobReference("b10", "k10", locked10.sha256(), locked10.size()));
    verify(assetDao).hardDeleteBlobByIdIfDeleted(20L);
  }

  @Test
  void rechecksRetentionOnRetryAfterStoreChange() {
    AssetDao assetDao = mock(AssetDao.class);
    BlobReferenceDao blobReferences = mock(BlobReferenceDao.class);
    MaintenanceCursorDao cursorDao = mock(MaintenanceCursorDao.class);
    BlobStorageRegistry storageRegistry = mock(BlobStorageRegistry.class);
    BlobStorage newStorage = mock(BlobStorage.class);
    RecordingTransactionManager txManager = new RecordingTransactionManager();
    AssetBlobRecord candidate = blob(18L);
    AssetBlobRecord locked = blob(18L, 9L, "blob://bucket-new/key-new", "key-new", new byte[] {9, 9});
    stubLockedReconcile(cursorDao);
    when(assetDao.claimDeletedBlobsForGc(anyInt(), any(), any())).thenReturn(List.of(candidate));
    when(assetDao.lockDeletedBlobById(18L)).thenReturn(Optional.of(locked));
    when(blobReferences.isReferenced(18L)).thenReturn(false, true);
    when(assetDao.hasLiveBlobForObjectKeyHash(9L, locked.objectKeyHash())).thenReturn(false);
    when(storageRegistry.forBlobStoreId(9L)).thenAnswer(invocation -> {
      assertFalse(txManager.inTransaction(), "forBlobStoreId must run outside transaction");
      return newStorage;
    });

    worker(
        assetDao, blobReferences, cursorDao, storageRegistry, txManager, true, new SimpleMeterRegistry())
        .drain();

    verify(storageRegistry, never()).forBlobStoreId(3L);
    verify(storageRegistry).forBlobStoreId(9L);
    verify(newStorage, never()).delete(any());
    verify(assetDao).releaseBlobGcClaim(18L);
    verify(assetDao, never()).hardDeleteBlobByIdIfDeleted(18L);
  }

  @Test
  void defersClaimWhenBlobStoreIdKeepsChanging() {
    AssetDao assetDao = mock(AssetDao.class);
    BlobReferenceDao blobReferences = mock(BlobReferenceDao.class);
    MaintenanceCursorDao cursorDao = mock(MaintenanceCursorDao.class);
    BlobStorageRegistry storageRegistry = mock(BlobStorageRegistry.class);
    BlobStorage storage = mock(BlobStorage.class);
    RecordingTransactionManager txManager = new RecordingTransactionManager();
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    AssetBlobRecord candidate = blob(19L);
    stubLockedReconcile(cursorDao);
    when(assetDao.claimDeletedBlobsForGc(anyInt(), any(), any())).thenReturn(List.of(candidate));
    when(assetDao.lockDeletedBlobById(19L)).thenReturn(
        Optional.of(blob(19L, 9L, "blob://b9/k", "k", new byte[] {9})),
        Optional.of(blob(19L, 10L, "blob://b10/k", "k", new byte[] {10})),
        Optional.of(blob(19L, 11L, "blob://b11/k", "k", new byte[] {11})),
        Optional.of(blob(19L, 12L, "blob://b12/k", "k", new byte[] {12})),
        Optional.of(blob(19L, 13L, "blob://b13/k", "k", new byte[] {13})));
    when(assetDao.hasLiveBlobForObjectKeyHash(anyLong(), any())).thenReturn(false);
    when(storageRegistry.forBlobStoreId(anyLong())).thenAnswer(invocation -> {
      assertFalse(txManager.inTransaction(), "forBlobStoreId must run outside transaction");
      return storage;
    });

    worker(assetDao, blobReferences, cursorDao, storageRegistry, txManager, true, registry).drain();

    verify(storageRegistry, never()).forBlobStoreId(3L);
    verify(storageRegistry).forBlobStoreId(9L);
    verify(storageRegistry).forBlobStoreId(10L);
    verify(storageRegistry).forBlobStoreId(11L);
    verify(storageRegistry).forBlobStoreId(12L);
    verify(storageRegistry, never()).forBlobStoreId(13L);
    verify(storage, never()).delete(any());
    verify(assetDao).releaseBlobGcClaim(19L);
    verify(assetDao, never()).hardDeleteBlobByIdIfDeleted(19L);
    assertEquals(1.0, registry.get("kkrepo_worker_items_total")
        .tags("worker", "blob_gc", "kind", "deleted_blob", "outcome", "deferred")
        .counter().count());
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
    doThrow(new IllegalStateException("Blob store not found: 3")).when(storageRegistry).forBlobStoreId(3L);

    worker(
        assetDao, blobReferences, cursorDao, storageRegistry, true, new SimpleMeterRegistry())
        .drain();

    verifyNoInteractions(storageRegistry);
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
    return worker(
        assetDao, blobReferences, cursorDao, storageRegistry, new RecordingTransactionManager(), enabled, registry);
  }

  private static BlobGarbageCollectionWorker worker(
      AssetDao assetDao,
      BlobReferenceDao blobReferences,
      MaintenanceCursorDao cursorDao,
      BlobStorageRegistry storageRegistry,
      RecordingTransactionManager txManager,
      boolean enabled,
      SimpleMeterRegistry registry) {
    return new BlobGarbageCollectionWorker(
        assetDao,
        blobReferences,
        cursorDao,
        storageRegistry,
        txManager,
        enabled,
        8,
        32,
        16,
        0,
        60,
        new KkRepoMetrics(registry));
  }

  private static AssetBlobRecord blob(long id) {
    return blob(id, 3L, "blob://bucket/raw/demo.bin", "raw/demo.bin", new byte[] {2});
  }

  private static AssetBlobRecord blob(
      long id, long blobStoreId, String blobRef, String objectKey, byte[] objectKeyHash) {
    Instant now = Instant.now();
    return new AssetBlobRecord(
        id,
        blobStoreId,
        blobRef,
        new byte[] {1},
        objectKey,
        objectKeyHash,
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
    private int activeTransactions;

    boolean inTransaction() {
      return activeTransactions > 0;
    }

    @Override
    public TransactionStatus getTransaction(TransactionDefinition definition) throws TransactionException {
      activeTransactions++;
      return new SimpleTransactionStatus();
    }

    @Override
    public void commit(TransactionStatus status) throws TransactionException {
      activeTransactions--;
    }

    @Override
    public void rollback(TransactionStatus status) throws TransactionException {
      activeTransactions--;
    }
  }
}
