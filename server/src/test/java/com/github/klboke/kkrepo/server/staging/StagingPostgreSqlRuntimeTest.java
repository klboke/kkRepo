package com.github.klboke.kkrepo.server.staging;

import java.sql.Connection;
import java.sql.DriverManager;
import java.util.Map;
import org.testcontainers.postgresql.PostgreSQLContainer;

class StagingPostgreSqlRuntimeTest extends StagingRuntimeContract {
  private final PostgreSQLContainer database = new PostgreSQLContainer("postgres:16")
      .withDatabaseName("kkrepo").withUsername("kkrepo").withPassword("kkrepo");

  @Override
  Map<String, Object> startDatabase() {
    database.start();
    return Map.of("kkrepo.database.type", "postgresql",
        "spring.datasource.url", database.getJdbcUrl(),
        "spring.datasource.username", "kkrepo",
        "spring.datasource.password", "kkrepo");
  }

  @Override
  void stopDatabase() {
    database.stop();
  }

  @Override
  Connection connect() throws Exception {
    return DriverManager.getConnection(database.getJdbcUrl(), "kkrepo", "kkrepo");
  }

  @Override
  int waitingStatements(Connection connection, String table) throws Exception {
    try (var statement = connection.prepareStatement("""
        SELECT COUNT(*) FROM pg_stat_activity
        WHERE pid <> pg_backend_pid() AND wait_event_type = 'Lock' AND query ~ ?
        """)) {
      statement.setString(1, "\\m" + table + "\\M");
      try (var rows = statement.executeQuery()) {
        rows.next();
        return rows.getInt(1);
      }
    }
  }

  @Override
  void killWaiting(Connection connection, String table) throws Exception {
    try (var statement = connection.prepareStatement("""
        SELECT pg_terminate_backend(pid) FROM pg_stat_activity
        WHERE pid <> pg_backend_pid() AND wait_event_type = 'Lock' AND query ~ ?
        """)) {
      statement.setString(1, "\\m" + table + "\\M");
      statement.execute();
    }
  }
}
