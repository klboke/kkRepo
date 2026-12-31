package com.github.klboke.kkrepo.server.goartifact;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.github.klboke.kkrepo.core.BlobReference;
import com.github.klboke.kkrepo.core.BlobStorage;
import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.persistence.jdbc.api.AssetDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.BrowseNodeDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.ComponentDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.AssetBlobRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.AssetRecord;
import com.github.klboke.kkrepo.server.cache.AssetMetadataCache;
import com.github.klboke.kkrepo.server.proxy.PackageIntegrity;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import com.github.klboke.kkrepo.server.transaction.TransientTransactionRetry;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.dao.CannotAcquireLockException;

class GoAssetWriterTest {
  private static final String PATH = "example.com/acme/demo/@v/v1.2.3.zip";

  private static final byte[] ARCHIVE = moduleZip();

  private static byte[] moduleZip() {
    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    try (var zip = new ZipOutputStream(bytes)) {
      zip.putNextEntry(new ZipEntry("example.com/acme/demo@v1.2.3/go.mod"));
      zip.write("module example.com/acme/demo".getBytes(StandardCharsets.UTF_8));
    } catch (IOException e) {
      throw new AssertionError(e);
    }
    return bytes.toByteArray();
  }

  @Test
  void truncatedDirectoryFailsBeforeBlobReuseOrUpload() {
    Fixture fixture = fixture();
    byte[] truncated = Arrays.copyOf(ARCHIVE, ARCHIVE.length - 22);
    assertThrows(PackageIntegrity.InvalidPackage.class, () -> fixture.writer.write(
        runtime(), fixture.storage, 7L, GoPath.parse(PATH), new ByteArrayInputStream(truncated), Map.of()));
    verify(fixture.assetDao, never()).findReusableBlobBySha256(anyLong(), anyString(), anyLong());
    verify(fixture.storage, never()).putFile(anyString(), anyString(), any(), anyString());
  }

  @Test
  void writesNewComponentAssetAndKeepsResponseBody() throws Exception {
    Fixture fixture = fixture();
    stubUploadedBlob(fixture);
    when(fixture.assetDao.findAssetByPath(10L, PATH)).thenReturn(Optional.empty());
    when(fixture.componentDao.upsertReturningId(any())).thenReturn(3L);
    when(fixture.assetDao.tryInsertAsset(any())).thenReturn(OptionalLong.of(11L));

    GoAssetWriter.Stored stored = fixture.writer.write(
        runtime(), fixture.storage, 7L, GoPath.parse(PATH),
        new ByteArrayInputStream(ARCHIVE), Map.of(), true);

    assertEquals(11L, stored.asset().id());
    assertEquals("example.com/acme/demo", stored.asset().attributes().get("module"));
    assertEquals("v1.2.3", stored.asset().attributes().get("version"));
    assertArrayEquals(ARCHIVE, stored.openBody().readAllBytes());
    verify(fixture.componentDao).upsertReturningId(any());
    verify(fixture.browseNodeDao).upsertPathAncestors(10L, PATH, 11L, 3L);
    verify(fixture.cache).evictAfterCommit(10L, PATH);
  }

  @Test
  void updatesExistingAssetAndMarksPreviousBlobDeleted() {
    Fixture fixture = fixture();
    stubUploadedBlob(fixture);
    AssetRecord existing = asset(11L, 99L);
    when(fixture.assetDao.findAssetByPath(10L, PATH)).thenReturn(Optional.of(existing));
    when(fixture.componentDao.upsertReturningId(any())).thenReturn(3L);

    GoAssetWriter.Stored stored = fixture.writer.write(
        runtime(), fixture.storage, 7L, GoPath.parse(PATH),
        new ByteArrayInputStream(ARCHIVE), Map.of());

    assertEquals(2L, stored.asset().assetBlobId());
    verify(fixture.assetDao).updateAssetBlobBindingAndMetadata(
        eq(11L), eq(3L), eq(2L), eq("PACKAGE"), eq("application/zip"),
        eq((long) ARCHIVE.length), any(Instant.class), any());
    verify(fixture.assetDao).markBlobDeletedIfUnreferenced(99L, "asset replaced");
  }

  @Test
  void recoversFromConcurrentAssetInsert() {
    Fixture fixture = fixture();
    stubUploadedBlob(fixture);
    AssetRecord winner = asset(12L, 88L);
    when(fixture.assetDao.findAssetByPath(10L, PATH))
        .thenReturn(Optional.empty(), Optional.of(winner));
    when(fixture.componentDao.upsertReturningId(any())).thenReturn(3L);
    when(fixture.assetDao.tryInsertAsset(any())).thenReturn(OptionalLong.empty());

    GoAssetWriter.Stored stored = fixture.writer.write(
        runtime(), fixture.storage, 7L, GoPath.parse(PATH),
        new ByteArrayInputStream(ARCHIVE), Map.of());

    assertEquals(12L, stored.asset().id());
    verify(fixture.assetDao).updateAssetBlobBindingAndMetadata(
        eq(12L), eq(3L), eq(2L), anyString(), anyString(), eq((long) ARCHIVE.length), any(), any());
    verify(fixture.assetDao).markBlobDeletedIfUnreferenced(88L, "asset replaced");
  }

  @Test
  void reusesExistingBlobWithoutUploadingAndRecoversDeletedBlobForRemoteAttributes() {
    Fixture reusable = fixture();
    AssetBlobRecord blob = blob(5L, "object");
    when(reusable.assetDao.findReusableBlobBySha256(eq(7L), anyString(), eq((long) ARCHIVE.length)))
        .thenReturn(Optional.of(blob));
    when(reusable.assetDao.findAssetByPath(10L, PATH)).thenReturn(Optional.empty());
    when(reusable.componentDao.upsertReturningId(any())).thenReturn(3L);
    when(reusable.assetDao.tryInsertAsset(any())).thenReturn(OptionalLong.of(11L));

    GoAssetWriter.Stored reused = reusable.writer.write(
        runtime(), reusable.storage, 7L, GoPath.parse(PATH),
        new ByteArrayInputStream(ARCHIVE), Map.of());
    assertEquals(5L, reused.blob().id());
    verify(reusable.storage, never()).putFile(anyString(), anyString(), any(), anyString());

    Fixture recovered = fixture();
    BlobReference uploaded = new BlobReference("bucket", "uploaded", "sha256", 7L);
    when(recovered.storage.putFile(eq("go"), eq(PATH), any(Path.class), anyString()))
        .thenReturn(uploaded);
    when(recovered.assetDao.recoverDeletedBlobBySha256(eq(7L), anyString(), eq((long) ARCHIVE.length)))
        .thenReturn(Optional.of(blob));
    when(recovered.assetDao.findAssetByPath(10L, PATH)).thenReturn(Optional.empty());
    when(recovered.componentDao.upsertReturningId(any())).thenReturn(3L);
    when(recovered.assetDao.tryInsertAsset(any())).thenReturn(OptionalLong.of(11L));
    when(recovered.assetDao.hasLiveBlobForObjectKeyHash(eq(7L), any())).thenReturn(false);

    GoAssetWriter.Stored restored = recovered.writer.write(
        runtime(), recovered.storage, 7L, GoPath.parse(PATH),
        new ByteArrayInputStream(ARCHIVE),
        Map.of("remoteEtag", "etag"));

    assertEquals("etag", restored.blob().attributes().get("remoteEtag"));
    verify(recovered.assetDao).updateBlobAttributes(5L, Map.of("remoteEtag", "etag"));
    verify(recovered.storage).delete(uploaded);
  }

  @Test
  void cleansUploadedBlobWhenMetadataPersistenceFails() {
    Fixture fixture = fixture();
    BlobReference uploaded = new BlobReference("bucket", "uploaded", "sha256", 7L);
    when(fixture.assetDao.findReusableBlobBySha256(eq(7L), anyString(), eq((long) ARCHIVE.length)))
        .thenReturn(Optional.empty());
    when(fixture.storage.putFile(eq("go"), eq(PATH), any(Path.class), anyString()))
        .thenReturn(uploaded);
    when(fixture.assetDao.findAssetByPath(10L, PATH)).thenReturn(Optional.empty());
    when(fixture.assetDao.insertBlobOrFindExisting(any()))
        .thenThrow(new IllegalStateException("database unavailable"));
    when(fixture.assetDao.hasLiveBlobForObjectKeyHash(eq(7L), any())).thenReturn(false);

    assertThrows(IllegalStateException.class, () -> fixture.writer.write(
        runtime(), fixture.storage, 7L, GoPath.parse(PATH),
        new ByteArrayInputStream(ARCHIVE), Map.of()));

    verify(fixture.storage).delete(uploaded);
  }

  @Test
  void publishesHostedModInfoAndZipInsideOneTransaction() throws Exception {
    AssetDao assetDao = mock(AssetDao.class);
    ComponentDao componentDao = mock(ComponentDao.class);
    BrowseNodeDao browseNodeDao = mock(BrowseNodeDao.class);
    AssetMetadataCache cache = mock(AssetMetadataCache.class);
    BlobStorage storage = mock(BlobStorage.class);
    TransientTransactionRetry retry = mock(TransientTransactionRetry.class);
    GoAssetWriter writer = new GoAssetWriter(assetDao, componentDao, browseNodeDao, cache, retry);
    AtomicLong blobIds = new AtomicLong(20L);
    AtomicLong assetIds = new AtomicLong(40L);
    when(assetDao.findReusableBlobBySha256(eq(7L), anyString(), anyLong()))
        .thenReturn(Optional.empty());
    when(storage.putFile(eq("go-hosted"), anyString(), any(Path.class), anyString()))
        .thenAnswer(invocation -> new BlobReference(
            "bucket", invocation.getArgument(1), invocation.getArgument(3), 7L));
    when(assetDao.insertBlobOrFindExisting(any())).thenAnswer(invocation ->
        ((AssetBlobRecord) invocation.getArgument(0)).withId(blobIds.incrementAndGet()));
    when(assetDao.findAssetByPath(eq(10L), anyString())).thenReturn(Optional.empty());
    when(componentDao.upsertReturningId(any())).thenReturn(3L);
    when(assetDao.tryInsertAsset(any())).thenAnswer(invocation ->
        OptionalLong.of(assetIds.incrementAndGet()));
    when(retry.executeIfNoTransaction(anyString(), any())).thenAnswer(invocation -> {
      @SuppressWarnings("unchecked")
      Supplier<GoAssetWriter.ReleaseStored> callback = invocation.getArgument(1);
      return callback.get();
    });
    Path archive = Files.createTempFile("go-writer-test-", ".zip");
    Files.writeString(archive, "archive", StandardCharsets.UTF_8);
    GoPath module = GoPath.versioned("example.com/acme/demo", "v1.2.3", GoAssetKind.MODULE);
    GoPath info = GoPath.versioned("example.com/acme/demo", "v1.2.3", GoAssetKind.INFO);
    GoPath zip = GoPath.versioned("example.com/acme/demo", "v1.2.3", GoAssetKind.PACKAGE);

    try {
      GoAssetWriter.ReleaseStored stored = writer.writeHostedRelease(
          hostedRuntime(), storage, 7L,
          module, "module example.com/acme/demo\n".getBytes(StandardCharsets.UTF_8),
          info, "{\"Version\":\"v1.2.3\"}".getBytes(StandardCharsets.UTF_8),
          zip, archive, "alice", "127.0.0.1", false);

      assertEquals(module.path(), stored.module().asset().path());
      assertEquals(info.path(), stored.info().asset().path());
      assertEquals(zip.path(), stored.archive().asset().path());
      verify(retry).executeIfNoTransaction(anyString(), any());
      ArgumentCaptor<AssetBlobRecord> blobs = ArgumentCaptor.forClass(AssetBlobRecord.class);
      verify(assetDao, org.mockito.Mockito.times(3)).insertBlobOrFindExisting(blobs.capture());
      assertTrue(blobs.getAllValues().stream().allMatch(blob -> "alice".equals(blob.createdBy())));
      assertTrue(blobs.getAllValues().stream()
          .allMatch(blob -> "127.0.0.1".equals(blob.createdByIp())));
    } finally {
      Files.deleteIfExists(archive);
    }
  }

  @Test
  void letsTransactionRetryReplayBrowseDeadlocksInsteadOfCommittingPartialMetadata() {
    AssetDao assetDao = mock(AssetDao.class);
    ComponentDao componentDao = mock(ComponentDao.class);
    BrowseNodeDao browseNodeDao = mock(BrowseNodeDao.class);
    AssetMetadataCache cache = mock(AssetMetadataCache.class);
    BlobStorage storage = mock(BlobStorage.class);
    TransientTransactionRetry retry = mock(TransientTransactionRetry.class);
    GoAssetWriter writer = new GoAssetWriter(
        assetDao, componentDao, browseNodeDao, cache, retry);
    AtomicLong assetIds = new AtomicLong(40L);
    AtomicLong browseAttempts = new AtomicLong();
    when(assetDao.findReusableBlobBySha256(eq(7L), anyString(), anyLong()))
        .thenReturn(Optional.empty());
    when(storage.putFile(eq("go"), eq(PATH), any(Path.class), anyString()))
        .thenReturn(new BlobReference("bucket", "uploaded", "sha256", 7L));
    when(assetDao.insertBlobOrFindExisting(any()))
        .thenAnswer(invocation -> ((AssetBlobRecord) invocation.getArgument(0)).withId(2L));
    when(assetDao.findAssetByPath(10L, PATH)).thenReturn(Optional.empty());
    when(componentDao.upsertReturningId(any())).thenReturn(3L);
    when(assetDao.tryInsertAsset(any())).thenAnswer(invocation ->
        OptionalLong.of(assetIds.incrementAndGet()));
    org.mockito.Mockito.doAnswer(invocation -> {
      if (browseAttempts.incrementAndGet() == 1L) {
        throw new CannotAcquireLockException("simulated MySQL deadlock");
      }
      return null;
    }).when(browseNodeDao).upsertPathAncestors(eq(10L), eq(PATH), anyLong(), eq(3L));
    when(retry.executeIfNoTransaction(anyString(), any())).thenAnswer(invocation -> {
      @SuppressWarnings("unchecked")
      Supplier<GoAssetWriter.Stored> callback = invocation.getArgument(1);
      try {
        return callback.get();
      } catch (CannotAcquireLockException expected) {
        return callback.get();
      }
    });

    GoAssetWriter.Stored stored = writer.write(
        runtime(), storage, 7L, GoPath.parse(PATH),
        new ByteArrayInputStream(ARCHIVE), Map.of());

    assertEquals(42L, stored.asset().id());
    verify(browseNodeDao, times(2)).upsertPathAncestors(
        eq(10L), eq(PATH), anyLong(), eq(3L));
    verify(assetDao, times(2)).tryInsertAsset(any());
  }

  @Test
  void rejectsMismatchedHostedReleaseCoordinatesBeforeUploading() {
    Fixture fixture = fixture();
    GoPath module = GoPath.versioned("example.com/acme/demo", "v1.2.3", GoAssetKind.MODULE);
    GoPath wrongInfo = GoPath.versioned("example.com/acme/demo", "v1.2.4", GoAssetKind.INFO);
    GoPath archive = GoPath.versioned("example.com/acme/demo", "v1.2.3", GoAssetKind.PACKAGE);

    assertThrows(IllegalArgumentException.class, () -> fixture.writer.writeHostedRelease(
        hostedRuntime(), fixture.storage, 7L,
        module, new byte[] {1}, wrongInfo, new byte[] {2}, archive,
        Path.of("unused.zip"), "alice", "127.0.0.1", false));

    verify(fixture.storage, never()).putFile(anyString(), anyString(), any(), anyString());
  }

  @Test
  void cleansHostedUploadsAndKeepsReusableArchiveWhenWritePolicyRejectsRelease() throws Exception {
    AssetDao assetDao = mock(AssetDao.class);
    ComponentDao componentDao = mock(ComponentDao.class);
    BrowseNodeDao browseNodeDao = mock(BrowseNodeDao.class);
    AssetMetadataCache cache = mock(AssetMetadataCache.class);
    BlobStorage storage = mock(BlobStorage.class);
    GoAssetWriter writer = new GoAssetWriter(assetDao, componentDao, browseNodeDao, cache, null);
    AssetBlobRecord reusableArchive = blob(5L, "reused-archive");
    when(assetDao.findReusableBlobBySha256(eq(7L), anyString(), anyLong()))
        .thenAnswer(invocation -> ((Long) invocation.getArgument(2)) == 7L
            ? Optional.of(reusableArchive)
            : Optional.empty());
    when(storage.putFile(eq("go-hosted"), anyString(), any(Path.class), anyString()))
        .thenAnswer(invocation -> new BlobReference(
            "bucket", invocation.getArgument(1), invocation.getArgument(3),
            Files.size(invocation.getArgument(2))));
    when(assetDao.findAssetByPath(eq(10L), anyString())).thenReturn(Optional.of(asset(11L, 99L)));
    Path archiveFile = Files.createTempFile("go-hosted-rejected-", ".zip");
    Files.writeString(archiveFile, "archive", StandardCharsets.UTF_8);
    GoPath module = GoPath.versioned("example.com/acme/demo", "v1.2.3", GoAssetKind.MODULE);
    GoPath info = GoPath.versioned("example.com/acme/demo", "v1.2.3", GoAssetKind.INFO);
    GoPath archive = GoPath.versioned("example.com/acme/demo", "v1.2.3", GoAssetKind.PACKAGE);

    try {
      assertThrows(com.github.klboke.kkrepo.server.runtime.RepositoryExceptions.WritePolicyDenied.class,
          () -> writer.writeHostedRelease(
              hostedRuntime(), storage, 7L,
              module, new byte[] {1}, info, new byte[] {2}, archive, archiveFile,
              "alice", "127.0.0.1", false));
    } finally {
      Files.deleteIfExists(archiveFile);
    }

    verify(storage, times(2)).putFile(eq("go-hosted"), anyString(), any(Path.class), anyString());
    verify(storage, times(2)).delete(any());
  }

  @Test
  void removesBufferedTempWhenProxyBodyFailsBeforeUpload() {
    Fixture fixture = fixture();

    assertThrows(NullPointerException.class, () -> fixture.writer.write(
        runtime(), fixture.storage, 7L, GoPath.parse(PATH), null, Map.of()));

    verify(fixture.storage, never()).putFile(anyString(), anyString(), any(), anyString());
  }

  @Test
  void cleansMetadataUploadsWhenHostedArchiveCannotBeRead() {
    Fixture fixture = fixture();
    when(fixture.storage.putFile(eq("go-hosted"), anyString(), any(Path.class), anyString()))
        .thenAnswer(invocation -> new BlobReference(
            "bucket", invocation.getArgument(1), invocation.getArgument(3), 1L));
    GoPath module = GoPath.versioned("example.com/acme/demo", "v1.2.3", GoAssetKind.MODULE);
    GoPath info = GoPath.versioned("example.com/acme/demo", "v1.2.3", GoAssetKind.INFO);
    GoPath archive = GoPath.versioned("example.com/acme/demo", "v1.2.3", GoAssetKind.PACKAGE);

    assertThrows(IllegalStateException.class, () -> fixture.writer.writeHostedRelease(
        hostedRuntime(), fixture.storage, 7L,
        module, new byte[] {1}, info, new byte[] {2}, archive,
        Path.of("missing-go-module-archive.zip"), "alice", "127.0.0.1", false));

    verify(fixture.storage, times(2)).delete(any());
  }

  private static void stubUploadedBlob(Fixture fixture) {
    when(fixture.assetDao.findReusableBlobBySha256(eq(7L), anyString(), anyLong()))
        .thenReturn(Optional.empty());
    when(fixture.storage.putFile(eq("go"), anyString(), any(Path.class), anyString()))
        .thenAnswer(invocation -> new BlobReference(
            "bucket", invocation.getArgument(1), invocation.getArgument(3), 7L));
    when(fixture.assetDao.insertBlobOrFindExisting(any()))
        .thenAnswer(invocation -> ((AssetBlobRecord) invocation.getArgument(0)).withId(2L));
  }

  private static Fixture fixture() {
    AssetDao assetDao = mock(AssetDao.class);
    ComponentDao componentDao = mock(ComponentDao.class);
    BrowseNodeDao browseNodeDao = mock(BrowseNodeDao.class);
    AssetMetadataCache cache = mock(AssetMetadataCache.class);
    BlobStorage storage = mock(BlobStorage.class);
    return new Fixture(
        assetDao, componentDao, browseNodeDao, cache, storage,
        new GoAssetWriter(assetDao, componentDao, browseNodeDao, cache, null));
  }

  private static RepositoryRuntime runtime() {
    return new RepositoryRuntime(
        10L, "go", RepositoryFormat.GO, RepositoryType.PROXY, "go", true, 7L,
        null, null, null, true, "https://proxy.golang.org/",
        60, 60, true, null, List.of());
  }

  private static RepositoryRuntime hostedRuntime() {
    return new RepositoryRuntime(
        10L, "go-hosted", RepositoryFormat.GO, RepositoryType.HOSTED, "go-hosted", true, 7L,
        "ALLOW_ONCE", null, null, true, null, 60, 60, true, null, List.of());
  }

  private static AssetRecord asset(long id, long blobId) {
    return new AssetRecord(
        id, 10L, 3L, blobId, RepositoryFormat.GO, PATH, null,
        "v1.2.3.zip", "PACKAGE", "application/zip", 7L,
        null, Instant.EPOCH, Map.of());
  }

  private static AssetBlobRecord blob(long id, String objectKey) {
    return new AssetBlobRecord(
        id, 7L, "blob://bucket/" + objectKey, null, objectKey, null,
        "sha1", "sha256", "md5", 7L, "application/zip", "proxy", "upstream",
        Instant.EPOCH, Instant.EPOCH, Map.of());
  }

  private record Fixture(
      AssetDao assetDao,
      ComponentDao componentDao,
      BrowseNodeDao browseNodeDao,
      AssetMetadataCache cache,
      BlobStorage storage,
      GoAssetWriter writer) {
  }
}
