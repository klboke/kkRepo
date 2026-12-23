package com.github.klboke.kkrepo.server.docker;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.github.klboke.kkrepo.core.BlobObjectMetadata;
import com.github.klboke.kkrepo.core.BlobReference;
import com.github.klboke.kkrepo.core.BlobStorage;
import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.persistence.jdbc.api.AssetDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.PersistenceHashes;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.AssetBlobRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.AssetRecord;
import com.github.klboke.kkrepo.protocol.docker.DockerDigest;
import com.github.klboke.kkrepo.protocol.docker.DockerErrorCode;
import com.github.klboke.kkrepo.protocol.docker.DockerProtocolException;
import com.github.klboke.kkrepo.server.cache.AssetMetadataCache;
import com.github.klboke.kkrepo.server.runtime.BlobStorageRegistry;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import com.github.klboke.kkrepo.server.support.dao.AssetDaoAdapter;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;

class DockerBlobStoreTest {
  @Test
  void blobReadsDoNotUpdateADeletionWatermark() {
    DockerDigest digest = DockerDigest.parse(
        "sha256:eeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeee");
    AssetDao assetDao = mock(AssetDao.class);
    AssetBlobRecord blob = existingBlob(digest, "existing-object");
    String path = "docker/blobs/sha256/ee/" + digest.hex();
    AssetRecord asset = new AssetRecord(
        88L,
        runtime().id(),
        null,
        blob.id(),
        RepositoryFormat.DOCKER,
        path,
        PersistenceHashes.pathHash(path),
        digest.value(),
        "BLOB",
        "application/octet-stream",
        blob.size(),
        null,
        Instant.EPOCH,
        Map.of());
    when(assetDao.findAssetByPath(runtime().id(), path)).thenReturn(Optional.of(asset));
    when(assetDao.findBlobById(blob.id())).thenReturn(Optional.of(blob));
    DockerBlobStore blobStore = new DockerBlobStore(
        assetDao,
        mock(BlobStorageRegistry.class),
        mock(AssetMetadataCache.class),
        null);

    assertEquals(200, blobStore.getBlob(runtime(), digest, true).status());
    assertEquals(200, blobStore.getBlob(runtime(), digest, false).status());

    verify(assetDao, never()).touchLastDownloaded(
        org.mockito.ArgumentMatchers.eq(88L), any(Instant.class));
  }

  @Test
  void groupLookupAndReuseBatchSourceRowsLocksAndTargetPaths() {
    var dao = mock(AssetDao.class);
    var store = new DockerBlobStore(dao, mock(BlobStorageRegistry.class), mock(AssetMetadataCache.class), null);
    var one = DockerDigest.sha256(new byte[]{1});
    var two = DockerDigest.sha256(new byte[]{2});
    var missing = DockerDigest.sha256(new byte[]{3});
    var otherAlgorithm = DockerDigest.parse("sha512:" + "a".repeat(128));
    var first = existingBlob(one, "one");
    var second = existingBlob(two, "two");
    var byHash = Map.of(one.hex(), first, two.hex(), second);
    when(dao.findDockerBlobsBySha256(99L, List.of(one.hex(), two.hex(), missing.hex()))).thenReturn(byHash);
    var source = mock(RepositoryRuntime.class);
    when(source.id()).thenReturn(99L);
    var found = store.findGroupBlobs(source, List.of(one, two, missing, otherAlgorithm));
    assertEquals(Map.of(one, first, two, second), found);
    verify(dao).findAssetByPath(99L, store.blobPath(otherAlgorithm));

    var sizes = Map.of(one.hex(), first.size(), two.hex(), second.size());
    when(dao.findReusableBlobsBySha256(runtime().blobStoreId(), sizes)).thenReturn(byHash);
    when(dao.tryInsertAsset(any())).thenReturn(OptionalLong.of(1L), OptionalLong.of(2L));
    store.importGroupBlobs(runtime(), found, "team/app", "ci", "local");
    verify(dao).findReusableBlobsBySha256(runtime().blobStoreId(), sizes);
    verify(dao).findAssetsByPaths(runtime().id(), List.of(store.blobPath(one), store.blobPath(two)));
    verify(dao, never()).findAssetByPath(org.mockito.ArgumentMatchers.eq(runtime().id()), any());
    verify(dao, org.mockito.Mockito.times(2)).tryInsertAsset(any());
  }

  @Test
  void groupReuseAndMountRecheckTheLiveRowAndHandleConcurrentCleanup() {
    var digest = DockerDigest.sha256("payload".getBytes(java.nio.charset.StandardCharsets.UTF_8));
    var source = new DockerBlobStore.StoredBlob(null, existingBlob(digest, "old"));
    var dao = new RecordingAssetDao(existingBlob(digest, "replacement"));
    var storage = new RecordingBlobStorage();
    var store = new DockerBlobStore(dao, new FixedBlobStorageRegistry(storage), mock(AssetMetadataCache.class), null);
    assertTrue(store.mountBlob(runtime(), runtime(), digest, "team/unknown", "ci", "local").isEmpty());
    var mounted = store.mountBlob(runtime(), runtime(), source, digest, "team/app", "ci", "local");
    assertEquals("replacement", mounted.orElseThrow().blob().objectKey());
    store.importGroupBlobs(runtime(), Map.of(digest, source.blob()), "team/app", "ci", "local");
    assertEquals(2, dao.reusedAssetPaths.size());
    assertEquals(0, storage.putCalls);

    var collected = new DockerBlobStore(new RecordingAssetDao(null), new FixedBlobStorageRegistry(storage),
        mock(AssetMetadataCache.class), null);
    assertTrue(collected.mountBlob(runtime(), runtime(), source, digest, "team/app", "ci", "local").isEmpty());
    var error = assertThrows(DockerProtocolException.class,
        () -> collected.importGroupBlobs(runtime(), Map.of(digest, source.blob()), "team/app", "ci", "local"));
    assertEquals(DockerErrorCode.MANIFEST_BLOB_UNKNOWN, error.code());
  }

  @Test
  void groupImportAcrossStoresVerifiesContentAndCreatesAnIndependentAsset() {
    byte[] bytes = "payload".getBytes(java.nio.charset.StandardCharsets.UTF_8);
    var digest = DockerDigest.sha256(bytes);
    var source = mock(AssetBlobRecord.class);
    when(source.blobStoreId()).thenReturn(2L);
    when(source.size()).thenReturn((long) bytes.length);
    var dao = new RecordingAssetDao(null);
    var storage = new RecordingBlobStorage();
    var store = org.mockito.Mockito.spy(
        new DockerBlobStore(dao, new FixedBlobStorageRegistry(storage), mock(AssetMetadataCache.class), null));
    org.mockito.Mockito.doReturn(new ByteArrayInputStream(bytes), new ByteArrayInputStream(new byte[bytes.length]))
        .when(store).openBlob(source);

    store.importGroupBlobs(runtime(), Map.of(digest, source), "team/app", "ci", "local");
    assertEquals(1, storage.putCalls);
    var error = assertThrows(DockerProtocolException.class,
        () -> store.importGroupBlobs(runtime(), Map.of(digest, source), "team/app", "ci", "local"));
    assertEquals(DockerErrorCode.DIGEST_INVALID, error.code());
    assertEquals(1, dao.reusedAssetPaths.size());
  }

  @Test
  void putBlobReusesExistingAssetBlobBeforeUploadingContentAddressedObject() {
    DockerDigest digest = DockerDigest.parse(
        "sha256:aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa");
    RecordingAssetDao assetDao = new RecordingAssetDao(existingBlob(digest, "existing-object"));
    RecordingBlobStorage storage = new RecordingBlobStorage();
    DockerBlobStore blobStore = new DockerBlobStore(
        assetDao,
        new FixedBlobStorageRegistry(storage),
        mock(AssetMetadataCache.class),
        null);

    DockerBlobStore.StoredBlob stored = blobStore.putBlob(
        runtime(),
        digest,
        new ByteArrayInputStream("ignored".getBytes(java.nio.charset.StandardCharsets.UTF_8)),
        7,
        "application/octet-stream",
        "alice",
        "127.0.0.1");

    assertEquals(0, storage.putCalls);
    assertEquals("existing-object", stored.blob().objectKey());
    assertEquals(List.of("docker/blobs/sha256/aa/" + digest.hex()), assetDao.reusedAssetPaths);
  }

  @Test
  void putBlobDeletesUploadedObjectOnPersistFailureOnlyWhenDatabaseHasNoLiveReference() {
    DockerDigest digest = DockerDigest.parse(
        "sha256:bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb");
    RecordingAssetDao assetDao = new RecordingAssetDao(null);
    assetDao.failAssetPersist = true;
    RecordingBlobStorage storage = new RecordingBlobStorage();
    DockerBlobStore blobStore = new DockerBlobStore(
        assetDao,
        new FixedBlobStorageRegistry(storage),
        mock(AssetMetadataCache.class),
        null);

    RuntimeException thrown = org.junit.jupiter.api.Assertions.assertThrows(RuntimeException.class,
        () -> blobStore.putBlob(
            runtime(),
            digest,
            new ByteArrayInputStream("content".getBytes(java.nio.charset.StandardCharsets.UTF_8)),
            7,
            "application/octet-stream",
            "alice",
            "127.0.0.1"));

    assertEquals("persist failed", thrown.getMessage());
    assertEquals(1, storage.deleted.size());
    assertEquals("docker/blobs/sha256/bb/" + digest.hex(), storage.deleted.get(0).objectKey());
  }

  @Test
  void putBlobKeepsUploadedObjectOnPersistFailureWhenAnotherRowAlreadyReferencesIt() {
    DockerDigest digest = DockerDigest.parse(
        "sha256:cccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccc");
    RecordingAssetDao assetDao = new RecordingAssetDao(null);
    assetDao.failAssetPersist = true;
    assetDao.hasLiveBlobForObjectKey = true;
    RecordingBlobStorage storage = new RecordingBlobStorage();
    DockerBlobStore blobStore = new DockerBlobStore(
        assetDao,
        new FixedBlobStorageRegistry(storage),
        mock(AssetMetadataCache.class),
        null);

    org.junit.jupiter.api.Assertions.assertThrows(RuntimeException.class,
        () -> blobStore.putBlob(
            runtime(),
            digest,
            new ByteArrayInputStream("content".getBytes(java.nio.charset.StandardCharsets.UTF_8)),
            7,
            "application/octet-stream",
            "alice",
            "127.0.0.1"));

    assertTrue(storage.deleted.isEmpty());
  }

  @Test
  void truncatedWholePutRetainsTheSizeErrorAndCannotPublish() {
    var storage = new RecordingBlobStorage();
    var assets = new RecordingAssetDao(null);
    var blobs = new DockerBlobStore(assets, new FixedBlobStorageRegistry(storage),
        mock(AssetMetadataCache.class), null);
    var failure = org.junit.jupiter.api.Assertions.assertThrows(DockerProtocolException.class,
        () -> blobs.putVerifiedBlob(runtime(), DockerDigest.parse("sha256:" + "a".repeat(64)),
            new ByteArrayInputStream(new byte[2]), 3, "application/octet-stream", "alice", "127.0.0.1"));

    assertEquals(400, failure.status());
    assertEquals(DockerErrorCode.SIZE_INVALID, failure.code());
    assertTrue(assets.reusedAssetPaths.isEmpty());
  }

  @Test
  void putVerifiedBlobDeletesUploadedObjectWhenStreamDigestDoesNotMatchExpectedDigest() {
    DockerDigest expected = DockerDigest.parse(
        "sha256:dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd");
    RecordingAssetDao assetDao = new RecordingAssetDao(null);
    RecordingBlobStorage storage = new RecordingBlobStorage();
    DockerBlobStore blobStore = new DockerBlobStore(
        assetDao,
        new FixedBlobStorageRegistry(storage),
        mock(AssetMetadataCache.class),
        null);

    DockerProtocolException thrown = org.junit.jupiter.api.Assertions.assertThrows(DockerProtocolException.class,
        () -> blobStore.putVerifiedBlob(
            runtime(),
            expected,
            new ByteArrayInputStream("actual-content".getBytes(java.nio.charset.StandardCharsets.UTF_8)),
            "actual-content".length(),
            "application/octet-stream",
            "alice",
            "127.0.0.1"));

    assertEquals(DockerErrorCode.DIGEST_INVALID, thrown.code());
    assertEquals(1, storage.deleted.size());
    assertEquals("docker/blobs/sha256/dd/" + expected.hex(), storage.deleted.get(0).objectKey());
  }

  @Test
  void interruptedReuseVerificationRemovesStagingWithoutPublishing(
      @org.junit.jupiter.api.io.TempDir java.nio.file.Path staging) throws Exception {
    DockerDigest digest = DockerDigest.parse("sha256:" + "a".repeat(64));
    RecordingAssetDao assetDao = new RecordingAssetDao(existingBlob(digest, "existing-object"));
    BlobStorage storage = mock(BlobStorage.class);
    when(storage.stagingDirectory()).thenReturn(Optional.of(staging));
    DockerBlobStore blobStore = new DockerBlobStore(assetDao,
        new FixedBlobStorageRegistry(storage), mock(AssetMetadataCache.class), null);
    InputStream interrupted = new java.io.SequenceInputStream(new ByteArrayInputStream(new byte[] {1, 2, 3}),
        new InputStream() {
          @Override public int read() throws java.io.IOException { throw new java.io.IOException("interrupted verification"); }
        });

    var failure = org.junit.jupiter.api.Assertions.assertThrows(java.io.UncheckedIOException.class,
        () -> blobStore.putVerifiedBlob(runtime(), digest, interrupted, 7,
            "application/octet-stream", "alice", "127.0.0.1"));
    assertEquals("interrupted verification", failure.getCause().getMessage());
    assertTrue(assetDao.reusedAssetPaths.isEmpty());
    verify(storage, never()).put(any(), any(), any(), org.mockito.ArgumentMatchers.anyLong(), any());
    verify(storage, never()).delete(any());
    try (var files = java.nio.file.Files.list(staging)) {
      assertEquals(0, files.count(), "partially staged verified bytes must be removed after an I/O failure");
    }
  }

  private static RepositoryRuntime runtime() {
    return new RepositoryRuntime(
        10L,
        "docker-hosted",
        RepositoryFormat.DOCKER,
        RepositoryType.HOSTED,
        "docker-hosted",
        true,
        1L,
        "ALLOW",
        null,
        null,
        true,
        null,
        null,
        null,
        true,
        null,
        null,
        null,
        true,
        5000,
        null,
        List.of());
  }

  private static AssetBlobRecord existingBlob(DockerDigest digest, String objectKey) {
    Instant now = Instant.now();
    return new AssetBlobRecord(
        300L,
        1L,
        "test:" + objectKey,
        PersistenceHashes.blobRefHash("test:" + objectKey),
        objectKey,
        PersistenceHashes.objectKeyHash(objectKey),
        null,
        digest.hex(),
        null,
        7,
        "application/octet-stream",
        "alice",
        "127.0.0.1",
        now,
        now,
        Map.of("dockerDigest", digest.value()));
  }

  private static final class RecordingAssetDao extends AssetDaoAdapter {
    private final AssetBlobRecord reusableBlob;
    private final List<String> reusedAssetPaths = new ArrayList<>();
    private boolean failAssetPersist;
    private boolean hasLiveBlobForObjectKey;

    private RecordingAssetDao(AssetBlobRecord reusableBlob) {
      super(null, null);
      this.reusableBlob = reusableBlob;
    }

    @Override
    public Optional<AssetBlobRecord> findReusableBlobBySha256(long blobStoreId, String sha256, long size) {
      return Optional.ofNullable(reusableBlob)
          .filter(blob -> blob.blobStoreId() == blobStoreId)
          .filter(blob -> blob.size() == size)
          .filter(blob -> blob.sha256().equals(sha256));
    }

    @Override
    public AssetBlobRecord insertBlobOrFindExisting(AssetBlobRecord record) {
      return record.withId(301L);
    }

    @Override
    public Optional<AssetRecord> findAssetByPath(long repositoryId, String path) {
      return Optional.empty();
    }

    @Override
    public Optional<AssetRecord> findDockerBlobAssetBySha256(long repositoryId, String sha256) {
      return Optional.empty();
    }

    @Override
    public OptionalLong tryInsertAsset(AssetRecord record) {
      if (failAssetPersist) {
        throw new RuntimeException("persist failed");
      }
      reusedAssetPaths.add(record.path());
      return OptionalLong.of(400L);
    }

    @Override
    public boolean hasLiveBlobForObjectKeyHash(long blobStoreId, byte[] objectKeyHash) {
      return hasLiveBlobForObjectKey;
    }
  }

  private static final class FixedBlobStorageRegistry extends BlobStorageRegistry {
    private final BlobStorage storage;

    private FixedBlobStorageRegistry(BlobStorage storage) {
      super(null, java.util.List.of(), false, null, null);
      this.storage = storage;
    }

    @Override
    public BlobStorage forBlobStoreId(long blobStoreId) {
      return storage;
    }
  }

  private static final class RecordingBlobStorage implements BlobStorage {
    private final List<BlobReference> deleted = new ArrayList<>();
    private int putCalls;

    @Override
    public BlobReference put(String repository, String logicalPath, InputStream content, long size, String sha256) {
      putCalls++;
      // Simulate a length-bound storage client that returns before reading EOF.
      try {
        byte[] bytes = new byte[Math.toIntExact(size)];
        content.readNBytes(bytes, 0, bytes.length);
      } catch (java.io.IOException e) {
        throw new java.io.UncheckedIOException(e);
      }
      return new BlobReference("test", logicalPath, sha256, size);
    }

    @Override
    public Optional<InputStream> get(BlobReference reference) {
      return Optional.empty();
    }

    @Override
    public boolean exists(BlobReference reference) {
      return false;
    }

    @Override
    public Optional<BlobObjectMetadata> stat(BlobReference reference) {
      return Optional.empty();
    }

    @Override
    public void delete(BlobReference reference) {
      deleted.add(reference);
    }
  }
}
