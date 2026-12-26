package com.github.klboke.kkrepo.server.winget;

import static org.junit.jupiter.api.Assertions.assertTrue;

import com.github.klboke.kkrepo.protocol.winget.WingetIndex;
import java.lang.reflect.RecordComponent;
import java.util.Arrays;
import org.junit.jupiter.api.Test;
import org.springframework.aot.hint.RuntimeHints;
import org.springframework.aot.hint.annotation.ReflectiveRuntimeHintsRegistrar;
import org.springframework.aot.hint.predicate.RuntimeHintsPredicates;

/**
 * The hosted write path serializes {@link WingetIndex} into summary_json and reads it back with
 * Jackson's treeToValue, so the record needs native reflection metadata (@see
 * WingetHostedService's {@code @RegisterReflectionForBinding}).
 */
class WingetRuntimeHintsTest {

  @Test
  void registersWingetIndexForTheJacksonBindingsOfTheHostedStore() {
    RuntimeHints hints = new RuntimeHints();
    new ReflectiveRuntimeHintsRegistrar().registerRuntimeHints(hints, WingetHostedService.class);

    assertTrue(WingetIndex.class.isRecord());
    assertConstructorHint(hints, WingetIndex.class);
    for (RecordComponent component : WingetIndex.class.getRecordComponents()) {
      assertTrue(
          RuntimeHintsPredicates.reflection()
              .onMethodInvocation(component.getAccessor())
              .test(hints),
          () -> "Missing native accessor hint for WingetIndex." + component.getName());
    }
  }

  private static void assertConstructorHint(RuntimeHints hints, Class<?> type) {
    Class<?>[] parameters =
        Arrays.stream(type.getRecordComponents())
            .map(RecordComponent::getType)
            .toArray(Class<?>[]::new);
    try {
      assertTrue(
          RuntimeHintsPredicates.reflection()
              .onConstructorInvocation(type.getDeclaredConstructor(parameters))
              .test(hints),
          () -> "Missing native canonical constructor hint for " + type.getName());
    } catch (NoSuchMethodException e) {
      throw new AssertionError("Missing canonical record constructor for " + type.getName(), e);
    }
  }
}
