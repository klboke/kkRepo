package com.github.klboke.kkrepo.server.cleanup;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.github.klboke.kkrepo.core.RepositoryFormat;
import org.junit.jupiter.api.Test;

class CleanupPolicyCapabilitiesTest {
  @Test
  void supportedFormatsExposeCleanupAndProtocolsWithoutSafeDeletionRejectIt() {
    var capabilities = new CleanupPolicyCapabilities().all();

    assertEquals(RepositoryFormat.values().length, capabilities.size());
    var unsupported = java.util.Set.of(
        RepositoryFormat.GITLFS, RepositoryFormat.OHPM, RepositoryFormat.WINGET);
    assertTrue(capabilities.stream()
        .filter(item -> !unsupported.contains(item.format()))
        .allMatch(item -> item.tryRunSupported()
            && item.lastDownloadedSupported()
            && item.executeSupported()));
    for (var capability : capabilities.stream()
        .filter(item -> unsupported.contains(item.format())).toList()) {
      org.junit.jupiter.api.Assertions.assertFalse(capability.tryRunSupported());
      org.junit.jupiter.api.Assertions.assertFalse(capability.executeSupported());
      org.junit.jupiter.api.Assertions.assertFalse(capability.lastDownloadedSupported());
    }
  }

  @Test
  void ecosystemReleaseTypesAndPrecedence() {
    var caps = new CleanupPolicyCapabilities();
    var scoped = java.util.Map.<String, Object>of("tagPattern", "ci-*", "retainCount", 0);
    var stored = CleanupCriteria.forFormat(scoped, RepositoryFormat.DOCKER, caps).storedRules(scoped);
    assertEquals("SCOPED_COMPONENT", stored.get("mode"));
    assertTrue(CleanupCriteria.forFormat(stored, RepositoryFormat.DOCKER, caps).matchesTag("ci-123"));
    var orders = java.util.Map.of(
        RepositoryFormat.NPM, java.util.List.of("1.0.0-rc.2", "1.0.0-rc.10", "1.0.0", "1.10.0"),
        RepositoryFormat.HELM, java.util.List.of("v1.2-beta.3", "1.2", "v01.10"),
        RepositoryFormat.NUGET, java.util.List.of("2.0.0.1-RC.2", "2.0.0.1-rc.10", "2.0.0.1", "2.0.0.10"),
        RepositoryFormat.PYPI, java.util.List.of("1.dev2", "1.0a1", "1b1", "1.0rc1", "1", "1+abc",
            "1+1", "1.post1.dev2", "1.post1", "1!0.1"));
    orders.forEach((format, order) -> {
      var comparator = caps.versionComparator(format).orElseThrow();
      for (int i = 1; i < order.size(); i++) assertTrue(comparator.compare(order.get(i-1), order.get(i)) < 0);
      assertTrue(CleanupPolicyCapabilities.isPrerelease(format, order.getFirst()));
      org.junit.jupiter.api.Assertions.assertFalse(CleanupPolicyCapabilities.isPrerelease(format, order.getLast()));
    });
    assertEquals(0, caps.versionComparator(RepositoryFormat.PYPI).orElseThrow().compare("v1.0c1", "1.0.0-rc.1"));
    assertEquals(0, caps.versionComparator(RepositoryFormat.NUGET).orElseThrow().compare("1-RC.1", "1.0.0-rc.1+build"));
  }

  @Test
  void rejectsUnknownRulesAndUnsupportedScopesIncludingNestedRules() {
    var caps = new CleanupPolicyCapabilities();
    for (var criteria : java.util.List.<java.util.Map<String, Object>>of(
        java.util.Map.of("publishedOlderThanDays", 10, "releaseTyp", "RELEASE"),
        java.util.Map.of("retainCount", 1, "tagPattern", "ci-*"),
        java.util.Map.of("retainCount", 1, "releaseType", "PRERELEASE"),
        java.util.Map.of("mode", "MAVEN_SNAPSHOT_BUILDS", "snapshot", java.util.Map.of("retainCount", 2, "releaseType", "RELEASE")))) {
      org.junit.jupiter.api.Assertions.assertThrows(CleanupValidationException.class,
          () -> CleanupCriteria.forFormat(criteria, RepositoryFormat.MAVEN2, caps));
    }
  }

  @Test
  void rRetainCountUsesNumericPackageVersionOrdering() {
    var comparator = new CleanupPolicyCapabilities()
        .versionComparator(RepositoryFormat.R).orElseThrow();

    assertTrue(comparator.compare("0.9", "0.75") < 0);
    assertTrue(comparator.compare("1.2-10", "1.2-9") > 0);
    assertEquals(0, comparator.compare("0.01.0", "0.1-0"));
  }

  @Test
  void goRetainCountUsesGoSemverOrdering() {
    CleanupPolicyCapabilities capabilities = new CleanupPolicyCapabilities();
    var comparator = capabilities.versionComparator(RepositoryFormat.GO).orElseThrow();

    assertTrue(capabilities.supportsRetainCount(RepositoryFormat.GO));
    assertTrue(comparator.compare("v1.10.0", "v1.9.9") > 0);
    assertTrue(comparator.compare("v2.0.0-rc.1", "v2.0.0") < 0);
  }
}
