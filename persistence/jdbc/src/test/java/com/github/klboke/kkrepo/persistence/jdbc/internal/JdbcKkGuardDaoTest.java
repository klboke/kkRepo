package com.github.klboke.kkrepo.persistence.jdbc.internal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Proxy;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

class JdbcKkGuardDaoTest {

  @Test
  void everyReadQueryMapsItsRows() {
    JdbcKkGuardDao dao = new JdbcKkGuardDao(new MappingJdbcTemplate(resultSet()), null);

    assertEquals(1, dao.listOrganizations().size());
    assertNotNull(dao.findOrganization(1L).orElseThrow());
    assertNotNull(dao.findOrganizationByExternalId("org").orElseThrow());
    assertEquals(1, dao.listApplications().size());
    assertEquals(1, dao.listApplicationsByOrganization(7L).size());
    assertNotNull(dao.findApplication(1L).orElseThrow());
    assertNotNull(dao.findApplicationByExternalId("app").orElseThrow());
    assertNotNull(dao.findApplicationByPublicId("orders").orElseThrow());
    assertNotNull(dao.listApplicationTags(1L));
    assertNotNull(dao.findScan(1L).orElseThrow());
    assertNotNull(dao.findScanByScanId("scan").orElseThrow());
    assertNotNull(dao.lockScanByScanId("scan").orElseThrow());
    assertNotNull(dao.findCompletedScanBySbom(1L, "build", "sha").orElseThrow());
    assertNotNull(dao.findLatestScanByApplicationAndSource(1L, "build").orElseThrow());
    assertNotNull(dao.findScanSbom(1L));
    assertNotNull(dao.listClaimableScanIds(java.time.Instant.now(), 5));
    assertNotNull(dao.listScanComponents(1L));
    assertNotNull(dao.listScanFindings(1L));
    assertNotNull(dao.listPolicies(7L));
    assertNotNull(dao.findPolicy(1L).orElseThrow());
    assertNotNull(dao.findPolicyByPublicId(7L, "policy").orElseThrow());
    assertNotNull(dao.listViolations(1L));
  }

  @Test
  void mutationQueriesReportWhetherARowChanged() {
    JdbcKkGuardDao dao = new JdbcKkGuardDao(new UpdatingJdbcTemplate(), null);

    assertTrue(dao.updateOrganization(1L, "name", null, java.time.Instant.now()));
    assertTrue(dao.deleteOrganization(1L));
    assertTrue(dao.deleteApplication(1L));
    assertTrue(dao.deletePolicy(1L));
  }

  /** Returns one mapped row for every query so the production row mappers execute. */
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
    public <T> List<T> queryForList(String sql, Class<T> elementType, Object... args)
        throws DataAccessException {
      return List.of();
    }

    private <T> T map(RowMapper<T> rowMapper) {
      try {
        return rowMapper.mapRow(row, 0);
      } catch (SQLException error) {
        throw new IllegalStateException(error);
      }
    }
  }

  private static final class UpdatingJdbcTemplate extends JdbcTemplate {
    @Override
    public int update(String sql, Object... args) throws DataAccessException {
      return 1;
    }
  }

  /** Result set with zero/false primitives and null objects; enough for the row mappers. */
  private static ResultSet resultSet() {
    return (ResultSet) Proxy.newProxyInstance(
        JdbcKkGuardDaoTest.class.getClassLoader(),
        new Class<?>[] {ResultSet.class},
        (proxy, method, args) -> {
          Class<?> type = method.getReturnType();
          if (type == long.class) return 0L;
          if (type == int.class) return 0;
          if (type == boolean.class) return false;
          return null;
        });
  }
}
