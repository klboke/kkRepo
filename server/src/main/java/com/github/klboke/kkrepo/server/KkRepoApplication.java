package com.github.klboke.kkrepo.server;

import com.github.klboke.kkrepo.cache.CaffeineRuntimeHints;
import com.github.klboke.kkrepo.server.catalog.RepositoryCatalogHints;
import com.github.klboke.kkrepo.server.nativeimage.ApolloRuntimeHints;
import com.github.klboke.kkrepo.server.nativeimage.JacksonRuntimeHints;
import com.github.klboke.kkrepo.server.nativeimage.LdapRuntimeHints;
import com.github.klboke.kkrepo.server.nativeimage.QuartzRuntimeHints;
import com.github.klboke.kkrepo.server.nativeimage.RepositoryRuntimeHints;
import com.github.klboke.kkrepo.server.nativeimage.SecurityJsonRuntimeHints;
import com.github.klboke.kkrepo.server.nativeimage.SecuritySessionRuntimeHints;
import java.util.Map;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.ImportRuntimeHints;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication(
    scanBasePackages = "com.github.klboke.kkrepo",
    excludeName = {
        "org.springframework.boot.autoconfigure.data.redis.RedisAutoConfiguration",
        "org.springframework.boot.autoconfigure.data.redis.RedisRepositoriesAutoConfiguration"
    })
@EnableScheduling
@ImportRuntimeHints({
    ApolloRuntimeHints.class,
    CaffeineRuntimeHints.class,
    JacksonRuntimeHints.class,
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
    SpringApplication.run(KkRepoApplication.class, args);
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
