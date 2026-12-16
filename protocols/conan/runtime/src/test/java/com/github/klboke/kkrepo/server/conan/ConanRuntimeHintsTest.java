package com.github.klboke.kkrepo.server.conan;

import static org.junit.jupiter.api.Assertions.assertTrue;

import com.github.klboke.kkrepo.core.RepositoryAttributes.ConanOverrides;
import org.junit.jupiter.api.Test;
import org.springframework.aot.hint.RuntimeHints;
import org.springframework.aot.hint.annotation.ReflectiveRuntimeHintsRegistrar;
import org.springframework.aot.hint.predicate.RuntimeHintsPredicates;

class ConanRuntimeHintsTest {
  @Test
  void registersNullableManifestOverridesForBinding() throws ReflectiveOperationException {
    var hints = new RuntimeHints();
    new ReflectiveRuntimeHintsRegistrar().registerRuntimeHints(hints, ConanManifestPolicy.class);
    var reflection = RuntimeHintsPredicates.reflection();
    var overrides = ConanOverrides.class;
    assertTrue(reflection.onConstructorInvocation(
        overrides.getDeclaredConstructor(Integer.class, Integer.class)).test(hints));
    for (var component : overrides.getRecordComponents()) {
      assertTrue(reflection.onMethodInvocation(component.getAccessor()).test(hints));
    }
  }
}
