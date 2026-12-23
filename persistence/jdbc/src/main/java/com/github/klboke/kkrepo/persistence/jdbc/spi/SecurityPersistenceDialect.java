package com.github.klboke.kkrepo.persistence.jdbc.spi;

import com.github.klboke.kkrepo.persistence.jdbc.internal.support.JdbcInserts;
import java.util.OptionalInt;
import java.util.OptionalLong;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcOperations;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.PreparedStatementSetter;

/** Database-specific security persistence operations. */
public interface SecurityPersistenceDialect {
  /** Ordered queue claim that skips locked candidates and locks their parent asset keys. */
  String claimScanCandidatesSql(boolean preferEvents);

  /** Returns false when another observation already created the candidate for this asset. */
  default boolean insertScanCandidate(
      JdbcTemplate jdbc, String sql, PreparedStatementSetter bind) {
    return JdbcInserts.tryUpdate(jdbc, sql, bind);
  }

  /** Returns empty when an existing snapshot needs its observation refreshed. */
  default OptionalLong insertScannerSnapshot(
      JdbcTemplate jdbc, String sql, PreparedStatementSetter bind) {
    return JdbcInserts.tryInsert(jdbc, sql, bind);
  }

  /** Returns empty when a scan run already owns the match fingerprint. */
  default OptionalLong insertScanRun(
      JdbcTemplate jdbc, String sql, PreparedStatementSetter bind) {
    return JdbcInserts.tryInsert(jdbc, sql, bind);
  }

  /**
   * Returns the inserted row count. On MySQL a duplicate rejects the whole statement, leaving
   * the transaction usable for a row-wise retry. Other constraint failures must propagate.
   */
  default OptionalInt insertScanFindings(
      JdbcTemplate jdbc, String sql, PreparedStatementSetter bind) {
    try {
      return OptionalInt.of(jdbc.update(sql, bind));
    } catch (DuplicateKeyException conflict) {
      return OptionalInt.empty();
    }
  }

  /** Preserves the first association time when a replica repeats a run subject. */
  default void insertScanRunSubject(
      JdbcTemplate jdbc, String sql, PreparedStatementSetter bind) {
    JdbcInserts.tryUpdate(jdbc, sql, bind);
  }

  /** Inserts a candidate task without an explicit idempotency key, returning empty on a dedupe hit. */
  default OptionalLong insertCandidateTask(
      JdbcTemplate jdbc, String sql, PreparedStatementSetter bind) {
    return JdbcInserts.tryInsert(jdbc, sql, bind);
  }

  /** Returns empty when a task already owns the dedupe key or the repository idempotency key. */
  default OptionalLong insertScanTask(
      JdbcTemplate jdbc, String sql, PreparedStatementSetter bind) {
    return JdbcInserts.tryInsert(jdbc, sql, bind);
  }

  /** Multi-row task insert. Preserve the winner of either unique key without masking other errors. */
  String insertScanTasksIfAbsent(String insertSql);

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
