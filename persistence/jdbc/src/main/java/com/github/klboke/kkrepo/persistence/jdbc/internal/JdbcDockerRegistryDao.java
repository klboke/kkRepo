package com.github.klboke.kkrepo.persistence.jdbc.internal;

import static com.github.klboke.kkrepo.persistence.jdbc.internal.support.JdbcRows.nullableInstant;
import static com.github.klboke.kkrepo.persistence.jdbc.internal.support.JdbcRows.nullableLong;
import static com.github.klboke.kkrepo.persistence.jdbc.internal.support.JdbcRows.nullableTimestamp;

import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.persistence.jdbc.api.AssetPathFilter;
import com.github.klboke.kkrepo.persistence.jdbc.api.ComponentDao.ComponentSearchCursor;
import com.github.klboke.kkrepo.persistence.jdbc.api.ComponentDao.ComponentSearchRow;
import com.github.klboke.kkrepo.persistence.jdbc.api.DockerRegistryDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.DockerRegistryDao.BrowseImageRow;
import com.github.klboke.kkrepo.persistence.jdbc.api.DockerRegistryDao.BrowseReferenceRow;
import com.github.klboke.kkrepo.persistence.jdbc.api.DockerRegistryDao.CleanupManifestCandidate;
import com.github.klboke.kkrepo.persistence.jdbc.api.DockerRegistryDao.CleanupPolicyRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.DockerRegistryDao.CleanupTagCandidate;
import com.github.klboke.kkrepo.persistence.jdbc.api.DockerRegistryDao.DeletedManifest;
import com.github.klboke.kkrepo.persistence.jdbc.api.SecurityScanDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.docker.DockerManifestRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.docker.DockerManifestReferenceRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.docker.DockerTagRecord;
import com.github.klboke.kkrepo.persistence.jdbc.internal.support.HashColumns;
import com.github.klboke.kkrepo.persistence.jdbc.internal.support.JdbcInserts;
import com.github.klboke.kkrepo.persistence.jdbc.internal.support.JsonColumns;
import com.github.klboke.kkrepo.persistence.jdbc.internal.support.JdbcUpserts;
import com.github.klboke.kkrepo.persistence.jdbc.spi.DatabaseDialect;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Repository
public class JdbcDockerRegistryDao implements DockerRegistryDao {
  private static final int ASSET_ID_QUERY_BATCH_SIZE = 500;
  private static final int DIGEST_QUERY_BATCH_SIZE = 500;
  private static final String LIVE_DOCKER_BLOB = """
      FROM asset a
      JOIN asset_blob b ON b.id = a.asset_blob_id
      WHERE a.repository_id = ?
        AND a.format = 'docker'
        AND a.kind = 'BLOB'
        AND b.deleted_at IS NULL
      """;
  private final JdbcTemplate jdbcTemplate;
  private final JsonColumns jsonColumns;
  private final String referencedDigestSql;
  private final String legacyDigestsSql;
  private final RowMapper<DockerManifestRecord> manifestMapper;
  private final RowMapper<DockerTagRecord> tagMapper;
  private final RowMapper<DockerManifestReferenceRecord> referenceMapper;

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public void lockRepositoryForMutation(long repositoryId) {
    lockRepository(repositoryId, "FOR SHARE");
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public void lockRepositoryForCleanup(long repositoryId) {
    lockRepository(repositoryId, "FOR UPDATE");
  }

  private void lockRepository(long repositoryId, String mode) {
    if (jdbcTemplate.queryForList("SELECT id FROM repository WHERE id = ? " + mode,
        Long.class, repositoryId).isEmpty()) {
      throw new IllegalStateException("Docker repository no longer exists: " + repositoryId);
    }
  }

  @Override
  public Optional<CleanupRetentionBoundary> findCleanupRetentionBoundary(
      long repositoryId, String imageName, int retainCount) {
    if (retainCount <= 0) return Optional.empty();
    return jdbcTemplate.query("""
        SELECT m.id, m.updated_at FROM docker_manifest m
        WHERE m.repository_id = ? AND m.image_name_hash = ? AND m.deleted_at IS NULL
          AND EXISTS (SELECT 1 FROM docker_tag t WHERE t.manifest_id = m.id)
        ORDER BY m.updated_at DESC, m.id DESC
        LIMIT 1 OFFSET ?
        """, (rs, row) -> new CleanupRetentionBoundary(rs.getLong("id"),
            nullableInstant(rs, "updated_at")), repositoryId, hash(imageName), retainCount - 1)
        .stream().findFirst();
  }

  @Override
  public boolean hasLiveManifestReference(long repositoryId, String digest) {
    return !jdbcTemplate.queryForList("""
        SELECT r.manifest_id FROM docker_manifest_reference r
        JOIN docker_manifest parent ON parent.id = r.manifest_id
        WHERE r.repository_id = ? AND r.digest_hash = ? AND parent.deleted_at IS NULL
        LIMIT 1
        """, Long.class, repositoryId, hash(digest)).isEmpty();
  }

  public JdbcDockerRegistryDao(
      JdbcTemplate jdbcTemplate, JsonColumns jsonColumns, DatabaseDialect dialect) {
    this.jdbcTemplate = jdbcTemplate;
    this.jsonColumns = jsonColumns;
    this.legacyDigestsSql = "SELECT DISTINCT " + jsonColumns.extractText("a.attributes_json", "docker", "digest")
        + " " + LIVE_DOCKER_BLOB + " AND " + dialect.dockerDigestPrefix("a") + " IN (%s)";
    this.referencedDigestSql = """
        SELECT CASE
          WHEN EXISTS (SELECT 1 %s AND b.sha256 = ?) THEN TRUE
          WHEN EXISTS (
            SELECT 1 FROM docker_manifest
            WHERE repository_id = ? AND image_name_hash = ? AND digest_hash = ?
              AND deleted_at IS NULL
          ) THEN TRUE
          ELSE EXISTS (SELECT 1 %s AND %s = LEFT(?, 191) AND %s = ?)
        END
        """.formatted(LIVE_DOCKER_BLOB, LIVE_DOCKER_BLOB, dialect.dockerDigestPrefix("a"),
            jsonColumns.extractText("a.attributes_json", "docker", "digest"));
    this.manifestMapper = (rs, rowNum) -> new DockerManifestRecord(
        rs.getLong("id"),
        rs.getLong("repository_id"),
        rs.getString("image_name"),
        rs.getBytes("image_name_hash"),
        rs.getString("digest_algorithm"),
        rs.getString("digest"),
        rs.getBytes("digest_hash"),
        rs.getString("media_type"),
        rs.getString("artifact_type"),
        rs.getString("subject_digest"),
        rs.getBytes("subject_digest_hash"),
        rs.getLong("asset_id"),
        rs.getLong("size"),
        rs.getString("pushed_by"),
        rs.getString("pushed_by_ip"),
        nullableInstant(rs, "deleted_at"),
        jsonColumns.read(rs.getString("attributes_json")),
        nullableInstant(rs, "created_at"),
        nullableInstant(rs, "updated_at"));
    this.tagMapper = (rs, rowNum) -> new DockerTagRecord(
        rs.getLong("id"),
        rs.getLong("repository_id"),
        rs.getString("image_name"),
        rs.getBytes("image_name_hash"),
        rs.getString("tag"),
        rs.getBytes("tag_hash"),
        rs.getLong("manifest_id"),
        rs.getString("manifest_digest"),
        rs.getString("pushed_by"),
        rs.getString("pushed_by_ip"),
        nullableInstant(rs, "created_at"),
        nullableInstant(rs, "updated_at"));
    this.referenceMapper = (rs, rowNum) -> new DockerManifestReferenceRecord(
        rs.getLong("id"),
        rs.getLong("manifest_id"),
        rs.getLong("repository_id"),
        rs.getString("image_name"),
        rs.getString("digest"),
        rs.getBytes("digest_hash"),
        rs.getString("reference_kind"),
        rs.getString("media_type"),
        rs.getObject("size") == null ? null : rs.getLong("size"),
        jsonColumns.read(rs.getString("platform_json")),
        jsonColumns.read(rs.getString("annotations_json")));
  }

  public Optional<DockerManifestRecord> findManifestByDigest(
      long repositoryId, String imageName, String digest) {
    return jdbcTemplate.query("""
        SELECT *
        FROM docker_manifest
        WHERE repository_id = ?
          AND image_name_hash = ?
          AND digest_hash = ?
          AND deleted_at IS NULL
        """, manifestMapper, repositoryId, hash(imageName), hash(digest)).stream().findFirst();
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public Optional<DockerManifestRecord> findManifestByDigestForUpdate(
      long repositoryId, String imageName, String digest) {
    return jdbcTemplate.query("""
        SELECT *
        FROM docker_manifest
        WHERE repository_id = ?
          AND image_name_hash = ?
          AND digest_hash = ?
          AND deleted_at IS NULL
        FOR UPDATE
        """, manifestMapper, repositoryId, hash(imageName), hash(digest)).stream().findFirst();
  }

  public Optional<DockerManifestRecord> findManifestByTag(
      long repositoryId, String imageName, String tag) {
    return jdbcTemplate.query("""
        SELECT m.*
        FROM docker_tag t
        JOIN docker_manifest m ON m.id = t.manifest_id
        WHERE t.repository_id = ?
          AND t.image_name_hash = ?
          AND t.tag_hash = ?
          AND m.deleted_at IS NULL
        """, manifestMapper, repositoryId, hash(imageName), hash(tag)).stream().findFirst();
  }

  public Optional<DockerManifestRecord> findManifestByReference(
      long repositoryId, String imageName, String reference) {
    if (reference != null && reference.contains(":")) {
      Optional<DockerManifestRecord> byDigest = findManifestByDigest(repositoryId, imageName, reference);
      if (byDigest.isPresent()) {
        return byDigest;
      }
    }
    return findManifestByTag(repositoryId, imageName, reference);
  }

  public Map<Long, DockerManifestRecord> findManifestsByAssetIds(Collection<Long> assetIds) {
    if (assetIds == null || assetIds.isEmpty()) {
      return Map.of();
    }
    List<Long> ids = assetIds.stream().filter(id -> id != null).distinct().toList();
    if (ids.isEmpty()) {
      return Map.of();
    }
    Map<Long, DockerManifestRecord> byAssetId = new LinkedHashMap<>();
    for (int start = 0; start < ids.size(); start += ASSET_ID_QUERY_BATCH_SIZE) {
      List<Long> batch = ids.subList(
          start, Math.min(ids.size(), start + ASSET_ID_QUERY_BATCH_SIZE));
      jdbcTemplate.query("""
          SELECT *
          FROM docker_manifest
          WHERE asset_id IN (""" + placeholders(batch.size()) + """
            )
            AND deleted_at IS NULL
          """, manifestMapper, batch.toArray())
          .forEach(row -> byAssetId.put(row.assetId(), row));
    }
    return byAssetId;
  }

  @Transactional(propagation = Propagation.MANDATORY)
  public DockerManifestRecord upsertManifest(DockerManifestRecord record) {
    OptionalLong inserted = tryInsertManifest(record);
    if (inserted.isPresent()) {
      return findManifestById(inserted.getAsLong()).orElseThrow();
    }
    jdbcTemplate.update("""
        UPDATE docker_manifest
        SET media_type = ?, artifact_type = ?, subject_digest = ?, subject_digest_hash = ?,
            asset_id = ?, size = ?, pushed_by = ?, pushed_by_ip = ?, deleted_at = NULL,
            attributes_json = ?, updated_at = CURRENT_TIMESTAMP(3)
        WHERE repository_id = ?
          AND image_name_hash = ?
          AND digest_hash = ?
        """,
        record.mediaType(),
        record.artifactType(),
        record.subjectDigest(),
        record.subjectDigestHash(),
        record.assetId(),
        record.size(),
        record.pushedBy(),
        record.pushedByIp(),
        jsonColumns.parameter(record.attributes()),
        record.repositoryId(),
        record.imageNameHash(),
        record.digestHash());
    return findManifestByDigest(record.repositoryId(), record.imageName(), record.digest())
        .orElseThrow(() -> new DuplicateKeyException("Docker manifest conflict was not visible"));
  }

  private OptionalLong tryInsertManifest(DockerManifestRecord record) {
    return JdbcInserts.tryInsert(jdbcTemplate, """
        INSERT INTO docker_manifest
          (repository_id, image_name, image_name_hash, digest_algorithm, digest, digest_hash,
           media_type, artifact_type, subject_digest, subject_digest_hash, asset_id, size,
           pushed_by, pushed_by_ip, deleted_at, attributes_json)
        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
        """, ps -> {
      ps.setLong(1, record.repositoryId());
      ps.setString(2, record.imageName());
      ps.setBytes(3, record.imageNameHash());
      ps.setString(4, record.digestAlgorithm());
      ps.setString(5, record.digest());
      ps.setBytes(6, record.digestHash());
      ps.setString(7, record.mediaType());
      ps.setString(8, record.artifactType());
      ps.setString(9, record.subjectDigest());
      ps.setBytes(10, record.subjectDigestHash());
      ps.setLong(11, record.assetId());
      ps.setLong(12, record.size());
      ps.setString(13, record.pushedBy());
      ps.setString(14, record.pushedByIp());
      ps.setTimestamp(15, nullableTimestamp(record.deletedAt()));
      jsonColumns.bind(ps, 16, record.attributes());
    });
  }

  public Optional<DockerManifestRecord> findManifestById(long id) {
    return jdbcTemplate.query("SELECT * FROM docker_manifest WHERE id = ?", manifestMapper, id)
        .stream()
        .findFirst();
  }

  @Transactional(propagation = Propagation.MANDATORY)
  public void replaceManifestReferences(long manifestId, List<DockerManifestReferenceRecord> references) {
    jdbcTemplate.update("DELETE FROM docker_manifest_reference WHERE manifest_id = ?", manifestId);
    if (references == null || references.isEmpty()) {
      return;
    }
    List<Object[]> args = references.stream()
        .map(record -> new Object[] {
            manifestId,
            record.repositoryId(),
            record.imageName(),
            record.digest(),
            record.digestHash(),
            record.referenceKind(),
            record.mediaType(),
            record.size(),
            jsonColumns.parameter(record.platform()),
            jsonColumns.parameter(record.annotations())
        })
        .toList();
    jdbcTemplate.batchUpdate("""
        INSERT INTO docker_manifest_reference
          (manifest_id, repository_id, image_name, digest, digest_hash, reference_kind,
           media_type, size, platform_json, annotations_json)
        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
        """, args);
  }

  public List<DockerManifestReferenceRecord> listReferences(long manifestId) {
    return jdbcTemplate.query("""
        SELECT *
        FROM docker_manifest_reference
        WHERE manifest_id = ?
        ORDER BY id
        """, referenceMapper, manifestId);
  }

  public List<DockerManifestRecord> listReferrers(
      long repositoryId, String subjectDigest, String artifactType) {
    String artifactPredicate = artifactType == null || artifactType.isBlank()
        ? ""
        : " AND artifact_type = ?";
    List<Object> args = new ArrayList<>();
    args.add(repositoryId);
    args.add(hash(subjectDigest));
    if (!artifactPredicate.isEmpty()) {
      args.add(artifactType);
    }
    return jdbcTemplate.query("""
        SELECT *
        FROM docker_manifest
        WHERE repository_id = ?
          AND subject_digest_hash = ?
          AND deleted_at IS NULL
        """ + artifactPredicate + """
        ORDER BY image_name, digest
        """, manifestMapper, args.toArray());
  }

  @Transactional(propagation = Propagation.MANDATORY)
  public void upsertTag(DockerTagRecord record) {
    JdbcUpserts.updateThenInsert(
        jdbcTemplate,
        """
        UPDATE docker_tag
        SET manifest_id = ?, manifest_digest = ?, pushed_by = ?, pushed_by_ip = ?
        WHERE repository_id = ? AND image_name_hash = ? AND tag_hash = ?
        """,
        new Object[]{record.manifestId(), record.manifestDigest(), record.pushedBy(),
            record.pushedByIp(), record.repositoryId(), record.imageNameHash(), record.tagHash()},
        """
        INSERT INTO docker_tag
          (repository_id, image_name, image_name_hash, tag, tag_hash, manifest_id,
           manifest_digest, pushed_by, pushed_by_ip)
        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
        """,
        new Object[]{record.repositoryId(), record.imageName(), record.imageNameHash(), record.tag(),
            record.tagHash(), record.manifestId(), record.manifestDigest(), record.pushedBy(),
            record.pushedByIp()});
  }

  public List<String> listTags(long repositoryId, String imageName, String last, int limit) {
    List<Object> args = new ArrayList<>();
    args.add(repositoryId);
    args.add(hash(imageName));
    String after = "";
    if (last != null && !last.isBlank()) {
      after = " AND tag > ?\n";
      args.add(last);
    }
    args.add(Math.max(1, limit));
    return jdbcTemplate.queryForList("""
        SELECT tag
        FROM docker_tag
        WHERE repository_id = ?
          AND image_name_hash = ?
        """ + after + """
        ORDER BY tag
        LIMIT ?
        """, String.class, args.toArray());
  }

  public boolean imageExists(long repositoryId, String imageName) {
    Integer count = jdbcTemplate.queryForObject("""
        SELECT COUNT(*)
        FROM docker_manifest
        WHERE repository_id = ?
          AND image_name_hash = ?
          AND deleted_at IS NULL
        """, Integer.class, repositoryId, hash(imageName));
    return count != null && count > 0;
  }

  public int countTags(long repositoryId, String imageName) {
    Integer count = jdbcTemplate.queryForObject("""
        SELECT COUNT(*)
        FROM docker_tag
        WHERE repository_id = ?
          AND image_name_hash = ?
        """, Integer.class, repositoryId, hash(imageName));
    return count == null ? 0 : count;
  }

  public boolean tagExists(long repositoryId, String imageName, String tag) {
    Integer count = jdbcTemplate.queryForObject("""
        SELECT COUNT(*)
        FROM docker_tag
        WHERE repository_id = ?
          AND image_name_hash = ?
          AND tag_hash = ?
        """, Integer.class, repositoryId, hash(imageName), hash(tag));
    return count != null && count > 0;
  }

  public List<DockerTagRecord> listTagsForManifest(long manifestId) {
    return jdbcTemplate.query("""
        SELECT *
        FROM docker_tag
        WHERE manifest_id = ?
        ORDER BY tag
        """, tagMapper, manifestId);
  }

  @Override
  public Map<Long, List<DockerTagRecord>> listTagsForManifests(
      Collection<Long> manifestIds) {
    List<Long> ids = manifestIds == null
        ? List.of()
        : manifestIds.stream()
            .filter(java.util.Objects::nonNull)
            .filter(id -> id > 0)
            .distinct()
            .toList();
    if (ids.isEmpty()) return Map.of();
    Map<Long, List<DockerTagRecord>> result = new LinkedHashMap<>();
    ids.forEach(id -> result.put(id, new ArrayList<>()));
    for (int offset = 0; offset < ids.size(); offset += 500) {
      List<Long> batch = ids.subList(offset, Math.min(ids.size(), offset + 500));
      jdbcTemplate.query("""
          SELECT *
          FROM docker_tag
          WHERE manifest_id IN (""" + placeholders(batch.size()) + """
            )
          ORDER BY manifest_id, tag
          """, tagMapper, batch.toArray())
          .forEach(tag -> result.computeIfAbsent(tag.manifestId(), ignored -> new ArrayList<>())
              .add(tag));
    }
    Map<Long, List<DockerTagRecord>> immutable = new LinkedHashMap<>();
    result.forEach((id, tags) -> immutable.put(id, List.copyOf(tags)));
    return Map.copyOf(immutable);
  }

  @Override
  public List<CleanupAlias> listCleanupAliases(Collection<Long> manifestIds) {
    var ids = manifestIds.stream().distinct().toList();
    List<CleanupAlias> aliases = new ArrayList<>();
    for (int start = 0; start < ids.size(); start += ASSET_ID_QUERY_BATCH_SIZE) {
      var batch = ids.subList(start, Math.min(ids.size(), start + ASSET_ID_QUERY_BATCH_SIZE));
      aliases.addAll(readCleanupAliases(batch, false));
    }
    return aliases;
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public List<CleanupAlias> listCleanupAliasesForUpdate(long manifestId) {
    return readCleanupAliases(List.of(manifestId), true);
  }

  private List<CleanupAlias> readCleanupAliases(List<Long> ids, boolean lock) {
    return jdbcTemplate.query("SELECT manifest_id, tag, manifest_digest, updated_at FROM docker_tag"
        + " WHERE manifest_id IN (" + placeholders(ids.size()) + ") ORDER BY manifest_id, tag"
        + (lock ? " FOR UPDATE" : ""),
        (rs, row) -> new CleanupAlias(rs.getLong("manifest_id"), rs.getString("tag"),
            rs.getString("manifest_digest"), nullableInstant(rs, "updated_at")), ids.toArray());
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public List<DockerTagRecord> listTagsForManifestForUpdate(long manifestId) {
    return jdbcTemplate.query("""
        SELECT *
        FROM docker_tag
        WHERE manifest_id = ?
        ORDER BY tag
        FOR UPDATE
        """, tagMapper, manifestId);
  }

  public int deleteTag(long repositoryId, String imageName, String tag) {
    return jdbcTemplate.update("""
        DELETE FROM docker_tag
        WHERE repository_id = ?
          AND image_name_hash = ?
          AND tag_hash = ?
        """, repositoryId, hash(imageName), hash(tag));
  }

  @Transactional(propagation = Propagation.MANDATORY)
  public DeletedManifest deleteManifest(long repositoryId, String imageName, String digest) {
    Optional<DockerManifestRecord> manifest = findManifestByDigestForUpdate(repositoryId, imageName, digest);
    if (manifest.isEmpty()) {
      return DeletedManifest.notFound();
    }
    long id = manifest.get().id();
    Long assetBlobId = jdbcTemplate.queryForObject(
        "SELECT asset_blob_id FROM asset WHERE id = ? FOR UPDATE",
        (rs, rowNum) -> nullableLong(rs, "asset_blob_id"),
        manifest.get().assetId());
    jdbcTemplate.update("DELETE FROM docker_tag WHERE manifest_id = ?", id);
    int deleted = jdbcTemplate.update("""
        UPDATE docker_manifest
        SET deleted_at = COALESCE(deleted_at, CURRENT_TIMESTAMP)
        WHERE id = ?
        """, id);
    return new DeletedManifest(deleted, manifest.get().assetId(), assetBlobId);
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public DeletedManifest deleteBrowseReference(long repositoryId, String imageName, String reference) {
    boolean digestReference = reference.contains(":");
    Optional<DockerManifestRecord> selected = findManifestByReference(repositoryId, imageName, reference);
    if (selected.isEmpty()) return DeletedManifest.notFound();
    // Serialize with manifest upserts and other Browse deletes on every replica. Tag deletion also
    // checks manifest_id so a concurrent retag cannot make us delete a different manifest's pointer.
    Optional<DockerManifestRecord> locked = findManifestByDigestForUpdate(
        repositoryId, imageName, selected.get().digest());
    if (locked.isEmpty()) return DeletedManifest.notFound();
    DockerManifestRecord manifest = locked.get();
    if (digestReference) {
      if (!manifest.hasDigestReference()) return DeletedManifest.notFound();
      if (listTagsForManifestForUpdate(manifest.id()).isEmpty()) {
        return deleteManifest(repositoryId, imageName, manifest.digest());
      }
      // Persist reference deletion separately from the shared manifest body. A subsequent push
      // restores the digest reference through upsertManifest's replacement attributes.
      jdbcTemplate.update("UPDATE docker_manifest SET attributes_json = "
          + jsonColumns.setBoolean("attributes_json", true, DockerManifestRecord.DIGEST_REFERENCE_DELETED)
          + " WHERE id = ?", manifest.id());
    } else {
      int deleted = jdbcTemplate.update("""
          DELETE FROM docker_tag
          WHERE repository_id = ? AND image_name_hash = ? AND tag_hash = ? AND manifest_id = ?
          """, repositoryId, hash(imageName), hash(reference), manifest.id());
      if (deleted == 0) return DeletedManifest.notFound();
      if (!manifest.hasDigestReference() && listTagsForManifestForUpdate(manifest.id()).isEmpty()) {
        return deleteManifest(repositoryId, imageName, manifest.digest());
      }
    }
    return new DeletedManifest(1, null, null);
  }

  @Override
  public boolean referencedDigestExists(long repositoryId, String imageName, String digest) {
    return Boolean.TRUE.equals(jdbcTemplate.queryForObject(referencedDigestSql, Boolean.class,
        repositoryId, sha256Hex(digest), repositoryId, hash(imageName), hash(digest),
        repositoryId, digest, digest));
  }

  @Override
  public Optional<String> findMissingReferencedDigest(
      long repositoryId, String imageName, List<String> digests) {
    return missingDigests(repositoryId, imageName, digests, true).stream().findFirst();
  }

  @Override
  public Set<String> findMissingReferencedDigests(
      long repositoryId, String imageName, List<String> digests) {
    return missingDigests(repositoryId, imageName, digests, false);
  }

  private Set<String> missingDigests(
      long repositoryId, String imageName, List<String> digests, boolean firstOnly) {
    var ordered = new ArrayList<>(new LinkedHashSet<>(digests));
    Set<String> missing = new LinkedHashSet<>();
    for (int start = 0; start < ordered.size(); start += DIGEST_QUERY_BATCH_SIZE) {
      var batch = ordered.subList(start, Math.min(ordered.size(), start + DIGEST_QUERY_BATCH_SIZE));
      var checksums = batch.stream().map(JdbcDockerRegistryDao::sha256Hex)
          .filter(Objects::nonNull).distinct().toList();
      Set<String> found = findLiveBlobChecksums(repositoryId, checksums);
      var candidates = batch.stream().filter(d -> {
        String checksum = sha256Hex(d);
        return checksum == null || !found.contains(checksum);
      }).toList();
      if (candidates.isEmpty()) continue;
      if (candidates.size() == 1) {
        String digest = candidates.getFirst();
        if (!referencedDigestExists(repositoryId, imageName, digest)) missing.add(digest);
      } else {
        missing.addAll(missingAfterFallbacks(repositoryId, imageName, candidates));
      }
      if (firstOnly && !missing.isEmpty()) break;
    }
    return missing;
  }

  private Set<String> missingAfterFallbacks(long repositoryId, String imageName, List<String> candidates) {
    var missing = new LinkedHashSet<>(candidates);
    var args = new ArrayList<Object>();
    args.add(repositoryId);
    args.add(hash(imageName));
    candidates.forEach(d -> args.add(hash(d)));
    missing.removeAll(jdbcTemplate.queryForList("""
        SELECT digest FROM docker_manifest
        WHERE repository_id = ? AND image_name_hash = ? AND deleted_at IS NULL
          AND digest_hash IN (%s)
        """.formatted(placeholders(candidates.size())), String.class, args.toArray()));
    if (missing.isEmpty()) return missing;

    // Narrow by the indexed prefix, then compare the complete digest (including long legacy digests).
    args.clear();
    args.add(repositoryId);
    args.addAll(missing);
    String prefixes = String.join(",", java.util.Collections.nCopies(missing.size(), "LEFT(?, 191)"));
    missing.removeAll(jdbcTemplate.queryForList(legacyDigestsSql.formatted(prefixes), String.class, args.toArray()));
    return missing;
  }

  private Set<String> findLiveBlobChecksums(long repositoryId, List<String> checksums) {
    if (checksums.isEmpty()) {
      return Set.of();
    }
    var args = new ArrayList<Object>();
    args.add(repositoryId);
    args.addAll(checksums);
    String sql = "SELECT DISTINCT b.sha256 " + LIVE_DOCKER_BLOB
        + " AND b.sha256 IN (" + placeholders(checksums.size()) + ")";
    return new HashSet<>(jdbcTemplate.queryForList(sql, String.class, args.toArray()));
  }

  public boolean imageReferencesDigest(long repositoryId, String imageName, String digest) {
    Integer referenceCount = jdbcTemplate.queryForObject("""
        SELECT COUNT(*)
        FROM docker_manifest_reference r
        JOIN docker_manifest m ON m.id = r.manifest_id
        WHERE r.repository_id = ?
          AND r.image_name = ?
          AND r.digest_hash = ?
          AND m.deleted_at IS NULL
        """, Integer.class, repositoryId, imageName, hash(digest));
    if (referenceCount != null && referenceCount > 0) {
      return true;
    }
    Integer manifestCount = jdbcTemplate.queryForObject("""
        SELECT COUNT(*)
        FROM docker_manifest
        WHERE repository_id = ?
          AND image_name_hash = ?
          AND digest_hash = ?
          AND deleted_at IS NULL
        """, Integer.class, repositoryId, hash(imageName), hash(digest));
    return manifestCount != null && manifestCount > 0;
  }

  @Override
  public List<Long> listManifestAssetIdsReferencingDigest(
      long repositoryId, String digest, int maxItems) {
    return jdbcTemplate.queryForList("""
        SELECT m.asset_id
        FROM (
          SELECT DISTINCT r.manifest_id
          FROM docker_manifest_reference r
          WHERE r.repository_id = ?
            AND r.digest_hash = ?
          ORDER BY r.manifest_id
          LIMIT ?
        ) bounded_reference
        JOIN docker_manifest m ON m.id = bounded_reference.manifest_id
        WHERE m.deleted_at IS NULL
        ORDER BY bounded_reference.manifest_id
        """,
        Long.class,
        repositoryId,
        hash(digest),
        Math.max(1, Math.min(maxItems, SecurityScanDao.MAX_DOWNLOAD_POLICY_BATCH + 1)));
  }

  public OptionalLong findUnreferencedBlobAssetIdForCleanup(
      long repositoryId, long afterAssetId, int maxCandidates, Instant updatedBefore) {
    List<Object> args = new ArrayList<>();
    args.add(repositoryId);
    args.add(Math.max(0, afterAssetId));
    String updatedBeforePredicate = "";
    if (updatedBefore != null) {
      updatedBeforePredicate = "  AND a.last_updated_at < ?\n";
      args.add(nullableTimestamp(updatedBefore));
    }
    args.add(Math.max(1, maxCandidates));
    String storedDigest = jsonColumns.extractText("a.attributes_json", "docker", "digest");
    String cleanupSql = """
        SELECT a.id
        FROM asset a
        JOIN asset_blob b ON b.id = a.asset_blob_id
        WHERE a.repository_id = ?
          AND a.id > ?
          AND a.format = 'docker'
          AND a.kind = 'BLOB'
          AND b.deleted_at IS NULL
        %s
          AND NOT EXISTS (
            SELECT 1
            FROM docker_manifest_reference r
            JOIN docker_manifest m ON m.id = r.manifest_id
            WHERE r.repository_id = a.repository_id
              AND m.deleted_at IS NULL
              AND (
                r.digest = %s
                OR (
                  b.sha256 IS NOT NULL
                  AND r.digest = CONCAT('sha256:', b.sha256)
                )
              )
          )
          AND NOT EXISTS (
            SELECT 1
            FROM docker_manifest m
            WHERE m.repository_id = a.repository_id
              AND m.deleted_at IS NULL
              AND (
                m.digest = %s
                OR (
                  b.sha256 IS NOT NULL
                  AND m.digest = CONCAT('sha256:', b.sha256)
                )
              )
          )
        ORDER BY a.id
        LIMIT ?
        """.formatted(updatedBeforePredicate, storedDigest, storedDigest);
    return jdbcTemplate.queryForList(cleanupSql, Long.class, args.toArray())
        .stream()
        .findFirst()
        .map(OptionalLong::of)
        .orElseGet(OptionalLong::empty);
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public boolean lockEmptyRepositoryForMigrationCleanup(long repositoryId) {
    // Avoid taking an exclusive repository lock on the common populated-registry path.
    if (!jdbcTemplate.queryForList(
        "SELECT id FROM docker_manifest WHERE repository_id = ? LIMIT 1",
        Long.class, repositoryId).isEmpty()) return false;
    // The parent row lock conflicts with the FK locks taken by manifest inserts, including on
    // other replicas. Skip a busy repository rather than interfering with an upload/migration.
    if (jdbcTemplate.queryForList("""
        SELECT id FROM repository WHERE id = ? AND format = 'docker'
        FOR UPDATE SKIP LOCKED
        """, Long.class, repositoryId).isEmpty()) return false;
    // Locking reads also see current committed state under MySQL's REPEATABLE READ.
    if (!jdbcTemplate.queryForList("""
        SELECT id FROM docker_manifest WHERE repository_id = ? LIMIT 1 FOR UPDATE
        """, Long.class, repositoryId).isEmpty()) return false;
    return jdbcTemplate.queryForList("""
        SELECT id FROM repository_data_migration_repository
        WHERE target_repository_id = ? AND status <> 'finished'
        LIMIT 1 FOR UPDATE
        """, Long.class, repositoryId).isEmpty();
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public List<Long> lockMigratedManifestAssetsForCleanup(long repositoryId, int limit) {
    return jdbcTemplate.queryForList("""
        SELECT a.id FROM asset a
        WHERE a.repository_id = ? AND a.format = 'docker' AND a.kind = 'MANIFEST'
          AND %s = 'nexus-repository-data-migration'
          AND %s IS NOT NULL
        ORDER BY a.id LIMIT ? FOR UPDATE SKIP LOCKED
        """.formatted(jsonColumns.extractText("a.attributes_json", "source"),
            jsonColumns.extractText("a.attributes_json", "docker", "imageName")),
        Long.class, repositoryId, Math.max(1, limit));
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public List<Long> lockEmptyMigratedComponentsForCleanup(long repositoryId, int limit) {
    return jdbcTemplate.queryForList("""
        SELECT c.id FROM component c
        WHERE c.repository_id = ? AND c.format = 'docker'
          AND %s = 'nexus-repository-data-migration'
          AND NOT EXISTS (SELECT 1 FROM asset a WHERE a.component_id = c.id)
        ORDER BY c.id LIMIT ? FOR UPDATE SKIP LOCKED
        """.formatted(jsonColumns.extractText("c.attributes_json", "source")),
        Long.class, repositoryId, Math.max(1, limit));
  }

  public List<CleanupPolicyRecord> listCleanupPolicies(long repositoryId) {
    return jdbcTemplate.query("""
        SELECT p.id, p.name, p.criteria_json
        FROM repository_cleanup_policy rp
        JOIN cleanup_policy p ON p.id = rp.cleanup_policy_id
        WHERE rp.repository_id = ?
          AND p.format = 'docker'
          AND p.mode <> 'NATIVE'
        ORDER BY p.name
        """, (rs, rowNum) -> new CleanupPolicyRecord(
            rs.getLong("id"),
            rs.getString("name"),
            jsonColumns.read(rs.getString("criteria_json"))),
        repositoryId);
  }

  private static final String CLEANUP_TAGS = """
      SELECT t.*, m.asset_id FROM docker_tag t
      JOIN docker_manifest m ON m.id = t.manifest_id AND m.repository_id = t.repository_id
      WHERE m.deleted_at IS NULL AND t.repository_id = ?
      """;

  @Override
  public List<CleanupTag> listCleanupTagPage(long repositoryId, long afterTagId, int limit) {
    return jdbcTemplate.query(CLEANUP_TAGS + " AND t.id > ? ORDER BY t.id LIMIT ?",
        this::cleanupTag, repositoryId, afterTagId, limit);
  }

  @Override
  public Optional<CleanupTag> findCleanupTag(long repositoryId, long tagId) {
    return jdbcTemplate.query(CLEANUP_TAGS + " AND t.id = ?", this::cleanupTag, repositoryId, tagId)
        .stream().findFirst();
  }

  private CleanupTag cleanupTag(java.sql.ResultSet rs, int row) throws java.sql.SQLException {
    return new CleanupTag(tagMapper.mapRow(rs, row), rs.getLong("asset_id"));
  }

  public List<CleanupTagCandidate> listTagCleanupCandidates(long repositoryId, int limit) {
    return jdbcTemplate.query("""
        SELECT t.image_name, t.tag
        FROM docker_tag t
        JOIN docker_manifest m ON m.id = t.manifest_id
        WHERE t.repository_id = ?
          AND m.deleted_at IS NULL
        ORDER BY t.updated_at, t.id
        LIMIT ?
        """, (rs, rowNum) -> new CleanupTagCandidate(
            rs.getString("image_name"),
            rs.getString("tag")),
        repositoryId,
        Math.max(1, limit));
  }

  public List<CleanupManifestCandidate> listManifestCleanupCandidates(
      long repositoryId,
      boolean untaggedOnly,
      Instant lastDownloadedBefore,
      Instant lastUpdatedBefore,
      int limit) {
    List<Object> args = new ArrayList<>();
    args.add(repositoryId);
    StringBuilder predicate = new StringBuilder();
    if (untaggedOnly) {
      predicate.append("""
          AND NOT EXISTS (
            SELECT 1
            FROM docker_tag t
            WHERE t.manifest_id = m.id
          )
          """);
    }
    if (lastDownloadedBefore != null) {
      predicate.append("  AND (a.last_downloaded_at IS NULL OR a.last_downloaded_at < ?)\n");
      args.add(nullableTimestamp(lastDownloadedBefore));
    }
    if (lastUpdatedBefore != null) {
      predicate.append("  AND m.updated_at < ?\n");
      args.add(nullableTimestamp(lastUpdatedBefore));
    }
    args.add(Math.max(1, limit));
    return jdbcTemplate.query("""
        SELECT m.image_name, m.digest, m.asset_id, a.last_downloaded_at, m.updated_at, m.size
        FROM docker_manifest m
        JOIN asset a ON a.id = m.asset_id
        WHERE m.repository_id = ?
          AND m.deleted_at IS NULL
        """ + predicate + """
        ORDER BY m.updated_at, m.id
        LIMIT ?
        """, (rs, rowNum) -> new CleanupManifestCandidate(
            rs.getString("image_name"),
            rs.getString("digest"),
            rs.getLong("asset_id"),
            nullableInstant(rs, "last_downloaded_at"),
            nullableInstant(rs, "updated_at"),
            rs.getLong("size")),
        args.toArray());
  }

  @Override
  public List<CleanupManifestCandidate> listManifestCleanupCandidatesPage(
      long repositoryId, long afterAssetId, int limit) {
    return jdbcTemplate.query("""
        SELECT m.image_name, m.digest, m.asset_id, a.last_downloaded_at, m.updated_at, m.size,
               EXISTS (
                 SELECT 1 FROM docker_manifest_reference r
                 JOIN docker_manifest parent ON parent.id = r.manifest_id
                 WHERE r.repository_id = m.repository_id AND r.digest_hash = m.digest_hash
                   AND parent.deleted_at IS NULL
               ) AS live_referenced
        FROM docker_manifest m
        JOIN asset a ON a.id = m.asset_id
        WHERE m.repository_id = ?
          AND m.deleted_at IS NULL
          AND m.asset_id > ?
        ORDER BY m.asset_id
        LIMIT ?
        """, (rs, rowNum) -> new CleanupManifestCandidate(
        rs.getString("image_name"),
        rs.getString("digest"),
        rs.getLong("asset_id"),
        nullableInstant(rs, "last_downloaded_at"),
        nullableInstant(rs, "updated_at"),
        rs.getLong("size"), rs.getBoolean("live_referenced")),
        repositoryId,
        Math.max(0, afterAssetId),
        Math.max(1, limit));
  }

  public List<String> listCatalog(long repositoryId, String last, int limit) {
    List<Object> args = new ArrayList<>();
    args.add(repositoryId);
    String after = "";
    if (last != null && !last.isBlank()) {
      after = " AND image_name > ?\n";
      args.add(last);
    }
    args.add(Math.max(1, limit));
    return jdbcTemplate.queryForList("""
        SELECT DISTINCT image_name
        FROM docker_manifest
        WHERE repository_id = ?
          AND deleted_at IS NULL
        """ + after + """
        ORDER BY image_name
        LIMIT ?
        """, String.class, args.toArray());
  }

  @Override
  public List<ComponentSearchRow> searchTagsByRepositoryIds(
      List<Long> repositoryIds, String keyword,
      ComponentSearchCursor after, int limit, Map<Long, AssetPathFilter> imageFilters) {
    if (repositoryIds == null || repositoryIds.isEmpty()) return List.of();
    List<Object> args = new ArrayList<>(repositoryIds);
    String placeholders = String.join(",", java.util.Collections.nCopies(repositoryIds.size(), "?"));
    StringBuilder sql = new StringBuilder("""
        SELECT t.id, t.repository_id, r.name AS repository_name, t.image_name, t.tag, t.updated_at
        FROM docker_tag t
        JOIN docker_manifest m ON m.id = t.manifest_id AND m.repository_id = t.repository_id
        JOIN repository r ON r.id = t.repository_id
        WHERE m.deleted_at IS NULL AND t.repository_id IN (
        """).append(placeholders).append(")");
    if (!imageFilters.isEmpty()) {
      sql.append(" AND ").append(SelectorCandidateSql.repositories("t", "image_name", imageFilters, args));
    }
    if (keyword != null && !keyword.isBlank()) {
      String pattern = "%" + keyword.trim().toLowerCase(Locale.ROOT)
          .replace("!", "!!").replace("%", "!%").replace("_", "!_") + "%";
      sql.append(" AND (LOWER(t.image_name) LIKE ? ESCAPE '!' OR LOWER(t.tag) LIKE ? ESCAPE '!'"
          + " OR LOWER(m.digest) LIKE ? ESCAPE '!')");
      args.add(pattern);
      args.add(pattern);
      args.add(pattern);
    }
    if (after != null) {
      sql.append(" AND (t.updated_at < ? OR (t.updated_at = ? AND t.id < ?))");
      args.add(java.sql.Timestamp.from(after.lastUpdatedAt()));
      args.add(java.sql.Timestamp.from(after.lastUpdatedAt()));
      args.add(after.id());
    }
    sql.append(" ORDER BY t.updated_at DESC, t.id DESC LIMIT ?");
    args.add(Math.max(1, Math.min(limit, 1000)));
    return jdbcTemplate.query(sql.toString(), (rs, rowNum) ->
        new ComponentSearchRow(
            rs.getLong("id"), rs.getLong("repository_id"), rs.getString("repository_name"),
            RepositoryFormat.DOCKER, "", rs.getString("image_name"),
            rs.getString("tag"), "docker-tag", nullableInstant(rs, "updated_at"),
            "v2/" + rs.getString("image_name") + "/manifests/" + rs.getString("tag")), args.toArray());
  }

  public List<BrowseImageRow> listBrowseImages(long repositoryId, String parentPath) {
    String normalized = parentPath == null ? "" : parentPath.trim();
    return jdbcTemplate.query("""
        SELECT image_name,
               MAX(updated_at) AS updated_at,
               MAX(size) AS size,
               MAX(media_type) AS media_type
        FROM docker_manifest
        WHERE repository_id = ?
          AND deleted_at IS NULL
          AND (? = '' OR image_name = ? OR image_name LIKE CONCAT(?, '/%'))
        GROUP BY image_name
        ORDER BY image_name
        """, (rs, rowNum) -> new BrowseImageRow(
            rs.getString("image_name"),
            nullableInstant(rs, "updated_at"),
            rs.getObject("size") == null ? null : rs.getLong("size"),
            rs.getString("media_type")),
        repositoryId, normalized, normalized, normalized);
  }

  public List<BrowseReferenceRow> listBrowseReferences(long repositoryId, String imageName) {
    return jdbcTemplate.query("""
        SELECT t.tag AS reference,
               t.manifest_digest AS digest,
               m.asset_id,
               m.size,
               m.media_type,
               m.updated_at
        FROM docker_tag t
        JOIN docker_manifest m ON m.id = t.manifest_id
        WHERE t.repository_id = ?
          AND t.image_name_hash = ?
          AND m.deleted_at IS NULL
        UNION ALL
        SELECT m.digest AS reference,
               m.digest AS digest,
               m.asset_id,
               m.size,
               m.media_type,
               m.updated_at
        FROM docker_manifest m
        WHERE m.repository_id = ?
          AND m.image_name_hash = ?
          AND m.deleted_at IS NULL
          AND COALESCE(%s, 'false') <> 'true'
        ORDER BY reference
        """.formatted(jsonColumns.extractText(
            "m.attributes_json", DockerManifestRecord.DIGEST_REFERENCE_DELETED)),
        (rs, rowNum) -> new BrowseReferenceRow(
            rs.getString("reference"),
            rs.getString("digest"),
            rs.getLong("asset_id"),
            rs.getObject("size") == null ? null : rs.getLong("size"),
            rs.getString("media_type"),
            nullableInstant(rs, "updated_at")),
        repositoryId, hash(imageName), repositoryId, hash(imageName));
  }

  public Optional<DockerManifestRecord> findBrowseManifestByReferencePath(
      long repositoryId, String path) {
    BrowseReferencePath ref = BrowseReferencePath.parse(path);
    if (ref == null) {
      return Optional.empty();
    }
    return findManifestByReference(repositoryId, ref.imageName(), ref.reference())
        .filter(manifest -> !ref.reference().contains(":") || manifest.hasDigestReference());
  }

  public static byte[] hash(String value) {
    return HashColumns.sha256(value == null ? "" : value);
  }

  private static String placeholders(int count) {
    return String.join(",", java.util.Collections.nCopies(Math.max(1, count), "?"));
  }

  private static String sha256Hex(String digest) {
    if (digest == null || digest.length() <= "sha256:".length()) {
      return null;
    }
    return digest.regionMatches(true, 0, "sha256:", 0, "sha256:".length())
        ? digest.substring("sha256:".length()).toLowerCase(Locale.ROOT)
        : null;
  }







  private record BrowseReferencePath(String imageName, String reference) {
    private static BrowseReferencePath parse(String path) {
      String normalized = path == null ? "" : path.trim();
      if (normalized.startsWith("docker/manifests/")) {
        normalized = normalized.substring("docker/manifests/".length());
      }
      int marker = normalized.lastIndexOf("/manifests/");
      if (marker <= 0 || marker + "/manifests/".length() >= normalized.length()) {
        return null;
      }
      String imageName = normalized.substring(0, marker);
      String reference = normalized.substring(marker + "/manifests/".length());
      return imageName.isBlank() || reference.isBlank()
          ? null
          : new BrowseReferencePath(imageName, reference);
    }
  }
}
