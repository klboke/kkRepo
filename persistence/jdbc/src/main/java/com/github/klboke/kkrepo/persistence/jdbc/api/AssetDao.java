package com.github.klboke.kkrepo.persistence.jdbc.api;

import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.AssetBlobRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.AssetRecord;
import java.time.Instant;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;

public interface AssetDao {
  /** Coordinate protocol identities before reading the previous asset ID, inside the write transaction. */
  default void prepareWrite(long repositoryId, com.github.klboke.kkrepo.core.RepositoryFormat format, String path) {}

  long insertBlob(AssetBlobRecord record);

  AssetBlobRecord insertBlobOrFindExisting(AssetBlobRecord record);

  Optional<AssetBlobRecord> findBlobByBlobRefHash(long blobStoreId, byte[] blobRefHash);

  Optional<AssetBlobRecord> findBlobByObjectKeyHash(long blobStoreId, byte[] objectKeyHash);

  Optional<AssetBlobRecord> findReusableBlobBySha256(long blobStoreId, String sha256, long size);

  /** A small group of related files, keyed by SHA-256 with the expected length. */
  default Map<String, AssetBlobRecord> findReusableBlobsBySha256(long storeId, Map<String, Long> sizes) {
    Map<String, AssetBlobRecord> found = new java.util.LinkedHashMap<>();
    sizes.forEach((hash, size) -> findReusableBlobBySha256(storeId, hash, size)
        .ifPresent(blob -> found.put(hash, blob)));
    return found;
  }

  Optional<AssetBlobRecord> recoverDeletedBlobBySha256(long blobStoreId, String sha256, long size);

  /**
   * Restores one known soft-deleted blob row while holding its GC fence.
   *
   * <p>The caller must have just materialized the exact object identity represented by the row
   * and publish durable ownership in the same transaction.
   */
  Optional<AssetBlobRecord> restoreDeletedBlobById(long assetBlobId);

  long insertAsset(AssetRecord record);

  /**
   * Attempts to insert an asset, returning empty when its natural path key already exists. The
   * current transaction remains usable for callers to load and reuse the winning row.
   */
  OptionalLong tryInsertAsset(AssetRecord record);

  Optional<AssetRecord> findAssetByPathHash(long repositoryId, byte[] pathHash);

  Optional<AssetRecord> findAssetByPath(long repositoryId, String path);

  default Optional<AssetRecord> findAssetByPathForUpdate(long repositoryId, String path) {
    throw new UnsupportedOperationException("Asset path locking is not implemented");
  }

  Optional<AssetRecord> findAssetById(long assetId);

  /** Locks one live asset generation for cleanup revalidation. */
  default Optional<AssetRecord> findAssetByIdForUpdate(long assetId) {
    return findAssetById(assetId);
  }

  /**
   * Loads an asset and its live blob metadata in one database round trip when supported.
   *
   * <p>The default keeps lightweight test adapters source-compatible.
   */
  default Optional<AssetWithBlob> findAssetWithBlobById(long assetId) {
    return findAssetById(assetId).map(asset -> new AssetWithBlob(
        asset,
        asset.assetBlobId() == null ? null : findBlobById(asset.assetBlobId()).orElse(null)));
  }

  /** Loads the asset, its current blob and source repository type in a single read. */
  Optional<RepositoryAsset> findRepositoryAssetById(long assetId);

  /**
   * Returns a stable keyset page for management API asset enumeration.
   *
   * <p>Production JDBC implementations override this with a bounded join. The default keeps
   * focused test adapters source-compatible and must not be used for large repositories.
   */
  default List<AssetWithBlob> listAssetWithBlobPage(
      long repositoryId, long afterAssetId, int maxItems) {
    return listAssetsByPrefix(repositoryId, "").stream()
        .filter(asset -> asset.id() != null && asset.id() > afterAssetId)
        .sorted(java.util.Comparator.comparingLong(AssetRecord::id))
        .limit(Math.max(1, maxItems))
        .map(asset -> new AssetWithBlob(
            asset,
            asset.assetBlobId() == null ? null : findBlobById(asset.assetBlobId()).orElse(null)))
        .toList();
  }

  /** Returns a bounded keyset page of repository-owned assets without a component binding. */
  default List<AssetWithBlob> listUnboundAssetWithBlobPage(
      long repositoryId, long afterAssetId, int maxItems) {
    return listAssetWithBlobPage(repositoryId, afterAssetId, maxItems).stream()
        .filter(row -> row.asset().componentId() == null)
        .toList();
  }

  /** A cleanup scan needs a size estimate, not storage keys, checksums or blob attributes. */
  record CleanupAsset(AssetRecord asset, long estimatedBytes) {
    public static CleanupAsset from(AssetWithBlob row) {
      Long size = row.asset().size();
      return new CleanupAsset(row.asset(), size != null ? size : row.blob() == null ? 0 : row.blob().size());
    }
  }

  default List<CleanupAsset> listUnboundCleanupAssets(long repositoryId, long afterAssetId, int maxItems) {
    return listUnboundAssetWithBlobPage(repositoryId, afterAssetId, maxItems).stream()
        .map(CleanupAsset::from).toList();
  }

  /**
   * Returns a stable keyset page of assets whose owning component has exactly the requested name,
   * compared case-sensitively.
   *
   * <p>Asset management search uses component coordinates rather than storage paths. Production
   * implementations override this with a bounded join; the default is intentionally empty because
   * an asset row alone does not carry its component name.
   */
  default List<AssetWithBlob> listAssetWithBlobPageByComponentName(
      long repositoryId, String componentName, long afterAssetId, int maxItems) {
    return List.of();
  }

  Optional<AssetRecord> findDockerBlobAssetBySha256(long repositoryId, String sha256);

  /** A live blob per checksum, restricted to Docker BLOB assets of this repository. */
  Map<String, AssetBlobRecord> findDockerBlobsBySha256(long repositoryId, Collection<String> checksums);

  /**
   * Returns existing paths in one backend-specific batch when available. The default keeps
   * lightweight test adapters source-compatible.
   */
  default Set<String> findExistingAssetPaths(long repositoryId, Collection<String> paths) {
    if (paths == null || paths.isEmpty()) {
      return Set.of();
    }
    Set<String> existing = new LinkedHashSet<>();
    for (String path : paths) {
      if (path != null && findAssetByPath(repositoryId, path).isPresent()) {
        existing.add(path);
      }
    }
    return existing;
  }

  Map<Long, AssetRecord> findAssetsByPathHash(Collection<Long> repositoryIds, byte[] pathHash);

  Optional<AssetBlobRecord> findBlobById(long assetBlobId);

  Map<Long, AssetBlobRecord> findBlobsByIds(Collection<Long> assetBlobIds);

  Optional<AssetBlobRecord> lockLiveBlobById(long assetBlobId);

  Optional<AssetBlobRecord> lockDeletedBlobById(long assetBlobId);

  /** Stable candidate page for a selector preview; implementations must not load whole repositories. */
  default List<AssetRecord> listSelectorCandidates(
      Map<Long, AssetPathFilter> filters, long afterAssetId, int limit) {
    throw new UnsupportedOperationException("Selector preview paging is not implemented");
  }

  List<AssetRecord> listAssetsByPrefix(long repositoryId, String pathPrefix);

  /**
   * Locks a bounded batch of stale assets below a repository path prefix for cleanup. Callers must
   * invoke this inside the transaction that deletes the returned rows; {@code SKIP LOCKED}
   * semantics let every replica run the same cleanup worker without duplicate ownership.
   */
  List<AssetRecord> claimStaleAssetsByPrefix(
      long repositoryId, String pathPrefix, Instant updatedBefore, int maxItems);

  List<AssetRecord> listAssetsByComponent(long componentId);

  /** Checks component completeness without loading assets outside a bounded selection. */
  default boolean hasComponentAssetsOutside(long componentId, Collection<Long> selectedIds) {
    throw new UnsupportedOperationException("Bounded component membership checks are not implemented");
  }

  /**
   * Loads assets for a bounded set of components in backend-sized batches.
   *
   * <p>The default preserves source compatibility for lightweight adapters. Production scanners
   * should use this method instead of issuing one query per component.
   */
  default List<AssetRecord> listAssetsByComponents(Collection<Long> componentIds) {
    if (componentIds == null || componentIds.isEmpty()) return List.of();
    return componentIds.stream()
        .filter(java.util.Objects::nonNull)
        .distinct()
        .flatMap(componentId -> listAssetsByComponent(componentId).stream())
        .toList();
  }

  /**
   * Returns the first {@code maxItems} assets of the given components, ordered by component id and
   * then asset id, skipping the assets of the first (lowest) component up to {@code afterAssetId}.
   *
   * <p>Production implementations read at most {@code maxItems} index entries per component. The
   * default preserves source compatibility for lightweight adapters and reads whole components.
   */
  default List<AssetRecord> listAssetPageByComponents(
      Collection<Long> componentIds, long afterAssetId, int maxItems) {
    java.util.OptionalLong first = componentIds.stream().mapToLong(Long::longValue).min();
    return listAssetsByComponents(componentIds).stream()
        .filter(asset -> asset.componentId() != first.orElseThrow() || asset.id() > afterAssetId)
        .sorted(java.util.Comparator.comparing(AssetRecord::componentId).thenComparing(AssetRecord::id))
        .limit(Math.max(1, maxItems))
        .toList();
  }

  record CleanupWitnessAsset(long componentId, String kind, String path) {}

  /** Only path-based formats need individual paths to establish that a retained version is cleanable. */
  default List<CleanupWitnessAsset> listCleanupWitnessAssets(Collection<Long> ids, boolean includePath) {
    return listAssetsByComponents(ids).stream()
        .map(asset -> new CleanupWitnessAsset(asset.componentId(), asset.kind(), includePath ? asset.path() : null))
        .toList();
  }

  /** Loads assets by primary key in backend-sized batches. */
  default Map<Long, AssetRecord> findAssetsByIds(Collection<Long> assetIds) {
    if (assetIds == null || assetIds.isEmpty()) return Map.of();
    Map<Long, AssetRecord> result = new java.util.LinkedHashMap<>();
    assetIds.stream()
        .filter(java.util.Objects::nonNull)
        .distinct()
        .forEach(assetId -> findAssetById(assetId).ifPresent(asset -> result.put(assetId, asset)));
    return Map.copyOf(result);
  }

  /** Locks a bounded collection in stable identity order for protocol cleanup. */
  default Map<Long, AssetRecord> findAssetsByIdsForUpdate(Collection<Long> assetIds) {
    Map<Long, AssetRecord> result = new java.util.LinkedHashMap<>();
    assetIds.stream().distinct().sorted().forEach(id ->
        findAssetByIdForUpdate(id).ifPresent(asset -> result.put(id, asset)));
    return Map.copyOf(result);
  }

  /** Loads exact repository paths in backend-sized batches, keyed by the canonical stored path. */
  default Map<String, AssetRecord> findAssetsByPaths(
      long repositoryId, Collection<String> paths) {
    if (paths == null || paths.isEmpty()) return Map.of();
    Map<String, AssetRecord> result = new java.util.LinkedHashMap<>();
    paths.stream()
        .filter(java.util.Objects::nonNull)
        .distinct()
        .forEach(path -> findAssetByPath(repositoryId, path)
            .ifPresent(asset -> result.put(asset.path(), asset)));
    return Map.copyOf(result);
  }

  /** Locks all current assets of a locked component in stable order. */
  default List<AssetRecord> listAssetsByComponentForUpdate(long componentId) {
    return listAssetsByComponent(componentId);
  }

  /** Lock a sorted, distinct selection for subsequent revalidation in the same transaction. */
  boolean lockAssetsForDeletion(long repositoryId, List<Long> assetIds);

  /** Delete verified, locked Raw assets and mark only unreferenced blobs for collection. */
  void deleteLockedRawAssets(long repositoryId, List<AssetRecord> assets);

  int deleteAssetById(long assetId);

  int deleteBlobById(long assetBlobId);

  int markBlobDeletedById(long assetBlobId, String reason);

  int markBlobDeletedIfUnreferenced(long assetBlobId, String reason);

  int hardDeleteBlobById(long assetBlobId);

  int hardDeleteBlobByIdIfDeleted(long assetBlobId);

  boolean hasLiveBlobForObjectKeyHash(long blobStoreId, byte[] objectKeyHash);

  List<AssetBlobRecord> claimDeletedBlobsForGc(int maxItems, Instant deletedBefore, Instant claimRetryBefore);

  int releaseBlobGcClaim(long assetBlobId);

  BlobReconcileWindow markUnreferencedBlobsDeletedAfter(
      long lastSeenId,
      int scanBatchSize,
      int markBatchSize,
      String reason);

  long countDeletedBlobsAwaitingGc();

  long countUnreferencedLiveBlobs();

  int updateAssetBlobBinding(long assetId, long assetBlobId, String contentType,
      long size, Instant lastUpdatedAt);

  int updateAssetBlobBindingAndMetadata(long assetId, Long componentId, long assetBlobId,
      String kind, String contentType, long size, Instant lastUpdatedAt,
      java.util.Map<String, Object> attributes);

  int updateAssetComponentBinding(long assetId, Long componentId);

  int touchLastDownloaded(long assetId, Instant when);

  int touchAssetLastUpdated(long assetId, Instant when);

  int touchAssetLastUpdatedAndAttributes(long assetId, Instant when, java.util.Map<String, Object> attributes);

  int updateAssetAttributes(long assetId, java.util.Map<String, Object> attributes);

  /** Atomically adds a string attribute only when the durable row does not contain the key. */
  int putAssetStringAttributeIfAbsent(long assetId, String attributeName, String value);

  /**
   * Atomically binds a pre-upgrade Helm proxy row to the active configuration only when the
   * migration-time repository and asset fences still match.
   */
  int bindLegacyHelmProxyCacheConfiguration(
      long assetId, long repositoryId, String attributeName, String value);

  int updateBlobAttributes(long blobId, java.util.Map<String, Object> attributes);

  long countAssetsByRepositoryId(long repositoryId);

  List<HelmIndexRow> listHelmIndexRows(long repositoryId);

  List<PypiProjectIndexRow> listPypiProjectIndexRows(long repositoryId, String normalizedName);

  record RepositoryAsset(AssetWithBlob content, RepositoryType repositoryType) {}

  record AssetWithBlob(AssetRecord asset, AssetBlobRecord blob) {}

  record HelmIndexRow(
      String path,
      Instant lastUpdatedAt,
      String sha256,
      java.util.Map<String, Object> attributes) {}

  record PypiProjectIndexRow(
      String path,
      String kind,
      String md5,
      java.util.Map<String, Object> attributes) {}

  record BlobReconcileWindow(
      int marked,
      int scanned,
      long nextLastSeenId,
      boolean wrapped) {}
}
