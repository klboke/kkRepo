package com.github.klboke.kkrepo.server.winget;

import com.github.klboke.kkrepo.cache.LocalCache;
import com.github.klboke.kkrepo.cache.LocalCacheFactory;
import com.github.klboke.kkrepo.persistence.jdbc.api.ProxyFetchLeaseDao;
import com.github.klboke.kkrepo.protocol.winget.WingetProtocol.Failure;
import com.github.klboke.kkrepo.server.coordination.FencedLeaseManager;
import com.github.klboke.kkrepo.server.coordination.FencedLeaseManager.Lease;
import com.github.klboke.kkrepo.server.coordination.FencedLeaseManager.Row;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;
import org.springframework.stereotype.Component;

/** Coalesce cache fills. No database transaction spans a network fetch or retry delay. */
@Component
final class WingetFetch {
  private final ProxyFetchLeaseDao leases;
  private record Key(long repository, String fetch) {}
  private static final class Pending {
    final CountDownLatch done = new CountDownLatch(1);
    boolean uncacheable;
  }

  private final LocalCache<Key, Pending> pending = LocalCacheFactory.standard()
      .<Key, Pending>builder("winget-pending-fetches")
      .maximumSize(1024).expireAfterWrite(Duration.ofSeconds(30)).build();

  WingetFetch(ProxyFetchLeaseDao leases) {
    this.leases = leases;
  }

  <T> T fill(long repository, String key, Supplier<T> hit, Function<Lease, T> fetch) {
    return fill(repository, key, hit, fetch, ignored -> false, null);
  }

  <T> T fill(long repository, String key, Supplier<T> hit, Function<Lease, T> fetch,
      Predicate<T> uncacheable, Supplier<T> independent) {
    // One waiter per node polls the durable lease. Never share a response stream or an
    // uncacheable result. Eviction, failure or delay falls back to database arbitration.
    var id = new Key(repository, key);
    var attempt = new Pending();
    var active = pending.asMap().putIfAbsent(id, attempt);
    if (active != null) {
      boolean finished;
      try {
        finished = active.done.await(30, TimeUnit.SECONDS);
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        throw new Failure(503, "Interrupted WinGet cache fill");
      }
      var current = hit.get();
      if (current != null) return current;
      // A no-store response cannot satisfy waiters. Only share that decision with the
      // callers already waiting here, and let each read its own response without publishing.
      if (finished && active.uncacheable && independent != null) return independent.get();
      return coordinated(repository, key, hit, fetch);
    }
    try {
      T result = coordinated(repository, key, hit, fetch);
      attempt.uncacheable = uncacheable.test(result);
      return result;
    } finally {
      pending.asMap().remove(id, attempt);
      attempt.done.countDown();
    }
  }

  private <T> T coordinated(long repository, String key, Supplier<T> hit, Function<Lease, T> fetch) {
    var manager = new FencedLeaseManager(new Store(leases, repository), Duration.ofSeconds(30),
        Duration.ofMinutes(2), "winget-fetch-renewal", ignored -> new Failure(503, "Retry WinGet cache fill"));
    var result = new AtomicReference<T>();
    var acquired = manager.acquireUnlessCompleted(key, () -> {
      result.set(hit.get());
      return result.get() != null;
    });
    if (acquired.isEmpty()) return result.get();
    try (var lease = acquired.get()) {
      // Another replica may have committed between our last read and acquisition.
      var current = hit.get();
      return current != null ? current : fetch.apply(lease);
    }
  }

  private record Store(ProxyFetchLeaseDao dao, long repository) implements FencedLeaseManager.Store {
    public Optional<Row> tryAcquireLease(String key, String owner, Instant now, Instant expiresAt) {
      return dao.tryAcquireLease(repository, key, owner, expiresAt)
          .map(row -> new Row(key, owner, row.fencingToken(), row.expiresAt()));
    }

    public boolean renewLease(String key, String owner, long fencingToken, Instant now, Instant expiresAt) {
      return dao.renewLease(repository, key, owner, fencingToken, expiresAt);
    }

    public void releaseLease(String key, String owner, long fencingToken) {
      dao.releaseLease(repository, key, owner, fencingToken);
    }
  }
}
