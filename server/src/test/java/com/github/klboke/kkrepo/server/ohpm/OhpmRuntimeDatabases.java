package com.github.klboke.kkrepo.server.ohpm;

import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.junit.jupiter.api.extension.ParameterContext;
import org.junit.jupiter.api.extension.support.TypeBasedParameterResolver;
import org.testcontainers.containers.JdbcDatabaseContainer;
import org.testcontainers.mysql.MySQLContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** Share only the database servers. Each test migrates a fresh database for its two replicas. */
record OhpmRuntimeDatabases(ExtensionContext.Store containers) {
  static final class Resolver extends TypeBasedParameterResolver<OhpmRuntimeDatabases> {
    @Override
    public OhpmRuntimeDatabases resolveParameter(ParameterContext parameter, ExtensionContext context) {
      // JUnit closes the containers when the root store closes, including on test failures.
      var namespace = ExtensionContext.Namespace.create(OhpmRuntimeDatabases.class);
      return new OhpmRuntimeDatabases(context.getRoot().getStore(namespace));
    }
  }

  String postgres() throws SQLException {
    var postgres = containers.computeIfAbsent(PostgreSQLContainer.class, key -> {
      var database = new PostgreSQLContainer("postgres:12")
          .withDatabaseName("kkrepo").withUsername("kkrepo").withPassword("kkrepo")
          .withEnv("PGDATA", "/var/lib/postgresql/kkrepo-test-data")
          .withTmpFs(Map.of("/var/lib/postgresql", "rw"));
      database.start();
      return database;
    }, PostgreSQLContainer.class);
    return createDatabase(postgres);
  }

  String mysql() throws SQLException {
    var mysql = containers.computeIfAbsent(MySQLContainer.class, key -> {
      var database = new MySQLContainer("mysql:8.0")
          .withDatabaseName("kkrepo").withUsername("kkrepo").withPassword("kkrepo")
          .withTmpFs(Map.of("/var/lib/mysql", "rw"));
      database.start();
      return database;
    }, MySQLContainer.class);
    return createDatabase(mysql);
  }

  private static String createDatabase(JdbcDatabaseContainer<?> container) throws SQLException {
    String name = "ohpm" + UUID.randomUUID().toString().replace("-", "");
    String url = container.getJdbcUrl();
    boolean mysql = container instanceof MySQLContainer;
    String options = mysql ? "?useSSL=false&allowPublicKeyRetrieval=true&connectionTimeZone=UTC" : "";
    // Only setup needs MySQL root privileges. Both replicas still connect as kkrepo.
    String admin = mysql ? "root" : container.getUsername();
    try (var connection = DriverManager.getConnection(url + options, admin, container.getPassword());
        var statement = connection.createStatement()) {
      statement.execute("CREATE DATABASE " + name);
      if (mysql) statement.execute("GRANT ALL ON " + name + ".* TO 'kkrepo'@'%'");
    }
    return url.substring(0, url.lastIndexOf('/') + 1) + name + options;
  }
}
