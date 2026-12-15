package com.github.klboke.kkrepo.server.architecture;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

class SecurityScanningAotBoundaryTest {
  private static final String BUILD_TIME_CONDITION =
      "org.springframework.boot.autoconfigure.condition.ConditionalOnProperty";

  @Test
  void runtimeSecurityScanningToggleDoesNotControlBeanPresence() throws IOException {
    Path root = ProjectModules.ROOT;
    String sources = "src/main/java/com/github/klboke/kkrepo/server/securityscan";
    Set<String> conditionalBeans = new LinkedHashSet<>();
    Path runtime = ProjectModules.directory("kkrepo-security-scan-runtime");
    checkSources(root, runtime.resolve(sources), conditionalBeans);
    Path host = root.resolve("server").resolve(sources);
    if (Files.exists(host)) {
      checkSources(root, host, conditionalBeans);
    }

    assertEquals(Set.of(), conditionalBeans,
        "Native images freeze property-based bean conditions during AOT processing; "
            + "security-scanning beans must remain registered and gate work at runtime.");
  }

  private static void checkSources(Path root, Path sourceRoot, Set<String> conditionalBeans) throws IOException {
    try (Stream<Path> files = Files.walk(sourceRoot)) {
      for (Path file : files.filter(path -> path.toString().endsWith(".java")).toList()) {
        if (Files.readString(file).contains(BUILD_TIME_CONDITION)) {
          conditionalBeans.add(root.relativize(file).toString());
        }
      }
    }
  }
}
