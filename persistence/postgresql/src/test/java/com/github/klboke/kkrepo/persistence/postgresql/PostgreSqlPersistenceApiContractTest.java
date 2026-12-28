package com.github.klboke.kkrepo.persistence.postgresql;

import com.github.klboke.kkrepo.persistence.jdbc.api.PersistenceStores;
import com.github.klboke.kkrepo.persistence.jdbc.api.SecurityScanDao;
import com.github.klboke.kkrepo.persistence.jdbc.contract.PersistenceApiContract;
import com.github.klboke.kkrepo.persistence.jdbc.internal.JdbcPersistenceStoreFactory;
import com.github.klboke.kkrepo.persistence.postgresql.support.PostgreSqlIntegrationTestSupport;
import java.util.List;
import java.util.Set;
import java.util.function.Supplier;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.TestInfo;
import org.springframework.jdbc.core.JdbcTemplate;

/** Runs the reusable public persistence contract against the minimum supported PostgreSQL 12. */
class PostgreSqlPersistenceApiContractTest extends PersistenceApiContract {
  private static final Set<String> STATE_SENSITIVE_CONTRACTS = Set.of(
      "migrationJsonBindingExtractionAndBooleanUpdateUsePublicContracts",
      "repositoryMigrationMergesRangesAcrossRepositoriesInAssetOrder",
      "cleanupPoliciesPersistTargetsSchedulesAndBoundedRunResults",
      "securityScanPolicyDeletionRemovesOnlyUnusedFamiliesAndFencesRevisions",
      "securityScanPolicyDeletionProtectsEveryReferenceIncludingOlderRevisions",
      "securityScanPolicyDeletionSeesAssignmentsCommittedAfterItsSnapshot",
      "securityScanPolicyDeletionRejectsWritersThatLoseTheRace",
      "markerClaimsPartitionConcurrentWorkersAndFailuresReenqueue",
      "yumScopesCoalesceAndFullRebuildsCannotOvertakeAnotherReplica",
      "securityScanningIsIdempotentFencedAndProtectsImmutableDocuments",
      "scanTaskClaimSkipsAssetLockedByCandidateFold",
      "securityScanningKeepsNewestScannerSnapshotWhenRematchesCompleteOutOfOrder",
      "securityScanningReconcilesWritesThatMissedAnAlreadyAdvancedEventCursor",
      "securityScanningSupersedesQueuedRematchesWithoutTakingActiveLeases",
      "securityScanningBatchesOnlyCurrentRematchesAndRecoversTerminalTasks",
      "securityScanningPausesExhaustedRematchesForOneHour",
      "securityScanningRequeuesNpmScansCancelledForAnOldIdentity",
      "securityScanningRotatesAllAutomaticPrioritiesUnderBacklog",
      "securityScanningUsesIdlePolicyTurnsForNewUploads",
      "securityScanningPrioritizesContentEventsDuringRecentBackfill",
      "securityScanningRequeuesAFirstObservationFailureExactlyOnce",
      "securityScanningDefersCapacityWithoutSpendingAttempts",
      "securityScanningRecoversFinalAttemptsAndCleansUnreferencedHistory");

  private final Backend backend = new Backend();

  @BeforeAll
  static void startBackend() {
    Backend.start();
  }

  @BeforeEach
  void isolateStateSensitiveContract(TestInfo testInfo) {
    if (STATE_SENSITIVE_CONTRACTS.contains(testInfo.getTestMethod().orElseThrow().getName())) {
      backend.truncate();
    }
  }

  @Override
  protected PersistenceStores stores() {
    return backend.storesForContract();
  }

  @Override
  protected SecurityScanDao scanReplayDao() {
    return backend.scanReplayDao();
  }

  @Override
  protected <T> T inTransaction(Supplier<T> action) {
    return backend.transaction(action);
  }

  @Override
  protected <T> T inReadCommittedTransaction(Supplier<T> action) {
    return backend.readCommittedTransaction(action);
  }

  @Override
  protected Set<String> databaseTables() {
    return backend.databaseTablesForContract();
  }

  @Override
  protected int seedHelmProxyLegacyCacheFence(long repositoryId, long assetId) {
    return backend.seedHelmProxyLegacyCacheFence(repositoryId, assetId);
  }

  @Override
  protected int activateHelmProxyLegacyCacheFence(long repositoryId) {
    return backend.activateHelmProxyLegacyCacheFence(repositoryId);
  }

  @Override
  protected void verifySecurityScanCompletionPlans(long repositoryId, long taskId, long runId) {
    backend.verifyCompletionPlans(repositoryId, taskId, runId);
  }

  @Override
  protected void verifyComponentSearchPagePlans(long repositoryId, String namespace, String name) {
    backend.verifyComponentSearchPagePlans(repositoryId, namespace, name);
  }

  @Override
  protected long assetRowsReadBySearchPage(List<Long> componentIds, long afterAssetId, int maxItems) {
    return backend.assetRowsReadBySearchPage(componentIds, afterAssetId, maxItems);
  }

  private static final class Backend extends PostgreSqlIntegrationTestSupport {
    private SecurityScanDao scanReplayDao() {
      // A savepoint can keep the transaction usable after a duplicate, but PostgreSQL has
      // already logged 23505. Fail at translation time even if the DAO would recover.
      JdbcTemplate strict = new JdbcTemplate(jdbc().getDataSource());
      var delegate = strict.getExceptionTranslator();
      strict.setExceptionTranslator((task, sql, failure) -> {
        if ("23505".equals(failure.getSQLState())) {
          throw new AssertionError("Expected scan replay raised a duplicate key", failure);
        }
        return delegate.translate(task, sql, failure);
      });
      return JdbcPersistenceStoreFactory.createStores(strict, dialect()).securityScanning();
    }

    private void verifyCompletionPlans(long repositoryId, long taskId, long runId) {
      com.github.klboke.kkrepo.persistence.jdbc.internal.ScanCompletionQueryPlanAssertions.verify(
          jdbc(), dialect(), true, repositoryId, taskId, runId);
    }

    private long assetRowsReadBySearchPage(List<Long> componentIds, long afterAssetId, int maxItems) {
      jdbc().execute("ANALYZE asset");
      return com.github.klboke.kkrepo.persistence.jdbc.internal.ComponentSearchPageQueryPlanAssertions
          .assetRowsRead(jdbc(), dialect(), true, componentIds, afterAssetId, maxItems);
    }

    private void verifyComponentSearchPagePlans(long repositoryId, String namespace, String name) {
      com.github.klboke.kkrepo.persistence.jdbc.internal.ComponentSearchPageQueryPlanAssertions.verify(
          jdbc(), dialect(), true, repositoryId, namespace, name);
    }

    private static void start() {
      startPostgreSql();
    }

    private void truncate() {
      truncateDatabase();
    }

    private PersistenceStores storesForContract() {
      return stores();
    }

    private <T> T transaction(Supplier<T> action) {
      return inTransaction(action);
    }

    private <T> T readCommittedTransaction(Supplier<T> action) {
      return inReadCommittedTransaction(action);
    }

    private Set<String> databaseTablesForContract() {
      return databaseTables();
    }

    private int seedHelmProxyLegacyCacheFence(long repositoryId, long assetId) {
      jdbc().update("""
          UPDATE asset AS legacy_asset
          SET last_updated_at = active_repository.updated_at + INTERVAL '1 second'
          FROM repository AS active_repository
          WHERE legacy_asset.repository_id = active_repository.id
            AND legacy_asset.id = ? AND active_repository.id = ?
          """, assetId, repositoryId);
      return jdbc().update("""
          INSERT INTO helm_proxy_legacy_cache_fence
            (repository_id, configuration_updated_at, activated_at)
          SELECT id, updated_at, CURRENT_TIMESTAMP + INTERVAL '1 day'
          FROM repository
          WHERE id = ? AND updated_at = created_at
          """, repositoryId);
    }

    private int activateHelmProxyLegacyCacheFence(long repositoryId) {
      return jdbc().update("""
          UPDATE helm_proxy_legacy_cache_fence
          SET activated_at = CURRENT_TIMESTAMP
          WHERE repository_id = ?
          """, repositoryId);
    }
  }
}
