package com.github.klboke.kkrepo.server.runtime.proxy;

import com.github.klboke.kkrepo.cache.SharedCache;
import com.github.klboke.kkrepo.server.runtime.RepositoryContentToken;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import com.github.klboke.kkrepo.server.runtime.metrics.KkRepoMetrics;
import java.time.Duration;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/**
 * Shared proxy-path 404 cache, matching Nexus' NegativeCacheHandler shape.
 *
 * <p>The cache is scoped to a concrete proxy repository and path. Group repositories still probe
 * members in order; only a proxy member that has already seen a 404 for the same path can
 * short-circuit the remote call.
 */
@Service
public class ProxyNegativeCache {
  private static final String NAMESPACE = "proxy-negative-cache";
  private static final String NOT_FOUND = "404";

  private final SharedCache cache;
  private final KkRepoMetrics metrics;
  private final boolean enabled;
  private final Duration ttl;
  private final RepositoryContentToken tokens;

  public ProxyNegativeCache(SharedCache cache, boolean enabled, long ttlMinutes) {
    this(cache, enabled, ttlMinutes, null);
  }

  public ProxyNegativeCache(SharedCache cache, boolean enabled, long ttlMinutes, KkRepoMetrics metrics) {
    this(cache, enabled, ttlMinutes, metrics, null);
  }

  @Autowired
  public ProxyNegativeCache(
      SharedCache cache,
      @Value("${kkrepo.proxy.negative-cache.enabled:${kkrepo.maven.proxy-negative-cache.enabled:true}}")
      boolean enabled,
      @Value("${kkrepo.proxy.negative-cache.ttl-minutes:${kkrepo.maven.proxy-negative-cache.ttl-minutes:5}}")
      long ttlMinutes,
      KkRepoMetrics metrics,
      RepositoryContentToken tokens) {
    this.tokens = tokens;
    this.cache = cache;
    this.metrics = metrics;
    this.enabled = enabled;
    this.ttl = Duration.ofMinutes(Math.max(0, ttlMinutes));
  }

  public boolean isNotFoundCached(RepositoryRuntime runtime, String path) {
    if (!enabled || !runtime.isProxy() || ttlMinutes(runtime) <= 0) {
      return false;
    }
    // An empty lookup on a local read needs no token. Peers observe invalidation
    // within the bounded repository-token TTL, independently of the negative TTL.
    boolean cached = cache.getString(NAMESPACE, key(runtime, path))
        .filter(value -> value.equals(NOT_FOUND + ":" + currentToken(runtime))).isPresent();
    record(runtime, cached ? "negative_hit" : "negative_miss");
    return cached;
  }

  /** Call immediately before remote I/O. A delayed 404 must retain the generation it started in. */
  public String captureToken(RepositoryRuntime runtime) {
    return enabled && runtime.isProxy() && ttlMinutes(runtime) > 0 ? currentToken(runtime) : null;
  }

  public void rememberNotFound(RepositoryRuntime runtime, String path, String tokenBeforeFetch) {
    if (tokenBeforeFetch == null || !enabled || !runtime.isProxy() || ttlMinutes(runtime) <= 0) {
      return;
    }
    cache.putString(NAMESPACE, key(runtime, path), NOT_FOUND + ":" + tokenBeforeFetch,
        Duration.ofMinutes(ttlMinutes(runtime)));
    record(runtime, "negative_store");
  }

  public void invalidate(RepositoryRuntime runtime, String path) {
    if (!runtime.isProxy()) {
      return;
    }
    cache.evict(NAMESPACE, key(runtime, path));
    record(runtime, "negative_invalidate");
  }

  public void invalidateRepository(long repositoryId) {
    cache.evictByPrefix(NAMESPACE, repositoryId + ":");
  }

  private String currentToken(RepositoryRuntime runtime) {
    return tokens == null ? "0" : tokens.currentContentToken(runtime.id());
  }

  private long ttlMinutes(RepositoryRuntime runtime) {
    return runtime.negativeCacheMinutes() == null ? ttl.toMinutes() : runtime.negativeCacheMinutes();
  }

  private static String key(RepositoryRuntime runtime, String path) {
    var proxy = runtime.outboundProxy();
    String policy = runtime.negativeCacheMinutes() == null ? "" : "ttl:" + runtime.negativeCacheMinutes() + ":";
    return runtime.id() + ":" + policy + (proxy == null || proxy.systemRevision() == null
        ? "" : "system:" + proxy.systemRevision() + ":") + path;
  }

  private void record(RepositoryRuntime runtime, String result) {
    if (metrics != null) {
      metrics.recordProxyCacheEvent(runtime, result);
    }
  }
}
