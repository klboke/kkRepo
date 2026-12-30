package com.github.klboke.kkrepo.server.staging;

import java.sql.Connection;
import java.sql.DriverManager;
import java.util.ArrayList;
import java.util.Map;
import org.testcontainers.mysql.MySQLContainer;

class StagingMySqlRuntimeTest extends StagingRuntimeContract {
  private static final String OPTIONS = "?useSSL=false&allowPublicKeyRetrieval=true&connectionTimeZone=UTC";
  private final MySQLContainer database = new MySQLContainer("mysql:8.0")
      .withDatabaseName("kkrepo").withUsername("kkrepo").withPassword("kkrepo");

  @Override
  Map<String, Object> startDatabase() {
    database.start();
    return Map.of("kkrepo.database.type", "mysql",
        "spring.datasource.url", database.getJdbcUrl() + OPTIONS,
        "spring.datasource.username", "kkrepo",
        "spring.datasource.password", "kkrepo");
  }

  @Override
  void stopDatabase() {
    database.stop();
  }

  @Override
  Connection connect() throws Exception {
    return DriverManager.getConnection(database.getJdbcUrl() + OPTIONS, "root", "kkrepo");
  }

  @Override
  int waitingStatements(Connection connection, String table) throws Exception {
    try (var statement = connection.prepareStatement("""
        SELECT COUNT(DISTINCT w.requesting_thread_id) FROM performance_schema.data_lock_waits w
        JOIN performance_schema.data_locks l ON l.engine_lock_id = w.requesting_engine_lock_id
        WHERE l.object_name = ?
        """)) {
      statement.setString(1, table);
      try (var rows = statement.executeQuery()) {
        rows.next();
        return rows.getInt(1);
      }
    }
  }

  @Override
  void killWaiting(Connection connection, String table) throws Exception {
    var waiting = new ArrayList<Long>();
    try (var statement = connection.prepareStatement("""
        SELECT DISTINCT t.processlist_id FROM performance_schema.data_lock_waits w
        JOIN performance_schema.data_locks l ON l.engine_lock_id = w.requesting_engine_lock_id
        JOIN performance_schema.threads t ON t.thread_id = w.requesting_thread_id
        WHERE l.object_name = ?
        """)) {
      statement.setString(1, table);
      try (var rows = statement.executeQuery()) {
        while (rows.next()) waiting.add(rows.getLong(1));
      }
    }
    try (var statement = connection.createStatement()) {
      for (long id : waiting) statement.execute("KILL " + id);
    }
  }
}
