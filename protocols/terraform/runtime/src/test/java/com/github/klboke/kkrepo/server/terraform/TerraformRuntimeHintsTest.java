package com.github.klboke.kkrepo.server.terraform;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.RecordComponent;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.aot.hint.RuntimeHints;
import org.springframework.aot.hint.annotation.ReflectiveRuntimeHintsRegistrar;
import org.springframework.aot.hint.predicate.RuntimeHintsPredicates;

class TerraformRuntimeHintsTest {
  @Test
  void registersConstructorsAndAccessorsForBoundRecords() throws ReflectiveOperationException {
    var hints = new RuntimeHints();
    new ReflectiveRuntimeHintsRegistrar().registerRuntimeHints(hints, TerraformService.class);
    var reflection = RuntimeHintsPredicates.reflection();
    for (Class<?> record : List.of(
        TerraformMetadataCache.ProviderSnapshot.class,
        TerraformMetadataCache.GroupSnapshot.class)) {
      var components = record.getRecordComponents();
      var parameters = Arrays.stream(components).map(RecordComponent::getType).toArray(Class<?>[]::new);
      assertTrue(reflection.onConstructorInvocation(record.getDeclaredConstructor(parameters)).test(hints),
          record.getName());
      for (var component : components) {
        assertTrue(reflection.onMethodInvocation(component.getAccessor()).test(hints),
            component.getAccessor().toString());
      }
    }
  }
}
