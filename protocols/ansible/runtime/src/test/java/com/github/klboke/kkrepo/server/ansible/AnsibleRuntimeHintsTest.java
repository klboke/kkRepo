package com.github.klboke.kkrepo.server.ansible;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.aot.hint.RuntimeHints;
import org.springframework.aot.hint.annotation.ReflectiveRuntimeHintsRegistrar;
import org.springframework.aot.hint.predicate.RuntimeHintsPredicates;

class AnsibleRuntimeHintsTest {
  @Test
  void registersVersionListSnapshotForSharedCacheReadsAndWrites() throws ReflectiveOperationException {
    var hints = new RuntimeHints();
    new ReflectiveRuntimeHintsRegistrar().registerRuntimeHints(hints, AnsibleVersionListCache.class);
    var reflection = RuntimeHintsPredicates.reflection();
    var snapshot = AnsibleVersionListCache.Snapshot.class;
    assertTrue(reflection.onConstructorInvocation(
        snapshot.getDeclaredConstructor(List.class, String.class, Instant.class)).test(hints));
    for (var component : snapshot.getRecordComponents()) {
      assertTrue(reflection.onMethodInvocation(component.getAccessor()).test(hints));
    }
  }
}
