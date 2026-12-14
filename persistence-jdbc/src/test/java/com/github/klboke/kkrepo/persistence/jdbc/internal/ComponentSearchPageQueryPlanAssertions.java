package com.github.klboke.kkrepo.persistence.jdbc.internal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.persistence.jdbc.internal.support.JsonColumns;
import com.github.klboke.kkrepo.persistence.jdbc.spi.DatabaseDialect;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

/** Explains the Nexus component search page queries against a migrated, skewed component table. */
public final class ComponentSearchPageQueryPlanAssertions {
  private ComponentSearchPageQueryPlanAssertions() {}

  public static void verify(
      JdbcTemplate jdbc, DatabaseDialect dialect, boolean postgres,
      long repositoryId, String namespace, String name) {
    jdbc.execute(postgres ? "ANALYZE component" : "ANALYZE TABLE component");
    RecordingJdbcTemplate recording = new RecordingJdbcTemplate(jdbc);
    var dao = new JdbcComponentDao(
        recording, new JsonColumns(new ObjectMapper(), dialect), dialect);
    String keysetIndex = postgres ? "idx_component_repository_id" : "idx_component_repository_format";

    dao.listSearchPage(repositoryId, RepositoryFormat.MAVEN2, null, null, null, 0, 51);
    long resumeAfter = jdbc.queryForObject(
        "SELECT MIN(id) FROM component WHERE repository_id = ?", Long.class, repositoryId);
    dao.listSearchPage(repositoryId, RepositoryFormat.MAVEN2, null, null, null, resumeAfter, 51);
    assertPlans(jdbc, recording, postgres, keysetIndex::equals, true);

    recording.queries.clear();
    dao.listSearchPage(repositoryId, RepositoryFormat.MAVEN2, null, name, null, 0, 51);
    dao.listSearchPage(repositoryId, RepositoryFormat.MAVEN2, namespace, name, "1.0", 0, 51);
    // Exact coordinates select a handful of rows, so sorting them is cheap; only the access path matters.
    // The optimizer may also look the name up across formats with (format, name, version).
    assertPlans(jdbc, recording, postgres,
        index -> index.equals("idx_component_repo_name") || index.equals("idx_component_repo_ns_name")
            || index.equals("idx_component_name_version"),
        false);
  }

  private static void assertPlans(
      JdbcTemplate jdbc, RecordingJdbcTemplate recording, boolean postgres,
      Predicate<String> expectedIndex, boolean rejectSort) {
    assertEquals(2, recording.queries.size());
    for (Query query : recording.queries) {
      String plan = jdbc.queryForObject(
          (postgres ? "EXPLAIN (FORMAT JSON) " : "EXPLAIN FORMAT=JSON ") + query.sql(),
          String.class, query.args());
      try {
        JsonNode tree = new ObjectMapper().readTree(plan);
        assertTrue(tree.findValues(postgres ? "Index Name" : "key").stream()
                .map(JsonNode::asText)
                .anyMatch(expectedIndex),
            query.sql() + "\n" + plan);
        if (rejectSort) {
          assertFalse(postgres ? sorts(tree.get(0).path("Plan"))
                  : tree.path("query_block").path("ordering_operation").path("using_filesort").asBoolean(),
              query.sql() + "\n" + plan);
        }
      } catch (java.io.IOException exception) {
        throw new AssertionError("Invalid EXPLAIN JSON", exception);
      }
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
