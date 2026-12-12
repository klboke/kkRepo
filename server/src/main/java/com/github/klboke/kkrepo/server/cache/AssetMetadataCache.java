package com.github.klboke.kkrepo.server.cache;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.github.klboke.kkrepo.cache.LocalCache;
import com.github.klboke.kkrepo.cache.LocalCacheFactory;
import com.github.klboke.kkrepo.cache.SharedCache;
import com.github.klboke.kkrepo.persistence.jdbc.api.AssetDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.AssetBlobRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.AssetRecord;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;
import org.springframework.beans.factory.annotation.Autowired;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Node-local TTL cache for {@code asset + asset_blob} hot reads on the download path.
 *
 * <p>A {@link AssetDao#findAssetByPath} + {@link AssetDao#findBlobById} pair fires on every GET /
 * HEAD in every format. Both are point queries on indexed columns, but at high QPS they dominate
 * MySQL load. This cache stores a {@link CachedAssetMetadata} snapshot under a per-repository,
 * per-storage-path key so a single cache lookup replaces both. The entry is a recoverable
 * performance cache. Each key contains the durable bulk generation and the path stripe generation.
 * The writer invalidates its generation snapshot at transaction completion. Other replicas refresh
 * it on the watermark TTL. Old keys expire within the bounded data caches, so a late loader cannot
 * repopulate a new generation with an older value.
 *
 * <p>Negative hits (path that doesn't exist) are cached with a much shorter TTL to absorb
 * tight-loop misses (e.g. clients probing siblings) without inviting long-lived staleness.
 *
 * <p>Writers MUST call {@link #evictAfterCommit} for every {@code (repoId, path)} they touch so
 * the editing replica drops stale hot data once the transaction commits.
 */
@Service
public class AssetMetadataCache {
  private static final Logger log = LoggerFactory.getLogger(AssetMetadataCache.class);
  private static final String NAMESPACE = "asset-metadata";
  private static final String MISSING_MARKER = "\"__missing__\"";

  private final SharedCache sharedCache;
  private final ObjectMapper objectMapper;
  private final VersionWatermark watermark;
  private final LocalCache<String, CachedAssetMetadata> localSnapshots;
  private final LocalCache<String, Boolean> localMissing;
  private final boolean enabled;
  private final Duration positiveTtl;
  private final Duration missingTtl;

  @Autowired
  public AssetMetadataCache(
      SharedCache sharedCache,
      ObjectMapper objectMapper,
      VersionWatermark watermark,
      @Value("${kkrepo.cache.asset-metadata.enabled:true}") boolean enabled,
      @Value("${kkrepo.cache.asset-metadata.ttl-seconds:60}") long ttlSeconds,
      @Value("${kkrepo.cache.asset-metadata.missing-ttl-seconds:5}") long missingTtlSeconds) {
    this.sharedCache = sharedCache;
    this.objectMapper = objectMapper;
    this.watermark = watermark;
    this.enabled = enabled;
    this.positiveTtl = ttlSeconds <= 0 ? Duration.ZERO : Duration.ofSeconds(ttlSeconds);
    this.missingTtl = missingTtlSeconds <= 0 ? Duration.ZERO : Duration.ofSeconds(missingTtlSeconds);
    this.localSnapshots = LocalCacheFactory.standard()
        .<String, CachedAssetMetadata>builder("asset-metadata-snapshots")
        .expireAfterWrite(Duration.ofSeconds(Math.max(1, ttlSeconds)))
        .maximumSize(100_000)
        .build();
    this.localMissing = LocalCacheFactory.standard()
        .<String, Boolean>builder("asset-metadata-missing")
        .expireAfterWrite(Duration.ofSeconds(Math.max(1, missingTtlSeconds)))
        .maximumSize(100_000)
        .build();
  }

  public AssetMetadataCache(
      SharedCache sharedCache,
      boolean enabled,
      long ttlSeconds,
      long missingTtlSeconds) {
    this(sharedCache, new ObjectMapper().registerModule(new JavaTimeModule()), null,
        enabled, ttlSeconds, missingTtlSeconds);
  }

  AssetMetadataCache(
      SharedCache sharedCache,
      VersionWatermark watermark,
      boolean enabled,
      long ttlSeconds,
      long missingTtlSeconds) {
    this(sharedCache, new ObjectMapper().registerModule(new JavaTimeModule()), watermark,
        enabled, ttlSeconds, missingTtlSeconds);
  }

  /**
   * Read-through. Returns the cached snapshot if present, else invokes {@code loader} and stashes
   * the result (positive or negative) before returning. {@link Optional#empty()} means the asset
   * truly does not exist or has no blob.
   */
  public Optional<CachedAssetMetadata> find(
      long repositoryId,
      String storagePath,
      Supplier<Optional<Loaded>> loader) {
    String key = readKey(repositoryId, storagePath);
    if (key == null) {
      return loader.get().map(loaded -> CachedAssetMetadata.of(loaded.asset(), loaded.blob()));
    }
    if (!positiveTtl.isZero()) {
      CachedAssetMetadata local = localSnapshots.getIfPresent(key);
      if (local != null) return Optional.of(local);
    }
    if (!missingTtl.isZero() && localMissing.getIfPresent(key) != null) {
      return Optional.empty();
    }
    try {
      Optional<String> raw = sharedCache.getString(NAMESPACE, key);
      if (raw.isPresent()) {
        if (MISSING_MARKER.equals(raw.get())) {
          if (!missingTtl.isZero()) localMissing.put(key, Boolean.TRUE);
          return Optional.empty();
        }
        // ttl-seconds<=0 disables positive caching — ignore stale entries left by a prior
        // deployment or a sibling pod that still writes them, and force a fresh DB read.
        if (!positiveTtl.isZero()) {
          Optional<CachedAssetMetadata> cached = readSnapshot(key, raw.get());
          if (cached.isPresent()) {
            localSnapshots.put(key, cached.get());
            return cached;
          }
        }
      }
    } catch (RuntimeException e) {
      log.warn("Failed reading asset metadata cache for repo {} path {}, falling back to MySQL",
          repositoryId, storagePath, e);
      return loader.get().map(loaded -> CachedAssetMetadata.of(loaded.asset(), loaded.blob()));
    }

    Optional<Loaded> loaded = loader.get();
    if (loaded.isEmpty()) {
      writeMissing(key);
      return Optional.empty();
    }
    CachedAssetMetadata snapshot = CachedAssetMetadata.of(loaded.get().asset(), loaded.get().blob());
    writeSnapshot(key, snapshot);
    return Optional.of(snapshot);
  }

  /**
   * Refresh the cached {@code lastUpdatedAt} without re-reading the database. Used by proxy
   * services after a 304 keepalive so other replicas observe the freshness bump.
   */
  public void touchVerified(long repositoryId, String storagePath, java.time.Instant verifiedAt) {
    touchVerified(repositoryId, storagePath, verifiedAt, null);
  }

  public void touchVerified(
      long repositoryId,
      String storagePath,
      java.time.Instant verifiedAt,
      Map<String, Object> attributes) {
    if (!enabled || verifiedAt == null || positiveTtl.isZero()) {
      return;
    }
    String key = readKey(repositoryId, storagePath);
    if (key == null) return;
    try {
      CachedAssetMetadata local = localSnapshots.getIfPresent(key);
      Optional<CachedAssetMetadata> existing = local == null
          ? sharedCache.getJson(NAMESPACE, key, CachedAssetMetadata.class)
          : Optional.of(local);
      existing.ifPresent(snapshot -> writeSnapshot(key, attributes == null
          ? snapshot.withLastUpdatedAt(verifiedAt)
          : snapshot.withLastUpdatedAtAndAttributes(verifiedAt, attributes)));
    } catch (RuntimeException e) {
      log.warn("Failed refreshing asset metadata cache for repo {} path {}",
          repositoryId, storagePath, e);
    }
  }

  /** Evict immediately. Prefer {@link #evictAfterCommit} from inside a transaction. */
  public void evict(long repositoryId, String storagePath) {
    if (watermark == null) {
      evictEntry(repositoryId, storagePath);
    } else {
      invalidateVersion(repositoryId, writeCounter(repositoryId, storagePath));
    }
  }

  /**
   * Evicts one read-through entry without advancing the repository watermark.
   *
   * <p>This is only safe when a conditional database correction did not modify any row and the
   * caller must discard its own stale snapshot before re-reading. Durable writes must use {@link
   * #evict} or {@link #evictAfterCommit} so sibling replicas are invalidated as well.
   */
  public void evictEntry(long repositoryId, String storagePath) {
    if (!enabled) {
      return;
    }
    evictLocal(repositoryId, storagePath);
  }

  private void evictLocal(long repositoryId, String storagePath) {
    String key = currentKey(repositoryId, storagePath);
    if (key == null) {
      evictRepositoryLocal(repositoryId);
      return;
    }
    localSnapshots.invalidate(key);
    localMissing.invalidate(key);
    try {
      sharedCache.evict(NAMESPACE, key);
    } catch (RuntimeException e) {
      log.warn("Failed evicting asset metadata cache for repo {} path {}",
          repositoryId, storagePath, e);
    }
  }

  /**
   * Commit the durable repository generation with the asset write, then evict local entries.
   * Repeated writes to one counter in a transaction share one bump, performed after cascading
   * group mutations. A failed bump aborts the write so its owner can retry safely.
   */
  public void evictAfterCommit(long repositoryId, String storagePath) {
    if (storagePath == null) return;
    if (watermark != null) {
      String counter = writeCounter(repositoryId, storagePath);
      // Changing the generation retires the previous key. No post-commit SQL or prefix scan.
      CacheInvalidation.watermarkBeforeCommit(counter, () -> watermark.bump(counter));
    } else if (enabled) {
      CacheInvalidation.afterCommit(new EvictionKey(repositoryId, storagePath),
          () -> evictLocal(repositoryId, storagePath));
    }
  }

  private record EvictionKey(long repositoryId, String storagePath) {}

  /** Bulk-evict every entry under a repository. Use on repository delete / format wipe. */
  public void evictRepository(long repositoryId) {
    invalidateVersion(repositoryId, AssetMetadataVersions.repository(repositoryId));
    if (enabled) {
      evictRepositoryLocal(repositoryId);
    }
  }

  /**
   * Returns the durable generation advanced by every asset write or delete in this repository.
   *
   * <p>The generation remains available when metadata read-through caching is disabled. Protocol
   * caches use it to fence snapshots created during rolling upgrades, including writes performed
   * by older replicas that do not know about the protocol-specific cache.
   */
  public long currentRepositoryVersion(long repositoryId) {
    return watermark == null ? 0L : watermark.currentAssetVersion(repositoryId);
  }

  private void evictRepositoryLocal(long repositoryId) {
    String prefix = repositoryId + ":";
    localSnapshots.asMap().keySet().removeIf(key -> key.startsWith(prefix));
    localMissing.asMap().keySet().removeIf(key -> key.startsWith(prefix));
    try {
      sharedCache.evictByPrefix(NAMESPACE, prefix);
    } catch (RuntimeException e) {
      log.warn("Failed bulk-evicting asset metadata cache for repo {}", repositoryId, e);
    }
  }

  private String readKey(long repositoryId, String storagePath) {
    // A rolled-back write can reuse the same counter value later. Never publish its data.
    if (!enabled || (watermark != null && TransactionSynchronizationManager.isActualTransactionActive()
        && !TransactionSynchronizationManager.isCurrentTransactionReadOnly())) {
      return null;
    }
    return currentKey(repositoryId, storagePath);
  }

  private String currentKey(long repositoryId, String storagePath) {
    if (watermark == null) return repositoryId + ":" + storagePath;
    try {
      Map<String, Long> versions = watermark.currentAssetVersions(repositoryId);
      String repository = AssetMetadataVersions.repository(repositoryId);
      return repositoryId + ":" + versions.getOrDefault(repository, 0L) + ":"
          + versions.getOrDefault(writeCounter(repositoryId, storagePath), 0L) + ":" + storagePath;
    } catch (RuntimeException e) {
      log.warn("Failed reading asset metadata cache version for repo {}, bypassing cache", repositoryId, e);
      return null;
    }
  }

  private void invalidateVersion(long repositoryId, String counter) {
    if (watermark == null) return;
    try {
      watermark.bump(counter);
    } catch (RuntimeException e) {
      if (enabled) evictRepositoryLocal(repositoryId);
      log.warn("Failed invalidating asset metadata cache version for repo {}", repositoryId, e);
    }
  }

  private static String writeCounter(long repositoryId, String path) {
    String repository = AssetMetadataVersions.repository(repositoryId);
    return path == null ? repository : AssetMetadataVersions.stripe(repository, path);
  }

  private Optional<CachedAssetMetadata> readSnapshot(String key, String raw) {
    try {
      return Optional.of(objectMapper.readValue(raw, CachedAssetMetadata.class));
    } catch (JsonProcessingException e) {
      try {
        sharedCache.evict(NAMESPACE, key);
      } catch (RuntimeException ignored) {
        // If eviction also fails, fall through to the DB loader; correctness is still preserved.
      }
      log.warn("Failed deserializing asset metadata cache entry {}, falling back to MySQL", key, e);
      return Optional.empty();
    }
  }

  private void writeSnapshot(String key, CachedAssetMetadata snapshot) {
    if (positiveTtl.isZero()) {
      return;
    }
    localMissing.invalidate(key);
    localSnapshots.put(key, snapshot);
    try {
      sharedCache.putJson(NAMESPACE, key, snapshot, positiveTtl);
    } catch (RuntimeException e) {
      log.warn("Failed writing asset metadata cache", e);
    }
  }

  private void writeMissing(String key) {
    if (missingTtl.isZero()) {
      return;
    }
    localSnapshots.invalidate(key);
    localMissing.put(key, Boolean.TRUE);
    try {
      sharedCache.putString(NAMESPACE, key, MISSING_MARKER, missingTtl);
    } catch (RuntimeException e) {
      log.warn("Failed writing asset metadata missing-marker", e);
    }
  }

  /** Loader payload for {@link #find}: a database-resident asset and its blob. */
  public record Loaded(AssetRecord asset, AssetBlobRecord blob) {
    public static Optional<Loaded> from(Optional<AssetRecord> asset, AssetDao dao) {
      if (asset.isEmpty()) return Optional.empty();
      AssetRecord a = asset.get();
      if (a.assetBlobId() == null) {
        return Optional.of(new Loaded(a, null));
      }
      Optional<AssetBlobRecord> blob = dao.findBlobById(a.assetBlobId());
      return blob.map(b -> new Loaded(a, b)).or(() -> Optional.of(new Loaded(a, null)));
    }
  }
}
