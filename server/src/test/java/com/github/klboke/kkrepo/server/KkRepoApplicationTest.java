package com.github.klboke.kkrepo.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mockStatic;

import com.github.klboke.kkrepo.server.nativeimage.RepositoryRuntimeHints;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.aot.AotDetector;
import org.springframework.context.annotation.ImportRuntimeHints;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;

class KkRepoApplicationTest {
  @Test
  void replicaRejectsGeneratedWriterConfiguration() {
    var env = new StandardEnvironment();
    env.getPropertySources().addFirst(new MapPropertySource("test", Map.of("kkrepo.read-only", true)));
    try (var aot = mockStatic(AotDetector.class)) {
      aot.when(AotDetector::useGeneratedArtifacts).thenReturn(true);
      assertThrows(IllegalStateException.class, () -> KkRepoApplication.configureReadOnly(env));
    }
  }

  @Test
  void replicaDisablesWritersButPreservesDownloadPolicyEvaluation() {
    var env = new StandardEnvironment();
    env.getPropertySources().addFirst(new MapPropertySource("test", Map.of(
        "kkrepo.read-only", true,
        "spring.datasource.hikari.read-only", false,
        "spring.quartz.auto-startup", true,
        "kkrepo.security-scanning.enabled", true)));
    KkRepoApplication.configureReadOnly(env);
    assertEquals("true", env.getProperty("spring.datasource.hikari.read-only"));
    assertEquals("false", env.getProperty("spring.quartz.auto-startup"));
    assertEquals("-", env.getProperty("spring.session.jdbc.cleanup-cron"));
    assertEquals("true", env.getProperty("kkrepo.security-scanning.enabled"));
  }

  @Test
  void importsRepositoryRuntimeHintsForNativeBuilds() {
    var hints = KkRepoApplication.class.getAnnotation(ImportRuntimeHints.class);
    assertTrue(List.of(hints.value()).contains(RepositoryRuntimeHints.class));
  }

  @Test
  void leavesApolloDisabledWhenMetaIsNotConfigured() {
    withApolloSystemPropertiesCleared(() -> {
      KkRepoApplication.configureApolloSystemProperties(Map.of());

      assertNull(System.getProperty("apollo.meta"));
      assertNull(System.getProperty("spring.config.import"));
    });
  }

  @Test
  void mapsNexusApolloMetaToApolloSystemProperties() {
    withApolloSystemPropertiesCleared(() -> {
      KkRepoApplication.configureApolloSystemProperties(Map.of(
          "KKREPO_APOLLO_META", " http://apollo-config:8080 "));

      assertEquals("http://apollo-config:8080", System.getProperty("apollo.meta"));
      assertEquals("optional:apollo://", System.getProperty("spring.config.import"));
    });
  }

  @Test
  void preservesExplicitApolloAndImportSystemProperties() {
    withApolloSystemPropertiesCleared(() -> {
      System.setProperty("apollo.meta", "http://explicit-apollo:8080");
      System.setProperty("spring.config.import", "optional:file:/tmp/kkrepo/");

      KkRepoApplication.configureApolloSystemProperties(Map.of(
          "KKREPO_APOLLO_META", "http://ignored-apollo:8080"));

      assertEquals("http://explicit-apollo:8080", System.getProperty("apollo.meta"));
      assertEquals("optional:file:/tmp/kkrepo/", System.getProperty("spring.config.import"));
    });
  }

  private static void withApolloSystemPropertiesCleared(Runnable action) {
    String previousMeta = System.getProperty("apollo.meta");
    String previousImport = System.getProperty("spring.config.import");
    try {
      System.clearProperty("apollo.meta");
      System.clearProperty("spring.config.import");
      action.run();
    } finally {
      restoreSystemProperty("apollo.meta", previousMeta);
      restoreSystemProperty("spring.config.import", previousImport);
    }
  }

  private static void restoreSystemProperty(String key, String value) {
    if (value == null) {
      System.clearProperty(key);
    } else {
      System.setProperty(key, value);
    }
  }
}
