package com.github.klboke.kkrepo.persistence.jdbc.internal;

import static com.github.klboke.kkrepo.persistence.jdbc.internal.support.JdbcRows.nullableInstant;
import static com.github.klboke.kkrepo.persistence.jdbc.internal.support.JdbcRows.nullableLong;
import static com.github.klboke.kkrepo.persistence.jdbc.internal.support.JdbcRows.nullableTimestamp;

import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.persistence.jdbc.api.RepositoryDataMigrationDao.AssetClaim;
import com.github.klboke.kkrepo.persistence.jdbc.api.RepositoryDataMigrationDao.MigrationJobProgress;
import com.github.klboke.kkrepo.persistence.jdbc.api.RepositoryDataMigrationDao.TargetAssetRef;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.MigrationJobRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.RepositoryDataMigrationAssetRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.RepositoryDataMigrationRepositoryRecord;
import com.github.klboke.kkrepo.persistence.jdbc.internal.support.EnumColumns;
import com.github.klboke.kkrepo.persistence.jdbc.internal.support.HashColumns;
import com.github.klboke.kkrepo.persistence.jdbc.internal.support.JdbcInserts;
import com.github.klboke.kkrepo.persistence.jdbc.internal.support.JsonColumns;
import com.github.klboke.kkrepo.persistence.jdbc.spi.DatabaseDialect;
import com.github.klboke.kkrepo.persistence.jdbc.spi.MigrationPersistenceDialect;
import java.nio.ByteBuffer;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Repository
public class JdbcRepositoryDataMigrationDao implements com.github.klboke.kkrepo.persistence.jdbc.api.RepositoryDataMigrationDao {
  public static final String REPOSITORY_DISCOVERING = "discovering";
  public static final String REPOSITORY_READY = "ready";
  public static final String REPOSITORY_MIGRATING = "migrating";
  public static final String REPOSITORY_FINISHED = "finished";
  public static final String REPOSITORY_FINISHED_WITH_FAILURES = "finished_with_failures";

  public static final String ASSET_PENDING = "pending";
  public static final String ASSET_MIGRATING = "migrating";
  public static final String ASSET_MIGRATED = "migrated";
  public static final String ASSET_FAILED = "failed";

  private static final int REPOSITORIES_PER_QUERY = 32;

  private final JdbcTemplate jdbcTemplate;
  private final JsonColumns jsonColumns;
  private final MigrationPersistenceDialect migrationDialect;
  private final RowMapper<RepositoryDataMigrationRepositoryRecord> repositoryRowMapper;
  private final RowMapper<RepositoryDataMigrationAssetRecord> assetRowMapper;
  private final RowMapper<AssetClaim> assetClaimRowMapper;

  public JdbcRepositoryDataMigrationDao(
      JdbcTemplate jdbcTemplate,
      JsonColumns jsonColumns,
      DatabaseDialect databaseDialect) {
    this.jdbcTemplate = jdbcTemplate;
    this.jsonColumns = jsonColumns;
    this.migrationDialect = databaseDialect.migrations();
    this.repositoryRowMapper = (rs, rowNum) -> new RepositoryDataMigrationRepositoryRecord(
        rs.getLong("id"),
        rs.getLong("migration_job_id"),
        rs.getString("source_repository_name"),
        rs.getString("target_repository_name"),
        rs.getLong("target_repository_id"),
        EnumColumns.read(RepositoryFormat.class, rs.getString("format")),
        rs.getString("status"),
        rs.getString("cursor_path"),
        rs.getInt("page_size"),
        rs.getLong("total_assets"),
        rs.getLong("discovered_assets"),
        rs.getLong("migrated_assets"),
        rs.getLong("failed_assets"),
        nullableInstant(rs, "claimed_at"),
        rs.getString("last_error"),
        jsonColumns.read(rs.getString("options_json")),
        nullableInstant(rs, "started_at"),
        nullableInstant(rs, "finished_at"));
    this.assetRowMapper = (rs, rowNum) -> new RepositoryDataMigrationAssetRecord(
        rs.getLong("id"),
        rs.getLong("repository_job_id"),
        rs.getString("source_asset_id"),
        rs.getString("source_component_id"),
        rs.getString("source_path"),
        rs.getBytes("source_path_hash"),
        EnumColumns.read(RepositoryFormat.class, rs.getString("format")),
        rs.getString("namespace"),
        rs.getString("name"),
        rs.getString("version"),
        rs.getString("asset_kind"),
        rs.getString("content_type"),
        nullableLong(rs, "size"),
        rs.getString("source_blob_ref"),
        nullableInstant(rs, "source_last_updated_at"),
        nullableInstant(rs, "source_last_downloaded_at"),
        nullableInstant(rs, "source_blob_created_at"),
        nullableInstant(rs, "source_blob_updated_at"),
        rs.getString("source_created_by"),
        rs.getString("source_created_by_ip"),
        rs.getString("status"),
        rs.getInt("attempts"),
        nullableInstant(rs, "claimed_at"),
        nullableInstant(rs, "migrated_at"),
        nullableLong(rs, "target_component_id"),
        nullableLong(rs, "target_asset_id"),
        nullableLong(rs, "target_asset_blob_id"),
        rs.getString("last_error"),
        jsonColumns.read(rs.getString("metadata_json")),
        nullableInstant(rs, "discovered_at"));
    this.assetClaimRowMapper = (rs, rowNum) -> new AssetClaim(
        assetRowMapper.mapRow(rs, rowNum),
        rs.getLong("migration_job_id"),
        rs.getString("source_repository_name"),
        rs.getString("target_repository_name"),
        rs.getLong("target_repository_id"),
        EnumColumns.read(RepositoryFormat.class, rs.getString("repository_format")),
        rs.getString("source_data_path"),
        jsonColumns.read(rs.getString("job_options_json")),
        nullableInstant(rs, "claim_time"));
  }

  public long createRepositoryJob(
      long migrationJobId,
      String sourceRepositoryName,
      String targetRepositoryName,
      long targetRepositoryId,
      RepositoryFormat format,
      int pageSize,
      Map<String, Object> options) {
    return JdbcInserts.insert(jdbcTemplate, """
        INSERT INTO repository_data_migration_repository
          (migration_job_id, source_repository_name, target_repository_name, target_repository_id,
           format, status, page_size, options_json)
        VALUES (?, ?, ?, ?, ?, ?, ?, ?)
        """, ps -> {
      ps.setLong(1, migrationJobId);
      ps.setString(2, sourceRepositoryName);
      ps.setString(3, targetRepositoryName);
      ps.setLong(4, targetRepositoryId);
      ps.setString(5, EnumColumns.write(format));
      ps.setString(6, REPOSITORY_DISCOVERING);
      ps.setInt(7, pageSize);
      jsonColumns.bind(ps, 8, options);
    });
  }

  public List<RepositoryDataMigrationRepositoryRecord> listRepositories(long migrationJobId) {
    return jdbcTemplate.query("""
        SELECT *
        FROM repository_data_migration_repository
        WHERE migration_job_id = ?
        ORDER BY source_repository_name
        """, repositoryRowMapper, migrationJobId);
  }

  @Override
  public List<RepositoryDataMigrationRepositoryRecord> listRepositoriesForJobs(List<Long> jobIds) {
    if (jobIds.isEmpty()) return List.of();
    return jdbcTemplate.query("""
        SELECT * FROM repository_data_migration_repository
        WHERE migration_job_id IN (%s)
        ORDER BY migration_job_id, source_repository_name
        """.formatted(parameters(jobIds.size())), repositoryRowMapper, jobIds.toArray());
  }

  public Optional<RepositoryDataMigrationRepositoryRecord> findRepositoryJob(long repositoryJobId) {
    return jdbcTemplate.query("""
        SELECT *
        FROM repository_data_migration_repository
        WHERE id = ?
        """, repositoryRowMapper, repositoryJobId).stream().findFirst();
  }

  @Transactional(propagation = Propagation.MANDATORY)
  public Optional<RepositoryDataMigrationRepositoryRecord> claimRepositoryForDiscovery(int leaseSeconds) {
    return claimRepositoryForDiscovery(null, leaseSeconds);
  }

  @Transactional(propagation = Propagation.MANDATORY)
  public Optional<RepositoryDataMigrationRepositoryRecord> claimRepositoryForDiscovery(
      Long migrationJobId,
      int leaseSeconds) {
    List<Object> args = new ArrayList<>();
    args.add(REPOSITORY_DISCOVERING);
    args.add(leaseSeconds);
    String jobPredicate = "";
    if (migrationJobId != null) {
      jobPredicate = "  AND migration_job_id = ?\n";
      args.add(migrationJobId);
    }
    List<RepositoryDataMigrationRepositoryRecord> rows = jdbcTemplate.query("""
        SELECT *
        FROM repository_data_migration_repository
        WHERE status = ?
          AND (claimed_at IS NULL OR claimed_at < %s)
        """.formatted(migrationDialect.leaseCutoff()) + jobPredicate + """
        ORDER BY id
        LIMIT 1
        FOR UPDATE SKIP LOCKED
        """, repositoryRowMapper, args.toArray());
    if (rows.isEmpty()) {
      return Optional.empty();
    }
    RepositoryDataMigrationRepositoryRecord row = rows.get(0);
    jdbcTemplate.update("""
        UPDATE repository_data_migration_repository
        SET claimed_at = %s
        WHERE id = ?
        """.formatted(migrationDialect.leaseNow()), row.id());
    return Optional.of(row);
  }

  public Map<ByteBuffer, TargetAssetRef> findTargetAssetsByPathHash(
      long targetRepositoryId,
      Collection<byte[]> pathHashes) {
    List<byte[]> hashes = pathHashes.stream()
        .filter(hash -> hash != null && hash.length > 0)
        .toList();
    if (hashes.isEmpty()) {
      return Map.of();
    }
    String placeholders = parameters(hashes.size());
    List<Object> args = new ArrayList<>(hashes.size() + 1);
    args.add(targetRepositoryId);
    args.addAll(hashes);
    List<Map<String, Object>> rows = jdbcTemplate.queryForList("""
        SELECT id, component_id, asset_blob_id, path_hash
        FROM asset
        WHERE repository_id = ?
          AND path_hash IN (
        """ + placeholders + """
          )
        """, args.toArray());
    LinkedHashMap<ByteBuffer, TargetAssetRef> refs = new LinkedHashMap<>();
    for (Map<String, Object> row : rows) {
      byte[] hash = (byte[]) row.get("path_hash");
      refs.put(ByteBuffer.wrap(hash), new TargetAssetRef(
          nullableNumber(row.get("component_id")),
          ((Number) row.get("id")).longValue(),
          nullableNumber(row.get("asset_blob_id"))));
    }
    return refs;
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public Map<ByteBuffer, TargetAssetRef> findMatchingTargetAssets(
      long targetRepositoryId, Map<ByteBuffer, ExpectedContent> expected) {
    if (expected.isEmpty()) return Map.of();
    List<Object> args = new ArrayList<>(expected.size() + 1);
    args.add(targetRepositoryId);
    expected.keySet().forEach(hash -> args.add(hash.array()));
    Map<ByteBuffer, TargetAssetRef> matches = new LinkedHashMap<>();
    jdbcTemplate.query("""
        SELECT a.id, a.component_id, a.asset_blob_id, a.path_hash, b.sha256, b.size
        FROM asset a
        JOIN asset_blob b ON b.id = a.asset_blob_id AND b.size = a.size
        JOIN repository r ON r.id = a.repository_id AND r.blob_store_id = b.blob_store_id
        WHERE a.repository_id = ? AND a.path_hash IN (%s)
          AND b.deleted_at IS NULL AND b.delete_claimed_at IS NULL
        FOR SHARE OF a, b
        """.formatted(parameters(expected.size())), rs -> {
      ByteBuffer path = ByteBuffer.wrap(rs.getBytes("path_hash"));
      ExpectedContent source = expected.get(path);
      if (source.size() == rs.getLong("size") && source.sha256().equalsIgnoreCase(rs.getString("sha256"))) {
        matches.put(path, new TargetAssetRef(nullableLong(rs, "component_id"), rs.getLong("id"),
            rs.getLong("asset_blob_id")));
      }
    }, args.toArray());
    return matches;
  }

  public void upsertDiscoveredAssets(
      long repositoryJobId,
      List<RepositoryDataMigrationAssetRecord> assets,
      Map<ByteBuffer, TargetAssetRef> existingTargets) {
    if (assets == null || assets.isEmpty()) {
      return;
    }
    Map<ByteBuffer, TargetAssetRef> targetRefs = existingTargets == null ? Map.of() : existingTargets;
    Instant migratedAt = Instant.now();
    List<MigrationPersistenceDialect.DiscoveredAsset> commands = assets.stream()
        .map(record -> {
          byte[] pathHash = sourcePathHash(record);
          TargetAssetRef target = targetRefs.get(ByteBuffer.wrap(pathHash));
          return new MigrationPersistenceDialect.DiscoveredAsset(
              repositoryJobId,
              record.sourceAssetId(),
              record.sourceComponentId(),
              record.sourcePath(),
              pathHash,
              EnumColumns.write(record.format()),
              record.namespace(),
              record.name(),
              record.version(),
              record.assetKind(),
              record.contentType(),
              record.size(),
              record.sourceBlobRef(),
              nullableTimestamp(record.sourceLastUpdatedAt()),
              nullableTimestamp(record.sourceLastDownloadedAt()),
              nullableTimestamp(record.sourceBlobCreatedAt()),
              nullableTimestamp(record.sourceBlobUpdatedAt()),
              record.sourceCreatedBy(),
              record.sourceCreatedByIp(),
              target == null ? ASSET_PENDING : ASSET_MIGRATED,
              nullableTimestamp(target == null ? null : migratedAt),
              target == null ? null : target.componentId(),
              target == null ? null : target.assetId(),
              target == null ? null : target.assetBlobId(),
              jsonColumns.write(record.metadata()));
        })
        .toList();
    migrationDialect.upsertDiscoveredAssets(jdbcTemplate, commands);
  }

  private static byte[] sourcePathHash(RepositoryDataMigrationAssetRecord record) {
    byte[] hash = record.sourcePathHash();
    if (hash != null && hash.length > 0) {
      return hash;
    }
    return HashColumns.pathHash(record.sourcePath());
  }

  @Override
  @Transactional
  public boolean storeDiscoveryPage(long repositoryJobId, String expectedCursor, String nextCursor,
      boolean complete, boolean release, List<RepositoryDataMigrationAssetRecord> assets,
      Map<ByteBuffer, TargetAssetRef> existingTargets) {
    // The source HTTP request ran outside this transaction. Never apply a stale response.
    if (!lockDiscoveryCursor(repositoryJobId, expectedCursor)) return false;
    if (complete) {
      upsertDiscoveredAssets(repositoryJobId, assets, existingTargets);
      finishDiscoveryPage(repositoryJobId, nextCursor, true);
      return true;
    }

    // Count actual changes to this page's keys. A replay, or an existing target,
    // must not inflate progress. Reconcile the whole repository only on the last page.
    List<byte[]> hashes = assets.stream().map(JdbcRepositoryDataMigrationDao::sourcePathHash).toList();
    var before = pageCounts(repositoryJobId, hashes);
    upsertDiscoveredAssets(repositoryJobId, assets, existingTargets);
    var after = pageCounts(repositoryJobId, hashes);
    jdbcTemplate.update("""
        UPDATE repository_data_migration_repository
        SET cursor_path = ?, last_error = NULL,
            claimed_at = CASE WHEN ? THEN NULL ELSE %s END,
            discovered_assets = discovered_assets + ?, migrated_assets = migrated_assets + ?,
            failed_assets = failed_assets + ?
        WHERE id = ?
        """.formatted(migrationDialect.leaseNow()), nextCursor, release, after.total - before.total, after.migrated - before.migrated,
        after.failed - before.failed, repositoryJobId);
    return true;
  }

  private boolean lockDiscoveryCursor(long id, String expectedCursor) {
    var cursors = jdbcTemplate.queryForList("""
        SELECT cursor_path FROM repository_data_migration_repository
        WHERE id = ? AND status = 'discovering' FOR UPDATE
        """, String.class, id);
    return !cursors.isEmpty() && java.util.Objects.equals(expectedCursor, cursors.getFirst());
  }

  private record PageCounts(long total, long migrated, long failed) {}

  private PageCounts pageCounts(long id, List<byte[]> hashes) {
    if (hashes.isEmpty()) return new PageCounts(0, 0, 0);
    List<Object> args = new ArrayList<>(hashes.size() + 1);
    args.add(id);
    args.addAll(hashes);
    return jdbcTemplate.queryForObject("""
        SELECT COUNT(*), COUNT(CASE WHEN status = 'migrated' THEN 1 END),
               COUNT(CASE WHEN status = 'failed' THEN 1 END)
        FROM repository_data_migration_asset
        WHERE repository_job_id = ? AND source_path_hash IN (%s)
        """.formatted(parameters(hashes.size())), (rs, n) ->
        new PageCounts(rs.getLong(1), rs.getLong(2), rs.getLong(3)), args.toArray());
  }

  public void finishDiscoveryPage(long repositoryJobId, String nextCursor, boolean complete) {
    Map<String, Long> counts = assetStatusCounts(repositoryJobId);
    long total = counts.values().stream().mapToLong(Long::longValue).sum();
    long migrated = counts.getOrDefault(ASSET_MIGRATED, 0L);
    long failed = counts.getOrDefault(ASSET_FAILED, 0L);
    long pending = counts.getOrDefault(ASSET_PENDING, 0L);
    long migrating = counts.getOrDefault(ASSET_MIGRATING, 0L);
    String status = discoveryStatus(complete, total, pending, migrating, failed);
    jdbcTemplate.update("""
        UPDATE repository_data_migration_repository
        SET cursor_path = ?, status = ?, claimed_at = NULL, last_error = NULL,
            discovered_assets = ?, total_assets = CASE WHEN ? THEN ? ELSE total_assets END,
            migrated_assets = ?, failed_assets = ?,
            finished_at = CASE WHEN ? IN (?, ?) THEN CURRENT_TIMESTAMP ELSE NULL END
        WHERE id = ?
        """,
        nextCursor,
        status,
        total,
        complete,
        complete ? total : 0,
        migrated,
        failed,
        status,
        REPOSITORY_FINISHED,
        REPOSITORY_FINISHED_WITH_FAILURES,
        repositoryJobId);
  }

  private static String discoveryStatus(
      boolean complete,
      long total,
      long pending,
      long migrating,
      long failed) {
    if (!complete) {
      return REPOSITORY_DISCOVERING;
    }
    if (total == 0 || (pending == 0 && migrating == 0)) {
      return failed == 0 ? REPOSITORY_FINISHED : REPOSITORY_FINISHED_WITH_FAILURES;
    }
    return REPOSITORY_READY;
  }

  @Transactional
  public void markDiscoveryFailure(long repositoryJobId, String expectedCursor, String error) {
    if (!lockDiscoveryCursor(repositoryJobId, expectedCursor)) return;
    jdbcTemplate.update("""
        UPDATE repository_data_migration_repository
        SET claimed_at = %s, last_error = ?
        WHERE id = ?
        """.formatted(migrationDialect.leaseNow()), truncate(error), repositoryJobId);
  }

  @Transactional(propagation = Propagation.MANDATORY)
  public List<AssetClaim> claimAssetsForMigration(int limit, int maxAttempts, int leaseSeconds) {
    return claimAssetsForMigration(null, limit, maxAttempts, leaseSeconds);
  }

  @Transactional(propagation = Propagation.MANDATORY)
  public List<AssetClaim> claimAssetsForMigration(Long migrationJobId, int limit, int maxAttempts, int leaseSeconds) {
    int batchSize = Math.max(1, limit);
    String enabled = jsonColumns.extractText("mj.options_json", "packageMigrationEnabled");
    List<Long> repositories = jdbcTemplate.queryForList("""
        SELECT r.id
        FROM repository_data_migration_repository r
        JOIN migration_job mj ON mj.id = r.migration_job_id
        WHERE r.status IN ('ready', 'migrating') AND %s = 'true'
        """.formatted(enabled) + (migrationJobId == null ? "" : " AND r.migration_job_id = ?"),
        Long.class, migrationJobId == null ? new Object[0] : new Object[] {migrationJobId});

    // Read only candidate IDs first. Another replica can claim them between the two reads.
    // Recheck eligibility under the asset lock and walk past any locked or stale IDs.
    List<AssetClaim> claims = new ArrayList<>();
    long after = 0;
    while (claims.size() < batchSize) {
      int remaining = batchSize - claims.size();
      List<Long> ids = candidateIds(repositories, after, remaining, maxAttempts, leaseSeconds);
      if (ids.isEmpty()) break;
      claims.addAll(lockAssets(ids, maxAttempts, leaseSeconds, enabled));
      if (ids.size() < remaining) break;
      after = ids.getLast();
    }
    if (claims.isEmpty()) return claims;

    // Only the first batch needs a repository state transition. Do not wait for a
    // concurrent first batch holding the same ready row.
    List<Long> parents = claims.stream().map(c -> c.asset().repositoryJobId()).distinct().toList();
    List<Long> ready = jdbcTemplate.queryForList("""
        SELECT id FROM repository_data_migration_repository
        WHERE id IN (%s) AND status = 'ready' ORDER BY id FOR UPDATE SKIP LOCKED
        """.formatted(parameters(parents.size())), Long.class, parents.toArray());
    if (!ready.isEmpty()) {
      jdbcTemplate.update("""
          UPDATE repository_data_migration_repository SET status = 'migrating' WHERE id IN (%s)
          """.formatted(parameters(ready.size())), ready.toArray());
    }
    return claims;
  }

  private List<AssetClaim> lockAssets(List<Long> ids, int maxAttempts, int leaseSeconds, String enabled) {
    List<Object> args = new ArrayList<>(ids);
    args.add(maxAttempts);
    args.add(leaseSeconds);
    List<AssetClaim> locked = jdbcTemplate.query("""
        SELECT a.*, r.migration_job_id, r.source_repository_name, r.target_repository_name,
               r.target_repository_id, r.format AS repository_format,
               mj.source_data_path, mj.options_json AS job_options_json, %s AS claim_time
        FROM repository_data_migration_asset a
        JOIN repository_data_migration_repository r ON r.id = a.repository_job_id
        JOIN migration_job mj ON mj.id = r.migration_job_id
        WHERE a.id IN (%s)
          AND r.status IN ('ready', 'migrating') AND %s = 'true'
          AND ((a.status = 'pending' AND a.attempts < ?) OR a.status = 'migrating')
          AND (a.claimed_at IS NULL OR GREATEST(a.claimed_at, a.updated_at) < %s)
        ORDER BY a.id
        FOR UPDATE OF a SKIP LOCKED
        """.formatted(migrationDialect.leaseNow(), parameters(ids.size()), enabled, migrationDialect.leaseCutoff()),
        assetClaimRowMapper, args.toArray());
    // A replica can stop after taking its last attempt. Once that lease expires
    // it must become retryable through Retry failed, never remain in flight forever.
    var claimable = new ArrayList<AssetClaim>(locked.size());
    for (AssetClaim claim : locked) {
      var asset = claim.asset();
      if (asset.attempts() < maxAttempts) {
        claimable.add(claim);
      } else {
        jdbcTemplate.update("""
            UPDATE repository_data_migration_asset
            SET status = 'failed', claimed_at = NULL, last_error = ?
            WHERE id = ?
            """, "Final migration attempt expired before completion", asset.id());
        recordCompletion(asset.repositoryJobId(), true);
      }
    }
    if (!claimable.isEmpty()) {
      // The statement timestamp is shared by all rows in this window, even when the
      // application nodes have different clocks. Retries can reset the attempt count.
      List<Object> updates = new ArrayList<>();
      updates.add(nullableTimestamp(claimable.getFirst().claimedAt()));
      for (AssetClaim claim : claimable) updates.add(claim.asset().id());
      jdbcTemplate.update("""
          UPDATE repository_data_migration_asset
          SET status = 'migrating', attempts = attempts + 1, claimed_at = ?, updated_at = %s
          WHERE id IN (%s)
          """.formatted(migrationDialect.leaseNow(), parameters(claimable.size())), updates.toArray());
    }
    return claimable;
  }

  private List<Long> candidateIds(
      List<Long> repositories, long after, int limit, int maxAttempts, int leaseSeconds) {
    // Seek each (repository_job_id, status, id) range separately. Equal range bounds
    // keep status in the requested ordering on PostgreSQL: status = ? ORDER BY id
    // can instead scan the primary key from the first already migrated asset.
    String range = """
        (SELECT id FROM repository_data_migration_asset
         WHERE repository_job_id = ? AND status BETWEEN ? AND ? AND id > ?
           AND (attempts < ? OR status = 'migrating')
           AND (claimed_at IS NULL OR GREATEST(claimed_at, updated_at) < %s)
         ORDER BY status, id LIMIT ?)
        """.formatted(migrationDialect.leaseCutoff());
    // Cap statement size for large jobs. Only the global first 'limit' IDs can win.
    List<Long> ids = new ArrayList<>();
    for (int i = 0; i < repositories.size(); i += REPOSITORIES_PER_QUERY) {
      List<Long> group = repositories.subList(i, Math.min(i + REPOSITORIES_PER_QUERY, repositories.size()));
      List<Object> args = new ArrayList<>();
      for (long repository : group) {
        for (String status : List.of(ASSET_PENDING, ASSET_MIGRATING)) {
          Collections.addAll(args, repository, status, status, after, maxAttempts, leaseSeconds, limit);
        }
      }
      args.add(limit);
      String branches = String.join(" UNION ALL ", Collections.nCopies(group.size() * 2, range));
      ids.addAll(jdbcTemplate.queryForList(
          "SELECT id FROM (" + branches + ") candidates ORDER BY id LIMIT ?", Long.class, args.toArray()));
      // Even an exact-size merge needs global ordering for the refill cursor.
      if (i > 0) ids.sort(Long::compare);
      if (ids.size() > limit) ids.subList(limit, ids.size()).clear();
    }
    return ids;
  }

  private static String parameters(int size) {
    return String.join(",", Collections.nCopies(size, "?"));
  }

  // Keep claimed_at stable as the ownership token. A late heartbeat cannot extend a new attempt.
  @Override
  @Transactional
  public void renewAssetClaims(Collection<AssetClaim> claims) {
    jdbcTemplate.batchUpdate("""
        UPDATE repository_data_migration_asset SET updated_at = %s
        WHERE id = ? AND status = 'migrating' AND attempts = ? AND claimed_at = ?
        """.formatted(migrationDialect.leaseNow()), claims.stream().map(claim -> new Object[] {
            claim.asset().id(), claim.asset().attempts() + 1, nullableTimestamp(claim.claimedAt())
        }).toList());
  }

  // A claim carries the pre-increment attempt count. Only the owner of that attempt
  // may finish it, and the counter update must commit with the asset transition.
  @Transactional
  public boolean markAssetMigrated(AssetClaim claim,
      Long targetComponentId, Long targetAssetId, Long targetAssetBlobId) {
    var asset = claim.asset();
    int changed = jdbcTemplate.update("""
        UPDATE repository_data_migration_asset
        SET status = 'migrated', claimed_at = NULL, migrated_at = CURRENT_TIMESTAMP,
            target_component_id = ?, target_asset_id = ?, target_asset_blob_id = ?,
            last_error = NULL
        WHERE id = ? AND repository_job_id = ? AND status = 'migrating' AND attempts = ? AND claimed_at = ?
        """, targetComponentId, targetAssetId, targetAssetBlobId,
        asset.id(), asset.repositoryJobId(), asset.attempts() + 1, nullableTimestamp(claim.claimedAt()));
    if (changed == 1) recordCompletion(asset.repositoryJobId(), false);
    return changed == 1;
  }

  @Override
  public int retargetMigratedAsset(
      long repositoryJobId,
      String sourcePath,
      Long targetComponentId,
      long targetAssetId,
      long targetAssetBlobId) {
    return jdbcTemplate.update("""
        UPDATE repository_data_migration_asset
        SET target_component_id = ?, target_asset_id = ?, target_asset_blob_id = ?,
            updated_at = CURRENT_TIMESTAMP
        WHERE repository_job_id = ? AND source_path_hash = ? AND source_path = ?
        """, targetComponentId, targetAssetId, targetAssetBlobId, repositoryJobId,
        com.github.klboke.kkrepo.persistence.jdbc.api.PersistenceHashes.pathHash(sourcePath),
        sourcePath);
  }

  @Transactional
  public void markAssetFailed(AssetClaim claim, int maxAttempts, String error) {
    var asset = claim.asset();
    int attempt = asset.attempts() + 1;
    boolean failed = attempt >= maxAttempts;
    int changed = jdbcTemplate.update("""
        UPDATE repository_data_migration_asset
        SET status = ?, claimed_at = CASE WHEN ? THEN NULL ELSE %s END, updated_at = %s, last_error = ?
        WHERE id = ? AND repository_job_id = ? AND status = 'migrating' AND attempts = ? AND claimed_at = ?
        """.formatted(migrationDialect.leaseNow(), migrationDialect.leaseNow()),
        failed ? ASSET_FAILED : ASSET_PENDING, failed, truncate(error),
        asset.id(), asset.repositoryJobId(), attempt, nullableTimestamp(claim.claimedAt()));
    if (changed == 1 && failed) recordCompletion(asset.repositoryJobId(), true);
  }

  private void recordCompletion(long repositoryJobId, boolean failed) {
    jdbcTemplate.update("""
        UPDATE repository_data_migration_repository
        SET migrated_assets = migrated_assets + ?, failed_assets = failed_assets + ?
        WHERE id = ?
        """, failed ? 0 : 1, failed ? 1 : 0, repositoryJobId);
  }

  @Transactional
  public int retryFailedAssets(long migrationJobId) {
    List<Long> repositoryJobIds = jdbcTemplate.queryForList("""
        SELECT DISTINCT r.id
        FROM repository_data_migration_repository r
        JOIN repository_data_migration_asset a ON a.repository_job_id = r.id
        WHERE r.migration_job_id = ?
          AND a.status = ?
        ORDER BY r.id
        """, Long.class, migrationJobId, ASSET_FAILED);
    int updated = 0;
    for (long repositoryJobId : repositoryJobIds) {
      int reset = jdbcTemplate.update("""
          UPDATE repository_data_migration_asset
          SET status = ?, attempts = 0, claimed_at = NULL, last_error = NULL,
              migrated_at = NULL, target_component_id = NULL, target_asset_id = NULL, target_asset_blob_id = NULL
          WHERE status = ? AND repository_job_id = ?
          """, ASSET_PENDING, ASSET_FAILED, repositoryJobId);
      if (reset > 0) {
        updated += reset;
        // The error of the last attempt is not the state of the new one. The new counters also end a check that runs,
        // because it did not see these files.
        jdbcTemplate.update("UPDATE repository_data_migration_repository SET last_error = NULL WHERE id = ?", repositoryJobId);
        reconcileRepositoryProgress(repositoryJobId);
      }
    }
    return updated;
  }

  @Transactional
  public void refreshRepositoryProgress(long repositoryJobId) {
    // Completed assets already updated the counters. Check for outstanding work
    // with the (repository_job_id, status, id) index instead of counting every row.
    if (!hasOutstandingAssets(repositoryJobId)) {
      reconcileRepositoryProgress(repositoryJobId);
    }
  }

  private boolean hasOutstandingAssets(long repositoryJobId) {
    // Use the same bounded index range as candidateIds. A two-status IN filter
    // can walk all completed rows in this repository before finding the first hit.
    // One statement sees one snapshot: an asset can change from migrating to pending between two of them.
    String range = """
        (SELECT id FROM repository_data_migration_asset
         WHERE repository_job_id = ? AND status BETWEEN ? AND ?
         ORDER BY status, id LIMIT 1)
        """;
    return !jdbcTemplate.queryForList(range + " UNION ALL " + range, Long.class,
        repositoryJobId, ASSET_PENDING, ASSET_PENDING, repositoryJobId, ASSET_MIGRATING, ASSET_MIGRATING).isEmpty();
  }

  @Override
  public List<String> listYumMavenMetadataPaths(long repositoryJobId) {
    return jdbcTemplate.queryForList("""
        SELECT source_path FROM repository_data_migration_asset
        WHERE repository_job_id = ? AND source_path LIKE '%maven-metadata.xml%'
        """, String.class, repositoryJobId);
  }

  private String firstAssetFailure(long repositoryJobId) {
    return jdbcTemplate.query("""
        SELECT source_path, last_error FROM repository_data_migration_asset
        WHERE repository_job_id = ? AND status = ? ORDER BY id LIMIT 1
        """, (rs, rowNum) -> rs.getString("source_path") + ": " + rs.getString("last_error"),
        repositoryJobId, ASSET_FAILED).stream().findFirst().orElse(null);
  }

  @Override
  @Transactional
  public Optional<Instant> claimVerification(long repositoryJobId, int leaseSeconds) {
    // Discovery does not use the claim of a repository that is ready or migrating. Look for open assets under the
    // lock: a retry takes the lock after it opens its assets, and then ends this check.
    boolean available = !jdbcTemplate.queryForList("""
        SELECT id FROM repository_data_migration_repository
        WHERE id = ? AND status IN (?, ?) AND (claimed_at IS NULL OR claimed_at < %s)
        FOR UPDATE
        """.formatted(migrationDialect.leaseCutoff()), Long.class,
        repositoryJobId, REPOSITORY_READY, REPOSITORY_MIGRATING, leaseSeconds).isEmpty();
    if (!available || hasOutstandingAssets(repositoryJobId)) return Optional.empty();
    jdbcTemplate.update("""
        UPDATE repository_data_migration_repository SET claimed_at = %s, last_error = NULL WHERE id = ?
        """.formatted(migrationDialect.leaseNow()), repositoryJobId);
    return verificationClaim(repositoryJobId);
  }

  @Override
  @Transactional
  public Optional<Instant> renewVerification(long repositoryJobId, Instant claimedAt) {
    int renewed = jdbcTemplate.update("""
        UPDATE repository_data_migration_repository SET claimed_at = %s WHERE id = ? AND claimed_at = ?
        """.formatted(migrationDialect.leaseNow()), repositoryJobId, nullableTimestamp(claimedAt));
    return renewed == 1 ? verificationClaim(repositoryJobId) : Optional.empty();
  }

  /** Reads the claim that this transaction wrote. Its row is locked. */
  private Optional<Instant> verificationClaim(long repositoryJobId) {
    return jdbcTemplate.query("SELECT claimed_at FROM repository_data_migration_repository WHERE id = ?",
        (rs, rowNum) -> nullableInstant(rs, "claimed_at"), repositoryJobId).stream().findFirst();
  }

  @Override
  public Set<Long> findVerifyingRepositories(Collection<Long> repositoryJobIds, int leaseSeconds) {
    if (repositoryJobIds.isEmpty()) return Set.of();
    List<Object> args = new ArrayList<>(repositoryJobIds);
    Collections.addAll(args, REPOSITORY_READY, REPOSITORY_MIGRATING, leaseSeconds);
    return Set.copyOf(jdbcTemplate.queryForList("""
        SELECT id FROM repository_data_migration_repository
        WHERE id IN (%s) AND status IN (?, ?) AND claimed_at >= %s
        """.formatted(parameters(repositoryJobIds.size()), migrationDialect.leaseCutoff()), Long.class, args.toArray()));
  }

  @Override
  @Transactional
  public boolean endVerification(
      long repositoryJobId, Instant claimedAt, Map<String, String> failedFiles, String error) {
    int ended = jdbcTemplate.update("""
        UPDATE repository_data_migration_repository SET last_error = ?, claimed_at = NULL WHERE id = ? AND claimed_at = ?
        """, truncate(error), repositoryJobId, nullableTimestamp(claimedAt));
    if (ended == 0) return false;
    failedFiles.forEach((path, failure) -> failMigratedAsset(repositoryJobId, path, failure));
    if (error == null) {
      // The failure can also be from a download or an earlier check.
      jdbcTemplate.update("UPDATE repository_data_migration_repository SET last_error = ? WHERE id = ?",
          truncate(firstAssetFailure(repositoryJobId)), repositoryJobId);
      refreshRepositoryProgress(repositoryJobId);
    }
    return true;
  }

  @Override
  public int retargetYumMavenMetadata(long repositoryJobId, Collection<String> paths) {
    if (paths.isEmpty()) return 0;
    List<Object> args = new ArrayList<>();
    args.add(repositoryJobId);
    paths.forEach(path -> args.add(HashColumns.pathHash(path)));
    return jdbcTemplate.update("""
        UPDATE repository_data_migration_asset
        SET target_asset_blob_id = (SELECT a.asset_blob_id FROM asset a WHERE a.id = target_asset_id)
        WHERE repository_job_id = ? AND status = 'migrated' AND source_path_hash IN (%s)
          AND EXISTS (SELECT 1 FROM asset a WHERE a.id = target_asset_id AND a.asset_blob_id IS NOT NULL
            AND (target_asset_blob_id IS NULL OR a.asset_blob_id <> target_asset_blob_id))
        """.formatted(parameters(paths.size())), args.toArray());
  }

  @Override
  public boolean reopenFinishedRepository(long repositoryJobId) {
    return jdbcTemplate.update("""
        UPDATE repository_data_migration_repository SET status = ?, finished_at = NULL, last_error = NULL
        WHERE id = ? AND status IN (?, ?)
        """, REPOSITORY_MIGRATING, repositoryJobId, REPOSITORY_FINISHED, REPOSITORY_FINISHED_WITH_FAILURES) == 1;
  }

  private void failMigratedAsset(long repositoryJobId, String sourcePath, String error) {
    int changed = jdbcTemplate.update("""
        UPDATE repository_data_migration_asset SET status = 'failed', last_error = ?
        WHERE repository_job_id = ? AND source_path_hash = ? AND status = 'migrated'
        """, truncate(error), repositoryJobId, HashColumns.pathHash(sourcePath));
    if (changed == 1) {
      jdbcTemplate.update("""
          UPDATE repository_data_migration_repository
          SET migrated_assets = migrated_assets - 1, failed_assets = failed_assets + 1
          WHERE id = ? AND migrated_assets > 0
          """, repositoryJobId);
    }
  }

  private void reconcileRepositoryProgress(long repositoryJobId) {
    // Recount on drain and manual retry. Serialize with completion increments so
    // a concurrent count cannot overwrite a delta. This also repairs older jobs.
    jdbcTemplate.queryForObject("""
        SELECT id FROM repository_data_migration_repository WHERE id = ? FOR UPDATE
        """, Long.class, repositoryJobId);
    Map<String, Long> counts = assetStatusCounts(repositoryJobId);
    long total = counts.values().stream().mapToLong(Long::longValue).sum();
    long migrated = counts.getOrDefault(ASSET_MIGRATED, 0L);
    long failed = counts.getOrDefault(ASSET_FAILED, 0L);
    long pending = counts.getOrDefault(ASSET_PENDING, 0L);
    long migrating = counts.getOrDefault(ASSET_MIGRATING, 0L);
    String status = pending == 0 && migrating == 0
        ? failed == 0 ? REPOSITORY_FINISHED : REPOSITORY_FINISHED_WITH_FAILURES
        : REPOSITORY_MIGRATING;
    jdbcTemplate.update("""
        UPDATE repository_data_migration_repository
        SET status = ?, total_assets = ?, discovered_assets = ?, migrated_assets = ?,
            failed_assets = ?, claimed_at = NULL,
            finished_at = CASE WHEN ? IN (?, ?) THEN CURRENT_TIMESTAMP ELSE NULL END
        WHERE id = ?
          AND status IN (?, ?, ?, ?)
        """,
        status,
        total,
        total,
        migrated,
        failed,
        status,
        REPOSITORY_FINISHED,
        REPOSITORY_FINISHED_WITH_FAILURES,
        repositoryJobId,
        REPOSITORY_READY,
        REPOSITORY_MIGRATING,
        REPOSITORY_FINISHED_WITH_FAILURES,
        REPOSITORY_FINISHED);
  }

  @Override
  public void lockMigrationJob(long migrationJobId) {
    // On PostgreSQL, FOR UPDATE also blocks the foreign key checks of the repositories of this job. An update does not.
    jdbcTemplate.update("UPDATE migration_job SET status = status WHERE id = ?", migrationJobId);
  }

  public void updateMigrationJobSummary(long migrationJobId, String status, Map<String, Object> summary) {
    jdbcTemplate.update("""
        UPDATE migration_job
        SET status = ?, summary_json = ?,
            finished_at = CASE WHEN ? = 'running' THEN NULL ELSE CURRENT_TIMESTAMP END
        WHERE id = ?
        """, status, jsonColumns.parameter(summary), status, migrationJobId);
  }

  public void setPackageMigrationEnabled(long migrationJobId, boolean enabled) {
    String sql = "UPDATE migration_job SET options_json = "
        + jsonColumns.setBoolean("options_json", enabled, "packageMigrationEnabled")
        + " WHERE id = ?";
    jdbcTemplate.update(sql, migrationJobId);
  }

  public List<MigrationJobRecord> listRepositoryDataJobs(int limit) {
    String sql = """
        SELECT *
        FROM migration_job
        WHERE %s = 'repository-data'
        ORDER BY id DESC
        LIMIT ?
        """.formatted(jsonColumns.extractText("options_json", "scope"));
    return jdbcTemplate.query(sql, (rs, rowNum) -> new MigrationJobRecord(
            rs.getLong("id"),
            rs.getString("source_nexus_version"),
            rs.getString("source_data_path"),
            rs.getString("status"),
            jsonColumns.read(rs.getString("options_json")),
            jsonColumns.read(rs.getString("summary_json")),
            nullableInstant(rs, "started_at"),
            nullableInstant(rs, "finished_at")),
        Math.max(1, Math.min(limit, 100)));
  }

  private Map<String, Long> assetStatusCounts(long repositoryJobId) {
    List<Map<String, Object>> rows = jdbcTemplate.queryForList("""
        SELECT status, COUNT(*) AS count
        FROM repository_data_migration_asset
        WHERE repository_job_id = ?
        GROUP BY status
        """, repositoryJobId);
    LinkedHashMap<String, Long> counts = new LinkedHashMap<>();
    for (Map<String, Object> row : rows) {
      Object count = row.get("count");
      counts.put(String.valueOf(row.get("status")),
          count instanceof Number number ? number.longValue() : Long.parseLong(String.valueOf(count)));
    }
    return counts;
  }

  private static String truncate(String value) {
    if (value == null) {
      return null;
    }
    return value.length() <= 4000 ? value : value.substring(0, 4000);
  }

  private static Long nullableNumber(Object value) {
    return value instanceof Number number ? number.longValue() : null;
  }



}
