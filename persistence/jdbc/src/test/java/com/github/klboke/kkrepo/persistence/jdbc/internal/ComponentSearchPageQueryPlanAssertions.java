package com.github.klboke.kkrepo.persistence.jdbc.internal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.persistence.jdbc.api.ComponentDao.SearchPage;
import com.github.klboke.kkrepo.persistence.jdbc.api.ComponentSearchFilter;
import com.github.klboke.kkrepo.persistence.jdbc.api.ComponentSearchFilter.KeywordCriterion;
import com.github.klboke.kkrepo.persistence.jdbc.api.ComponentSearchFilter.TextCriterion;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.ComponentRecord;
import com.github.klboke.kkrepo.persistence.jdbc.internal.support.JsonColumns;
import com.github.klboke.kkrepo.persistence.jdbc.spi.DatabaseDialect;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.Predicate;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

/** Explains the Nexus component search page queries against a migrated, skewed component table. */
public final class ComponentSearchPageQueryPlanAssertions {
  private ComponentSearchPageQueryPlanAssertions() {}

  public static void verify(
      JdbcTemplate jdbc, DatabaseDialect dialect, boolean postgres,
      long repositoryId, String namespace, String name) {
    jdbc.execute(postgres ? "ANALYZE component, component_search" : "ANALYZE TABLE component, component_search");
    RecordingJdbcTemplate recording = new RecordingJdbcTemplate(jdbc);
    var dao = new JdbcComponentDao(
        recording, new JsonColumns(new ObjectMapper(), dialect), dialect);
    String keysetIndex = postgres ? "idx_component_repository_id" : "idx_component_repository_format";

    dao.listSearchPage(repositoryId, RepositoryFormat.MAVEN2, ComponentSearchFilter.NONE, 0, 51, 1_000);
    long resumeAfter = jdbc.queryForObject(
        "SELECT MIN(id) FROM component WHERE repository_id = ?", Long.class, repositoryId);
    dao.listSearchPage(repositoryId, RepositoryFormat.MAVEN2, ComponentSearchFilter.NONE, resumeAfter, 51, 1_000);
    assertPlans(jdbc, recording, postgres, keysetIndex::equals, true);

    recording.queries.clear();
    dao.listSearchPage(repositoryId, RepositoryFormat.MAVEN2,
        ComponentSearchFilter.exact(null, name, null), 0, 51, 1_000);
    dao.listSearchPage(repositoryId, RepositoryFormat.MAVEN2,
        ComponentSearchFilter.exact(namespace, name, "1.0"), 0, 51, 1_000);
    // Exact coordinates select a handful of rows, so sorting them is cheap; only the access path matters.
    // The optimizer may also look the name up across formats with (format, name, version).
    assertPlans(jdbc, recording, postgres,
        index -> index.equals("idx_component_repo_name") || index.equals("idx_component_repo_ns_name")
            || index.equals("idx_component_name_version"),
        false);

    // A keyword never scans a whole table, also under a generic plan of a prepared statement.
    // MySQL reads its FULLTEXT index. PostgreSQL costs the GIN index against the repository's own
    // rows: on a repository this small it may walk them by index and recheck each document, so the
    // check accepts any index here (the GIN plans of large repositories are measured separately).
    // Words missing from the FULLTEXT index walk the repository's search documents by index instead.
    // A trailing wildcard reads the name prefix index.
    record Expected(ComponentSearchFilter filter, List<String> indexes) {}
    for (Expected expected : List.of(
        new Expected(new ComponentSearchFilter(null, null, null, new KeywordCriterion(name.toUpperCase(Locale.ROOT))),
            postgres ? List.of() : List.of("ft_component_search")),
        new Expected(new ComponentSearchFilter(null, null, null, new KeywordCriterion("1.0")),
            postgres ? List.of() : List.of("idx_component_search_repository")),
        new Expected(new ComponentSearchFilter(null, new TextCriterion(name + "2", true), null, null),
            List.of(postgres ? "idx_component_repo_name_prefix" : "idx_component_repo_name")))) {
      recording.queries.clear();
      dao.listSearchPage(repositoryId, RepositoryFormat.MAVEN2, expected.filter(), 0, 51, 1_000);
      // A document walk reads the ids of a window before its documents.
      assertEquals(
          expected.indexes().contains("idx_component_search_repository") ? 2 : 1, recording.queries.size());
      for (Query query : recording.queries) {
        List<String> plans = new ArrayList<>(List.of(explain(jdbc, postgres, query)));
        if (postgres) {
          plans.add(explainGeneric(jdbc, query));
        }
        for (String plan : plans) {
          JsonNode tree = read(plan);
          assertFalse(scansComponentTable(tree, postgres), query.sql() + "\n" + plan);
          assertTrue(tree.findValues(postgres ? "Index Name" : "key").stream()
                  .map(JsonNode::asText).anyMatch(index -> expected.indexes().isEmpty()
                      || expected.indexes().contains(index)),
              query.sql() + "\n" + plan);
        }
      }
    }
    recording.queries.clear();
    var common = new ComponentSearchFilter(null, null, null, new KeywordCriterion("acme"));
    var page = dao.listSearchPage(repositoryId, RepositoryFormat.MAVEN2, common, resumeAfter, 51, 1_000);
    assertEquals(51, page.components().size());
    assertTrue(page.components().getFirst().id() > resumeAfter);
    // The full-text side also needs the cursor. PostgreSQL does not infer it on a merge join.
    Query resumed = recording.queries.getLast();
    assertTrue(resumed.sql().contains("cs.component_id > ?"), resumed.sql());
    assertEquals(resumeAfter, resumed.args()[1]);
    if (!postgres) {
      recording.queries.clear();
      var group = ComponentSearchFilter.exact(namespace, null, null);
      assertEquals(page.components().stream().map(ComponentRecord::id).toList(),
          dao.listSearchPage(repositoryId, RepositoryFormat.MAVEN2, group, resumeAfter, 51, 1_000).components()
              .stream().map(ComponentRecord::id).toList());
      assertEquals(1, recording.queries.size());
      Query ordered = recording.queries.getFirst();
      JsonNode plan = read(explain(jdbc, false, ordered));
      assertTrue(plan.findValues("key").stream().anyMatch(key -> keysetIndex.equals(key.asText())), plan.toString());
      assertFalse(plan.findValues("using_filesort").stream().anyMatch(JsonNode::asBoolean), plan.toString());
      verifyDocumentBudget(jdbc, dialect, repositoryId, namespace, name);
    }
  }

  /**
   * A keyword outside the full-text index reads no more documents than its budget allows, also with
   * a group or name that selects the whole repository.
   */
  private static void verifyDocumentBudget(
      JdbcTemplate jdbc, DatabaseDialect dialect, long repositoryId, String namespace, String name) {
    KeywordCriterion absent = new KeywordCriterion("zz");
    TextCriterion everyName = new TextCriterion(name.substring(0, 3), true);
    for (ComponentSearchFilter filter : List.of(
        new ComponentSearchFilter(null, null, null, absent),
        new ComponentSearchFilter(null, null, TextCriterion.exact("1.0"), absent),
        new ComponentSearchFilter(null, null, TextCriterion.exact("9.9"), new KeywordCriterion("com")),
        new ComponentSearchFilter(TextCriterion.exact(namespace), null, null, absent),
        new ComponentSearchFilter(new TextCriterion("com.", true), null, null, absent),
        // The index also holds the names of another case.
        new ComponentSearchFilter(new TextCriterion("COM.", true), null, null, new KeywordCriterion("com")),
        new ComponentSearchFilter(null, everyName, null, absent),
        new ComponentSearchFilter(TextCriterion.exact(namespace), everyName, null, absent))) {
      SearchPage page = budgetedPage(jdbc, dialect, repositoryId, filter);
      assertEquals(List.of(), page.components());
      assertEquals(20, page.examined(), filter.toString());
      assertEquals(jdbc.queryForObject(
              "SELECT MAX(id) FROM (SELECT id FROM component WHERE repository_id = ? ORDER BY id LIMIT 20) first",
              Long.class, repositoryId),
          page.resumeAfter(), filter.toString());
    }
    // Coordinates that select few components reach them at once, wherever they are in the repository.
    long last = jdbc.queryForObject(
        "SELECT MAX(id) FROM component WHERE repository_id = ?", Long.class, repositoryId);
    String lastName = jdbc.queryForObject("SELECT name FROM component WHERE id = ?", String.class, last);
    for (ComponentSearchFilter filter : List.of(
        new ComponentSearchFilter(null, TextCriterion.exact(lastName), null, new KeywordCriterion("1.0")),
        new ComponentSearchFilter(null, new TextCriterion(lastName, true), null, new KeywordCriterion("1.0")),
        new ComponentSearchFilter(
            new TextCriterion("com.", true), TextCriterion.exact(lastName), null, new KeywordCriterion("1.0")),
        new ComponentSearchFilter(
            TextCriterion.exact(namespace), TextCriterion.exact(lastName), null, new KeywordCriterion("1.0")))) {
      SearchPage page = budgetedPage(jdbc, dialect, repositoryId, filter);
      assertEquals(List.of(last), page.components().stream().map(ComponentRecord::id).toList());
      assertEquals(1, page.examined(), filter.toString());
      assertNull(page.resumeAfter(), filter.toString());
    }
  }

  private static SearchPage budgetedPage(
      JdbcTemplate jdbc, DatabaseDialect dialect, long repositoryId, ComponentSearchFilter filter) {
    return jdbc.execute((ConnectionCallback<SearchPage>) connection -> {
      JdbcTemplate session = new JdbcTemplate(new SingleConnectionDataSource(connection, true));
      long before = indexReads(session);
      SearchPage page = new JdbcComponentDao(session, new JsonColumns(new ObjectMapper(), dialect), dialect)
          .listSearchPage(repositoryId, RepositoryFormat.MAVEN2, filter, 0, 51, 20);
      long rows = indexReads(session) - before;
      assertTrue(rows <= 100, filter + " read " + rows + " rows");
      return page;
    });
  }

  /** Index rows of {@code asset} that one page of the filtered asset search reads before its limit. */
  public static long assetRowsRead(
      JdbcTemplate jdbc, DatabaseDialect dialect, boolean postgres,
      List<Long> componentIds, long afterAssetId, int maxItems) {
    if (postgres) {
      RecordingJdbcTemplate recording = new RecordingJdbcTemplate(jdbc);
      new JdbcAssetDao(recording, new JsonColumns(new ObjectMapper(), dialect), dialect)
          .listAssetPageByComponents(componentIds, afterAssetId, maxItems);
      Query query = recording.queries.getFirst();
      // The outer lookup of the page rows is aliased "a"; the per-component ranges keep the table name.
      return read(jdbc.queryForObject(
              "EXPLAIN (ANALYZE, FORMAT JSON) " + query.sql(), String.class, query.args()))
          .findParents("Relation Name").stream()
          .filter(node -> node.path("Alias").asText().startsWith("asset"))
          .mapToLong(node -> node.path("Actual Loops").asLong()
              * (node.path("Actual Rows").asLong() + node.path("Rows Removed by Filter").asLong()))
          .sum();
    }
    return jdbc.execute((ConnectionCallback<Long>) connection -> {
      JdbcTemplate session = new JdbcTemplate(new SingleConnectionDataSource(connection, true));
      long before = indexReads(session);
      new JdbcAssetDao(session, new JsonColumns(new ObjectMapper(), dialect), dialect)
          .listAssetPageByComponents(componentIds, afterAssetId, maxItems);
      return indexReads(session) - before;
    });
  }

  private static long indexReads(JdbcTemplate session) {
    return session.query(
            "SHOW SESSION STATUS WHERE Variable_name IN"
                + " ('Handler_read_key', 'Handler_read_next', 'Handler_read_prev')",
            (row, index) -> row.getLong(2))
        .stream().mapToLong(Long::longValue).sum();
  }

  private static void assertPlans(
      JdbcTemplate jdbc, RecordingJdbcTemplate recording, boolean postgres,
      Predicate<String> expectedIndex, boolean rejectSort) {
    assertEquals(2, recording.queries.size());
    for (Query query : recording.queries) {
      String plan = explain(jdbc, postgres, query);
      JsonNode tree = read(plan);
      assertTrue(tree.findValues(postgres ? "Index Name" : "key").stream()
              .map(JsonNode::asText)
              .anyMatch(expectedIndex),
          query.sql() + "\n" + plan);
      if (rejectSort) {
        assertFalse(postgres ? sorts(tree.get(0).path("Plan"))
                : tree.path("query_block").path("ordering_operation").path("using_filesort").asBoolean(),
            query.sql() + "\n" + plan);
      }
    }
  }

  private static String explain(JdbcTemplate jdbc, boolean postgres, Query query) {
    return jdbc.queryForObject(
        (postgres ? "EXPLAIN (FORMAT JSON) " : "EXPLAIN FORMAT=JSON ") + query.sql(),
        String.class, query.args());
  }

  /**
   * The plan PostgreSQL caches for a server-prepared statement once it stops planning per value,
   * where a LIKE pattern parameter could no longer become an index range.
   */
  private static String explainGeneric(JdbcTemplate jdbc, Query query) {
    StringBuilder numbered = new StringBuilder();
    int parameter = 0;
    for (char character : query.sql().toCharArray()) {
      if (character == '?') {
        numbered.append('$').append(++parameter);
      } else {
        numbered.append(character);
      }
    }
    List<String> literals = new ArrayList<>();
    for (Object value : query.args()) {
      literals.add(value instanceof Number ? value.toString() : "'" + value.toString().replace("'", "''") + "'");
    }
    return jdbc.execute((ConnectionCallback<String>) connection -> {
      try (Statement statement = connection.createStatement()) {
        statement.execute("SET plan_cache_mode = force_generic_plan");
        statement.execute("PREPARE component_search_plan AS " + numbered);
        try (ResultSet result = statement.executeQuery(
            "EXPLAIN (FORMAT JSON) EXECUTE component_search_plan(" + String.join(", ", literals) + ")")) {
          result.next();
          return result.getString(1);
        } finally {
          statement.execute("DEALLOCATE component_search_plan");
          statement.execute("RESET plan_cache_mode");
        }
      }
    });
  }

  private static boolean scansComponentTable(JsonNode tree, boolean postgres) {
    if (postgres) {
      return tree.findParents("Node Type").stream().anyMatch(node ->
          node.path("Node Type").asText().equals("Seq Scan")
              && node.path("Relation Name").asText().startsWith("component"));
    }
    return tree.findParents("table_name").stream().anyMatch(node ->
        !node.path("table_name").asText().startsWith("<")
            && !node.path("table_name").asText().equals("matched")
            && node.path("access_type").asText().equals("ALL"));
  }

  private static JsonNode read(String plan) {
    try {
      return new ObjectMapper().readTree(plan);
    } catch (java.io.IOException exception) {
      throw new AssertionError("Invalid EXPLAIN JSON", exception);
    }
  }

  private static boolean sorts(JsonNode node) {
    if (node.path("Node Type").asText().equals("Sort")) return true;
    for (JsonNode child : node.path("Plans")) {
      if (sorts(child)) return true;
    }
    return false;
  }

  private record Query(String sql, Object[] args) {}

  private static final class RecordingJdbcTemplate extends JdbcTemplate {
    private final List<Query> queries = new ArrayList<>();

    private RecordingJdbcTemplate(JdbcTemplate jdbc) {
      super(jdbc.getDataSource());
    }

    @Override
    public <T> List<T> query(String sql, RowMapper<T> mapper, Object... args) {
      queries.add(new Query(sql, args.clone()));
      return super.query(sql, mapper, args);
    }
  }
}
