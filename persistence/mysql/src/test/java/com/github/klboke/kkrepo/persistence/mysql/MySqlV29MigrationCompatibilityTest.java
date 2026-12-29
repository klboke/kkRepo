package com.github.klboke.kkrepo.persistence.mysql;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.persistence.jdbc.api.PersistenceHashes;
import com.github.klboke.kkrepo.persistence.mysql.support.MySqlIntegrationTestSupport;
import java.io.InputStream;
import java.security.MessageDigest;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;

/** Guards the frozen V1-V29 chain and validates repeat startup after newer migrations. */
class MySqlV29MigrationCompatibilityTest extends MySqlIntegrationTestSupport {
  private static final int LATEST_MIGRATION = 83;
  private static final Map<String, String> V29_SHA256 = checksums();

  @Test
  void yumIndexCoversExistingJobsAndResumesAfterAddingTheVirtualColumn() {
    Flyway throughV80 = migration("80");
    throughV80.clean();
    assertEquals(80, throughV80.migrate().migrationsExecuted);
    long repo = insertRepository("yum-upgrade", "yum");
    long job = stores().migrationJobs().create("3.70.1", "/nexus-data", Map.of());
    var dao = stores().repositoryDataMigrations();
    long id = dao.createRepositoryJob(job, "yum", "yum-upgrade", repo,
        RepositoryFormat.YUM, 100, Map.of("sourceType", "hosted"));
    String path = "org/acme/maven-metadata.xml.sha1";
    jdbc().update("""
        INSERT INTO repository_data_migration_asset
          (repository_job_id, source_path, source_path_hash, format, status, metadata_json)
        VALUES (?, ?, ?, 'yum', 'migrated', JSON_OBJECT())
        """, id, path, PersistenceHashes.pathHash(path));
    Flyway resumed = migration(null);
    resumed.migrate();
    assertEquals(List.of(path), dao.listYumMavenMetadataPaths(id));
    jdbc().execute("ALTER TABLE repository_data_migration_asset DROP INDEX idx_migration_yum_metadata");
    jdbc().execute((org.springframework.jdbc.core.ConnectionCallback<Void>) connection -> {
      org.springframework.jdbc.datasource.init.ScriptUtils.executeSqlScript(connection,
          new org.springframework.core.io.ClassPathResource("db/migration/mysql/V81__yum_migration_metadata_index.sql"));
      return null;
    });
    assertEquals("yum_metadata_job_id", jdbc().queryForObject("""
        SELECT column_name FROM information_schema.statistics
        WHERE table_schema = DATABASE() AND table_name = 'repository_data_migration_asset'
          AND index_name = 'idx_migration_yum_metadata'
        """, String.class));
    assertEquals(List.of(path), dao.listYumMavenMetadataPaths(id));
  }

  @Test
  void hostedStagingCoreCreatesItsTablesAndRestrictsRepositoryDeletion() {
    Flyway throughV82 = migration("82");
    throughV82.clean();
    assertEquals(82, throughV82.migrate().migrationsExecuted);
    long repo = insertRepository("staging-restrict", "raw");
    jdbc().update("""
        INSERT INTO staging_session
          (name, state, revision, owner_source, owner_user_id, attributes_json)
        VALUES ('restrict-s', 'OPEN', 0, 'Local', 'admin', JSON_OBJECT())
        """);
    long sessionId = jdbc().queryForObject(
        "SELECT id FROM staging_session WHERE name = 'restrict-s'", Long.class);
    jdbc().update("""
        INSERT INTO staging_session_repository (session_id, repository_id, format)
        VALUES (?, ?, 'raw')
        """, sessionId, repo);
    // The membership and item foreign keys to repository are RESTRICT: a code path that misses
    // the coordination lock must fail at the database, not shorten an active release.
    org.junit.jupiter.api.Assertions.assertThrows(
        org.springframework.dao.DataIntegrityViolationException.class,
        () -> jdbc().update("DELETE FROM repository WHERE id = ?", repo));
    assertEquals(1, jdbc().queryForObject(
        "SELECT COUNT(*) FROM repository WHERE id = ?", Integer.class, repo));
    // Promotion releases the items and memberships, and history keeps the session from blocking.
    jdbc().update("DELETE FROM staging_session_repository WHERE session_id = ?", sessionId);
    jdbc().update("DELETE FROM staging_session WHERE id = ?", sessionId);
    jdbc().update("DELETE FROM repository WHERE id = ?", repo);
    assertEquals(0, jdbc().queryForObject(
        "SELECT COUNT(*) FROM repository WHERE id = ?", Integer.class, repo));
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
  void dockerConnectorMigrationResumesAfterCommittedDdlAndBackfillsLegacyPorts(boolean afterBackfill) throws Exception {
    Flyway throughV65 = migration("65");
    throughV65.clean();
    assertEquals(65, throughV65.migrate().migrationsExecuted);
    jdbc().execute("""
        INSERT INTO repository (name, format, type, recipe_name, attributes_json)
        VALUES ('legacy-docker', 'docker', 'hosted', 'docker-hosted',
          '{"docker":{"connectorEnabled":true,"connectorPort":5000}}'),
          ('disabled-docker', 'docker', 'hosted', 'docker-hosted',
          '{"docker":{"connectorEnabled":false,"connectorPort":5001}}')
        """);
    try (InputStream stream = getClass().getResourceAsStream("/db/migration/mysql/V66__docker_connector_bindings.sql")) {
      assertNotNull(stream);
      String sql = new String(stream.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
      jdbc().execute(sql.substring(0, sql.indexOf(';')));
      // Simulate an interruption after both autocommitted statements as well as after DDL alone.
      if (afterBackfill) jdbc().execute(sql.substring(sql.indexOf(';') + 1));
    }
    Flyway resumed = migration(null);
    assertEquals(LATEST_MIGRATION - 65, resumed.migrate().migrationsExecuted);
    assertEquals(0, resumed.migrate().migrationsExecuted);
    assertTrue(resumed.validateWithResult().validationSuccessful);
    assertEquals(1, jdbc().queryForObject("SELECT COUNT(*) FROM docker_connector_binding", Integer.class));
    assertEquals(5000, jdbc().queryForObject("SELECT port FROM docker_connector_binding", Integer.class));
    assertEquals("http", jdbc().queryForObject("SELECT scheme FROM docker_connector_binding", String.class));
  }

  @Test
  void snapshotInventoryMigrationResumesAfterItsFirstAutocommittedTable() throws Exception {
    Flyway throughV63 = migration("63");
    throughV63.clean();
    assertEquals(63, throughV63.migrate().migrationsExecuted);
    try (InputStream stream = getClass().getResourceAsStream("/db/migration/mysql/V64__maven_snapshot_cleanup.sql")) {
      assertNotNull(stream);
      String sql = new String(stream.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
      jdbc().execute(sql.substring(0, sql.indexOf(';')));
    }
    Flyway resumed = migration(null);
    assertEquals(LATEST_MIGRATION - 63, resumed.migrate().migrationsExecuted);
    assertTrue(resumed.validateWithResult().validationSuccessful);
    assertEquals(0, resumed.migrate().migrationsExecuted);
    assertEquals(3, jdbc().queryForObject("""
        SELECT COUNT(*) FROM information_schema.tables WHERE table_schema = DATABASE()
          AND table_name IN ('maven_snapshot_family', 'maven_snapshot_build', 'maven_snapshot_asset')
        """, Integer.class));
  }

  @Test
  void ohpmImportMigrationResumesAfterItsFirstAutocommittedTable() throws Exception {
    Flyway throughV60 = migration("60");
    throughV60.clean();
    assertEquals(60, throughV60.migrate().migrationsExecuted);
    try (InputStream stream = getClass().getResourceAsStream("/db/migration/mysql/V61__ohpm_import.sql")) {
      assertNotNull(stream);
      String sql = new String(stream.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
      jdbc().execute(sql.substring(0, sql.indexOf(';')));
    }
    Flyway resumed = migration(null);
    assertEquals(LATEST_MIGRATION - 60, resumed.migrate().migrationsExecuted);
    assertTrue(resumed.validateWithResult().validationSuccessful);
    assertEquals(0, resumed.migrate().migrationsExecuted);
    assertEquals(2, jdbc().queryForObject("""
        SELECT COUNT(*) FROM information_schema.tables
        WHERE table_schema = DATABASE() AND table_name IN ('ohpm_import_job', 'ohpm_import_item')
        """, Integer.class));
  }

  @Test
  void ohpmLoginMigrationResumesAfterItsFirstAutocommittedTable() throws Exception {
    Flyway throughV61 = migration("61");
    throughV61.clean();
    assertEquals(61, throughV61.migrate().migrationsExecuted);
    try (InputStream stream = getClass().getResourceAsStream("/db/migration/mysql/V62__ohpm_login.sql")) {
      assertNotNull(stream);
      String sql = new String(stream.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
      jdbc().execute(sql.substring(0, sql.indexOf(';')));
    }
    Flyway resumed = migration(null);
    assertEquals(LATEST_MIGRATION - 61, resumed.migrate().migrationsExecuted);
    assertTrue(resumed.validateWithResult().validationSuccessful);
    assertEquals(0, resumed.migrate().migrationsExecuted);
    assertEquals(2, jdbc().queryForObject("""
        SELECT COUNT(*) FROM information_schema.tables
        WHERE table_schema = DATABASE() AND table_name IN ('ohpm_login_key', 'ohpm_login_nonce')
        """, Integer.class));
  }

  @Test
  void lfsMigrationResumesAfterItsFirstAutocommittedTable() throws Exception {
    Flyway throughV58 = migration("58");
    throughV58.clean();
    assertEquals(58, throughV58.migrate().migrationsExecuted);
    try (InputStream stream = getClass().getResourceAsStream("/db/migration/mysql/V59__git_lfs_hosted.sql")) {
      assertNotNull(stream);
      String sql = new String(stream.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
      jdbc().execute(sql.substring(0, sql.indexOf(';')));
    }
    Flyway resumed = migration(null);
    assertEquals(LATEST_MIGRATION - 58, resumed.migrate().migrationsExecuted);
    assertTrue(resumed.validateWithResult().validationSuccessful);
    assertEquals(0, resumed.migrate().migrationsExecuted);
    assertEquals(2, jdbc().queryForObject("""
        SELECT COUNT(*) FROM information_schema.tables
        WHERE table_schema = DATABASE() AND table_name IN ('gitlfs_object', 'gitlfs_upload')
        """, Integer.class));
  }

  @Test
  void downloadOffloadMigrationResumesAfterCreatingTheSettingsTable() throws Exception {
    Flyway throughV69 = migration("69");
    throughV69.clean();
    assertEquals(69, throughV69.migrate().migrationsExecuted);
    try (InputStream stream = getClass().getResourceAsStream(
        "/db/migration/mysql/V70__download_offload_settings.sql")) {
      assertNotNull(stream);
      String sql = new String(stream.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
      jdbc().execute(sql.substring(0, sql.indexOf(';')));

      Flyway resumed = migration(null);
      assertEquals(LATEST_MIGRATION - 69, resumed.migrate().migrationsExecuted);
      assertEquals(0, resumed.migrate().migrationsExecuted);
      assertTrue(resumed.validateWithResult().validationSuccessful);
      assertEquals(0L, jdbc().queryForObject(
          "SELECT revision FROM download_offload_settings WHERE id = 1", Long.class));

      jdbc().update("UPDATE download_offload_settings SET revision = 7 WHERE id = 1");
      jdbc().execute(sql.substring(sql.indexOf(';') + 1));
      assertEquals(7L, jdbc().queryForObject(
          "SELECT revision FROM download_offload_settings WHERE id = 1", Long.class));
    }
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
  void bearerGenerationMigrationResumesAfterEitherCommittedColumn(boolean bothColumns) {
    Flyway throughV71 = migration("71");
    throughV71.clean();
    assertEquals(71, throughV71.migrate().migrationsExecuted);
    jdbc().execute("ALTER TABLE docker_auth_token ADD COLUMN subject_api_key_generation VARCHAR(64) NULL");
    if (bothColumns) {
      jdbc().execute("ALTER TABLE conan_auth_token ADD COLUMN api_key_generation VARCHAR(64) NULL");
    }

    Flyway resumed = migration(null);
    assertEquals(LATEST_MIGRATION - 71, resumed.migrate().migrationsExecuted);
    assertEquals(0, resumed.migrate().migrationsExecuted);
    assertTrue(resumed.validateWithResult().validationSuccessful);
    assertEquals(2, jdbc().queryForObject("""
        SELECT COUNT(*) FROM information_schema.columns
        WHERE table_schema = DATABASE()
          AND ((table_name = 'docker_auth_token' AND column_name = 'subject_api_key_generation')
            OR (table_name = 'conan_auth_token' AND column_name = 'api_key_generation'))
        """, Integer.class));
  }

  @Test
  void relocatedV1ThroughV29RemainByteForByteFrozen() throws Exception {
    assertEquals(29, V29_SHA256.size());
    for (var entry : V29_SHA256.entrySet()) {
      try (InputStream stream = getClass().getResourceAsStream(
          "/db/migration/mysql/" + entry.getKey())) {
        assertTrue(stream != null, "missing migration " + entry.getKey());
        assertEquals(entry.getValue(), hex(MessageDigest.getInstance("SHA-256").digest(stream.readAllBytes())),
            "legacy migration checksum changed: " + entry.getKey());
      }
    }
  }

  @Test
  void existingV29HistoryUpgradesAndSecondMigrateHasNoPendingWork() {
    assertTrue(flyway().validateWithResult().validationSuccessful);
    var result = flyway().migrate();
    assertEquals(0, result.migrationsExecuted);
    assertEquals(
        Integer.toString(LATEST_MIGRATION),
        flyway().info().current().getVersion().getVersion());
  }

  @Test
  void policyReferencesAlreadyHaveLeadingForeignKeyIndexes() {
    assertEquals(4, jdbc().queryForObject("""
        SELECT COUNT(DISTINCT table_name) FROM information_schema.statistics
        WHERE table_schema = DATABASE() AND column_name = 'policy_id' AND seq_in_index = 1
          AND table_name IN ('repository_security_scan_config', 'asset_security_state',
            'asset_security_policy_state', 'security_scan_waiver')
        """, Integer.class));
  }

  @Test
  void repairedPartialV36CanResumeWithoutManualSchemaSurgery() {
    Flyway throughV35 = migration("35");
    throughV35.clean();
    assertEquals(35, throughV35.migrate().migrationsExecuted);

    jdbc().execute("""
        CREATE TABLE artifact_change_event (
          id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
          repository_id BIGINT UNSIGNED NOT NULL,
          asset_id BIGINT UNSIGNED NOT NULL,
          previous_asset_blob_id BIGINT UNSIGNED NULL,
          asset_blob_id BIGINT UNSIGNED NOT NULL,
          change_kind VARCHAR(32) NOT NULL,
          occurred_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
          PRIMARY KEY (id),
          INDEX idx_artifact_change_repository (repository_id, id),
          INDEX idx_artifact_change_asset (asset_id, id)
        ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci
        """);
    jdbc().execute("""
        CREATE TABLE blob_reference (
          owner_type VARCHAR(64) NOT NULL,
          owner_id BIGINT UNSIGNED NOT NULL,
          blob_id BIGINT UNSIGNED NOT NULL,
          created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
          PRIMARY KEY (owner_type, owner_id, blob_id),
          CONSTRAINT fk_blob_reference_blob
            FOREIGN KEY (blob_id) REFERENCES asset_blob(id) ON DELETE RESTRICT,
          INDEX idx_blob_reference_blob (blob_id)
        ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci
        """);
    jdbc().execute("""
        ALTER TABLE asset_blob
          ADD COLUMN external_reference_count BIGINT UNSIGNED NOT NULL DEFAULT 0
        """);

    Flyway resumed = migration(null);
    resumed.repair();
    assertEquals(LATEST_MIGRATION - 35, resumed.migrate().migrationsExecuted);
    assertEquals(
        Integer.toString(LATEST_MIGRATION),
        resumed.info().current().getVersion().getVersion());
    assertEquals(1, jdbc().queryForObject("""
        SELECT COUNT(*)
        FROM information_schema.table_constraints
        WHERE constraint_schema = DATABASE()
          AND table_name = 'asset_blob'
          AND constraint_name = 'ck_asset_blob_external_reference_live'
        """, Integer.class));
    assertEquals(1, jdbc().queryForObject(
        "SELECT COUNT(*) FROM security_scan_profile WHERE id = 1", Integer.class));
  }

  @Test
  void cleanupIndexMigrationResumesAfterCommittedOnlineDdl() {
    Flyway throughV39 = migration("39");
    throughV39.clean();
    assertEquals(39, throughV39.migrate().migrationsExecuted);

    jdbc().execute("""
        ALTER TABLE component
          ADD COLUMN cleanup_namespace_prefix VARBINARY(384)
            GENERATED ALWAYS AS (
              LEFT(CAST(COALESCE(namespace, '') AS BINARY), 384)
            ) VIRTUAL,
          ALGORITHM=INSTANT
        """);
    jdbc().execute("""
        ALTER TABLE asset
          ADD INDEX idx_asset_cleanup_unbound (repository_id, component_id, id),
          ALGORITHM=INPLACE,
          LOCK=NONE
        """);

    Flyway resumed = migration(null);
    assertEquals(LATEST_MIGRATION - 39, resumed.migrate().migrationsExecuted);
    assertEquals(
        Integer.toString(LATEST_MIGRATION),
        resumed.info().current().getVersion().getVersion());
    assertEquals(5, jdbc().queryForObject("""
        SELECT COUNT(*)
        FROM information_schema.columns
        WHERE table_schema = DATABASE()
          AND table_name = 'component'
          AND column_name IN (
            'cleanup_namespace_prefix', 'cleanup_namespace_hash',
            'cleanup_name_prefix', 'cleanup_name_hash', 'cleanup_kind_key')
        """, Integer.class));
    assertEquals(4, jdbc().queryForObject("""
        SELECT COUNT(DISTINCT index_name)
        FROM information_schema.statistics
        WHERE table_schema = DATABASE()
          AND index_name IN (
            'idx_component_cleanup_scan', 'idx_asset_cleanup_unbound',
            'idx_docker_manifest_cleanup', 'idx_cleanup_protection_scan')
        """, Integer.class));
  }

  @Test
  void mysqlV36KeepsEveryAutocommittedStepRestartSafe() throws Exception {
    try (InputStream stream = getClass().getResourceAsStream(
        "/db/migration/mysql/V36__artifact_security_scanning.sql")) {
      assertNotNull(stream);
      String migration = new String(
          stream.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
      assertFalse(
          java.util.regex.Pattern.compile(
              "(?m)^CREATE TABLE (?!IF NOT EXISTS )")
              .matcher(migration)
              .find());
      assertFalse(
          java.util.regex.Pattern.compile("(?m)^INSERT INTO ")
              .matcher(migration)
              .find());
      assertTrue(migration.contains(
          "information_schema.columns"));
      assertTrue(migration.contains(
          "information_schema.table_constraints"));
    }
  }

  @Test
  void migrationFencesSecurityDocumentsFromLegacyBlobGcUpdates() {
    jdbc().update("""
        INSERT INTO blob_store (name, type, attributes_json)
        VALUES ('legacy-gc-fence', 'S3', JSON_OBJECT())
        """);
    long blobStoreId = jdbc().queryForObject(
        "SELECT id FROM blob_store WHERE name = 'legacy-gc-fence'", Long.class);
    jdbc().update("""
        INSERT INTO asset_blob
          (blob_store_id, blob_ref, blob_ref_hash, object_key, object_key_hash,
           size, attributes_json)
        VALUES (?, 'legacy@document', ?, 'security/document.json', ?, 1, JSON_OBJECT())
        """, blobStoreId, new byte[32], new byte[32]);
    long blobId = jdbc().queryForObject(
        "SELECT id FROM asset_blob WHERE blob_store_id = ?", Long.class, blobStoreId);
    assertTrue(stores().blobReferences().retain("security-sbom", 1, blobId));

    org.junit.jupiter.api.Assertions.assertThrows(
        org.springframework.dao.DataAccessException.class,
        () -> jdbc().update("""
            UPDATE asset_blob
            SET deleted_at = CURRENT_TIMESTAMP,
                delete_reason = 'legacy orphan reconcile',
                delete_claimed_at = NULL
            WHERE id = ?
            """, blobId));
    assertNull(jdbc().queryForObject(
        "SELECT delete_reason FROM asset_blob WHERE id = ?",
        String.class,
        blobId));

    assertEquals(1, stores().blobReferences().release("security-sbom", 1, blobId));
    jdbc().update(
        "UPDATE asset_blob SET deleted_at = CURRENT_TIMESTAMP WHERE id = ?", blobId);
    assertNotNull(jdbc().queryForObject(
        "SELECT deleted_at FROM asset_blob WHERE id = ?",
        java.sql.Timestamp.class,
        blobId));
  }

  private static String hex(byte[] bytes) {
    return java.util.HexFormat.of().formatHex(bytes);
  }

  private Flyway migration(String target) {
    var configuration = Flyway.configure()
        .dataSource(flyway().getConfiguration().getDataSource())
        .locations("classpath:db/migration/mysql")
        .failOnMissingLocations(true)
        .cleanDisabled(false);
    if (target != null) configuration.target(target);
    return configuration.load();
  }

  private static Map<String, String> checksums() {
    Map<String, String> values = new LinkedHashMap<>();
    values.put("V1__init_schema.sql", "6bc6b6b431ae9929ae237939826cdfd07b80a986b563f3af3363ce67e663ccc8");
    values.put("V2__maven_runtime.sql", "5a99f1057f0b98882b02ea2000e5754837c048e095a74ddee04790fef287da7f");
    values.put("V3__perf_indexes.sql", "fdf6b17ffc3b6d5869fc7210a56387690a57f2439fa539438f717bb5127c40af");
    values.put("V4__component_search_indexes.sql", "eee428d14ca0bbedf4f90082251fcd4de1a3473f9858158fdc0ae43d6e895e2a");
    values.put("V5__group_repository_blob_store.sql", "26c4100e2180776c9d504df8e1712ec14e2870fd595b927eafe3f9fe7aba8bae");
    values.put("V6__security_management_model.sql", "6e8e3a36a2524ee3e154da8880d1c6fa9f3917cc071f91bd5f22c75b7cfd010d");
    values.put("V7__nexus_builtin_security_seed.sql", "42ae6033fba7a889041728bc5202e6b35a063293bb096d46b607bc11e03ff19d");
    values.put("V8__unify_security_role_source.sql", "4b22ce252457493837114ec38498724341ca5706135d937edb3cbe1d45cd3465");
    values.put("V9__nexus_repository_dynamic_privileges.sql", "d6fb043806e970916307e01af1508da85271499631bfcf3464156531607f9a21");
    values.put("V10__nexus_blobstore_security_privileges.sql", "bc7a8f925380b9219cf8c3d9cfad59004c22ab8ad525946a5e8caf5ead056b32");
    values.put("V11__repository_format_maven2.sql", "7597cd971c49198c53e5fa6bd1169ee907047599c48d509b0d22145222b59be6");
    values.put("V12__spring_session_jdbc.sql", "d80f978b55c8666651849738bb784526c907db8c2abe5da70dd768ca24919b73");
    values.put("V13__local_security_source.sql", "60f177ee3e8a7600e71fc95b622fd8177f32f57c1cef6a19d650bf63d0cd6ba2");
    values.put("V14__security_hardening.sql", "12669d7a235536ebb9c0eaf628f63821e6cf22df17035eb96a8955e2d960f2a8");
    values.put("V15__performance_remediation.sql", "79bda29c6fc05a6738cd762a0af4fbeb2294ae64ffad6a91d6e3743c5fb7ac69");
    values.put("V16__maintenance_cursor.sql", "98a66065236077eca66358ee4263c22cca2af25e9aa8f6a9d1a58be97b24bd9e");
    values.put("V17__asset_blob_dedupe_index.sql", "ef3b49318282260811832b915c186908230d845b6960fab541c27c08abf253c5");
    values.put("V18__npm_tarball_content_type.sql", "634499bcc70716ca64d05d8d723f78624b4610139219020fb107d456cb482b83");
    values.put("V19__security_audit_log_search_indexes.sql", "3718833c5de23bd4eed50eec28b2e8b2fd5de872327ed013aa5f47a5c3b18920");
    values.put("V20__repository_data_migration.sql", "9851096fc65bd4bcd57e77074879a5a0745c4a6a0eeb285f6d829f48547a5ab5");
    values.put("V21__cache_version.sql", "d2e24e6b9480054d91cdc2e9e15c75fd4a7a64d793953c7a5023b374a2ac6a71");
    values.put("V22__auth_ticket.sql", "1930a1233d879e5492feb7925c3d06a89b01a814ecc1e76812a83c83f81f133a");
    values.put("V23__asset_blob_usage_index.sql", "645c743f279c1de2dff82ce8e18c6ef777ac9eb1e2f066959de91ba28901bb8a");
    values.put("V24__remove_legacy_oss_accelerator_engine.sql", "7d914dc257ff6ae344f469b41d970c4735782aace741cf9ac5fe61e236d81d65");
    values.put("V25__docker_registry.sql", "e4e6f4d64c349e5a43c1d3fc8d734c2a0f3d2bf559b951145b2d0d75b8576cf9");
    values.put("V26__docker_connector_port_unique.sql", "78f0475c2c6a54814999dfe70dac265aad79ce16ec78ad2132ea154456b9de07");
    values.put("V27__ui_settings.sql", "1eee32d44e667f9f2b8976720df38e95a72656f2352d0d151a2411ea97c36093");
    values.put("V28__pub_upload_session.sql", "903646bd97ae9910bd633637f367069d92d6a6f2ef21682a4331774f9ddb1a73");
    values.put("V29__disable_anonymous_for_uninitialized_installations.sql", "c3523c38f5ffc32debaf99b6501b599e9927e7951027a4ba7fe6b8368d431051");
    return Map.copyOf(values);
  }
}
