package com.github.klboke.kkrepo.server.cache;

import com.github.klboke.kkrepo.cache.LocalCache;
import com.github.klboke.kkrepo.cache.LocalCacheFactory;
import com.github.klboke.kkrepo.server.runtime.RepositoryContentToken;
import java.time.Duration;
import java.time.Instant;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@Service
public class NexusLikeCacheController implements RepositoryContentToken {
  private static final Logger log = LoggerFactory.getLogger(NexusLikeCacheController.class);
  private static final String TOKEN_VERSION_PREFIX = "repo:";
  private static final String DEFAULT_TOKEN = "0";

  private final VersionWatermark watermark;
  private final LocalCache<String, String> localTokens;
  private final RepositoryCacheScope scope;

  public NexusLikeCacheController(VersionWatermark watermark, long localTokenTtlSeconds) {
    this(watermark, localTokenTtlSeconds, (repositoryId, token) -> token);
  }

  @Autowired
  public NexusLikeCacheController(
      VersionWatermark watermark,
      @Value("${kkrepo.cache.repository-token.local-ttl-seconds:2}") long localTokenTtlSeconds,
      RepositoryCacheScope scope) {
    this.scope = scope;
    this.watermark = watermark;
    this.localTokens = LocalCacheFactory.standard()
        .<String, String>builder("nexus-like-repository-tokens")
        .expireAfterWrite(Duration.ofSeconds(Math.max(1, localTokenTtlSeconds)))
        .maximumSize(100_000)
        .build();
  }

  public NexusLikeCacheInfo current(long repositoryId, NexusCacheType type) {
    return current(repositoryId, type, Instant.now());
  }

  public NexusLikeCacheInfo current(long repositoryId, NexusCacheType type, Instant now) {
    return new NexusLikeCacheInfo(now, currentToken(repositoryId, type), type);
  }

  public boolean isStale(
      long repositoryId,
      NexusCacheType type,
      NexusLikeCacheInfo cacheInfo,
      int maxAgeMinutes,
      Instant now) {
    return isStale(
        repositoryId, type, cacheInfo, maxAgeMinutes, now, false);
  }

  /**
   * Checks freshness against the durable cache token instead of the node-local hot cache.
   *
   * <p>Persistence failures are propagated so correctness-critical cache reads can fail closed.
   */
  public boolean isDurablyStale(
      long repositoryId,
      NexusCacheType type,
      NexusLikeCacheInfo cacheInfo,
      int maxAgeMinutes,
      Instant now) {
    return isStale(
        repositoryId, type, cacheInfo, maxAgeMinutes, now, true);
  }

  private boolean isStale(
      long repositoryId,
      NexusCacheType type,
      NexusLikeCacheInfo cacheInfo,
      int maxAgeMinutes,
      Instant now,
      boolean durable) {
    if (cacheInfo == null || cacheInfo.lastVerified() == null) {
      return true;
    }
    if (cacheInfo.invalidated()) {
      return true;
    }
    String currentToken = durable
        ? currentDurableToken(repositoryId, type)
        : currentToken(repositoryId, type);
    if (currentToken != null && !currentToken.equals(cacheInfo.cacheToken())) {
      return true;
    }
    if (maxAgeMinutes < 0) {
      return false;
    }
    return !cacheInfo.lastVerified().plusSeconds(maxAgeMinutes * 60L).isAfter(now);
  }

  @Override
  public String currentContentToken(long repositoryId) {
    return currentToken(repositoryId, NexusCacheType.CONTENT);
  }

  public String currentToken(long repositoryId, NexusCacheType type) {
    return scope.cacheToken(
        repositoryId, unscopedCurrentToken(repositoryId, type));
  }

  private String unscopedCurrentToken(long repositoryId, NexusCacheType type) {
    String key = tokenKey(repositoryId, type);
    try {
      if (TransactionSynchronizationManager.isActualTransactionActive()) return loadToken(key);
      return localTokens.get(key, ignored -> loadToken(key));
    } catch (RuntimeException e) {
      log.warn("Failed loading repository cache token {}", key, e);
      return DEFAULT_TOKEN;
    }
  }

  /**
   * Reads the durable cache token without consulting the node-local hot cache.
   *
   * <p>Callers that fence publication against concurrent invalidation must use this method both
   * before doing work and immediately before publishing the result. Unlike {@link
   * #currentToken(long, NexusCacheType)}, persistence failures are propagated so those callers can
   * fail closed instead of publishing under a synthetic token.
   */
  public String currentDurableToken(long repositoryId, NexusCacheType type) {
    return scope.cacheToken(
        repositoryId, loadDurableToken(tokenKey(repositoryId, type)));
  }

  public void invalidate(long repositoryId, NexusCacheType type) {
    try {
      invalidateOrThrow(repositoryId, type);
    } catch (RuntimeException e) {
      log.warn("Failed invalidating repository cache token {}", tokenKey(repositoryId, type), e);
    }
  }

  /** Advances a cache token and propagates persistence failures to correctness-critical callers. */
  public void invalidateOrThrow(long repositoryId, NexusCacheType type) {
    invalidateTokenKeyOrThrow(tokenKey(repositoryId, type));
  }

  public void invalidateAll(long repositoryId) {
    invalidate(repositoryId, NexusCacheType.CONTENT);
    invalidate(repositoryId, NexusCacheType.METADATA);
  }

  /** Make invalidation visible at commit; the durable bump participates in the current write. */
  public void invalidateAfterCommit(long repositoryId, NexusCacheType type) {
    deferInvalidation(tokenKey(repositoryId, type));
  }

  public void invalidateAllAfterCommit(long repositoryId) {
    invalidateAfterCommit(repositoryId, NexusCacheType.CONTENT);
    invalidateAfterCommit(repositoryId, NexusCacheType.METADATA);
  }

  private String loadToken(String key) {
    return Long.toString(watermark.current(versionName(key)));
  }

  private String loadDurableToken(String key) {
    return Long.toString(watermark.currentDurable(versionName(key)));
  }

  private void deferInvalidation(String key) {
    CacheInvalidation.watermarkBeforeCommit(versionName(key), () -> invalidateTokenKeyOrThrow(key));
  }

  private void invalidateTokenKeyOrThrow(String key) {
    try {
      watermark.bump(versionName(key));
      CacheInvalidation.afterCommit(new TokenEviction(key), () -> localTokens.invalidate(key));
    } finally {
      localTokens.invalidate(key);
    }
  }

  private record TokenEviction(String key) {}

  private static String tokenKey(long repositoryId, NexusCacheType type) {
    if (type == null) {
      throw new IllegalArgumentException("Cache type is required");
    }
    return repositoryId + ":" + type.name();
  }

  private static String versionName(String key) {
    return TOKEN_VERSION_PREFIX + key;
  }
}
