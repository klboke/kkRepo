package com.github.klboke.kkrepo.persistence.jdbc.internal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.github.klboke.kkrepo.persistence.jdbc.api.*;
import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.AssetRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.RepositoryDataMigrationAssetRecord;
import com.github.klboke.kkrepo.persistence.jdbc.internal.support.HashColumns;
import com.github.klboke.kkrepo.persistence.mysql.support.MySqlIntegrationTestSupport;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;

class RepositoryDataMigrationDaoMySqlIntegrationTest extends MySqlIntegrationTestSupport {
  @Test
  void onlyCreationOfAMissingMigrationDirectoryTakesTheSharedSlotUntilCommit() {
    long repo = insertRepository("migration-directory", "yum");
    var nodes = stores().browseNodes();
    var paths = List.of("org/acme/seed", "org/acme/new/nested/first", "org/acme/new/nested/second");
    var ids = paths.stream().map(path -> stores().assets().insertAsset(new AssetRecord(
        null, repo, null, null, RepositoryFormat.YUM, path, HashColumns.pathHash(path),
        path, "METADATA", "application/xml", 42L, null, Instant.EPOCH, Map.of()))).toList();
    nodes.upsertPathAncestors(repo, paths.getFirst(), ids.getFirst(), null);
    assertEquals(0, availableDirectorySlots());

    // Pre-existing slots have no owner outside the transaction. Observe the
    // primary-key lock from a separate connection without relying on a timeout.
    inTransaction(() -> dialect().migrations().guardBrowseDirectory(jdbc(), repo, HashColumns.pathHash("org/acme/new")));
    assertEquals(1, availableDirectorySlots());
    inReadCommittedTransaction(() -> {
      nodes.upsertMigratedPath(repo, paths.get(1), ids.get(1), null);
      assertEquals(0, availableDirectorySlots());
      return null;
    });
    assertEquals(1, availableDirectorySlots());
    inReadCommittedTransaction(() -> {
      nodes.upsertMigratedPath(repo, paths.getLast(), ids.getLast(), null);
      assertEquals(1, availableDirectorySlots());
      return null;
    });
    assertEquals(1, availableDirectorySlots());
    assertEquals(2, nodes.listChildPaths(repo, "org/acme/new/nested").size());
  }

  private int availableDirectorySlots() {
    return CompletableFuture.supplyAsync(() -> inReadCommittedTransaction(() ->
        jdbc().queryForList("SELECT slot FROM migration_browse_guard FOR UPDATE SKIP LOCKED", Integer.class).size()))
        .join();
  }

  @Test
  void siblingImportsReuseACompleteDirectoryAfterLosingAnInsertRace() {
    long repo = insertRepository("migration-siblings", "yum");
    var nodes = stores().browseNodes();
    // Simulate the initial path lookup occurring before another worker committed
    // the directory. Exercise InnoDB's real duplicate-key and locking reads.
    var staleLookup = new JdbcTemplate(jdbc().getDataSource()) {
      int updates;

      @Override
      public void query(String sql, RowCallbackHandler callback, Object... args) {
        assertTrue(sql.contains("path_hash IN"));
      }

      @Override
      public int update(String sql, Object... args) {
        updates++;
        return super.update(sql, args);
      }
    };
    var importer = new JdbcBrowseNodeDao(staleLookup, dialect());
    for (String file : List.of("repomd.xml", "primary.xml.gz", "other.xml.gz")) {
      String path = "repodata/" + file;
      long id = stores().assets().insertAsset(new AssetRecord(null, repo, null, null, RepositoryFormat.YUM,
          path, HashColumns.pathHash(path), file, "METADATA", "application/xml", 42L, null, Instant.EPOCH, Map.of()));
      if (file.equals("repomd.xml")) {
        nodes.upsertPathAncestors(repo, path, id, null);
      } else {
        if (file.equals("other.xml.gz")) {
          jdbc().update("UPDATE browse_node SET has_asset_subtree = false WHERE repository_id = ? AND depth = 0", repo);
        }
        inTransaction(() -> importer.upsertPathAncestors(repo, path, id, null));
        assertEquals(file.equals("primary.xml.gz") ? 0 : 1, staleLookup.updates);
      }
      assertEquals(id, nodes.findNode(repo, path).orElseThrow().assetId());
      assertTrue(nodes.findNode(repo, "repodata").orElseThrow().hasAssetSubtree());
    }
  }

  @Test
  void failedAssetCanBeRetriedAndClaimedAgainWithRealJsonAndLockingSql() {
    long repositoryId = insertRepository("migration-target", "maven2");
    long migrationJobId = insertMigrationJob(true);
    RepositoryDataMigrationDao dao = new JdbcRepositoryDataMigrationDao(
        jdbc(), jsonColumns(), new com.github.klboke.kkrepo.persistence.mysql.MySqlDatabaseDialect());
    long repositoryJobId = dao.createRepositoryJob(
        migrationJobId,
        "maven-releases",
        "migration-target",
        repositoryId,
        RepositoryFormat.MAVEN2,
        100,
        Map.of("sourceType", "hosted"));
    dao.upsertDiscoveredAssets(repositoryJobId, List.of(asset()), Map.of());
    dao.finishDiscoveryPage(repositoryJobId, null, true);

    List<RepositoryDataMigrationDao.AssetClaim> firstClaims = inTransaction(
        () -> dao.claimAssetsForMigration(migrationJobId, 10, 3, 60));
    assertEquals(1, firstClaims.size());
    assertEquals(0, firstClaims.get(0).asset().attempts());
    assertEquals(1, jdbc().queryForObject("""
        SELECT attempts
        FROM repository_data_migration_asset
        WHERE id = ?
        """, Integer.class, firstClaims.get(0).asset().id()));
    assertEquals("migrating", dao.findRepositoryJob(repositoryJobId).orElseThrow().status());

    dao.markAssetFailed(firstClaims.getFirst(), 1, "upstream failed");
    dao.refreshRepositoryProgress(repositoryJobId);

    assertEquals(
        JdbcRepositoryDataMigrationDao.REPOSITORY_FINISHED_WITH_FAILURES,
        dao.findRepositoryJob(repositoryJobId).orElseThrow().status());
    assertEquals(1, dao.retryFailedAssets(migrationJobId));
    assertEquals("migrating", dao.findRepositoryJob(repositoryJobId).orElseThrow().status());

    List<RepositoryDataMigrationDao.AssetClaim> retried = inTransaction(
        () -> dao.claimAssetsForMigration(migrationJobId, 10, 3, -1));
    assertEquals(1, retried.size());
    assertEquals(0, retried.get(0).asset().attempts());

    dao.markAssetMigrated(retried.getFirst(), null, null, null);
    dao.refreshRepositoryProgress(repositoryJobId);
    RepositoryDataMigrationDao.MigrationJobProgress progress = dao.jobProgress(migrationJobId);
    assertEquals(1, progress.migratedAssets());
    assertEquals(0, progress.failedAssets());
    assertEquals(0, progress.pendingAssets());
    assertFalse(progress.active());
  }

  @Test
  void packageLeaseIsIndependentOfTheClaimingAndRecoveringSessionTimeZones() {
    long repository = insertRepository("migration-time", "maven2");
    long job = insertMigrationJob(true);
    var dao = new JdbcRepositoryDataMigrationDao(
        jdbc(), jsonColumns(), new com.github.klboke.kkrepo.persistence.mysql.MySqlDatabaseDialect());
    long repo = dao.createRepositoryJob(job, "source", "migration-time", repository,
        RepositoryFormat.MAVEN2, 100, Map.of());
    dao.upsertDiscoveredAssets(repo, List.of(asset()), Map.of());
    dao.finishDiscoveryPage(repo, null, true);
    inTransaction(() -> {
      String original = jdbc().queryForObject("SELECT @@session.time_zone", String.class);
      try {
        jdbc().execute("SET time_zone = '-06:00'");
        var claims = dao.claimAssetsForMigration(job, 1, 5, 300);
        assertEquals(1, claims.size());
        jdbc().execute("SET time_zone = '+08:00'");
        assertTrue(dao.claimAssetsForMigration(job, 1, 5, 300).isEmpty());
        dao.renewAssetClaims(claims);
        jdbc().update("""
            UPDATE repository_data_migration_asset SET claimed_at = UTC_TIMESTAMP(3) - INTERVAL 10 MINUTE,
                updated_at = UTC_TIMESTAMP(3) - INTERVAL 10 MINUTE WHERE repository_job_id = ?
            """, repo);
        jdbc().execute("SET time_zone = '-06:00'");
        var recovered = dao.claimAssetsForMigration(job, 1, 5, 300);
        assertEquals(1, recovered.size());
        assertEquals(1, recovered.getFirst().asset().attempts());
      } finally {
        jdbc().update("SET time_zone = ?", original);
      }
      return null;
    });
  }

  @Test
  void discoveryClaimHonorsJobFilterAndRetryCutoff() {
    long firstRepositoryId = insertRepository("target-one", "maven2");
    long secondRepositoryId = insertRepository("target-two", "maven2");
    long firstJobId = insertMigrationJob(true);
    long secondJobId = insertMigrationJob(true);
    RepositoryDataMigrationDao dao = new JdbcRepositoryDataMigrationDao(
        jdbc(), jsonColumns(), new com.github.klboke.kkrepo.persistence.mysql.MySqlDatabaseDialect());
    long firstRepositoryJobId = dao.createRepositoryJob(
        firstJobId, "source-one", "target-one", firstRepositoryId,
        RepositoryFormat.MAVEN2, 50, Map.of());
    long secondRepositoryJobId = dao.createRepositoryJob(
        secondJobId, "source-two", "target-two", secondRepositoryId,
        RepositoryFormat.MAVEN2, 50, Map.of());

    assertEquals(secondRepositoryJobId, inTransaction(() -> dao.claimRepositoryForDiscovery(
        secondJobId, 60)).orElseThrow().id());
    assertTrue(inTransaction(() -> dao.claimRepositoryForDiscovery(
        secondJobId, 60)).isEmpty());
    assertEquals(firstRepositoryJobId, inTransaction(() -> dao.claimRepositoryForDiscovery(
        firstJobId, 60)).orElseThrow().id());
  }

  private long insertMigrationJob(boolean packageMigrationEnabled) {
    jdbc().update("""
        INSERT INTO migration_job
          (source_nexus_version, source_data_path, status, options_json, summary_json)
        VALUES ('3.70.0', '/nexus-data', 'running', ?, JSON_OBJECT())
        """, jsonColumns().write(Map.of(
            "scope", "repository-data",
            "packageMigrationEnabled", packageMigrationEnabled)));
    return jdbc().queryForObject("SELECT MAX(id) FROM migration_job", Long.class);
  }

  private static RepositoryDataMigrationAssetRecord asset() {
    String path = "com/acme/app/1.0/app-1.0.jar";
    Instant updated = Instant.parse("2026-01-01T00:00:00Z");
    return new RepositoryDataMigrationAssetRecord(
        null,
        0,
        "#12:0",
        "#11:0",
        path,
        HashColumns.pathHash(path),
        RepositoryFormat.MAVEN2,
        "com.acme",
        "app",
        "1.0",
        "ARTIFACT",
        "application/java-archive",
        1024L,
        "default@abc",
        updated,
        null,
        updated,
        updated,
        "admin",
        "127.0.0.1",
        JdbcRepositoryDataMigrationDao.ASSET_PENDING,
        0,
        null,
        null,
        null,
        null,
        null,
        null,
        Map.of("sourceRepositoryType", "hosted"),
        null);
  }
}
