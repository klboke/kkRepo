package com.github.klboke.kkrepo.server.composer;

import static com.github.klboke.kkrepo.server.support.BindingAssertions.assertRecordBinding;

import org.junit.jupiter.api.Test;
import org.springframework.aot.hint.RuntimeHints;
import org.springframework.aot.hint.annotation.ReflectiveRuntimeHintsRegistrar;

class ComposerRuntimeHintsTest {
  @Test
  void registersCachedDistRoute() {
    var hints = new RuntimeHints();
    new ReflectiveRuntimeHintsRegistrar().registerRuntimeHints(hints, ComposerProxyService.class);
    assertRecordBinding(hints, ComposerProxyService.Route.class);
  }
}
