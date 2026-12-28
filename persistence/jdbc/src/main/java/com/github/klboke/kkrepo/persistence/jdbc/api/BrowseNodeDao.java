package com.github.klboke.kkrepo.persistence.jdbc.api;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;

public interface BrowseNodeDao {
  void upsertPathAncestors(long repositoryId, String fullPath, Long assetId, Long componentId);

  /** Link a migrated asset, coordinating creation of shared subdirectories across replicas. */
  default void upsertMigratedPath(long repositoryId, String fullPath, long assetId, Long componentId) {
    upsertPathAncestors(repositoryId, fullPath, assetId, componentId);
  }

  /** Coordinate the first inserts under a new root before taking asset foreign-key locks. */
  default void guardRootCreation(long repositoryId, String fullPath) {}

  default void upsertSiblingAssets(long repositoryId, Map<String, Long> paths, Long componentId) {
    paths.forEach((path, assetId) -> upsertPathAncestors(repositoryId, path, assetId, componentId));
  }

  /**
   * Lock the parents that pruning this node could touch, highest first. Include the
   * first ancestor with other content and stop there.
   * Call in the deletion transaction before pruning any files in a multi-file directory.
   */
  void lockPrunableAncestors(long nodeId);

  /** Delete only locked direct leaves and prune once. False means no changes, use per-asset pruning. */
  boolean deleteFlatLeaves(long repositoryId, long directoryId, List<Long> assetIds);

  int deleteByAssetId(long assetId);

  int deleteAllForRepository(long repositoryId);

  List<String> listChildPaths(long repositoryId, String parentPath);

  List<BrowseChild> listChildren(long repositoryId, String parentPath);

  /** Exact indexed lookup used when a projected Browse path differs from the storage path. */
  default Optional<BrowseChild> findNode(long repositoryId, String path) {
    return Optional.empty();
  }

  /**
   * Returns the repository-browser projection path for each requested asset.
   *
   * <p>Some formats store blobs under protocol paths that differ from the hierarchy exposed by
   * the Repository Browser, so callers must not infer this value from {@code asset.path}.
   */
  default Map<Long, String> findPathsByAssetIds(List<Long> assetIds) {
    return Map.of();
  }

  /** Indexed, bounded children for an administrative deletion preview. No repository-wide scan. */
  default List<DeletionNode> listDeletionChildren(long repositoryId, List<Long> parentIds, int limit) {
    throw new UnsupportedOperationException("Bounded Browse deletion listing is unavailable");
  }

  record DeletionNode(long id, String path, Long assetId) {}

  record BrowseChild(
      long id,
      String path,
      String displayName,
      int depth,
      Long assetId,
      Long componentId,
      Long assetSize,
      String assetContentType,
      String assetSha1,
      Instant assetLastUpdatedAt,
      boolean hasChildren,
      boolean hasAssetSubtree) {
    public boolean leaf() { return assetId != null && !hasChildren; }
  }
}
