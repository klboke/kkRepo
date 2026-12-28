package com.github.klboke.kkrepo.persistence.jdbc.spi;

import java.sql.Timestamp;
import java.util.List;
import org.springframework.jdbc.core.JdbcOperations;

/** Batch persistence operations for resumable repository-data migration. */
public interface MigrationPersistenceDialect {
  /** Whether concurrent first writes under a missing Browse root can contend on insert gaps. */
  default boolean requiresBrowseRootGuard() {
    return false;
  }

  /** Serialize publishers of a missing directory until the migration transaction ends. */
  default void guardBrowseDirectory(JdbcOperations jdbc, long repositoryId, byte[] pathHash) {}

  /** Matches the indexed candidate set. The worker checks the exact filename and checksum suffix. */
  default String yumMetadataJobPredicate() {
    return "repository_job_id = ? AND format = 'yum' AND source_path LIKE '%maven-metadata.xml%'";
  }

  /** Shared clock for unzoned MySQL lease columns and PostgreSQL timestamptz. */
  default String leaseNow() {
    return "CURRENT_TIMESTAMP(3)";
  }

  /** Timestamp of a lease timeout, given the age in seconds as one bind parameter. */
  String leaseCutoff();

  void upsertDiscoveredAssets(JdbcOperations jdbc, List<DiscoveredAsset> assets);

  record DiscoveredAsset(
      long repositoryJobId,
      String sourceAssetId,
      String sourceComponentId,
      String sourcePath,
      byte[] sourcePathHash,
      String format,
      String namespace,
      String name,
      String version,
      String assetKind,
      String contentType,
      Long size,
      String sourceBlobRef,
      Timestamp sourceLastUpdatedAt,
      Timestamp sourceLastDownloadedAt,
      Timestamp sourceBlobCreatedAt,
      Timestamp sourceBlobUpdatedAt,
      String sourceCreatedBy,
      String sourceCreatedByIp,
      String status,
      Timestamp migratedAt,
      Long targetComponentId,
      Long targetAssetId,
      Long targetAssetBlobId,
      String metadataJson) {
  }
}
