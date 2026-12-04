package com.github.klboke.kkrepo.cache;

import java.time.Duration;
import java.util.Objects;
import java.util.function.Supplier;

/**
 * Node-local read-through cache for values rebuilt from a durable source. Concurrent reads share a
 * load. Invalidation detaches its slot immediately, even when a slow loader is still running.
 * Readers already using the old slot may receive its result. Later readers use a new slot.
 */
public final class InvalidatableLoadingCache<K, V> {
  private final LocalCache<K, Slot<V>> slots;

  public InvalidatableLoadingCache(String name, Duration ttl, long maximumSize) {
    slots = LocalCacheFactory.standard().<K, Slot<V>>builder(name)
        .expireAfterWrite(ttl).maximumSize(maximumSize).build();
  }

  public V get(K key, Supplier<? extends V> loader) {
    // The cache's per-key computation only allocates the slot. I/O belongs outside that lock.
    return slots.get(key, ignored -> new Slot<>()).get(loader);
  }

  public void invalidate(K key) {
    slots.invalidate(key);
  }

  private static final class Slot<V> {
    private volatile V value;

    V get(Supplier<? extends V> loader) {
      V cached = value;
      if (cached != null) return cached;
      synchronized (this) {
        if (value == null) value = Objects.requireNonNull(loader.get(), "loader returned null");
        return value;
      }
    }
  }
}
