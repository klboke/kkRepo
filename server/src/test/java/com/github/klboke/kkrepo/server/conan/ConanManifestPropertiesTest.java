package com.github.klboke.kkrepo.server.conan;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.github.klboke.kkrepo.core.RepositoryAttributes.ConanOverrides;
import com.github.klboke.kkrepo.protocol.conan.ConanManifestLimits;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.SystemEnvironmentPropertySource;
import org.springframework.core.io.support.ResourcePropertySource;

class ConanManifestPropertiesTest {
  @Test
  void bindsPackagedDefaultsAndEnvironmentOverridesAtRuntime() throws Exception {
    for (Map<String, Object> environment : java.util.List.of(Map.<String, Object>of(), Map.<String, Object>of(
        "KKREPO_CONAN_MANIFEST_MAX_ENTRIES", "50000",
        "KKREPO_CONAN_MANIFEST_MAX_BYTES", "16777216"))) {

      try (var context = new AnnotationConfigApplicationContext()) {
        context.getEnvironment().getPropertySources().addFirst(
            new SystemEnvironmentPropertySource("manifest-test-env", environment));
        context.getEnvironment().getPropertySources().addLast(
            new ResourcePropertySource("classpath:application.properties"));
        context.register(ConanManifestPolicy.class);
        context.refresh();
        var policy = context.getBean(ConanManifestPolicy.class);
        assertEquals(new ConanOverrides(
            policy.forRepository(inheritingRuntime()).maxEntries(),
            policy.forRepository(inheritingRuntime()).maxBytes()), policy.defaults());
        assertEquals(environment.isEmpty() ? ConanManifestLimits.DEFAULTS
                : new ConanManifestLimits(50000, 16777216),
            context.getBean(ConanManifestPolicy.class).forRepository(inheritingRuntime()));
      }
    }
  }

  private static RepositoryRuntime inheritingRuntime() {
    RepositoryRuntime runtime = mock(RepositoryRuntime.class);
    when(runtime.conanManifestMaxEntries()).thenReturn(null);
    when(runtime.conanManifestMaxBytes()).thenReturn(null);
    return runtime;
  }
}
