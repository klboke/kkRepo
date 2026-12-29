package com.github.klboke.kkrepo.persistence.postgresql;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.github.klboke.kkrepo.persistence.jdbc.internal.JdbcYumSigningKeyDao;
import com.github.klboke.kkrepo.persistence.postgresql.support.PostgreSqlIntegrationTestSupport;
import org.junit.jupiter.api.Test;

class YumSigningKeyDaoPostgreSqlIntegrationTest extends PostgreSqlIntegrationTestSupport {
  @Test
  void replayRotationAndDeletionFollowTheRepositoryTransaction() {
    var keys = new JdbcYumSigningKeyDao(jdbc());
    long store = jdbc().queryForObject("""
        INSERT INTO blob_store (name, type, attributes_json) VALUES ('yum-store', 'S3', '{}'::jsonb) RETURNING id
        """, Long.class);
    long id = jdbc().queryForObject("""
        INSERT INTO repository (name, format, type, recipe_name, blob_store_id, attributes_json)
        VALUES ('yum-signed', 'yum', 'proxy', 'yum-proxy', ?, '{}'::jsonb) RETURNING id
        """, Long.class, store);
    inTransaction(() -> {
      assertTrue(keys.find(id).isEmpty());
      keys.save(id, "first", "encrypted-fixture");
      keys.save(id, "first", "new-encryption");
      assertEquals(1L, keys.find(id).orElseThrow().revision());
      assertFalse(keys.find(id).orElseThrow().toString().contains("encrypted-fixture"));
      keys.save(id, "replacement", "other-fixture");
      var key = keys.find(id).orElseThrow();
      assertEquals(2L, key.revision());
      assertEquals("other-fixture", key.encryptedPrivateKey());
      jdbc().update("DELETE FROM repository WHERE id = ?", id);
      assertTrue(keys.find(id).isEmpty());
      return null;
    });
  }
}
