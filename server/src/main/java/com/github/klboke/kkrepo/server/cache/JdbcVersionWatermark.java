package com.github.klboke.kkrepo.server.cache;

import com.github.klboke.kkrepo.cache.LocalCache;
import com.github.klboke.kkrepo.cache.LocalCacheFactory;
import com.github.klboke.kkrepo.persistence.jdbc.api.CacheVersionDao;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.function.LongSupplier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@Service
public class JdbcVersionWatermark implements VersionWatermark {
  private final CacheVersionDao dao;
  private final LocalCache<String, VersionSlot> localVersions;

  public JdbcVersionWatermark(
      CacheVersionDao dao,
      @Value("${kkrepo.cache.version.local-ttl-seconds:2}") long localTtlSeconds) {
    this.dao = dao;
    this.localVersions = LocalCacheFactory.standard()
        .<String, VersionSlot>builder("jdbc-version-watermarks")
        .expireAfterWrite(Duration.ofSeconds(Math.max(1, localTtlSeconds)))
        .maximumSize(100_000)
        .build();
  }

  @Override
  public long bump(String name) {
    long version = dao.bump(name);
    if (TransactionSynchronizationManager.isSynchronizationActive()) {
      // Readers may use the last committed generation until this transaction completes.
      TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
        @Override
        public void afterCompletion(int status) {
          invalidate(name);
        }
      });
    } else {
      invalidate(name);
    }
    return version;
  }

  @Override
  public long current(String name) {
    return cached(name, () -> dao.current(name));
  }

  @Override
  public long currentAssetVersion(long repositoryId) {
    String repository = AssetMetadataVersions.repository(repositoryId);
    return cached(AssetMetadataVersions.aggregateCacheKey(repository),
        () -> dao.sum(AssetMetadataVersions.counters(repository)));
  }

  private long cached(String key, LongSupplier load) {
    if (TransactionSynchronizationManager.isActualTransactionActive()) return load.getAsLong();
    // A writer can detach this slot even while a reader is waiting for JDBC. A late load
    // can only publish into its original slot, never into the generation installed after commit.
    return localVersions.get(key, ignored -> new VersionSlot()).get(load);
  }

  private static final class VersionSlot {
    private volatile Long value;

    long get(LongSupplier load) {
      Long cached = value;
      if (cached != null) return cached;
      synchronized (this) {
        if (value == null) value = load.getAsLong();
        return value;
      }
    }
  }

  private void invalidate(String name) {
    localVersions.invalidate(name);
    String aggregate = AssetMetadataVersions.aggregateCacheKey(name);
    if (aggregate != null) localVersions.invalidate(aggregate);
  }

  @Override
  public long currentDurable(String name) {
    return dao.current(name);
  }

  @Override
  public Map<String, Long> currentVersions(List<String> names) {
    return dao.select(names);
  }
}
