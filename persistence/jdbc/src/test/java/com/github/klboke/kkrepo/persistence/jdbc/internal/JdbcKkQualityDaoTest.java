package com.github.klboke.kkrepo.persistence.jdbc.internal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Proxy;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

class JdbcKkQualityDaoTest {

  @Test
  void everyReadQueryMapsItsRows() {
    JdbcKkQualityDao dao = new JdbcKkQualityDao(new MappingJdbcTemplate(resultSet()), null);

    assertEquals(1, dao.listProjects(null, null, 10, 0).size());
    assertEquals(0, dao.countProjects(null, null));
    assertEquals(1, dao.listProjectsInRepositories(List.of(1L), null, null, 10, 0).size());
    assertEquals(0, dao.countProjectsInRepositories(List.of(1L), null, null));
    assertNotNull(dao.findProject(1L).orElseThrow());
    assertNotNull(dao.findProjectByKey("orders").orElseThrow());
    assertNotNull(dao.findProjectByExternalId("ext").orElseThrow());
    assertNotNull(dao.findProjectByRepositoryId(1L).orElseThrow());
    assertNotNull(dao.findBranch(1L, "main").orElseThrow());
    assertEquals(1, dao.listBranches(1L).size());
    assertNotNull(dao.findAnalysis(1L).orElseThrow());
    assertNotNull(dao.findAnalysisByExternalId("analysis").orElseThrow());
    assertNotNull(dao.findLatestAnalysis(1L, 2L).orElseThrow());
    assertEquals(1, dao.listAnalyses(1L, 10, 0).size());
    assertEquals(0, dao.countAnalyses(1L));
    assertEquals(1, dao.listIssues(1L, 2L, com.github.klboke.kkrepo.persistence.jdbc.api.KkQualityDao.IssueFilter.empty(), 10, 0).size());
    assertEquals(0, dao.countIssues(1L, 2L, com.github.klboke.kkrepo.persistence.jdbc.api.KkQualityDao.IssueFilter.empty()));
    assertEquals(1, dao.listBranchIssues(1L, 2L).size());
    assertNotNull(dao.findIssue(1L, 2L, "fp").orElseThrow());
    assertEquals(1, dao.countOpenIssuesBySeverity(1L, 2L).size());
    assertEquals(1, dao.countOpenIssuesByType(1L, 2L).size());
    assertEquals(1, dao.countOpenIssuesByRule(1L, 2L, 5).size());
    assertNotNull(dao.findRule("engine", "rule").orElseThrow());
    assertEquals(1, dao.listRules(null, null, List.of(), 10, 0).size());
    assertEquals(0, dao.countRules(null, null, List.of()));
    assertEquals(1, dao.listQualityGates(null).size());
    assertNotNull(dao.findDefaultQualityGate().orElseThrow());
    assertNotNull(dao.findQualityGateForProject(1L).orElseThrow());
    assertEquals(1, dao.listMeasures(1L).size());
  }

  @Test
  void mutationQueriesReportWhetherARowChanged() {
    JdbcKkQualityDao dao = new JdbcKkQualityDao(new UpdatingJdbcTemplate(),
        new com.github.klboke.kkrepo.persistence.jdbc.internal.support.JsonColumns(
            new com.fasterxml.jackson.databind.ObjectMapper(), jsonDialect()));

    assertTrue(dao.updateProject(1L, "key", "name", "org", "private", java.time.Instant.now()));
    assertTrue(dao.bindRepository(1L, 2L, java.time.Instant.now()));
    assertTrue(dao.deleteProject(1L));
    assertTrue(dao.lockBranch(1L));
    assertTrue(dao.completeAnalysis(1L, 2, 1, "sha", java.time.Instant.now()));
    assertTrue(dao.failAnalysis(1L, "error", java.time.Instant.now()));
    assertTrue(dao.observeIssue(1L, 2L, "file", 1, 2, "MAJOR", "BUG", "msg", java.time.Instant.now()));
    assertTrue(dao.updateIssueState(1L, 2L, "fp", "CLOSED", "FIXED", "alice", java.time.Instant.now()));
    assertTrue(dao.updateQualityGate(1L, "name", List.of(), false, java.time.Instant.now()));
    assertTrue(dao.deleteQualityGate(1L));
    assertEquals(1, dao.clearDefaultQualityGates());
    assertEquals(1L, dao.closeUnseenIssues(1L, 2L, 3L, List.of("semgrep"), java.time.Instant.now()));
    // An empty analyzer scope reconciles nothing and must not issue SQL at all.
    assertEquals(0L, dao.closeUnseenIssues(1L, 2L, 3L, List.of(), java.time.Instant.now()));
    assertEquals(1L, dao.countNewIssues(1L, 2L, 3L));
  }

  @Test
  void insertStatementsBindEveryColumnEvenWhenNoKeyIsGenerated() {
    JdbcKkQualityDao dao = new JdbcKkQualityDao(new StatementBindingJdbcTemplate(),
        new com.github.klboke.kkrepo.persistence.jdbc.internal.support.JsonColumns(
            new com.fasterxml.jackson.databind.ObjectMapper(), jsonDialect()));
    Instant now = java.time.Instant.now();

    assertThrows(IllegalStateException.class, () -> dao.insertProject(
        "ext", "orders", "Orders", "org", "private", 1L, now));
    assertThrows(IllegalStateException.class, () -> dao.insertProject(
        "ext", "orders", "Orders", "org", "private", null, now));
    assertThrows(IllegalStateException.class, () -> dao.insertBranch(1L, "main", true, now));
    assertThrows(IllegalStateException.class, () -> dao.insertAnalysis(
        new com.github.klboke.kkrepo.persistence.jdbc.api.KkQualityDao.Analysis(
            0L, 1L, 2L, "analysis", "RUNNING", "rev", "sha", 0, 0, now, now, null, null)));
    assertThrows(IllegalStateException.class, () -> dao.insertIssue(
        1L, 2L, "fp", 3L, "file", 1, 2, "engine", "rule", "MAJOR", "BUG", "message", now));
    assertThrows(IllegalStateException.class, () -> dao.insertIssue(
        1L, 2L, "fp", 3L, "file", null, null, "engine", "rule", "MAJOR", "BUG", "message", now));
    assertThrows(IllegalStateException.class, () -> dao.insertQualityGate(
        null, "ext", "Gate", List.of(Map.of("metric", "bugs")), true, now));
    assertThrows(IllegalStateException.class, () -> dao.insertQualityGate(
        1L, "ext", "Gate", List.of(Map.of("metric", "bugs")), true, now));

    dao.insertOccurrence(1L, 2L, 3, 4, "hash", now);
    dao.upsertRule("engine", "rule", "Rule", "MAJOR", "java", "desc", "fix", now);
    dao.replaceMeasures(1L, List.of(
        new com.github.klboke.kkrepo.persistence.jdbc.api.KkQualityDao.Measure(
            1L, "bugs", java.math.BigDecimal.ONE, null),
        new com.github.klboke.kkrepo.persistence.jdbc.api.KkQualityDao.Measure(
            1L, "text", null, "value")));

    JdbcKkQualityDao updateBranch = new JdbcKkQualityDao(new FirstUpdateMissesJdbcTemplate(),
        new com.github.klboke.kkrepo.persistence.jdbc.internal.support.JsonColumns(
            new com.fasterxml.jackson.databind.ObjectMapper(), jsonDialect()));
    updateBranch.upsertRule("engine", "rule", "Rule", "MAJOR", "java", "desc", "fix", now);
  }

  @Test
  void optionalFiltersAndBranchesAreBound() {
    JdbcKkQualityDao dao = new JdbcKkQualityDao(new MappingJdbcTemplate(resultSet()), null);

    assertEquals(1, dao.listProjects("org", "ord", 10, 0).size());
    assertEquals(0, dao.countProjects("org", "ord"));
    assertEquals(0, dao.countProjectsInRepositories(List.of(), "org", "ord"));
    assertEquals(1, dao.listProjectsInRepositories(List.of(1L), "org", "ord", 10, 0).size());
    assertEquals(0, dao.countProjectsInRepositories(List.of(1L), "org", "ord"));
    assertNotNull(dao.findLatestAnalysis(1L, null).orElseThrow());
    assertNotNull(dao.findLatestAnalysis(1L, 2L).orElseThrow());
    assertEquals(1, dao.listRules("engine", "xss", List.of("java"), 10, 0).size());
    assertEquals(1, dao.listQualityGates(1L).size());
    var full = new com.github.klboke.kkrepo.persistence.jdbc.api.KkQualityDao.IssueFilter(
        List.of("OPEN"), "FIXED", List.of("BUG"), List.of("MAJOR"), List.of("rule"),
        "engine", "alice", "file", "query");
    assertEquals(1, dao.listIssues(1L, 2L, full, 10, 0).size());
    assertEquals(0, dao.countIssues(1L, null, full));
  }

  private static final class StatementBindingJdbcTemplate extends UpdatingJdbcTemplate {
    @Override
    public int update(org.springframework.jdbc.core.PreparedStatementCreator creator,
        org.springframework.jdbc.support.KeyHolder keyHolder) throws DataAccessException {
      try {
        creator.createPreparedStatement(connection());
      } catch (SQLException error) {
        throw new IllegalStateException(error);
      }
      return 1;
    }

    private static java.sql.Connection connection() {
      return (java.sql.Connection) Proxy.newProxyInstance(
          JdbcKkQualityDaoTest.class.getClassLoader(),
          new Class<?>[] {java.sql.Connection.class},
          (proxy, method, args) -> {
            Class<?> type = method.getReturnType();
            if (type == java.sql.PreparedStatement.class) {
              return statement();
            }
            if (type == boolean.class) return false;
            if (type == int.class) return 0;
            return null;
          });
    }

    private static java.sql.PreparedStatement statement() {
      return (java.sql.PreparedStatement) Proxy.newProxyInstance(
          JdbcKkQualityDaoTest.class.getClassLoader(),
          new Class<?>[] {java.sql.PreparedStatement.class},
          (proxy, method, args) -> {
            Class<?> type = method.getReturnType();
            if (type == int.class) return 0;
            if (type == boolean.class) return false;
            return null;
          });
    }
  }

  private static class FirstUpdateMissesJdbcTemplate extends UpdatingJdbcTemplate {
    private int updates;

    @Override
    public int update(String sql, Object... args) throws DataAccessException {
      return ++updates == 1 ? 0 : 1;
    }
  }

  private static final class MappingJdbcTemplate extends JdbcTemplate {
    private final ResultSet row;

    private MappingJdbcTemplate(ResultSet row) {
      this.row = row;
    }

    @Override
    public <T> List<T> query(String sql, RowMapper<T> rowMapper) throws DataAccessException {
      return List.of(map(rowMapper));
    }

    @Override
    public <T> List<T> query(String sql, RowMapper<T> rowMapper, Object... args)
        throws DataAccessException {
      return List.of(map(rowMapper));
    }

    @Override
    public <T> T queryForObject(String sql, Class<T> requiredType, Object... args)
        throws DataAccessException {
      return null;
    }

    private <T> T map(RowMapper<T> rowMapper) {
      try {
        return rowMapper.mapRow(row, 0);
      } catch (SQLException error) {
        throw new IllegalStateException(error);
      }
    }
  }

  private static class UpdatingJdbcTemplate extends JdbcTemplate {
    @Override
    public int update(String sql) throws DataAccessException {
      return 1;
    }

    @Override
    public int update(String sql, Object... args) throws DataAccessException {
      return 1;
    }

    @Override
    public <T> T queryForObject(String sql, Class<T> requiredType, Object... args)
        throws DataAccessException {
      return requiredType.cast(1L);
    }

    @Override
    public <T> List<T> queryForList(String sql, Class<T> elementType, Object... args)
        throws DataAccessException {
      return List.of(elementType.cast(1L));
    }
  }

  private static com.github.klboke.kkrepo.persistence.jdbc.spi.JsonPersistenceDialect jsonDialect() {
    return (com.github.klboke.kkrepo.persistence.jdbc.spi.JsonPersistenceDialect) Proxy.newProxyInstance(
        JdbcKkQualityDaoTest.class.getClassLoader(),
        new Class<?>[] {com.github.klboke.kkrepo.persistence.jdbc.spi.JsonPersistenceDialect.class},
        (proxy, method, args) -> {
          if ("jdbcValue".equals(method.getName())) return args[0];
          if (method.getReturnType() == String.class) return "";
          return null;
        });
  }

  /** Result set with non-null primitives and null objects; enough for the row mappers. */
  private static ResultSet resultSet() {    return (ResultSet) Proxy.newProxyInstance(
        JdbcKkQualityDaoTest.class.getClassLoader(),
        new Class<?>[] {ResultSet.class},
        (proxy, method, args) -> {
          Class<?> type = method.getReturnType();
          if (type == long.class) return 1L;
          if (type == int.class) return 1;
          if (type == boolean.class) return false;
          return null;
        });
  }
}
