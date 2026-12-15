package com.github.klboke.kkrepo.server.upload;

import static com.github.klboke.kkrepo.server.support.BindingAssertions.assertRecordBinding;

import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.aot.hint.RuntimeHints;
import org.springframework.aot.hint.annotation.ReflectiveRuntimeHintsRegistrar;

class ComponentUploadRuntimeHintsTest {
  @Test
  void registersNexusUploadDefinitions() {
    var hints = new RuntimeHints();
    new ReflectiveRuntimeHintsRegistrar().registerRuntimeHints(
        hints, ComponentUploadController.class);
    for (var type : List.of(
        UploadDefinition.class,
        UploadFieldDefinition.class)) {
      assertRecordBinding(hints, type);
    }
  }
}
