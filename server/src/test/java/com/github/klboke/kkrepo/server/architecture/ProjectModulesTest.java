package com.github.klboke.kkrepo.server.architecture;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.file.Path;
import org.junit.jupiter.api.Test;

class ProjectModulesTest {
  @Test
  void identifiesNestedModulesEvenWhenLeafNamesRepeat() {
    assertModule("kkrepo-cache", "cache");
    assertModule("kkrepo-protocol-apt", "protocols/apt/spec");
    assertModule("kkrepo-protocol-apt-runtime", "protocols/apt/runtime");
    assertModule("kkrepo-protocol-raw-runtime", "protocols/raw/runtime");
    assertModule("kkrepo-persistence-jdbc", "persistence/jdbc");
    assertModule("kkrepo-storage-s3", "storage/s3");
    assertModule("kkrepo-repository-management-runtime", "management/repository");
    assertModule("kkrepo-security-scan-runtime", "management/security-scan");
    assertModule("kkrepo-security-scan", "security-scan");
  }

  private static void assertModule(String artifactId, String path) {
    assertEquals(Path.of(path), ProjectModules.ROOT.relativize(ProjectModules.directory(artifactId)));
  }
}
