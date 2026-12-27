package com.github.klboke.kkrepo.persistence.jdbc.api;

import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.MigrationJobRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.RepositoryDataMigrationAssetRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.RepositoryDataMigrationRepositoryRecord;
import java.nio.ByteBuffer;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

public interface RepositoryDataMigrationDao {
  String REPOSITORY_DISCOVERING = "discovering";
  String REPOSITORY_READY = "ready";
  String REPOSITORY_MIGRATING = "migrating";
  String REPOSITORY_FINISHED = "finished";
  String REPOSITORY_FINISHED_WITH_FAILURES = "finished_with_failures";

  String ASSET_PENDING = "pending";
  String ASSET_MIGRATING = "migrating";
  String ASSET_MIGRATED = "migrated";
  String ASSET_FAILED = "failed";

  long createRepositoryJob(
      long migrationJobId,
      String sourceRepositoryName,
      String targetRepositoryName,
      long targetRepositoryId,
      RepositoryFormat format,
      int pageSize,
      Map<String, Object> options);

  List<RepositoryDataMigrationRepositoryRecord> listRepositories(long migrationJobId);

  List<RepositoryDataMigrationRepositoryRecord> listRepositoriesForJobs(List<Long> jobIds);

  Optional<RepositoryDataMigrationRepositoryRecord> findRepositoryJob(long repositoryJobId);

  Optional<RepositoryDataMigrationRepositoryRecord> claimRepositoryForDiscovery(int leaseSeconds);

  Optional<RepositoryDataMigrationRepositoryRecord> claimRepositoryForDiscovery(
      Long migrationJobId,
      int leaseSeconds);

  Map<ByteBuffer, TargetAssetRef> findTargetAssetsByPathHash(
      long targetRepositoryId,
      Collection<byte[]> pathHashes);

  /** Checks current path bindings in one batch and holds matching rows through page commit. */
  Map<ByteBuffer, TargetAssetRef> findMatchingTargetAssets(
      long targetRepositoryId, Map<ByteBuffer, ExpectedContent> expected);

  void upsertDiscoveredAssets(
      long repositoryJobId,
      List<RepositoryDataMigrationAssetRecord> assets,
      Map<ByteBuffer, TargetAssetRef> existingTargets);

  void finishDiscoveryPage(long repositoryJobId, String nextCursor, boolean complete);

  /** Returns false if another replica has advanced the cursor or finished the scan. */
  boolean storeDiscoveryPage(long repositoryJobId, String expectedCursor, String nextCursor,
      boolean complete, boolean release, List<RepositoryDataMigrationAssetRecord> assets,
      Map<ByteBuffer, TargetAssetRef> existingTargets);

  void markDiscoveryFailure(long repositoryJobId, String expectedCursor, String error);

  List<AssetClaim> claimAssetsForMigration(int limit, int maxAttempts, int leaseSeconds);

  List<AssetClaim> claimAssetsForMigration(Long migrationJobId, int limit, int maxAttempts, int leaseSeconds);

  void renewAssetClaims(Collection<AssetClaim> claims);

  /** Returns false if the claim has another owner. */
  boolean markAssetMigrated(AssetClaim claim,
      Long targetComponentId, Long targetAssetId, Long targetAssetBlobId);

  /** Repairs staged Conan migration rows to their final manifest-committed asset identities. */
  int retargetMigratedAsset(
      long repositoryJobId,
      String sourcePath,
      Long targetComponentId,
      long targetAssetId,
      long targetAssetBlobId);

  void markAssetFailed(AssetClaim claim, int maxAttempts, String error);

  int retryFailedAssets(long migrationJobId);

  void refreshRepositoryProgress(long repositoryJobId);

  /** The discovered paths that contain maven-metadata.xml. Reads all assets of the repository job one time. */
  List<String> listYumMavenMetadataPaths(long repositoryJobId);

  /**
   * Starts the final check of an active repository without open assets, and removes the last error. The result
   * identifies the owner of the check. Empty if another check has an active lease.
   */
  Optional<Instant> claimVerification(long repositoryJobId, int leaseSeconds);

  /** Extends the lease. The result replaces {@code claimedAt}. Empty if the check has another owner or none. */
  Optional<Instant> renewVerification(long repositoryJobId, Instant claimedAt);

  /** The given repositories whose final check runs, because its lease is not expired. */
  Set<Long> findVerifyingRepositories(Collection<Long> repositoryJobIds, int leaseSeconds);

  /**
   * Ends the final check and records the files that it could not repair, with their errors. Finishes the repository
   * if {@code error} is null. Returns false and changes nothing if {@code claimedAt} is not the current owner.
   */
  boolean endVerification(long repositoryJobId, Instant claimedAt, Map<String, String> failedFiles, String error);

  /** Makes the migrated maven-metadata.xml files and checksums refer to the current blobs of their target assets. */
  int retargetYumMavenMetadata(long repositoryJobId, Collection<String> paths);

  /** Shows a finished repository as active again. {@link #refreshRepositoryProgress} finishes it. */
  boolean reopenFinishedRepository(long repositoryJobId);

  default MigrationJobProgress jobProgress(long migrationJobId) {
    return progress(listRepositories(migrationJobId));
  }

  static MigrationJobProgress progress(List<RepositoryDataMigrationRepositoryRecord> repositories) {
    long discovered = 0;
    long total = 0;
    long migrated = 0;
    long failed = 0;
    boolean active = false;
    boolean failedRepos = false;
    for (RepositoryDataMigrationRepositoryRecord repository : repositories) {
      discovered += repository.discoveredAssets();
      total += repository.totalAssets();
      migrated += repository.migratedAssets();
      failed += repository.failedAssets();
      active = active
          || REPOSITORY_DISCOVERING.equals(repository.status())
          || REPOSITORY_READY.equals(repository.status())
          || REPOSITORY_MIGRATING.equals(repository.status());
      failedRepos = failedRepos || REPOSITORY_FINISHED_WITH_FAILURES.equals(repository.status());
    }
    long pending = Math.max(0, total - migrated - failed);
    return new MigrationJobProgress(repositories.size(), discovered, total, migrated, failed, pending, active, failedRepos);
  }

  /** Locks the row of the job until the end of the transaction. */
  void lockMigrationJob(long migrationJobId);

  void updateMigrationJobSummary(long migrationJobId, String status, Map<String, Object> summary);

  void setPackageMigrationEnabled(long migrationJobId, boolean enabled);

  List<MigrationJobRecord> listRepositoryDataJobs(int limit);

  record ExpectedContent(String sha256, long size) {}

  record TargetAssetRef(
      Long componentId,
      long assetId,
      Long assetBlobId) {
  }

  record AssetClaim(
      RepositoryDataMigrationAssetRecord asset,
      long migrationJobId,
      String sourceRepositoryName,
      String targetRepositoryName,
      long targetRepositoryId,
      RepositoryFormat repositoryFormat,
      String sourceBaseUrl,
      Map<String, Object> jobOptions,
      Instant claimedAt) {
  }

  record MigrationJobProgress(
      int repositories,
      long discoveredAssets,
      long totalAssets,
      long migratedAssets,
      long failedAssets,
      long pendingAssets,
      boolean active,
      boolean failedRepositories) {
  }
}
