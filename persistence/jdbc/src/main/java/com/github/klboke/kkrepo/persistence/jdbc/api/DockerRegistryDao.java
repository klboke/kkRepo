package com.github.klboke.kkrepo.persistence.jdbc.api;

import com.github.klboke.kkrepo.persistence.jdbc.api.model.docker.DockerManifestRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.docker.DockerManifestReferenceRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.docker.DockerTagRecord;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;

public interface DockerRegistryDao {
  /** Shared repository lock, acquired before publishing/removing manifest, tag or asset metadata. */
  void lockRepositoryForMutation(long repositoryId);

  /** Exclusive counterpart used by short cleanup transactions before any manifest/asset locks. */
  void lockRepositoryForCleanup(long repositoryId);

  /** Nth newest distinct tagged manifest in the entire image, not just a cleanup scan page. */
  Optional<CleanupRetentionBoundary> findCleanupRetentionBoundary(
      long repositoryId, String imageName, int retainCount);

  /** A live manifest in this repository still needs the digest (including multi-architecture children). */
  boolean hasLiveManifestReference(long repositoryId, String digest);

  record CleanupRetentionBoundary(long manifestId, Instant updatedAt) {
    public boolean retains(long id, Instant updated) {
      return updated == null || updatedAt == null || updated.isAfter(updatedAt)
          || (updated.equals(updatedAt) && id >= manifestId);
    }
  }

  Optional<DockerManifestRecord> findManifestByDigest(
      long repositoryId, String imageName, String digest);

  default Optional<DockerManifestRecord> findManifestByDigestForUpdate(
      long repositoryId, String imageName, String digest) {
    return findManifestByDigest(repositoryId, imageName, digest);
  }

  Optional<DockerManifestRecord> findManifestByTag(
      long repositoryId, String imageName, String tag);

  Optional<DockerManifestRecord> findManifestByReference(
      long repositoryId, String imageName, String reference);

  Map<Long, DockerManifestRecord> findManifestsByAssetIds(Collection<Long> assetIds);

  DockerManifestRecord upsertManifest(DockerManifestRecord record);

  Optional<DockerManifestRecord> findManifestById(long id);

  void replaceManifestReferences(long manifestId, List<DockerManifestReferenceRecord> references);

  List<DockerManifestReferenceRecord> listReferences(long manifestId);

  List<DockerManifestRecord> listReferrers(
      long repositoryId, String subjectDigest, String artifactType);

  void upsertTag(DockerTagRecord record);

  List<String> listTags(long repositoryId, String imageName, String last, int limit);

  boolean imageExists(long repositoryId, String imageName);

  int countTags(long repositoryId, String imageName);

  boolean tagExists(long repositoryId, String imageName, String tag);

  List<DockerTagRecord> listTagsForManifest(long manifestId);

  /** Loads tags for a bounded manifest set without one query per manifest. */
  default Map<Long, List<DockerTagRecord>> listTagsForManifests(
      Collection<Long> manifestIds) {
    if (manifestIds == null || manifestIds.isEmpty()) return Map.of();
    Map<Long, List<DockerTagRecord>> result = new java.util.LinkedHashMap<>();
    manifestIds.stream()
        .filter(java.util.Objects::nonNull)
        .distinct()
        .forEach(manifestId -> result.put(manifestId, listTagsForManifest(manifestId)));
    return Map.copyOf(result);
  }

  /** Fields used to check tag rules and build the manifest content token. */
  record CleanupAlias(long manifestId, String tag, String manifestDigest, Instant updatedAt) {
    public static CleanupAlias from(DockerTagRecord tag) {
      return new CleanupAlias(tag.manifestId(), tag.tag(), tag.manifestDigest(), tag.updatedAt());
    }
  }

  default List<CleanupAlias> listCleanupAliases(Collection<Long> manifestIds) {
    return listTagsForManifests(manifestIds).values().stream().flatMap(List::stream)
        .map(CleanupAlias::from).toList();
  }

  default List<CleanupAlias> listCleanupAliasesForUpdate(long manifestId) {
    return listTagsForManifestForUpdate(manifestId).stream().map(CleanupAlias::from).toList();
  }

  default List<DockerTagRecord> listTagsForManifestForUpdate(long manifestId) {
    return listTagsForManifest(manifestId);
  }

  int deleteTag(long repositoryId, String imageName, String tag);

  DeletedManifest deleteManifest(long repositoryId, String imageName, String digest);

  /**
   * Deletes only the selected administrative reference. Returned asset IDs are populated only
   * when neither the digest reference nor any tags retain the manifest body. Requires a transaction.
   */
  DeletedManifest deleteBrowseReference(long repositoryId, String imageName, String reference);

  boolean referencedDigestExists(long repositoryId, String imageName, String digest);

  /** Returns the first missing reference in the caller's order. */
  Optional<String> findMissingReferencedDigest(long repositoryId, String imageName, List<String> digests);

  /** All missing references for group publication, with the same legacy and image scope as validation. */
  Set<String> findMissingReferencedDigests(long repositoryId, String imageName, List<String> digests);

  boolean imageReferencesDigest(long repositoryId, String imageName, String digest);

  /**
   * Returns a bounded sample of manifest assets that reference a blob anywhere in one repository.
   *
   * <p>Docker serves repository-scoped blobs by digest, independently of the image name in the
   * request URL. Download policy must therefore evaluate every live manifest that references the
   * digest instead of allowing an alias image name to narrow the authorization set. Callers
   * request one row beyond their evaluation limit to detect overflow and fail closed without
   * issuing an unbounded number of hot-path queries. The implementation must apply that bound
   * while scanning the repository/digest index, before joining or sorting manifest rows.
   */
  List<Long> listManifestAssetIdsReferencingDigest(
      long repositoryId, String digest, int maxItems);

  OptionalLong findUnreferencedBlobAssetIdForCleanup(
      long repositoryId, long afterAssetId, int maxCandidates, Instant updatedBefore);

  List<CleanupPolicyRecord> listCleanupPolicies(long repositoryId);

  record CleanupTag(DockerTagRecord tag, long assetId) {}

  List<CleanupTag> listCleanupTagPage(long repositoryId, long afterTagId, int limit);

  Optional<CleanupTag> findCleanupTag(long repositoryId, long tagId);

  List<CleanupTagCandidate> listTagCleanupCandidates(long repositoryId, int limit);

  List<CleanupManifestCandidate> listManifestCleanupCandidates(
      long repositoryId,
      boolean untaggedOnly,
      Instant lastDownloadedBefore,
      Instant lastUpdatedBefore,
      int limit);

  /** Returns a stable cleanup keyset page ordered by the manifest's owning asset id. */
  default List<CleanupManifestCandidate> listManifestCleanupCandidatesPage(
      long repositoryId, long afterAssetId, int limit) {
    return listManifestCleanupCandidates(repositoryId, false, null, null, limit).stream()
        .filter(candidate -> candidate.assetId() > afterAssetId)
        .sorted(java.util.Comparator.comparingLong(CleanupManifestCandidate::assetId))
        .limit(Math.max(1, limit))
        .map(row -> new CleanupManifestCandidate(row.imageName(), row.digest(), row.assetId(),
            row.lastDownloadedAt(), row.updatedAt(), row.size(), hasLiveManifestReference(repositoryId, row.digest())))
        .toList();
  }

  default List<ComponentDao.ComponentSearchRow> searchTagsByRepositoryIds(
      List<Long> repositoryIds, String keyword, ComponentDao.ComponentSearchCursor after, int limit) {
    return searchTagsByRepositoryIds(repositoryIds, keyword, after, limit, Map.of());
  }

  /** Search live tags directly, including images pushed before search support was enabled. */
  default List<ComponentDao.ComponentSearchRow> searchTagsByRepositoryIds(
      List<Long> repositoryIds, String keyword, ComponentDao.ComponentSearchCursor after, int limit,
      Map<Long, AssetPathFilter> imageFilters) {
    return List.of();
  }

  List<String> listCatalog(long repositoryId, String last, int limit);

  List<BrowseImageRow> listBrowseImages(long repositoryId, String parentPath);

  List<BrowseReferenceRow> listBrowseReferences(long repositoryId, String imageName);

  Optional<DockerManifestRecord> findBrowseManifestByReferencePath(
      long repositoryId, String path);

  /** Lock an empty Docker registry against concurrent manifest insertion on all replicas. */
  boolean lockEmptyRepositoryForMigrationCleanup(long repositoryId);

  /** Caller holds the empty-repository lock; returned rows are locked, busy rows are skipped. */
  List<Long> lockMigratedManifestAssetsForCleanup(long repositoryId, int limit);

  /** Caller holds the empty-repository lock; only empty, migrated Docker components are eligible. */
  List<Long> lockEmptyMigratedComponentsForCleanup(long repositoryId, int limit);

  record DeletedManifest(int deleted, Long assetId, Long assetBlobId) {
    public static DeletedManifest notFound() {
      return new DeletedManifest(0, null, null);
    }
  }

  record BrowseImageRow(
      String imageName,
      Instant updatedAt,
      Long size,
      String mediaType) {
  }

  record BrowseReferenceRow(
      String reference,
      String digest,
      long assetId,
      Long size,
      String mediaType,
      Instant updatedAt) {
  }

  record CleanupPolicyRecord(long id, String name, Map<String, Object> criteria) {
  }

  record CleanupTagCandidate(String imageName, String tag) {
  }

  record CleanupManifestCandidate(
      String imageName,
      String digest,
      long assetId,
      Instant lastDownloadedAt,
      Instant updatedAt,
      long size,
      boolean liveReferenced) {
    public CleanupManifestCandidate(String imageName, String digest, long assetId,
        Instant lastDownloadedAt, Instant updatedAt, long size) {
      this(imageName, digest, assetId, lastDownloadedAt, updatedAt, size, false);
    }

    public CleanupManifestCandidate(String imageName, String digest) {
      this(imageName, digest, 0, null, null, 0);
    }
  }
}
