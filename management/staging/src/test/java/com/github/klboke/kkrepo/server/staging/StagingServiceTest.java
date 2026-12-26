package com.github.klboke.kkrepo.server.staging;

import com.github.klboke.kkrepo.staging.StagingComponents;

import com.github.klboke.kkrepo.staging.StagingContentAdapter;
import com.github.klboke.kkrepo.staging.StagingMetadataSnapshotCache;
import com.github.klboke.kkrepo.staging.StagingService;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anySet;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.github.klboke.kkrepo.auth.PermissionSubject;
import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.persistence.jdbc.api.AssetDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.BlobReferenceDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.PersistenceHashes;
import com.github.klboke.kkrepo.persistence.jdbc.api.RepositoryDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.SecurityAuditDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.StagingDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.AssetBlobRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.AssetRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.ComponentRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.RepositoryRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.StagingGroupChangeRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.StagingItemRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.StagingPromotionRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.StagingSessionRecord;
import com.github.klboke.kkrepo.server.runtime.BlobStorageRegistry;
import com.github.klboke.kkrepo.server.runtime.RepositoryResponse;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntimeRegistry;
import com.github.klboke.kkrepo.server.raw.RawHostedService;
import com.github.klboke.kkrepo.server.repositories.RepositoryService;
import com.github.klboke.kkrepo.server.security.SecurityManagementService;
import com.github.klboke.kkrepo.server.security.StagingCredentialService;
import org.springframework.http.HttpStatus;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionSynchronizationManager;

class StagingServiceTest {
  private static final PermissionSubject ALICE =
      new PermissionSubject("Local", "alice", Set.of(), null);

  @Test
  void preflightMarksAnAddConflictWhenADifferentLiveAssetOwnsThePath() {
    Fixture fixture = new Fixture();
    String sha = "a".repeat(64);
    StagingItemRecord item = item(StagingDao.ITEM_ADD, sha, 5L, 11L);
    fixture.session.set(session(StagingDao.SESSION_OPEN, 0));
    when(fixture.staging.listItems(1L)).thenReturn(List.of(item));
    when(fixture.staging.hasRepository(1L, 1L)).thenReturn(true);
    when(fixture.repositories.findById(1L)).thenReturn(Optional.of(fixture.repository));
    when(fixture.assets.lockLiveBlobById(11L)).thenReturn(Optional.of(fixture.blob(11L, sha, 5L)));
    when(fixture.assets.findAssetByPath(1L, "docs/a.bin")).thenReturn(Optional.of(liveAsset(20L)));
    when(fixture.assets.findBlobById(20L)).thenReturn(Optional.of(fixture.blob(20L, "b".repeat(64), 5L)));
    when(fixture.staging.insertPromotion(any())).thenReturn(7L);

    StagingService.StagingReport report = fixture.service.preflight(1L, ALICE, "127.0.0.1");

    assertFalse(report.promotable());
    assertTrue(report.error().contains("different live asset"));
    verify(fixture.staging).updateItemStatus(item.id(), StagingDao.ITEM_CONFLICT);
    assertEquals(StagingDao.SESSION_FROZEN, fixture.session.get().state());
  }

  @Test
  void promotionAppliesTheStagedAddAndReleasesTheStagingBlobReference() {
    Fixture fixture = new Fixture();
    String sha = "a".repeat(64);
    StagingItemRecord item = item(StagingDao.ITEM_ADD, sha, 5L, 11L);
    fixture.session.set(session(StagingDao.SESSION_PREFLIGHTED, 2));
    StagingPromotionRecord promotion = new StagingPromotionRecord(
        5L, 1L, StagingDao.PROMOTION_PREFLIGHT, null, manifest(List.of(item)),
        Map.of("promotable", true), null, null, Instant.now());
    when(fixture.staging.listItems(1L)).thenReturn(List.of(item));
    when(fixture.staging.hasRepository(1L, 1L)).thenReturn(true);
    when(fixture.staging.lockPromotion(5L)).thenReturn(Optional.of(promotion));
    when(fixture.staging.findLatestPromotion(1L)).thenReturn(Optional.of(promotion));
    when(fixture.staging.lockRepositories(any())).thenReturn(List.of(1L));
    when(fixture.repositories.findById(1L)).thenReturn(Optional.of(fixture.repository));
    when(fixture.runtimes.resolve(fixture.repository)).thenReturn(Optional.of(fixture.runtime));
    when(fixture.assets.lockLiveBlobById(11L)).thenReturn(Optional.of(fixture.blob(11L, sha, 5L)));
    when(fixture.assets.findBlobById(11L)).thenReturn(Optional.of(fixture.blob(11L, sha, 5L)));
    when(fixture.assets.findAssetByPath(1L, "docs/a.bin")).thenReturn(Optional.empty());
    when(fixture.rawHosted.linkInternalBlobWithComponentAtBrowsePathIfAbsent(
        eq(fixture.runtime), eq("docs/a.bin"), any(), any(), any(), any(), any(), any()))
        .thenReturn(true);

    StagingService.StagingReport report = fixture.service.promote(1L, ALICE, "127.0.0.1");

    assertTrue(report.promotable());
    assertEquals(StagingDao.PROMOTION_SUCCEEDED, report.state());
    assertEquals(StagingDao.SESSION_PROMOTED, fixture.session.get().state());
    verify(fixture.rawHosted).linkInternalBlobWithComponentAtBrowsePathIfAbsent(
        eq(fixture.runtime), eq("docs/a.bin"), any(), any(), any(), any(), any(), any());
    verify(fixture.blobReferences).releaseOwner(StagingServiceImpl.BLOB_OWNER_TYPE, item.id());
    verify(fixture.staging).updateItemStatus(item.id(), StagingDao.ITEM_PROMOTED);
  }

  @Test
  void promotionPreparesPayloadsBeforeCommittingThePromotingState() {
    Fixture fixture = new Fixture();
    String sha = "a".repeat(64);
    StagingItemRecord item = item(StagingDao.ITEM_ADD, sha, 5L, 11L);
    fixture.session.set(session(StagingDao.SESSION_PREFLIGHTED, 2));
    StagingPromotionRecord promotion = new StagingPromotionRecord(
        5L, 1L, StagingDao.PROMOTION_PREFLIGHT, null, manifest(List.of(item)),
        Map.of("promotable", true), null, null, Instant.now());
    when(fixture.staging.listItems(1L)).thenReturn(List.of(item));
    when(fixture.staging.hasRepository(1L, 1L)).thenReturn(true);
    when(fixture.staging.lockPromotion(5L)).thenReturn(Optional.of(promotion));
    when(fixture.staging.findLatestPromotion(1L)).thenReturn(Optional.of(promotion));
    when(fixture.staging.lockRepositories(any())).thenReturn(List.of(1L));
    when(fixture.repositories.findById(1L)).thenReturn(Optional.of(fixture.repository));
    when(fixture.runtimes.resolve(fixture.repository)).thenReturn(Optional.of(fixture.runtime));
    when(fixture.assets.lockLiveBlobById(11L)).thenReturn(Optional.of(fixture.blob(11L, sha, 5L)));
    when(fixture.assets.findBlobById(11L)).thenReturn(Optional.of(fixture.blob(11L, sha, 5L)));
    when(fixture.assets.findAssetByPath(1L, "docs/a.bin")).thenReturn(Optional.empty());
    when(fixture.rawHosted.linkInternalBlobWithComponentAtBrowsePathIfAbsent(
        eq(fixture.runtime), eq("docs/a.bin"), any(), any(), any(), any(), any(), any()))
        .thenReturn(true);

    org.mockito.InOrder order =
        org.mockito.Mockito.inOrder(fixture.blobStorage, fixture.staging);
    fixture.service.promote(1L, ALICE, "127.0.0.1");

    // PROMOTING is only committed once the payload is on disk; a replica death during
    // preparation therefore leaves a retryable PREFLIGHTED session instead of a stranded one.
    order.verify(fixture.blobStorage).get(any());
    order.verify(fixture.staging).transitionSession(
        eq(1L), anyLong(), any(), eq(StagingDao.SESSION_PROMOTING), any(), any(), any());
  }

  @Test
  void commitPreparesPayloadsWithoutAnAmbientTransaction() {
    Fixture fixture = new Fixture();
    String sha = "a".repeat(64);
    StagingItemRecord item = item(StagingDao.ITEM_ADD, sha, 5L, 11L);
    fixture.session.set(session(StagingDao.SESSION_PREFLIGHTED, 2));
    StagingPromotionRecord promotion = new StagingPromotionRecord(
        7L, 1L, StagingDao.PROMOTION_PREFLIGHT, null, manifest(List.of(item)),
        Map.of("promotable", true), null, null, Instant.now());
    when(fixture.staging.listItems(1L)).thenReturn(List.of(item));
    when(fixture.staging.hasRepository(1L, 1L)).thenReturn(true);
    when(fixture.staging.insertPromotion(any())).thenReturn(7L);
    when(fixture.staging.lockPromotion(7L)).thenReturn(Optional.of(promotion));
    when(fixture.staging.findLatestPromotion(1L)).thenReturn(Optional.of(promotion));
    when(fixture.staging.lockRepositories(any())).thenReturn(List.of(1L));
    when(fixture.repositories.findById(1L)).thenReturn(Optional.of(fixture.repository));
    when(fixture.runtimes.resolve(fixture.repository)).thenReturn(Optional.of(fixture.runtime));
    when(fixture.assets.lockLiveBlobById(11L)).thenReturn(Optional.of(fixture.blob(11L, sha, 5L)));
    when(fixture.assets.findBlobById(11L)).thenReturn(Optional.of(fixture.blob(11L, sha, 5L)));
    when(fixture.assets.findAssetByPath(1L, "docs/a.bin")).thenReturn(Optional.empty());
    when(fixture.rawHosted.linkInternalBlobWithComponentAtBrowsePathIfAbsent(
        eq(fixture.runtime), eq("docs/a.bin"), any(), any(), any(), any(), any(), any()))
        .thenReturn(true);
    java.util.concurrent.atomic.AtomicBoolean transactionWhilePreparing =
        new java.util.concurrent.atomic.AtomicBoolean(true);
    when(fixture.blobStorage.get(any())).thenAnswer(invocation -> {
      transactionWhilePreparing.set(
          TransactionSynchronizationManager.isActualTransactionActive());
      return Optional.of(new java.io.ByteArrayInputStream(new byte[] {1, 2, 3}));
    });

    StagingService.StagingReport report = transactionalProxy(fixture.service, fixture.transactions)
        .commit(1L, ALICE, "127.0.0.1");

    assertTrue(report.promotable());
    // The outer commit must not wrap preflight and promote in one transaction: the object-store
    // read has to happen with no session or blob lock held.
    assertFalse(transactionWhilePreparing.get());
  }

  @Test
  void promotionMaterializesPayloadsBeforeLockingTargetRepositories() {
    Fixture fixture = new Fixture();
    String sha = "a".repeat(64);
    StagingItemRecord item = item(StagingDao.ITEM_ADD, sha, 5L, 11L);
    fixture.session.set(session(StagingDao.SESSION_PREFLIGHTED, 2));
    StagingPromotionRecord promotion = new StagingPromotionRecord(
        5L, 1L, StagingDao.PROMOTION_PREFLIGHT, null, manifest(List.of(item)),
        Map.of("promotable", true), null, null, Instant.now());
    when(fixture.staging.listItems(1L)).thenReturn(List.of(item));
    when(fixture.staging.hasRepository(1L, 1L)).thenReturn(true);
    when(fixture.staging.lockPromotion(5L)).thenReturn(Optional.of(promotion));
    when(fixture.staging.findLatestPromotion(1L)).thenReturn(Optional.of(promotion));
    when(fixture.staging.lockRepositories(any())).thenReturn(List.of(1L));
    when(fixture.repositories.findById(1L)).thenReturn(Optional.of(fixture.repository));
    when(fixture.runtimes.resolve(fixture.repository)).thenReturn(Optional.of(fixture.runtime));
    when(fixture.assets.lockLiveBlobById(11L)).thenReturn(Optional.of(fixture.blob(11L, sha, 5L)));
    when(fixture.assets.findBlobById(11L)).thenReturn(Optional.of(fixture.blob(11L, sha, 5L)));
    when(fixture.assets.findAssetByPath(1L, "docs/a.bin")).thenReturn(Optional.empty());
    when(fixture.rawHosted.linkInternalBlobWithComponentAtBrowsePathIfAbsent(
        eq(fixture.runtime), eq("docs/a.bin"), any(), any(), any(), any(), any(), any()))
        .thenReturn(true);

    fixture.service.promote(1L, ALICE, "127.0.0.1");

    // The object-store read happens while the session and repository rows are still unlocked; the
    // locked transaction only links the catalogue rows from the prepared payload.
    org.mockito.InOrder order = org.mockito.Mockito.inOrder(fixture.blobStorage, fixture.staging);
    order.verify(fixture.blobStorage).get(any());
    order.verify(fixture.staging).lockRepositories(any());
  }

  @Test
  void promotionFailsAndRecordsTheAttemptWhenALiveAssetAppears() {
    Fixture fixture = new Fixture();
    String sha = "a".repeat(64);
    StagingItemRecord item = item(StagingDao.ITEM_ADD, sha, 5L, 11L);
    fixture.session.set(session(StagingDao.SESSION_PREFLIGHTED, 2));
    StagingPromotionRecord promotion = new StagingPromotionRecord(
        5L, 1L, StagingDao.PROMOTION_PREFLIGHT, null, manifest(List.of(item)),
        Map.of("promotable", true), null, null, Instant.now());
    when(fixture.staging.listItems(1L)).thenReturn(List.of(item));
    when(fixture.staging.hasRepository(1L, 1L)).thenReturn(true);
    when(fixture.staging.lockPromotion(5L)).thenReturn(Optional.of(promotion));
    when(fixture.staging.findLatestPromotion(1L)).thenReturn(Optional.of(promotion));
    when(fixture.staging.lockRepositories(any())).thenReturn(List.of(1L));
    when(fixture.repositories.findById(1L)).thenReturn(Optional.of(fixture.repository));
    when(fixture.runtimes.resolve(fixture.repository)).thenReturn(Optional.of(fixture.runtime));
    when(fixture.assets.lockLiveBlobById(11L)).thenReturn(Optional.of(fixture.blob(11L, sha, 5L)));
    when(fixture.assets.findBlobById(11L)).thenReturn(Optional.of(fixture.blob(11L, sha, 5L)));
    when(fixture.assets.findAssetByPath(1L, "docs/a.bin"))
        .thenReturn(Optional.empty(), Optional.of(liveAsset(20L)));
    when(fixture.assets.findBlobById(20L))
        .thenReturn(Optional.of(fixture.blob(20L, "b".repeat(64), 5L)));
    when(fixture.rawHosted.linkInternalBlobWithComponentAtBrowsePathIfAbsent(
        eq(fixture.runtime), eq("docs/a.bin"), any(), any(), any(), any(), any(), any()))
        .thenReturn(false);

    org.junit.jupiter.api.Assertions.assertThrows(
        org.springframework.web.server.ResponseStatusException.class,
        () -> fixture.service.promote(1L, ALICE, "127.0.0.1"));

    assertEquals(StagingDao.SESSION_FAILED, fixture.session.get().state());
    verify(fixture.blobReferences, never()).releaseOwner(any(), anyLong());
  }

  @Test
  void aLosingPromoteRequestDoesNotOverwriteTheWinningReport() throws Exception {
    Fixture fixture = new Fixture();
    String sha = "a".repeat(64);
    StagingItemRecord item = item(StagingDao.ITEM_ADD, sha, 5L, 11L);
    Instant now = Instant.now();
    fixture.session.set(new StagingSessionRecord(
        1L, "release", StagingDao.SESSION_PREFLIGHTED, 3L, "Local", "alice", now, now,
        now, null, now.plus(1, ChronoUnit.DAYS), 5L, Map.of()));
    StagingPromotionRecord planned = new StagingPromotionRecord(
        5L, 1L, StagingDao.PROMOTION_PREFLIGHT, null, manifest(List.of(item)),
        Map.of("promotable", true), null, null, Instant.now());
    when(fixture.staging.listItems(1L)).thenReturn(List.of(item));
    when(fixture.staging.hasRepository(1L, 1L)).thenReturn(true);
    when(fixture.staging.lockPromotion(5L)).thenReturn(Optional.of(planned));
    when(fixture.staging.findLatestPromotion(1L)).thenReturn(Optional.of(planned));
    when(fixture.assets.findBlobById(11L)).thenReturn(Optional.of(fixture.blob(11L, sha, 5L)));
    java.util.concurrent.CountDownLatch prepStarted = new java.util.concurrent.CountDownLatch(1);
    java.util.concurrent.CountDownLatch releasePrep = new java.util.concurrent.CountDownLatch(1);
    when(fixture.blobStorage.get(any())).thenAnswer(invocation -> {
      prepStarted.countDown();
      assertTrue(releasePrep.await(10, java.util.concurrent.TimeUnit.SECONDS));
      return Optional.of(new java.io.ByteArrayInputStream(new byte[] {1, 2, 3}));
    });
    java.util.concurrent.ExecutorService pool =
        java.util.concurrent.Executors.newSingleThreadExecutor();
    try {
      java.util.concurrent.Future<?> loser = pool.submit(
          () -> fixture.service.promote(1L, ALICE, "127.0.0.1"));
      assertTrue(prepStarted.await(10, java.util.concurrent.TimeUnit.SECONDS));

      // Request B wins while A is still preparing its payloads: the session is promoted and the
      // winning report is SUCCEEDED.
      fixture.session.set(new StagingSessionRecord(
          1L, "release", StagingDao.SESSION_PROMOTED, 5L, "Local", "alice", now, now,
          now, now, now.plus(1, ChronoUnit.DAYS), 5L, Map.of()));
      StagingPromotionRecord won = new StagingPromotionRecord(
          5L, 1L, StagingDao.PROMOTION_SUCCEEDED, null, manifest(List.of(item)),
          Map.of("promotable", true), now, now, Instant.now());
      when(fixture.staging.lockPromotion(5L)).thenReturn(Optional.of(won));
      when(fixture.staging.findPromotion(5L)).thenReturn(Optional.of(won));

      releasePrep.countDown();
      org.junit.jupiter.api.Assertions.assertThrows(
          java.util.concurrent.ExecutionException.class,
          () -> loser.get(10, java.util.concurrent.TimeUnit.SECONDS));

      // The 409 must not replace the winner's SUCCEEDED report with FAILED, and the promoted
      // session must stay promoted so the compensation path keeps its successful report.
      verify(fixture.staging, never()).updatePromotion(
          eq(5L), eq(StagingDao.PROMOTION_FAILED), any(), any(), any(), any());
      assertEquals(StagingDao.SESSION_PROMOTED, fixture.session.get().state());
    } finally {
      releasePrep.countDown();
      pool.shutdownNow();
    }
  }

  @Test
  void sessionViewCountsItemsAndLoadsRepositoriesInBatches() {
    Fixture fixture = new Fixture();
    when(fixture.staging.listRepositories(1L)).thenReturn(List.of(
        new com.github.klboke.kkrepo.persistence.jdbc.api.model.StagingRepositoryRecord(
            1L, 1L, RepositoryFormat.RAW, Instant.now()),
        new com.github.klboke.kkrepo.persistence.jdbc.api.model.StagingRepositoryRecord(
            1L, 2L, RepositoryFormat.RAW, Instant.now()),
        new com.github.klboke.kkrepo.persistence.jdbc.api.model.StagingRepositoryRecord(
            1L, 3L, RepositoryFormat.RAW, Instant.now())));
    when(fixture.repositories.findByIds(any())).thenReturn(List.of(
        repository(1L, "repo-a"), repository(2L, "repo-b"), repository(3L, "repo-c")));
    when(fixture.staging.countItems(1L)).thenReturn(42L);

    StagingService.StagingSessionView view = fixture.service.get(1L, ALICE);

    assertEquals(42L, view.itemCount());
    assertEquals(List.of("repo-a", "repo-b", "repo-c"),
        view.repositories().stream().map(StagingService.StagingRepositoryView::name).toList());
    // One batch lookup and one aggregate count instead of N repository reads and a full item list.
    verify(fixture.repositories, never()).findById(anyLong());
    verify(fixture.staging, never()).listItems(anyLong());
  }

  @Test
  void uploadIsRejectedAtAdmissionWhenTheSessionItemBudgetIsExhausted() {
    Fixture fixture = new Fixture();
    when(fixture.staging.hasRepository(1L, 1L)).thenReturn(true);
    when(fixture.staging.countItems(1L)).thenReturn(100L);
    when(fixture.staging.findItem(eq(1L), eq(1L), any())).thenReturn(Optional.empty());

    org.springframework.web.server.ResponseStatusException error =
        org.junit.jupiter.api.Assertions.assertThrows(
            org.springframework.web.server.ResponseStatusException.class,
            () -> fixture.service.putRaw(
                fixture.runtime, "1", "extra.bin",
                new java.io.ByteArrayInputStream(new byte[] {1, 2, 3}),
                "text/plain", ALICE, "127.0.0.1"));

    assertEquals(org.springframework.http.HttpStatus.CONFLICT, error.getStatusCode());
    assertTrue(String.valueOf(error.getReason()).contains("limit of 100 items"));
    // The budget is enforced before the body is streamed and stored, not after materializing it.
    verify(fixture.rawHosted, never()).storeStagedBlob(
        any(), any(), any(), any(), any(), any(), any());
    verify(fixture.staging, never()).tryInsertItem(any());
  }

  @Test
  void uploadReplacingAnExistingItemIsAllowedWhenTheSessionItemBudgetIsExhausted() {
    Fixture fixture = new Fixture();
    StagingItemRecord existing = item(StagingDao.ITEM_ADD, "a".repeat(64), 3L, 9L);
    when(fixture.staging.hasRepository(1L, 1L)).thenReturn(true);
    when(fixture.staging.countItems(1L)).thenReturn(100L);
    when(fixture.staging.findItem(eq(1L), eq(1L), any())).thenReturn(Optional.of(existing));
    when(fixture.assets.findAssetByPath(eq(1L), any())).thenReturn(Optional.empty());
    when(fixture.rawHosted.storeStagedBlob(
        eq(fixture.runtime), any(), any(), any(), any(), any(), any()))
        .thenReturn(fixture.blob(11L, "b".repeat(64), 3L));
    when(fixture.staging.updateItem(any())).thenReturn(1);
    when(fixture.blobReferences.retain(any(), anyLong(), anyLong())).thenReturn(true);

    StagingService.StagingWriteResult result = fixture.service.putRaw(
        fixture.runtime, "1", "docs/a.bin",
        new java.io.ByteArrayInputStream(new byte[] {1, 2, 3}),
        "text/plain", ALICE, "127.0.0.1");

    // A replacement does not grow the session, so a full session must still accept it.
    assertEquals(existing.id(), result.itemId());
    verify(fixture.rawHosted).storeStagedBlob(
        eq(fixture.runtime), any(), any(), any(), any(), any(), any());
  }

  @Test
  void stagedItemChangesAdvanceTheSharedMetadataRevision() {
    Fixture fixture = new Fixture();
    com.github.klboke.kkrepo.server.support.InMemoryVersionWatermark watermark =
        new com.github.klboke.kkrepo.server.support.InMemoryVersionWatermark();
    fixture.service.setVersionWatermark(watermark);
    when(fixture.staging.hasRepository(1L, 1L)).thenReturn(true);
    when(fixture.staging.findItem(eq(1L), eq(1L), any())).thenReturn(Optional.empty());
    when(fixture.staging.tryInsertItem(any()))
        .thenReturn(java.util.OptionalLong.of(11L));
    when(fixture.blobReferences.retain(any(), anyLong(), anyLong())).thenReturn(true);
    when(fixture.rawHosted.storeStagedBlob(
        eq(fixture.runtime), any(), any(), any(), any(), any(), any()))
        .thenReturn(fixture.blob(11L, "a".repeat(64), 3L));

    fixture.service.putRaw(
        fixture.runtime, "1", "docs/a.bin",
        new java.io.ByteArrayInputStream(new byte[] {1, 2, 3}),
        "text/plain", ALICE, "127.0.0.1");

    // Sibling replicas discard their rendered Yum/APT snapshots after the watermark poll TTL.
    assertEquals(1L,
        watermark.current(StagingMetadataSnapshotCache.versionName(1L)));
  }

  @Test
  void sessionListViewUsesGroupedQueriesInsteadOfPerSessionLookups() {
    Fixture fixture = new Fixture();
    java.util.List<StagingSessionRecord> sessions = new java.util.ArrayList<>();
    java.util.List<com.github.klboke.kkrepo.persistence.jdbc.api.model.StagingRepositoryRecord>
        memberships = new java.util.ArrayList<>();
    for (long id = 1; id <= 100; id++) {
      sessions.add(new StagingSessionRecord(
          id, "release-" + id, StagingDao.SESSION_OPEN, 0, "Local", "alice",
          Instant.now(), Instant.now(), null, null, Instant.now().plus(1, ChronoUnit.DAYS),
          null, Map.of()));
      for (long repo = 1; repo <= 3; repo++) {
        memberships.add(new com.github.klboke.kkrepo.persistence.jdbc.api.model
            .StagingRepositoryRecord(id, repo, RepositoryFormat.RAW, Instant.now()));
      }
    }
    when(fixture.staging.listSessions(any(), org.mockito.ArgumentMatchers.anyInt()))
        .thenReturn(sessions);
    when(fixture.staging.listRepositoriesBySessionIds(any())).thenReturn(memberships);
    when(fixture.repositories.findByIds(any())).thenReturn(List.of(
        repository(1L, "repo-a"), repository(2L, "repo-b"), repository(3L, "repo-c")));
    java.util.Map<Long, Long> counts = new java.util.HashMap<>();
    sessions.forEach(session -> counts.put(session.id(), session.id()));
    when(fixture.staging.countItemsBySessionIds(any())).thenReturn(counts);

    java.util.List<StagingService.StagingSessionView> views =
        fixture.service.list(null, 100, ALICE);

    assertEquals(100, views.size());
    assertEquals(100L, views.get(99).itemCount());
    assertEquals(List.of("repo-a", "repo-b", "repo-c"),
        views.get(0).repositories().stream()
            .map(StagingService.StagingRepositoryView::name).toList());
    // Four queries for the whole page: sessions, memberships, repository names, item counts.
    verify(fixture.staging, org.mockito.Mockito.times(1)).listRepositoriesBySessionIds(any());
    verify(fixture.staging, org.mockito.Mockito.times(1)).countItemsBySessionIds(any());
    verify(fixture.repositories, org.mockito.Mockito.times(1)).findByIds(any());
    verify(fixture.staging, never()).listRepositories(anyLong());
    verify(fixture.staging, never()).countItems(anyLong());
    verify(fixture.staging, never()).listItems(anyLong());
    verify(fixture.repositories, never()).findById(anyLong());
  }

  @Test
  void createHonoursAnApprovalRequirementSuppliedInAttributes() {
    Fixture fixture = new Fixture();
    when(fixture.staging.insertSession(any())).thenReturn(1L);

    fixture.service.create(
        new StagingService.CreateSessionRequest(
            "release", List.of(), null, null,
            Map.of("approvalRequired", true, "team", "core"), null),
        ALICE, "127.0.0.1");

    var inserted = org.mockito.ArgumentCaptor.forClass(StagingSessionRecord.class);
    verify(fixture.staging).insertSession(inserted.capture());
    assertEquals(true, inserted.getValue().attributes().get("approvalRequired"));
    assertEquals("core", inserted.getValue().attributes().get("team"));
  }

  @Test
  void updateRejectsAnExplicitApprovalRequirementChange() {
    Fixture fixture = new Fixture();
    fixture.session.set(
        session(StagingDao.SESSION_OPEN, 0, Map.of("approvalRequired", true)));
    when(fixture.staging.updateSessionMetadata(anyLong(), anyLong(), any(), any()))
        .thenReturn(true);

    org.springframework.web.server.ResponseStatusException error =
        org.junit.jupiter.api.Assertions.assertThrows(
            org.springframework.web.server.ResponseStatusException.class,
            () -> fixture.service.update(
                1L,
                new StagingService.UpdateSessionRequest(
                    null, Map.of("approvalRequired", false)),
                ALICE, "127.0.0.1"));

    assertEquals(org.springframework.http.HttpStatus.BAD_REQUEST, error.getStatusCode());
    verify(fixture.staging, never()).updateSessionMetadata(anyLong(), anyLong(), any(), any());
  }

  @Test
  void updateRejectsCredentialIdentityInjection() {
    Fixture fixture = new Fixture();
    fixture.session.set(session(StagingDao.SESSION_OPEN, 0));
    when(fixture.staging.updateSessionMetadata(anyLong(), anyLong(), any(), any()))
        .thenReturn(true);

    org.springframework.web.server.ResponseStatusException error =
        org.junit.jupiter.api.Assertions.assertThrows(
            org.springframework.web.server.ResponseStatusException.class,
            () -> fixture.service.update(
                1L,
                new StagingService.UpdateSessionRequest(null, Map.of("stagingTokenId", 999)),
                ALICE, "127.0.0.1"));

    assertEquals(org.springframework.http.HttpStatus.BAD_REQUEST, error.getStatusCode());
    verify(fixture.staging, never()).updateSessionMetadata(anyLong(), anyLong(), any(), any());
  }

  @Test
  void updatePreservesApprovalAndCredentialStateAcrossAMetadataReplacement() {
    Fixture fixture = new Fixture();
    fixture.session.set(session(StagingDao.SESSION_OPEN, 0, Map.of(
        "approvalRequired", true,
        "stagingTokenId", 9,
        "stagingTokenIssuedAt", "2026-01-01T00:00:00Z",
        "team", "old")));
    when(fixture.staging.updateSessionMetadata(anyLong(), anyLong(), any(), any()))
        .thenReturn(true);

    fixture.service.update(
        1L,
        new StagingService.UpdateSessionRequest(null, Map.of("team", "new")),
        ALICE, "127.0.0.1");

    var attributes = org.mockito.ArgumentCaptor.forClass(Map.class);
    verify(fixture.staging).updateSessionMetadata(eq(1L), anyLong(), any(), attributes.capture());
    Map<?, ?> stored = (Map<?, ?>) attributes.getValue();
    assertEquals(true, stored.get("approvalRequired"));
    assertEquals(9, stored.get("stagingTokenId"));
    assertEquals("2026-01-01T00:00:00Z", stored.get("stagingTokenIssuedAt"));
    assertEquals("new", stored.get("team"));
  }

  @Test
  void emptyReplacementKeepsApprovalButDropsUserMetadata() {
    Fixture fixture = new Fixture();
    fixture.session.set(session(StagingDao.SESSION_OPEN, 0, Map.of(
        "approvalRequired", true, "stagingTokenId", 9, "team", "old")));
    when(fixture.staging.updateSessionMetadata(anyLong(), anyLong(), any(), any()))
        .thenReturn(true);

    fixture.service.update(
        1L, new StagingService.UpdateSessionRequest(null, Map.of()), ALICE, "127.0.0.1");

    var attributes = org.mockito.ArgumentCaptor.forClass(Map.class);
    verify(fixture.staging).updateSessionMetadata(eq(1L), anyLong(), any(), attributes.capture());
    Map<?, ?> stored = (Map<?, ?>) attributes.getValue();
    assertEquals(true, stored.get("approvalRequired"));
    assertEquals(9, stored.get("stagingTokenId"));
    assertFalse(stored.containsKey("team"));
  }

  private static String manifest(List<StagingItemRecord> items) {
    StringBuilder value = new StringBuilder();
    items.forEach(item -> value.append("item").append('\u0000')
        .append(item.repositoryId()).append('\u0000')
        .append(item.logicalPath()).append('\u0000')
        .append(item.action()).append('\u0000')
        .append(item.sha256() == null ? "" : item.sha256()).append('\u0000')
        .append(item.size() == null ? "" : item.size()).append('\n'));
    try {
      return java.util.HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
          .digest(value.toString().getBytes(StandardCharsets.UTF_8)));
    } catch (java.security.NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  private static StagingItemRecord item(String action, String sha, long size, long blobId) {
    return new StagingItemRecord(
        3L, 1L, 1L, RepositoryFormat.RAW, "docs/a.bin",
        PersistenceHashes.pathHash("docs/a.bin"), action, StagingDao.ITEM_STAGED,
        1L, blobId, "text/plain", size, sha, "c".repeat(32), "d".repeat(40),
        "docs/a.bin", null, null, Map.of(), Instant.now(), Instant.now());
  }

  private static StagingSessionRecord session(String state, long revision) {
    return session(state, revision, Map.of());
  }

  private static StagingSessionRecord session(
      String state, long revision, Map<String, Object> attributes) {
    Instant now = Instant.now();
    return new StagingSessionRecord(
        1L, "release", state, revision, "Local", "alice", now, now,
        state.equals(StagingDao.SESSION_OPEN) ? null : now,
        null, now.plus(1, ChronoUnit.DAYS), null, attributes);
  }

  private static AssetRecord liveAsset(long blobId) {
    return new AssetRecord(
        9L, 1L, null, blobId, RepositoryFormat.RAW, "docs/a.bin",
        PersistenceHashes.pathHash("docs/a.bin"), "a.bin", "raw", "text/plain",
        5L, null, Instant.now(), Map.of());
  }

  @Test
  void anUploadBlockedOnItsBodyDoesNotHoldTheSessionLock() throws Exception {
    Fixture fixture = new Fixture();
    when(fixture.staging.hasRepository(1L, 1L)).thenReturn(true);
    when(fixture.assets.findAssetByPath(eq(1L), any())).thenReturn(Optional.empty());
    when(fixture.staging.findItem(eq(1L), eq(1L), any())).thenReturn(Optional.empty());
    when(fixture.staging.tryInsertItem(any()))
        .thenReturn(java.util.OptionalLong.of(11L), java.util.OptionalLong.of(12L));
    when(fixture.blobReferences.retain(any(), anyLong(), anyLong())).thenReturn(true);
    java.util.concurrent.CountDownLatch storeStarted = new java.util.concurrent.CountDownLatch(1);
    java.util.concurrent.CountDownLatch releaseStore = new java.util.concurrent.CountDownLatch(1);
    when(fixture.rawHosted.storeStagedBlob(
        eq(fixture.runtime), any(), any(), any(), any(), any(), any()))
        .thenAnswer(invocation -> {
          String path = invocation.getArgument(1);
          if ("slow.bin".equals(path)) {
            storeStarted.countDown();
            assertTrue(releaseStore.await(10, java.util.concurrent.TimeUnit.SECONDS));
            return fixture.blob(11L, "a".repeat(64), 3L);
          }
          return fixture.blob(12L, "b".repeat(64), 3L);
        });
    java.util.concurrent.ExecutorService pool =
        java.util.concurrent.Executors.newSingleThreadExecutor();
    try {
      java.util.concurrent.Future<StagingService.StagingWriteResult> slow = pool.submit(
          () -> fixture.service.putRaw(
              fixture.runtime, "1", "slow.bin",
              new java.io.ByteArrayInputStream("abc".getBytes(StandardCharsets.UTF_8)),
              "text/plain", ALICE, "127.0.0.1"));
      assertTrue(storeStarted.await(10, java.util.concurrent.TimeUnit.SECONDS));

      // The session row is not locked while the body is being received and stored, so another
      // upload of the same session is not serialized behind a slow client or object-store I/O.
      verify(fixture.staging, never()).lockSession(1L);
      StagingService.StagingWriteResult other = fixture.service.putRaw(
          fixture.runtime, "1", "fast.bin",
          new java.io.ByteArrayInputStream("xyz".getBytes(StandardCharsets.UTF_8)),
          "text/plain", ALICE, "127.0.0.1");
      assertEquals(11L, other.itemId());

      releaseStore.countDown();
      assertEquals(12L, slow.get(10, java.util.concurrent.TimeUnit.SECONDS).itemId());
      // The lock is only acquired for the short transaction that records the staged item.
      verify(fixture.staging, org.mockito.Mockito.atLeastOnce()).lockSession(1L);
    } finally {
      releaseStore.countDown();
      pool.shutdownNow();
    }
  }

  @Test
  void closeFreezesAnOpenSessionAndOnlyFromOpen() {
    Fixture fixture = new Fixture();

    assertEquals(StagingDao.SESSION_FROZEN,
        fixture.service.close(1L, ALICE, "127.0.0.1").session().state());

    org.springframework.web.server.ResponseStatusException error =
        org.junit.jupiter.api.Assertions.assertThrows(
            org.springframework.web.server.ResponseStatusException.class,
            () -> fixture.service.close(1L, ALICE, "127.0.0.1"));
    assertEquals(org.springframework.http.HttpStatus.CONFLICT, error.getStatusCode());
  }

  @Test
  void cancelReleasesStagedContentAndRefusesTerminalSessions() {
    Fixture fixture = new Fixture();
    when(fixture.staging.listItems(1L)).thenReturn(List.of(item(4L, "docs/a.bin")));

    assertEquals(StagingDao.SESSION_CANCELLED,
        fixture.service.cancel(1L, ALICE, "127.0.0.1").session().state());
    verify(fixture.blobReferences).releaseOwner(StagingServiceImpl.BLOB_OWNER_TYPE, 4L);
    verify(fixture.staging).deleteGroupChanges(1L);
    verify(fixture.staging).deleteItems(1L);

    fixture.session.set(session(StagingDao.SESSION_PROMOTED, 3));
    org.springframework.web.server.ResponseStatusException error =
        org.junit.jupiter.api.Assertions.assertThrows(
            org.springframework.web.server.ResponseStatusException.class,
            () -> fixture.service.cancel(1L, ALICE, "127.0.0.1"));
    assertEquals(org.springframework.http.HttpStatus.CONFLICT, error.getStatusCode());
  }

  @Test
  void deleteRequiresAnAdministratorAndATerminalSession() {
    Fixture fixture = new Fixture();

    org.springframework.web.server.ResponseStatusException forbidden =
        org.junit.jupiter.api.Assertions.assertThrows(
            org.springframework.web.server.ResponseStatusException.class,
            () -> fixture.service.delete(1L, ALICE, "127.0.0.1"));
    assertEquals(org.springframework.http.HttpStatus.FORBIDDEN, forbidden.getStatusCode());
    verify(fixture.staging, never()).deleteSession(anyLong());

    when(fixture.security.decide(eq(ALICE), eq("nexus:staging:admin")))
        .thenReturn(com.github.klboke.kkrepo.auth.AccessDecision.allow());
    org.springframework.web.server.ResponseStatusException conflict =
        org.junit.jupiter.api.Assertions.assertThrows(
            org.springframework.web.server.ResponseStatusException.class,
            () -> fixture.service.delete(1L, ALICE, "127.0.0.1"));
    assertEquals(org.springframework.http.HttpStatus.CONFLICT, conflict.getStatusCode());

    fixture.session.set(session(StagingDao.SESSION_CANCELLED, 4));
    when(fixture.staging.listItems(1L)).thenReturn(List.of(item(5L, "docs/b.bin")));
    fixture.service.delete(1L, ALICE, "127.0.0.1");

    verify(fixture.blobReferences).releaseOwner(StagingServiceImpl.BLOB_OWNER_TYPE, 5L);
    verify(fixture.staging).deleteSession(1L);
  }

  @Test
  void expireOnlyCancelsAnActiveSessionPastItsDeadline() {
    Fixture fixture = new Fixture();
    Instant now = Instant.now();
    fixture.session.set(sessionWithExpiry(StagingDao.SESSION_OPEN, now.minus(1, ChronoUnit.MINUTES)));

    assertTrue(fixture.service.expire(1L));
    assertEquals(StagingDao.SESSION_CANCELLED, fixture.session.get().state());

    fixture.session.set(sessionWithExpiry(StagingDao.SESSION_OPEN, now.plus(1, ChronoUnit.HOURS)));
    assertFalse(fixture.service.expire(1L));

    fixture.session.set(sessionWithExpiry(StagingDao.SESSION_PROMOTED, now.minus(1, ChronoUnit.HOURS)));
    assertFalse(fixture.service.expire(1L));

    fixture.session.set(sessionWithExpiry(StagingDao.SESSION_OPEN, null));
    assertFalse(fixture.service.expire(1L));
  }

  @Test
  void approveRejectsTheOwnerAndRecordsTheReviewerOtherwise() {
    Fixture fixture = new Fixture();
    PermissionSubject bob = new PermissionSubject("Local", "bob", Set.of(), null);

    org.springframework.web.server.ResponseStatusException selfApproval =
        org.junit.jupiter.api.Assertions.assertThrows(
            org.springframework.web.server.ResponseStatusException.class,
            () -> fixture.service.approve(1L, ALICE, "127.0.0.1"));
    assertEquals(org.springframework.http.HttpStatus.FORBIDDEN, selfApproval.getStatusCode());

    fixture.session.set(session(StagingDao.SESSION_PROMOTED, 3));
    org.springframework.web.server.ResponseStatusException terminal =
        org.junit.jupiter.api.Assertions.assertThrows(
            org.springframework.web.server.ResponseStatusException.class,
            () -> fixture.service.approve(1L, bob, "127.0.0.1"));
    assertEquals(org.springframework.http.HttpStatus.CONFLICT, terminal.getStatusCode());

    fixture.session.set(session(StagingDao.SESSION_PREFLIGHTED, 2));
    when(fixture.staging.updateSessionMetadata(anyLong(), anyLong(), any(), any()))
        .thenReturn(true);
    fixture.service.approve(1L, bob, "127.0.0.1");

    org.mockito.ArgumentCaptor<Map<String, Object>> attributes =
        org.mockito.ArgumentCaptor.forClass(Map.class);
    verify(fixture.staging).updateSessionMetadata(
        eq(1L), eq(2L), any(), attributes.capture());
    assertEquals("bob", attributes.getValue().get("approvedByUserId"));
    assertEquals("Local", attributes.getValue().get("approvedBySource"));
    org.junit.jupiter.api.Assertions.assertNotNull(attributes.getValue().get("approvedAt"));
  }

  @Test
  void approveFailsWhenAnotherReplicaChangedTheSession() {
    Fixture fixture = new Fixture();
    PermissionSubject bob = new PermissionSubject("Local", "bob", Set.of(), null);
    fixture.session.set(session(StagingDao.SESSION_OPEN, 1));
    when(fixture.staging.updateSessionMetadata(anyLong(), anyLong(), any(), any()))
        .thenReturn(false);

    org.springframework.web.server.ResponseStatusException error =
        org.junit.jupiter.api.Assertions.assertThrows(
            org.springframework.web.server.ResponseStatusException.class,
            () -> fixture.service.approve(1L, bob, "127.0.0.1"));
    assertEquals(org.springframework.http.HttpStatus.CONFLICT, error.getStatusCode());
  }

  @Test
  void metricsAreReservedToStagingAdministrators() {
    Fixture fixture = new Fixture();
    org.springframework.web.server.ResponseStatusException forbidden =
        org.junit.jupiter.api.Assertions.assertThrows(
            org.springframework.web.server.ResponseStatusException.class,
            () -> fixture.service.metrics(ALICE));
    assertEquals(org.springframework.http.HttpStatus.FORBIDDEN, forbidden.getStatusCode());

    when(fixture.security.decide(eq(ALICE), eq("nexus:staging:admin")))
        .thenReturn(com.github.klboke.kkrepo.auth.AccessDecision.allow());
    when(fixture.staging.countSessionsByState()).thenReturn(Map.of("OPEN", 2L));
    when(fixture.staging.countItemsByStatus()).thenReturn(Map.of("STAGED", 5L));
    when(fixture.staging.countGroupChangesByStatus()).thenReturn(Map.of());

    StagingService.StagingMetrics metrics = fixture.service.metrics(ALICE);

    assertEquals(Map.of("OPEN", 2L), metrics.sessionsByState());
    assertEquals(Map.of("STAGED", 5L), metrics.itemsByStatus());
    assertEquals(Map.of(), metrics.groupChangesByStatus());
  }

  @Test
  void compensateBuildsTheInverseSessionFromThePromotionReport() {
    Fixture fixture = new Fixture();
    fixture.session.set(session(StagingDao.SESSION_PROMOTED, 4));
    Map<String, Object> report = Map.of("items", List.of(Map.of(
        "repositoryId", 1L, "path", "docs/a.bin", "action", StagingDao.ITEM_ADD,
        "result", "published")));
    when(fixture.staging.findLatestPromotion(1L)).thenReturn(Optional.of(
        new StagingPromotionRecord(
            9L, 1L, StagingDao.PROMOTION_SUCCEEDED, "fence", "a".repeat(64), report,
            Instant.now(), Instant.now(), Instant.now())));
    when(fixture.staging.insertSession(any())).thenReturn(12L);
    when(fixture.repositories.findById(1L)).thenReturn(Optional.of(fixture.repository));
    when(fixture.staging.tryInsertItem(any())).thenReturn(java.util.OptionalLong.of(13L));

    fixture.service.compensate(1L, ALICE, "127.0.0.1");

    org.mockito.ArgumentCaptor<StagingSessionRecord> created =
        org.mockito.ArgumentCaptor.forClass(StagingSessionRecord.class);
    verify(fixture.staging).insertSession(created.capture());
    assertEquals(1L, created.getValue().attributes().get("compensates"));
    assertTrue(created.getValue().name().startsWith("release-compensate-"));
    org.mockito.ArgumentCaptor<StagingItemRecord> item =
        org.mockito.ArgumentCaptor.forClass(StagingItemRecord.class);
    verify(fixture.staging).tryInsertItem(item.capture());
    // An ADD is undone by staging a DELETE of the same path in the new session.
    assertEquals(StagingDao.ITEM_DELETE, item.getValue().action());
    assertEquals("docs/a.bin", item.getValue().logicalPath());
    assertEquals(12L, item.getValue().sessionId());
  }

  @Test
  void compensateRefusesASessionThatWasNeverPromoted() {
    Fixture fixture = new Fixture();

    org.springframework.web.server.ResponseStatusException notPromoted =
        org.junit.jupiter.api.Assertions.assertThrows(
            org.springframework.web.server.ResponseStatusException.class,
            () -> fixture.service.compensate(1L, ALICE, "127.0.0.1"));
    assertEquals(org.springframework.http.HttpStatus.CONFLICT, notPromoted.getStatusCode());

    fixture.session.set(session(StagingDao.SESSION_PROMOTED, 4));
    org.springframework.web.server.ResponseStatusException noReport =
        org.junit.jupiter.api.Assertions.assertThrows(
            org.springframework.web.server.ResponseStatusException.class,
            () -> fixture.service.compensate(1L, ALICE, "127.0.0.1"));
    assertEquals(org.springframework.http.HttpStatus.CONFLICT, noReport.getStatusCode());
    verify(fixture.staging, never()).insertSession(any());
  }

  @Test
  void addingARepositoryRequiresAnOpenSessionAndAStagingCapableRepository() {
    Fixture fixture = new Fixture();
    fixture.session.set(session(StagingDao.SESSION_FROZEN, 2));
    org.springframework.web.server.ResponseStatusException frozen =
        org.junit.jupiter.api.Assertions.assertThrows(
            org.springframework.web.server.ResponseStatusException.class,
            () -> fixture.service.addRepository(1L, "raw", ALICE, "127.0.0.1"));
    assertEquals(org.springframework.http.HttpStatus.CONFLICT, frozen.getStatusCode());

    fixture.session.set(session(StagingDao.SESSION_OPEN, 0));
    when(fixture.repositories.findByName("missing")).thenReturn(Optional.empty());
    org.springframework.web.server.ResponseStatusException unknown =
        org.junit.jupiter.api.Assertions.assertThrows(
            org.springframework.web.server.ResponseStatusException.class,
            () -> fixture.service.addRepository(1L, "missing", ALICE, "127.0.0.1"));
    assertEquals(org.springframework.http.HttpStatus.NOT_FOUND, unknown.getStatusCode());

    RepositoryRecord proxy = new RepositoryRecord(
        2L, "raw-proxy", RepositoryFormat.RAW, RepositoryType.PROXY, "raw-proxy", true,
        1L, null, null, null, null, "ALLOW", true, Map.of());
    when(fixture.repositories.findByName("raw-proxy")).thenReturn(Optional.of(proxy));
    org.springframework.web.server.ResponseStatusException rejected =
        org.junit.jupiter.api.Assertions.assertThrows(
            org.springframework.web.server.ResponseStatusException.class,
            () -> fixture.service.addRepository(1L, "raw-proxy", ALICE, "127.0.0.1"));
    assertEquals(org.springframework.http.HttpStatus.BAD_REQUEST, rejected.getStatusCode());

    RepositoryRecord mavenHosted = new RepositoryRecord(
        3L, "maven", RepositoryFormat.MAVEN2, RepositoryType.HOSTED, "maven", true,
        1L, null, null, null, null, "ALLOW", true, Map.of());
    when(fixture.repositories.findByName("maven")).thenReturn(Optional.of(mavenHosted));
    org.springframework.web.server.ResponseStatusException noAdapter =
        org.junit.jupiter.api.Assertions.assertThrows(
            org.springframework.web.server.ResponseStatusException.class,
            () -> fixture.service.addRepository(1L, "maven", ALICE, "127.0.0.1"));
    assertEquals(org.springframework.http.HttpStatus.BAD_REQUEST, noAdapter.getStatusCode());

    when(fixture.repositories.findByName("raw")).thenReturn(Optional.of(fixture.repository));
    fixture.service.addRepository(1L, "raw", ALICE, "127.0.0.1");
    verify(fixture.staging).addRepository(1L, 1L, "raw");
  }

  @Test
  void removingARepositoryRequiresNoStagedItemsAndAnExistingMembership() {
    Fixture fixture = new Fixture();
    when(fixture.staging.listItems(1L)).thenReturn(List.of(item(4L, "docs/a.bin")));

    org.springframework.web.server.ResponseStatusException hasItems =
        org.junit.jupiter.api.Assertions.assertThrows(
            org.springframework.web.server.ResponseStatusException.class,
            () -> fixture.service.removeRepository(1L, 1L, ALICE, "127.0.0.1"));
    assertEquals(org.springframework.http.HttpStatus.CONFLICT, hasItems.getStatusCode());

    when(fixture.staging.listItems(1L)).thenReturn(List.of());
    when(fixture.staging.removeRepository(1L, 1L)).thenReturn(false);
    org.springframework.web.server.ResponseStatusException notMember =
        org.junit.jupiter.api.Assertions.assertThrows(
            org.springframework.web.server.ResponseStatusException.class,
            () -> fixture.service.removeRepository(1L, 1L, ALICE, "127.0.0.1"));
    assertEquals(org.springframework.http.HttpStatus.NOT_FOUND, notMember.getStatusCode());

    org.mockito.Mockito.clearInvocations(fixture.staging);
    when(fixture.staging.removeRepository(1L, 1L)).thenReturn(true);
    fixture.service.removeRepository(1L, 1L, ALICE, "127.0.0.1");
    verify(fixture.staging).removeRepository(1L, 1L);
  }

  @Test
  void groupChangesRejectInvalidActionsPairsAndUnknownRepositories() {
    Fixture fixture = new Fixture();
    RepositoryRecord group = groupRepository(9L, "raw-group", RepositoryFormat.RAW);
    RepositoryRecord rawMember = fixture.repository;

    org.springframework.web.server.ResponseStatusException action =
        org.junit.jupiter.api.Assertions.assertThrows(
            org.springframework.web.server.ResponseStatusException.class,
            () -> fixture.service.addGroupChange(
                1L, 9L, 1L, "MOVE", null, ALICE, "127.0.0.1"));
    assertEquals(org.springframework.http.HttpStatus.BAD_REQUEST, action.getStatusCode());

    when(fixture.repositories.findById(9L)).thenReturn(Optional.of(group));
    when(fixture.repositories.findById(1L)).thenReturn(Optional.of(rawMember));
    org.springframework.web.server.ResponseStatusException notGroup =
        org.junit.jupiter.api.Assertions.assertThrows(
            org.springframework.web.server.ResponseStatusException.class,
            () -> fixture.service.addGroupChange(
                1L, 1L, 9L, "ADD", null, ALICE, "127.0.0.1"));
    assertEquals(org.springframework.http.HttpStatus.BAD_REQUEST, notGroup.getStatusCode());

    org.springframework.web.server.ResponseStatusException self =
        org.junit.jupiter.api.Assertions.assertThrows(
            org.springframework.web.server.ResponseStatusException.class,
            () -> fixture.service.addGroupChange(
                1L, 9L, 9L, "ADD", null, ALICE, "127.0.0.1"));
    assertEquals(org.springframework.http.HttpStatus.BAD_REQUEST, self.getStatusCode());

    RepositoryRecord mavenGroup = groupRepository(10L, "maven-group", RepositoryFormat.MAVEN2);
    when(fixture.repositories.findById(10L)).thenReturn(Optional.of(mavenGroup));
    org.springframework.web.server.ResponseStatusException format =
        org.junit.jupiter.api.Assertions.assertThrows(
            org.springframework.web.server.ResponseStatusException.class,
            () -> fixture.service.addGroupChange(
                1L, 9L, 10L, "ADD", null, ALICE, "127.0.0.1"));
    assertEquals(org.springframework.http.HttpStatus.BAD_REQUEST, format.getStatusCode());

    when(fixture.repositories.findById(77L)).thenReturn(Optional.empty());
    org.springframework.web.server.ResponseStatusException unknownMember =
        org.junit.jupiter.api.Assertions.assertThrows(
            org.springframework.web.server.ResponseStatusException.class,
            () -> fixture.service.addGroupChange(
                1L, 9L, 77L, "ADD", null, ALICE, "127.0.0.1"));
    assertEquals(org.springframework.http.HttpStatus.NOT_FOUND, unknownMember.getStatusCode());
    verify(fixture.staging, never()).upsertGroupChange(any());
  }

  @Test
  void aValidGroupChangeStagesBothRepositoriesAndTheMembershipOperation() {
    Fixture fixture = new Fixture();
    RepositoryRecord group = groupRepository(9L, "raw-group", RepositoryFormat.RAW);
    when(fixture.repositories.findById(9L)).thenReturn(Optional.of(group));
    when(fixture.repositories.findById(1L)).thenReturn(Optional.of(fixture.repository));
    when(fixture.staging.findGroupChange(1L, 9L, 1L)).thenReturn(Optional.of(
        new StagingGroupChangeRecord(
            5L, 1L, 9L, 1L, StagingDao.GROUP_ADD, 0, StagingDao.GROUP_STAGED,
            Instant.now(), Instant.now())));

    var change = fixture.service.addGroupChange(
        1L, 9L, 1L, " add ", 0, ALICE, "127.0.0.1");

    assertEquals(StagingDao.GROUP_ADD, change.action());
    assertEquals("raw-group", change.groupRepository());
    verify(fixture.staging).addRepository(1L, 9L, "raw");
    verify(fixture.staging).addRepository(1L, 1L, "raw");
    org.mockito.ArgumentCaptor<StagingGroupChangeRecord> staged =
        org.mockito.ArgumentCaptor.forClass(StagingGroupChangeRecord.class);
    verify(fixture.staging).upsertGroupChange(staged.capture());
    assertEquals(StagingDao.GROUP_ADD, staged.getValue().action());
    assertEquals(0, staged.getValue().position());
  }

  @Test
  void removingAnUnknownGroupChangeIsNotFound() {
    Fixture fixture = new Fixture();
    when(fixture.staging.deleteGroupChange(1L, 4L)).thenReturn(0);

    org.springframework.web.server.ResponseStatusException error =
        org.junit.jupiter.api.Assertions.assertThrows(
            org.springframework.web.server.ResponseStatusException.class,
            () -> fixture.service.removeGroupChange(1L, 4L, ALICE, "127.0.0.1"));
    assertEquals(org.springframework.http.HttpStatus.NOT_FOUND, error.getStatusCode());

    when(fixture.staging.deleteGroupChange(1L, 4L)).thenReturn(1);
    fixture.service.removeGroupChange(1L, 4L, ALICE, "127.0.0.1");
  }

  @Test
  void createValidatesNameUniquenessRepositoriesAndExpiry() {
    Fixture fixture = new Fixture();
    assertStatus(HttpStatus.BAD_REQUEST, () -> fixture.service.create(
        new StagingServiceImpl.CreateSessionRequest(
            "bad name!", List.of(), null, null, null, null), ALICE, "127.0.0.1"));

    when(fixture.staging.findSessionByName("release"))
        .thenReturn(Optional.of(session(StagingDao.SESSION_OPEN, 0)));
    assertStatus(HttpStatus.CONFLICT, () -> fixture.service.create(
        new StagingServiceImpl.CreateSessionRequest(
            "release", List.of(), null, null, null, null), ALICE, "127.0.0.1"));

    when(fixture.staging.findSessionByName("release")).thenReturn(Optional.empty());
    when(fixture.repositories.findByName("missing")).thenReturn(Optional.empty());
    assertStatus(HttpStatus.BAD_REQUEST, () -> fixture.service.create(
        new StagingServiceImpl.CreateSessionRequest(
            "release", List.of("missing"), null, null, null, null), ALICE, "127.0.0.1"));

    assertStatus(HttpStatus.BAD_REQUEST, () -> fixture.service.create(
        new StagingServiceImpl.CreateSessionRequest(
            "release", List.of(), Instant.now().minusSeconds(60), null, null, null),
        ALICE, "127.0.0.1"));
  }

  @Test
  void unknownSessionsAreNotFoundAndBlankKeysRejected() {
    Fixture fixture = new Fixture();
    when(fixture.staging.lockSession(99L)).thenReturn(Optional.empty());
    assertStatus(HttpStatus.NOT_FOUND, () -> fixture.service.close(99L, ALICE, "127.0.0.1"));

    when(fixture.staging.findSessionById(99L)).thenReturn(Optional.empty());
    assertStatus(HttpStatus.NOT_FOUND, () -> fixture.service.get(99L, ALICE));
    assertStatus(HttpStatus.NOT_FOUND, () -> fixture.service.report(99L, ALICE));

    when(fixture.staging.findSessionByName("ghost")).thenReturn(Optional.empty());
    assertStatus(HttpStatus.NOT_FOUND, () -> fixture.service.itemsByKey("ghost", ALICE));
    assertStatus(HttpStatus.BAD_REQUEST, () -> fixture.service.itemsByKey("  ", ALICE));
  }

  @Test
  void closeAndCancelEnforceStatesAndRevokeCredentials() {
    Fixture fixture = new Fixture();
    StagingCredentialService credentials = mock(StagingCredentialService.class);
    fixture.service.setStagingCredentialService(credentials);

    fixture.session.set(session(StagingDao.SESSION_FROZEN, 1));
    assertStatus(HttpStatus.CONFLICT, () -> fixture.service.close(1L, ALICE, "127.0.0.1"));

    fixture.session.set(session(StagingDao.SESSION_OPEN, 2));
    assertEquals(StagingDao.SESSION_FROZEN,
        fixture.service.close(1L, ALICE, "127.0.0.1").session().state());
    verify(credentials).revoke(any());

    fixture.session.set(session(StagingDao.SESSION_PROMOTED, 3));
    assertStatus(HttpStatus.CONFLICT, () -> fixture.service.cancel(1L, ALICE, "127.0.0.1"));

    fixture.session.set(session(StagingDao.SESSION_OPEN, 4));
    when(fixture.staging.listItems(1L)).thenReturn(List.of(item(4L, "docs/a.bin")));
    assertEquals(StagingDao.SESSION_CANCELLED,
        fixture.service.cancel(1L, ALICE, "127.0.0.1").session().state());
    verify(fixture.blobReferences)
        .releaseOwner(eq(StagingServiceImpl.BLOB_OWNER_TYPE), eq(4L));
    verify(fixture.staging).deleteItems(1L);
    verify(fixture.staging).deleteGroupChanges(1L);
  }

  @Test
  void sessionsAreOnlyVisibleToTheirOwnerOrAnAdmin() {
    Fixture fixture = new Fixture();
    fixture.session.set(sessionOwnedBy("bob"));

    assertStatus(HttpStatus.FORBIDDEN, () -> fixture.service.get(1L, ALICE));

    when(fixture.security.decide(eq(ALICE), eq("nexus:staging:admin")))
        .thenReturn(com.github.klboke.kkrepo.auth.AccessDecision.allow());
    assertEquals(1L, fixture.service.get(1L, ALICE).session().id());
  }

  @Test
  void expiredSessionsRejectReadsAndWrites() {
    Fixture fixture = new Fixture();
    fixture.session.set(
        sessionWithExpiry(StagingDao.SESSION_OPEN, Instant.now().minusSeconds(60)));

    assertStatus(HttpStatus.CONFLICT, () -> fixture.service.itemsByKey("1", ALICE));
    assertStatus(HttpStatus.CONFLICT, () -> fixture.service.putRaw(
        fixture.runtime, "1", "docs/a.bin", new java.io.ByteArrayInputStream(new byte[] {1}),
        "text/plain", ALICE, "127.0.0.1"));
  }

  @Test
  void stagedRawReadsServeTheBlobAndHideDeletedItems() {
    Fixture fixture = new Fixture();
    String sha = "a".repeat(64);
    when(fixture.staging.hasRepository(1L, 1L)).thenReturn(true);
    when(fixture.runtime.rawContentDispositionOrDefault()).thenReturn("attachment");
    when(fixture.staging.findItem(1L, 1L, PersistenceHashes.pathHash("docs/a.bin")))
        .thenReturn(Optional.of(itemWithBlob(5L, "docs/a.bin", 11L, StagingDao.ITEM_ADD)));
    when(fixture.assets.findBlobById(11L))
        .thenReturn(Optional.of(fixture.blob(11L, sha, 5L)));

    Optional<RepositoryResponse> served =
        fixture.service.getStagedContent(fixture.runtime, "1", "docs/a.bin", false, ALICE);
    assertTrue(served.isPresent());
    assertEquals(200, served.get().status());

    when(fixture.staging.findItem(1L, 1L, PersistenceHashes.pathHash("docs/gone.bin")))
        .thenReturn(Optional.of(
            itemWithBlob(6L, "docs/gone.bin", 12L, StagingDao.ITEM_DELETE)));
    assertEquals(404, fixture.service
        .getStagedContent(fixture.runtime, "1", "docs/gone.bin", false, ALICE)
        .orElseThrow().status());

    when(fixture.staging.findItem(1L, 1L, PersistenceHashes.pathHash("docs/new.bin")))
        .thenReturn(Optional.empty());
    assertTrue(fixture.service
        .getStagedContent(fixture.runtime, "1", "docs/new.bin", false, ALICE).isEmpty());
  }

  @Test
  void stagedWritesEnforceTheWritePolicyAndTheHostedRequirement() {
    Fixture fixture = new Fixture();
    when(fixture.staging.hasRepository(1L, 1L)).thenReturn(true);

    when(fixture.rawHosted.storeStagedBlob(any(), any(), any(), any(), any(), any(), any()))
        .thenReturn(fixture.blob(11L, "a".repeat(64), 3L));
    when(fixture.blobReferences.retain(any(), anyLong(), anyLong())).thenReturn(true);
    when(fixture.runtime.writePolicy()).thenReturn("DENY");
    assertThrows(
        com.github.klboke.kkrepo.server.runtime.RepositoryExceptions.WritePolicyDenied.class,
        () -> fixture.service.putRaw(
            fixture.runtime, "1", "docs/a.bin",
            new java.io.ByteArrayInputStream(new byte[] {1, 2, 3}), "text/plain",
            ALICE, "127.0.0.1"));

    when(fixture.runtime.writePolicy()).thenReturn("ALLOW");
    when(fixture.runtime.isHosted()).thenReturn(false);
    assertThrows(
        com.github.klboke.kkrepo.server.runtime.RepositoryExceptions.MethodNotAllowed.class,
        () -> fixture.service.putRaw(
            fixture.runtime, "1", "docs/a.bin",
            new java.io.ByteArrayInputStream(new byte[] {1, 2, 3}), "text/plain",
            ALICE, "127.0.0.1"));
  }

  @Test
  void putRawStagesUploadsAndReplacesAnExistingItem() {
    Fixture fixture = new Fixture();
    when(fixture.staging.hasRepository(1L, 1L)).thenReturn(true);
    when(fixture.rawHosted.storeStagedBlob(any(), any(), any(), any(), any(), any(), any()))
        .thenReturn(fixture.blob(11L, "a".repeat(64), 3L));
    when(fixture.blobReferences.retain(any(), anyLong(), anyLong())).thenReturn(true);
    when(fixture.staging.tryInsertItem(any())).thenReturn(java.util.OptionalLong.of(21L));

    StagingService.StagingWriteResult first = fixture.service.putRaw(
        fixture.runtime, "1", "docs/a.bin",
        new java.io.ByteArrayInputStream(new byte[] {1, 2, 3}), "text/plain", ALICE, "127.0.0.1");

    assertEquals(21L, first.itemId());
    assertEquals(StagingDao.ITEM_ADD, first.action());

    when(fixture.staging.findItem(1L, 1L, PersistenceHashes.pathHash("docs/a.bin")))
        .thenReturn(Optional.of(itemWithBlob(21L, "docs/a.bin", 11L, StagingDao.ITEM_ADD)));
    StagingService.StagingWriteResult second = fixture.service.putRaw(
        fixture.runtime, "1", "docs/a.bin",
        new java.io.ByteArrayInputStream(new byte[] {4}), "text/plain", ALICE, "127.0.0.1");

    assertEquals(21L, second.itemId());
    verify(fixture.staging).updateItem(any());
    verify(fixture.blobReferences)
        .releaseOwner(eq(StagingServiceImpl.BLOB_OWNER_TYPE), eq(21L));
  }

  @Test
  void deleteRawUnstagesItemsAndStagesLiveDeletions() {
    Fixture fixture = new Fixture();
    when(fixture.staging.hasRepository(1L, 1L)).thenReturn(true);
    when(fixture.staging.findItem(1L, 1L, PersistenceHashes.pathHash("docs/a.bin")))
        .thenReturn(Optional.of(itemWithBlob(5L, "docs/a.bin", 11L, StagingDao.ITEM_ADD)));
    when(fixture.assets.findAssetByPath(1L, "docs/a.bin")).thenReturn(Optional.empty());

    assertEquals(1,
        fixture.service.deleteRaw(fixture.runtime, "1", "docs/a.bin", ALICE, "127.0.0.1"));
    verify(fixture.staging).deleteItem(5L);

    when(fixture.staging.findItem(1L, 1L, PersistenceHashes.pathHash("docs/live.bin")))
        .thenReturn(Optional.empty());
    when(fixture.assets.findAssetByPath(1L, "docs/live.bin"))
        .thenReturn(Optional.of(liveAsset(20L)));
    when(fixture.staging.tryInsertItem(any())).thenReturn(java.util.OptionalLong.of(6L));

    assertEquals(1,
        fixture.service.deleteRaw(fixture.runtime, "1", "docs/live.bin", ALICE, "127.0.0.1"));
    verify(fixture.staging).tryInsertItem(any());

    when(fixture.staging.findItem(1L, 1L, PersistenceHashes.pathHash("docs/none.bin")))
        .thenReturn(Optional.empty());
    when(fixture.assets.findAssetByPath(1L, "docs/none.bin")).thenReturn(Optional.empty());
    assertEquals(0,
        fixture.service.deleteRaw(fixture.runtime, "1", "docs/none.bin", ALICE, "127.0.0.1"));
  }

  @Test
  void aStagedDeletionCapturesTheLiveIdentityAndPublishesAgainstIt() {
    Fixture fixture = new Fixture();
    when(fixture.staging.hasRepository(1L, 1L)).thenReturn(true);
    when(fixture.staging.findItem(1L, 1L, PersistenceHashes.pathHash("docs/live.bin")))
        .thenReturn(Optional.empty());
    when(fixture.assets.findAssetByPath(1L, "docs/live.bin"))
        .thenReturn(Optional.of(liveAsset(20L)));
    when(fixture.assets.findBlobById(20L)).thenReturn(Optional.of(fixture.blob(20L, "a".repeat(64), 5L)));
    when(fixture.staging.tryInsertItem(any())).thenReturn(java.util.OptionalLong.of(6L));

    fixture.service.deleteRaw(fixture.runtime, "1", "docs/live.bin", ALICE, "127.0.0.1");

    org.mockito.ArgumentCaptor<StagingItemRecord> insert =
        org.mockito.ArgumentCaptor.forClass(StagingItemRecord.class);
    verify(fixture.staging).tryInsertItem(insert.capture());
    assertEquals(StagingDao.ITEM_DELETE, insert.getValue().action());
    // The live content the deletion was staged against is recorded for the promotion recheck.
    assertEquals("a".repeat(64), insert.getValue().expectedSha256());
    assertEquals(5L, insert.getValue().expectedSize());
  }

  @Test
  void aStagedDeletionRefusesToRemoveNewerLiveContent() {
    Fixture fixture = new Fixture();
    StagingItemRecord item = deletionItem(3L, "docs/a.bin", "a".repeat(64), 5L);
    fixture.session.set(session(StagingDao.SESSION_PREFLIGHTED, 2));
    StagingPromotionRecord promotion = new StagingPromotionRecord(
        5L, 1L, StagingDao.PROMOTION_PREFLIGHT, null, manifest(List.of(item)),
        Map.of("promotable", true), null, null, Instant.now());
    when(fixture.staging.listItems(1L)).thenReturn(List.of(item));
    when(fixture.staging.hasRepository(1L, 1L)).thenReturn(true);
    when(fixture.staging.lockPromotion(5L)).thenReturn(Optional.of(promotion));
    when(fixture.staging.findLatestPromotion(1L)).thenReturn(Optional.of(promotion));
    when(fixture.staging.lockRepositories(any())).thenReturn(List.of(1L));
    when(fixture.repositories.findById(1L)).thenReturn(Optional.of(fixture.repository));
    when(fixture.runtimes.resolve(fixture.repository)).thenReturn(Optional.of(fixture.runtime));
    // v2 was uploaded normally at the same path after the deletion was staged: the promotion
    // must conflict for the whole session instead of deleting the newer bytes.
    when(fixture.assets.findAssetByPathForUpdate(1L, "docs/a.bin"))
        .thenReturn(Optional.of(liveAsset(20L)));
    when(fixture.assets.findBlobById(20L)).thenReturn(Optional.of(fixture.blob(20L, "b".repeat(64), 7L)));

    assertStatus(HttpStatus.CONFLICT, () -> fixture.service.promote(1L, ALICE, "127.0.0.1"));
    org.mockito.Mockito.verifyNoInteractions(fixture.rawHosted);
  }

  @Test
  void aStagedDeletionPublishesWhenTheLiveIdentityStillMatches() {
    Fixture fixture = new Fixture();
    StagingItemRecord item = deletionItem(3L, "docs/a.bin", "a".repeat(64), 5L);
    fixture.session.set(session(StagingDao.SESSION_PREFLIGHTED, 2));
    StagingPromotionRecord promotion = new StagingPromotionRecord(
        5L, 1L, StagingDao.PROMOTION_PREFLIGHT, null, manifest(List.of(item)),
        Map.of("promotable", true), null, null, Instant.now());
    when(fixture.staging.listItems(1L)).thenReturn(List.of(item));
    when(fixture.staging.hasRepository(1L, 1L)).thenReturn(true);
    when(fixture.staging.lockPromotion(5L)).thenReturn(Optional.of(promotion));
    when(fixture.staging.findLatestPromotion(1L)).thenReturn(Optional.of(promotion));
    when(fixture.staging.lockRepositories(any())).thenReturn(List.of(1L));
    when(fixture.repositories.findById(1L)).thenReturn(Optional.of(fixture.repository));
    when(fixture.runtimes.resolve(fixture.repository)).thenReturn(Optional.of(fixture.runtime));
    when(fixture.assets.findAssetByPathForUpdate(1L, "docs/a.bin"))
        .thenReturn(Optional.of(liveAsset(20L)));
    when(fixture.assets.findBlobById(20L)).thenReturn(Optional.of(fixture.blob(20L, "a".repeat(64), 5L)));
    when(fixture.rawHosted.deleteInternal(fixture.runtime, "docs/a.bin"))
        .thenReturn(com.github.klboke.kkrepo.server.runtime.RepositoryResponse.noBody(204));

    StagingService.StagingReport report = fixture.service.promote(1L, ALICE, "127.0.0.1");

    assertEquals("deleted", report.items().getFirst().get("result"));
    verify(fixture.staging).updateItemStatus(3L, StagingDao.ITEM_PROMOTED);
    verify(fixture.blobReferences).releaseOwner(
        StagingServiceImpl.BLOB_OWNER_TYPE, 3L);
  }

  @Test
  void aStagedDeletionFailsWhenNewerContentAppearsAfterValidation() {
    Fixture fixture = new Fixture();
    StagingItemRecord item = deletionItem(3L, "docs/a.bin", "a".repeat(64), 5L);
    fixture.session.set(session(StagingDao.SESSION_PREFLIGHTED, 2));
    StagingPromotionRecord promotion = new StagingPromotionRecord(
        5L, 1L, StagingDao.PROMOTION_PREFLIGHT, null, manifest(List.of(item)),
        Map.of("promotable", true), null, null, Instant.now());
    when(fixture.staging.listItems(1L)).thenReturn(List.of(item));
    when(fixture.staging.hasRepository(1L, 1L)).thenReturn(true);
    when(fixture.staging.lockPromotion(5L)).thenReturn(Optional.of(promotion));
    when(fixture.staging.findLatestPromotion(1L)).thenReturn(Optional.of(promotion));
    when(fixture.staging.lockRepositories(any())).thenReturn(List.of(1L));
    when(fixture.repositories.findById(1L)).thenReturn(Optional.of(fixture.repository));
    when(fixture.runtimes.resolve(fixture.repository)).thenReturn(Optional.of(fixture.runtime));
    when(fixture.assets.findAssetByPathForUpdate(1L, "docs/a.bin"))
        .thenReturn(Optional.of(liveAsset(20L)));
    // Both validations read the staged identity; the live write lands before the mutation.
    when(fixture.assets.findBlobById(20L)).thenReturn(
        Optional.of(fixture.blob(20L, "a".repeat(64), 5L)),
        Optional.of(fixture.blob(20L, "a".repeat(64), 5L)),
        Optional.of(fixture.blob(20L, "b".repeat(64), 7L)));

    assertStatus(HttpStatus.CONFLICT, () -> fixture.service.promote(1L, ALICE, "127.0.0.1"));
    verify(fixture.rawHosted, never()).deleteInternal(any(), any());
  }

  @Test
  void aStagedReplacementRefusesToOverwriteNewerLiveContent() {
    Fixture fixture = new Fixture();
    // The replacement was staged against live v1; v2 replaced it before promotion.
    StagingItemRecord item = withExpected(
        item(3L, 1L, "docs/a.bin", StagingDao.ITEM_REPLACE, "a".repeat(64), 5L, 11L),
        "c".repeat(64), 5L);
    fixture.session.set(session(StagingDao.SESSION_PREFLIGHTED, 2));
    StagingPromotionRecord promotion = new StagingPromotionRecord(
        5L, 1L, StagingDao.PROMOTION_PREFLIGHT, null, manifest(List.of(item)),
        Map.of("promotable", true), null, null, Instant.now());
    when(fixture.staging.listItems(1L)).thenReturn(List.of(item));
    when(fixture.staging.hasRepository(1L, 1L)).thenReturn(true);
    when(fixture.staging.lockPromotion(5L)).thenReturn(Optional.of(promotion));
    when(fixture.staging.findLatestPromotion(1L)).thenReturn(Optional.of(promotion));
    when(fixture.staging.lockRepositories(any())).thenReturn(List.of(1L));
    when(fixture.repositories.findById(1L)).thenReturn(Optional.of(fixture.repository));
    when(fixture.runtimes.resolve(fixture.repository)).thenReturn(Optional.of(fixture.runtime));
    when(fixture.assets.findAssetByPath(1L, "docs/a.bin")).thenReturn(Optional.of(liveAsset(20L)));
    when(fixture.assets.findAssetByPathForUpdate(1L, "docs/a.bin"))
        .thenReturn(Optional.of(liveAsset(20L)));
    when(fixture.assets.findBlobById(20L)).thenReturn(Optional.of(fixture.blob(20L, "b".repeat(64), 7L)));
    when(fixture.assets.findBlobById(11L)).thenReturn(Optional.of(fixture.blob(11L, "a".repeat(64), 5L)));
    when(fixture.assets.lockLiveBlobById(11L)).thenReturn(Optional.of(fixture.blob(11L, "a".repeat(64), 5L)));

    assertStatus(HttpStatus.CONFLICT, () -> fixture.service.promote(1L, ALICE, "127.0.0.1"));
    verify(fixture.rawHosted, never()).linkInternalBlobWithComponentAtBrowsePath(
        any(), any(), any(), any(), any(), any(), any(), any());
  }

  @Test
  void aStagedDeletionHonoursTheItemLimitWhileUnstagingStillWorks() {
    Fixture fixture = new Fixture();
    when(fixture.staging.hasRepository(1L, 1L)).thenReturn(true);
    when(fixture.staging.countItems(1L)).thenReturn(100L);
    when(fixture.assets.findAssetByPath(1L, "docs/live.bin"))
        .thenReturn(Optional.of(liveAsset(20L)));
    when(fixture.staging.findItem(1L, 1L, PersistenceHashes.pathHash("docs/live.bin")))
        .thenReturn(Optional.empty());

    // A new DELETE item would exceed the limit: rejected under the session lock.
    assertStatus(HttpStatus.CONFLICT,
        () -> fixture.service.deleteRaw(fixture.runtime, "1", "docs/live.bin", ALICE, "127.0.0.1"));

    // Replacing an existing item or removing a staged-only upload still works at the limit.
    when(fixture.staging.findItem(1L, 1L, PersistenceHashes.pathHash("docs/staged.bin")))
        .thenReturn(Optional.of(itemWithBlob(9L, "docs/staged.bin", 11L, StagingDao.ITEM_ADD)));
    when(fixture.assets.findAssetByPath(1L, "docs/staged.bin")).thenReturn(Optional.empty());
    assertEquals(1,
        fixture.service.deleteRaw(fixture.runtime, "1", "docs/staged.bin", ALICE, "127.0.0.1"));
    verify(fixture.staging).deleteItem(9L);
  }

  private static StagingItemRecord deletionItem(
      long id, String path, String expectedSha256, Long expectedSize) {
    Instant now = Instant.now();
    return new StagingItemRecord(
        id, 1L, 1L, RepositoryFormat.RAW, path, PersistenceHashes.pathHash(path),
        StagingDao.ITEM_DELETE, StagingDao.ITEM_STAGED, null, null, null, null, null, null,
        null, path, expectedSha256, expectedSize, Map.of(), now, now);
  }

  private static StagingItemRecord withExpected(
      StagingItemRecord item, String expectedSha256, Long expectedSize) {
    return new StagingItemRecord(
        item.id(), item.sessionId(), item.repositoryId(), item.format(), item.logicalPath(),
        item.logicalPathHash(), item.action(), item.status(), item.blobStoreId(),
        item.assetBlobId(), item.contentType(), item.size(), item.sha256(), item.md5(),
        item.sha1(), item.sourcePath(), expectedSha256, expectedSize,
        item.attributes(), item.createdAt(), item.updatedAt());
  }

  @Test
  void stagedAdapterReadsUseTheFormatAdapter() {
    StagingContentAdapter adapter = mock(StagingContentAdapter.class);
    when(adapter.supports(RepositoryFormat.MAVEN2)).thenReturn(true);
    Fixture fixture = new Fixture(adapter);
    when(fixture.staging.hasRepository(1L, 1L)).thenReturn(true);
    when(fixture.runtime.format()).thenReturn(RepositoryFormat.MAVEN2);
    when(adapter.normalizePath("com/acme/maven-metadata.xml"))
        .thenReturn(Optional.of("com/acme/maven-metadata.xml"));
    when(adapter.generatedMetadataPreferred(
        fixture.runtime, "com/acme/maven-metadata.xml")).thenReturn(true);
    when(adapter.generatedMetadata(
        fixture.runtime, 1L, "com/acme/maven-metadata.xml", false, null))
        .thenReturn(Optional.of(RepositoryResponse.noBody(200)));

    Optional<RepositoryResponse> generated = fixture.service.getStagedContent(
        fixture.runtime, "1", "com/acme/maven-metadata.xml", false, ALICE);

    assertEquals(200, generated.orElseThrow().status());

    when(adapter.normalizePath("bad")).thenReturn(Optional.empty());
    assertTrue(fixture.service
        .getStagedContent(fixture.runtime, "1", "bad", false, ALICE).isEmpty());

    when(adapter.normalizePath("com/acme/a.jar")).thenReturn(Optional.of("com/acme/a.jar"));
    when(fixture.staging.findItem(1L, 1L, PersistenceHashes.pathHash("com/acme/a.jar")))
        .thenReturn(Optional.of(itemWithBlob(5L, "com/acme/a.jar", 11L, StagingDao.ITEM_ADD)));
    when(fixture.assets.findBlobById(11L))
        .thenReturn(Optional.of(fixture.blob(11L, "a".repeat(64), 3L)));
    var content =
        fixture.service.findStagedContent(fixture.runtime, "1", "com/acme/a.jar", ALICE);

    assertTrue(content.isPresent());
    assertEquals(11L, content.get().blob().id());
  }

  @Test
  void stagedDockerTagsListsTheSessionTagsOfOneImage() {
    StagingContentAdapter adapter = mock(StagingContentAdapter.class);
    when(adapter.supports(RepositoryFormat.DOCKER)).thenReturn(true);
    Fixture fixture = new Fixture(adapter);
    when(fixture.staging.hasRepository(1L, 1L)).thenReturn(true);
    when(fixture.runtime.format()).thenReturn(RepositoryFormat.DOCKER);
    when(fixture.staging.listItems(1L)).thenReturn(List.of(
        item(1L, RepositoryFormat.DOCKER, "manifest/team/app/1.0", 0L, StagingDao.ITEM_ADD),
        item(2L, RepositoryFormat.DOCKER, "manifest/team/app/1.0", 0L, StagingDao.ITEM_ADD),
        item(3L, RepositoryFormat.DOCKER, "manifest/team/app/2.0", 0L, StagingDao.ITEM_DELETE),
        item(4L, RepositoryFormat.DOCKER, "manifest/other/app/3.0", 0L, StagingDao.ITEM_ADD),
        item(5L, RepositoryFormat.DOCKER, "manifest/team/app/nested/tag", 0L, StagingDao.ITEM_ADD),
        item(6L, RepositoryFormat.DOCKER, "blob/sha256:abc", 0L, StagingDao.ITEM_ADD)));

    assertEquals(List.of("1.0"),
        fixture.service.stagedDockerTags(fixture.runtime, "1", "team/app", ALICE));
  }

  @Test
  void groupChangesResolveBothRepositoryNames() {
    Fixture fixture = new Fixture();
    RepositoryRecord group = groupRepository(9L, "raw-group", RepositoryFormat.RAW);
    when(fixture.staging.listGroupChanges(1L)).thenReturn(List.of(
        new StagingGroupChangeRecord(
            5L, 1L, 9L, 1L, StagingDao.GROUP_ADD, 0, StagingDao.GROUP_STAGED,
            Instant.now(), Instant.now())));
    when(fixture.repositories.findById(9L)).thenReturn(Optional.of(group));
    when(fixture.repositories.findById(1L)).thenReturn(Optional.of(fixture.repository));

    List<StagingService.GroupChangeView> views = fixture.service.groupChanges(1L, ALICE);

    assertEquals(1, views.size());
    assertEquals("raw-group", views.getFirst().groupRepository());
    assertEquals("raw", views.getFirst().memberRepository());
  }

  @Test
  void externalBlobIsRetainedForTheSession() {
    StagingContentAdapter adapter = mock(StagingContentAdapter.class);
    when(adapter.supports(RepositoryFormat.RAW)).thenReturn(true);
    Fixture fixture = new Fixture(adapter);
    when(fixture.staging.hasRepository(1L, 1L)).thenReturn(true);
    when(fixture.assets.findBlobById(11L))
        .thenReturn(Optional.of(fixture.blob(11L, "a".repeat(64), 3L)));
    when(fixture.staging.tryInsertItem(any())).thenReturn(java.util.OptionalLong.of(31L));
    when(fixture.blobReferences.retain(any(), anyLong(), anyLong())).thenReturn(true);

    StagingService.StagingWriteResult result = fixture.service.stageExternalBlob(
        fixture.runtime, "1", "docs/a.bin", 11L, "text/plain", Map.of("k", "v"),
        ALICE, "127.0.0.1");

    assertEquals(31L, result.itemId());
    assertEquals(StagingDao.ITEM_ADD, result.action());
    verify(fixture.staging).tryInsertItem(any());
  }

  @Test
  void reportReadsTheLatestPromotionOrRejectsWhenThereIsNone() {
    Fixture fixture = new Fixture();
    assertStatus(HttpStatus.NOT_FOUND, () -> fixture.service.report(1L, ALICE));

    when(fixture.staging.findLatestPromotion(1L)).thenReturn(Optional.of(
        new StagingPromotionRecord(
            9L, 1L, StagingDao.PROMOTION_SUCCEEDED, "fence", "a".repeat(64),
            Map.of("promotable", true), Instant.now(), Instant.now(), Instant.now())));

    StagingService.StagingReport report = fixture.service.report(1L, ALICE);

    assertTrue(report.promotable());
    assertEquals(StagingDao.PROMOTION_SUCCEEDED, report.state());
  }

  @Test
  void rotatingTheCredentialRevokesThePreviousOne() {
    Fixture fixture = new Fixture();
    StagingCredentialService credentials = mock(StagingCredentialService.class);
    fixture.service.setStagingCredentialService(credentials);
    when(credentials.issue(any(), any()))
        .thenReturn(new StagingCredentialService.IssuedCredential("token-1", 12L));
    when(fixture.staging.updateSessionMetadata(anyLong(), anyLong(), any(), any()))
        .thenReturn(true);

    StagingCredentialService.IssuedCredential issued =
        fixture.service.rotateCredential(1L, ALICE, "127.0.0.1");

    assertEquals("token-1", issued.token());
    verify(credentials).issue(any(), eq(ALICE));
    verify(credentials).revoke(any());
  }

  @Test
  void putRequestStagesAnAdapterUploadOrStreamsTheBody() throws Exception {
    StagingContentAdapter adapter = mock(StagingContentAdapter.class);
    when(adapter.supports(RepositoryFormat.MAVEN2)).thenReturn(true);
    Fixture fixture = new Fixture(adapter);
    when(fixture.staging.hasRepository(1L, 1L)).thenReturn(true);
    when(fixture.runtime.format()).thenReturn(RepositoryFormat.MAVEN2);
    when(fixture.blobReferences.retain(any(), anyLong(), anyLong())).thenReturn(true);
    when(fixture.staging.tryInsertItem(any())).thenReturn(java.util.OptionalLong.of(41L));
    AssetBlobRecord blob = fixture.blob(11L, "a".repeat(64), 3L);
    when(adapter.stageRequest(eq(fixture.runtime), eq("com/acme/a.jar"), any(), any(), any()))
        .thenReturn(Optional.of(new StagingContentAdapter.StagedUpload(
            blob, "com/acme/a.jar", "text/plain", Map.of())));
    MockHttpServletRequest request =
        new MockHttpServletRequest("PUT", "/repository/raw/com/acme/a.jar");

    StagingService.StagingWriteResult result = fixture.service.putRequest(
        fixture.runtime, "1", "com/acme/a.jar", request, ALICE, "127.0.0.1");

    assertEquals(41L, result.itemId());

    // Without an adapter-provided upload the body is streamed through the adapter.
    MockHttpServletRequest streamed =
        new MockHttpServletRequest("PUT", "/repository/raw/com/acme/b.jar");
    streamed.setContent(new byte[] {1, 2, 3});
    when(adapter.stageRequest(eq(fixture.runtime), eq("com/acme/b.jar"), any(), any(), any()))
        .thenReturn(Optional.empty());
    when(adapter.stage(any(), any(), any(), any(), any(), any()))
        .thenReturn(new StagingContentAdapter.StagedUpload(
            blob, "com/acme/b.jar", "text/plain", Map.of()));

    StagingService.StagingWriteResult streamedResult = fixture.service.putRequest(
        fixture.runtime, "1", "com/acme/b.jar", streamed, ALICE, "127.0.0.1");

    assertEquals(41L, streamedResult.itemId());
  }

  @Test
  void preflightValidatesGroupChanges() {
    Fixture fixture = new Fixture();
    fixture.session.set(session(StagingDao.SESSION_FROZEN, 0));
    RepositoryRecord group = groupRepository(9L, "raw-group", RepositoryFormat.RAW);
    StagingGroupChangeRecord add = new StagingGroupChangeRecord(
        5L, 1L, 9L, 1L, StagingDao.GROUP_ADD, 0, StagingDao.GROUP_STAGED,
        Instant.now(), Instant.now());
    when(fixture.staging.listItems(1L)).thenReturn(List.of());
    when(fixture.staging.listGroupChanges(1L)).thenReturn(List.of(add));
    when(fixture.repositories.findById(9L)).thenReturn(Optional.of(group));
    when(fixture.repositories.findById(1L)).thenReturn(Optional.of(fixture.repository));
    when(fixture.repositories.listMembers(9L)).thenReturn(List.of());
    when(fixture.staging.insertPromotion(any())).thenReturn(7L);

    StagingService.StagingReport report = fixture.service.preflight(1L, ALICE, "127.0.0.1");

    assertTrue(report.promotable());
    verify(fixture.staging).updateGroupChangeStatus(5L, StagingDao.GROUP_VALIDATED);
  }

  @Test
  void sessionKeysMayBeNamesOrIds() {
    Fixture fixture = new Fixture();
    when(fixture.staging.findSessionByName("release"))
        .thenReturn(Optional.of(session(StagingDao.SESSION_OPEN, 0)));

    assertEquals(1L, fixture.service.getByKey("release", ALICE).session().id());

    when(fixture.staging.lockSessionByName("release"))
        .thenReturn(Optional.of(session(StagingDao.SESSION_OPEN, 0)));
    when(fixture.staging.hasRepository(1L, 1L)).thenReturn(true);
    when(fixture.rawHosted.storeStagedBlob(any(), any(), any(), any(), any(), any(), any()))
        .thenReturn(fixture.blob(11L, "a".repeat(64), 3L));
    when(fixture.blobReferences.retain(any(), anyLong(), anyLong())).thenReturn(true);
    when(fixture.staging.tryInsertItem(any())).thenReturn(java.util.OptionalLong.of(51L));

    assertEquals(51L, fixture.service.putRaw(
        fixture.runtime, "release", "docs/b.bin",
        new java.io.ByteArrayInputStream(new byte[] {1}), "text/plain",
        ALICE, "127.0.0.1").itemId());
  }

  @Test
  void promotionRejectsALiveAssetWithAnotherChecksum() {
    Fixture fixture = new Fixture();
    String sha = "a".repeat(64);
    StagingItemRecord item = item(StagingDao.ITEM_ADD, sha, 5L, 11L);
    fixture.session.set(session(StagingDao.SESSION_PREFLIGHTED, 2));
    StagingPromotionRecord promotion = new StagingPromotionRecord(
        5L, 1L, StagingDao.PROMOTION_PREFLIGHT, null, manifest(List.of(item)),
        Map.of("promotable", true), null, null, Instant.now());
    when(fixture.staging.listItems(1L)).thenReturn(List.of(item));
    when(fixture.staging.hasRepository(1L, 1L)).thenReturn(true);
    when(fixture.staging.lockPromotion(5L)).thenReturn(Optional.of(promotion));
    when(fixture.staging.findLatestPromotion(1L)).thenReturn(Optional.of(promotion));
    when(fixture.staging.lockRepositories(any())).thenReturn(List.of(1L));
    when(fixture.repositories.findById(1L)).thenReturn(Optional.of(fixture.repository));
    when(fixture.runtimes.resolve(fixture.repository)).thenReturn(Optional.of(fixture.runtime));
    when(fixture.assets.lockLiveBlobById(11L)).thenReturn(Optional.of(fixture.blob(11L, sha, 5L)));
    when(fixture.assets.findBlobById(11L)).thenReturn(Optional.of(fixture.blob(11L, sha, 5L)));
    when(fixture.assets.findAssetByPath(1L, "docs/a.bin"))
        .thenReturn(Optional.of(liveAsset(20L)));
    when(fixture.assets.findBlobById(20L))
        .thenReturn(Optional.of(fixture.blob(20L, "b".repeat(64), 5L)));
    when(fixture.rawHosted.linkInternalBlobWithComponentAtBrowsePathIfAbsent(
        eq(fixture.runtime), eq("docs/a.bin"), any(), any(), any(), any(), any(), any()))
        .thenReturn(false);

    assertStatus(HttpStatus.CONFLICT,
        () -> fixture.service.promote(1L, ALICE, "127.0.0.1"));
  }

  @Test
  void stagedGroupAppliesStagedMembershipChangesInOrder() {
    Fixture fixture = new Fixture();
    RepositoryRuntime group = mock(RepositoryRuntime.class);
    when(group.id()).thenReturn(9L);
    when(group.isGroup()).thenReturn(true);
    when(group.format()).thenReturn(RepositoryFormat.RAW);
    RepositoryRecord memberA = repository(1L, "raw-a");
    RepositoryRecord memberB = repository(2L, "raw-b");
    RepositoryRecord memberC = repository(3L, "raw-c");
    Instant now = Instant.now();
    StagingSessionRecord open = session(StagingDao.SESSION_OPEN, 0);
    StagingGroupChangeRecord removeA = new StagingGroupChangeRecord(
        5L, 1L, 9L, 1L, StagingDao.GROUP_REMOVE, null, StagingDao.GROUP_STAGED, now, now);
    StagingGroupChangeRecord addC = new StagingGroupChangeRecord(
        6L, 1L, 9L, 3L, StagingDao.GROUP_ADD, 1, StagingDao.GROUP_STAGED, now, now);
    RepositoryRuntime runtimeB = mock(RepositoryRuntime.class);
    RepositoryRuntime runtimeC = mock(RepositoryRuntime.class);
    when(fixture.staging.findSessionByName("release")).thenReturn(Optional.of(open));
    when(fixture.staging.hasRepository(1L, 9L)).thenReturn(true);
    when(fixture.repositories.listMembers(9L)).thenReturn(List.of(memberA, memberB));
    when(fixture.repositories.findById(3L)).thenReturn(Optional.of(memberC));
    when(fixture.staging.listGroupChanges(1L)).thenReturn(List.of(addC, removeA));
    when(fixture.runtimes.resolve(memberB)).thenReturn(Optional.of(runtimeB));
    when(fixture.runtimes.resolve(memberC)).thenReturn(Optional.of(runtimeC));

    StagingService.StagedGroup view = fixture.service.stagedGroup(group, "release", ALICE);

    assertTrue(view.membershipStaged());
    assertEquals(List.of(runtimeB, runtimeC), view.members());
  }

  @Test
  void stagedGroupReturnsNoMembersForNonGroupRuntime() {
    Fixture fixture = new Fixture();
    StagingService.StagedGroup view = fixture.service.stagedGroup(fixture.runtime, "1", ALICE);
    assertTrue(view.members().isEmpty());
    assertFalse(view.membershipStaged());
  }

  @Test
  void stagedGroupMemberViewSkipsMembersOutsideTheSessionAndServesIncludedOnes() {
    Fixture fixture = new Fixture();
    when(fixture.staging.findSessionByName("release"))
        .thenReturn(Optional.of(session(StagingDao.SESSION_OPEN, 0)));
    when(fixture.staging.hasRepository(1L, 1L)).thenReturn(false);
    assertTrue(fixture.service.getStagedContentForGroupMember(
        fixture.runtime, "release", "docs/a.bin", false, ALICE, "http://x").isEmpty());

    when(fixture.staging.hasRepository(1L, 1L)).thenReturn(true);
    when(fixture.runtime.rawContentDispositionOrDefault()).thenReturn("attachment");
    when(fixture.staging.findItem(1L, 1L, PersistenceHashes.pathHash("docs/a.bin")))
        .thenReturn(Optional.of(itemWithBlob(5L, "docs/a.bin", 11L, StagingDao.ITEM_ADD)));
    when(fixture.assets.findBlobById(11L))
        .thenReturn(Optional.of(fixture.blob(11L, "a".repeat(64), 5L)));
    Optional<RepositoryResponse> served = fixture.service.getStagedContentForGroupMember(
        fixture.runtime, "release", "docs/a.bin", false, ALICE, "http://x");
    assertTrue(served.isPresent());
    assertEquals(200, served.get().status());

    when(fixture.staging.findSessionByName("release"))
        .thenReturn(Optional.of(session(StagingDao.SESSION_FAILED, 0)));
    assertThrows(
        com.github.klboke.kkrepo.server.runtime.RepositoryExceptions.NotFoundException.class,
        () -> fixture.service.getStagedContentForGroupMember(
            fixture.runtime, "release", "docs/a.bin", false, ALICE, "http://x"));
  }

  @Test
  void liveGroupMemberReadServesHostedRawContentAndSkipsOtherMembers() {
    Fixture fixture = new Fixture();
    when(fixture.rawHosted.get(fixture.runtime, "docs/a.bin", false))
        .thenReturn(RepositoryResponse.ok(
            new java.io.ByteArrayInputStream(new byte[] {1}), 1, "text/plain", "etag",
            Instant.EPOCH));
    Optional<RepositoryResponse> live =
        fixture.service.liveGroupMemberRead(fixture.runtime, "docs/a.bin", false);
    assertTrue(live.isPresent());
    assertEquals(200, live.get().status());

    when(fixture.runtime.format()).thenReturn(RepositoryFormat.MAVEN2);
    assertTrue(fixture.service.liveGroupMemberRead(
        fixture.runtime, "docs/a.bin", false).isEmpty());

    when(fixture.runtime.format()).thenReturn(RepositoryFormat.RAW);
    when(fixture.rawHosted.get(fixture.runtime, "docs/a.bin", false))
        .thenThrow(new com.github.klboke.kkrepo.server.runtime.RepositoryExceptions
            .NotFoundException("gone"))
        .thenThrow(new com.github.klboke.kkrepo.server.runtime.RepositoryExceptions
            .BadUpstreamException("down"))
        .thenThrow(new com.github.klboke.kkrepo.server.runtime.RepositoryExceptions
            .MethodNotAllowed("no"));
    assertTrue(fixture.service.liveGroupMemberRead(
        fixture.runtime, "docs/a.bin", false).isEmpty());
    assertTrue(fixture.service.liveGroupMemberRead(
        fixture.runtime, "docs/a.bin", false).isEmpty());
    assertTrue(fixture.service.liveGroupMemberRead(
        fixture.runtime, "docs/a.bin", false).isEmpty());
  }

  @Test
  void promotionAppliesAStagedGroupAddAndReportsIt() {
    Fixture fixture = new Fixture();
    fixture.session.set(session(StagingDao.SESSION_PREFLIGHTED, 2));
    RepositoryRecord group = groupRepository(9L, "raw-group", RepositoryFormat.RAW);
    StagingGroupChangeRecord change = groupChange(5L, 9L, 1L, StagingDao.GROUP_ADD);
    StagingPromotionRecord promotion = new StagingPromotionRecord(
        5L, 1L, StagingDao.PROMOTION_PREFLIGHT, null, manifest(List.of(), List.of(change)),
        Map.of("promotable", true), null, null, Instant.now());
    when(fixture.staging.listItems(1L)).thenReturn(List.of());
    when(fixture.staging.listGroupChanges(1L)).thenReturn(List.of(change));
    when(fixture.staging.lockPromotion(5L)).thenReturn(Optional.of(promotion));
    when(fixture.staging.findLatestPromotion(1L)).thenReturn(Optional.of(promotion));
    when(fixture.staging.lockRepositories(any())).thenReturn(List.of(9L, 1L));
    when(fixture.repositories.findById(9L)).thenReturn(Optional.of(group));
    when(fixture.repositories.findById(1L)).thenReturn(Optional.of(fixture.repository));
    when(fixture.runtimes.resolve(group)).thenReturn(Optional.of(fixture.runtime));
    when(fixture.runtimes.resolve(fixture.repository)).thenReturn(Optional.of(fixture.runtime));
    when(fixture.repositories.listMembers(9L)).thenReturn(List.of());

    StagingService.StagingReport report = fixture.service.promote(1L, ALICE, "127.0.0.1");

    assertTrue(report.promotable());
    assertEquals(StagingDao.PROMOTION_SUCCEEDED, report.state());
    assertEquals("add", report.items().get(0).get("result"));
    assertEquals(9L, report.items().get(0).get("groupRepositoryId"));
    assertEquals(1L, report.items().get(0).get("memberRepositoryId"));
    verify(fixture.repositoryService).replaceMembers("raw-group", List.of("raw"));
    verify(fixture.staging).updateGroupChangeStatus(5L, StagingDao.GROUP_PROMOTED);
    assertEquals(StagingDao.SESSION_PROMOTED, fixture.session.get().state());
  }

  @Test
  void promotionAppliesGroupRemovalsAndReportsUnchangedMembership() {
    Fixture fixture = new Fixture();
    fixture.session.set(session(StagingDao.SESSION_PREFLIGHTED, 2));
    RepositoryRecord group = groupRepository(9L, "raw-group", RepositoryFormat.RAW);
    StagingGroupChangeRecord add = groupChange(5L, 9L, 1L, StagingDao.GROUP_ADD);
    StagingGroupChangeRecord remove = groupChange(6L, 9L, 1L, StagingDao.GROUP_REMOVE);
    StagingPromotionRecord promotion = new StagingPromotionRecord(
        5L, 1L, StagingDao.PROMOTION_PREFLIGHT, null,
        manifest(List.of(), List.of(add, remove)),
        Map.of("promotable", true), null, null, Instant.now());
    when(fixture.staging.listItems(1L)).thenReturn(List.of());
    when(fixture.staging.listGroupChanges(1L)).thenReturn(List.of(add, remove));
    when(fixture.staging.lockPromotion(5L)).thenReturn(Optional.of(promotion));
    when(fixture.staging.findLatestPromotion(1L)).thenReturn(Optional.of(promotion));
    when(fixture.staging.lockRepositories(any())).thenReturn(List.of(9L, 1L));
    when(fixture.repositories.findById(9L)).thenReturn(Optional.of(group));
    when(fixture.repositories.findById(1L)).thenReturn(Optional.of(fixture.repository));
    when(fixture.runtimes.resolve(group)).thenReturn(Optional.of(fixture.runtime));
    when(fixture.runtimes.resolve(fixture.repository)).thenReturn(Optional.of(fixture.runtime));
    when(fixture.repositories.listMembers(9L)).thenReturn(List.of(fixture.repository));

    StagingService.StagingReport report = fixture.service.promote(1L, ALICE, "127.0.0.1");

    assertEquals(List.of("unchanged", "remove"),
        report.items().stream().map(row -> row.get("result")).toList());
    // A removal records the member's original position for the compensation session.
    assertEquals(0, report.items().get(1).get("priorPosition"));
    // The redundant ADD is not written back; the REMOVE empties the group.
    verify(fixture.repositoryService).replaceMembers("raw-group", List.of());
    verify(fixture.staging).updateGroupChangeStatus(5L, StagingDao.GROUP_PROMOTED);
    verify(fixture.staging).updateGroupChangeStatus(6L, StagingDao.GROUP_PROMOTED);
  }

  @Test
  void preflightReportsGroupValidationConflicts() {
    Fixture fixture = new Fixture();
    fixture.session.set(session(StagingDao.SESSION_FROZEN, 0));
    RepositoryRecord rawGroup = groupRepository(9L, "raw-group", RepositoryFormat.RAW);
    RepositoryRecord mavenGroup = groupRepository(10L, "maven-group", RepositoryFormat.MAVEN2);
    StagingGroupChangeRecord missing = groupChange(11L, 99L, 1L, StagingDao.GROUP_ADD);
    StagingGroupChangeRecord wrongFormat = groupChange(12L, 10L, 1L, StagingDao.GROUP_ADD);
    StagingGroupChangeRecord notPresent = groupChange(13L, 9L, 1L, StagingDao.GROUP_REMOVE);
    StagingGroupChangeRecord valid = groupChange(14L, 9L, 2L, StagingDao.GROUP_ADD);
    when(fixture.staging.listItems(1L)).thenReturn(List.of());
    when(fixture.staging.listGroupChanges(1L))
        .thenReturn(List.of(missing, wrongFormat, notPresent, valid));
    when(fixture.repositories.findById(9L)).thenReturn(Optional.of(rawGroup));
    when(fixture.repositories.findById(10L)).thenReturn(Optional.of(mavenGroup));
    when(fixture.repositories.findById(1L)).thenReturn(Optional.of(fixture.repository));
    when(fixture.repositories.findById(2L)).thenReturn(Optional.of(repository(2L, "raw2")));
    when(fixture.staging.insertPromotion(any())).thenReturn(7L);

    StagingService.StagingReport report = fixture.service.preflight(1L, ALICE, "127.0.0.1");

    assertFalse(report.promotable());
    assertTrue(report.error().contains("Group or member repository no longer exists"));
    assertTrue(report.error().contains("Group member format does not match"));
    assertTrue(report.error().contains("Member is not currently in the group"));
    verify(fixture.staging).updateGroupChangeStatus(11L, StagingDao.GROUP_CONFLICT);
    verify(fixture.staging).updateGroupChangeStatus(12L, StagingDao.GROUP_CONFLICT);
    verify(fixture.staging).updateGroupChangeStatus(13L, StagingDao.GROUP_CONFLICT);
    verify(fixture.staging).updateGroupChangeStatus(14L, StagingDao.GROUP_VALIDATED);
  }

  @Test
  void promotionRecordsThePreviousBlobOfAReplacedAsset() {
    Fixture fixture = new Fixture();
    String sha = "a".repeat(64);
    StagingItemRecord item = item(StagingDao.ITEM_REPLACE, sha, 5L, 11L);
    fixture.session.set(session(StagingDao.SESSION_PREFLIGHTED, 2));
    StagingPromotionRecord promotion = new StagingPromotionRecord(
        5L, 1L, StagingDao.PROMOTION_PREFLIGHT, null, manifest(List.of(item)),
        Map.of("promotable", true), null, null, Instant.now());
    when(fixture.staging.listItems(1L)).thenReturn(List.of(item));
    when(fixture.staging.hasRepository(1L, 1L)).thenReturn(true);
    when(fixture.staging.lockPromotion(5L)).thenReturn(Optional.of(promotion));
    when(fixture.staging.findLatestPromotion(1L)).thenReturn(Optional.of(promotion));
    when(fixture.staging.lockRepositories(any())).thenReturn(List.of(1L));
    when(fixture.repositories.findById(1L)).thenReturn(Optional.of(fixture.repository));
    when(fixture.runtimes.resolve(fixture.repository)).thenReturn(Optional.of(fixture.runtime));
    when(fixture.assets.lockLiveBlobById(11L)).thenReturn(Optional.of(fixture.blob(11L, sha, 5L)));
    when(fixture.assets.findBlobById(11L)).thenReturn(Optional.of(fixture.blob(11L, sha, 5L)));
    when(fixture.assets.findAssetByPath(1L, "docs/a.bin")).thenReturn(Optional.of(liveAsset(20L)));
    when(fixture.assets.findBlobById(20L))
        .thenReturn(Optional.of(fixture.blob(20L, "b".repeat(64), 5L)));

    StagingService.StagingReport report = fixture.service.promote(1L, ALICE, "127.0.0.1");

    Map<String, Object> row = report.items().get(0);
    assertEquals("replaced", row.get("result"));
    assertEquals(20L, row.get("previousAssetBlobId"));
    assertEquals(1L, row.get("previousBlobStoreId"));
    assertEquals("b".repeat(64), row.get("previousSha256"));
    assertEquals(5L, row.get("previousSize"));
    assertEquals("text/plain", row.get("previousContentType"));
    verify(fixture.rawHosted).linkInternalBlobWithComponentAtBrowsePath(
        eq(fixture.runtime), eq("docs/a.bin"), any(), any(), any(), any(), any(), any());
  }

  @Test
  void preflightClassifiesEveryItemValidationBranch() {
    StagingContentAdapter adapter = mock(StagingContentAdapter.class);
    when(adapter.supports(RepositoryFormat.RAW)).thenReturn(true);
    Fixture fixture = new Fixture(adapter);
    fixture.session.set(session(StagingDao.SESSION_FROZEN, 0));
    String shaA = "a".repeat(64);
    String shaB = "b".repeat(64);
    String shaC = "c".repeat(64);
    String shaD = "d".repeat(64);
    String shaE = "e".repeat(64);
    String shaF = "f".repeat(64);
    StagingItemRecord missingRepository =
        item(1L, 2L, "missing.bin", StagingDao.ITEM_ADD, shaA, 5L, 30L);
    StagingItemRecord notMember =
        item(2L, 3L, "not-member.bin", StagingDao.ITEM_ADD, shaA, 5L, 30L);
    StagingItemRecord unsupported =
        item(3L, 4L, "proxy.bin", StagingDao.ITEM_ADD, shaA, 5L, 30L);
    StagingItemRecord offline =
        item(4L, 5L, "offline.bin", StagingDao.ITEM_ADD, shaA, 5L, 30L);
    StagingItemRecord denied =
        item(5L, 6L, "denied.bin", StagingDao.ITEM_ADD, shaA, 5L, 30L);
    StagingItemRecord deletion =
        item(6L, 1L, "docs/gone.bin", StagingDao.ITEM_DELETE, null, null, null);
    StagingItemRecord noBlob =
        item(7L, 1L, "docs/no-blob.bin", StagingDao.ITEM_ADD, shaA, 5L, null);
    StagingItemRecord checksumMismatch =
        item(8L, 1L, "docs/checksum.bin", StagingDao.ITEM_ADD, shaA, 5L, 11L);
    StagingItemRecord storeMismatch =
        item(9L, 7L, "docs/store.bin", StagingDao.ITEM_ADD, shaC, 5L, 12L);
    StagingItemRecord adapterRejected =
        item(10L, 1L, "docs/adapter.bin", StagingDao.ITEM_ADD, shaA, 5L, 13L);
    StagingItemRecord liveSame =
        item(11L, 1L, "docs/live-same.bin", StagingDao.ITEM_ADD, shaD, 5L, 14L);
    StagingItemRecord liveDifferent =
        item(12L, 1L, "docs/live-diff.bin", StagingDao.ITEM_ADD, shaE, 5L, 15L);
    StagingItemRecord allowOnce =
        item(13L, 8L, "docs/allow-once.bin", StagingDao.ITEM_REPLACE, shaF, 5L, 16L);
    when(fixture.staging.listItems(1L)).thenReturn(List.of(
        missingRepository, notMember, unsupported, offline, denied, deletion, noBlob,
        checksumMismatch, storeMismatch, adapterRejected, liveSame, liveDifferent, allowOnce));
    when(fixture.staging.hasRepository(1L, 1L)).thenReturn(true);
    when(fixture.staging.hasRepository(1L, 4L)).thenReturn(true);
    when(fixture.staging.hasRepository(1L, 5L)).thenReturn(true);
    when(fixture.staging.hasRepository(1L, 6L)).thenReturn(true);
    when(fixture.staging.hasRepository(1L, 7L)).thenReturn(true);
    when(fixture.staging.hasRepository(1L, 8L)).thenReturn(true);
    when(fixture.repositories.findById(1L)).thenReturn(Optional.of(fixture.repository));
    // repository 2 is unknown; 3 is not part of the session; 4 is a proxy
    when(fixture.repositories.findById(3L)).thenReturn(Optional.of(repository(3L, "repo3")));
    when(fixture.repositories.findById(4L)).thenReturn(Optional.of(new RepositoryRecord(
        4L, "proxy", RepositoryFormat.RAW, RepositoryType.PROXY, "proxy", true,
        1L, null, null, null, null, "ALLOW", true, Map.of())));
    when(fixture.repositories.findById(5L))
        .thenReturn(Optional.of(hostedRepository(5L, "offline", "ALLOW", false, 1L)));
    when(fixture.repositories.findById(6L))
        .thenReturn(Optional.of(hostedRepository(6L, "denied", "DENY", true, 1L)));
    when(fixture.repositories.findById(7L))
        .thenReturn(Optional.of(hostedRepository(7L, "other-store", "ALLOW", true, 2L)));
    when(fixture.repositories.findById(8L))
        .thenReturn(Optional.of(hostedRepository(8L, "allow-once", "ALLOW_ONCE", true, 1L)));
    when(fixture.assets.lockLiveBlobById(11L))
        .thenReturn(Optional.of(fixture.blob(11L, shaB, 5L)));
    when(fixture.assets.lockLiveBlobById(12L))
        .thenReturn(Optional.of(fixture.blob(12L, shaC, 5L)));
    when(fixture.assets.lockLiveBlobById(13L))
        .thenReturn(Optional.of(fixture.blob(13L, shaA, 5L)));
    when(fixture.assets.lockLiveBlobById(14L))
        .thenReturn(Optional.of(fixture.blob(14L, shaD, 5L)));
    when(fixture.assets.lockLiveBlobById(15L))
        .thenReturn(Optional.of(fixture.blob(15L, shaE, 5L)));
    when(fixture.assets.lockLiveBlobById(16L))
        .thenReturn(Optional.of(fixture.blob(16L, shaF, 5L)));
    when(fixture.assets.findAssetByPath(1L, "docs/live-same.bin"))
        .thenReturn(Optional.of(liveAsset(21L)));
    when(fixture.assets.findBlobById(21L))
        .thenReturn(Optional.of(fixture.blob(21L, shaD, 5L)));
    when(fixture.assets.findAssetByPath(1L, "docs/live-diff.bin"))
        .thenReturn(Optional.of(liveAsset(22L)));
    when(fixture.assets.findBlobById(22L))
        .thenReturn(Optional.of(fixture.blob(22L, shaF, 5L)));
    when(fixture.assets.findAssetByPath(8L, "docs/allow-once.bin"))
        .thenReturn(Optional.of(liveAsset(23L)));
    when(adapter.validateItem(eq(fixture.repository), eq(adapterRejected), any()))
        .thenReturn("adapter rejected the item");
    when(fixture.staging.insertPromotion(any())).thenReturn(7L);

    StagingService.StagingReport report = fixture.service.preflight(1L, ALICE, "127.0.0.1");

    assertFalse(report.promotable());
    assertTrue(report.error().contains("Staged checksum no longer matches its blob"));
    verify(fixture.staging).updateItemStatus(6L, StagingDao.ITEM_VALIDATED);
    verify(fixture.staging).updateItemStatus(11L, StagingDao.ITEM_VALIDATED);
    for (long id : new long[] {1L, 2L, 3L, 4L, 5L, 7L, 8L, 9L, 10L, 12L, 13L}) {
      verify(fixture.staging).updateItemStatus(id, StagingDao.ITEM_CONFLICT);
    }
  }

  @Test
  void promotionCleansPreparedPayloadsWhenAStagedBlobDisappears() {
    Fixture fixture = new Fixture();
    fixture.session.set(session(StagingDao.SESSION_PREFLIGHTED, 2));
    StagingItemRecord deletion =
        item(1L, 1L, "docs/gone.bin", StagingDao.ITEM_DELETE, null, null, null);
    StagingItemRecord first =
        item(2L, 1L, "docs/a.bin", StagingDao.ITEM_ADD, "a".repeat(64), 5L, 11L);
    StagingItemRecord second =
        item(3L, 1L, "docs/b.bin", StagingDao.ITEM_ADD, "b".repeat(64), 5L, 12L);
    StagingPromotionRecord promotion = new StagingPromotionRecord(
        5L, 1L, StagingDao.PROMOTION_PREFLIGHT, null,
        manifest(List.of(deletion, first, second), List.of()),
        Map.of("promotable", true), null, null, Instant.now());
    when(fixture.staging.listItems(1L)).thenReturn(List.of(deletion, first, second));
    when(fixture.staging.lockPromotion(5L)).thenReturn(Optional.of(promotion));
    when(fixture.staging.findLatestPromotion(1L)).thenReturn(Optional.of(promotion));
    when(fixture.assets.findBlobById(11L))
        .thenReturn(Optional.of(fixture.blob(11L, "a".repeat(64), 5L)));
    when(fixture.assets.findBlobById(12L)).thenReturn(Optional.empty());

    org.springframework.web.server.ResponseStatusException error =
        assertThrows(
            org.springframework.web.server.ResponseStatusException.class,
            () -> fixture.service.promote(1L, ALICE, "127.0.0.1"));

    assertEquals(HttpStatus.CONFLICT, error.getStatusCode());
    assertTrue(String.valueOf(error.getReason())
        .contains("Staged blob is no longer available for docs/b.bin"));
    // The payload prepared for the first item is read and then cleaned up on failure.
    verify(fixture.blobStorage).get(any());
    verify(fixture.staging, never()).transitionSession(
        anyLong(), anyLong(), any(), eq(StagingDao.SESSION_PROMOTING), any(), any(), any());
  }

  @Test
  void promotionDelegatesToTheAdapterAndHandlesUnindexedItems() {
    StagingContentAdapter adapter = mock(StagingContentAdapter.class);
    when(adapter.supports(RepositoryFormat.RAW)).thenReturn(true);
    when(adapter.materializeBeforePromotion()).thenReturn(false);
    Fixture fixture = new Fixture(adapter);
    fixture.session.set(session(StagingDao.SESSION_PREFLIGHTED, 2));
    StagingItemRecord published =
        item(1L, 1L, "docs/a.bin", StagingDao.ITEM_ADD, "a".repeat(64), 5L, 11L);
    StagingItemRecord unindexed = withAttributes(
        item(2L, 1L, "docs/u.bin", StagingDao.ITEM_ADD, "b".repeat(64), 5L, 12L),
        Map.of(StagingComponents.UNINDEXED_ATTRIBUTE, true));
    StagingPromotionRecord promotion = new StagingPromotionRecord(
        5L, 1L, StagingDao.PROMOTION_PREFLIGHT, null,
        manifest(List.of(published, unindexed), List.of()),
        Map.of("promotable", true), null, null, Instant.now());
    when(fixture.staging.listItems(1L)).thenReturn(List.of(published, unindexed));
    when(fixture.staging.hasRepository(1L, 1L)).thenReturn(true);
    when(fixture.staging.lockPromotion(5L)).thenReturn(Optional.of(promotion));
    when(fixture.staging.findLatestPromotion(1L)).thenReturn(Optional.of(promotion));
    when(fixture.staging.lockRepositories(any())).thenReturn(List.of(1L));
    when(fixture.repositories.findById(1L)).thenReturn(Optional.of(fixture.repository));
    when(fixture.runtimes.resolve(fixture.repository)).thenReturn(Optional.of(fixture.runtime));
    when(fixture.assets.lockLiveBlobById(11L))
        .thenReturn(Optional.of(fixture.blob(11L, "a".repeat(64), 5L)));
    when(fixture.assets.lockLiveBlobById(12L))
        .thenReturn(Optional.of(fixture.blob(12L, "b".repeat(64), 5L)));
    when(adapter.promote(
        eq(fixture.runtime), eq(published), any(AssetBlobRecord.class),
        any(com.github.klboke.kkrepo.staging.StagingBlobSource.class), any(), any()))
        .thenReturn(Optional.of("published-by-adapter"));

    StagingService.StagingReport report = fixture.service.promote(1L, ALICE, "127.0.0.1");

    assertEquals(List.of("published-by-adapter", "added"),
        report.items().stream().map(row -> row.get("result")).toList());
    verify(adapter).promote(
        eq(fixture.runtime), eq(published), any(AssetBlobRecord.class),
        any(com.github.klboke.kkrepo.staging.StagingBlobSource.class), any(), any());
    verify(fixture.rawHosted).linkInternalBlobUnindexed(
        eq(fixture.runtime), eq("docs/u.bin"), any(), any(), any(), any());
  }

  @Test
  void aFailedPromotionWritesItsFailureReport() {
    Fixture fixture = new Fixture();
    StagingItemRecord item =
        item(3L, 1L, "docs/a.bin", StagingDao.ITEM_ADD, "a".repeat(64), 5L, 11L);
    Instant now = Instant.now();
    fixture.session.set(new StagingSessionRecord(
        1L, "release", StagingDao.SESSION_PREFLIGHTED, 2L, "Local", "alice", now, now,
        now, null, now.plus(1, ChronoUnit.DAYS), 5L, Map.of()));
    StagingPromotionRecord planned = new StagingPromotionRecord(
        5L, 1L, StagingDao.PROMOTION_PREFLIGHT, null, manifest(List.of(item)),
        Map.of("promotable", true), null, null, now);
    StagingPromotionRecord running = new StagingPromotionRecord(
        5L, 1L, StagingDao.PROMOTION_RUNNING, null, manifest(List.of(item)),
        Map.of("promotable", true), now, null, now);
    when(fixture.staging.listItems(1L)).thenReturn(List.of(item));
    when(fixture.staging.hasRepository(1L, 1L)).thenReturn(true);
    when(fixture.staging.lockPromotion(5L))
        .thenReturn(Optional.of(planned), Optional.of(planned), Optional.of(running));
    when(fixture.staging.lockRepositories(any())).thenReturn(List.of(1L));
    when(fixture.repositories.findById(1L)).thenReturn(Optional.of(fixture.repository));
    when(fixture.runtimes.resolve(fixture.repository)).thenReturn(Optional.of(fixture.runtime));
    when(fixture.assets.lockLiveBlobById(11L))
        .thenReturn(Optional.of(fixture.blob(11L, "a".repeat(64), 5L)));

    assertStatus(HttpStatus.CONFLICT, () -> fixture.service.promote(1L, ALICE, "127.0.0.1"));

    assertEquals(StagingDao.SESSION_FAILED, fixture.session.get().state());
    verify(fixture.staging).updatePromotion(
        eq(5L), eq(StagingDao.PROMOTION_FAILED), any(), any(), any(), any());
  }

  @Test
  void compensateInvertsGroupChangesAndSkipsUnchangedRows() {
    Fixture fixture = new Fixture();
    fixture.session.set(session(StagingDao.SESSION_PROMOTED, 4));
    Map<String, Object> unchanged = Map.of(
        "repositoryId", 1L, "path", "docs/a.bin", "action", StagingDao.ITEM_ADD,
        "result", "unchanged");
    Map<String, Object> groupAdd = Map.of(
        "groupRepositoryId", 9L, "memberRepositoryId", 1L,
        "action", StagingDao.GROUP_ADD, "result", "published");
    Map<String, Object> groupUnchanged = Map.of(
        "groupRepositoryId", 9L, "memberRepositoryId", 1L,
        "action", StagingDao.GROUP_REMOVE, "result", "unchanged");
    when(fixture.staging.findLatestPromotion(1L))
        .thenReturn(Optional.of(succeededPromotion(List.of(unchanged, groupAdd, groupUnchanged))));
    when(fixture.staging.insertSession(any())).thenReturn(12L);
    when(fixture.staging.listRepositories(1L)).thenReturn(List.of(
        new com.github.klboke.kkrepo.persistence.jdbc.api.model.StagingRepositoryRecord(
            1L, 1L, RepositoryFormat.RAW, Instant.now())));

    fixture.service.compensate(1L, ALICE, "127.0.0.1");

    verify(fixture.staging).addRepository(12L, 1L, "raw");
    org.mockito.ArgumentCaptor<StagingGroupChangeRecord> change =
        org.mockito.ArgumentCaptor.forClass(StagingGroupChangeRecord.class);
    verify(fixture.staging).upsertGroupChange(change.capture());
    assertEquals(StagingDao.GROUP_REMOVE, change.getValue().action());
    assertEquals(12L, change.getValue().sessionId());
    verify(fixture.staging, never()).tryInsertItem(any());
  }

  @Test
  void compensateRejectsAPromotionReportWithoutItems() {
    Fixture fixture = new Fixture();
    fixture.session.set(session(StagingDao.SESSION_PROMOTED, 4));
    when(fixture.staging.findLatestPromotion(1L)).thenReturn(Optional.of(
        new StagingPromotionRecord(
            9L, 1L, StagingDao.PROMOTION_SUCCEEDED, "fence", "a".repeat(64),
            Map.of("promotable", true), Instant.now(), Instant.now(), Instant.now())));

    assertStatus(HttpStatus.CONFLICT, () -> fixture.service.compensate(1L, ALICE, "127.0.0.1"));

    verify(fixture.staging, never()).insertSession(any());
  }

  @Test
  void compensateRejectsRowsWithoutTheDataNeededForTheInverse() {
    Fixture fixture = new Fixture();
    fixture.session.set(session(StagingDao.SESSION_PROMOTED, 4));
    when(fixture.staging.insertSession(any())).thenReturn(12L, 13L, 14L);
    when(fixture.repositories.findById(1L)).thenReturn(Optional.of(fixture.repository));

    when(fixture.staging.findLatestPromotion(1L)).thenReturn(Optional.of(
        succeededPromotion(List.of(Map.of(
            "repositoryId", 1L, "path", "docs/a.bin", "action", "MOVE",
            "result", "published")))));
    assertStatus(HttpStatus.CONFLICT, () -> fixture.service.compensate(1L, ALICE, "127.0.0.1"));

    when(fixture.staging.findLatestPromotion(1L)).thenReturn(Optional.of(
        succeededPromotion(List.of(Map.of(
            "repositoryId", 99L, "path", "docs/a.bin", "action", StagingDao.ITEM_ADD,
            "result", "published")))));
    assertStatus(HttpStatus.CONFLICT, () -> fixture.service.compensate(1L, ALICE, "127.0.0.1"));

    when(fixture.staging.findLatestPromotion(1L)).thenReturn(Optional.of(
        succeededPromotion(List.of(Map.of(
            "repositoryId", 1L, "path", "docs/a.bin", "action", StagingDao.ITEM_REPLACE,
            "result", "published")))));
    assertStatus(HttpStatus.CONFLICT, () -> fixture.service.compensate(1L, ALICE, "127.0.0.1"));
  }

  @Test
  void compensateHandlesInsertRacesAndBlobRetentionFailures() {
    Fixture fixture = new Fixture();
    fixture.session.set(session(StagingDao.SESSION_PROMOTED, 4));
    when(fixture.repositories.findById(1L)).thenReturn(Optional.of(fixture.repository));
    when(fixture.assets.findBlobById(20L))
        .thenReturn(Optional.of(fixture.blob(20L, "a".repeat(64), 5L)));
    Map<String, Object> deleteRow = Map.of(
        "repositoryId", 1L, "path", "docs/a.bin", "action", StagingDao.ITEM_DELETE,
        "result", "deleted", "previousAssetBlobId", 20L);
    when(fixture.staging.findLatestPromotion(1L))
        .thenReturn(Optional.of(succeededPromotion(List.of(deleteRow))));

    when(fixture.staging.tryInsertItem(any())).thenReturn(java.util.OptionalLong.empty());
    assertStatus(HttpStatus.CONFLICT, () -> fixture.service.compensate(1L, ALICE, "127.0.0.1"));

    when(fixture.staging.tryInsertItem(any())).thenReturn(java.util.OptionalLong.of(32L));
    when(fixture.blobReferences.retain(any(), anyLong(), anyLong())).thenReturn(false);
    assertStatus(HttpStatus.CONFLICT, () -> fixture.service.compensate(1L, ALICE, "127.0.0.1"));

    // A blob deleted from the catalogue is recovered by its recorded checksum.
    Map<String, Object> recoverRow = Map.of(
        "repositoryId", 1L, "path", "docs/b.bin", "action", StagingDao.ITEM_DELETE,
        "result", "deleted", "previousSha256", "b".repeat(64),
        "previousSize", 5L, "previousBlobStoreId", 1L);
    when(fixture.staging.findLatestPromotion(1L))
        .thenReturn(Optional.of(succeededPromotion(List.of(recoverRow))));
    when(fixture.assets.recoverDeletedBlobBySha256(1L, "b".repeat(64), 5L))
        .thenReturn(Optional.of(fixture.blob(21L, "b".repeat(64), 5L)));
    when(fixture.blobReferences.retain(any(), anyLong(), anyLong())).thenReturn(true);

    fixture.service.compensate(1L, ALICE, "127.0.0.1");

    verify(fixture.blobReferences).retain(
        eq(StagingServiceImpl.BLOB_OWNER_TYPE), eq(32L), eq(21L));
  }

  @Test
  void deleteItemByKeyUnstagesAnItemOfTheSession() {
    Fixture fixture = new Fixture();
    StagingItemRecord item = itemWithBlob(5L, "docs/a.bin", 11L, StagingDao.ITEM_ADD);
    when(fixture.staging.lockItem(5L)).thenReturn(Optional.of(item));

    assertEquals(1, fixture.service.deleteItemByKey("1", 5L, ALICE, "127.0.0.1"));

    verify(fixture.blobReferences).releaseOwner(StagingServiceImpl.BLOB_OWNER_TYPE, 5L);
    verify(fixture.staging).deleteItem(5L);

    when(fixture.staging.lockItem(99L)).thenReturn(Optional.empty());
    assertStatus(HttpStatus.NOT_FOUND,
        () -> fixture.service.deleteItemByKey("1", 99L, ALICE, "127.0.0.1"));
  }

  @Test
  void itemByKeyReturnsOnlyAnItemOfTheSession() {
    Fixture fixture = new Fixture();
    when(fixture.staging.findSessionByName("release"))
        .thenReturn(Optional.of(session(StagingDao.SESSION_OPEN, 0)));
    StagingItemRecord first = itemWithBlob(7L, "docs/a.bin", 11L, StagingDao.ITEM_ADD);
    StagingItemRecord second = itemWithBlob(8L, "docs/b.bin", 12L, StagingDao.ITEM_ADD);
    when(fixture.staging.listItems(1L)).thenReturn(List.of(first, second));

    assertEquals(8L, fixture.service.itemByKey("release", 8L, ALICE).orElseThrow().id());
    assertTrue(fixture.service.itemByKey("release", 99L, ALICE).isEmpty());
  }

  @Test
  void readStagedBodyServesTheBlobAndRejectsMissingContent() {
    Fixture fixture = new Fixture();
    assertThrows(
        com.github.klboke.kkrepo.server.runtime.RepositoryExceptions.NotFoundException.class,
        () -> fixture.service.readStagedBody(null));

    AssetBlobRecord blob = fixture.blob(11L, "a".repeat(64), 3L);
    org.junit.jupiter.api.Assertions.assertArrayEquals(
        new byte[] {1, 2, 3}, fixture.service.readStagedBody(blob));

    when(fixture.blobStorage.get(any())).thenReturn(Optional.empty());
    assertThrows(
        com.github.klboke.kkrepo.server.runtime.RepositoryExceptions.NotFoundException.class,
        () -> fixture.service.readStagedBody(blob));

    when(fixture.blobStorage.get(any())).thenReturn(Optional.of(new java.io.InputStream() {
      @Override
      public int read() throws java.io.IOException {
        throw new java.io.IOException("read failed");
      }
    }));
    assertThrows(
        java.io.UncheckedIOException.class, () -> fixture.service.readStagedBody(blob));
  }

  @Test
  void promotionRequiresApprovalByAnotherUser() {
    Fixture fixture = new Fixture();
    fixture.session.set(session(
        StagingDao.SESSION_PREFLIGHTED, 2, Map.of("approvalRequired", true)));

    assertStatus(HttpStatus.CONFLICT, () -> fixture.service.promote(1L, ALICE, "127.0.0.1"));

    fixture.session.set(session(
        StagingDao.SESSION_PREFLIGHTED, 2,
        Map.of("approvalRequired", true, "approvedByUserId", "alice")));
    assertStatus(HttpStatus.CONFLICT, () -> fixture.service.promote(1L, ALICE, "127.0.0.1"));
  }

  @Test
  void approveAndDeleteRejectUnknownSessions() {
    Fixture fixture = new Fixture();
    when(fixture.security.decide(eq(ALICE), eq("nexus:staging:admin")))
        .thenReturn(com.github.klboke.kkrepo.auth.AccessDecision.allow());
    when(fixture.staging.lockSession(99L)).thenReturn(Optional.empty());

    assertStatus(HttpStatus.NOT_FOUND, () -> fixture.service.delete(99L, ALICE, "127.0.0.1"));
    assertStatus(HttpStatus.NOT_FOUND, () -> fixture.service.approve(99L, ALICE, "127.0.0.1"));
  }

  @Test
  void promotionDeletesStagedItems() {
    Fixture fixture = new Fixture();
    fixture.session.set(session(StagingDao.SESSION_PREFLIGHTED, 2));
    StagingItemRecord gone =
        item(1L, 1L, "docs/gone.bin", StagingDao.ITEM_DELETE, null, null, null);
    StagingItemRecord absent =
        item(2L, 1L, "docs/absent.bin", StagingDao.ITEM_DELETE, null, null, null);
    StagingPromotionRecord promotion = new StagingPromotionRecord(
        5L, 1L, StagingDao.PROMOTION_PREFLIGHT, null,
        manifest(List.of(gone, absent), List.of()),
        Map.of("promotable", true), null, null, Instant.now());
    when(fixture.staging.listItems(1L)).thenReturn(List.of(gone, absent));
    when(fixture.staging.hasRepository(1L, 1L)).thenReturn(true);
    when(fixture.staging.lockPromotion(5L)).thenReturn(Optional.of(promotion));
    when(fixture.staging.findLatestPromotion(1L)).thenReturn(Optional.of(promotion));
    when(fixture.staging.lockRepositories(any())).thenReturn(List.of(1L));
    when(fixture.repositories.findById(1L)).thenReturn(Optional.of(fixture.repository));
    when(fixture.runtimes.resolve(fixture.repository)).thenReturn(Optional.of(fixture.runtime));
    when(fixture.rawHosted.deleteInternal(fixture.runtime, "docs/gone.bin"))
        .thenReturn(RepositoryResponse.noBody(200));
    when(fixture.rawHosted.deleteInternal(fixture.runtime, "docs/absent.bin"))
        .thenReturn(RepositoryResponse.noBody(404));

    StagingService.StagingReport report = fixture.service.promote(1L, ALICE, "127.0.0.1");

    assertEquals(List.of("already-absent", "deleted"),
        report.items().stream().map(row -> row.get("result")).toList());
  }

  @Test
  void promotionUsesTheAdapterToDeleteAStagedItem() {
    StagingContentAdapter adapter = mock(StagingContentAdapter.class);
    when(adapter.supports(RepositoryFormat.RAW)).thenReturn(true);
    Fixture fixture = new Fixture(adapter);
    fixture.session.set(session(StagingDao.SESSION_PREFLIGHTED, 2));
    StagingItemRecord item =
        item(1L, 1L, "docs/gone.bin", StagingDao.ITEM_DELETE, null, null, null);
    StagingPromotionRecord promotion = new StagingPromotionRecord(
        5L, 1L, StagingDao.PROMOTION_PREFLIGHT, null, manifest(List.of(item), List.of()),
        Map.of("promotable", true), null, null, Instant.now());
    when(fixture.staging.listItems(1L)).thenReturn(List.of(item));
    when(fixture.staging.hasRepository(1L, 1L)).thenReturn(true);
    when(fixture.staging.lockPromotion(5L)).thenReturn(Optional.of(promotion));
    when(fixture.staging.findLatestPromotion(1L)).thenReturn(Optional.of(promotion));
    when(fixture.staging.lockRepositories(any())).thenReturn(List.of(1L));
    when(fixture.repositories.findById(1L)).thenReturn(Optional.of(fixture.repository));
    when(fixture.runtimes.resolve(fixture.repository)).thenReturn(Optional.of(fixture.runtime));
    when(adapter.delete(fixture.runtime, "docs/gone.bin")).thenReturn(true);

    StagingService.StagingReport report = fixture.service.promote(1L, ALICE, "127.0.0.1");

    assertEquals("deleted", report.items().get(0).get("result"));
    verify(adapter).delete(fixture.runtime, "docs/gone.bin");
  }

  @Test
  void promotionReportsAnUnchangedAddWhenTheLiveAssetAlreadyMatches() {
    Fixture fixture = new Fixture();
    String sha = "a".repeat(64);
    StagingItemRecord item = item(3L, 1L, "docs/a.bin", StagingDao.ITEM_ADD, sha, 5L, 11L);
    fixture.session.set(session(StagingDao.SESSION_PREFLIGHTED, 2));
    StagingPromotionRecord promotion = new StagingPromotionRecord(
        5L, 1L, StagingDao.PROMOTION_PREFLIGHT, null, manifest(List.of(item)),
        Map.of("promotable", true), null, null, Instant.now());
    when(fixture.staging.listItems(1L)).thenReturn(List.of(item));
    when(fixture.staging.hasRepository(1L, 1L)).thenReturn(true);
    when(fixture.staging.lockPromotion(5L)).thenReturn(Optional.of(promotion));
    when(fixture.staging.findLatestPromotion(1L)).thenReturn(Optional.of(promotion));
    when(fixture.staging.lockRepositories(any())).thenReturn(List.of(1L));
    when(fixture.repositories.findById(1L)).thenReturn(Optional.of(fixture.repository));
    when(fixture.runtimes.resolve(fixture.repository)).thenReturn(Optional.of(fixture.runtime));
    when(fixture.assets.findBlobById(11L)).thenReturn(Optional.of(fixture.blob(11L, sha, 5L)));
    when(fixture.assets.lockLiveBlobById(11L)).thenReturn(Optional.of(fixture.blob(11L, sha, 5L)));
    when(fixture.assets.findAssetByPath(1L, "docs/a.bin")).thenReturn(Optional.of(liveAsset(20L)));
    when(fixture.assets.findBlobById(20L)).thenReturn(Optional.of(fixture.blob(20L, sha, 5L)));

    StagingService.StagingReport report = fixture.service.promote(1L, ALICE, "127.0.0.1");

    assertEquals("unchanged", report.items().get(0).get("result"));
  }

  @Test
  void promotionFailsWhenALiveAssetWithAnotherChecksumAppearsDuringApply() {
    Fixture fixture = new Fixture();
    String sha = "a".repeat(64);
    StagingItemRecord item = item(3L, 1L, "docs/a.bin", StagingDao.ITEM_ADD, sha, 5L, 11L);
    fixture.session.set(session(StagingDao.SESSION_PREFLIGHTED, 2));
    StagingPromotionRecord promotion = new StagingPromotionRecord(
        5L, 1L, StagingDao.PROMOTION_PREFLIGHT, null, manifest(List.of(item)),
        Map.of("promotable", true), null, null, Instant.now());
    when(fixture.staging.listItems(1L)).thenReturn(List.of(item));
    when(fixture.staging.hasRepository(1L, 1L)).thenReturn(true);
    when(fixture.staging.lockPromotion(5L)).thenReturn(Optional.of(promotion));
    when(fixture.staging.findLatestPromotion(1L)).thenReturn(Optional.of(promotion));
    when(fixture.staging.lockRepositories(any())).thenReturn(List.of(1L));
    when(fixture.repositories.findById(1L)).thenReturn(Optional.of(fixture.repository));
    when(fixture.runtimes.resolve(fixture.repository)).thenReturn(Optional.of(fixture.runtime));
    when(fixture.assets.findBlobById(11L)).thenReturn(Optional.of(fixture.blob(11L, sha, 5L)));
    when(fixture.assets.lockLiveBlobById(11L)).thenReturn(Optional.of(fixture.blob(11L, sha, 5L)));
    // Preflight sees no live asset and then the same checksum; the asset is replaced by
    // another payload only when the item is linked.
    when(fixture.assets.findAssetByPath(1L, "docs/a.bin"))
        .thenReturn(Optional.empty(), Optional.of(liveAsset(20L)),
            Optional.of(liveAsset(20L)), Optional.of(liveAsset(20L)));
    when(fixture.assets.findBlobById(20L))
        .thenReturn(Optional.of(fixture.blob(20L, sha, 5L)),
            Optional.of(fixture.blob(20L, sha, 5L)),
            Optional.of(fixture.blob(20L, "b".repeat(64), 5L)));

    assertStatus(HttpStatus.CONFLICT,
        () -> fixture.service.promote(1L, ALICE, "127.0.0.1"));
  }

  @Test
  void promotionRejectsAWritePolicyThatTurnedToDeny() {
    Fixture fixture = new Fixture();
    String sha = "a".repeat(64);
    StagingItemRecord item = item(3L, 1L, "docs/a.bin", StagingDao.ITEM_REPLACE, sha, 5L, 11L);
    fixture.session.set(session(StagingDao.SESSION_PREFLIGHTED, 2));
    StagingPromotionRecord promotion = new StagingPromotionRecord(
        5L, 1L, StagingDao.PROMOTION_PREFLIGHT, null, manifest(List.of(item)),
        Map.of("promotable", true), null, null, Instant.now());
    when(fixture.staging.listItems(1L)).thenReturn(List.of(item));
    when(fixture.staging.hasRepository(1L, 1L)).thenReturn(true);
    when(fixture.staging.lockPromotion(5L)).thenReturn(Optional.of(promotion));
    when(fixture.staging.findLatestPromotion(1L)).thenReturn(Optional.of(promotion));
    when(fixture.staging.lockRepositories(any())).thenReturn(List.of(1L));
    when(fixture.repositories.findById(1L)).thenReturn(Optional.of(fixture.repository));
    when(fixture.runtimes.resolve(fixture.repository)).thenReturn(Optional.of(fixture.runtime));
    when(fixture.assets.findBlobById(11L)).thenReturn(Optional.of(fixture.blob(11L, sha, 5L)));
    when(fixture.assets.lockLiveBlobById(11L)).thenReturn(Optional.of(fixture.blob(11L, sha, 5L)));
    // The repository policy changed after preflight: applying the item must re-check it.
    when(fixture.runtime.writePolicy()).thenReturn("DENY");

    assertStatus(HttpStatus.CONFLICT,
        () -> fixture.service.promote(1L, ALICE, "127.0.0.1"));
  }

  @Test
  void promotionRejectsAWritePolicyThatTurnedToAllowOnce() {
    Fixture fixture = new Fixture();
    String sha = "a".repeat(64);
    StagingItemRecord item = item(3L, 1L, "docs/a.bin", StagingDao.ITEM_REPLACE, sha, 5L, 11L);
    fixture.session.set(session(StagingDao.SESSION_PREFLIGHTED, 2));
    StagingPromotionRecord promotion = new StagingPromotionRecord(
        5L, 1L, StagingDao.PROMOTION_PREFLIGHT, null, manifest(List.of(item)),
        Map.of("promotable", true), null, null, Instant.now());
    when(fixture.staging.listItems(1L)).thenReturn(List.of(item));
    when(fixture.staging.hasRepository(1L, 1L)).thenReturn(true);
    when(fixture.staging.lockPromotion(5L)).thenReturn(Optional.of(promotion));
    when(fixture.staging.findLatestPromotion(1L)).thenReturn(Optional.of(promotion));
    when(fixture.staging.lockRepositories(any())).thenReturn(List.of(1L));
    when(fixture.repositories.findById(1L)).thenReturn(Optional.of(fixture.repository));
    when(fixture.runtimes.resolve(fixture.repository)).thenReturn(Optional.of(fixture.runtime));
    when(fixture.assets.findBlobById(11L)).thenReturn(Optional.of(fixture.blob(11L, sha, 5L)));
    when(fixture.assets.lockLiveBlobById(11L)).thenReturn(Optional.of(fixture.blob(11L, sha, 5L)));
    when(fixture.runtime.writePolicy()).thenReturn("ALLOW", "ALLOW_ONCE");
    when(fixture.assets.findAssetByPath(1L, "docs/a.bin"))
        .thenReturn(Optional.empty(), Optional.empty(), Optional.of(liveAsset(20L)));

    assertStatus(HttpStatus.CONFLICT,
        () -> fixture.service.promote(1L, ALICE, "127.0.0.1"));
  }

  @Test
  void promotionFailsWhenTheStagedBlobDisappearsDuringApply() {
    Fixture fixture = new Fixture();
    String sha = "a".repeat(64);
    StagingItemRecord item = item(3L, 1L, "docs/a.bin", StagingDao.ITEM_ADD, sha, 5L, 11L);
    fixture.session.set(session(StagingDao.SESSION_PREFLIGHTED, 2));
    StagingPromotionRecord promotion = new StagingPromotionRecord(
        5L, 1L, StagingDao.PROMOTION_PREFLIGHT, null, manifest(List.of(item)),
        Map.of("promotable", true), null, null, Instant.now());
    when(fixture.staging.listItems(1L)).thenReturn(List.of(item));
    when(fixture.staging.hasRepository(1L, 1L)).thenReturn(true);
    when(fixture.staging.lockPromotion(5L)).thenReturn(Optional.of(promotion));
    when(fixture.staging.findLatestPromotion(1L)).thenReturn(Optional.of(promotion));
    when(fixture.staging.lockRepositories(any())).thenReturn(List.of(1L));
    when(fixture.repositories.findById(1L)).thenReturn(Optional.of(fixture.repository));
    when(fixture.runtimes.resolve(fixture.repository)).thenReturn(Optional.of(fixture.runtime));
    when(fixture.assets.findBlobById(11L)).thenReturn(Optional.of(fixture.blob(11L, sha, 5L)));
    // Present during both preflights, gone when the item is linked.
    when(fixture.assets.lockLiveBlobById(11L))
        .thenReturn(Optional.of(fixture.blob(11L, sha, 5L)),
            Optional.of(fixture.blob(11L, sha, 5L)), Optional.empty());

    assertStatus(HttpStatus.CONFLICT,
        () -> fixture.service.promote(1L, ALICE, "127.0.0.1"));
  }

  @Test
  void promotionRejectsAnAdapterItemWithoutAComponentProjection() {
    StagingContentAdapter adapter = mock(StagingContentAdapter.class);
    when(adapter.supports(RepositoryFormat.RAW)).thenReturn(true);
    Fixture fixture = new Fixture(adapter);
    String sha = "a".repeat(64);
    StagingItemRecord item = item(3L, 1L, "docs/a.bin", StagingDao.ITEM_ADD, sha, 5L, 11L);
    fixture.session.set(session(StagingDao.SESSION_PREFLIGHTED, 2));
    StagingPromotionRecord promotion = new StagingPromotionRecord(
        5L, 1L, StagingDao.PROMOTION_PREFLIGHT, null, manifest(List.of(item)),
        Map.of("promotable", true), null, null, Instant.now());
    when(fixture.staging.listItems(1L)).thenReturn(List.of(item));
    when(fixture.staging.hasRepository(1L, 1L)).thenReturn(true);
    when(fixture.staging.lockPromotion(5L)).thenReturn(Optional.of(promotion));
    when(fixture.staging.findLatestPromotion(1L)).thenReturn(Optional.of(promotion));
    when(fixture.staging.lockRepositories(any())).thenReturn(List.of(1L));
    when(fixture.repositories.findById(1L)).thenReturn(Optional.of(fixture.repository));
    when(fixture.runtimes.resolve(fixture.repository)).thenReturn(Optional.of(fixture.runtime));
    when(fixture.assets.findBlobById(11L)).thenReturn(Optional.of(fixture.blob(11L, sha, 5L)));
    when(fixture.assets.lockLiveBlobById(11L)).thenReturn(Optional.of(fixture.blob(11L, sha, 5L)));
    // The adapter neither promoted the item nor projected it into a component.
    when(adapter.promote(any(), any(), any(), any(), any(), any()))
        .thenReturn(Optional.empty());

    assertStatus(HttpStatus.CONFLICT,
        () -> fixture.service.promote(1L, ALICE, "127.0.0.1"));
  }

  @Test
  void createFiltersRepositoriesAndIssuesACredential() {
    Fixture fixture = new Fixture();
    StagingCredentialService credentials = mock(StagingCredentialService.class);
    fixture.service.setStagingCredentialService(credentials);
    when(fixture.staging.insertSession(any())).thenReturn(1L);
    when(fixture.repositories.findByName("raw")).thenReturn(Optional.of(fixture.repository));
    when(credentials.issue(any(), any()))
        .thenReturn(new StagingCredentialService.IssuedCredential("token-1", 9L));
    when(credentials.withToken(any(), any())).thenReturn(Map.of("stagingTokenId", 9L));
    when(fixture.staging.updateSessionMetadata(anyLong(), anyLong(), any(), any()))
        .thenReturn(true);

    StagingService.CreateResult result = fixture.service.createWithCredential(
        new StagingService.CreateSessionRequest(
            "release", java.util.Arrays.asList(null, " ", "raw", "raw"), null, 3, null, null),
        ALICE, "127.0.0.1");

    assertEquals("token-1", result.token());
    verify(fixture.staging).addRepository(1L, 1L, "raw");

    when(fixture.staging.updateSessionMetadata(anyLong(), anyLong(), any(), any()))
        .thenReturn(false);
    assertStatus(HttpStatus.CONFLICT, () -> fixture.service.createWithCredential(
        new StagingService.CreateSessionRequest("release", null, null, null, null, null),
        ALICE, "127.0.0.1"));

    assertStatus(HttpStatus.BAD_REQUEST,
        () -> fixture.service.create(null, ALICE, "127.0.0.1"));
  }

  @Test
  void anUploadInsertRaceReleasesTheWinnerAndRetainsTheUpload() {
    Fixture fixture = new Fixture();
    when(fixture.staging.hasRepository(1L, 1L)).thenReturn(true);
    when(fixture.rawHosted.storeStagedBlob(any(), any(), any(), any(), any(), any(), any()))
        .thenReturn(fixture.blob(11L, "a".repeat(64), 3L));
    when(fixture.assets.findAssetByPath(eq(1L), any())).thenReturn(Optional.empty());
    when(fixture.staging.findItem(eq(1L), eq(1L), any()))
        .thenReturn(Optional.empty(),
            Optional.of(itemWithBlob(21L, "docs/a.bin", 11L, StagingDao.ITEM_ADD)));
    when(fixture.staging.tryInsertItem(any())).thenReturn(java.util.OptionalLong.empty());
    when(fixture.blobReferences.retain(
        eq(StagingServiceImpl.UPLOAD_BLOB_OWNER_TYPE), anyLong(), anyLong())).thenReturn(true);
    when(fixture.blobReferences.retain(
        eq(StagingServiceImpl.BLOB_OWNER_TYPE), anyLong(), anyLong())).thenReturn(false);

    assertStatus(HttpStatus.CONFLICT, () -> fixture.service.putRaw(
        fixture.runtime, "1", "docs/a.bin",
        new java.io.ByteArrayInputStream(new byte[] {1}), " ", ALICE, "127.0.0.1"));

    verify(fixture.blobReferences)
        .releaseOwner(StagingServiceImpl.BLOB_OWNER_TYPE, 21L);
    org.mockito.ArgumentCaptor<StagingItemRecord> updated =
        org.mockito.ArgumentCaptor.forClass(StagingItemRecord.class);
    verify(fixture.staging).updateItem(updated.capture());
    // A blank upload content type falls back to the stored blob's type.
    assertEquals("text/plain", updated.getValue().contentType());
  }

  @Test
  void deleteRawUpdatesAnExistingStagedDeletion() {
    Fixture fixture = new Fixture();
    when(fixture.staging.hasRepository(1L, 1L)).thenReturn(true);
    when(fixture.staging.findItem(1L, 1L, PersistenceHashes.pathHash("docs/a.bin")))
        .thenReturn(Optional.of(itemWithBlob(5L, "docs/a.bin", 11L, StagingDao.ITEM_ADD)));
    when(fixture.assets.findAssetByPath(1L, "docs/a.bin"))
        .thenReturn(Optional.of(liveAsset(20L)));

    assertEquals(1, fixture.service.deleteRaw(
        fixture.runtime, "1", "docs/a.bin", ALICE, "127.0.0.1"));

    verify(fixture.blobReferences).releaseOwner(StagingServiceImpl.BLOB_OWNER_TYPE, 5L);
    verify(fixture.staging).updateItem(any());
  }

  @Test
  void deleteRawRecoversFromAnInsertRace() {
    Fixture fixture = new Fixture();
    when(fixture.staging.hasRepository(1L, 1L)).thenReturn(true);
    when(fixture.staging.findItem(1L, 1L, PersistenceHashes.pathHash("docs/b.bin")))
        .thenReturn(Optional.empty(),
            Optional.of(itemWithBlob(7L, "docs/b.bin", 12L, StagingDao.ITEM_ADD)));
    when(fixture.assets.findAssetByPath(1L, "docs/b.bin"))
        .thenReturn(Optional.of(liveAsset(20L)));
    when(fixture.staging.tryInsertItem(any())).thenReturn(java.util.OptionalLong.empty());

    assertEquals(1, fixture.service.deleteRaw(
        fixture.runtime, "1", "docs/b.bin", ALICE, "127.0.0.1"));

    verify(fixture.staging).tryInsertItem(any());
  }

  @Test
  void deleteRawRequiresAConcreteAdapterPath() {
    StagingContentAdapter adapter = mock(StagingContentAdapter.class);
    when(adapter.supports(RepositoryFormat.MAVEN2)).thenReturn(true);
    Fixture fixture = new Fixture(adapter);
    when(fixture.staging.hasRepository(1L, 1L)).thenReturn(true);
    when(fixture.runtime.format()).thenReturn(RepositoryFormat.MAVEN2);
    when(adapter.normalizePath("bad")).thenReturn(Optional.empty());

    assertThrows(
        com.github.klboke.kkrepo.server.runtime.RepositoryExceptions.BadRequestException.class,
        () -> fixture.service.deleteRaw(
            fixture.runtime, "1", "bad", ALICE, "127.0.0.1"));
  }

  @Test
  void credentialRotationRequiresTheServiceAndDetectsConcurrentChanges() {
    Fixture fixture = new Fixture();
    var unavailable = assertThrows(
        org.springframework.web.server.ResponseStatusException.class,
        () -> fixture.service.rotateCredential(1L, ALICE, "127.0.0.1"));
    assertEquals(HttpStatus.SERVICE_UNAVAILABLE, unavailable.getStatusCode());

    StagingCredentialService credentials = mock(StagingCredentialService.class);
    when(credentials.issue(any(), any())).thenReturn(
        new StagingCredentialService.IssuedCredential("token", 7L));
    when(credentials.withToken(any(), any())).thenReturn(Map.of());
    fixture.service.setStagingCredentialService(credentials);
    when(fixture.staging.updateSessionMetadata(anyLong(), anyLong(), any(), any()))
        .thenReturn(false);

    var conflict = assertThrows(
        org.springframework.web.server.ResponseStatusException.class,
        () -> fixture.service.rotateCredential(1L, ALICE, "127.0.0.1"));
    assertEquals(HttpStatus.CONFLICT, conflict.getStatusCode());
    verify(credentials).revoke(fixture.session.get());
  }

  @Test
  void rollbackIsCancel() {
    Fixture fixture = new Fixture();
    when(fixture.staging.listItems(1L)).thenReturn(List.of());

    assertEquals(StagingDao.SESSION_CANCELLED,
        fixture.service.rollback(1L, ALICE, "127.0.0.1").session().state());
  }

  @Test
  void updateValidatesExpiryAndDetectsConcurrentMetadataChanges() {
    Fixture fixture = new Fixture();

    var past = assertThrows(org.springframework.web.server.ResponseStatusException.class,
        () -> fixture.service.update(1L,
            new StagingService.UpdateSessionRequest(Instant.now().minusSeconds(60), null),
            ALICE, "127.0.0.1"));
    assertEquals(HttpStatus.BAD_REQUEST, past.getStatusCode());

    when(fixture.staging.updateSessionMetadata(anyLong(), anyLong(), any(), any()))
        .thenReturn(false);
    var conflict = assertThrows(org.springframework.web.server.ResponseStatusException.class,
        () -> fixture.service.update(1L,
            new StagingService.UpdateSessionRequest(null, Map.of("k", "v")),
            ALICE, "127.0.0.1"));
    assertEquals(HttpStatus.CONFLICT, conflict.getStatusCode());
  }

  @Test
  void closeCancelAndExpireReportLostRaces() {
    Fixture close = new Fixture();
    when(close.staging.transitionSession(anyLong(), anyLong(), any(), any(), any(), any(), any()))
        .thenReturn(false);
    assertEquals(HttpStatus.CONFLICT, assertThrows(
        org.springframework.web.server.ResponseStatusException.class,
        () -> close.service.close(1L, ALICE, "127.0.0.1")).getStatusCode());
    when(close.staging.listItems(1L)).thenReturn(List.of());
    assertEquals(HttpStatus.CONFLICT, assertThrows(
        org.springframework.web.server.ResponseStatusException.class,
        () -> close.service.cancel(1L, ALICE, "127.0.0.1")).getStatusCode());

    Fixture expire = new Fixture();
    expire.session.set(sessionWithExpiry(StagingDao.SESSION_OPEN, Instant.now().minusSeconds(60)));
    when(expire.staging.listItems(1L)).thenReturn(List.of(item(4L, "docs/a.bin")));
    when(expire.staging.transitionSession(anyLong(), anyLong(), any(), any(), any(), any(), any()))
        .thenReturn(false);
    assertFalse(expire.service.expire(1L));
    verify(expire.blobReferences).releaseOwner(StagingServiceImpl.BLOB_OWNER_TYPE, 4L);
  }

  @Test
  void emptySessionListsShortCircuit() {
    Fixture fixture = new Fixture();
    when(fixture.staging.listSessions(null, 10)).thenReturn(List.of());

    assertTrue(fixture.service.list(null, 10, ALICE).isEmpty());
  }

  @Test
  void itemsAreListedByNumericSessionIdAndKey() {
    Fixture fixture = new Fixture();
    when(fixture.staging.listItems(1L)).thenReturn(List.of(item(4L, "docs/a.bin")));

    assertEquals(1, fixture.service.items(1L, ALICE).size());
    assertEquals(1, fixture.service.itemsByKey("1", ALICE).size());
  }

  @Test
  void stagedContentReadsCoverTheFallbackBranches() {
    StagingContentAdapter adapter = mock(StagingContentAdapter.class);
    when(adapter.supports(RepositoryFormat.RAW)).thenReturn(true);
    Fixture fixture = new Fixture(adapter);
    when(fixture.staging.hasRepository(1L, 1L)).thenReturn(true);

    assertTrue(fixture.service.getStagedContent(
        fixture.runtime, "1", " ", false, ALICE).isEmpty());

    when(adapter.normalizePath("bad")).thenReturn(Optional.empty());
    assertTrue(fixture.service.getStagedContent(
        fixture.runtime, "1", "bad", false, ALICE).isEmpty());
    assertTrue(fixture.service.findStagedContent(
        fixture.runtime, "1", "bad", ALICE).isEmpty());

    when(adapter.normalizePath("ok")).thenReturn(Optional.of("ok"));
    when(fixture.staging.findItem(anyLong(), anyLong(), any())).thenReturn(Optional.empty());
    when(adapter.generatedMetadata(any(), anyLong(), eq("ok"),
        org.mockito.ArgumentMatchers.anyBoolean(), any())).thenReturn(Optional.empty());
    assertTrue(fixture.service.getStagedContent(
        fixture.runtime, "1", "ok", false, ALICE, "http://localhost/").isEmpty());
    assertTrue(fixture.service.findStagedContent(fixture.runtime, "1", "ok", ALICE).isEmpty());

    when(fixture.staging.findItem(anyLong(), anyLong(), any())).thenReturn(
        Optional.of(item(1L, 1L, "ok", StagingDao.ITEM_DELETE, null, null, null)));
    assertEquals(404, fixture.service.getStagedContent(
        fixture.runtime, "1", "ok", false, ALICE).orElseThrow().status());

    when(fixture.staging.findItem(anyLong(), anyLong(), any())).thenReturn(
        Optional.of(item(2L, 1L, "ok", StagingDao.ITEM_ADD, null, null, null)));
    assertEquals(404, fixture.service.getStagedContent(
        fixture.runtime, "1", "ok", false, ALICE).orElseThrow().status());
    assertEquals(null, fixture.service.findStagedContent(
        fixture.runtime, "1", "ok", ALICE).orElseThrow().blob());
  }

  @Test
  void groupMembershipCyclesAreRejected() {
    Fixture fixture = new Fixture();
    fixture.session.set(session(StagingDao.SESSION_FROZEN, 0));
    RepositoryRecord group = groupRepository(9L, "group", RepositoryFormat.RAW);
    RepositoryRecord member = groupRepository(10L, "member", RepositoryFormat.RAW);
    when(fixture.staging.listItems(1L)).thenReturn(List.of());
    when(fixture.staging.listGroupChanges(1L)).thenReturn(List.of(
        groupChange(11L, 9L, 10L, StagingDao.GROUP_ADD)));
    when(fixture.repositories.findById(9L)).thenReturn(Optional.of(group));
    when(fixture.repositories.findById(10L)).thenReturn(Optional.of(member));
    // The member already contains the group, so adding it back would create a cycle.
    when(fixture.repositories.listMembers(10L)).thenReturn(List.of(group));
    when(fixture.staging.insertPromotion(any())).thenReturn(7L);

    StagingService.StagingReport report = fixture.service.preflight(1L, ALICE, "127.0.0.1");

    assertFalse(report.promotable());
  }

  @Test
  void itemsAndItemsByKeyListTheItemsOfTheSession() {
    Fixture fixture = new Fixture();
    when(fixture.staging.listItems(1L)).thenReturn(List.of(item(5L, "docs/a.bin")));

    assertEquals(1, fixture.service.items(1L, ALICE).size());
    assertEquals(1, fixture.service.itemsByKey("1", ALICE).size());
  }

  @Test
  void groupChangesRejectACycleThroughANestedGroup() {
    Fixture fixture = new Fixture();
    RepositoryRecord group = groupRepository(10L, "outer", RepositoryFormat.RAW);
    RepositoryRecord member = groupRepository(20L, "inner", RepositoryFormat.RAW);
    when(fixture.repositories.findById(10L)).thenReturn(Optional.of(group));
    when(fixture.repositories.findById(20L)).thenReturn(Optional.of(member));
    // The member already contains itself (the visited guard must stop there) and a leaf
    // group with no members before it reaches the group being edited.
    when(fixture.repositories.listMembers(20L)).thenReturn(List.of(
        member, repository(30L, "leaf"), group));

    assertStatus(HttpStatus.BAD_REQUEST, () -> fixture.service.addGroupChange(
        1L, 10L, 20L, "ADD", null, ALICE, "127.0.0.1"));
  }

  @Test
  void putRequestStreamsTheRawBodyWhenNoAdapterIsInstalled() throws Exception {
    Fixture fixture = new Fixture();
    when(fixture.staging.hasRepository(1L, 1L)).thenReturn(true);
    when(fixture.rawHosted.storeStagedBlob(any(), any(), any(), any(), any(), any(), any()))
        .thenReturn(fixture.blob(11L, "a".repeat(64), 3L));
    when(fixture.blobReferences.retain(any(), anyLong(), anyLong())).thenReturn(true);
    when(fixture.staging.tryInsertItem(any())).thenReturn(java.util.OptionalLong.of(41L));
    MockHttpServletRequest request =
        new MockHttpServletRequest("PUT", "/repository/raw/docs/a.bin");
    request.setContent(new byte[] {1, 2, 3});
    request.setContentType("text/plain");

    StagingService.StagingWriteResult result = fixture.service.putRequest(
        fixture.runtime, "1", "docs/a.bin", request, ALICE, "127.0.0.1");

    assertEquals(41L, result.itemId());
  }

  @Test
  void stageExternalBlobRejectsAFormatWithoutAnAdapter() {
    Fixture fixture = new Fixture();
    when(fixture.staging.hasRepository(1L, 1L)).thenReturn(true);

    assertThrows(
        com.github.klboke.kkrepo.server.runtime.RepositoryExceptions.MethodNotAllowed.class,
        () -> fixture.service.stageExternalBlob(
            fixture.runtime, "1", "docs/a.bin", 11L, "text/plain", Map.of(),
            ALICE, "127.0.0.1"));
  }

  @Test
  void stageExternalBlobRejectsAnUnknownBlob() {
    StagingContentAdapter adapter = mock(StagingContentAdapter.class);
    when(adapter.supports(RepositoryFormat.RAW)).thenReturn(true);
    Fixture fixture = new Fixture(adapter);
    when(fixture.staging.hasRepository(1L, 1L)).thenReturn(true);

    assertThrows(
        com.github.klboke.kkrepo.server.runtime.RepositoryExceptions.NotFoundException.class,
        () -> fixture.service.stageExternalBlob(
            fixture.runtime, "1", "docs/a.bin", 11L, "text/plain", Map.of(),
            ALICE, "127.0.0.1"));
  }

  @Test
  void stageDockerBlobStagesTheDockerDigestAttributes() {
    StagingContentAdapter adapter = mock(StagingContentAdapter.class);
    when(adapter.supports(RepositoryFormat.RAW)).thenReturn(true);
    Fixture fixture = new Fixture(adapter);
    when(fixture.staging.hasRepository(1L, 1L)).thenReturn(true);
    when(fixture.assets.findBlobById(11L))
        .thenReturn(Optional.of(fixture.blob(11L, "a".repeat(64), 3L)));
    when(fixture.staging.tryInsertItem(any())).thenReturn(java.util.OptionalLong.of(31L));
    when(fixture.blobReferences.retain(any(), anyLong(), anyLong())).thenReturn(true);

    StagingService.StagingWriteResult result = fixture.service.stageDockerBlob(
        fixture.runtime, "1", "sha256:abc", 11L, ALICE, "127.0.0.1");

    assertEquals(31L, result.itemId());
    org.mockito.ArgumentCaptor<StagingItemRecord> inserted =
        org.mockito.ArgumentCaptor.forClass(StagingItemRecord.class);
    verify(fixture.staging).tryInsertItem(inserted.capture());
    assertEquals("blob/sha256:abc", inserted.getValue().logicalPath());
    assertEquals(true, inserted.getValue().attributes().get("dockerBlob"));
    assertEquals("sha256:abc", inserted.getValue().attributes().get("dockerDigest"));
  }

  @Test
  void putRawStagesAReplacementForALiveAssetAndRejectsItUnderAllowOnce() {
    Fixture fixture = new Fixture();
    when(fixture.staging.hasRepository(1L, 1L)).thenReturn(true);
    when(fixture.rawHosted.storeStagedBlob(any(), any(), any(), any(), any(), any(), any()))
        .thenReturn(fixture.blob(11L, "a".repeat(64), 3L));
    when(fixture.blobReferences.retain(any(), anyLong(), anyLong())).thenReturn(true);
    when(fixture.assets.findAssetByPath(1L, "docs/a.bin"))
        .thenReturn(Optional.of(liveAsset(20L)));
    when(fixture.runtime.writePolicy()).thenReturn("ALLOW_ONCE");

    assertThrows(
        com.github.klboke.kkrepo.server.runtime.RepositoryExceptions.WritePolicyDenied.class,
        () -> fixture.service.putRaw(
            fixture.runtime, "1", "docs/a.bin",
            new java.io.ByteArrayInputStream(new byte[] {1, 2, 3}), "text/plain",
            ALICE, "127.0.0.1"));

    when(fixture.runtime.writePolicy()).thenReturn("ALLOW");
    when(fixture.staging.tryInsertItem(any())).thenReturn(java.util.OptionalLong.of(41L));

    StagingService.StagingWriteResult result = fixture.service.putRaw(
        fixture.runtime, "1", "docs/a.bin",
        new java.io.ByteArrayInputStream(new byte[] {1, 2, 3}), "text/plain",
        ALICE, "127.0.0.1");

    assertEquals(StagingDao.ITEM_REPLACE, result.action());
  }

  @Test
  void anUnnormalizableMultipartPathIsBudgetCheckedInsideTheLock() {
    StagingContentAdapter adapter = mock(StagingContentAdapter.class);
    when(adapter.supports(RepositoryFormat.MAVEN2)).thenReturn(true);
    Fixture fixture = new Fixture(adapter);
    when(fixture.staging.hasRepository(1L, 1L)).thenReturn(true);
    when(fixture.runtime.format()).thenReturn(RepositoryFormat.MAVEN2);
    when(adapter.normalizePath("upload")).thenReturn(Optional.empty());
    when(fixture.staging.countItems(1L)).thenReturn(100L);
    when(fixture.blobReferences.retain(any(), anyLong(), anyLong())).thenReturn(true);
    AssetBlobRecord blob = fixture.blob(11L, "a".repeat(64), 3L);
    when(adapter.stageRequest(eq(fixture.runtime), eq("upload"), any(), any(), any()))
        .thenReturn(Optional.of(new StagingContentAdapter.StagedUpload(
            blob, "docs/a.bin", "text/plain", Map.of())));
    MockHttpServletRequest request =
        new MockHttpServletRequest("POST", "/repository/maven/upload");

    // The admission check cannot normalize a multipart path, so the item budget is only
    // enforced once the session row is locked.
    assertStatus(HttpStatus.CONFLICT, () -> fixture.service.putRequest(
        fixture.runtime, "1", "upload", request, ALICE, "127.0.0.1"));
  }

  @Test
  void preflightRejectsAnEmptySessionAndAnOversizedItemList() {
    Fixture fixture = new Fixture();

    assertStatus(HttpStatus.CONFLICT, () -> fixture.service.preflight(1L, ALICE, "127.0.0.1"));

    List<StagingItemRecord> items = new java.util.ArrayList<>();
    for (int index = 0; index < 101; index++) {
      items.add(item(index + 1L, "docs/" + index + ".bin"));
    }
    when(fixture.staging.listItems(1L)).thenReturn(items);

    assertStatus(HttpStatus.CONFLICT, () -> fixture.service.preflight(1L, ALICE, "127.0.0.1"));
  }

  @Test
  void aPreflightThatLosesARaceDoesNotFreezeOrPublishItsReport() {
    // First the freeze of an open session is lost, then the transition that records the report.
    for (String state : List.of(StagingDao.SESSION_OPEN, StagingDao.SESSION_FROZEN)) {
      for (boolean conflicting : new boolean[] {false, true}) {
        Fixture fixture = new Fixture();
        String sha = "a".repeat(64);
        StagingItemRecord item = item(StagingDao.ITEM_ADD, sha, 5L, 11L);
        fixture.session.set(session(state, 0));
        when(fixture.staging.listItems(1L)).thenReturn(List.of(item));
        when(fixture.staging.hasRepository(1L, 1L)).thenReturn(!conflicting);
        when(fixture.repositories.findById(1L)).thenReturn(Optional.of(fixture.repository));
        when(fixture.assets.lockLiveBlobById(11L))
            .thenReturn(Optional.of(fixture.blob(11L, sha, 5L)));
        org.mockito.Mockito.doReturn(false).when(fixture.staging).transitionSession(
            anyLong(), anyLong(), any(), any(), any(), any(), any());

        assertStatus(HttpStatus.CONFLICT,
            () -> fixture.service.preflight(1L, ALICE, "127.0.0.1"));
        assertEquals(state, fixture.session.get().state());
      }
    }
  }

  @Test
  void preflightRejectsATerminalSession() {
    Fixture fixture = new Fixture();
    fixture.session.set(session(StagingDao.SESSION_PROMOTED, 3));

    assertStatus(HttpStatus.CONFLICT, () -> fixture.service.preflight(1L, ALICE, "127.0.0.1"));
  }

  @Test
  void stagedReadsRequireAnActiveSessionAMembershipAndAReadableFormat() {
    Fixture fixture = new Fixture();
    fixture.session.set(session(StagingDao.SESSION_CANCELLED, 2));

    assertThrows(
        com.github.klboke.kkrepo.server.runtime.RepositoryExceptions.NotFoundException.class,
        () -> fixture.service.getStagedContent(
            fixture.runtime, "1", "docs/a.bin", false, ALICE));

    fixture.session.set(session(StagingDao.SESSION_OPEN, 0));
    when(fixture.staging.hasRepository(1L, 1L)).thenReturn(false);

    assertThrows(
        com.github.klboke.kkrepo.server.runtime.RepositoryExceptions.NotFoundException.class,
        () -> fixture.service.getStagedContent(
            fixture.runtime, "1", "docs/a.bin", false, ALICE));

    when(fixture.staging.hasRepository(1L, 1L)).thenReturn(true);
    when(fixture.runtime.format()).thenReturn(RepositoryFormat.MAVEN2);

    assertThrows(
        com.github.klboke.kkrepo.server.runtime.RepositoryExceptions.MethodNotAllowed.class,
        () -> fixture.service.getStagedContent(
            fixture.runtime, "1", "docs/a.bin", false, ALICE));
  }

  @Test
  void stagedWritesRequireMembershipAndAFormatAdapter() {
    Fixture fixture = new Fixture();
    when(fixture.staging.hasRepository(1L, 1L)).thenReturn(false);

    assertStatus(HttpStatus.CONFLICT, () -> fixture.service.putRaw(
        fixture.runtime, "1", "docs/a.bin",
        new java.io.ByteArrayInputStream(new byte[] {1}), "text/plain",
        ALICE, "127.0.0.1"));

    when(fixture.staging.hasRepository(1L, 1L)).thenReturn(true);
    when(fixture.runtime.format()).thenReturn(RepositoryFormat.MAVEN2);

    assertThrows(
        com.github.klboke.kkrepo.server.runtime.RepositoryExceptions.MethodNotAllowed.class,
        () -> fixture.service.putRaw(
            fixture.runtime, "1", "docs/a.bin",
            new java.io.ByteArrayInputStream(new byte[] {1}), "text/plain",
            ALICE, "127.0.0.1"));
  }

  @Test
  void findStagedContentReturnsEmptyForUnresolvedRequestsAndKeepsAMissingBlob() {
    StagingContentAdapter adapter = mock(StagingContentAdapter.class);
    when(adapter.supports(RepositoryFormat.MAVEN2)).thenReturn(true);
    Fixture fixture = new Fixture(adapter);
    when(fixture.staging.hasRepository(1L, 1L)).thenReturn(true);

    // RAW has no installed adapter, so nothing can be resolved.
    assertTrue(fixture.service.findStagedContent(
        fixture.runtime, "1", "docs/a.bin", ALICE).isEmpty());

    when(fixture.runtime.format()).thenReturn(RepositoryFormat.MAVEN2);
    when(adapter.normalizePath("bad")).thenReturn(Optional.empty());
    assertTrue(fixture.service.findStagedContent(
        fixture.runtime, "1", "bad", ALICE).isEmpty());

    when(adapter.normalizePath("docs/a.bin")).thenReturn(Optional.of("docs/a.bin"));
    assertTrue(fixture.service.findStagedContent(
        fixture.runtime, "1", "docs/a.bin", ALICE).isEmpty());

    when(fixture.staging.findItem(1L, 1L, PersistenceHashes.pathHash("docs/a.bin")))
        .thenReturn(Optional.of(item(5L, "docs/a.bin")));
    Optional<StagingService.StagedContent> content = fixture.service.findStagedContent(
        fixture.runtime, "1", "docs/a.bin", ALICE);

    assertTrue(content.isPresent());
    assertEquals(null, content.get().blob());
  }

  @Test
  void getStagedContentReturns404ForAnItemWithoutABlob() {
    Fixture fixture = new Fixture();
    when(fixture.staging.hasRepository(1L, 1L)).thenReturn(true);
    when(fixture.staging.findItem(1L, 1L, PersistenceHashes.pathHash("docs/a.bin")))
        .thenReturn(Optional.of(item(5L, "docs/a.bin")));

    assertEquals(404, fixture.service.getStagedContent(
        fixture.runtime, "1", "docs/a.bin", false, ALICE).orElseThrow().status());

    when(fixture.staging.findItem(1L, 1L, PersistenceHashes.pathHash("docs/b.bin")))
        .thenReturn(Optional.of(itemWithBlob(6L, "docs/b.bin", 12L, StagingDao.ITEM_ADD)));
    when(fixture.assets.findBlobById(12L)).thenReturn(Optional.empty());

    assertEquals(404, fixture.service.getStagedContent(
        fixture.runtime, "1", "docs/b.bin", false, ALICE).orElseThrow().status());
  }

  @Test
  void getStagedContentRejectsABlankRawPath() {
    Fixture fixture = new Fixture();
    when(fixture.staging.hasRepository(1L, 1L)).thenReturn(true);

    assertTrue(fixture.service.getStagedContent(
        fixture.runtime, "1", "docs/", false, ALICE).isEmpty());
  }

  @Test
  void stagedResponseServesHeadAndStreamsTheBody() throws Exception {
    Fixture fixture = new Fixture();
    when(fixture.staging.hasRepository(1L, 1L)).thenReturn(true);
    when(fixture.runtime.rawContentDispositionOrDefault()).thenReturn("attachment");
    StagingItemRecord item = itemWithBlob(5L, "docs/a.bin", 11L, StagingDao.ITEM_ADD);
    when(fixture.staging.findItem(1L, 1L, PersistenceHashes.pathHash("docs/a.bin")))
        .thenReturn(Optional.of(item));
    when(fixture.assets.findBlobById(11L))
        .thenReturn(Optional.of(fixture.blob(11L, "a".repeat(64), 3L)));

    RepositoryResponse head = fixture.service.getStagedContent(
        fixture.runtime, "1", "docs/a.bin", true, ALICE).orElseThrow();
    assertEquals(200, head.status());
    assertEquals(3L, head.contentLength());

    RepositoryResponse body = fixture.service.getStagedContent(
        fixture.runtime, "1", "docs/a.bin", false, ALICE).orElseThrow();
    try (java.io.InputStream content = body.body()) {
      assertTrue(java.util.Arrays.equals(new byte[] {1, 2, 3}, content.readAllBytes()));
    }
  }

  @Test
  void supportsPublicationDelegatesToTheFormatAdapter() {
    StagingContentAdapter adapter = mock(StagingContentAdapter.class);
    when(adapter.supports(RepositoryFormat.MAVEN2)).thenReturn(true);
    when(adapter.supportsPublication("com/acme/a.jar")).thenReturn(true);
    Fixture fixture = new Fixture(adapter);

    assertTrue(fixture.service.supportsPublication(RepositoryFormat.MAVEN2, "com/acme/a.jar"));
    assertFalse(fixture.service.supportsPublication(RepositoryFormat.RAW, "docs/a.bin"));
  }

  @Test
  void rollbackCancelsTheSession() {
    Fixture fixture = new Fixture();

    fixture.service.rollback(1L, ALICE, "127.0.0.1");

    assertEquals(StagingDao.SESSION_CANCELLED, fixture.session.get().state());
  }

  @Test
  void updateRejectsAnExpiryInThePast() {
    Fixture fixture = new Fixture();

    assertStatus(HttpStatus.BAD_REQUEST, () -> fixture.service.update(
        1L,
        new StagingService.UpdateSessionRequest(Instant.now().minusSeconds(60), null),
        ALICE, "127.0.0.1"));
  }

  @Test
  void listReturnsEmptyWhenNoSessionMatches() {
    Fixture fixture = new Fixture();
    when(fixture.staging.listSessions(any(), org.mockito.ArgumentMatchers.anyInt()))
        .thenReturn(List.of());

    assertTrue(fixture.service.list(null, 10, ALICE).isEmpty());
  }

  @Test
  void reportReadsThePromotionPinnedOnTheSession() {
    Fixture fixture = new Fixture();
    Instant now = Instant.now();
    fixture.session.set(new StagingSessionRecord(
        1L, "release", StagingDao.SESSION_PROMOTED, 0, "Local", "alice", now, now, now, now,
        now.plus(1, ChronoUnit.DAYS), 5L, Map.of()));
    when(fixture.staging.findPromotion(5L))
        .thenReturn(Optional.of(succeededPromotion(List.of())));

    StagingService.StagingReport report = fixture.service.report(1L, ALICE);

    assertEquals(StagingDao.PROMOTION_SUCCEEDED, report.state());
  }

  @Test
  void expireReleasesItemsAndRevokesTheCredential() {
    Fixture fixture = new Fixture();
    fixture.session.set(sessionWithExpiry(
        StagingDao.SESSION_OPEN, Instant.now().minusSeconds(60)));
    when(fixture.staging.listItems(1L)).thenReturn(List.of(item(5L, "docs/a.bin")));
    StagingCredentialService credentials = mock(StagingCredentialService.class);
    fixture.service.setStagingCredentialService(credentials);

    assertTrue(fixture.service.expire(1L));

    verify(fixture.blobReferences).releaseOwner(StagingServiceImpl.BLOB_OWNER_TYPE, 5L);
    verify(fixture.staging).deleteItems(1L);
    verify(credentials).revoke(any());
  }

  /**
   * An abandoned failed promotion must not strand its staged blob references forever: the sweep
   * lists FAILED sessions past their deadline and expire() releases every item's blob owner.
   */
  @Test
  void sweepExpiresAnAbandonedFailedPromotionAndReleasesItsBlobReferences() {
    Fixture fixture = new Fixture();
    fixture.session.set(sessionWithExpiry(
        StagingDao.SESSION_FAILED, Instant.now().minusSeconds(3600)));
    when(fixture.staging.listItems(1L)).thenReturn(List.of(item(5L, "docs/a.bin")));

    assertTrue(fixture.service.expire(1L));

    verify(fixture.blobReferences).releaseOwner(StagingServiceImpl.BLOB_OWNER_TYPE, 5L);
    verify(fixture.staging).deleteItems(1L);
    verify(fixture.staging).transitionSession(
        eq(1L), eq(0L), anySet(), eq(StagingDao.SESSION_CANCELLED), isNull(), any(), isNull());
    assertFalse(fixture.service.expire(1L));
    verify(fixture.staging, times(1)).deleteItems(1L);
  }

  @Test
  void promotionRequiresAPreflightReport() {
    Fixture fixture = new Fixture();
    fixture.session.set(session(StagingDao.SESSION_PREFLIGHTED, 2));
    when(fixture.staging.listItems(1L)).thenReturn(List.of(item(5L, "docs/a.bin")));

    assertStatus(HttpStatus.CONFLICT, () -> fixture.service.promote(1L, ALICE, "127.0.0.1"));
  }

  @Test
  void promotionRejectsAnEmptySessionAndAChangedManifest() {
    Fixture fixture = new Fixture();
    fixture.session.set(session(StagingDao.SESSION_PREFLIGHTED, 2));

    assertStatus(HttpStatus.CONFLICT, () -> fixture.service.promote(1L, ALICE, "127.0.0.1"));

    when(fixture.staging.listItems(1L)).thenReturn(List.of(item(5L, "docs/a.bin")));
    when(fixture.staging.findLatestPromotion(1L)).thenReturn(Optional.of(
        new StagingPromotionRecord(
            5L, 1L, StagingDao.PROMOTION_PREFLIGHT, null, "f".repeat(64),
            Map.of("promotable", true), null, null, Instant.now())));

    assertStatus(HttpStatus.CONFLICT, () -> fixture.service.promote(1L, ALICE, "127.0.0.1"));
  }

  @Test
  void preparedPayloadsAreReopenedByTheAdapter() {
    StagingContentAdapter adapter = mock(StagingContentAdapter.class);
    when(adapter.supports(RepositoryFormat.RAW)).thenReturn(true);
    when(adapter.materializeBeforePromotion()).thenReturn(true);
    Fixture fixture = new Fixture(adapter);
    fixture.session.set(session(StagingDao.SESSION_PREFLIGHTED, 2));
    StagingItemRecord item =
        item(3L, 1L, "docs/a.bin", StagingDao.ITEM_ADD, "a".repeat(64), 3L, 11L);
    StagingPromotionRecord promotion = new StagingPromotionRecord(
        5L, 1L, StagingDao.PROMOTION_PREFLIGHT, null, manifest(List.of(item)),
        Map.of("promotable", true), null, null, Instant.now());
    when(fixture.staging.listItems(1L)).thenReturn(List.of(item));
    when(fixture.staging.hasRepository(1L, 1L)).thenReturn(true);
    when(fixture.staging.lockPromotion(5L)).thenReturn(Optional.of(promotion));
    when(fixture.staging.findLatestPromotion(1L)).thenReturn(Optional.of(promotion));
    when(fixture.staging.lockRepositories(any())).thenReturn(List.of(1L));
    when(fixture.repositories.findById(1L)).thenReturn(Optional.of(fixture.repository));
    when(fixture.runtimes.resolve(fixture.repository)).thenReturn(Optional.of(fixture.runtime));
    when(fixture.assets.findBlobById(11L))
        .thenReturn(Optional.of(fixture.blob(11L, "a".repeat(64), 3L)));
    when(fixture.assets.lockLiveBlobById(11L))
        .thenReturn(Optional.of(fixture.blob(11L, "a".repeat(64), 3L)));
    when(adapter.promote(
        eq(fixture.runtime), eq(item), any(AssetBlobRecord.class),
        any(com.github.klboke.kkrepo.staging.StagingBlobSource.class), any(), any()))
        .thenAnswer(invocation -> {
          com.github.klboke.kkrepo.staging.StagingBlobSource source = invocation.getArgument(3);
          try (java.io.InputStream content = source.open()) {
            assertEquals(3, content.readAllBytes().length);
          }
          return Optional.of("published");
        });

    StagingService.StagingReport report = fixture.service.promote(1L, ALICE, "127.0.0.1");

    assertEquals("published", report.items().get(0).get("result"));
  }

  @Test
  void putRawUsesTheAdapterToStageTheBody() {
    StagingContentAdapter adapter = mock(StagingContentAdapter.class);
    when(adapter.supports(RepositoryFormat.RAW)).thenReturn(true);
    Fixture fixture = new Fixture(adapter);
    when(fixture.staging.hasRepository(1L, 1L)).thenReturn(true);
    when(fixture.blobReferences.retain(any(), anyLong(), anyLong())).thenReturn(true);
    when(fixture.staging.tryInsertItem(any())).thenReturn(java.util.OptionalLong.of(41L));
    AssetBlobRecord blob = fixture.blob(11L, "a".repeat(64), 3L);
    when(adapter.stage(
        eq(fixture.runtime), eq("docs/a.bin"), any(), eq("text/plain"), any(), any()))
        .thenReturn(new StagingContentAdapter.StagedUpload(
            blob, "docs/a.bin", "text/plain", Map.of()));

    StagingService.StagingWriteResult result = fixture.service.putRaw(
        fixture.runtime, "1", "docs/a.bin",
        new java.io.ByteArrayInputStream(new byte[] {1, 2, 3}), "text/plain",
        ALICE, "127.0.0.1");

    assertEquals(41L, result.itemId());
    verify(adapter).stage(
        eq(fixture.runtime), eq("docs/a.bin"), any(), eq("text/plain"), any(), any());
  }

  @Test
  void groupChangeRejectsAnUnknownActionAndAnUnknownGroup() {
    Fixture fixture = new Fixture();

    assertStatus(HttpStatus.BAD_REQUEST, () -> fixture.service.addGroupChange(
        1L, 10L, 20L, null, null, ALICE, "127.0.0.1"));

    assertStatus(HttpStatus.NOT_FOUND, () -> fixture.service.addGroupChange(
        1L, 10L, 20L, "ADD", null, ALICE, "127.0.0.1"));
  }

  @Test
  void removeRepositoryRejectsARepositoryWithStagedItems() {
    Fixture fixture = new Fixture();
    when(fixture.staging.listItems(1L))
        .thenReturn(List.of(itemWithBlob(5L, "docs/a.bin", 11L, StagingDao.ITEM_ADD)));

    assertStatus(HttpStatus.CONFLICT, () -> fixture.service.removeRepository(
        1L, 1L, ALICE, "127.0.0.1"));
  }

  @Test
  void updateReplacesOrKeepsMetadataDependingOnTheRequest() {
    Fixture fixture = new Fixture();
    when(fixture.staging.updateSessionMetadata(anyLong(), anyLong(), any(), any()))
        .thenReturn(true);
    Instant expiresAt = Instant.now().plusSeconds(3600);

    fixture.service.update(1L,
        new StagingService.UpdateSessionRequest(expiresAt, Map.of("team", "core")),
        ALICE, "127.0.0.1");

    verify(fixture.staging).updateSessionMetadata(
        eq(1L), eq(0L), eq(expiresAt), eq(Map.of("team", "core")));

    Instant now = Instant.now();
    fixture.session.set(new StagingSessionRecord(
        1L, "release", StagingDao.SESSION_OPEN, 0, "Local", "alice", now, now, null, null,
        now.plus(1, ChronoUnit.DAYS), null, null));
    fixture.service.update(1L, null, ALICE, "127.0.0.1");

    verify(fixture.staging).updateSessionMetadata(eq(1L), eq(0L), any(), eq(Map.of()));
  }

  @Test
  void promotionRejectsAStagedBlobWhoseSizeChanged() {
    Fixture fixture = new Fixture();
    fixture.session.set(session(StagingDao.SESSION_PREFLIGHTED, 2));
    StagingItemRecord item =
        item(3L, 1L, "docs/a.bin", StagingDao.ITEM_ADD, "a".repeat(64), 5L, 11L);
    StagingPromotionRecord promotion = new StagingPromotionRecord(
        5L, 1L, StagingDao.PROMOTION_PREFLIGHT, null, manifest(List.of(item)),
        Map.of("promotable", true), null, null, Instant.now());
    when(fixture.staging.listItems(1L)).thenReturn(List.of(item));
    when(fixture.staging.findLatestPromotion(1L)).thenReturn(Optional.of(promotion));
    when(fixture.assets.findBlobById(11L))
        .thenReturn(Optional.of(fixture.blob(11L, "a".repeat(64), 6L)));

    assertStatus(HttpStatus.CONFLICT, () -> fixture.service.promote(1L, ALICE, "127.0.0.1"));
  }

  @Test
  void compensationInvertsAGroupRemovalAndParsesStringIdentifiers() {
    Fixture fixture = new Fixture();
    fixture.session.set(session(StagingDao.SESSION_PROMOTED, 4));
    Map<String, Object> groupRemove = Map.of(
        "groupRepositoryId", "9", "memberRepositoryId", "not-a-number",
        "action", StagingDao.GROUP_REMOVE, "result", "removed");
    when(fixture.staging.findLatestPromotion(1L))
        .thenReturn(Optional.of(succeededPromotion(List.of(groupRemove))));
    when(fixture.staging.insertSession(any())).thenReturn(12L);

    fixture.service.compensate(1L, ALICE, "127.0.0.1");

    org.mockito.ArgumentCaptor<StagingGroupChangeRecord> change =
        org.mockito.ArgumentCaptor.forClass(StagingGroupChangeRecord.class);
    verify(fixture.staging).upsertGroupChange(change.capture());
    assertEquals(StagingDao.GROUP_ADD, change.getValue().action());
    assertEquals(9L, change.getValue().groupRepositoryId());
    assertEquals(-1L, change.getValue().memberRepositoryId());
  }

  @Test
  void stagedAdapterReadsFallBackToGeneratedMetadataWithoutAnItem() {
    StagingContentAdapter adapter = mock(StagingContentAdapter.class);
    when(adapter.supports(RepositoryFormat.MAVEN2)).thenReturn(true);
    Fixture fixture = new Fixture(adapter);
    when(fixture.staging.hasRepository(1L, 1L)).thenReturn(true);
    when(fixture.runtime.format()).thenReturn(RepositoryFormat.MAVEN2);
    when(adapter.normalizePath("com/acme/maven-metadata.xml"))
        .thenReturn(Optional.of("com/acme/maven-metadata.xml"));
    when(adapter.generatedMetadata(
        fixture.runtime, 1L, "com/acme/maven-metadata.xml", false, null))
        .thenReturn(Optional.of(RepositoryResponse.noBody(200)));

    assertEquals(200, fixture.service.getStagedContent(
        fixture.runtime, "1", "com/acme/maven-metadata.xml", false, ALICE)
        .orElseThrow().status());
  }

  @Test
  void preflightTreatsALiveAssetWithoutABlobAsADifferentAsset() {
    Fixture fixture = new Fixture();
    fixture.session.set(session(StagingDao.SESSION_FROZEN, 0));
    String sha = "a".repeat(64);
    StagingItemRecord item = item(1L, 1L, "docs/a.bin", StagingDao.ITEM_ADD, sha, 5L, 11L);
    when(fixture.staging.listItems(1L)).thenReturn(List.of(item));
    when(fixture.staging.hasRepository(1L, 1L)).thenReturn(true);
    when(fixture.repositories.findById(1L)).thenReturn(Optional.of(fixture.repository));
    when(fixture.assets.lockLiveBlobById(11L))
        .thenReturn(Optional.of(fixture.blob(11L, sha, 5L)));
    when(fixture.assets.findAssetByPath(1L, "docs/a.bin")).thenReturn(Optional.of(
        new AssetRecord(
            9L, 1L, null, null, RepositoryFormat.RAW, "docs/a.bin",
            PersistenceHashes.pathHash("docs/a.bin"), "a.bin", "raw", "text/plain",
            5L, null, Instant.now(), Map.of())));
    when(fixture.staging.insertPromotion(any())).thenReturn(7L);

    StagingService.StagingReport report = fixture.service.preflight(1L, ALICE, "127.0.0.1");

    assertFalse(report.promotable());
    assertTrue(report.error().contains("different live asset"));
  }

  @Test
  void anAuditSinkFailureDoesNotAbortTheOperation() {
    Fixture fixture = new Fixture();
    org.mockito.Mockito.doThrow(new IllegalStateException("audit sink down"))
        .when(fixture.audit).insert(any());

    fixture.service.rollback(1L, ALICE, "127.0.0.1");

    assertEquals(StagingDao.SESSION_CANCELLED, fixture.session.get().state());
  }

  @Test
  void anAdapterThatSupportsNoFormatIsRejected() {
    StagingContentAdapter adapter = mock(StagingContentAdapter.class);

    assertThrows(IllegalStateException.class, () -> new Fixture(adapter));
  }

  @Test
  void promotionRejectsAConflictingGroupChange() {
    Fixture fixture = new Fixture();
    fixture.session.set(session(StagingDao.SESSION_PREFLIGHTED, 2,
        Map.of("approvalRequired", true, "approvedByUserId", "bob")));
    RepositoryRecord group = groupRepository(9L, "raw-group", RepositoryFormat.RAW);
    StagingGroupChangeRecord remove = groupChange(6L, 9L, 1L, StagingDao.GROUP_REMOVE);
    StagingPromotionRecord promotion = new StagingPromotionRecord(
        5L, 1L, StagingDao.PROMOTION_PREFLIGHT, null,
        manifest(List.of(), List.of(remove)), Map.of("promotable", true),
        null, null, Instant.now());
    when(fixture.staging.listItems(1L)).thenReturn(List.of());
    when(fixture.staging.listGroupChanges(1L)).thenReturn(List.of(remove));
    when(fixture.staging.findLatestPromotion(1L)).thenReturn(Optional.of(promotion));
    when(fixture.repositories.findById(9L)).thenReturn(Optional.of(group));
    when(fixture.repositories.findById(1L)).thenReturn(Optional.of(fixture.repository));
    when(fixture.repositories.listMembers(9L)).thenReturn(List.of());

    assertStatus(HttpStatus.CONFLICT, () -> fixture.service.promote(1L, ALICE, "127.0.0.1"));
  }

  private static StagingPromotionRecord succeededPromotion(List<Map<String, Object>> rows) {
    return new StagingPromotionRecord(
        9L, 1L, StagingDao.PROMOTION_SUCCEEDED, "fence", "a".repeat(64),
        Map.of("items", rows), Instant.now(), Instant.now(), Instant.now());
  }

  private static void assertStatus(
      HttpStatus expected, org.junit.jupiter.api.function.Executable call) {
    org.springframework.web.server.ResponseStatusException error =
        org.junit.jupiter.api.Assertions.assertThrows(
            org.springframework.web.server.ResponseStatusException.class, call);
    assertEquals(expected, error.getStatusCode());
  }

  private static StagingSessionRecord sessionOwnedBy(String user) {
    Instant now = Instant.now();
    return new StagingSessionRecord(
        1L, "release", StagingDao.SESSION_OPEN, 0, "Local", user, now, now, null, null,
        now.plus(1, ChronoUnit.DAYS), null, Map.of());
  }

  private static StagingItemRecord item(
      long id, RepositoryFormat format, String path, long blobId, String action) {
    Instant now = Instant.now();
    return new StagingItemRecord(
        id, 1L, 1L, format, path, PersistenceHashes.pathHash(path),
        action, "STAGED", 1L, blobId, "text/plain", 3L, null, null, null, path, null, null,
        Map.of(), now, now);
  }

  private static StagingItemRecord itemWithBlob(
      long id, String path, long blobId, String action) {
    Instant now = Instant.now();
    return new StagingItemRecord(
        id, 1L, 1L, RepositoryFormat.RAW, path, PersistenceHashes.pathHash(path),
        action, "STAGED", 1L, blobId, "text/plain", 3L, null, null, null, path, null, null,
        Map.of(), now, now);
  }

  private static RepositoryRecord groupRepository(
      long id, String name, RepositoryFormat format) {
    return new RepositoryRecord(
        id, name, format, RepositoryType.GROUP, name, true, 1L, null, null, null, null,
        "ALLOW", true, Map.of());
  }

  private static StagingGroupChangeRecord groupChange(
      long id, long groupId, long memberId, String action) {
    return new StagingGroupChangeRecord(
        id, 1L, groupId, memberId, action, null, StagingDao.GROUP_STAGED,
        Instant.now(), Instant.now());
  }

  private static StagingItemRecord item(
      long id,
      long repositoryId,
      String path,
      String action,
      String sha256,
      Long size,
      Long blobId) {
    Instant now = Instant.now();
    return new StagingItemRecord(
        id, 1L, repositoryId, RepositoryFormat.RAW, path, PersistenceHashes.pathHash(path),
        action, StagingDao.ITEM_STAGED, 1L, blobId, "text/plain", size, sha256, null, null,
        path, null, null, Map.of(), now, now);
  }

  private static StagingItemRecord withAttributes(
      StagingItemRecord item, Map<String, Object> attributes) {
    return new StagingItemRecord(
        item.id(), item.sessionId(), item.repositoryId(), item.format(), item.logicalPath(),
        item.logicalPathHash(), item.action(), item.status(), item.blobStoreId(),
        item.assetBlobId(), item.contentType(), item.size(), item.sha256(), item.md5(),
        item.sha1(), item.sourcePath(), item.expectedSha256(), item.expectedSize(),
        attributes, item.createdAt(), item.updatedAt());
  }

  private static RepositoryRecord hostedRepository(
      long id, String name, String writePolicy, boolean online, Long blobStoreId) {
    return new RepositoryRecord(
        id, name, RepositoryFormat.RAW, RepositoryType.HOSTED, name, online,
        blobStoreId, null, null, null, null, writePolicy, true, Map.of());
  }

  private static String manifest(
      List<StagingItemRecord> items, List<StagingGroupChangeRecord> groups) {
    StringBuilder value = new StringBuilder();
    items.stream()
        .sorted(java.util.Comparator.comparingLong(StagingItemRecord::repositoryId)
            .thenComparing(StagingItemRecord::logicalPath))
        .forEach(item -> value.append("item").append('\u0000')
            .append(item.repositoryId()).append('\u0000')
            .append(item.logicalPath()).append('\u0000')
            .append(item.action()).append('\u0000')
            .append(item.sha256() == null ? "" : item.sha256()).append('\u0000')
            .append(item.size() == null ? "" : item.size()).append('\n'));
    groups.stream()
        .sorted(java.util.Comparator.comparingLong(StagingGroupChangeRecord::groupRepositoryId)
            .thenComparingLong(StagingGroupChangeRecord::memberRepositoryId))
        .forEach(change -> value.append("group").append('\u0000')
            .append(change.groupRepositoryId()).append('\u0000')
            .append(change.memberRepositoryId()).append('\u0000')
            .append(change.action()).append('\u0000')
            .append(change.position() == null ? "" : change.position()).append('\n'));
    try {
      return java.util.HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
          .digest(value.toString().getBytes(StandardCharsets.UTF_8)));
    } catch (java.security.NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  private static StagingSessionRecord sessionWithExpiry(String state, Instant expiresAt) {
    Instant now = Instant.now();
    return new StagingSessionRecord(
        1L, "release", state, 0, "Local", "alice", now, now, null, null, expiresAt, null, Map.of());
  }

  private static StagingItemRecord item(long id, String path) {
    Instant now = Instant.now();
    return new StagingItemRecord(
        id, 1L, 1L, RepositoryFormat.RAW, path, PersistenceHashes.pathHash(path),
        "ADD", "STAGED", 1L, null, "text/plain", 3L, null, null, null, path, null, null,
        Map.of(), now, now);
  }

  private static final class Fixture {
    final StagingDao staging = mock(StagingDao.class);
    final RepositoryDao repositories = mock(RepositoryDao.class);
    final AssetDao assets = mock(AssetDao.class);
    final BlobReferenceDao blobReferences = mock(BlobReferenceDao.class);
    final RepositoryRuntimeRegistry runtimes = mock(RepositoryRuntimeRegistry.class);
    final RawHostedService rawHosted = mock(RawHostedService.class);
    final BlobStorageRegistry blobStorageRegistry = mock(BlobStorageRegistry.class);
    final com.github.klboke.kkrepo.core.BlobStorage blobStorage =
        mock(com.github.klboke.kkrepo.core.BlobStorage.class);
    final SecurityAuditDao audit = mock(SecurityAuditDao.class);
    final SecurityManagementService security = mock(SecurityManagementService.class);
    final RepositoryService repositoryService = mock(RepositoryService.class);
    final AtomicReference<StagingSessionRecord> session =
        new AtomicReference<>(session(StagingDao.SESSION_OPEN, 0));
    final RepositoryRecord repository = new RepositoryRecord(
        1L, "raw", RepositoryFormat.RAW, RepositoryType.HOSTED, "raw-hosted", true,
        1L, null, null, null, null, "ALLOW", true, Map.of());
    final RepositoryRuntime runtime = mock(RepositoryRuntime.class);
    final CountingTransactionManager transactions = new CountingTransactionManager();
    final StagingServiceImpl service;

    Fixture() {
      this(new StagingContentAdapter[0]);
    }

    Fixture(StagingContentAdapter... contentAdapters) {
      when(staging.lockSession(anyLong())).thenAnswer(invocation -> Optional.of(session.get()));
      when(staging.findSessionById(anyLong()))
          .thenAnswer(invocation -> Optional.of(session.get()));
      when(staging.transitionSession(
          anyLong(), anyLong(), any(), any(), any(), any(), any()))
          .thenAnswer(invocation -> {
            long id = invocation.getArgument(0);
            long revision = invocation.getArgument(1);
            java.util.Collection<String> allowed = invocation.getArgument(2);            String next = invocation.getArgument(3);
            StagingSessionRecord current = session.get();
            if (current.id() != id || current.revision() != revision
                || !allowed.contains(current.state())) {
              return false;
            }
            session.set(new StagingSessionRecord(
                current.id(), current.name(), next, current.revision() + 1,
                current.ownerSource(), current.ownerUserId(), current.createdAt(),
                current.openedAt(), invocation.getArgument(4), invocation.getArgument(5),
                current.expiresAt(), invocation.getArgument(6), current.attributes()));
            return true;
          });
      when(runtime.id()).thenReturn(1L);
      when(runtime.name()).thenReturn("raw");
      when(runtime.format()).thenReturn(RepositoryFormat.RAW);
      when(runtime.type()).thenReturn(RepositoryType.HOSTED);
      when(runtime.isHosted()).thenReturn(true);
      when(runtime.writePolicy()).thenReturn("ALLOW");
      when(security.decide(any(), any(String.class)))
          .thenReturn(com.github.klboke.kkrepo.auth.AccessDecision.deny("not admin"));
      when(blobStorageRegistry.forBlobStoreId(1L)).thenReturn(blobStorage);
      when(blobStorage.get(any())).thenAnswer(invocation ->
          Optional.of(new java.io.ByteArrayInputStream(new byte[] {1, 2, 3})));
      service = new StagingServiceImpl(
          staging, repositories, repositoryService, assets, blobReferences, runtimes, rawHosted,
          blobStorageRegistry, audit, security, List.of(contentAdapters), transactions, 100);
    }

    AssetBlobRecord blob(long id, String sha, long size) {
      Instant now = Instant.now();
      return new AssetBlobRecord(
          id, 1L, "blob-" + id, new byte[32], "objects/" + id, new byte[32],
          "d".repeat(40), sha, "c".repeat(32), size, "text/plain", "alice",
          "127.0.0.1", now, now, Map.of());
    }
  }

  private static RepositoryRecord repository(long id, String name) {
    return new RepositoryRecord(
        id, name, RepositoryFormat.RAW, RepositoryType.HOSTED, name, true,
        1L, null, null, null, null, "ALLOW", true, Map.of());
  }

  private static PlatformTransactionManager transactionManager() {
    return new CountingTransactionManager();
  }

  /**
   * Minimal platform transaction manager: real propagation and synchronization semantics without a
   * database, so a test can observe whether a transaction is active at a given moment.
   */
  private static final class CountingTransactionManager extends AbstractPlatformTransactionManager {
    @Override
    protected Object doGetTransaction() {
      return new Object();
    }

    @Override
    protected void doBegin(Object transaction, TransactionDefinition definition) {
    }

    @Override
    protected void doCommit(DefaultTransactionStatus status) {
    }

    @Override
    protected void doRollback(DefaultTransactionStatus status) {
    }
  }

  /** Wraps the service in the Spring transaction interceptor, as the container would. */
  private static StagingServiceImpl transactionalProxy(
      StagingServiceImpl target, PlatformTransactionManager transactions) {
    ProxyFactory factory = new ProxyFactory(target);
    factory.setProxyTargetClass(true);
    factory.addAdvice(new TransactionInterceptor(
        transactions, new AnnotationTransactionAttributeSource()));
    return (StagingServiceImpl) factory.getProxy();
  }

  /** One concurrent change that hits the session or its targets between planning and linking. */
  private enum ConcurrentChange {
    SESSION_TAKEN, SESSION_CANCELLED, SESSION_DELETED, REPOSITORY_LOCK_MISSING,
    REPOSITORY_DELETED, REPOSITORY_UNAVAILABLE, FINAL_TRANSITION_LOST
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.EnumSource(ConcurrentChange.class)
  void aPromotionThatLosesARaceRollsBackAndReportsTheConflict(ConcurrentChange change) {
    Fixture fixture = new Fixture();
    String sha = "a".repeat(64);
    StagingItemRecord item = item(3L, 1L, "docs/a.bin", StagingDao.ITEM_ADD, sha, 5L, 11L);
    fixture.session.set(session(StagingDao.SESSION_PREFLIGHTED, 2));
    StagingPromotionRecord promotion = new StagingPromotionRecord(
        5L, 1L, StagingDao.PROMOTION_PREFLIGHT, null, manifest(List.of(item)),
        Map.of("promotable", true), null, null, Instant.now());
    when(fixture.staging.listItems(1L)).thenReturn(List.of(item));
    when(fixture.staging.hasRepository(1L, 1L)).thenReturn(true);
    when(fixture.staging.lockPromotion(5L)).thenReturn(Optional.of(promotion));
    when(fixture.staging.findLatestPromotion(1L)).thenReturn(Optional.of(promotion));
    when(fixture.staging.lockRepositories(any())).thenReturn(List.of(1L));
    when(fixture.repositories.findById(1L)).thenReturn(Optional.of(fixture.repository));
    when(fixture.runtimes.resolve(fixture.repository)).thenReturn(Optional.of(fixture.runtime));
    when(fixture.assets.findBlobById(11L)).thenReturn(Optional.of(fixture.blob(11L, sha, 5L)));
    when(fixture.assets.lockLiveBlobById(11L)).thenReturn(Optional.of(fixture.blob(11L, sha, 5L)));

    // The change becomes visible once this request moved the session to PROMOTING.
    java.util.concurrent.atomic.AtomicBoolean promoting =
        new java.util.concurrent.atomic.AtomicBoolean();
    org.mockito.Mockito.doAnswer(call -> {
      String next = call.getArgument(3);
      if (next.equals(StagingDao.SESSION_PROMOTING)) {
        if (change == ConcurrentChange.SESSION_TAKEN) return false;
        promoting.set(true);
        fixture.session.set(session(change == ConcurrentChange.SESSION_CANCELLED
            ? StagingDao.SESSION_CANCELLED : StagingDao.SESSION_PROMOTING, 3));
        return true;
      }
      return !(next.equals(StagingDao.SESSION_PROMOTED)
          && change == ConcurrentChange.FINAL_TRANSITION_LOST);
    }).when(fixture.staging).transitionSession(
        anyLong(), anyLong(), any(), any(), any(), any(), any());
    when(fixture.staging.lockSession(1L)).thenAnswer(call ->
        promoting.get() && change == ConcurrentChange.SESSION_DELETED
            ? Optional.empty() : Optional.of(fixture.session.get()));
    if (change == ConcurrentChange.REPOSITORY_LOCK_MISSING) {
      when(fixture.staging.lockRepositories(any())).thenReturn(List.of());
    }
    when(fixture.repositories.findById(1L)).thenAnswer(call ->
        promoting.get() && change == ConcurrentChange.REPOSITORY_DELETED
            ? Optional.empty() : Optional.of(fixture.repository));
    when(fixture.runtimes.resolve(fixture.repository)).thenAnswer(call ->
        promoting.get() && change == ConcurrentChange.REPOSITORY_UNAVAILABLE
            ? Optional.empty() : Optional.of(fixture.runtime));

    assertStatus(change == ConcurrentChange.SESSION_DELETED
            ? HttpStatus.NOT_FOUND : HttpStatus.CONFLICT,
        () -> fixture.service.promote(1L, ALICE, "127.0.0.1"));

    if (change != ConcurrentChange.FINAL_TRANSITION_LOST) {
      org.mockito.Mockito.verifyNoInteractions(fixture.rawHosted);
      verify(fixture.staging, never()).updatePromotion(
          anyLong(), eq(StagingDao.PROMOTION_SUCCEEDED), any(), any(), any(), any());
    }
  }
}
