package com.github.klboke.kkrepo.server.architecture;

import static com.github.klboke.kkrepo.server.architecture.ProjectClasses.ALL_PROJECT_CLASSES;
import static com.github.klboke.kkrepo.server.architecture.ProjectClasses.ROOT;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.tngtech.archunit.core.domain.JavaClass;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import org.junit.jupiter.api.Test;

class ServerDependencyArchitectureTest {
  private static final String SERVER = ROOT + ".server.";

  @Test
  void onlyExistingServerDependenciesMayParticipateInCycles() throws IOException {
    Map<String, Set<String>> graph = new HashMap<>();
    for (JavaClass origin : ALL_PROJECT_CLASSES) {
      String source = slice(origin);
      if (source == null) continue;
      for (var dependency : origin.getDirectDependenciesFromSelf()) {
        String target = slice(dependency.getTargetClass());
        if (target != null && !source.equals(target)) {
          graph.computeIfAbsent(source, ignored -> new HashSet<>()).add(target);
        }
      }
    }

    // Store each directed edge once, even if it participates in thousands of cycles.
    // Delete obsolete exceptions as dependencies disappear. Do not regenerate on failure.
    try (var baseline = getClass().getResourceAsStream("/architecture/server-cycles.txt")) {
      var expected = new String(baseline.readAllBytes(), StandardCharsets.UTF_8).lines().toList();
      assertEquals(expected, cyclicEdges(graph),
          "Remove new cyclic dependencies or trim obsolete entries in server-cycles.txt");
    }
  }

  @Test
  void indirectCyclesAreDetectedWithoutFreezingUnrelatedEdges() {
    var graph = Map.of("a", Set.of("b", "external"), "b", Set.of("c"),
        "c", Set.of("a", "b"), "caller", Set.of("a"));
    assertEquals(List.of("a -> b", "b -> c", "c -> a b"), cyclicEdges(graph));
  }

  @Test
  void sharedRuntimeAndProxyDoNotImportFormatOrStorageImplementations() {
    var violations = new TreeSet<String>();
    for (JavaClass origin : ALL_PROJECT_CLASSES) {
      String source = slice(origin);
      if (!"runtime".equals(source) && !"proxy".equals(source)) continue;
      var allowed = "runtime".equals(source) ? Set.of("runtime")
          : Set.of("proxy", "runtime", "blob");
      for (var dependency : origin.getDirectDependenciesFromSelf()) {
        JavaClass target = dependency.getTargetClass();
        String name = target.getPackageName();
        if (name.startsWith(ROOT + ".protocol.") || name.startsWith(ROOT + ".storage.")
            || (name.startsWith(SERVER) && !allowed.contains(slice(target)))) {
          violations.add(origin.getSimpleName() + " -> " + target.getName());
        }
      }
    }
    assertTrue(violations.isEmpty(), () -> "Keep concrete adapters outside shared services: " + violations);
  }

  @Test
  void rawDoesNotImportOtherProtocolsEvenForInlinedConstants() throws IOException {
    // javac erases references to constant strings, so they are invisible to ArchUnit.
    Path module = Path.of(System.getProperty("user.dir"));
    if (!Files.isDirectory(module.resolve("protocol-raw-runtime"))) module = module.getParent();
    module = module.resolve("protocol-raw-runtime");
    Path raw = module.resolve("src/main/java").resolve(SERVER.replace('.', '/')).resolve("raw");
    try (var sources = Files.walk(raw)) {
      for (Path file : sources.filter(path -> path.toString().endsWith(".java")).toList()) {
        String source = Files.readString(file);
        assertFalse(source.contains(SERVER + "yum."), file.toString());
        assertFalse(source.contains(ROOT + ".protocol."), file.toString());
      }
    }
  }

  // Match the first package below server. The application entry point has no slice.
  private static String slice(JavaClass type) {
    String name = type.getPackageName();
    if (!name.startsWith(SERVER)) return null;
    int next = name.indexOf('.', SERVER.length());
    return name.substring(SERVER.length(), next < 0 ? name.length() : next);
  }

  private static List<String> cyclicEdges(Map<String, Set<String>> graph) {
    // An edge A -> B is cyclic exactly when B can reach A.
    Map<String, Set<String>> cyclic = new TreeMap<>();
    graph.forEach((start, targets) -> {
      var pending = new ArrayDeque<>(targets);
      var visited = new HashSet<String>();
      while (!pending.isEmpty()) {
        String current = pending.removeFirst();
        if (!visited.add(current)) continue;
        var next = graph.getOrDefault(current, Set.of());
        if (next.contains(start)) {
          cyclic.computeIfAbsent(current, ignored -> new TreeSet<>()).add(start);
        }
        pending.addAll(next);
      }
    });
    var result = new ArrayList<String>();
    cyclic.forEach((source, targets) -> result.add(source + " -> " + String.join(" ", targets)));
    return result;
  }
}
