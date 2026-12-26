package com.github.klboke.kkrepo.persistence.postgresql.dao;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.persistence.jdbc.api.BlobReferenceDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.PersistenceHashes;
import com.github.klboke.kkrepo.persistence.jdbc.api.StagingDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.StagingItemRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.StagingSessionRecord;
import com.github.klboke.kkrepo.persistence.jdbc.internal.JdbcBlobReferenceDao;
import com.github.klboke.kkrepo.persistence.jdbc.internal.JdbcStagingDao;
import com.github.klboke.kkrepo.persistence.postgresql.support.PostgreSqlIntegrationTestSupport;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Schema-level facts behind the repository-deletion coordination: the cascade silently removes
 * staging rows and strands {@code blob_reference} ownership unless deletion releases it first,
 * which is why active sessions must reject the deletion (PostgreSQL variant).
 */
class StagingRepositoryDeletionPostgreSqlIntegrationTest extends PostgreSqlIntegrationTestSupport {
  private final StagingDao staging = new JdbcStagingDao(jdbc(), jsonColumns());
  private final BlobReferenceDao blobReferences = new JdbcBlobReferenceDao(jdbc());

  @Test
  void listSessionsByRepositoryFindsEveryReferencingSession() {
    String suffix = java.util.UUID.randomUUID().toString().substring(0, 8);
    long repositoryId = insertRepository("staging-members-" + suffix);
    long open = staging.insertSession(session("open-release-" + suffix, StagingDao.SESSION_OPEN));
    long frozen =
        staging.insertSession(session("frozen-release-" + suffix, StagingDao.SESSION_FROZEN));
    staging.addRepository(open, repositoryId, "raw");
    staging.addRepository(frozen, repositoryId, "raw");
    long unrelated =
        staging.insertSession(session("other-release-" + suffix, StagingDao.SESSION_OPEN));

    List<StagingSessionRecord> sessions = staging.listSessionsByRepository(repositoryId);

    assertEquals(2, sessions.size());
    assertTrue(sessions.stream().anyMatch(session -> session.id() == open));
    assertTrue(sessions.stream().anyMatch(session -> session.id() == frozen));
    assertTrue(staging.listSessionsByRepository(unrelated).isEmpty());
  }

  @Test
  void repositoryDeletionCascadesStagingItemsButStrandsTheirBlobReferencesUntilReleased() {
    String suffix = java.util.UUID.randomUUID().toString().substring(0, 8);
    long blobStoreId = insertStore("staging-delete-store-" + suffix);
    jdbc().update("""
        INSERT INTO repository
          (name, format, type, recipe_name, blob_store_id, attributes_json)
        VALUES (?, 'raw', 'hosted', 'raw-hosted', ?, '{}'::jsonb)
        """, "staging-delete-" + suffix, blobStoreId);
    long repositoryId = jdbc().queryForObject(
        "SELECT id FROM repository WHERE name = ?", Long.class, "staging-delete-" + suffix);
    long blobId = insertBlob(blobStoreId);
    long sessionId = staging.insertSession(
        session("frozen-release-" + suffix, StagingDao.SESSION_FROZEN));
    staging.addRepository(sessionId, repositoryId, "raw");
    StagingItemRecord item = item(sessionId, repositoryId, "docs/a.txt");
    long itemId = staging.tryInsertItem(item).orElseThrow();
    assertTrue(blobReferences.retain(StagingDao.ITEM_BLOB_OWNER_TYPE, itemId, blobId));
    assertEquals(1, staging.listSessionsByRepository(repositoryId).size());

    jdbc().update("DELETE FROM repository WHERE id = ?", repositoryId);

    // The cascade removes the membership and the item row together with the repository.
    assertTrue(staging.listSessionsByRepository(repositoryId).isEmpty());
    assertTrue(jdbc().queryForList(
        "SELECT id FROM staging_item WHERE session_id = ?", Long.class, sessionId).isEmpty());
    // The ownership row is stranded behind: exactly the orphan reference count a frozen release
    // must not leave behind, and why deletion releases ownership before the cascade runs.
    assertTrue(blobReferences.isReferenced(blobId));
    assertEquals(1, blobReferences.releaseOwner(StagingDao.ITEM_BLOB_OWNER_TYPE, itemId));
    assertFalse(blobReferences.isReferenced(blobId));
  }

  private static StagingSessionRecord session(String name, String state) {
    Instant now = Instant.now();
    return new StagingSessionRecord(
        null, name, state, 0, "LOCAL", "alice", now, now, null, null,
        now.plusSeconds(3600), null, Map.of());
  }

  private static StagingItemRecord item(long sessionId, long repositoryId, String path) {
    Instant now = Instant.now();
    return new StagingItemRecord(
        null, sessionId, repositoryId, RepositoryFormat.RAW, path,
        PersistenceHashes.pathHash(path), StagingDao.ITEM_DELETE, StagingDao.ITEM_STAGED,
        null, null, null, null, null, null, null, path, "a".repeat(64), 5L,
        Map.of(), now, now);
  }

  private long insertRepository(String name) {
    long blobStoreId = insertStore(name + "-store");
    jdbc().update("""
        INSERT INTO repository
          (name, format, type, recipe_name, blob_store_id, attributes_json)
        VALUES (?, 'raw', 'hosted', 'raw-hosted', ?, '{}'::jsonb)
        """, name, blobStoreId);
    return jdbc().queryForObject(
        "SELECT id FROM repository WHERE name = ?", Long.class, name);
  }

  private long insertStore(String name) {
    jdbc().update("""
        INSERT INTO blob_store (name, type, attributes_json)
        VALUES (?, 'S3', '{}'::jsonb)
        """, name);
    return jdbc().queryForObject("SELECT id FROM blob_store WHERE name = ?", Long.class, name);
  }

  private long insertBlob(long blobStoreId) {
    jdbc().update("""
        INSERT INTO asset_blob
          (blob_store_id, blob_ref, blob_ref_hash, object_key, object_key_hash, size)
        VALUES (?, 'ref', ?, 'object', ?, 5)
        """, blobStoreId, new byte[32], new byte[32]);
    return jdbc().queryForObject(
        "SELECT id FROM asset_blob WHERE blob_store_id = ?", Long.class, blobStoreId);
  }
}
