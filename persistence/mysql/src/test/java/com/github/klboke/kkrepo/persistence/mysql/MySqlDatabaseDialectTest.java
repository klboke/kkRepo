package com.github.klboke.kkrepo.persistence.mysql;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.github.klboke.kkrepo.persistence.jdbc.api.ComponentSearchFilter.KeywordCriterion;
import com.github.klboke.kkrepo.persistence.jdbc.spi.ComponentPersistenceDialect.ComponentSearchDocument;
import com.github.klboke.kkrepo.persistence.jdbc.spi.ComponentPersistenceDialect.ComponentUpsert;
import com.github.klboke.kkrepo.persistence.jdbc.spi.DatabaseType;
import com.github.klboke.kkrepo.persistence.jdbc.spi.SecurityPersistenceDialect.PrivilegeInsert;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;

class MySqlDatabaseDialectTest {
  private final MySqlDatabaseDialect dialect = new MySqlDatabaseDialect();

  @Test
  void identifiesMySqlAndParsesStableDatabaseTypeIds() {
    assertEquals(DatabaseType.MYSQL, dialect.type());
    assertEquals(DatabaseType.MYSQL, DatabaseType.fromId(" MySQL "));
    assertEquals(DatabaseType.POSTGRESQL, DatabaseType.fromId("postgresql"));
    assertThrows(IllegalArgumentException.class, () -> DatabaseType.fromId("oracle"));
  }

  @Test
  void exposesMySqlJsonAndSearchSemantics() {
    assertEquals(
        "JSON_UNQUOTE(JSON_EXTRACT(c.attributes_json, '$.distPath'))",
        dialect.json().extractText("c.attributes_json", "distPath"));
    assertEquals(
        "JSON_SET(options_json, '$.packageMigrationEnabled', true)",
        dialect.json().setBoolean("options_json", true, "packageMigrationEnabled"));
    assertEquals(
        "JSON_SET(attributes_json, '$.configuration', ?)",
        dialect.json().setText("attributes_json", "configuration"));
    assertEquals(
        "MATCH(s.namespace, s.name, s.version, s.keywords) AGAINST (? IN BOOLEAN MODE)",
        dialect.search().componentSearchPredicate("s"));
    assertEquals(
        "com* +example* +artifact* 1* 0*",
        dialect.search().prepareComponentQuery("\"".repeat(4096) + "Com.Example artifact-1.0"));
    assertEquals(
        "+kkrepo* +alpine* +migration* +app* +datastore_h2_31894582966_1*",
        dialect.search().prepareComponentQuery(
            "kkrepo-alpine-migration-app-datastore_h2_31894582966_1"));
    assertEquals(
        "c.last_updated_at DESC, c.id DESC",
        dialect.search().componentSearchOrderBy("c"));
    assertTrue(dialect.search().supportsAdaptiveComponentSearch());
    assertEquals(
        "/*+ JOIN_ORDER(search_order, cs, c, r) "
            + "INDEX(search_order idx_component_format_last_updated) */",
        dialect.search().orderedComponentSearchHint(true, false, true));
    assertEquals(
        "/*+ JOIN_ORDER(search_order, cs, c, r) "
            + "INDEX(search_order idx_component_repo_format_updated) */",
        dialect.search().orderedComponentSearchHint(true, true, true));
    assertEquals(
        "/*+ JOIN_ORDER(search_order, c, r) "
            + "INDEX(search_order idx_component_repo_last_updated) */",
        dialect.search().orderedComponentSearchHint(false, true, false));
    assertThrows(IllegalArgumentException.class,
        () -> dialect.json().extractText("attributes_json; DROP TABLE asset", "key"));
    assertThrows(IllegalArgumentException.class,
        () -> dialect.search().componentSearchPredicate("s JOIN component"));
    assertThrows(IllegalArgumentException.class,
        () -> dialect.search().componentSearchOrderBy("c; DROP TABLE component"));
  }

  @Test
  void keepsTermsBelowTheDefaultInnoDbFullTextMinimumOptional() {
    assertEquals(
        "qh* +agent* +spec* +agentscope*",
        dialect.search().prepareComponentQuery("qh-agent-spec-agentscope"));
  }

  @Test
  void keepsDefaultInnoDbStopwordsOptional() {
    assertEquals(
        "com* +qunhe* +android* +analytics*",
        dialect.search().prepareComponentQuery("com.qunhe.android.analytics"));
  }

  @Test
  void keywordRequiresIndexedWordsAndDecidesShortWordsAndStopwordsOnTheDocument() {
    assertKeyword("tool", true, "+(tool tool_*)", "%tool%", "(^|[^[:alnum:]])tool([^[:alnum:]]|$)");
    assertKeyword("Tool*", true, "+tool*", "%tool%", "(^|[^[:alnum:]])tool");
    assertKeyword("go", false, "%go%", "(^|[^[:alnum:]])go([^[:alnum:]]|$)");
    assertKeyword("com*", false, "%com%", "(^|[^[:alnum:]])com");
    assertKeyword("com", false, "%com%", "(^|[^[:alnum:]])com([^[:alnum:]]|$)");
    // "whe" is indexed as a whole word, but not every word it starts: "when" is a stopword.
    assertKeyword("whe", true, "+(whe whe_*)", "%whe%", "(^|[^[:alnum:]])whe([^[:alnum:]]|$)");
    assertKeyword("whe*", false, "%whe%", "(^|[^[:alnum:]])whe");
    assertKeyword("acme_widget", true, "+((+acme_widget*) (+(acme acme_*) +(widget widget_*)))",
        "%acme%", "(^|[^[:alnum:]])acme([^[:alnum:]]|$)",
        "%widget%", "(^|[^[:alnum:]])widget([^[:alnum:]]|$)");
    assertKeyword("_x86_64-arm*", true, "+((+_x86_64*) (+(x86 x86_*))) +arm*",
        "%x86%", "(^|[^[:alnum:]])x86([^[:alnum:]]|$)",
        "%64%", "(^|[^[:alnum:]])64([^[:alnum:]]|$)",
        "%arm%", "(^|[^[:alnum:]])arm");
    // Keywords are split like the stored words, also outside ASCII and around repeated underscores.
    assertKeyword("_acme__\uD840\uDC00-\u00C9t\u00E9_", true,
        "+((+_acme__\uD840\uDC00*) (+(acme acme_*))) +((+\u00E9t\u00E9_*) (+(\u00E9t\u00E9 \u00E9t\u00E9_*)))",
        "%acme%", "(^|[^[:alnum:]])acme([^[:alnum:]]|$)",
        "%\uD840\uDC00%", "(^|[^[:alnum:]])\uD840\uDC00([^[:alnum:]]|$)",
        "%\u00E9t\u00E9%", "(^|[^[:alnum:]])\u00E9t\u00E9([^[:alnum:]]|$)");
    String unindexed = "x".repeat(85);
    assertKeyword(unindexed, false,
        "%" + unindexed + "%", "(^|[^[:alnum:]])" + unindexed + "([^[:alnum:]]|$)");
  }

  private void assertKeyword(String keyword, boolean indexed, String... arguments) {
    var match = dialect.search().matchKeyword("s", new KeywordCriterion(keyword));
    assertEquals(List.of(arguments), match.arguments());
    assertEquals(indexed, match.indexed());
    String document = "s.keywords LIKE ? AND REGEXP_LIKE(s.keywords, ?, 'i')";
    String words = String.join(" AND ", java.util.Collections.nCopies(arguments.length / 2, document));
    assertEquals(indexed ? dialect.search().componentSearchPredicate("s") + " AND " + words : words, match.sql());
  }

  @Test
  void keepsMySqlCoordinationAndInsertIgnoreStatementsInsideBackend() {
    RecordingJdbcTemplate jdbc = new RecordingJdbcTemplate();

    assertEquals(
        "COALESCE(TIMESTAMPDIFF(SECOND, MIN(enqueued_at), NOW(3)), 0)",
        dialect.coordination().oldestBacklogAgeSecondsExpression("enqueued_at"));

    dialect.security().insertPrivilegeIfAbsent(jdbc,
        new PrivilegeInsert("read", "Read", "Read", "repository-view", false, "{}"));
    dialect.security().assignRoleIfAbsent(jdbc, 1L, "developers");
    dialect.security().grantPrivilegeIfAbsent(jdbc, "developers", "read");
    dialect.security().inheritRoleIfAbsent(jdbc, "developers", "readers");

    assertTrue(jdbc.sql.stream().allMatch(sql -> sql.contains("INSERT IGNORE")));
    assertTrue(dialect.conda().insertChannelStateIfAbsentSql().contains("INSERT IGNORE"));
    assertTrue(dialect.conda().insertCoordinateLeaseIfAbsentSql().contains("INSERT IGNORE"));
    assertEquals(Integer.MIN_VALUE, dialect.conda().streamingFetchSize());
  }

  @Test
  void keepsAlpineOptimizerSqlInsideMySqlBackend() {
    var cursor = dialect.alpine().packageNameIdCursor("busybox", 41L);

    assertEquals(
        "(package_name > ? OR (package_name = ? AND id > ?))",
        cursor.predicate());
    assertEquals(List.of("busybox", "busybox", 41L), cursor.arguments());
    assertTrue(dialect.alpine().pendingSuitesSql()
        .contains("FORCE INDEX (idx_alpine_suite_worker)"));
    assertTrue(dialect.alpine().pendingSuitesSql().contains("STRAIGHT_JOIN repository"));
    assertTrue(dialect.alpine().snapshotCleanupCandidatesSql()
        .contains("JOIN alpine_suite_state suite"));
  }

  @Test
  void keepsROptimizerSqlInsideMySqlBackend() {
    var cursor = dialect.r().packageNameIdCursor("demo", 41L);

    assertEquals(
        "(package_name > ? OR (package_name = ? AND id > ?))",
        cursor.predicate());
    assertEquals(List.of("demo", "demo", 41L), cursor.arguments());
    assertTrue(dialect.r().pendingSuitesSql()
        .contains("FORCE INDEX (idx_r_suite_worker)"));
    assertTrue(dialect.r().pendingSuitesSql().contains("STRAIGHT_JOIN repository"));
    assertTrue(dialect.r().snapshotCleanupCandidatesSql()
        .contains("JOIN r_suite_state suite"));
    assertTrue(dialect.r().snapshotCleanupCandidatesSql()
        .contains("FORCE INDEX (idx_r_snapshot_retention)"));
    assertTrue(dialect.r().snapshotCleanupCandidatesSql()
        .contains("newer.publish_complete = TRUE"));
  }

  @Test
  void componentAndCacheOperationsKeepAtomicLastInsertIdSqlOnOneConnection() {
    RecordingJdbcTemplate jdbc = new RecordingJdbcTemplate();

    long componentId = dialect.components().upsertAndReturnId(jdbc, new ComponentUpsert(
        11L,
        "maven2",
        "com.acme",
        "library",
        "1.0.0",
        "release",
        new byte[32],
        "{}",
        Timestamp.valueOf("2026-07-13 12:00:00")));
    dialect.components().upsertSearchDocument(jdbc, new ComponentSearchDocument(
        componentId, 11L, "maven2", "com.acme", "library", "1.0.0", "telemetry"));
    long cacheVersion = dialect.coordination().bumpCacheVersion(jdbc, "security");

    assertEquals(7L, componentId);
    assertEquals(7L, cacheVersion);
    assertTrue(jdbc.sql.get(0).contains("ON DUPLICATE KEY UPDATE"));
    assertTrue(jdbc.sql.get(0).contains("id = LAST_INSERT_ID(id)"));
    assertEquals("SELECT LAST_INSERT_ID()", jdbc.sql.get(1));
    assertTrue(jdbc.sql.get(2).contains("INSERT INTO component_search"));
    assertTrue(jdbc.sql.get(2).contains("ON DUPLICATE KEY UPDATE"));
    assertTrue(jdbc.sql.get(3).contains("version = LAST_INSERT_ID(version + 1)"));
    assertEquals("SELECT LAST_INSERT_ID()", jdbc.sql.get(4));
  }

  private static final class RecordingJdbcTemplate extends JdbcTemplate {
    private final List<String> sql = new ArrayList<>();

    @Override
    public int update(String sql, Object... args) {
      this.sql.add(sql);
      return 1;
    }

    @Override
    public <T> T execute(ConnectionCallback<T> action) {
      try {
        return action.doInConnection(connection(sql));
      } catch (java.sql.SQLException e) {
        throw new AssertionError(e);
      }
    }
  }

  private static Connection connection(List<String> sql) {
    return (Connection) Proxy.newProxyInstance(
        MySqlDatabaseDialectTest.class.getClassLoader(),
        new Class<?>[]{Connection.class},
        (proxy, method, args) -> {
          if ("prepareStatement".equals(method.getName())) {
            sql.add((String) args[0]);
            return preparedStatement();
          }
          return defaultValue(method.getReturnType());
        });
  }

  private static PreparedStatement preparedStatement() {
    return (PreparedStatement) Proxy.newProxyInstance(
        MySqlDatabaseDialectTest.class.getClassLoader(),
        new Class<?>[]{PreparedStatement.class},
        (proxy, method, args) -> switch (method.getName()) {
          case "executeUpdate" -> 1;
          case "executeQuery" -> resultSet();
          default -> defaultValue(method.getReturnType());
        });
  }

  private static ResultSet resultSet() {
    AtomicInteger next = new AtomicInteger();
    return (ResultSet) Proxy.newProxyInstance(
        MySqlDatabaseDialectTest.class.getClassLoader(),
        new Class<?>[]{ResultSet.class},
        (proxy, method, args) -> switch (method.getName()) {
          case "next" -> next.getAndIncrement() == 0;
          case "getLong" -> 7L;
          default -> defaultValue(method.getReturnType());
        });
  }

  private static Object defaultValue(Class<?> type) {
    if (!type.isPrimitive()) {
      return null;
    }
    if (type == boolean.class) {
      return false;
    }
    if (type == char.class) {
      return '\0';
    }
    return 0;
  }
}
