package com.github.klboke.kkrepo.persistence.jdbc.internal;

import com.github.klboke.kkrepo.core.security.EncryptionSecrets;
import com.github.klboke.kkrepo.core.security.SecretCipher;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.BlobStoreRecord;
import com.github.klboke.kkrepo.persistence.jdbc.internal.support.JdbcInserts;
import com.github.klboke.kkrepo.persistence.jdbc.internal.support.JsonColumns;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.UnaryOperator;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

@Repository
public class JdbcBlobStoreDao implements com.github.klboke.kkrepo.persistence.jdbc.api.BlobStoreDao {
  /**
   * Attribute keys holding blob-store credentials. These are encrypted at rest and decrypted on
   * read so they are never persisted as plaintext in the {@code attributes_json} column. Covers
   * the S3/OSS key pair and the Azure account key and SAS token.
   */
  static final List<String> SENSITIVE_ATTRIBUTES =
      List.of("accessKey", "secretKey", "accountKey", "sasToken");

  private final JdbcTemplate jdbcTemplate;
  private final JsonColumns jsonColumns;
  private final RowMapper<BlobStoreRecord> rowMapper;
  private volatile SecretCipher secretCipher;

  public JdbcBlobStoreDao(JdbcTemplate jdbcTemplate, JsonColumns jsonColumns) {
    this.jdbcTemplate = jdbcTemplate;
    this.jsonColumns = jsonColumns;
    this.rowMapper = (rs, rowNum) -> new BlobStoreRecord(
        rs.getLong("id"),
        rs.getString("name"),
        rs.getString("type"),
        rs.getString("endpoint"),
        rs.getString("region"),
        rs.getString("bucket"),
        rs.getString("prefix"),
        decryptAttributes(jsonColumns.read(rs.getString("attributes_json"))));
  }

  /**
   * Resolves the credential cipher lazily so the secret bound from the application config file via
   * {@link EncryptionSecrets} is in place before the first read/write (which only happens at request
   * time, after the Spring context — and its config bridge — has fully started).
   */
  private SecretCipher cipher() {
    SecretCipher local = secretCipher;
    if (local == null) {
      local = new SecretCipher(EncryptionSecrets.credentialSecret());
      secretCipher = local;
    }
    return local;
  }

  /** Prepares attributes for storage, encrypting credential values in place. */
  private Map<String, Object> storageAttributes(Map<String, Object> attributes) {
    return transformSensitive(attributes, cipher()::encrypt);
  }

  /** Decrypts credential values after reading attributes back from storage. */
  private Map<String, Object> decryptAttributes(Map<String, Object> attributes) {
    return transformSensitive(attributes, cipher()::decrypt);
  }

  private static Map<String, Object> transformSensitive(
      Map<String, Object> attributes, UnaryOperator<String> transform) {
    if (attributes == null || attributes.isEmpty()) {
      return attributes;
    }
    Map<String, Object> copy = new LinkedHashMap<>(attributes);
    for (String key : SENSITIVE_ATTRIBUTES) {
      if (copy.get(key) instanceof String value && !value.isBlank()) {
        copy.put(key, transform.apply(value));
      }
    }
    return copy;
  }

  public long insert(BlobStoreRecord record) {
    return JdbcInserts.insert(jdbcTemplate, """
        INSERT INTO blob_store
          (name, type, endpoint, region, bucket, prefix, attributes_json)
        VALUES (?, ?, ?, ?, ?, ?, ?)
        """, ps -> {
      ps.setString(1, record.name());
      ps.setString(2, record.type());
      ps.setString(3, record.endpoint());
      ps.setString(4, record.region());
      ps.setString(5, record.bucket());
      ps.setString(6, record.prefix());
      jsonColumns.bind(ps, 7, storageAttributes(record.attributes()));
    });
  }

  public void update(BlobStoreRecord record) {
    updateSettings(record, "name", record.name());
  }

  public void updateById(BlobStoreRecord record) {
    updateSettings(record, "id", record.id());
  }

  private void updateSettings(BlobStoreRecord record, String column, Object key) {
    // Match both discriminators in the write itself. This also covers name-based imports
    // and a concurrent replacement of a store on another replica.
    int changed = jdbcTemplate.update("""
        UPDATE blob_store
        SET endpoint = ?, region = ?, bucket = ?, prefix = ?, attributes_json = ?
        WHERE %s = ? AND type = ? AND COALESCE(NULLIF(%s, 'null'), '') = ?
        """.formatted(column, jsonColumns.extractText("attributes_json", "engine")),
        record.endpoint(),
        record.region(),
        record.bucket(),
        record.prefix(),
        jsonColumns.parameter(storageAttributes(record.attributes())),
        key, record.type(), record.storedEngine());
    if (changed == 0) {
      // MySQL with useAffectedRows=true also reports zero for an idempotent update.
      var current = "id".equals(column) ? findById(record.id()) : findByName(record.name());
      if (current.filter(record::hasSameBackend).isPresent()) return;
      throw new IllegalArgumentException("Blob store '" + record.name()
          + "' no longer exists or has a different type or engine. Create a new blob store instead.");
    }
  }

  public BlobStoreRecord upsertByName(BlobStoreRecord record) {
    Optional<BlobStoreRecord> existing = findByName(record.name());
    if (existing.isPresent()) {
      update(record);
      return findByName(record.name()).orElseThrow();
    }
    long id = insert(record);
    return findById(id).orElseThrow();
  }

  public Optional<BlobStoreRecord> findById(long id) {
    return jdbcTemplate.query("SELECT * FROM blob_store WHERE id = ?", rowMapper, id)
        .stream()
        .findFirst();
  }

  public Optional<BlobStoreRecord> findByName(String name) {
    return jdbcTemplate.query("SELECT * FROM blob_store WHERE name = ?", rowMapper, name)
        .stream()
        .findFirst();
  }

  public List<BlobStoreRecord> list() {
    return jdbcTemplate.query("SELECT * FROM blob_store ORDER BY name", rowMapper);
  }

  public int deleteById(long id) {
    return jdbcTemplate.update("DELETE FROM blob_store WHERE id = ?", id);
  }

  @Override
  public DeleteResult deleteEmptyById(long id) {
    // The caller owns the transaction. This lock serializes deletion with FK inserts
    // from other replicas so the checks and deletion describe one database state.
    // This is not an I/O drain barrier: unregistered writes/Check probes may race deletion.
    // Accept that rare admin race instead of adding coordination writes to every blob I/O.
    if (jdbcTemplate.queryForList("SELECT id FROM blob_store WHERE id = ? FOR UPDATE", Long.class, id)
        .isEmpty()) {
      return DeleteResult.NOT_FOUND;
    }
    if (hasReference("repository", id)) return DeleteResult.REPOSITORY_IN_USE;
    // Include soft-deleted blobs: registered objects may still need garbage collection.
    if (hasReference("asset_blob", id)) return DeleteResult.BLOBS_REMAIN;
    // pub_upload_session has ON DELETE SET NULL; guard it explicitly to retain its identity.
    if (hasReference("pub_upload_session", id) || hasReference("gitlfs_upload", id)) {
      return DeleteResult.UPLOADS_IN_PROGRESS;
    }
    return deleteById(id) == 1 ? DeleteResult.DELETED : DeleteResult.NOT_FOUND;
  }

  private boolean hasReference(String table, long id) {
    // Table names are fixed constants in this class, never request input.
    return !jdbcTemplate.queryForList(
        "SELECT 1 FROM " + table + " WHERE blob_store_id = ? LIMIT 1", Integer.class, id).isEmpty();
  }
}
