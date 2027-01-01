package com.github.klboke.kkrepo.server.openvsx;

import java.util.Map;
import org.testcontainers.mysql.MySQLContainer;

class OpenVsxMySqlRuntimeTest extends OpenVsxRuntimeContract {
  private final MySQLContainer database = new MySQLContainer("mysql:8.0")
      .withDatabaseName("kkrepo").withUsername("kkrepo").withPassword("kkrepo");

  @Override
  Map<String, Object> startDatabase() {
    database.start();
    return Map.of("kkrepo.database.type", "mysql",
        "spring.datasource.url", database.getJdbcUrl()
            + "?useSSL=false&allowPublicKeyRetrieval=true&connectionTimeZone=UTC",
        "spring.datasource.username", "kkrepo",
        "spring.datasource.password", "kkrepo");
  }

  @Override
  void stopDatabase() {
    database.stop();
  }
}
