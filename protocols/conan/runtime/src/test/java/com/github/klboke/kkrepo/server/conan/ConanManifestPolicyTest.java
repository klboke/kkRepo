package com.github.klboke.kkrepo.server.conan;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.github.klboke.kkrepo.core.RepositoryAttributes.ConanOverrides;
import com.github.klboke.kkrepo.protocol.conan.ConanManifestLimits;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import java.util.Map;
import org.junit.jupiter.api.Test;

class ConanManifestPolicyTest {
  @Test
  void independentlyInheritsUnsetOverridesFromTheRuntimeSnapshot() {
    ConanManifestPolicy policy = new ConanManifestPolicy(50000, 16777216);
    RepositoryRuntime runtime = inheritingRuntime();
    assertEquals(new ConanManifestLimits(50000, 16777216), policy.forRepository(runtime));
    when(runtime.conanManifestMaxEntries()).thenReturn(7922);
    assertEquals(new ConanManifestLimits(7922, 16777216), policy.forRepository(runtime));
    when(runtime.conanManifestMaxBytes()).thenReturn(2000000);
    assertEquals(new ConanManifestLimits(7922, 2000000), policy.forRepository(runtime));
    when(runtime.conanManifestMaxEntries()).thenReturn(null);
    assertEquals(new ConanManifestLimits(50000, 2000000), policy.forRepository(runtime));
  }

  @Test
  void preservesIndependentlyNullableOverrides() {
    var overrides = new ConanOverrides(100, null);
    Map<String, Object> values = ConanManifestPolicy.attributes(overrides);
    assertEquals(Map.of("manifestMaxEntries", 100), values);
    assertEquals(overrides, ConanManifestPolicy.read(Map.of("conan", values)));
    assertEquals(new ConanOverrides(null, null), ConanManifestPolicy.read(Map.of()));
    assertEquals(Map.of(), ConanManifestPolicy.attributes(null));
  }

  @Test
  void rejectsInvalidServerDefaults() {
    assertThrows(IllegalArgumentException.class, () -> new ConanManifestPolicy(0, 100));
    assertThrows(IllegalArgumentException.class, () -> new ConanManifestPolicy(1, -1));
    assertThrows(IllegalArgumentException.class,
        () -> new ConanManifestPolicy(1, Integer.MAX_VALUE));
  }

  private static RepositoryRuntime inheritingRuntime() {
    RepositoryRuntime runtime = mock(RepositoryRuntime.class);
    when(runtime.conanManifestMaxEntries()).thenReturn(null);
    when(runtime.conanManifestMaxBytes()).thenReturn(null);
    return runtime;
  }
}
