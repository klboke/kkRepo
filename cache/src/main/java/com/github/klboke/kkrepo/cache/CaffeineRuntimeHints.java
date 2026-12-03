package com.github.klboke.kkrepo.cache;

import java.util.List;
import org.springframework.aot.hint.MemberCategory;
import org.springframework.aot.hint.RuntimeHints;
import org.springframework.aot.hint.RuntimeHintsRegistrar;

/**
 * Reflection metadata for the cache module's configuration-specific Caffeine implementations.
 * RefreshingSnapshotCache uses the size-bounded SSMS/PSMS configuration without expiration.
 * VersionedSnapshotCache uses the existing size-bounded (SSMS/PSMS) and write-expiring
 * (SSMSW/PSWMS) configurations. InvalidatableLoadingCache also uses SSMSW/PSWMS.
 * The hints test verifies the actual backing caches selected by these policies.
 */
public final class CaffeineRuntimeHints implements RuntimeHintsRegistrar {
  static final String CACHE_PACKAGE = "com.github.benmanes.caffeine.cache.";

  static final List<String> BOUNDED_CACHE_TYPES =
      List.of(
          CACHE_PACKAGE + "SSMS",
          CACHE_PACKAGE + "SSMSA",
          CACHE_PACKAGE + "SSMWA",
          CACHE_PACKAGE + "SSMSW",
          CACHE_PACKAGE + "SSLA");

  static final List<String> NODE_TYPES =
      List.of(
          CACHE_PACKAGE + "PSMS",
          CACHE_PACKAGE + "PSAMS",
          CACHE_PACKAGE + "PSWMS",
          CACHE_PACKAGE + "PSAMW",
          CACHE_PACKAGE + "PSA");

  @Override
  public void registerHints(RuntimeHints hints, ClassLoader classLoader) {
    BOUNDED_CACHE_TYPES.forEach(type -> registerDynamicType(hints, classLoader, type));
    NODE_TYPES.forEach(type -> registerDynamicType(hints, classLoader, type));
  }

  private static void registerDynamicType(
      RuntimeHints hints, ClassLoader classLoader, String type) {
    hints
        .reflection()
        .registerTypeIfPresent(
            classLoader,
            type,
            MemberCategory.ACCESS_DECLARED_FIELDS,
            MemberCategory.INVOKE_DECLARED_CONSTRUCTORS);
  }
}
