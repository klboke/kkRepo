package com.github.klboke.kkrepo.persistence.postgresql;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.persistence.jdbc.api.AssetDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.DockerRegistryDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.AssetRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.docker.DockerManifestRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.docker.DockerManifestReferenceRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.docker.DockerTagRecord;
import com.github.klboke.kkrepo.persistence.jdbc.internal.JdbcAssetDao;
import com.github.klboke.kkrepo.persistence.jdbc.internal.JdbcDockerRegistryDao;
import com.github.klboke.kkrepo.persistence.jdbc.internal.support.HashColumns;
import com.github.klboke.kkrepo.persistence.postgresql.support.PostgreSqlIntegrationTestSupport;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.Test;

class DockerRegistryDaoPostgreSqlIntegrationTest extends PostgreSqlIntegrationTestSupport {
  private static final int CONCURRENT_WRITERS = 20;
  private static final String IMAGE_NAME = "acme/app";
  private static final String MANIFEST_DIGEST = "sha256:" + "a".repeat(64);
  private static final String REFERENCE_DIGEST = "sha256:" + "b".repeat(64);

  @Test
  void tagsSupportCursorPagination() {
    long repositoryId = insertRepository("docker-tags", "docker");
    AssetDao assetDao = new JdbcAssetDao(jdbc(), jsonColumns());
    long assetId = assetDao.insertAsset(asset(repositoryId));
    DockerRegistryDao dao = new JdbcDockerRegistryDao(jdbc(), jsonColumns(), dialect());
    inTransaction(() -> {
      DockerManifestRecord manifest = dao.upsertManifest(manifest(repositoryId, assetId, 0));
      for (String tag : List.of("v3", "v1", "v2")) {
        dao.upsertTag(tag(repositoryId, manifest, tag));
      }
      DockerManifestRecord otherImage = dao.upsertManifest(
          manifest(repositoryId, assetId, 0, "acme/other"));
      dao.upsertTag(tag(repositoryId, otherImage, "v2.5"));

      long otherRepositoryId = insertRepository("docker-tags-other", "docker");
      long otherAssetId = assetDao.insertAsset(asset(otherRepositoryId));
      DockerManifestRecord otherRepository = dao.upsertManifest(
          manifest(otherRepositoryId, otherAssetId, 0));
      dao.upsertTag(tag(otherRepositoryId, otherRepository, "v2.6"));
    });

    assertEquals(List.of("v1", "v2"), dao.listTags(repositoryId, IMAGE_NAME, null, 2));
    assertEquals(List.of("v1", "v2"), dao.listTags(repositoryId, IMAGE_NAME, "", 2));
    assertEquals(List.of("v3"), dao.listTags(repositoryId, IMAGE_NAME, "v2", 2));
    assertEquals(List.of(), dao.listTags(repositoryId, IMAGE_NAME, "v3", 2));
    assertEquals(List.of("v2", "v3"), dao.listTags(repositoryId, IMAGE_NAME, "v1.5", 2));
  }

  @Test
  void catalogSupportsCursorPagination() {
    long repositoryId = insertRepository("docker-catalog", "docker");
    long assetId = new JdbcAssetDao(jdbc(), jsonColumns()).insertAsset(asset(repositoryId));
    DockerRegistryDao dao = new JdbcDockerRegistryDao(jdbc(), jsonColumns(), dialect());
    for (String image : List.of("acme/alpha", "acme/beta", "acme/gamma")) {
      dao.upsertManifest(manifest(repositoryId, assetId, 0, image));
    }

    assertEquals(List.of("acme/alpha", "acme/beta"), dao.listCatalog(repositoryId, null, 2));
    assertEquals(List.of("acme/gamma"), dao.listCatalog(repositoryId, "acme/beta", 2));
    assertEquals(List.of(), dao.listCatalog(repositoryId, "acme/gamma", 2));
  }

  @Test
  void concurrentManifestUpsertsKeepTransactionTagAndReferencesConsistent() throws Exception {
    long repositoryId = insertRepository("docker-proxy", "docker");
    AssetDao assetDao = new JdbcAssetDao(jdbc(), jsonColumns());
    long assetId = assetDao.insertAsset(asset(repositoryId));
    CyclicBarrier start = new CyclicBarrier(CONCURRENT_WRITERS);
    List<Callable<Long>> writers = new ArrayList<>();
    for (int i = 0; i < CONCURRENT_WRITERS; i++) {
      writers.add(writer(repositoryId, assetId, start, i));
    }

    List<Long> manifestIds = new ArrayList<>();
    try (var executor = Executors.newFixedThreadPool(CONCURRENT_WRITERS)) {
      for (var future : executor.invokeAll(writers)) {
        manifestIds.add(future.get());
      }
    }

    assertEquals(CONCURRENT_WRITERS, manifestIds.size());
    assertEquals(1, manifestIds.stream().distinct().count());
    assertEquals(1, jdbc().queryForObject(
        "SELECT COUNT(*) FROM docker_manifest WHERE repository_id = ?", Integer.class, repositoryId));
    var search = new JdbcDockerRegistryDao(jdbc(), jsonColumns(), dialect());
    var rows = search.searchTagsByRepositoryIds(List.of(repositoryId), "ACME", null, 10);
    assertEquals(1, rows.size());
    assertEquals("latest", rows.getFirst().version());
    assertEquals(1, search.searchTagsByRepositoryIds(List.of(repositoryId), null, null, 1,
        Map.of(repositoryId, com.github.klboke.kkrepo.persistence.jdbc.api.AssetPathFilter.prefix("acme/"))).size());
    assertTrue(search.searchTagsByRepositoryIds(List.of(repositoryId), null, null, 1,
        Map.of(repositoryId, com.github.klboke.kkrepo.persistence.jdbc.api.AssetPathFilter.prefix("v2/acme/"))).isEmpty());
    assertEquals("v2/acme/app/manifests/latest", rows.getFirst().storagePath());
    assertTrue(search.searchTagsByRepositoryIds(List.of(repositoryId), "%", null, 10).isEmpty());
    assertTrue(search.searchTagsByRepositoryIds(List.of(repositoryId), "_", null, 10).isEmpty());
    assertTrue(search.searchTagsByRepositoryIds(List.of(repositoryId + 999), null, null, 10).isEmpty());
    assertTrue(search.searchTagsByRepositoryIds(List.of(repositoryId), null,
        com.github.klboke.kkrepo.persistence.jdbc.api.ComponentDao.ComponentSearchCursor.after(rows.getFirst()), 10).isEmpty());

    DockerRegistryDao dao = new JdbcDockerRegistryDao(jdbc(), jsonColumns(), dialect());
    DockerManifestRecord manifest = dao.findManifestByDigest(
        repositoryId, IMAGE_NAME, MANIFEST_DIGEST).orElseThrow();
    assertEquals(manifest.id(), dao.findManifestByTag(
        repositoryId, IMAGE_NAME, "latest").orElseThrow().id());
    assertEquals(List.of(REFERENCE_DIGEST), dao.listReferences(manifest.id()).stream()
        .map(DockerManifestReferenceRecord::digest)
        .toList());
    assertEquals(
        List.of(assetId),
        dao.listManifestAssetIdsReferencingDigest(
            repositoryId, REFERENCE_DIGEST, 10));
  }

  private Callable<Long> writer(
      long repositoryId, long assetId, CyclicBarrier start, int writerIndex) {
    return () -> {
      start.await();
      DockerRegistryDao dao = new JdbcDockerRegistryDao(jdbc(), jsonColumns(), dialect());
      return inTransaction(() -> {
        DockerManifestRecord manifest = dao.upsertManifest(
            manifest(repositoryId, assetId, writerIndex));
        dao.replaceManifestReferences(manifest.id(), List.of(reference(repositoryId, manifest)));
        dao.upsertTag(tag(repositoryId, manifest));

        // These statements must remain usable after the expected PostgreSQL unique-key conflict.
        assertEquals(manifest.id(), dao.findManifestByDigest(
            repositoryId, IMAGE_NAME, MANIFEST_DIGEST).orElseThrow().id());
        assertTrue(dao.findManifestByTag(repositoryId, IMAGE_NAME, "latest").isPresent());
        return manifest.id();
      });
    };
  }

  private long insertRepository(String name, String format) {
    jdbc().update("""
        INSERT INTO blob_store (name, type, attributes_json)
        VALUES (?, 'S3', CAST('{}' AS jsonb))
        """, name + "-store");
    long blobStoreId = jdbc().queryForObject(
        "SELECT id FROM blob_store WHERE name = ?", Long.class, name + "-store");
    jdbc().update("""
        INSERT INTO repository
          (name, format, type, recipe_name, blob_store_id, attributes_json)
        VALUES (?, ?, 'proxy', ?, ?, CAST('{}' AS jsonb))
        """, name, format, format + "-proxy", blobStoreId);
    return jdbc().queryForObject(
        "SELECT id FROM repository WHERE name = ?", Long.class, name);
  }

  private static AssetRecord asset(long repositoryId) {
    String path = "docker/manifests/" + IMAGE_NAME + "/" + MANIFEST_DIGEST;
    return new AssetRecord(
        null,
        repositoryId,
        null,
        null,
        RepositoryFormat.DOCKER,
        path,
        HashColumns.pathHash(path),
        "manifest.json",
        "MANIFEST",
        "application/vnd.oci.image.manifest.v1+json",
        10L,
        null,
        Instant.parse("2026-01-01T00:00:00Z"),
        Map.of());
  }

  private static DockerManifestRecord manifest(
      long repositoryId, long assetId, int writerIndex) {
    return manifest(repositoryId, assetId, writerIndex, IMAGE_NAME);
  }

  private static DockerManifestRecord manifest(
      long repositoryId, long assetId, int writerIndex, String imageName) {
    return new DockerManifestRecord(
        null,
        repositoryId,
        imageName,
        JdbcDockerRegistryDao.hash(imageName),
        "sha256",
        MANIFEST_DIGEST,
        JdbcDockerRegistryDao.hash(MANIFEST_DIGEST),
        "application/vnd.oci.image.manifest.v1+json",
        null,
        null,
        null,
        assetId,
        10,
        "writer-" + writerIndex,
        "127.0.0.1",
        null,
        Map.of("source", "concurrency-test"),
        null,
        null);
  }

  private static DockerManifestReferenceRecord reference(
      long repositoryId, DockerManifestRecord manifest) {
    return new DockerManifestReferenceRecord(
        null,
        manifest.id(),
        repositoryId,
        IMAGE_NAME,
        REFERENCE_DIGEST,
        JdbcDockerRegistryDao.hash(REFERENCE_DIGEST),
        "MANIFEST",
        "application/vnd.oci.image.manifest.v1+json",
        123L,
        Map.of("os", "linux", "architecture", "amd64"),
        Map.of());
  }

  private static DockerTagRecord tag(long repositoryId, DockerManifestRecord manifest) {
    return tag(repositoryId, manifest, "latest");
  }

  private static DockerTagRecord tag(long repositoryId, DockerManifestRecord manifest, String tag) {
    return new DockerTagRecord(
        null,
        repositoryId,
        manifest.imageName(),
        JdbcDockerRegistryDao.hash(manifest.imageName()),
        tag,
        JdbcDockerRegistryDao.hash(tag),
        manifest.id(),
        MANIFEST_DIGEST,
        "concurrency-test",
        "127.0.0.1",
        null,
        null);
  }
}
