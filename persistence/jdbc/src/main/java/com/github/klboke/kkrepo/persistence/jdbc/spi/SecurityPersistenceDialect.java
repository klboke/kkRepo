package com.github.klboke.kkrepo.persistence.jdbc.spi;

import com.github.klboke.kkrepo.persistence.jdbc.internal.support.JdbcInserts;
import java.util.OptionalLong;
import org.springframework.jdbc.core.JdbcOperations;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.PreparedStatementSetter;

/** Database-specific security persistence operations. */
public interface SecurityPersistenceDialect {
  /** Ordered queue claim that skips locked candidates and locks their parent asset keys. */
  String claimScanCandidatesSql();

  /** Inserts a candidate task without an explicit idempotency key, returning empty on a dedupe hit. */
  default OptionalLong insertCandidateTask(
      JdbcTemplate jdbc, String sql, PreparedStatementSetter bind) {
    return JdbcInserts.tryInsert(jdbc, sql, bind);
  }

  /** Inserts the first projection for a candidate when the generation still matches. */
  default boolean insertCandidateState(
      JdbcTemplate jdbc, String sql, PreparedStatementSetter bind) {
    return JdbcInserts.tryUpdate(jdbc, sql, bind);
  }

  void insertPrivilegeIfAbsent(JdbcOperations jdbc, PrivilegeInsert privilege);

  void assignRoleIfAbsent(JdbcOperations jdbc, long userId, String roleId);

  void grantPrivilegeIfAbsent(JdbcOperations jdbc, String roleId, String privilegeId);

  void inheritRoleIfAbsent(JdbcOperations jdbc, String roleId, String childRoleId);

  record PrivilegeInsert(
      String privilegeId,
      String name,
      String description,
      String type,
      boolean readOnly,
      String propertiesJson) {
  }
}
