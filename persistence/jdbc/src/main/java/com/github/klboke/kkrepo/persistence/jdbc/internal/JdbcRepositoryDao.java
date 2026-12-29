package com.github.klboke.kkrepo.persistence.jdbc.internal;

import static com.github.klboke.kkrepo.persistence.jdbc.internal.support.JdbcRows.nullableInstant;
import static com.github.klboke.kkrepo.persistence.jdbc.internal.support.JdbcRows.nullableLong;

import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.core.security.EncryptionSecrets;
import com.github.klboke.kkrepo.core.security.SecretCipher;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.RepositoryRecord;
import com.github.klboke.kkrepo.persistence.jdbc.internal.support.EnumColumns;
import com.github.klboke.kkrepo.persistence.jdbc.internal.support.JdbcInserts;
import com.github.klboke.kkrepo.persistence.jdbc.internal.support.JdbcUpserts;
import com.github.klboke.kkrepo.persistence.jdbc.internal.support.JsonColumns;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.UnaryOperator;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

@Repository
public class JdbcRepositoryDao implements com.github.klboke.kkrepo.persistence.jdbc.api.RepositoryDao {
  static final List<String> SENSITIVE_PROXY_ATTRIBUTES =
      List.of("remotePassword", "remoteBearerToken", "outboundProxyPassword");

  private final JdbcTemplate jdbcTemplate;
  private final JsonColumns jsonColumns;
  private final RowMapper<RepositoryRecord> rowMapper;
  private final SecretCipher secretCipher;

  public JdbcRepositoryDao(JdbcTemplate jdbcTemplate, JsonColumns jsonColumns) {
    this(jdbcTemplate, jsonColumns, new SecretCipher(EncryptionSecrets.credentialSecret()));
  }

  @Autowired
  JdbcRepositoryDao(JdbcTemplate jdbcTemplate, JsonColumns jsonColumns, SecretCipher secretCipher) {
    this.jdbcTemplate = jdbcTemplate;
    this.jsonColumns = jsonColumns;
    this.secretCipher = secretCipher;
    this.rowMapper = (rs, rowNum) -> new RepositoryRecord(
        rs.getLong("id"),
        rs.getString("name"),
        EnumColumns.read(RepositoryFormat.class, rs.getString("format")),
        EnumColumns.read(RepositoryType.class, rs.getString("type")),
        rs.getString("recipe_name"),
        rs.getBoolean("online"),
        nullableLong(rs, "blob_store_id"),
        nullableLong(rs, "routing_rule_id"),
        rs.getString("proxy_remote_url"),
        rs.getString("version_policy"),
        rs.getString("layout_policy"),
        rs.getString("write_policy"),
        rs.getBoolean("strict_content_type_validation"),
        decryptAttributes(jsonColumns.read(rs.getString("attributes_json"))));
  }

  /**
   * Repository proxy credentials are third-party credentials held by the server. Encrypt them at
   * the DAO boundary so direct row reads never expose plaintext in {@code attributes_json}; reads
   * decrypt for runtime use and admin views can choose whether to mask them.
   */
  private Map<String, Object> storageAttributes(Map<String, Object> attributes) {
    return transformProxySensitive(attributes, secretCipher::encrypt);
  }

  private Map<String, Object> decryptAttributes(Map<String, Object> attributes) {
    return transformProxySensitive(attributes, secretCipher::decrypt);
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Object> transformProxySensitive(
      Map<String, Object> attributes, UnaryOperator<String> transform) {
    if (attributes == null || attributes.isEmpty()) {
      return attributes;
    }
    Object rawProxy = attributes.get("proxy");
    if (!(rawProxy instanceof Map<?, ?> rawMap)) {
      return attributes;
    }
    Map<String, Object> proxy = new LinkedHashMap<>((Map<String, Object>) rawMap);
    boolean changed = false;
    for (String key : SENSITIVE_PROXY_ATTRIBUTES) {
      if (proxy.get(key) instanceof String value && !value.isBlank()) {
        proxy.put(key, transform.apply(value));
        changed = true;
      }
    }
    if (!changed) {
      return attributes;
    }
    Map<String, Object> copy = new LinkedHashMap<>(attributes);
    copy.put("proxy", proxy);
    return copy;
  }

  @Transactional
  public long insert(RepositoryRecord record) {
    long id = JdbcInserts.insert(jdbcTemplate, """
        INSERT INTO repository
          (name, format, type, recipe_name, online, blob_store_id, routing_rule_id,
           proxy_remote_url, version_policy, layout_policy, write_policy,
           strict_content_type_validation, attributes_json)
        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
        """, ps -> {
      ps.setString(1, record.name());
      ps.setString(2, EnumColumns.write(record.format()));
      ps.setString(3, EnumColumns.write(record.type()));
      ps.setString(4, record.recipeName());
      ps.setBoolean(5, record.online());
      ps.setObject(6, record.blobStoreId());
      ps.setObject(7, record.routingRuleId());
      ps.setString(8, record.proxyRemoteUrl());
      ps.setString(9, record.versionPolicy());
      ps.setString(10, record.layoutPolicy());
      ps.setString(11, record.writePolicy());
      ps.setBoolean(12, record.strictContentTypeValidation());
      jsonColumns.bind(ps, 13, storageAttributes(record.attributes()));
    });
    insertDockerBindings(id, record);
    return id;
  }

  public Optional<RepositoryRecord> findById(long id) {
    return jdbcTemplate.query("SELECT * FROM repository WHERE id = ?", rowMapper, id)
        .stream()
        .findFirst();
  }

  @Override
  public List<RepositoryRecord> findByIds(java.util.Collection<Long> ids) {
    if (ids == null || ids.isEmpty()) {
      return List.of();
    }
    List<Long> distinct = ids.stream().filter(java.util.Objects::nonNull).distinct().toList();
    if (distinct.isEmpty()) {
      return List.of();
    }
    String placeholders = String.join(",", java.util.Collections.nCopies(distinct.size(), "?"));
    return jdbcTemplate.query(
        "SELECT * FROM repository WHERE id IN (" + placeholders + ") ORDER BY name",
        rowMapper,
        distinct.toArray());
  }

  @Override
  public Map<String, RepositoryRecord> findByNames(List<String> names) {
    Map<String, RepositoryRecord> result = new LinkedHashMap<>();
    for (int offset = 0; offset < names.size(); offset += 200) {
      var batch = names.subList(offset, Math.min(names.size(), offset + 200));
      String params = String.join(",", java.util.Collections.nCopies(batch.size(), "?"));
      var records = jdbcTemplate.query("SELECT * FROM repository WHERE name IN (" + params + ")",
          rowMapper, batch.toArray());
      for (var record : records) result.put(record.name(), record);
      // Some MySQL collations accept names that differ from the stored spelling.
      if (!records.isEmpty()) {
        for (String name : batch) {
          if (!result.containsKey(name)) findByName(name).ifPresent(record -> result.put(name, record));
        }
      }
    }
    result.keySet().retainAll(new java.util.HashSet<>(names));
    return result;
  }

  public Optional<RepositoryRecord> findByName(String name) {
    return jdbcTemplate.query("SELECT * FROM repository WHERE name = ?", rowMapper, name)
        .stream()
        .findFirst();
  }

  @Override
  public Optional<RepositoryRecord> lockByName(String name) {
    return jdbcTemplate.query("SELECT * FROM repository WHERE name = ? FOR UPDATE", rowMapper, name)
        .stream().findFirst();
  }

  @Override
  public boolean lockRepositoryForDeletion(long repositoryId) {
    // Skip a busy repository rather than waiting behind an upload, a migration cleanup or a
    // staging registration; the caller answers with a validation error and can retry.
    return !jdbcTemplate.queryForList(
        "SELECT id FROM repository WHERE id = ? FOR UPDATE SKIP LOCKED",
        Long.class, repositoryId).isEmpty();
  }

  @Override
  public Optional<Instant> findUpdatedAt(long id) {
    return jdbcTemplate.query(
        "SELECT updated_at FROM repository WHERE id = ?",
        (rs, rowNum) -> nullableInstant(rs, "updated_at"),
        id).stream().findFirst();
  }

  public List<RepositoryRecord> list() {
    return jdbcTemplate.query("SELECT * FROM repository ORDER BY name", rowMapper);
  }

  @Override
  public List<DockerConnectorRepository> listDockerConnectorRepositories() {
    return jdbcTemplate.query("""
        SELECT id, name, type, %s AS docker_settings
        FROM repository WHERE format = 'docker' ORDER BY name
        """.formatted(jsonColumns.extractJson("attributes_json", "docker")),
        (rs, row) -> new DockerConnectorRepository(rs.getLong("id"), rs.getString("name"),
            EnumColumns.read(RepositoryType.class, rs.getString("type")),
            jsonColumns.readObject(rs.getString("docker_settings"))));
  }

  @Transactional
  public void update(RepositoryRecord record) {
    jdbcTemplate.update("""
        UPDATE repository
        SET online = ?, blob_store_id = ?, routing_rule_id = ?, proxy_remote_url = ?,
            version_policy = ?, layout_policy = ?, write_policy = ?,
            strict_content_type_validation = ?, attributes_json = ?
        WHERE id = ?
        """,
        record.online(),
        record.blobStoreId(),
        record.routingRuleId(),
        record.proxyRemoteUrl(),
        record.versionPolicy(),
        record.layoutPolicy(),
        record.writePolicy(),
        record.strictContentTypeValidation(),
        jsonColumns.parameter(storageAttributes(record.attributes())),
        record.id());
    replaceDockerBindings(record.id(), record);
  }

  @Transactional
  public RepositoryRecord upsertByName(RepositoryRecord record) {
    Optional<RepositoryRecord> existing = findByName(record.name());
    if (existing.isPresent()) {
      jdbcTemplate.update("""
          UPDATE repository
          SET format = ?, type = ?, recipe_name = ?, online = ?, blob_store_id = ?,
              routing_rule_id = ?, proxy_remote_url = ?, version_policy = ?,
              layout_policy = ?, write_policy = ?, strict_content_type_validation = ?,
              attributes_json = ?
          WHERE name = ?
          """,
          EnumColumns.write(record.format()),
          EnumColumns.write(record.type()),
          record.recipeName(),
          record.online(),
          record.blobStoreId(),
          record.routingRuleId(),
          record.proxyRemoteUrl(),
          record.versionPolicy(),
          record.layoutPolicy(),
          record.writePolicy(),
          record.strictContentTypeValidation(),
          jsonColumns.parameter(storageAttributes(record.attributes())),
          record.name());
      replaceDockerBindings(existing.get().id(), record);
      return findByName(record.name()).orElseThrow();
    }
    long id = insert(record);
    return findById(id).orElseThrow();
  }

  private void replaceDockerBindings(long repositoryId, RepositoryRecord record) {
    jdbcTemplate.update("DELETE FROM docker_connector_binding WHERE repository_id = ?", repositoryId);
    insertDockerBindings(repositoryId, record);
  }

  private void insertDockerBindings(long repositoryId, RepositoryRecord record) {
    if (record.format() != RepositoryFormat.DOCKER || record.attributes() == null
        || !(record.attributes().get("docker") instanceof Map<?, ?> settings)) return;
    reserveDockerPort(repositoryId, "http", settings.get("connectorPort"), settings.get("connectorEnabled"));
    reserveDockerPort(repositoryId, "https", settings.get("httpsConnectorPort"), settings.get("httpsConnectorEnabled"));
  }

  private void reserveDockerPort(long repositoryId, String scheme, Object port, Object enabled) {
    if (port == null || (enabled != null && !Boolean.parseBoolean(enabled.toString()))) return;
    jdbcTemplate.update("INSERT INTO docker_connector_binding (port, repository_id, scheme) VALUES (?, ?, ?)",
        Integer.parseInt(port.toString()), repositoryId, scheme);
  }

  public int deleteById(long id) {
    return jdbcTemplate.update("DELETE FROM repository WHERE id = ?", id);
  }

  public boolean existsByName(String name) {
    Integer count = jdbcTemplate.queryForObject(
        "SELECT COUNT(*) FROM repository WHERE name = ?", Integer.class, name);
    return count != null && count > 0;
  }

  public void addMember(long groupRepositoryId, long memberRepositoryId, int sortOrder) {
    JdbcUpserts.updateThenInsert(
        jdbcTemplate,
        """
        UPDATE repository_member SET sort_order = ?
        WHERE repository_id = ? AND member_repository_id = ?
        """,
        new Object[]{sortOrder, groupRepositoryId, memberRepositoryId},
        """
        INSERT INTO repository_member (repository_id, member_repository_id, sort_order)
        VALUES (?, ?, ?)
        """,
        new Object[]{groupRepositoryId, memberRepositoryId, sortOrder});
  }

  public List<RepositoryRecord> listMembers(long groupRepositoryId) {
    return jdbcTemplate.query("""
        SELECT r.*
        FROM repository_member rm
        JOIN repository r ON r.id = rm.member_repository_id
        WHERE rm.repository_id = ?
        ORDER BY rm.sort_order
        """, rowMapper, groupRepositoryId);
  }

  /**
   * Batch-load every group's ordered member names in a single query, keyed by group repository id.
   * Replaces the per-group {@link #listMembers(long)} fan-out when assembling the full catalog.
   */
  public Map<Long, List<String>> listAllGroupMembers() {
    Map<Long, List<String>> membersByGroupId = new LinkedHashMap<>();
    jdbcTemplate.query("""
        SELECT rm.repository_id AS group_id, r.name AS member_name
        FROM repository_member rm
        JOIN repository r ON r.id = rm.member_repository_id
        ORDER BY rm.repository_id, rm.sort_order
        """, rs -> {
          long groupId = rs.getLong("group_id");
          String memberName = rs.getString("member_name");
          membersByGroupId.computeIfAbsent(groupId, ignored -> new ArrayList<>()).add(memberName);
        });
    return membersByGroupId;
  }

  public void clearMembers(long groupRepositoryId) {
    jdbcTemplate.update("DELETE FROM repository_member WHERE repository_id = ?", groupRepositoryId);
  }

  public void replaceMembers(long groupRepositoryId, List<Long> memberRepositoryIds) {
    clearMembers(groupRepositoryId);
    int order = 0;
    for (Long memberId : memberRepositoryIds) {
      addMember(groupRepositoryId, memberId, order++);
    }
  }

  public List<RepositoryRecord> listGroupsContaining(long memberRepositoryId) {
    return jdbcTemplate.query("""
        SELECT r.*
        FROM repository_member rm
        JOIN repository r ON r.id = rm.repository_id
        WHERE rm.member_repository_id = ?
        ORDER BY r.name
        """, rowMapper, memberRepositoryId);
  }

  public List<String> findNamesUsingBlobStore(long blobStoreId) {
    return jdbcTemplate.queryForList(
        "SELECT name FROM repository WHERE blob_store_id = ? ORDER BY name",
        String.class,
        blobStoreId);
  }

  @Override
  public Map<Long, List<Long>> findParentGroupIds(List<Long> memberRepositoryIds) {
    if (memberRepositoryIds == null || memberRepositoryIds.isEmpty()) return Map.of();
    List<Long> ids = memberRepositoryIds.stream().filter(java.util.Objects::nonNull).distinct().toList();
    Map<Long, List<Long>> parents = new LinkedHashMap<>();
    for (int offset = 0; offset < ids.size(); offset += 500) {
      List<Long> batch = ids.subList(offset, Math.min(offset + 500, ids.size()));
      String placeholders = String.join(",", java.util.Collections.nCopies(batch.size(), "?"));
      jdbcTemplate.query("""
          SELECT rm.member_repository_id, r.id AS group_id
          FROM repository_member rm
          JOIN repository r ON r.id = rm.repository_id
          WHERE rm.member_repository_id IN (%s)
          ORDER BY rm.member_repository_id, r.name
          """.formatted(placeholders), rs -> {
            parents.computeIfAbsent(rs.getLong("member_repository_id"), ignored -> new ArrayList<>())
                .add(rs.getLong("group_id"));
          }, batch.toArray());
    }
    return parents;
  }

  public boolean hasComponents(long repositoryId) {
    Integer count = jdbcTemplate.queryForObject(
        "SELECT COUNT(*) FROM component WHERE repository_id = ?", Integer.class, repositoryId);
    return count != null && count > 0;
  }
}
