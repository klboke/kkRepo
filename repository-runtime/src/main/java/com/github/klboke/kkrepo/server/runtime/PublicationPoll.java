package com.github.klboke.kkrepo.server.runtime;

import com.github.klboke.kkrepo.core.RepositoryFormat;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;

/**
 * One per fixed-delay worker. A catalog refresh restores normal polling at the next tick.
 * Even with a missed broadcast each replica periodically checks the durable queue directly.
 */
public final class PublicationPoll {
  /** An unknown catalog must allow polling. This check must not force a catalog refresh. */
  @FunctionalInterface
  public interface Catalog {
    boolean mayContain(RepositoryFormat format);
  }

  private final Catalog catalog;
  private final RepositoryFormat format;
  private long nextCheck = System.nanoTime();

  public PublicationPoll(Catalog catalog, RepositoryFormat format) {
    this.catalog = catalog;
    this.format = format;
  }

  public boolean due() {
    return due(System.nanoTime());
  }

  boolean due(long now) {
    if (catalog.mayContain(format)) return true;
    if (now - nextCheck < 0) return false;
    // Stagger idle checks across workers and replicas without changing the configured tick.
    nextCheck = now + TimeUnit.MILLISECONDS.toNanos(ThreadLocalRandom.current().nextLong(4_000, 5_001));
    return true;
  }
}
