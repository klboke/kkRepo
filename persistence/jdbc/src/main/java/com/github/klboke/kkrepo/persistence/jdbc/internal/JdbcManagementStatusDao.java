package com.github.klboke.kkrepo.persistence.jdbc.internal;

import com.github.klboke.kkrepo.persistence.jdbc.api.ManagementStatusDao;
import com.github.klboke.kkrepo.persistence.jdbc.spi.DatabaseDialect;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class JdbcManagementStatusDao implements ManagementStatusDao {
  private final JdbcTemplate jdbc;
  private final DatabaseDialect dialect;

  public JdbcManagementStatusDao(JdbcTemplate jdbc, DatabaseDialect dialect) {
    this.jdbc = jdbc;
    this.dialect = dialect;
  }

  @Override
  public boolean writable() {
    return dialect.coordination().writable(jdbc);
  }

  @Override
  public List<String> activeSchedulers(String schedulerName, long nowMillis) {
    return jdbc.queryForList("""
        SELECT INSTANCE_NAME FROM QRTZ_SCHEDULER_STATE
        WHERE SCHED_NAME = ? AND LAST_CHECKIN_TIME + 2 * CHECKIN_INTERVAL >= ?
        ORDER BY INSTANCE_NAME
        """, String.class, schedulerName, nowMillis);
  }
}
