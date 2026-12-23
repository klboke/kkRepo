package com.github.klboke.kkrepo.persistence.jdbc.internal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.github.klboke.kkrepo.persistence.jdbc.api.SecurityScanDao.TaskDraft;
import com.github.klboke.kkrepo.persistence.jdbc.spi.DatabaseDialect;
import com.github.klboke.kkrepo.security.scan.ScanEnums.RequestReason;
import com.github.klboke.kkrepo.security.scan.ScanEnums.ScanStage;
import com.github.klboke.kkrepo.security.scan.ScanEnums.SubjectKind;
import com.github.klboke.kkrepo.security.scan.ScanTaskPriorities;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

class JdbcSecurityScanDaoSchedulingTest {
  private static final Instant NOW = Instant.parse("2026-07-29T16:00:00Z");

  @Test
  void buildsOneBoundedIndexRangePerPriorityAndStatus() {
    RecordingJdbcTemplate jdbc = new RecordingJdbcTemplate(false);
    JdbcSecurityScanDao dao = dao(jdbc);

    for (int preferredPriority : List.of(
        ScanTaskPriorities.CONTENT, ScanTaskPriorities.VULNERABILITY_DATABASE,
        ScanTaskPriorities.POLICY, ScanTaskPriorities.CONTENT)) {
      int offset = jdbc.claimQueries.size();
      assertTrue(dao.claimTasks("worker", NOW, NOW.plusSeconds(30), 4).isEmpty());
      assertEquals(offset + 1, jdbc.claimQueries.size());
      var query = jdbc.claimQueries.get(offset);
      assertEquals(12, occurrences(query.sql(), "attempts_remaining = TRUE"));
      assertEquals(8, occurrences(query.sql(), "next_attempt_at <= ?"));
      assertEquals(4, occurrences(query.sql(), "lease_until < ?"));
      assertEquals(15, occurrences(query.sql(), "LIMIT ?"));
      assertEquals(3, occurrences(query.sql(), "CASE WHEN priority = ? THEN ? ELSE priority END DESC"));
      List<Object> expected = new ArrayList<>();
      for (String status : List.of("PENDING", "RETRY_WAIT", "RUNNING")) {
        for (int priority : ScanTaskPriorities.descending()) {
          expected.addAll(List.of(status, priority, Timestamp.from(NOW), 4));
        }
        expected.addAll(List.of(preferredPriority, ScanTaskPriorities.VULNERABILITY_DATABASE + 1, 4));
      }
      assertEquals(expected, query.arguments());
    }
  }

  @Test
  void skipsLockedRecentContentWithoutTryingTheSameRowTwice() {
    List<Long> lockOrder = new ArrayList<>();
    JdbcSecurityScanDao dao = dao(new JdbcTemplate() {
      @Override
      public <T> List<T> query(String sql, RowMapper<T> mapper, Object... args) {
        if (sql.contains("next_attempt_at BETWEEN")) {
          Timestamp since = Timestamp.from(NOW.minus(1, ChronoUnit.DAYS));
          assertEquals(2, occurrences(sql, "from_content_event = ? AND next_attempt_at BETWEEN"));
          assertEquals(3, occurrences(sql, "LIMIT ?"));
          assertEquals(List.of(
              ScanTaskPriorities.CONTENT, true, since, Timestamp.from(NOW), 2,
              ScanTaskPriorities.CONTENT, false, since, Timestamp.from(NOW), 2, 2),
              Arrays.asList(args));
          return List.of(contentRow(mapper, 2L, NOW.minusSeconds(30)));
        }
        if (!"PENDING".equals(args[0])) return List.of();
        return List.of(contentRow(mapper, 1L, NOW.minus(2, ChronoUnit.DAYS)),
            contentRow(mapper, 2L, NOW.minusSeconds(30)));
      }

      @Override
      public <T> List<T> queryForList(String sql, Class<T> type, Object... args) {
        assertTrue(sql.contains("FOR UPDATE SKIP LOCKED"));
        lockOrder.add((Long) args[0]);
        return List.of();
      }
    });

    for (int round = 0; round < 3; round++) {
      lockOrder.clear();
      assertTrue(dao.claimTasks("worker", NOW, NOW.plusSeconds(30), 2).isEmpty());
      assertEquals(round == 2 ? List.of(2L, 1L) : List.of(1L, 2L), lockOrder);
    }
  }

  private static <T> T contentRow(RowMapper<T> mapper, long id, Instant eligibleAt) {
    ResultSet row = (ResultSet) Proxy.newProxyInstance(ResultSet.class.getClassLoader(),
        new Class<?>[] {ResultSet.class}, (proxy, method, args) -> switch (method.getName()) {
          case "getLong" -> id;
          case "getString" -> "PENDING";
          case "getInt" -> ScanTaskPriorities.CONTENT;
          case "getTimestamp" -> Timestamp.from(eligibleAt);
          default -> throw new AssertionError(method.getName());
        });
    try {
      return mapper.mapRow(row, 0);
    } catch (SQLException e) {
      throw new AssertionError(e);
    }
  }

  @Test
  void validatesSchedulerInputsBeforeQuerying() {
    JdbcSecurityScanDao dao = dao(new RecordingJdbcTemplate(false));

    assertThrows(
        IllegalArgumentException.class,
        () -> dao.claimTasks(" ", NOW, NOW.plusSeconds(30), 1));
    assertThrows(
        IllegalArgumentException.class,
        () -> dao.claimTasks("worker", NOW, NOW, 1));
    assertThrows(
        IllegalArgumentException.class,
        () -> dao.createTask(new TaskDraft(
            1,
            null,
            SubjectKind.ASSET_BLOB,
            "sha256:" + "a".repeat(64),
            1,
            1,
            1,
            null,
            ScanStage.CATALOG_AND_MATCH,
            RequestReason.MANUAL,
            50,
            1,
            "test",
            null,
            null,
            NOW)));
  }

  @Test
  void locksTheCandidateBeforeMarkingTheObservedRunStale() {
    RecordingJdbcTemplate jdbc = new RecordingJdbcTemplate(true);
    JdbcSecurityScanDao dao = dao(jdbc);

    assertTrue(dao.markAssetStateStale(17, 3, 2, 11, NOW));
    assertEquals(List.of("lock-asset", "lock-candidate", "mark-stale"), jdbc.lockEvents);
  }

  @Test
  void skipsTheStateWriteWhenTheCandidateGenerationAdvanced() {
    RecordingJdbcTemplate jdbc = new RecordingJdbcTemplate(true);
    JdbcSecurityScanDao dao = dao(jdbc);

    assertFalse(dao.markAssetStateStale(17, 3, 1, 11, NOW));
    assertEquals(List.of("lock-asset", "lock-candidate"), jdbc.lockEvents);
  }

  @Test
  void locksTheAssetThenCandidateBeforeTheAdministrativeTaskRow() {
    RecordingJdbcTemplate jdbc = new RecordingJdbcTemplate(true);
    JdbcSecurityScanDao dao = dao(jdbc);

    assertTrue(dao.findTaskForUpdate(9).isEmpty());

    assertEquals(
        List.of("read-task-asset", "lock-asset", "lock-candidate", "lock-task"),
        jdbc.lockEvents);
  }

  private static int occurrences(String value, String needle) {
    return (value.length() - value.replace(needle, "").length()) / needle.length();
  }

  private static JdbcSecurityScanDao dao(JdbcTemplate jdbc) {
    DatabaseDialect dialect = (DatabaseDialect) Proxy.newProxyInstance(
        DatabaseDialect.class.getClassLoader(),
        new Class<?>[] {DatabaseDialect.class},
        (proxy, method, arguments) -> method.isDefault()
            ? InvocationHandler.invokeDefault(proxy, method, arguments)
            : null);
    return new JdbcSecurityScanDao(jdbc, null, dialect);
  }

  private record RecordedQuery(String sql, List<Object> arguments) {}

  private static final class RecordingJdbcTemplate extends JdbcTemplate {
    private final boolean returnTaskAsset;
    private final List<RecordedQuery> claimQueries = new ArrayList<>();
    private final List<String> lockEvents = new ArrayList<>();

    private RecordingJdbcTemplate(boolean returnTaskAsset) {
      this.returnTaskAsset = returnTaskAsset;
    }

    @Override
    public <T> List<T> query(String sql, RowMapper<T> rowMapper, Object... args) {
      String normalized = sql.stripLeading();
      if (normalized.startsWith(
          "(SELECT id, status, priority, requested_at, eligible_at FROM")) {
        claimQueries.add(new RecordedQuery(sql, Arrays.asList(args.clone())));
      } else if (normalized.startsWith("SELECT * FROM security_scan_task")) {
        lockEvents.add("lock-task");
      }
      return List.of();
    }

    @Override
    @SuppressWarnings("unchecked")
    public <T> List<T> queryForList(String sql, Class<T> elementType, Object... args) {
      String normalized = sql.stripLeading();
      if (normalized.startsWith("SELECT asset_id FROM security_scan_task")) {
        lockEvents.add("read-task-asset");
        return returnTaskAsset ? (List<T>) List.of(17L) : List.of();
      }
      if (normalized.equals("SELECT id FROM asset WHERE id = ? FOR SHARE")) {
        lockEvents.add("lock-asset");
      }
      if (normalized.contains("FROM security_scan_candidate") && normalized.contains("FOR UPDATE")) {
        lockEvents.add("lock-candidate");
        return (List<T>) List.of(2L);
      }
      return List.of();
    }

    @Override
    public int update(String sql, Object... args) {
      assertTrue(sql.stripLeading().startsWith("UPDATE asset_security_state"));
      lockEvents.add("mark-stale");
      return 1;
    }
  }
}
