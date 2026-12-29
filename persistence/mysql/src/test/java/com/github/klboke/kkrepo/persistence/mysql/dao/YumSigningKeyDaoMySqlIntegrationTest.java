package com.github.klboke.kkrepo.persistence.mysql.dao;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.github.klboke.kkrepo.persistence.jdbc.internal.JdbcYumSigningKeyDao;
import com.github.klboke.kkrepo.persistence.mysql.support.MySqlIntegrationTestSupport;
import org.junit.jupiter.api.Test;

class YumSigningKeyDaoMySqlIntegrationTest extends MySqlIntegrationTestSupport {
  @Test
  void replayRotationAndDeletionFollowTheRepositoryTransaction() {
    var keys = new JdbcYumSigningKeyDao(jdbc());
    long id = insertRepository("yum-signed", "yum");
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
