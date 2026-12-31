package com.github.klboke.kkrepo.server.runtime.proxy;

import com.github.klboke.kkrepo.cache.SharedCache;
import com.github.klboke.kkrepo.server.runtime.RepositoryContentToken;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import com.github.klboke.kkrepo.server.runtime.metrics.KkRepoMetrics;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/**
 * Per-path proxy misses. Each node can refill its own cache after eviction or restart.
 *
 * <p>The cache is scoped to a concrete proxy repository and path. Group repositories still probe
 * members in order; only a proxy member that has already seen a miss for the same path can
 * short-circuit the remote call.
 */
@Service
public class ProxyNegativeCache {
  private static final String NAMESPACE = "proxy-negative-cache";
  private static final String NOT_FOUND = "404";
  private static final String HEAD_REFUSED = "403-HEAD";
  private static final Duration REFUSAL_TTL = Duration.ofSeconds(30);
  private static final Duration MAX_RETRY_AFTER = Duration.ofMinutes(30);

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
    return isNotFoundCached(runtime, path, false);
  }

  public boolean isNotFoundCached(RepositoryRuntime runtime, String path, boolean headOnly) {
    if (!enabled || !runtime.isProxy() || ttlMinutes(runtime) <= 0) {
      return false;
    }
    // An empty lookup on a local read needs no token. Peers observe invalidation
    // within the bounded repository-token TTL, independently of the negative TTL.
    boolean cached = cache.getString(NAMESPACE, key(runtime, path))
        .filter(value -> {
          String token = currentToken(runtime);
          return value.equals(NOT_FOUND + ":" + token) || (headOnly && value.equals(HEAD_REFUSED + ":" + token));
        }).isPresent();
    record(runtime, cached ? "negative_hit" : "negative_miss");
    return cached;
  }

  /** Call immediately before remote I/O. A delayed miss must retain the generation it started in. */
  public String captureToken(RepositoryRuntime runtime) {
    return enabled && runtime.isProxy() && ttlMinutes(runtime) > 0 ? currentToken(runtime) : null;
  }

  public void rememberNotFound(RepositoryRuntime runtime, String path, String tokenBeforeFetch) {
    remember(runtime, path, tokenBeforeFetch, NOT_FOUND, Duration.ofMinutes(ttlMinutes(runtime)));
  }

  /** A denied HEAD need not imply that GET is denied. Refusals never change repository health. */
  /** Cap a confirmed miss by both the repository policy and the HTTP response freshness. */
  public void rememberNotFound(RepositoryRuntime runtime, String path, String tokenBeforeFetch, Duration upperBound) {
    Duration policy = Duration.ofMinutes(effectiveTtlMinutes(runtime));
    if (upperBound.isPositive() && policy.isPositive()) {
      remember(runtime, path, tokenBeforeFetch, NOT_FOUND, policy.compareTo(upperBound) < 0 ? policy : upperBound);
    }
  }

  public void rememberRefused(RepositoryRuntime runtime, String path, String tokenBeforeFetch,
      boolean headOnly, String retryAfter, Instant now) {
    Duration delay = refusalDelay(retryAfter, now);
    if (delay.isPositive()) {
      remember(runtime, path, tokenBeforeFetch, headOnly ? HEAD_REFUSED : NOT_FOUND, delay);
    }
  }

  private static Duration refusalDelay(String retryAfter, Instant now) {
    if (retryAfter == null || retryAfter.isBlank()) {
      return REFUSAL_TTL;
    }
    String value = retryAfter.trim();
    try {
      Duration delay = value.chars().allMatch(c -> c >= '0' && c <= '9')
          ? Duration.ofSeconds(Long.parseLong(value))
          : Duration.between(now, Instant.from(DateTimeFormatter.RFC_1123_DATE_TIME.parse(value)));
      return delay.compareTo(MAX_RETRY_AFTER) > 0 ? MAX_RETRY_AFTER : delay;
    } catch (NumberFormatException | DateTimeParseException invalid) {
      return REFUSAL_TTL;
    }
  }

  private void remember(RepositoryRuntime runtime, String path, String tokenBeforeFetch,
      String kind, Duration duration) {
    if (tokenBeforeFetch == null || !enabled || !runtime.isProxy() || ttlMinutes(runtime) <= 0) {
      return;
    }
    cache.putString(NAMESPACE, key(runtime, path), kind + ":" + tokenBeforeFetch, duration);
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

  /** Shared policy for formats that persist confirmed misses with their metadata. */
  public long effectiveTtlMinutes(RepositoryRuntime runtime) {
    return enabled ? Math.max(0, ttlMinutes(runtime)) : 0;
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
