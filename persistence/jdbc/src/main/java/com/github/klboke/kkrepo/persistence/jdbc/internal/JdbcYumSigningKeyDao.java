package com.github.klboke.kkrepo.persistence.jdbc.internal;

import com.github.klboke.kkrepo.persistence.jdbc.api.YumSigningKeyDao;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Repository
public class JdbcYumSigningKeyDao implements YumSigningKeyDao {
  private final JdbcTemplate jdbc;

  public JdbcYumSigningKeyDao(JdbcTemplate jdbc) {
    this.jdbc = jdbc;
  }

  @Override
  public Optional<Key> find(long repositoryId) {
    return jdbc.query("""
        SELECT revision, fingerprint, encrypted_private_key FROM yum_signing_key WHERE repository_id = ?
        """, (rs, row) -> new Key(rs.getLong(1), rs.getString(2), rs.getString(3)), repositoryId)
        .stream().findFirst();
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public void save(long repositoryId, String fingerprint, String encryptedPrivateKey) {
    // A current read avoids an older MySQL repeatable-read snapshot after waiting on the parent.
    var previous = jdbc.queryForList("""
        SELECT fingerprint FROM yum_signing_key WHERE repository_id = ? FOR UPDATE
        """, String.class, repositoryId);
    if (previous.isEmpty()) {
      jdbc.update("""
          INSERT INTO yum_signing_key (repository_id, revision, fingerprint, encrypted_private_key)
          VALUES (?, 1, ?, ?)
          """, repositoryId, fingerprint, encryptedPrivateKey);
    } else if (!fingerprint.equals(previous.getFirst())) {
      jdbc.update("""
          UPDATE yum_signing_key SET revision = revision + 1, fingerprint = ?, encrypted_private_key = ?
          WHERE repository_id = ?
          """, fingerprint, encryptedPrivateKey, repositoryId);
    }
  }
}
