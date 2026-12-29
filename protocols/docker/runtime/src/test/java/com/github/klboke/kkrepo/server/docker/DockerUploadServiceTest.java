package com.github.klboke.kkrepo.server.docker;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import com.github.klboke.kkrepo.core.BlobObjectKeys;
import com.github.klboke.kkrepo.core.BlobObjectMetadata;
import com.github.klboke.kkrepo.core.BlobReference;
import com.github.klboke.kkrepo.core.BlobStorage;
import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.persistence.jdbc.api.AssetDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.DockerUploadDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.PersistenceHashes;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.AssetBlobRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.AssetRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.docker.DockerUploadChunkRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.docker.DockerUploadSessionRecord;
import com.github.klboke.kkrepo.protocol.docker.DockerDigest;
import com.github.klboke.kkrepo.protocol.docker.DockerErrorCode;
import com.github.klboke.kkrepo.protocol.docker.DockerProtocolException;
import com.github.klboke.kkrepo.server.cache.AssetMetadataCache;
import com.github.klboke.kkrepo.server.runtime.BlobStorageRegistry;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

class DockerUploadServiceTest {
  @Test
  void crossImageMountRequiresSourceImageReference() {
    DockerUploadDao uploadDao = mock(DockerUploadDao.class);
    DockerBlobStore blobStore = mock(DockerBlobStore.class);
    DockerManifestStore manifestStore = mock(DockerManifestStore.class);
    DockerUploadService service = service(uploadDao, blobStore, manifestStore, 3600);
    RepositoryRuntime runtime = hostedRuntime();
    DockerDigest digest = DockerDigest.parse("sha256:aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa");
    DockerBlobStore.StoredBlob sourceBlob = storedBlob(runtime, digest);
    DockerBlobStore.StoredBlob mountedBlob = storedBlob(runtime, digest);
    when(manifestStore.referencesBlob(runtime, "library/base", digest)).thenReturn(true);
    when(blobStore.findBlob(runtime, digest)).thenReturn(java.util.Optional.of(sourceBlob));
    when(blobStore.mountBlob(runtime, runtime, sourceBlob, digest, "team/app", "user", "127.0.0.1"))
        .thenReturn(java.util.Optional.of(mountedBlob));

    DockerUploadService.UploadStatus status = service.start(
        runtime, "team/app", digest.value(), "library/base", runtime, "user", "127.0.0.1");

    assertEquals(true, status.mounted());
    verify(uploadDao, never()).insertSession(any(DockerUploadSessionRecord.class));
  }

  @Test
  void crossImageMountFallsBackToUploadWhenSourceImageDoesNotReferenceDigest() {
    DockerUploadDao uploadDao = mock(DockerUploadDao.class);
    DockerBlobStore blobStore = mock(DockerBlobStore.class);
    DockerManifestStore manifestStore = mock(DockerManifestStore.class);
    DockerUploadService service = service(uploadDao, blobStore, manifestStore, 3600);
    RepositoryRuntime runtime = hostedRuntime();
    DockerDigest digest = DockerDigest.parse("sha256:aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa");
    when(manifestStore.referencesBlob(runtime, "library/base", digest)).thenReturn(false);

    DockerUploadService.UploadStatus status = service.start(
        runtime, "team/app", digest.value(), "library/base", runtime, "user", "127.0.0.1");

    assertEquals(false, status.mounted());
    verify(blobStore, never()).mountBlob(eq(runtime), eq(runtime), any(), eq(digest), eq("team/app"), eq("user"), eq("127.0.0.1"));
    verify(uploadDao).insertSession(any(DockerUploadSessionRecord.class));
  }

  @Test
  void knownLengthFinalPutVerifiesTheOriginalStreamWithoutStagingAChunk() {
    var uploads = mock(DockerUploadDao.class);
    var blobs = mock(DockerBlobStore.class);
    var runtime = hostedRuntime();
    var service = service(uploads, blobs, null, 3600);
    var digest = DockerDigest.parse(
        "sha256:ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad");
    var body = new ByteArrayInputStream("abc".getBytes(java.nio.charset.StandardCharsets.UTF_8));
    when(uploads.lockSession("whole")).thenReturn(Optional.of(session("whole", runtime, 0)));
    when(blobs.putVerifiedBlob(eq(runtime), eq(digest), eq(body), eq(3L), eq("application/octet-stream"),
        eq("user"), eq("127.0.0.1"), isNull(), any())).thenAnswer(call -> {
          java.util.function.Function<java.util.function.Supplier<DockerBlobStore.StoredBlob>,
              DockerBlobStore.StoredBlob> publish = call.getArgument(8);
          return publish.apply(() -> storedBlob(runtime, digest));
        });

    assertThrows(DockerProtocolException.class, () -> service.complete(
        runtime, "whole", body, 3L, "1-3", digest, "user", "127.0.0.1"));
    var result = service.complete(runtime, "whole", body, 3L, "0-2", digest, "user", "127.0.0.1");

    assertEquals(3L, result.size());
    verify(uploads).completeSession("whole", digest.value(), digest.algorithm(), 3L);
    verify(blobs, never()).storage(runtime);
  }

  @Test
  void emptyPutVerifiesAndPublishesTheSinglePatchWithoutRewritingIt() {
    var patch = new SinglePatch("abc");

    assertEquals(3L, patch.complete().size());

    var order = inOrder(patch.storage, patch.assets, patch.uploads);
    order.verify(patch.storage).get(patch.ref);
    order.verify(patch.assets).tryInsertAsset(any());
    order.verify(patch.uploads).releaseChunk("one", 1L, patch.ref.objectKey());
    order.verify(patch.uploads).completeSession("one", patch.digest.value(), "sha256", 3L);
    verifyNoMoreInteractions(patch.storage);
  }

  @Test
  void deduplicationLeavesTheUnusedPatchForUploadCleanup() {
    var patch = new SinglePatch("abc");
    var winner = storedBlob(patch.runtime, patch.digest).blob();
    when(patch.assets.findReusableBlobBySha256(1L, patch.digest.hex(), 3L)).thenReturn(Optional.of(winner));

    patch.complete();

    verify(patch.storage).get(patch.ref);
    verifyNoMoreInteractions(patch.storage);
    verify(patch.uploads, never()).releaseChunk(any(), anyLong(), any());
    verify(patch.uploads).completeSession("one", patch.digest.value(), "sha256", 3L);
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void patchWithoutAMatchingWriterMarkerUsesTheOriginalVerifiedWriter(boolean differentKey) {
    var patch = new SinglePatch("abc");
    when(patch.uploads.lockSession("one")).thenReturn(Optional.of(session("one", patch.runtime, 3,
        differentKey ? Map.of(DockerUploadDao.PROMOTABLE_CHUNK, "other-key") : Map.of())));
    when(patch.storage.put(any(), any(), any(), eq(3L), eq(patch.digest.hex()))).thenAnswer(call -> {
      assertArrayEquals("abc".getBytes(StandardCharsets.UTF_8), call.getArgument(2, InputStream.class).readAllBytes());
      return new BlobReference("test", "fresh-key", patch.digest.hex(), 3L);
    });

    patch.complete();

    verify(patch.storage).put(any(), any(), any(), eq(3L), eq(patch.digest.hex()));
    verify(patch.uploads, never()).releaseChunk(any(), anyLong(), any());
  }

  @Test
  void lostPatchAcknowledgementCannotDeleteAnAlreadyPromotedObjectAfterSessionCleanup() {
    var patch = new SinglePatch("abc");
    when(patch.uploads.lockSession("one"))
        .thenReturn(Optional.of(session("one", patch.runtime, 0)))
        .thenReturn(Optional.of(session("one", patch.runtime, 0)))
        .thenReturn(Optional.empty());
    when(patch.uploads.nextChunkIndex("one")).thenReturn(0);
    doThrow(new IllegalStateException("lost acknowledgement")).when(patch.uploads)
        .appendChunk(eq("one"), eq(0), eq(0L), eq(2L), any(), eq(patch.ref.objectKey()), any(), eq(3L), eq(3L));
    when(patch.storage.putFile(any(), any(), any(), eq(patch.digest.hex()))).thenReturn(patch.ref);
    when(patch.assets.hasLiveBlobForObjectKeyHash(1L, PersistenceHashes.objectKeyHash(patch.ref.objectKey())))
        .thenReturn(true);

    assertThrows(IllegalStateException.class, () -> patch.service.append(patch.runtime, "one",
        new ByteArrayInputStream("abc".getBytes(StandardCharsets.UTF_8)), 3L, "0-2"));

    verify(patch.assets).hasLiveBlobForObjectKeyHash(1L, PersistenceHashes.objectKeyHash(patch.ref.objectKey()));
    verify(patch.storage, never()).delete(any());
  }

  @ParameterizedTest
  @CsvSource({"bad, DIGEST_INVALID", "ab, SIZE_INVALID", "abcd, SIZE_INVALID"})
  void singlePatchVerifiesStoredBytesEvenWhenTheRecordedDigestMatches(String bytes, DockerErrorCode expected) {
    var patch = new SinglePatch(bytes);

    var error = assertThrows(DockerProtocolException.class, patch::complete);

    assertEquals(expected, error.code());
    patch.verifyNotPublished();
  }

  @Test
  void concurrentZeroByteAppendPreventsSinglePatchPublication() {
    var patch = new SinglePatch("abc");
    when(patch.uploads.nextChunkIndex("one")).thenReturn(1, 2);

    var error = assertThrows(DockerProtocolException.class, patch::complete);

    assertEquals(416, error.status());
    assertEquals(DockerErrorCode.BLOB_UPLOAD_INVALID, error.code());
    patch.verifyNotPublished();
  }

  private static final class SinglePatch {
    final RepositoryRuntime runtime = hostedRuntime();
    final DockerDigest digest = DockerDigest.parse(
        "sha256:ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad");
    final BlobReference ref = new BlobReference("test",
        BlobObjectKeys.immutableObjectKey("", runtime.name(), digest.hex()), digest.hex(), 3L);
    final DockerUploadDao uploads = mock(DockerUploadDao.class);
    final AssetDao assets = mock(AssetDao.class);
    final BlobStorage storage = mock(BlobStorage.class);
    final DockerUploadService service;

    SinglePatch(String content) {
      var registry = mock(BlobStorageRegistry.class);
      when(registry.forBlobStoreId(runtime.blobStoreId())).thenReturn(storage);
      when(storage.get(ref)).thenAnswer(call ->
          Optional.of(new ByteArrayInputStream(content.getBytes(StandardCharsets.UTF_8))));
      when(uploads.lockSession("one")).thenReturn(Optional.of(session("one", runtime, 3,
          Map.of(DockerUploadDao.PROMOTABLE_CHUNK, ref.objectKey()))));
      when(uploads.nextChunkIndex("one")).thenReturn(1);
      when(uploads.listChunks("one")).thenReturn(List.of(new DockerUploadChunkRecord(
          1L, "one", 0, 0L, 2L, "blob://test/" + ref.objectKey(), ref.objectKey(), digest.hex(), 3L, Instant.now())));
      when(assets.insertBlobOrFindExisting(any())).thenAnswer(call ->
          call.getArgument(0, AssetBlobRecord.class).withId(300L));
      when(assets.tryInsertAsset(any())).thenReturn(OptionalLong.of(200L));
      var blobs = new DockerBlobStore(assets, registry, mock(AssetMetadataCache.class), null);
      service = service(uploads, blobs, null, 3600);
    }

    DockerUploadService.CompleteResult complete() {
      return service.complete(runtime, "one", InputStream.nullInputStream(), 0L, null, digest, "user", "127.0.0.1");
    }

    void verifyNotPublished() {
      verify(storage).get(ref);
      verifyNoMoreInteractions(storage);
      verify(assets, never()).insertBlobOrFindExisting(any());
      verify(assets, never()).tryInsertAsset(any());
      verify(uploads, never()).releaseChunk(any(), anyLong(), any());
      verify(uploads, never()).completeSession(any(), any(), any(), anyLong());
    }
  }

  @Test
  void completeReadsFinalChunkWhenContentLengthIsUnknown() {
    DockerUploadDao uploadDao = mock(DockerUploadDao.class);
    DockerBlobStore blobStore = mock(DockerBlobStore.class);
    DockerUploadService service = service(uploadDao, blobStore, null, 3600);
    RepositoryRuntime runtime = hostedRuntime();
    InMemoryBlobStorage storage = new InMemoryBlobStorage();
    List<DockerUploadChunkRecord> chunks = new ArrayList<>();
    AtomicReference<byte[]> storedBody = new AtomicReference<>();
    DockerDigest digest = DockerDigest.parse(
        "sha256:ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad");
    when(blobStore.storage(runtime)).thenReturn(storage);
    when(uploadDao.lockSession("upload-1"))
        .thenReturn(Optional.of(session("upload-1", runtime, 0)));
    when(uploadDao.nextChunkIndex("upload-1")).thenReturn(0);
    when(uploadDao.listChunks("upload-1")).thenAnswer(invocation -> List.copyOf(chunks));
    org.mockito.Mockito.doAnswer(invocation -> {
      chunks.add(new DockerUploadChunkRecord(
          1L,
          invocation.getArgument(0),
          invocation.getArgument(1),
          invocation.getArgument(2),
          invocation.getArgument(3),
          invocation.getArgument(4),
          invocation.getArgument(5),
          invocation.getArgument(6),
          invocation.getArgument(7),
          Instant.now()));
      return null;
    }).when(uploadDao).appendChunk(
        eq("upload-1"), eq(0), eq(0L), eq(2L), any(), any(), any(), eq(3L), eq(3L));
    when(blobStore.putVerifiedBlob(
        eq(runtime),
        eq(digest),
        any(InputStream.class),
        eq(3L),
        eq("application/octet-stream"),
        eq("user"),
        eq("127.0.0.1"), isNull(), any()))
        .thenAnswer(invocation -> {
          try (InputStream in = invocation.getArgument(2)) {
            storedBody.set(in.readAllBytes());
          }
          java.util.function.Function<java.util.function.Supplier<DockerBlobStore.StoredBlob>, DockerBlobStore.StoredBlob> publish = invocation.getArgument(8);
          return publish.apply(() -> storedBlob(runtime, digest));
        });

    DockerUploadService.CompleteResult result = service.complete(
        runtime,
        "upload-1",
        new ByteArrayInputStream("abc".getBytes(java.nio.charset.StandardCharsets.UTF_8)),
        -1L,
        null,
        digest,
        "user",
        "127.0.0.1");

    assertEquals(digest, result.digest());
    assertEquals(3L, result.size());
    assertArrayEquals("abc".getBytes(java.nio.charset.StandardCharsets.UTF_8), storedBody.get());
    verify(uploadDao).completeSession("upload-1", digest.value(), digest.algorithm(), 3L);
  }

  @ParameterizedTest
  @NullSource
  @ValueSource(longs = {-1L, 3L})
  void onlyUnknownLengthFinalChunksNeedStagingAfterAPatch(Long length) {
    DockerUploadDao uploadDao = mock(DockerUploadDao.class);
    DockerBlobStore blobStore = mock(DockerBlobStore.class);
    DockerUploadService service = service(uploadDao, blobStore, null, 3600);
    RepositoryRuntime runtime = hostedRuntime();
    InMemoryBlobStorage storage = new InMemoryBlobStorage();
    List<DockerUploadChunkRecord> chunks = new ArrayList<>();
    AtomicReference<byte[]> storedBody = new AtomicReference<>();
    DockerDigest digest = DockerDigest.parse(
        "sha256:bef57ec7f53a6d40beb640a780a639c83bc29ac8a9816f1fc6c5c6dcd93c4721");
    when(blobStore.storage(runtime)).thenReturn(storage);
    when(uploadDao.lockSession("upload-2"))
        .thenReturn(Optional.of(session("upload-2", runtime, 0)))
        .thenReturn(Optional.of(session("upload-2", runtime, 0)))
        .thenReturn(Optional.of(session("upload-2", runtime, 3)));
    when(uploadDao.nextChunkIndex("upload-2")).thenReturn(0, 0, 1, 1);
    when(uploadDao.listChunks("upload-2")).thenAnswer(invocation -> List.copyOf(chunks));
    org.mockito.Mockito.doAnswer(invocation -> {
      chunks.add(new DockerUploadChunkRecord(
          chunks.size() + 1L,
          invocation.getArgument(0),
          invocation.getArgument(1),
          invocation.getArgument(2),
          invocation.getArgument(3),
          invocation.getArgument(4),
          invocation.getArgument(5),
          invocation.getArgument(6),
          invocation.getArgument(7),
          Instant.now()));
      return null;
    }).when(uploadDao).appendChunk(
        eq("upload-2"), anyInt(), anyLong(), anyLong(),
        any(), any(), any(), anyLong(), anyLong());
    when(blobStore.putVerifiedBlob(
        eq(runtime),
        eq(digest),
        any(InputStream.class),
        eq(6L),
        eq("application/octet-stream"),
        eq("user"),
        eq("127.0.0.1"), isNull(), any()))
        .thenAnswer(invocation -> {
          try (InputStream in = invocation.getArgument(2)) {
            storedBody.set(in.readAllBytes());
          } catch (IOException e) {
            throw new UncheckedIOException(e);
          }
          java.util.function.Function<java.util.function.Supplier<DockerBlobStore.StoredBlob>, DockerBlobStore.StoredBlob> publish = invocation.getArgument(8);
          return publish.apply(() -> storedBlob(runtime, digest, 6));
        });

    service.append(runtime, "upload-2",
        new ByteArrayInputStream("abc".getBytes(java.nio.charset.StandardCharsets.UTF_8)), 3L, null);
    DockerUploadService.CompleteResult result = service.complete(
        runtime,
        "upload-2",
        new ByteArrayInputStream("def".getBytes(java.nio.charset.StandardCharsets.UTF_8)),
        length,
        "3-5",
        digest,
        "user",
        "127.0.0.1");

    assertEquals(digest, result.digest());
    assertEquals(6L, result.size());
    assertArrayEquals("abcdef".getBytes(java.nio.charset.StandardCharsets.UTF_8), storedBody.get());
    String first = DockerUploadService.uploadChunkPath("upload-2", 0);
    List<String> expected = length == null || length < 0
        ? List.of(first, DockerUploadService.uploadChunkPath("upload-2", 1)) : List.of(first);
    assertEquals(expected, storage.logicalPaths());
    assertEquals(expected.size(), chunks.size());
    verify(uploadDao).completeSession("upload-2", digest.value(), digest.algorithm(), 6L);
  }

  @Test
  void invalidFinalRangeAndOverflowFailBeforeReadingStoredChunksOrTheRequest() {
    var patch = new SinglePatch("abc");
    var body = new ByteArrayInputStream("def".getBytes(StandardCharsets.UTF_8));
    var range = assertThrows(DockerProtocolException.class, () -> patch.service.complete(
        patch.runtime, "one", body, 3L, "2-4", patch.digest, "user", "127.0.0.1"));
    assertEquals(416, range.status());
    var size = assertThrows(DockerProtocolException.class, () -> patch.service.complete(
        patch.runtime, "one", body, Long.MAX_VALUE, null, patch.digest, "user", "127.0.0.1"));
    assertEquals(DockerErrorCode.SIZE_INVALID, size.code());
    assertEquals(3, body.available());
    verifyNoMoreInteractions(patch.storage);
  }

  @Test
  void groupStatusHasTheHostedRangeWithoutReloadingTheValidatedSnapshot() {
    var dao = mock(DockerUploadDao.class);
    var service = service(dao, mock(DockerBlobStore.class), null, 3600);
    var runtime = hostedRuntime();
    var snapshot = session("upload-1", runtime, 3);
    when(dao.findSession("upload-1")).thenReturn(Optional.of(snapshot));
    var status = service.statusFromSession(runtime, snapshot);
    assertEquals("0-2", status.rangeHeader());
    assertEquals(service.status(runtime, "upload-1"), status);
    verify(dao).findSession("upload-1");
  }

  @Test
  void statusRejectsUploadSessionFromAnotherRepository() {
    DockerUploadDao uploadDao = mock(DockerUploadDao.class);
    DockerUploadService service = service(
        uploadDao, mock(DockerBlobStore.class), null, 3600);
    RepositoryRuntime runtime = hostedRuntime();
    RepositoryRuntime otherRuntime = dockerRuntime(99L, "other-docker-hosted");
    when(uploadDao.findSession("upload-1"))
        .thenReturn(Optional.of(session("upload-1", otherRuntime, 3)));

    DockerProtocolException thrown = assertThrows(DockerProtocolException.class,
        () -> service.status(runtime, "upload-1"));

    assertEquals(DockerErrorCode.BLOB_UPLOAD_UNKNOWN, thrown.code());
  }

  @Test
  void cancelRejectsUploadSessionFromAnotherRepository() {
    DockerUploadDao uploadDao = mock(DockerUploadDao.class);
    DockerUploadService service = service(
        uploadDao, mock(DockerBlobStore.class), null, 3600);
    RepositoryRuntime runtime = hostedRuntime();
    RepositoryRuntime otherRuntime = dockerRuntime(99L, "other-docker-hosted");
    when(uploadDao.lockSession("upload-1"))
        .thenReturn(Optional.of(session("upload-1", otherRuntime, 3)));

    DockerProtocolException thrown = assertThrows(DockerProtocolException.class,
        () -> service.cancel(runtime, "upload-1"));

    assertEquals(DockerErrorCode.BLOB_UPLOAD_UNKNOWN, thrown.code());
    verify(uploadDao, never()).cancelSession("upload-1");
  }

  @Test
  void appendRejectsOutOfOrderContentRangeStart() {
    DockerUploadDao uploadDao = mock(DockerUploadDao.class);
    DockerUploadService service = service(
        uploadDao, mock(DockerBlobStore.class), null, 3600);
    RepositoryRuntime runtime = hostedRuntime();
    when(uploadDao.lockSession("upload-1"))
        .thenReturn(Optional.of(session("upload-1", runtime, 3)));

    DockerProtocolException thrown = assertThrows(DockerProtocolException.class,
        () -> service.append(
            runtime,
            "upload-1",
            new ByteArrayInputStream("abc".getBytes(java.nio.charset.StandardCharsets.UTF_8)),
            3L,
            "0-2"));

    assertEquals(DockerErrorCode.BLOB_UPLOAD_INVALID, thrown.code());
    assertEquals(416, thrown.status());
    verify(uploadDao, never()).appendChunk(any(), eq(0), eq(0L), eq(2L), any(), any(), any(), eq(3L), eq(3L));
  }

  @Test
  void appendRejectsContentRangeThatDoesNotMatchLength() {
    DockerUploadDao uploadDao = mock(DockerUploadDao.class);
    DockerUploadService service = service(
        uploadDao, mock(DockerBlobStore.class), null, 3600);
    RepositoryRuntime runtime = hostedRuntime();
    when(uploadDao.lockSession("upload-1"))
        .thenReturn(Optional.of(session("upload-1", runtime, 0)));

    DockerProtocolException thrown = assertThrows(DockerProtocolException.class,
        () -> service.append(
            runtime,
            "upload-1",
            new ByteArrayInputStream("abc".getBytes(java.nio.charset.StandardCharsets.UTF_8)),
            3L,
            "0-4"));

    assertEquals(DockerErrorCode.SIZE_INVALID, thrown.code());
    assertEquals(400, thrown.status());
  }

  @Test
  void uploadRangeHeaderMatchesDockerRegistryProgressFormat() {
    assertEquals("0-0",
        new DockerUploadService.UploadStatus("upload-1", 0, 0, false, null).rangeHeader());
    assertEquals("0-41",
        new DockerUploadService.UploadStatus("upload-1", 0, 42, false, null).rangeHeader());
  }

  private static DockerUploadService service(DockerUploadDao dao, DockerBlobStore blobs,
      DockerManifestStore manifests, long ttl) {
    var transactions = mock(com.github.klboke.kkrepo.server.transaction.TransientTransactionRetry.class);
    when(transactions.execute(any(), any())).thenAnswer(call ->
        ((java.util.function.Supplier<?>) call.getArgument(1)).get());
    return new DockerUploadService(dao, blobs, manifests, ttl, null, transactions);
  }

  private static RepositoryRuntime hostedRuntime() {
    return dockerRuntime(10L, "docker-hosted");
  }

  private static RepositoryRuntime dockerRuntime(long id, String name) {
    return new RepositoryRuntime(
        id,
        name,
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
        false,
        null,
        null,
        List.of());
  }

  private static DockerUploadSessionRecord session(String uuid, RepositoryRuntime runtime, long nextOffset) {
    return session(uuid, runtime, nextOffset, Map.of());
  }

  private static DockerUploadSessionRecord session(
      String uuid, RepositoryRuntime runtime, long nextOffset, Map<String, Object> attributes) {
    return new DockerUploadSessionRecord(
        uuid,
        runtime.id(),
        "library/alpine",
        PersistenceHashes.sha256("library/alpine"),
        "STARTED",
        nextOffset,
        null,
        null,
        "user",
        "127.0.0.1",
        Instant.now().plusSeconds(3600),
        null,
        null,
        attributes,
        Instant.now(),
        Instant.now());
  }

  private static DockerBlobStore.StoredBlob storedBlob(RepositoryRuntime runtime, DockerDigest digest) {
    return storedBlob(runtime, digest, 3);
  }

  private static DockerBlobStore.StoredBlob storedBlob(
      RepositoryRuntime runtime, DockerDigest digest, long size) {
    Instant now = Instant.now();
    AssetRecord asset = new AssetRecord(
        200L,
        runtime.id(),
        null,
        300L,
        RepositoryFormat.DOCKER,
        "docker/blobs/sha256/aa/" + digest.hex(),
        new byte[32],
        digest.value(),
        "BLOB",
        "application/octet-stream",
        size,
        null,
        now,
        Map.of());
    AssetBlobRecord blob = new AssetBlobRecord(
        300L,
        runtime.blobStoreId(),
        "blob-ref",
        new byte[32],
        "object-key",
        new byte[32],
        null,
        digest.hex(),
        null,
        size,
        "application/octet-stream",
        "user",
        "127.0.0.1",
        now,
        now,
        Map.of());
    return new DockerBlobStore.StoredBlob(asset, blob);
  }

  private static final class InMemoryBlobStorage implements BlobStorage {
    private final Map<String, byte[]> objects = new HashMap<>();
    private final List<String> logicalPaths = new ArrayList<>();

    @Override
    public BlobReference put(String repository, String logicalPath, InputStream content, long size, String sha256) {
      try {
        byte[] bytes = content.readAllBytes();
        objects.put(logicalPath, bytes);
        logicalPaths.add(logicalPath);
        return new BlobReference("test", logicalPath, sha256, bytes.length);
      } catch (IOException e) {
        throw new UncheckedIOException(e);
      }
    }

    @Override
    public Optional<InputStream> get(BlobReference reference) {
      byte[] bytes = objects.get(reference.objectKey());
      return bytes == null ? Optional.empty() : Optional.of(new ByteArrayInputStream(bytes));
    }

    @Override
    public boolean exists(BlobReference reference) {
      return objects.containsKey(reference.objectKey());
    }

    @Override
    public Optional<BlobObjectMetadata> stat(BlobReference reference) {
      return Optional.empty();
    }

    @Override
    public void delete(BlobReference reference) {
      objects.remove(reference.objectKey());
    }

    @Override
    public Optional<Path> stagingDirectory() {
      return Optional.empty();
    }

    List<String> logicalPaths() {
      return List.copyOf(logicalPaths);
    }
  }
}
