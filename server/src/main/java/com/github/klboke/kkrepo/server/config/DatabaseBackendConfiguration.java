package com.github.klboke.kkrepo.server.config;

import com.github.klboke.kkrepo.core.security.SecretCipher;
import com.github.klboke.kkrepo.persistence.jdbc.internal.JdbcRepositoryCredentialUpgrade;
import com.github.klboke.kkrepo.persistence.jdbc.spi.DatabaseDialect;
import com.github.klboke.kkrepo.persistence.jdbc.spi.DatabaseDialects;
import com.github.klboke.kkrepo.persistence.jdbc.spi.DatabaseType;
import java.sql.SQLException;
import javax.sql.DataSource;
import org.flywaydb.database.postgresql.PostgreSQLConfigurationExtension;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.flyway.autoconfigure.FlywayConfigurationCustomizer;
import org.springframework.boot.flyway.autoconfigure.FlywayMigrationStrategy;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

/** Selects and validates the configured relational database backend before migration. */
@Configuration(proxyBeanMethods = false)
public class DatabaseBackendConfiguration {
  @Value("${kkrepo.read-only:false}")
  private boolean readOnly;

  // Register unconditionally: IAM must remain selectable at runtime in the Native image.
  @Bean
  static DatabaseAuthenticationPostProcessor databaseAuthenticationPostProcessor(Environment environment) {
    return new DatabaseAuthenticationPostProcessor(environment);
  }

  @Bean
  DatabaseDialect databaseDialect(
      @Value("${kkrepo.database.type:mysql}") String configuredType) {
    return DatabaseDialects.load(DatabaseType.fromId(configuredType));
  }

  @Bean
  FlywayConfigurationCustomizer databaseFlywayCustomizer(DatabaseDialect dialect) {
    return configuration -> {
      configuration.baselineOnMigrate(dialect.type() == DatabaseType.MYSQL);
      if (dialect.type() == DatabaseType.POSTGRESQL) {
        // V37 validates NOT VALID constraints and builds indexes CONCURRENTLY in one explicitly
        // non-transactional migration. Flyway must allow those transactional and
        // non-transactional PostgreSQL statements to coexist in that script.
        configuration.mixed(true);
        configuration
            .getConfigurationExtension(PostgreSQLConfigurationExtension.class)
            .setTransactionalLock(false);
      }
    };
  }

  @Bean
  FlywayMigrationStrategy validatingFlywayMigrationStrategy(
      DataSource dataSource,
      DatabaseDialect dialect,
      SecretCipher credentialCipher) {
    return flyway -> {
      validateDatabaseProduct(dataSource, dialect.type());
      if (readOnly) {
        flyway.validate();
        return;
      }
      flyway.migrate();
      new JdbcRepositoryCredentialUpgrade(flyway.getConfiguration().getDataSource(), dialect, credentialCipher).run();
    };
  }

  static void validateDatabaseProduct(DataSource dataSource, DatabaseType configuredType) {
    try (var connection = dataSource.getConnection()) {
      String productName = connection.getMetaData().getDatabaseProductName();
      DatabaseType actualType = DatabaseType.fromProductName(productName);
      if (actualType != configuredType) {
        throw new IllegalStateException(
            "Configured database type " + configuredType.id()
                + " does not match JDBC database product " + productName);
      }
    } catch (SQLException e) {
      throw new IllegalStateException("Cannot validate JDBC database product", e);
    }
  }
}
