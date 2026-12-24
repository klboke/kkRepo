package com.github.klboke.kkrepo.persistence.postgresql;

import com.github.klboke.kkrepo.persistence.jdbc.api.ComponentSearchFilter.KeywordCriterion;
import com.github.klboke.kkrepo.persistence.jdbc.spi.AlpinePersistenceDialect;
import com.github.klboke.kkrepo.persistence.jdbc.spi.ComponentPersistenceDialect;
import com.github.klboke.kkrepo.persistence.jdbc.spi.CondaPersistenceDialect;
import com.github.klboke.kkrepo.persistence.jdbc.spi.ConanPersistenceDialect;
import com.github.klboke.kkrepo.persistence.jdbc.spi.CoordinationPersistenceDialect;
import com.github.klboke.kkrepo.persistence.jdbc.spi.DatabaseDialect;
import com.github.klboke.kkrepo.persistence.jdbc.spi.DatabaseType;
import com.github.klboke.kkrepo.persistence.jdbc.spi.DirectoryDeletionSql;
import com.github.klboke.kkrepo.persistence.jdbc.spi.JsonPersistenceDialect;
import com.github.klboke.kkrepo.persistence.jdbc.spi.HuggingFacePersistenceDialect;
import com.github.klboke.kkrepo.persistence.jdbc.spi.MigrationPersistenceDialect;
import com.github.klboke.kkrepo.persistence.jdbc.spi.RPersistenceDialect;
import com.github.klboke.kkrepo.persistence.jdbc.spi.SearchPersistenceDialect;
import com.github.klboke.kkrepo.persistence.jdbc.spi.SecurityPersistenceDialect;
import com.github.klboke.kkrepo.persistence.jdbc.spi.TextPrefixes;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.util.ArrayList;
import java.util.List;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.postgresql.util.PGobject;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcOperations;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.PreparedStatementSetter;

/** PostgreSQL 12+ implementation of the shared persistence dialect contracts. */
public final class PostgreSqlDatabaseDialect implements DatabaseDialect {
  @Override
  public String persistenceHash(String expression) {
    return "sha256(convert_to(" + expression + ", 'UTF8') || decode('00', 'hex'))";
  }

  private final PostgreSqlJsonPersistenceDialect json = new PostgreSqlJsonPersistenceDialect();
  private final AlpinePersistenceDialect alpine = new PostgreSqlAlpinePersistenceDialect();
  private final RPersistenceDialect r = new PostgreSqlRPersistenceDialect();
  private final ComponentPersistenceDialect components =
      new PostgreSqlComponentPersistenceDialect(json);
  private final CondaPersistenceDialect conda = new PostgreSqlCondaPersistenceDialect();
  private final ConanPersistenceDialect conan = new PostgreSqlConanPersistenceDialect();
  private final HuggingFacePersistenceDialect huggingFace =
      new PostgreSqlHuggingFacePersistenceDialect();
  private final CoordinationPersistenceDialect coordination =
      new PostgreSqlCoordinationPersistenceDialect();
  private final SearchPersistenceDialect search = new PostgreSqlSearchPersistenceDialect();
  private final SecurityPersistenceDialect security =
      new PostgreSqlSecurityPersistenceDialect(json);
  private final MigrationPersistenceDialect migrations =
      new PostgreSqlMigrationPersistenceDialect(json);

  private final String selectedIdsInRepository = " IN (" + json.selectLongsFromArray("id") + ") AND repository_id = ?";
  private final DirectoryDeletionSql directoryDeletion = new DirectoryDeletionSql(
      "SELECT id FROM component WHERE id" + selectedIdsInRepository + " ORDER BY id FOR UPDATE",
      "SELECT id FROM asset WHERE id" + selectedIdsInRepository + " ORDER BY id FOR UPDATE",
      "SELECT id FROM browse_node WHERE asset_id" + selectedIdsInRepository + " AND parent_id = ? ORDER BY id FOR UPDATE",
      "SELECT id FROM browse_node WHERE parent_id IN (" + json.selectLongsFromArray("id") + ") LIMIT 1 FOR UPDATE",
      "DELETE FROM browse_node WHERE id" + selectedIdsInRepository + " AND parent_id = ?",
      "DELETE FROM asset WHERE id" + selectedIdsInRepository,
      "DELETE FROM component c WHERE c.id" + selectedIdsInRepository
          + " AND NOT EXISTS (SELECT 1 FROM asset a WHERE a.component_id = c.id)");

  @Override
  public DirectoryDeletionSql directoryDeletion() {
    return directoryDeletion;
  }

  @Override
  public DatabaseType type() {
    return DatabaseType.POSTGRESQL;
  }

  @Override
  public String foreignKeyReferenceLock() {
    return "FOR KEY SHARE";
  }

  @Override
  public String materializedCteModifier() {
    return "MATERIALIZED";
  }

  @Override
  public String unboundAssetRepositoryExpression() {
    return "CASE WHEN component_id IS NULL THEN repository_id END";
  }

  @Override
  public ComponentPersistenceDialect components() {
    return components;
  }

  @Override
  public AlpinePersistenceDialect alpine() {
    return alpine;
  }

  @Override
  public RPersistenceDialect r() {
    return r;
  }

  @Override
  public CondaPersistenceDialect conda() {
    return conda;
  }

  @Override
  public ConanPersistenceDialect conan() {
    return conan;
  }

  @Override
  public HuggingFacePersistenceDialect huggingFace() {
    return huggingFace;
  }

  @Override
  public CoordinationPersistenceDialect coordination() {
    return coordination;
  }

  @Override
  public JsonPersistenceDialect json() {
    return json;
  }

  @Override
  public SearchPersistenceDialect search() {
    return search;
  }

  @Override
  public SecurityPersistenceDialect security() {
    return security;
  }

  @Override
  public MigrationPersistenceDialect migrations() {
    return migrations;
  }

  private static final class PostgreSqlAlpinePersistenceDialect
      implements AlpinePersistenceDialect {
    @Override
    public KeysetCursor packageNameIdCursor(String packageName, long packageId) {
      return new KeysetCursor(
          "(package_name, id) > (?, ?)",
          List.of(packageName, packageId));
    }

    @Override
    public String pendingSuitesSql() {
      return """
          SELECT suite.* FROM alpine_suite_state suite
          WHERE suite.publish_pending = TRUE
            AND (suite.desired_at <= ?
              OR COALESCE(suite.pending_since, suite.desired_at) <= ?)
            AND (suite.last_error_at IS NULL OR suite.last_error_at <= ?)
            AND (SELECT r.online AND r.format = 'alpine'
                    AND r.type IN ('hosted', 'proxy', 'group')
                 FROM repository r WHERE r.id = suite.repository_id)
          ORDER BY suite.desired_at, suite.repository_id, suite.distribution_name
          LIMIT ?
          """;
    }

    @Override
    public String snapshotCleanupCandidatesSql() {
      return """
          SELECT candidate.* FROM alpine_snapshot candidate
          WHERE candidate.published_at IS NOT NULL AND candidate.created_at < ?
            AND candidate.revision <> (
              SELECT suite.published_revision FROM alpine_suite_state suite
              WHERE suite.repository_id = candidate.repository_id
                AND suite.distribution_name = candidate.distribution_name)
            AND EXISTS (
              SELECT 1 FROM alpine_snapshot newer
              WHERE newer.repository_id = candidate.repository_id
                AND newer.distribution_name = candidate.distribution_name
                AND newer.published_at IS NOT NULL
                AND newer.revision > candidate.revision
              ORDER BY newer.revision DESC
              LIMIT 1 OFFSET ?)
          ORDER BY candidate.created_at, candidate.repository_id,
            candidate.distribution_name, candidate.revision
          LIMIT ?
          """;
    }
  }

  private static final class PostgreSqlRPersistenceDialect implements RPersistenceDialect {
    @Override
    public KeysetCursor packageNameIdCursor(String packageName, long packageId) {
      return new KeysetCursor("(package_name, id) > (?, ?)", List.of(packageName, packageId));
    }

    @Override
    public String pendingSuitesSql() {
      return """
          SELECT suite.* FROM r_suite_state suite
          JOIN repository repository_row ON repository_row.id = suite.repository_id
          WHERE suite.publish_pending = TRUE
            AND (suite.desired_at <= ?
              OR COALESCE(suite.pending_since, suite.desired_at) <= ?)
            AND (suite.last_error_at IS NULL OR suite.last_error_at <= ?)
            AND repository_row.online = TRUE AND repository_row.format = 'r'
            AND repository_row.type IN ('hosted', 'proxy', 'group')
          ORDER BY suite.desired_at, suite.repository_id, suite.distribution_name
          LIMIT ?
          """;
    }

    @Override
    public String snapshotCleanupCandidatesSql() {
      return """
          SELECT candidate.* FROM r_snapshot candidate
          WHERE candidate.published_at IS NOT NULL AND candidate.created_at < ?
            AND candidate.revision <> (
              SELECT suite.published_revision FROM r_suite_state suite
              WHERE suite.repository_id = candidate.repository_id
                AND suite.distribution_name = candidate.distribution_name)
            AND candidate.revision < (
              SELECT newer.revision FROM r_snapshot newer
              WHERE newer.repository_id = candidate.repository_id
                AND newer.distribution_name = candidate.distribution_name
                AND newer.published_at IS NOT NULL
              ORDER BY newer.revision DESC
              LIMIT 1 OFFSET ?)
          ORDER BY candidate.created_at, candidate.repository_id,
            candidate.distribution_name, candidate.revision
          LIMIT ?
          """;
    }
  }

  private static final class PostgreSqlComponentPersistenceDialect
      implements ComponentPersistenceDialect {
    private static final Pattern COLUMN = Pattern.compile("(?:[a-z_]+\\.)?[a-z_]+");
    private static final String UPSERT_RETURNING_ID_SQL = """
        INSERT INTO component
          (repository_id, format, namespace, name, version, kind, coordinate_hash,
           attributes_json, last_updated_at)
        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
        ON CONFLICT (repository_id, coordinate_hash)
        DO UPDATE SET last_updated_at = EXCLUDED.last_updated_at
        RETURNING id
        """;
    private static final String UPSERT_SEARCH_DOCUMENT_SQL = """
        INSERT INTO component_search
          (component_id, repository_id, format, namespace, name, version, keywords, refreshed_at)
        VALUES (?, ?, ?, ?, ?, ?, ?, CURRENT_TIMESTAMP)
        ON CONFLICT (component_id) DO UPDATE SET
          repository_id = EXCLUDED.repository_id,
          format = EXCLUDED.format,
          namespace = EXCLUDED.namespace,
          name = EXCLUDED.name,
          version = EXCLUDED.version,
          keywords = EXCLUDED.keywords,
          refreshed_at = CURRENT_TIMESTAMP
        """;

    private final JsonPersistenceDialect json;

    private PostgreSqlComponentPersistenceDialect(JsonPersistenceDialect json) {
      this.json = json;
    }

    @Override
    public long upsertAndReturnId(JdbcOperations jdbc, ComponentUpsert command) {
      Long id = jdbc.execute((ConnectionCallback<Long>) connection -> {
        try (PreparedStatement statement = connection.prepareStatement(UPSERT_RETURNING_ID_SQL)) {
            statement.setLong(1, command.repositoryId());
            statement.setString(2, command.format());
            statement.setString(3, command.namespace());
            statement.setString(4, command.name());
            statement.setString(5, command.version());
            statement.setString(6, command.kind());
            statement.setBytes(7, command.coordinateHash());
            json.bind(statement, 8, command.attributesJson());
            statement.setTimestamp(9, command.lastUpdatedAt());
          try (var resultSet = statement.executeQuery()) {
            return resultSet.next() ? resultSet.getLong(1) : null;
          }
        }
      });
      if (id == null || id <= 0) {
        throw new IllegalStateException("Component upsert did not return an id");
      }
      return id;
    }

    @Override
    public String caseSensitiveText(String expression) {
      return "(" + expression + ") COLLATE \"C\"";
    }

    @Override
    public boolean requiresCoordinatePrefixEquality() {
      return true;
    }

    /**
     * Reaches the {@code (repository_id, left(column, 191) COLLATE "C", id)} indexes with explicit
     * bounds rather than LIKE, which a generic plan of a server-prepared statement cannot turn into
     * an index range. The recheck covers prefixes longer than the indexed 191 code points.
     */
    @Override
    public TextMatchClause caseSensitivePrefix(String column, String prefix) {
      if (!COLUMN.matcher(column).matches()) {
        throw new IllegalArgumentException("Unsafe component column: " + column);
      }
      String key = caseSensitiveText("left(" + column + ", 191)");
      String recheck = caseSensitiveText("left(" + column + ", ?)") + " = ?";
      List<Object> arguments = new ArrayList<>();
      String range;
      if (TextPrefixes.codePointLength(prefix) >= 191) {
        range = key + " = ?";
        arguments.add(TextPrefixes.leftCodePoints(prefix, 191));
      } else {
        String upper = TextPrefixes.successor(prefix);
        range = upper == null ? key + " >= ?" : key + " >= ? AND " + key + " < ?";
        arguments.add(prefix);
        if (upper != null) {
          arguments.add(upper);
        }
      }
      arguments.add(TextPrefixes.codePointLength(prefix));
      arguments.add(prefix);
      return new TextMatchClause(range + " AND " + recheck, arguments);
    }

    @Override
    public void upsertSearchDocument(JdbcOperations jdbc, ComponentSearchDocument document) {
      jdbc.update(
          UPSERT_SEARCH_DOCUMENT_SQL,
          document.componentId(),
          document.repositoryId(),
          document.format(),
          document.namespace(),
          document.name(),
          document.version(),
          document.keywords());
    }
  }

  private static final class PostgreSqlCoordinationPersistenceDialect
      implements CoordinationPersistenceDialect {
    @Override
    public boolean writable(JdbcOperations jdbc) {
      return Boolean.TRUE.equals(jdbc.queryForObject(
          "SELECT current_setting('transaction_read_only') = 'off' AND NOT pg_is_in_recovery()", Boolean.class));
    }

    private static final Pattern COLUMN = Pattern.compile("[A-Za-z0-9_.]+");

    @Override
    public void ensureMavenSnapshotFamily(JdbcOperations jdbc, long repositoryId, byte[] pathHash,
        String path, String groupId, String artifactId, String baseVersion) {
      jdbc.update("""
          INSERT INTO maven_snapshot_family (repository_id, path_hash, path, group_id, artifact_id, base_version)
          VALUES (?, ?, ?, ?, ?, ?)
          ON CONFLICT (repository_id, path_hash) DO NOTHING
          """, repositoryId, pathHash, path, groupId, artifactId, baseVersion);
    }

    @Override
    public long bumpCacheVersion(JdbcOperations jdbc, String name) {
      Long version = jdbc.queryForObject("""
          INSERT INTO cache_version (name, version, updated_at)
          VALUES (?, 1, CURRENT_TIMESTAMP)
          ON CONFLICT (name) DO UPDATE SET
            version = cache_version.version + 1,
            updated_at = EXCLUDED.updated_at
          RETURNING version
          """, Long.class, name);
      return version == null ? 0 : version;
    }

    @Override
    public String oldestBacklogAgeSecondsExpression(String timestampColumn) {
      if (timestampColumn == null || !COLUMN.matcher(timestampColumn).matches()) {
        throw new IllegalArgumentException("Unsafe timestamp column: " + timestampColumn);
      }
      return "COALESCE(EXTRACT(EPOCH FROM (CURRENT_TIMESTAMP - MIN("
          + timestampColumn + "))), 0)";
    }
  }

  private static final class PostgreSqlConanPersistenceDialect
      implements ConanPersistenceDialect {
    private static final String RECIPE_NAME_RANGE_SQL = """
        SELECT * FROM conan_recipe
        WHERE repository_id = ? AND name_key >= ? AND name_key < ? AND id > ?
        ORDER BY id
        LIMIT ?
        """;

    @Override
    public String recipeNameRangeSql() {
      return RECIPE_NAME_RANGE_SQL;
    }
  }

  private static final class PostgreSqlCondaPersistenceDialect
      implements CondaPersistenceDialect {
    private static final String INSERT_CHANNEL_STATE_IF_ABSENT_SQL = """
        INSERT INTO conda_channel_state
          (repository_id, channel_key, channel_key_hash, subdir, metadata_sha256,
           package_base_url, revision, indexed_at, updated_at)
        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
        ON CONFLICT (repository_id, channel_key_hash, subdir) DO NOTHING
        """;
    private static final String INSERT_COORDINATE_LEASE_IF_ABSENT_SQL = """
        INSERT INTO conda_coordinate_lease
          (lease_key, owner, fencing_token, attempt_count, expires_at, updated_at)
        VALUES (?, ?, 1, 1, ?, ?)
        ON CONFLICT (lease_key) DO NOTHING
        """;

    @Override
    public String insertChannelStateIfAbsentSql() {
      return INSERT_CHANNEL_STATE_IF_ABSENT_SQL;
    }

    @Override
    public String insertCoordinateLeaseIfAbsentSql() {
      return INSERT_COORDINATE_LEASE_IF_ABSENT_SQL;
    }

    @Override
    public int streamingFetchSize() {
      return 512;
    }
  }

  private static final class PostgreSqlHuggingFacePersistenceDialect
      implements HuggingFacePersistenceDialect {
    @Override
    public String insertFetchLeaseIfAbsentSql() {
      return """
          INSERT INTO proxy_fetch_lease
            (repository_id, fetch_key, fetch_key_hash, owner, fencing_token, attempt_count,
             expires_at, updated_at)
          VALUES (?, ?, ?, ?, 1, 1, ?, ?)
          ON CONFLICT (repository_id, fetch_key_hash) DO NOTHING
          """;
    }
  }

  private static final class PostgreSqlJsonPersistenceDialect
      implements JsonPersistenceDialect {
    private static final Pattern IDENTIFIER = Pattern.compile("[A-Za-z0-9_.]+");
    private static final Pattern PATH_PART = Pattern.compile("[A-Za-z0-9_]+");

    @Override
    public Object jdbcValue(String json) {
      try {
        PGobject value = new PGobject();
        value.setType("jsonb");
        value.setValue(json);
        return value;
      } catch (SQLException e) {
        throw new IllegalArgumentException("Invalid JSONB value", e);
      }
    }

    @Override
    public void bind(PreparedStatement statement, int index, String json) throws SQLException {
      statement.setObject(index, jdbcValue(json));
    }

    @Override
    public String extractJson(String column, String... path) {
      return column(column) + " #> '" + path(path) + "'";
    }

    @Override
    public String extractText(String column, String... path) {
      return column(column) + " #>> '" + path(path) + "'";
    }

    @Override
    public String extractTextAtKey(String column, String... parentPath) {
      return "(" + column(column) + " #> '" + path(parentPath) + "') ->> CAST(? AS text)";
    }

    @Override
    public String setBoolean(String column, boolean value, String... path) {
      return "jsonb_set(" + column(column) + ", '" + path(path) + "', '"
          + value + "'::jsonb, true)";
    }

    @Override
    public String setText(String column, String... path) {
      return "jsonb_set(" + column(column) + ", '" + path(path)
          + "', to_jsonb(CAST(? AS text)), true)";
    }

    @Override
    public String selectLongsFromArray(String columnAlias) {
      String alias = column(columnAlias);
      return """
          SELECT CAST(value AS BIGINT) AS %s
          FROM jsonb_array_elements_text(CAST(? AS jsonb)) AS scope(value)
          """.formatted(alias);
    }

    @Override
    public String textArrayContainsIgnoreCase(String arrayColumn, String valueExpression) {
      return """
          EXISTS (
            SELECT 1
            FROM jsonb_array_elements_text(CAST(%s AS jsonb)) AS array_element(element_text)
            WHERE LOWER(array_element.element_text) = LOWER(%s)
          )
          """.formatted(arrayColumn, valueExpression);
    }

    private static String column(String value) {
      if (value == null || !IDENTIFIER.matcher(value).matches()) {
        throw new IllegalArgumentException("Unsafe JSON column: " + value);
      }
      return value;
    }

    private static String path(String... parts) {
      if (parts == null || parts.length == 0) {
        throw new IllegalArgumentException("JSON path is required");
      }
      List<String> validated = new ArrayList<>(parts.length);
      for (String part : parts) {
        if (part == null || !PATH_PART.matcher(part).matches()) {
          throw new IllegalArgumentException("Unsafe JSON path part: " + part);
        }
        validated.add(part);
      }
      return "{" + String.join(",", validated) + "}";
    }
  }

  private static final class PostgreSqlSearchPersistenceDialect
      implements SearchPersistenceDialect {
    private static final Pattern ALIAS = Pattern.compile("[A-Za-z0-9_]+");

    @Override
    public String componentSearchPredicate(String searchAlias) {
      if (searchAlias == null || !ALIAS.matcher(searchAlias).matches()) {
        throw new IllegalArgumentException("Unsafe component search alias: " + searchAlias);
      }
      return searchAlias + ".search_vector @@ to_tsquery('simple', ?)";
    }

    @Override
    public String prepareComponentQuery(String keyword) {
      if (keyword == null || keyword.isBlank()) {
        return "";
      }
      List<String> terms = new ArrayList<>();
      StringBuilder token = new StringBuilder();
      for (int index = 0; index < keyword.length(); index++) {
        char value = keyword.charAt(index);
        if (Character.isLetterOrDigit(value)) {
          token.append(Character.toLowerCase(value));
        } else {
          addTerm(terms, token);
        }
      }
      addTerm(terms, token);
      return String.join(" & ", terms);
    }

    @Override
    public KeywordMatch matchKeyword(String searchAlias, KeywordCriterion keyword) {
      String query = keyword.words().stream()
          .map(word -> word.prefix() ? word.text() + ":*" : word.text())
          .collect(Collectors.joining(" & "));
      return new KeywordMatch(componentSearchPredicate(searchAlias), List.of(query), query);
    }

    @Override
    public String componentSearchOrderBy(String componentAlias) {
      if (componentAlias == null || !ALIAS.matcher(componentAlias).matches()) {
        throw new IllegalArgumentException("Unsafe component search alias: " + componentAlias);
      }
      return componentAlias + ".last_updated_at DESC NULLS LAST, "
          + componentAlias + ".id DESC";
    }

    private static void addTerm(List<String> terms, StringBuilder token) {
      if (!token.isEmpty()) {
        terms.add(token + ":*");
        token.setLength(0);
      }
    }
  }

  private static final class PostgreSqlSecurityPersistenceDialect
      implements SecurityPersistenceDialect {
    @Override
    public String insertScanTasksIfAbsent(String insertSql) {
      return insertSql + " ON CONFLICT DO NOTHING";
    }

    private final JsonPersistenceDialect json;

    private PostgreSqlSecurityPersistenceDialect(JsonPersistenceDialect json) {
      this.json = json;
    }

    @Override
    public String claimScanCandidatesSql(boolean preferEvents) {
      // Keep the parent lookup parameterized even when only a few candidates are pending.
      return """
          SELECT c.*
          FROM security_scan_candidate c
          JOIN LATERAL (
            SELECT a.id FROM asset a WHERE a.id = c.asset_id
            LIMIT 1 FOR KEY SHARE SKIP LOCKED
          ) locked_asset ON TRUE
          WHERE c.pending = TRUE
          ORDER BY %sc.changed_at, c.asset_id
          LIMIT ?
          FOR UPDATE OF c SKIP LOCKED
          """.formatted(preferEvents ? "c.from_content_event DESC, " : "");
    }

    @Override
    public boolean insertScanCandidate(
        JdbcTemplate jdbc, String sql, PreparedStatementSetter bind) {
      return jdbc.update(sql + " ON CONFLICT (asset_id) DO NOTHING", bind) > 0;
    }

    @Override
    public OptionalLong insertScannerSnapshot(
        JdbcTemplate jdbc, String sql, PreparedStatementSetter bind) {
      return jdbc.query(sql + " ON CONFLICT (snapshot_fingerprint) DO NOTHING RETURNING id", bind,
          PostgreSqlSecurityPersistenceDialect::insertedId);
    }

    @Override
    public OptionalLong insertScanRun(
        JdbcTemplate jdbc, String sql, PreparedStatementSetter bind) {
      return jdbc.query(sql + " ON CONFLICT (match_fingerprint) DO NOTHING RETURNING id", bind,
          PostgreSqlSecurityPersistenceDialect::insertedId);
    }

    @Override
    public OptionalInt insertScanFindings(
        JdbcTemplate jdbc, String sql, PreparedStatementSetter bind) {
      return OptionalInt.of(
          jdbc.update(sql + " ON CONFLICT (scan_run_id, finding_key_hash) DO NOTHING", bind));
    }

    @Override
    public void insertScanRunSubject(
        JdbcTemplate jdbc, String sql, PreparedStatementSetter bind) {
      jdbc.update(sql + """
           ON CONFLICT (scan_run_id, repository_id, asset_id, profile_id, content_generation)
           DO NOTHING
          """, bind);
    }

    @Override
    public OptionalLong insertCandidateTask(
        JdbcTemplate jdbc, String sql, PreparedStatementSetter bind) {
      return jdbc.query(sql + " ON CONFLICT (dedupe_key) DO NOTHING RETURNING id", bind,
          PostgreSqlSecurityPersistenceDialect::insertedId);
    }

    @Override
    public OptionalLong insertScanTask(
        JdbcTemplate jdbc, String sql, PreparedStatementSetter bind) {
      // A replay can hit the dedupe key or the idempotency key, so no conflict target is given.
      return jdbc.query(sql + " ON CONFLICT DO NOTHING RETURNING id", bind,
          PostgreSqlSecurityPersistenceDialect::insertedId);
    }

    private static OptionalLong insertedId(ResultSet rs) throws SQLException {
      return rs.next() ? OptionalLong.of(rs.getLong(1)) : OptionalLong.empty();
    }

    @Override
    public boolean insertCandidateState(
        JdbcTemplate jdbc, String sql, PreparedStatementSetter bind) {
      return jdbc.update(sql + " ON CONFLICT (asset_id, profile_id) DO NOTHING", bind) > 0;
    }

    @Override
    public void insertPrivilegeIfAbsent(JdbcOperations jdbc, PrivilegeInsert privilege) {
      jdbc.update("""
          INSERT INTO security_privilege
            (privilege_id, name, description, type, read_only, properties_json)
          VALUES (?, ?, ?, ?, ?, ?)
          ON CONFLICT (privilege_id) DO NOTHING
          """,
          privilege.privilegeId(),
          privilege.name(),
          privilege.description(),
          privilege.type(),
          privilege.readOnly(),
          json.jdbcValue(privilege.propertiesJson()));
    }

    @Override
    public void assignRoleIfAbsent(JdbcOperations jdbc, long userId, String roleId) {
      jdbc.update("""
          INSERT INTO security_user_role (user_id, role_id)
          VALUES (?, ?)
          ON CONFLICT (user_id, role_id) DO NOTHING
          """, userId, roleId);
    }

    @Override
    public void grantPrivilegeIfAbsent(
        JdbcOperations jdbc,
        String roleId,
        String privilegeId) {
      jdbc.update("""
          INSERT INTO security_role_privilege (role_id, privilege_id)
          VALUES (?, ?)
          ON CONFLICT (role_id, privilege_id) DO NOTHING
          """, roleId, privilegeId);
    }

    @Override
    public void inheritRoleIfAbsent(
        JdbcOperations jdbc,
        String roleId,
        String childRoleId) {
      jdbc.update("""
          INSERT INTO security_role_inheritance (role_id, child_role_id)
          VALUES (?, ?)
          ON CONFLICT (role_id, child_role_id) DO NOTHING
          """, roleId, childRoleId);
    }
  }

  private static final class PostgreSqlMigrationPersistenceDialect
      implements MigrationPersistenceDialect {
    private static final String UPSERT_DISCOVERED_ASSET_SQL = """
        INSERT INTO repository_data_migration_asset
          (repository_job_id, source_asset_id, source_component_id, source_path, source_path_hash,
           format, namespace, name, version, asset_kind, content_type, size, source_blob_ref,
           source_last_updated_at, source_last_downloaded_at, source_blob_created_at,
           source_blob_updated_at, source_created_by, source_created_by_ip, status,
           migrated_at, target_component_id, target_asset_id, target_asset_blob_id, metadata_json)
        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
        ON CONFLICT (repository_job_id, source_path_hash) DO UPDATE SET
          source_asset_id = EXCLUDED.source_asset_id,
          source_component_id = EXCLUDED.source_component_id,
          format = EXCLUDED.format,
          namespace = EXCLUDED.namespace,
          name = EXCLUDED.name,
          version = EXCLUDED.version,
          asset_kind = EXCLUDED.asset_kind,
          content_type = EXCLUDED.content_type,
          size = EXCLUDED.size,
          source_blob_ref = EXCLUDED.source_blob_ref,
          source_last_updated_at = EXCLUDED.source_last_updated_at,
          source_last_downloaded_at = EXCLUDED.source_last_downloaded_at,
          source_blob_created_at = EXCLUDED.source_blob_created_at,
          source_blob_updated_at = EXCLUDED.source_blob_updated_at,
          source_created_by = EXCLUDED.source_created_by,
          source_created_by_ip = EXCLUDED.source_created_by_ip,
          status = CASE
            WHEN repository_data_migration_asset.status = 'migrated'
              THEN repository_data_migration_asset.status
            ELSE EXCLUDED.status END,
          attempts = CASE
            WHEN repository_data_migration_asset.status = 'migrated'
              OR EXCLUDED.status = 'migrated'
              THEN repository_data_migration_asset.attempts
            ELSE 0 END,
          claimed_at = CASE
            WHEN repository_data_migration_asset.status = 'migrated'
              OR EXCLUDED.status = 'migrated'
              THEN repository_data_migration_asset.claimed_at
            ELSE NULL END,
          migrated_at = CASE
            WHEN repository_data_migration_asset.status = 'migrated'
              THEN repository_data_migration_asset.migrated_at
            ELSE EXCLUDED.migrated_at END,
          target_component_id = CASE
            WHEN repository_data_migration_asset.status = 'migrated'
              AND repository_data_migration_asset.target_component_id IS NOT NULL
              THEN repository_data_migration_asset.target_component_id
            ELSE EXCLUDED.target_component_id END,
          target_asset_id = CASE
            WHEN repository_data_migration_asset.status = 'migrated'
              AND repository_data_migration_asset.target_asset_id IS NOT NULL
              THEN repository_data_migration_asset.target_asset_id
            ELSE EXCLUDED.target_asset_id END,
          target_asset_blob_id = CASE
            WHEN repository_data_migration_asset.status = 'migrated'
              AND repository_data_migration_asset.target_asset_blob_id IS NOT NULL
              THEN repository_data_migration_asset.target_asset_blob_id
            ELSE EXCLUDED.target_asset_blob_id END,
          last_error = CASE
            WHEN repository_data_migration_asset.status = 'migrated'
              THEN repository_data_migration_asset.last_error
            ELSE NULL END,
          metadata_json = EXCLUDED.metadata_json
        """;

    private final JsonPersistenceDialect json;

    private PostgreSqlMigrationPersistenceDialect(JsonPersistenceDialect json) {
      this.json = json;
    }

    @Override
    public String leaseCutoff() {
      return "CURRENT_TIMESTAMP(3) - (? * INTERVAL '1 second')";
    }

    @Override
    public void upsertDiscoveredAssets(JdbcOperations jdbc, List<DiscoveredAsset> assets) {
      jdbc.batchUpdate(UPSERT_DISCOVERED_ASSET_SQL, assets, Math.min(assets.size(), 500),
          (statement, asset) -> bind(statement, asset));
    }

    private void bind(PreparedStatement statement, DiscoveredAsset asset) throws SQLException {
      statement.setLong(1, asset.repositoryJobId());
      statement.setString(2, asset.sourceAssetId());
      statement.setString(3, asset.sourceComponentId());
      statement.setString(4, asset.sourcePath());
      statement.setBytes(5, asset.sourcePathHash());
      statement.setString(6, asset.format());
      statement.setString(7, asset.namespace());
      statement.setString(8, asset.name());
      statement.setString(9, asset.version());
      statement.setString(10, asset.assetKind());
      statement.setString(11, asset.contentType());
      statement.setObject(12, asset.size(), Types.BIGINT);
      statement.setString(13, asset.sourceBlobRef());
      statement.setTimestamp(14, asset.sourceLastUpdatedAt());
      statement.setTimestamp(15, asset.sourceLastDownloadedAt());
      statement.setTimestamp(16, asset.sourceBlobCreatedAt());
      statement.setTimestamp(17, asset.sourceBlobUpdatedAt());
      statement.setString(18, asset.sourceCreatedBy());
      statement.setString(19, asset.sourceCreatedByIp());
      statement.setString(20, asset.status());
      statement.setTimestamp(21, asset.migratedAt());
      statement.setObject(22, asset.targetComponentId(), Types.BIGINT);
      statement.setObject(23, asset.targetAssetId(), Types.BIGINT);
      statement.setObject(24, asset.targetAssetBlobId(), Types.BIGINT);
      json.bind(statement, 25, asset.metadataJson());
    }
  }
}
