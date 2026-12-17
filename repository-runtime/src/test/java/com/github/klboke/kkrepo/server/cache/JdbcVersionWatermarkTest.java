package com.github.klboke.kkrepo.server.cache;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.github.klboke.kkrepo.persistence.jdbc.api.CacheVersionDao;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

class JdbcVersionWatermarkTest {
  @Test
  void aLateReadCannotBlockCommitOrRepopulateTheInvalidatedSlot() throws Exception {
    CacheVersionDao dao = mock(CacheVersionDao.class);
    var started = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    var counters = AssetMetadataVersions.counters(AssetMetadataVersions.repository(7));
    when(dao.select(counters)).thenAnswer(call -> {
      started.countDown();
      assertTrue(release.await(8, TimeUnit.SECONDS));
      return Map.of(counters.getFirst(), 1L);
    }).thenReturn(Map.of(counters.getFirst(), 2L));
    JdbcVersionWatermark watermark = new JdbcVersionWatermark(dao, 60);
    try (var workers = Executors.newFixedThreadPool(2)) {
      var olderRead = workers.submit(() -> watermark.currentAssetVersion(7));
      try {
        assertTrue(started.await(5, TimeUnit.SECONDS));
        workers.submit(() -> {
          TransactionSynchronizationManager.initSynchronization();
          try {
            watermark.bump(AssetMetadataVersions.stripe(AssetMetadataVersions.repository(7), "a.jar"));
            TransactionSynchronizationManager.getSynchronizations().forEach(sync ->
                sync.afterCompletion(TransactionSynchronization.STATUS_COMMITTED));
          } finally {
            TransactionSynchronizationManager.clearSynchronization();
          }
        }).get(5, TimeUnit.SECONDS);
        assertEquals(2L, watermark.currentAssetVersion(7));
      } finally {
        release.countDown();
      }
      assertEquals(1L, olderRead.get(5, TimeUnit.SECONDS));
      assertEquals(2L, watermark.currentAssetVersion(7));
      verify(dao, times(2)).select(counters);
    }
  }

  @Test
  void durableReadsBypassTheNodeLocalVersionCache() {
    CacheVersionDao dao = mock(CacheVersionDao.class);
    when(dao.current("repo:7:CONTENT")).thenReturn(1L, 2L);
    JdbcVersionWatermark watermark = new JdbcVersionWatermark(dao, 60);

    assertEquals(1L, watermark.current("repo:7:CONTENT"));
    assertEquals(1L, watermark.current("repo:7:CONTENT"));
    assertEquals(2L, watermark.currentDurable("repo:7:CONTENT"));
    assertEquals(1L, watermark.current("repo:7:CONTENT"));

    verify(dao, times(2)).current("repo:7:CONTENT");
  }

  @Test
  void transactionReadsAndBumpsDoNotPublishUncommittedGenerationsToOtherThreads() throws Exception {
    CacheVersionDao dao = mock(CacheVersionDao.class);
    when(dao.bump("repo")).thenReturn(2L);
    when(dao.current("repo")).thenAnswer(call ->
        TransactionSynchronizationManager.isActualTransactionActive() ? 2L : 1L);
    when(dao.select(List.of("repo"))).thenReturn(Map.of("repo", 2L));
    JdbcVersionWatermark watermark = new JdbcVersionWatermark(dao, 60);
    assertEquals(1L, watermark.current("repo"));

    TransactionSynchronizationManager.initSynchronization();
    TransactionSynchronizationManager.setActualTransactionActive(true);
    try {
      assertEquals(2L, watermark.bump("repo"));
      assertEquals(2L, watermark.current("repo"));
      assertEquals(Map.of("repo", 2L), watermark.currentVersions(List.of("repo")));
      try (var executor = java.util.concurrent.Executors.newSingleThreadExecutor()) {
        assertEquals(1L, executor.submit(() -> watermark.current("repo")).get());
      }
      TransactionSynchronizationManager.getSynchronizations().forEach(sync ->
          sync.afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK));
    } finally {
      TransactionSynchronizationManager.clearSynchronization();
      TransactionSynchronizationManager.setActualTransactionActive(false);
    }
    assertEquals(1L, watermark.current("repo"), "rollback must not leave a phantom generation");
  }
}
