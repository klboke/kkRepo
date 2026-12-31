package com.github.klboke.kkrepo.persistence.jdbc.internal;

import static org.junit.jupiter.api.Assertions.assertTrue;

import com.github.klboke.kkrepo.persistence.jdbc.api.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.ComponentRecord;
import com.github.klboke.kkrepo.persistence.jdbc.internal.support.HashColumns;
import com.github.klboke.kkrepo.persistence.jdbc.internal.support.JsonColumns;
import com.github.klboke.kkrepo.persistence.mysql.MySqlDatabaseDialect;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

class ComponentDaoTest {
  private static final MySqlDatabaseDialect DIALECT = new MySqlDatabaseDialect();

  @Test
  void upsertReturningIdAlwaysTouchesDatabaseInsteadOfServingWritesFromLocalCache() {
    CountingJdbcTemplate jdbcTemplate = new CountingJdbcTemplate(101L, 102L);
    ComponentDao dao = new JdbcComponentDao(
        jdbcTemplate,
        new JsonColumns(new ObjectMapper(), DIALECT),
        DIALECT);
    ComponentRecord record = new ComponentRecord(
        null,
        26,
        RepositoryFormat.MAVEN2,
        "com.xindong.rocket",
        "base",
        "1.0.18",
        "release",
        HashColumns.componentCoordinateHash("com.xindong.rocket", "base", "1.0.18"),
        Map.of(),
        null);

    Assertions.assertEquals(101L, dao.upsertReturningId(record));
    Assertions.assertEquals(102L, dao.upsertReturningId(record));
    Assertions.assertEquals(2, jdbcTemplate.executeCalls.get());
  }

  @Test
  void candidateQueriesAreLiteralAndPageBeforeLoadingWholeFamilies() {
    RecordingJdbcTemplate jdbc = new RecordingJdbcTemplate();
    ComponentDao dao = new JdbcComponentDao(jdbc, new JsonColumns(new ObjectMapper(), DIALECT), DIALECT);
    var tag = new ComponentDao.CandidateWord("a%!_例", "|Tag=a%!_例|");
    var words = List.of(tag, new ComponentDao.CandidateWord("contoso", null));
    dao.listCandidateNames(5, null, null, words, false, 129);
    assertTrue(jdbc.probeSql.startsWith("SELECT name FROM component"));
    assertTrue(jdbc.probeSql.contains("POSITION(? IN JSON_UNQUOTE"));
    assertTrue(jdbc.probeSql.contains(" > 0 AND COALESCE("));
    assertTrue(jdbc.probeSql.contains("fieldKeywords"));
    assertTrue(jdbc.probeSql.indexOf("fieldKeywords") < jdbc.probeSql.indexOf("keywords"));
    Assertions.assertArrayEquals(new Object[] {5L, "|Tag=a%!_例|", "a%!_例", "contoso", 129}, jdbc.probeArgs);
    dao.listCandidateNames(5, null, null, words, true, 129);
    assertTrue(jdbc.probeSql.contains(" > 0 OR COALESCE("));
    dao.listCandidateNames(5, new ComponentDao.CleanupFamilyCursor("", "a", "winget"),
        "a_", List.of(tag), false, 129);
    assertTrue(jdbc.probeSql.contains("name LIKE ? ESCAPE '!'"));
    assertTrue(jdbc.probeSql.contains("cleanup_name_prefix > ?"));
    assertTrue(List.of(jdbc.probeArgs).contains("a!_%"));
    dao.listByNames(5, List.of("a_", "b"), 129);
    assertTrue(jdbc.sql.contains("name IN (?,?) AND CAST(name AS BINARY) IN (?,?)"));
    assertTrue(jdbc.sql.endsWith("ORDER BY CAST(name AS BINARY), id LIMIT ?"));
  }

  @Test
  void latestSearchUsesIndexFriendlyOrder() {
    RecordingJdbcTemplate jdbcTemplate = new RecordingJdbcTemplate();
    ComponentDao dao = new JdbcComponentDao(
        jdbcTemplate,
        new JsonColumns(new ObjectMapper(), DIALECT),
        DIALECT);

    dao.search(null, RepositoryFormat.MAVEN2, 20);

    assertTrue(jdbcTemplate.sql.contains("WHERE c.format = ?"));
    assertTrue(jdbcTemplate.sql.contains("ORDER BY c.last_updated_at DESC, c.id DESC"));
    Assertions.assertFalse(jdbcTemplate.sql.contains("ORDER BY c.last_updated_at DESC, r.name"));
  }

  @Test
  void versionLookupProjectsOnlyTheRequestedFormatWithoutDatabaseSorting() {
    RecordingJdbcTemplate jdbcTemplate = new RecordingJdbcTemplate();
    ComponentDao dao = new JdbcComponentDao(
        jdbcTemplate,
        new JsonColumns(new ObjectMapper(), DIALECT),
        DIALECT);

    dao.listVersionsByName(41L, RepositoryFormat.GO, "example.com/acme/demo");

    assertTrue(jdbcTemplate.probeSql.contains("SELECT version"));
    Assertions.assertFalse(jdbcTemplate.probeSql.contains("SELECT *"));
    assertTrue(jdbcTemplate.probeSql.contains("format = ?"));
    assertTrue(jdbcTemplate.probeSql.contains("version IS NOT NULL"));
    Assertions.assertFalse(jdbcTemplate.probeSql.contains("ORDER BY"));
    Assertions.assertArrayEquals(
        new Object[] {41L, "example.com/acme/demo", "go"}, jdbcTemplate.probeArgs);
  }

  @Test
  void searchExcludesComposerInternalRoutesBeforeApplyingLimit() {
    RecordingJdbcTemplate jdbcTemplate = new RecordingJdbcTemplate();
    ComponentDao dao = new JdbcComponentDao(
        jdbcTemplate,
        new JsonColumns(new ObjectMapper(), DIALECT),
        DIALECT);

    dao.search(null, RepositoryFormat.COMPOSER, 20);

    assertTrue(jdbcTemplate.sql.contains("LEFT(c.name, 10) <> '_composer/'"));
    assertTrue(jdbcTemplate.sql.indexOf("LEFT(c.name, 10)") < jdbcTemplate.sql.indexOf("LIMIT ?"));
  }

  @Test
  void composerSearchReturnsStoredDistPathForBrowseNavigation() {
    RecordingJdbcTemplate jdbcTemplate = new RecordingJdbcTemplate();
    ComponentDao dao = new JdbcComponentDao(
        jdbcTemplate,
        new JsonColumns(new ObjectMapper(), DIALECT),
        DIALECT);

    dao.search(null, RepositoryFormat.COMPOSER, 20);

    assertTrue(jdbcTemplate.sql.contains("JSON_EXTRACT(c.attributes_json, '$.distPath')"));
    assertTrue(jdbcTemplate.sql.contains("END AS storage_path"));
  }

  @Test
  void terraformSearchReturnsLogicalBrowsePathAndFiltersPhysicalRowsBeforeLimit() {
    RecordingJdbcTemplate jdbcTemplate = new RecordingJdbcTemplate();
    ComponentDao dao = new JdbcComponentDao(
        jdbcTemplate,
        new JsonColumns(new ObjectMapper(), DIALECT),
        DIALECT);

    dao.search(null, RepositoryFormat.TERRAFORM, 20);

    assertTrue(jdbcTemplate.sql.contains(
        "JSON_EXTRACT(c.attributes_json, '$.browsePath')"));
    assertTrue(jdbcTemplate.sql.contains(
        "c.name NOT LIKE 'v1/providers/%/package/%'"));
    assertTrue(jdbcTemplate.sql.indexOf("c.name NOT LIKE 'v1/providers/%/package/%'")
        < jdbcTemplate.sql.indexOf("LIMIT ?"));
  }

  @Test
  void aptSearchReturnsPackageAssetPathForProtocolDetails() {
    RecordingJdbcTemplate jdbcTemplate = new RecordingJdbcTemplate();
    ComponentDao dao = new JdbcComponentDao(
        jdbcTemplate,
        new JsonColumns(new ObjectMapper(), DIALECT),
        DIALECT);

    dao.search(null, RepositoryFormat.APT, 20);

    assertTrue(jdbcTemplate.sql.contains(
        "JSON_EXTRACT(c.attributes_json, '$.assetPath')"));
    assertTrue(jdbcTemplate.sql.contains("WHEN c.format = 'apt'"));
  }

  @Test
  void alpineSearchReturnsPackageAssetPathForProtocolDetails() {
    RecordingJdbcTemplate jdbcTemplate = new RecordingJdbcTemplate();
    ComponentDao dao = new JdbcComponentDao(
        jdbcTemplate,
        new JsonColumns(new ObjectMapper(), DIALECT),
        DIALECT);

    dao.search(null, RepositoryFormat.ALPINE, 20);

    assertTrue(jdbcTemplate.sql.contains(
        "JSON_EXTRACT(c.attributes_json, '$.assetPath')"));
    assertTrue(jdbcTemplate.sql.contains("WHEN c.format = 'alpine'"));
  }

  @Test
  void rSearchReturnsPackageAssetPathForProtocolDetails() {
    RecordingJdbcTemplate jdbcTemplate = new RecordingJdbcTemplate();
    ComponentDao dao = new JdbcComponentDao(
        jdbcTemplate,
        new JsonColumns(new ObjectMapper(), DIALECT),
        DIALECT);

    dao.search(null, RepositoryFormat.R, 20);

    assertTrue(jdbcTemplate.sql.contains(
        "JSON_EXTRACT(c.attributes_json, '$.assetPath')"));
    assertTrue(jdbcTemplate.sql.contains("WHEN c.format = 'r'"));
  }

  @Test
  void repositoryScopedSearchIncludesStoragePathProjection() {
    RecordingJdbcTemplate jdbcTemplate = new RecordingJdbcTemplate();
    ComponentDao dao = new JdbcComponentDao(
        jdbcTemplate,
        new JsonColumns(new ObjectMapper(), DIALECT),
        DIALECT);

    dao.searchByRepositoryIds(List.of(1L), RepositoryFormat.NPM, "example", 20);

    assertTrue(jdbcTemplate.sql.contains("END AS storage_path"));
    assertTrue(jdbcTemplate.sql.contains("c.format = ?"));
    assertTrue(jdbcTemplate.sql.contains("MATCH(cs.namespace, cs.name, cs.version, cs.keywords)"));
    assertTrue(jdbcTemplate.probeSql.contains("WHERE cs.repository_id IN"));
  }

  @Test
  void newestRepositoryScopedSearchUsesTheOrderedAuthorizationIndex() {
    RecordingJdbcTemplate jdbcTemplate = new RecordingJdbcTemplate();
    ComponentDao dao = new JdbcComponentDao(
        jdbcTemplate,
        new JsonColumns(new ObjectMapper(), DIALECT),
        DIALECT);

    dao.searchPageByRepositoryIds(
        List.of(1L, 2L), RepositoryFormat.NPM, null, null, 20);

    assertTrue(jdbcTemplate.sql.contains(
        "/*+ JOIN_ORDER(search_order, c, r) "
            + "INDEX(search_order idx_component_format_last_updated) */"));
    assertTrue(jdbcTemplate.sql.contains(
        "ORDER BY search_order.last_updated_at DESC, search_order.id DESC"));
    assertTrue(jdbcTemplate.sql.contains(
        "JOIN component c ON c.id = search_order.id"));
    Assertions.assertFalse(jdbcTemplate.sql.contains("CASE WHEN c.last_updated_at IS NULL"));
  }

  @Test
  void concurrentPlanMissesShareOneProbeButEachCallerExecutesItsOwnSearch() throws Exception {
    var probes = new AtomicInteger();
    var queries = new AtomicInteger();
    var jdbc = new JdbcTemplate() {
      @Override
      public <T> List<T> queryForList(String sql, Class<T> type, Object... args) {
        probes.incrementAndGet();
        return List.of();
      }

      @Override
      public <T> List<T> query(String sql, RowMapper<T> mapper, Object... args) {
        queries.incrementAndGet();
        return List.of();
      }
    };
    var dao = new JdbcComponentDao(jdbc, new JsonColumns(new ObjectMapper(), DIALECT), DIALECT);
    var ready = new CyclicBarrier(8);
    try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
      var tasks = new ArrayList<java.util.concurrent.Future<?>>();
      for (int i = 0; i < 8; i++) {
        List<Long> ids = i % 2 == 0 ? List.of(1L, 2L) : List.of(2L, 1L);
        tasks.add(executor.submit(() -> {
          ready.await(5, TimeUnit.SECONDS);
          return dao.searchPageByRepositoryIds(ids, RepositoryFormat.NPM, "common", null, 20);
        }));
      }
      for (var task : tasks) task.get(10, TimeUnit.SECONDS);
    }
    Assertions.assertEquals(1, probes.get());
    Assertions.assertEquals(8, queries.get());
    dao.searchPageByRepositoryIds(List.of(1L), RepositoryFormat.NPM, "common", null, 20);
    dao.searchPageByRepositoryIds(List.of(1L, 2L), RepositoryFormat.NPM, "other", null, 20);
    dao.searchPageByRepositoryIds(List.of(1L, 2L), RepositoryFormat.RAW, "common", null, 20);
    Assertions.assertEquals(4, probes.get());
  }

  @Test
  void broadFulltextSearchSwitchesToTheTimeOrderedPlan() {
    RecordingJdbcTemplate jdbcTemplate = new RecordingJdbcTemplate(1);
    ComponentDao dao = new JdbcComponentDao(
        jdbcTemplate,
        new JsonColumns(new ObjectMapper(), DIALECT),
        DIALECT);

    dao.searchPageByRepositoryIds(
        List.of(1L, 2L), RepositoryFormat.NPM, "common", null, 20);
    dao.searchPageByRepositoryIds(
        List.of(1L, 2L), RepositoryFormat.NPM, "common", null, 20);

    assertTrue(jdbcTemplate.probeSql.contains("FROM component_search cs"));
    assertTrue(jdbcTemplate.probeSql.contains("SELECT 1"));
    assertTrue(jdbcTemplate.probeSql.contains("LIMIT 1 OFFSET ?"));
    Assertions.assertEquals(5_000, jdbcTemplate.probeArgs[jdbcTemplate.probeArgs.length - 1]);
    Assertions.assertEquals(1, jdbcTemplate.probeCalls);
    assertTrue(jdbcTemplate.sql.contains(
        "/*+ JOIN_ORDER(search_order, cs, c, r) "
            + "INDEX(search_order idx_component_format_last_updated) */"));
    assertTrue(jdbcTemplate.sql.indexOf("FROM component search_order")
        < jdbcTemplate.sql.indexOf("JOIN component_search cs"));
    assertTrue(jdbcTemplate.sql.contains("AND cs.repository_id IN"));
  }

  @Test
  void broadCoordinateRangesDriveBothSearchesOnlyForBroadKeywords() {
    for (int probeRows : List.of(0, 1)) {
      RecordingJdbcTemplate jdbc = new RecordingJdbcTemplate(probeRows);
      ComponentDao dao = new JdbcComponentDao(jdbc, new JsonColumns(new ObjectMapper(), DIALECT), DIALECT);
      var keyword = new ComponentSearchFilter.KeywordCriterion("common");
      var group = new ComponentSearchFilter(ComponentSearchFilter.TextCriterion.exact("org.acme"), null, null, keyword);
      var version = new ComponentSearchFilter(null, null, ComponentSearchFilter.TextCriterion.exact("1.0"), keyword);
      for (var criterion : List.of(group, version)) {
        dao.searchPageByRepositoryIds(List.of(1L), RepositoryFormat.MAVEN2, null, criterion, null, 20, Map.of());
        Assertions.assertEquals(probeRows == 1,
            jdbc.sql.contains("FROM component c STRAIGHT_JOIN component_search cs"), jdbc.sql);
        dao.listSearchPage(1L, RepositoryFormat.MAVEN2, criterion, 42, 20, 500);
        Assertions.assertEquals(probeRows == 1,
            jdbc.sql.contains("FROM component c STRAIGHT_JOIN (SELECT cs.component_id"), jdbc.sql);
      }
      Assertions.assertEquals(1, jdbc.probeCalls);
    }
  }

  @Test
  void aNarrowCoordinateRangeSkipsTheFullTextProbeWithoutAffectingOtherSearches() {
    RecordingJdbcTemplate jdbc = new RecordingJdbcTemplate();
    jdbc.coordinateRows = 1;
    ComponentDao dao = new JdbcComponentDao(jdbc, new JsonColumns(new ObjectMapper(), DIALECT), DIALECT);
    var keyword = new ComponentSearchFilter.KeywordCriterion("common");
    var exact = new ComponentSearchFilter(null, ComponentSearchFilter.TextCriterion.exact("tool"), null, keyword);

    dao.searchPageByRepositoryIds(List.of(1L), RepositoryFormat.MAVEN2, null, exact, null, 20, Map.of());
    assertTrue(jdbc.sql.contains("FROM component c STRAIGHT_JOIN component_search cs"));
    dao.listSearchPage(1L, RepositoryFormat.MAVEN2, exact, 0, 20, 500);
    assertTrue(jdbc.sql.contains("FROM component c STRAIGHT_JOIN (SELECT cs.component_id"));
    Assertions.assertEquals(0, jdbc.probeCalls);

    var unfiltered = new ComponentSearchFilter(null, null, null, keyword);
    dao.searchPageByRepositoryIds(List.of(1L), RepositoryFormat.MAVEN2, null, unfiltered, null, 20, Map.of());
    Assertions.assertEquals(1, jdbc.probeCalls);
    assertTrue(jdbc.sql.contains("FROM component_search cs"));
  }

  @Test
  void formattedFulltextSearchContainsConcretePredicateAndSingleComponentSource() {
    RecordingJdbcTemplate jdbcTemplate = new RecordingJdbcTemplate();
    ComponentDao dao = new JdbcComponentDao(
        jdbcTemplate,
        new JsonColumns(new ObjectMapper(), DIALECT),
        DIALECT);

    dao.search("observability", RepositoryFormat.MAVEN2, 20);

    assertTrue(jdbcTemplate.sql.contains("AGAINST (? IN BOOLEAN MODE)"));
    Assertions.assertFalse(jdbcTemplate.sql.contains("%s"));
    assertTrue(jdbcTemplate.sql.indexOf("FROM component_search")
        == jdbcTemplate.sql.lastIndexOf("FROM component_search"));
  }

  @Test
  void fulltextBooleanQueryTokenizesWithoutRegexBacktracking() {
    String keyword = "\"".repeat(4096) + "Com.Example artifact-1.0";

    Assertions.assertEquals(
        "com* +example* +artifact* 1* 0*",
        DIALECT.search().prepareComponentQuery(keyword));
  }

  private static final class CountingJdbcTemplate extends JdbcTemplate {
    private final long[] ids;
    private final AtomicInteger executeCalls = new AtomicInteger();

    private CountingJdbcTemplate(long... ids) {
      this.ids = ids;
    }

    @Override
    public <T> T execute(ConnectionCallback<T> action) {
      int index = executeCalls.getAndIncrement();
      long id = ids[Math.min(index, ids.length - 1)];
      try {
        return action.doInConnection(connectionReturning(id));
      } catch (java.sql.SQLException e) {
        throw new AssertionError(e);
      }
    }

    @Override
    public int update(String sql, Object... args) {
      return 1;
    }
  }

  private static final class RecordingJdbcTemplate extends JdbcTemplate {
    private final int probeRows;
    private int coordinateRows = Integer.MAX_VALUE;
    private String sql;
    private String probeSql;
    private Object[] probeArgs;
    private int probeCalls;

    private RecordingJdbcTemplate() {
      this(0);
    }

    private RecordingJdbcTemplate(int probeRows) {
      this.probeRows = probeRows;
    }

    @Override
    public <T> List<T> query(String sql, RowMapper<T> rowMapper, Object... args) {
      this.sql = sql;
      return List.of();
    }

    @Override
    public <T> T queryForObject(String sql, Class<T> type, Object... args) {
      assertTrue(sql.startsWith("SELECT COUNT(*) FROM (SELECT 1 FROM component c"), sql);
      return type.cast(Math.min(coordinateRows, (Integer) args[args.length - 1]));
    }

    @Override
    public <T> List<T> queryForList(String sql, Class<T> elementType, Object... args) {
      this.probeSql = sql;
      this.probeArgs = args;
      this.probeCalls++;
      List<T> rows = new ArrayList<>(probeRows);
      for (int index = 0; index < probeRows; index++) {
        rows.add(elementType.cast(1L));
      }
      return rows;
    }
  }

  private static Connection connectionReturning(long id) {
    return (Connection) Proxy.newProxyInstance(
        ComponentDaoTest.class.getClassLoader(),
        new Class<?>[]{Connection.class},
        (proxy, method, args) -> {
          if ("prepareStatement".equals(method.getName())) {
            return preparedStatementReturning(id);
          }
          return defaultValue(method.getReturnType());
        });
  }

  private static PreparedStatement preparedStatementReturning(long id) {
    return (PreparedStatement) Proxy.newProxyInstance(
        ComponentDaoTest.class.getClassLoader(),
        new Class<?>[]{PreparedStatement.class},
        (proxy, method, args) -> switch (method.getName()) {
          case "executeUpdate" -> 1;
          case "executeQuery" -> resultSetReturning(id);
          default -> defaultValue(method.getReturnType());
        });
  }

  private static ResultSet resultSetReturning(long id) {
    AtomicInteger nextCalls = new AtomicInteger();
    return (ResultSet) Proxy.newProxyInstance(
        ComponentDaoTest.class.getClassLoader(),
        new Class<?>[]{ResultSet.class},
        (proxy, method, args) -> switch (method.getName()) {
          case "next" -> nextCalls.getAndIncrement() == 0;
          case "getLong" -> id;
          default -> defaultValue(method.getReturnType());
        });
  }

  private static Object defaultValue(Class<?> returnType) {
    if (returnType == boolean.class) return false;
    if (returnType == byte.class) return (byte) 0;
    if (returnType == short.class) return (short) 0;
    if (returnType == int.class) return 0;
    if (returnType == long.class) return 0L;
    if (returnType == float.class) return 0F;
    if (returnType == double.class) return 0D;
    return null;
  }
}
