package com.github.klboke.kkrepo.server.openvsx;

import java.util.Map;
import org.testcontainers.postgresql.PostgreSQLContainer;

class OpenVsxPostgreSqlRuntimeTest extends OpenVsxRuntimeContract {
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
}
