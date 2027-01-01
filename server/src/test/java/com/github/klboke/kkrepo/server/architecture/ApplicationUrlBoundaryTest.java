package com.github.klboke.kkrepo.server.architecture;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

class ApplicationUrlBoundaryTest {
  // Reading the context for request parsing, cookies and audit records is legitimate.
  // Building a path by hand (in either order) bypasses the shared URL rules.
  private static final Pattern MANUAL_JOIN = Pattern.compile(
      "\\.getContextPath\\(\\)\\s*\\+|\\+\\s*\\w+\\.getContextPath\\(\\)"
          + "|\\.serverBaseUrl\\([^)]*\\)\\s*\\+");

  @Test
  void buildApplicationLinksThroughApplicationUrls() throws IOException {
    Path helper = ProjectModules.directory("kkrepo-repository-runtime")
        .resolve("src/main/java/com/github/klboke/kkrepo/server/config/ApplicationUrls.java");
    List<Path> violations = new ArrayList<>();
    for (Path module : ProjectModules.DIRECTORIES.values()) {
      Path root = module.resolve("src/main/java");
      if (!Files.isDirectory(root)) continue;
      try (var files = Files.walk(root)) {
        for (Path file : files.filter(f -> f.toString().endsWith(".java")).toList()) {
          if (!file.equals(helper) && MANUAL_JOIN.matcher(Files.readString(file)).find()) {
            violations.add(ProjectModules.ROOT.relativize(file));
          }
        }
      }
    }
    assertTrue(violations.isEmpty(), "Use ApplicationUrls for mounted links in " + violations);
  }
}
