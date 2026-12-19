package com.github.klboke.kkrepo.cache;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.Expiry;
import com.github.benmanes.caffeine.cache.RemovalCause;
import java.lang.reflect.Field;
import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentMap;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.springframework.aot.hint.MemberCategory;
import org.springframework.aot.hint.RuntimeHints;
import org.springframework.aot.hint.TypeReference;
import org.springframework.aot.hint.predicate.RuntimeHintsPredicates;

class CaffeineRuntimeHintsTest {

  @Test
  void registersImplementationsSelectedByKkRepoCacheConfigurations() throws Exception {
    VersionedSnapshotCache<Object, Object> snapshots = new VersionedSnapshotCache<>(
        "native-snapshots", Duration.ofMinutes(1), 100_000,
        new VersionedSnapshotCache.Versions<>() {
          @Override public long current(Object key) { return 0; }
          @Override public long bump(Object key) { return 1; }
        }, key -> Optional.empty(), value -> value, (key, error) -> {});
    List<ConcurrentMap<Object, Object>> cacheMaps =
        List.of(
            backingMap(new InvalidatableLoadingCache<>("native-loading", Duration.ofSeconds(2), 100_000), "slots"),
            backingMap(new RefreshingSnapshotCache<>("native-refreshing-snapshot", Object::new), "snapshots"),
            backingMap(snapshots, "snapshots"),
            backingMap(snapshots, "observedVersions"),
            Caffeine.newBuilder()
                .maximumSize(100_000)
                .build()
                .asMap(),
            Caffeine.newBuilder()
                .maximumSize(10)
                .expireAfter(
                    Expiry.creating((Object key, Object value) -> Duration.ofMinutes(1)))
                .build()
                .asMap(),
            Caffeine.newBuilder()
                .maximumWeight(10)
                .weigher((Object key, Object value) -> 1)
                .expireAfterAccess(Duration.ofMinutes(1))
                .build()
                .asMap(),
            Caffeine.newBuilder()
                .maximumSize(10)
                .expireAfterWrite(Duration.ofMinutes(1))
                .build()
                .asMap(),
            Caffeine.newBuilder()
                .expireAfterAccess(Duration.ofMinutes(1))
                .removalListener((Object key, Object value, RemovalCause cause) -> {})
                .build()
                .asMap(),
            LocalCacheFactory.standard()
                .<Object, Object>builder("native-hints-maximum-size-expire-after-access")
                .maximumSize(100_000)
                .expireAfterAccess(Duration.ofMinutes(1))
                .build()
                .asMap());
    Set<String> selectedTypes =
        cacheMaps.stream().map(map -> map.getClass().getName()).collect(Collectors.toSet());
    Set<String> selectedNodeTypes = new HashSet<>();
    for (ConcurrentMap<Object, Object> map : cacheMaps) {
      selectedNodeTypes.add(nodeFactoryType(map));
    }

    assertEquals(Set.copyOf(CaffeineRuntimeHints.BOUNDED_CACHE_TYPES), selectedTypes);
    assertEquals(Set.copyOf(CaffeineRuntimeHints.NODE_TYPES), selectedNodeTypes);

    RuntimeHints hints = new RuntimeHints();
    new CaffeineRuntimeHints().registerHints(hints, getClass().getClassLoader());
    Set<String> dynamicTypes = new HashSet<>(selectedTypes);
    dynamicTypes.addAll(selectedNodeTypes);
    for (String typeName : dynamicTypes) {
      assertTrue(
          RuntimeHintsPredicates.reflection()
              .onType(TypeReference.of(typeName))
              .withMemberCategory(MemberCategory.ACCESS_DECLARED_FIELDS)
              .test(hints),
          () -> "Missing native field hints for Caffeine cache " + typeName);
      assertTrue(
          RuntimeHintsPredicates.reflection()
              .onType(TypeReference.of(typeName))
              .withMemberCategory(MemberCategory.INVOKE_DECLARED_CONSTRUCTORS)
              .test(hints),
          () -> "Missing native constructor hints for Caffeine cache " + typeName);
    }
  }

  @SuppressWarnings("unchecked")
  private static ConcurrentMap<Object, Object> backingMap(Object cache, String fieldName)
      throws Exception {
    Field field = cache.getClass().getDeclaredField(fieldName);
    field.setAccessible(true);
    return ((LocalCache<Object, Object>) field.get(cache)).asMap();
  }

  private static String nodeFactoryType(ConcurrentMap<?, ?> map) throws Exception {
    Class<?> type = map.getClass();
    while (type != null) {
      try {
        Field field = type.getDeclaredField("nodeFactory");
        field.setAccessible(true);
        return field.get(map).getClass().getName();
      } catch (NoSuchFieldException ignored) {
        type = type.getSuperclass();
      }
    }
    throw new IllegalStateException("Caffeine nodeFactory field was not found");
  }
}
