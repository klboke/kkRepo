package com.github.klboke.kkrepo.persistence.postgresql;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.github.klboke.kkrepo.persistence.postgresql.support.PostgreSqlIntegrationTestSupport;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

/** Proves the PostgreSQL baseline validates and remains idempotent on repeated startup. */
class PostgreSqlMigrationCompatibilityTest extends PostgreSqlIntegrationTestSupport {
  private static final int LATEST_MIGRATION = 84;

  @Test
  void hostedStagingCoreCreatesItsTablesAndRestrictsRepositoryDeletion() {
    jdbc().update("INSERT INTO blob_store (name, type, attributes_json) VALUES (?, 'S3', CAST('{}' AS jsonb))",
        "staging-restrict-store");
    jdbc().update("""
        INSERT INTO repository (name, format, type, recipe_name, blob_store_id, attributes_json)
        VALUES ('staging-restrict', 'raw', 'hosted', 'raw-hosted',
          (SELECT id FROM blob_store WHERE name = 'staging-restrict-store'), CAST('{}' AS jsonb))
        """);
    long repo = jdbc().queryForObject(
        "SELECT id FROM repository WHERE name = 'staging-restrict'", Long.class);
    jdbc().update("""
        INSERT INTO staging_session
          (name, state, revision, owner_source, owner_user_id, expires_at, attributes_json)
        VALUES ('restrict-s', 'OPEN', 0, 'Local', 'admin', NOW() + INTERVAL '7 days',
          CAST('{}' AS jsonb))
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

  @Test
  void yumMetadataIndexCanReplaceAnInterruptedConcurrentBuild() throws Exception {
    String path = "db/migration/postgresql/V81__yum_migration_metadata_index.sql";
    try (InputStream stream = getClass().getResourceAsStream("/" + path + ".conf")) {
      assertNotNull(stream);
      assertEquals("executeInTransaction=false", new String(stream.readAllBytes(), StandardCharsets.UTF_8).trim());
    }
    jdbc().execute((org.springframework.jdbc.core.ConnectionCallback<Void>) connection -> {
      org.springframework.jdbc.datasource.init.ScriptUtils.executeSqlScript(connection,
          new org.springframework.core.io.ClassPathResource(path));
      return null;
    });
    assertEquals(1, jdbc().queryForObject("""
        SELECT COUNT(*) FROM pg_index i JOIN pg_class c ON c.oid = i.indexrelid
        WHERE c.relname = 'idx_migration_yum_metadata' AND i.indisvalid AND i.indpred IS NOT NULL
        """, Integer.class));
  }

  @Test
  void contentEventIndexesCanResumeAnInterruptedConcurrentBuild() throws Exception {
    String path = "db/migration/postgresql/V78__scan_content_event_priority.sql";
    try (InputStream stream = getClass().getResourceAsStream("/" + path + ".conf")) {
      assertNotNull(stream);
      assertEquals("executeInTransaction=false", new String(stream.readAllBytes(), StandardCharsets.UTF_8).trim());
    }
    jdbc().execute("DROP INDEX idx_security_scan_task_event");
    jdbc().execute((org.springframework.jdbc.core.ConnectionCallback<Void>) connection -> {
      org.springframework.jdbc.datasource.init.ScriptUtils.executeSqlScript(connection,
          new org.springframework.core.io.support.EncodedResource(
              new org.springframework.core.io.ClassPathResource(path), StandardCharsets.UTF_8));
      return null;
    });
    assertEquals(2, jdbc().queryForObject("""
        SELECT COUNT(*) FROM pg_index i JOIN pg_class c ON c.oid = i.indexrelid
        WHERE c.relname IN ('idx_security_scan_candidate_event', 'idx_security_scan_task_event')
          AND i.indisvalid AND i.indpred IS NOT NULL
        """, Integer.class));
  }

  @Test
  void completionIndexesCanResumeAnInterruptedConcurrentBuild() throws Exception {
    String path = "db/migration/postgresql/V55__security_scan_completion_indexes.sql";
    try (InputStream stream = getClass().getResourceAsStream("/" + path + ".conf")) {
      assertNotNull(stream);
      assertEquals("executeInTransaction=false", new String(stream.readAllBytes(), StandardCharsets.UTF_8).trim());
    }
    jdbc().execute("DROP INDEX idx_security_scan_run_completion");
    jdbc().execute((org.springframework.jdbc.core.ConnectionCallback<Void>) connection -> {
      org.springframework.jdbc.datasource.init.ScriptUtils.executeSqlScript(connection,
          new org.springframework.core.io.support.EncodedResource(
              new org.springframework.core.io.ClassPathResource(path), StandardCharsets.UTF_8));
      return null;
    });
    assertEquals(5, jdbc().queryForObject("""
        SELECT COUNT(*) FROM pg_index i JOIN pg_class c ON c.oid = i.indexrelid
        WHERE c.relname IN ('idx_security_scan_task_completion',
          'idx_security_scan_task_repo_completion', 'idx_security_scan_run_completion',
          'idx_security_scan_task_status_completion', 'idx_security_scan_task_repo_status_completion')
          AND i.indisvalid
        """, Integer.class));
  }

  @Test
  void policyReferenceIndexesCanResumeAnInterruptedConcurrentBuild() throws Exception {
    String path = "db/migration/postgresql/V56__security_scan_policy_reference_indexes.sql";
    try (InputStream stream = getClass().getResourceAsStream("/" + path + ".conf")) {
      assertNotNull(stream);
      assertEquals("executeInTransaction=false", new String(stream.readAllBytes(), StandardCharsets.UTF_8).trim());
    }
    jdbc().execute("DROP INDEX idx_asset_scan_policy_ref");
    jdbc().execute((org.springframework.jdbc.core.ConnectionCallback<Void>) connection -> {
      org.springframework.jdbc.datasource.init.ScriptUtils.executeSqlScript(connection,
          new org.springframework.core.io.support.EncodedResource(
              new org.springframework.core.io.ClassPathResource(path), StandardCharsets.UTF_8));
      return null;
    });
    assertEquals(4, jdbc().queryForObject("""
        SELECT COUNT(*) FROM pg_index i JOIN pg_class c ON c.oid = i.indexrelid
        WHERE c.relname IN ('idx_repository_scan_policy_ref', 'idx_asset_scan_policy_ref',
          'idx_asset_context_policy_ref', 'idx_scan_waiver_policy_ref') AND i.indisvalid
        """, Integer.class));
  }

  @Test
  void componentKeysetIndexCanResumeAnInterruptedConcurrentBuild() throws Exception {
    String path = "db/migration/postgresql/V75__component_repository_keyset_index.sql";
    try (InputStream stream = getClass().getResourceAsStream("/" + path + ".conf")) {
      assertNotNull(stream);
      assertEquals("executeInTransaction=false", new String(stream.readAllBytes(), StandardCharsets.UTF_8).trim());
    }
    jdbc().execute("DROP INDEX idx_component_repository_id");
    jdbc().execute((org.springframework.jdbc.core.ConnectionCallback<Void>) connection -> {
      org.springframework.jdbc.datasource.init.ScriptUtils.executeSqlScript(connection,
          new org.springframework.core.io.support.EncodedResource(
              new org.springframework.core.io.ClassPathResource(path), StandardCharsets.UTF_8));
      return null;
    });
    assertEquals(
        "CREATE INDEX idx_component_repository_id ON public.component USING btree (repository_id, id)",
        jdbc().queryForObject("""
            SELECT pg_get_indexdef(i.indexrelid) FROM pg_index i
            JOIN pg_class c ON c.oid = i.indexrelid
            WHERE c.relname = 'idx_component_repository_id' AND i.indisvalid
            """, String.class));
  }

  @Test
  void namePrefixIndexesCanResumeAnInterruptedConcurrentBuild() throws Exception {
    String path = "db/migration/postgresql/V76__component_name_prefix_indexes.sql";
    try (InputStream stream = getClass().getResourceAsStream("/" + path + ".conf")) {
      assertNotNull(stream);
      assertEquals("executeInTransaction=false", new String(stream.readAllBytes(), StandardCharsets.UTF_8).trim());
    }
    jdbc().execute("DROP INDEX idx_component_repo_name_prefix");
    jdbc().execute((org.springframework.jdbc.core.ConnectionCallback<Void>) connection -> {
      org.springframework.jdbc.datasource.init.ScriptUtils.executeSqlScript(connection,
          new org.springframework.core.io.support.EncodedResource(
              new org.springframework.core.io.ClassPathResource(path), StandardCharsets.UTF_8));
      return null;
    });
    java.util.List<String> definitions = jdbc().queryForList("""
        SELECT pg_get_indexdef(i.indexrelid) FROM pg_index i
        JOIN pg_class c ON c.oid = i.indexrelid
        WHERE c.relname IN ('idx_component_repo_name_prefix', 'idx_component_repo_namespace_prefix') AND i.indisvalid
        ORDER BY c.relname
        """, String.class);
    assertEquals(2, definitions.size(), definitions.toString());
    for (String definition : definitions) {
      assertTrue(definition.contains("(repository_id, ") && !definition.contains("lower(")
          && definition.endsWith("191) COLLATE \"C\", id)"), definition);
    }
  }

  @Test
  void bearerGenerationMigrationRerunsOverAPartiallyAppliedSchema() {
    jdbc().execute("ALTER TABLE conan_auth_token DROP COLUMN api_key_generation");
    jdbc().execute((org.springframework.jdbc.core.ConnectionCallback<Void>) connection -> {
      org.springframework.jdbc.datasource.init.ScriptUtils.executeSqlScript(connection,
          new org.springframework.core.io.support.EncodedResource(new org.springframework.core.io.ClassPathResource(
              "db/migration/postgresql/V72__bearer_api_key_generation.sql"), StandardCharsets.UTF_8));
      return null;
    });
    assertEquals(2, jdbc().queryForObject("""
        SELECT COUNT(*) FROM information_schema.columns
        WHERE table_schema = current_schema()
          AND ((table_name = 'docker_auth_token' AND column_name = 'subject_api_key_generation')
            OR (table_name = 'conan_auth_token' AND column_name = 'api_key_generation'))
        """, Integer.class));
  }

  @Test
  void baselineValidatesAndSecondMigrateHasNoPendingWork() {
    assertTrue(flyway().validateWithResult().validationSuccessful);
    var result = flyway().migrate();
    assertEquals(0, result.migrationsExecuted);
    assertEquals(
        Integer.toString(LATEST_MIGRATION),
        flyway().info().current().getVersion().getVersion());
  }

  @Test
  void onlineBlobReferenceConstraintsAreValidatedAfterV37() {
    assertEquals(2, jdbc().queryForObject("""
        SELECT COUNT(*)
        FROM pg_constraint
        WHERE conrelid = 'asset_blob'::regclass
          AND conname IN (
            'ck_asset_blob_external_reference_nonnegative',
            'ck_asset_blob_external_reference_live')
          AND convalidated
        """, Integer.class));
  }

  @Test
  void cleanupIndexesAreOnlineAndRepairableAfterInterruptedBuilds() throws Exception {
    String migration;
    try (InputStream stream = getClass().getResourceAsStream(
        "/db/migration/postgresql/V40__cleanup_scan_indexes.sql")) {
      assertNotNull(stream);
      migration = new String(stream.readAllBytes(), StandardCharsets.UTF_8);
    }
    for (String index : java.util.List.of(
        "idx_component_cleanup_scan",
        "idx_asset_cleanup_unbound",
        "idx_docker_manifest_cleanup",
        "idx_cleanup_protection_scan")) {
      int drop = migration.indexOf("DROP INDEX CONCURRENTLY IF EXISTS " + index);
      int create = migration.indexOf("CREATE INDEX CONCURRENTLY " + index);
      assertTrue(drop >= 0 && create > drop, index + " must be rebuilt restart-safely");
    }
    try (InputStream stream = getClass().getResourceAsStream(
        "/db/migration/postgresql/V40__cleanup_scan_indexes.sql.conf")) {
      assertNotNull(stream);
      assertEquals(
          "executeInTransaction=false",
          new String(stream.readAllBytes(), StandardCharsets.UTF_8).trim());
    }
  }

  @Test
  void migrationFencesSecurityDocumentsFromLegacyBlobGcUpdates() {
    jdbc().update("""
        INSERT INTO blob_store (name, type, attributes_json)
        VALUES ('legacy-gc-fence', 'S3', CAST('{}' AS jsonb))
        """);
    long blobStoreId = jdbc().queryForObject(
        "SELECT id FROM blob_store WHERE name = 'legacy-gc-fence'", Long.class);
    jdbc().update("""
        INSERT INTO asset_blob
          (blob_store_id, blob_ref, blob_ref_hash, object_key, object_key_hash,
           size, attributes_json)
        VALUES (?, 'legacy@document', ?, 'security/document.json', ?, 1, CAST('{}' AS jsonb))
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
        java.time.OffsetDateTime.class,
        blobId));
  }
}
