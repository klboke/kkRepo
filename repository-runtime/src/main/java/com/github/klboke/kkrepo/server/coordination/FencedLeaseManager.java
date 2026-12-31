package com.github.klboke.kkrepo.server.coordination;

import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;
import java.util.function.Function;

/**
 * Renewable database lease shared by protocols with the same immediate-release lifecycle.
 * The database owns lease identity and fencing; the local thread only renews the durable lease.
 * Callers must still fence publication in their database transaction.
 */
public final class FencedLeaseManager {
  private final Store registry;
  private final Duration ttl;
  private final Duration wait;
  private final String renewalThreadName;
  private final Function<String, RuntimeException> busy;

  public FencedLeaseManager(Store registry, Duration ttl, Duration wait,
      String renewalThreadName, Function<String, RuntimeException> busy) {
    this.registry = registry;
    this.ttl = ttl;
    this.wait = wait;
    this.renewalThreadName = renewalThreadName;
    this.busy = busy;
  }

  public interface Store {
    Optional<Row> tryAcquireLease(String key, String owner, Instant now, Instant expiresAt);

    boolean renewLease(String key, String owner, long fencingToken, Instant now, Instant expiresAt);

    void releaseLease(String key, String owner, long fencingToken);
  }

  public record Row(String leaseKey, String owner, long fencingToken, Instant expiresAt) { }

  public Lease acquire(String key) {
    return acquireUnlessCompleted(key, () -> false).orElseThrow();
  }

  /** Waiters may observe the committed result instead of taking turns through the lease. */
  public Optional<Lease> acquireUnlessCompleted(String key, BooleanSupplier completed) {
    String owner = UUID.randomUUID().toString();
    long deadline = System.nanoTime() + wait.toNanos();
    long retryMillis = 20;
    do {
      Instant now = Instant.now();
      Instant expiresAt = now.plus(ttl);
      var acquired = registry.tryAcquireLease(key, owner, now, expiresAt);
      if (acquired.isPresent()) {
        Row row = acquired.orElseThrow();
        return Optional.of(new Lease(registry, row.leaseKey(), row.owner(), row.fencingToken(),
            expiresAt, ttl, renewalThreadName, busy));
      }
      if (Thread.currentThread().isInterrupted()) {
        Thread.currentThread().interrupt();
        throw busy.apply(key);
      }
      long jitter = ThreadLocalRandom.current().nextLong(Math.max(1, retryMillis / 4));
      LockSupport.parkNanos(Duration.ofMillis(retryMillis + jitter).toNanos());
      if (completed.getAsBoolean()) return Optional.empty();
      retryMillis = Math.min(250, retryMillis * 2);
    } while (System.nanoTime() < deadline);
    throw busy.apply(key);
  }

  /** Attempts once so scheduled workers never tie up a thread behind another replica. */
  public Optional<Lease> tryAcquire(String key) {
    String owner = UUID.randomUUID().toString();
    Instant now = Instant.now();
    Instant expiresAt = now.plus(ttl);
    return registry.tryAcquireLease(key, owner, now, expiresAt)
        .map(row -> new Lease(
            registry,
            row.leaseKey(),
            row.owner(),
            row.fencingToken(),
            row.expiresAt() == null ? expiresAt : row.expiresAt(),
            ttl, renewalThreadName, busy));
  }

  public static final class Lease implements AutoCloseable {
    private final Store registry;
    private final String key;
    private final String owner;
    private final long fencingToken;
    private final AtomicReference<Instant> expiresAt;
    private final AtomicBoolean closed = new AtomicBoolean();
    private final AtomicBoolean lost = new AtomicBoolean();
    private final Thread renewal;
    private final Duration ttl;
    private final Function<String, RuntimeException> busy;

    private Lease(
        Store registry,
        String key,
        String owner,
        long fencingToken,
        Instant expiresAt,
        Duration ttl,
        String renewalThreadName,
        Function<String, RuntimeException> busy) {
      this.registry = registry;
      this.key = key;
      this.owner = owner;
      this.fencingToken = fencingToken;
      this.expiresAt = new AtomicReference<>(expiresAt);
      this.ttl = ttl;
      this.busy = busy;
      this.renewal = Thread.ofVirtual().name(renewalThreadName).start(this::renew);
    }

    public String owner() {
      return owner;
    }

    public long fencingToken() {
      return fencingToken;
    }

    public void assertHeld() {
      if (closed.get() || lost.get() || !Instant.now().isBefore(expiresAt.get())) {
        throw busy.apply(key);
      }
      Instant now = Instant.now();
      Instant next = now.plus(ttl);
      if (!registry.renewLease(key, owner, fencingToken, now, next)) {
        lost.set(true);
        throw busy.apply(key);
      }
      expiresAt.set(next);
    }

    private void renew() {
      while (!closed.get() && !lost.get()) {
        LockSupport.parkNanos(ttl.toNanos() / 3);
        if (closed.get() || lost.get()) return;
        Instant now = Instant.now();
        Instant next = now.plus(ttl);
        try {
          if (registry.renewLease(key, owner, fencingToken, now, next)) expiresAt.set(next);
          else lost.set(true);
        } catch (RuntimeException ignored) {
          if (!Instant.now().isBefore(expiresAt.get())) lost.set(true);
        }
      }
    }

    @Override
    public void close() {
      if (closed.compareAndSet(false, true)) {
        renewal.interrupt();
        registry.releaseLease(key, owner, fencingToken);
      }
    }
  }
}
