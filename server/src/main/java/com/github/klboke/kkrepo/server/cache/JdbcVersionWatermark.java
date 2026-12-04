package com.github.klboke.kkrepo.server.cache;

import com.github.klboke.kkrepo.cache.InvalidatableLoadingCache;
import com.github.klboke.kkrepo.persistence.jdbc.api.CacheVersionDao;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@Service
public class JdbcVersionWatermark implements VersionWatermark {
  private final CacheVersionDao dao;
  private final InvalidatableLoadingCache<String, Long> localVersions;

  public JdbcVersionWatermark(
      CacheVersionDao dao,
      @Value("${kkrepo.cache.version.local-ttl-seconds:2}") long localTtlSeconds) {
    this.dao = dao;
    this.localVersions = new InvalidatableLoadingCache<>(
        "jdbc-version-watermarks", Duration.ofSeconds(Math.max(1, localTtlSeconds)), 100_000);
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

  private long cached(String key, Supplier<Long> load) {
    if (TransactionSynchronizationManager.isActualTransactionActive()) return load.get();
    return localVersions.get(key, load);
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
