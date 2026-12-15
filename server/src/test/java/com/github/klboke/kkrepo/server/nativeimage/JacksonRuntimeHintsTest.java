package com.github.klboke.kkrepo.server.nativeimage;

import static com.github.klboke.kkrepo.server.support.BindingAssertions.assertRecordBinding;

import org.junit.jupiter.api.Test;
import org.springframework.aot.hint.RuntimeHints;
import org.springframework.util.ClassUtils;

class JacksonRuntimeHintsTest {

  @Test
  void registersRecordConstructorsAndAccessorsForDynamicJsonValues() {
    ClassLoader classLoader = getClass().getClassLoader();
    RuntimeHints hints = new RuntimeHints();
    new JacksonRuntimeHints().registerHints(hints, classLoader);

    for (String typeName : JacksonRuntimeHints.BINDING_TYPES) {
      Class<?> type = ClassUtils.resolveClassName(typeName, classLoader);
      assertRecordBinding(hints, type);
    }
  }
}
