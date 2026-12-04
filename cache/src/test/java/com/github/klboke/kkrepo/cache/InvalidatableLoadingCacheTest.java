package com.github.klboke.kkrepo.cache;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import java.time.Duration;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class InvalidatableLoadingCacheTest {
  private final InvalidatableLoadingCache<String, String> cache =
      new InvalidatableLoadingCache<>("test", Duration.ofMinutes(1), 10);

  @Test
  void invalidationLetsNewReadersLoadWhileAnEarlierReadIsStillRunning() throws Exception {
    var loading = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    try (var workers = Executors.newFixedThreadPool(2)) {
      var old = workers.submit(() -> cache.get("key", () -> {
        loading.countDown();
        try {
          assertTrue(release.await(10, TimeUnit.SECONDS));
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
          throw new AssertionError(e);
        }
        return "old";
      }));
      try {
        assertTrue(loading.await(5, TimeUnit.SECONDS));
        var fresh = workers.submit(() -> {
          cache.invalidate("key");
          return cache.get("key", () -> "new");
        });
        assertEquals("new", fresh.get(5, TimeUnit.SECONDS));
      } finally {
        release.countDown();
      }
      assertEquals("old", old.get(5, TimeUnit.SECONDS));
      assertEquals("new", cache.get("key", () -> fail("unexpected reload")));
    }
  }

  @Test
  void concurrentReadersShareTheSameLoad() throws Exception {
    var readers = new CountDownLatch(2);
    var loads = new AtomicInteger();
    Callable<String> read = () -> {
      readers.countDown();
      assertTrue(readers.await(5, TimeUnit.SECONDS));
      return cache.get("key", () -> "load-" + loads.incrementAndGet());
    };
    try (var workers = Executors.newFixedThreadPool(2)) {
      var first = workers.submit(read);
      var second = workers.submit(read);
      assertEquals("load-1", first.get(5, TimeUnit.SECONDS));
      assertEquals("load-1", second.get(5, TimeUnit.SECONDS));
      assertEquals(1, loads.get());
    }
  }

  @Test
  void failedLoadCanBeRetried() {
    assertThrows(IllegalStateException.class, () -> cache.get("key", () -> {
      throw new IllegalStateException("source unavailable");
    }));
    assertEquals("ready", cache.get("key", () -> "ready"));
  }
}
