package com.github.klboke.kkrepo.server;

import com.github.klboke.kkrepo.cache.CaffeineRuntimeHints;
import com.github.klboke.kkrepo.server.catalog.RepositoryCatalogHints;
import com.github.klboke.kkrepo.server.nativeimage.ApolloRuntimeHints;
import com.github.klboke.kkrepo.server.nativeimage.LdapRuntimeHints;
import com.github.klboke.kkrepo.server.nativeimage.QuartzRuntimeHints;
import com.github.klboke.kkrepo.server.nativeimage.RepositoryRuntimeHints;
import com.github.klboke.kkrepo.server.nativeimage.SecurityJsonRuntimeHints;
import com.github.klboke.kkrepo.server.nativeimage.SecuritySessionRuntimeHints;
import java.util.Map;
import org.springframework.aot.AotDetector;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.ImportRuntimeHints;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication(
    scanBasePackages = "com.github.klboke.kkrepo",
    excludeName = {
        "org.springframework.boot.autoconfigure.data.redis.RedisAutoConfiguration",
        "org.springframework.boot.autoconfigure.data.redis.RedisRepositoriesAutoConfiguration"
    })
@ImportRuntimeHints({
    ApolloRuntimeHints.class,
    CaffeineRuntimeHints.class,
    LdapRuntimeHints.class,
    QuartzRuntimeHints.class,
    RepositoryCatalogHints.class,
    RepositoryRuntimeHints.class,
    SecurityJsonRuntimeHints.class,
    SecuritySessionRuntimeHints.class
})
public class KkRepoApplication {
  private static final String APOLLO_CONFIG_IMPORT = "optional:apollo://";

  public static void main(String[] args) {
    configureApolloSystemProperties(System.getenv());
    SpringApplication app = new SpringApplication(KkRepoApplication.class);
    app.addInitializers(context -> configureReadOnly(context.getEnvironment()));
    app.run(args);
  }

  static void configureReadOnly(ConfigurableEnvironment env) {
    if (!env.getProperty("kkrepo.read-only", Boolean.class, false)) return;
    if (AotDetector.useGeneratedArtifacts()) {
      throw new IllegalStateException("Read-only replicas require the JVM distribution");
    }
    env.getPropertySources().addFirst(new MapPropertySource("readOnly", Map.ofEntries(
        Map.entry("spring.datasource.hikari.read-only", true),
        Map.entry("spring.quartz.auto-startup", false),
        Map.entry("spring.session.jdbc.cleanup-cron", "-"),
        Map.entry("kkrepo.cleanup.enabled", false),
        Map.entry("kkrepo.cleanup.scheduler.enabled", false),
        Map.entry("kkrepo.storage.file.temp-cleanup-enabled", false),
        Map.entry("kkrepo.catalog-cache.enabled", false),
        Map.entry("kkrepo.proxy.negative-cache.enabled", false),
        Map.entry("kkrepo.cache.asset-metadata.enabled", false),
        Map.entry("kkrepo.cache.basic-auth.enabled", false),
        Map.entry("kkrepo.security.authorization-cache.enabled", false))));
  }

  @Configuration(proxyBeanMethods = false)
  @ConditionalOnProperty(name = "kkrepo.read-only", havingValue = "false", matchIfMissing = true)
  @EnableScheduling
  static class WorkerScheduling {
  }

  static void configureApolloSystemProperties(Map<String, String> env) {
    String kkRepoApolloMeta = env.get("KKREPO_APOLLO_META");
    if (!hasText(System.getProperty("apollo.meta")) && hasText(kkRepoApolloMeta)) {
      System.setProperty("apollo.meta", kkRepoApolloMeta.trim());
    }

    if (apolloMetaConfigured(env) && !springConfigImportConfigured(env)) {
      System.setProperty("spring.config.import", APOLLO_CONFIG_IMPORT);
    }
  }

  private static boolean apolloMetaConfigured(Map<String, String> env) {
    return hasText(System.getProperty("apollo.meta"))
        || hasText(env.get("APOLLO_META"))
        || hasText(env.get("KKREPO_APOLLO_META"));
  }

  private static boolean springConfigImportConfigured(Map<String, String> env) {
    return hasText(System.getProperty("spring.config.import")) || hasText(env.get("SPRING_CONFIG_IMPORT"));
  }

  private static boolean hasText(String value) {
    return value != null && !value.isBlank();
  }
}
