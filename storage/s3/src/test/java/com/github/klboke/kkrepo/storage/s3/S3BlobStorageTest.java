package com.github.klboke.kkrepo.storage.s3;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.github.klboke.kkrepo.core.BlobIntegrityException;
import com.github.klboke.kkrepo.core.BlobObjectMetadata;
import com.github.klboke.kkrepo.core.BlobRangeReader;
import com.github.klboke.kkrepo.core.BlobReference;
import com.github.klboke.kkrepo.core.VerifiedBlobReader;
import java.io.ByteArrayInputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import software.amazon.awssdk.core.ResponseInputStream;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.AbortMultipartUploadRequest;
import software.amazon.awssdk.services.s3.model.CompleteMultipartUploadRequest;
import software.amazon.awssdk.services.s3.model.CompleteMultipartUploadResponse;
import software.amazon.awssdk.services.s3.model.CreateMultipartUploadRequest;
import software.amazon.awssdk.services.s3.model.CreateMultipartUploadResponse;
import software.amazon.awssdk.services.s3.model.DeleteObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;
import software.amazon.awssdk.services.s3.model.HeadObjectRequest;
import software.amazon.awssdk.services.s3.model.HeadObjectResponse;
import software.amazon.awssdk.services.s3.model.NoSuchKeyException;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.model.PutObjectResponse;
import software.amazon.awssdk.services.s3.model.S3Exception;
import software.amazon.awssdk.services.s3.model.UploadPartRequest;
import software.amazon.awssdk.services.s3.model.UploadPartResponse;

class S3BlobStorageTest {
  @TempDir
  Path tempDir;

  @Test
  void verifiedStreamingValidatesBeforeCompletionAndAbortsInvalidContent() throws Exception {
    S3Client client = mock(S3Client.class);
    when(client.createMultipartUpload(any(CreateMultipartUploadRequest.class)))
        .thenReturn(CreateMultipartUploadResponse.builder().uploadId("durable-handle").build());
    when(client.uploadPart(any(UploadPartRequest.class), any(RequestBody.class)))
        .thenReturn(UploadPartResponse.builder().eTag("part").build());
    S3BlobStorage storage = new S3BlobStorage(client, config(1));
    byte[] bytes = new byte[com.github.klboke.kkrepo.core.VerifiedBlobReader.PART_BYTES + 1];
    String sha = java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(bytes));
    var target = storage.prepareVerifiedUpload("lfs", sha, bytes.length);
    assertFalse(target.objectKey().endsWith(BlobObjectKeys.SINGLE_PUT_VERIFIED_SUFFIX));
    var order = org.mockito.Mockito.inOrder(client);
    var result = storage.uploadVerified(target, new ByteArrayInputStream(bytes), id -> {
      assertEquals("durable-handle", id);
      verify(client, never()).uploadPart(any(UploadPartRequest.class), any(RequestBody.class));
    });
    assertEquals(sha, result.sha256());
    order.verify(client).createMultipartUpload(any(CreateMultipartUploadRequest.class));
    order.verify(client, org.mockito.Mockito.times(2)).uploadPart(any(UploadPartRequest.class), any(RequestBody.class));
    order.verify(client).completeMultipartUpload(any(CompleteMultipartUploadRequest.class));
    assertFalse(target.objectKey().equals(storage.prepareVerifiedUpload("lfs", sha, bytes.length).objectKey()));
    org.mockito.Mockito.clearInvocations(client);
    var invalid = storage.prepareVerifiedUpload("lfs", "f".repeat(64), bytes.length);
    assertThrows(com.github.klboke.kkrepo.core.BlobIntegrityException.class,
        () -> storage.uploadVerified(invalid, new ByteArrayInputStream(bytes), id -> {}));
    verify(client, never()).completeMultipartUpload(any(CompleteMultipartUploadRequest.class));
    verify(client).abortMultipartUpload(any(AbortMultipartUploadRequest.class));
    storage.close();
  }

  @Test
  void verifiedSmallObjectUsesSinglePutAndRejectsCorruptOrTruncatedContent() throws Exception {
    S3Client client = mock(S3Client.class);
    S3BlobStorage storage = new S3BlobStorage(client, config(1));
    byte[] bytes = "small-verified-blob".getBytes(StandardCharsets.UTF_8);
    String sha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    var target = storage.prepareVerifiedUpload("lfs", sha, bytes.length);
    assertTrue(target.objectKey().endsWith(BlobObjectKeys.SINGLE_PUT_VERIFIED_SUFFIX));

    var result = storage.uploadVerified(target, new ByteArrayInputStream(bytes),
        id -> fail("Small object must not start multipart upload"));
    assertEquals(sha, result.sha256());
    assertEquals(bytes.length, result.size());
    var putRequest = ArgumentCaptor.forClass(PutObjectRequest.class);
    var putBody = ArgumentCaptor.forClass(RequestBody.class);
    verify(client).putObject(putRequest.capture(), putBody.capture());
    assertEquals(target.bucket(), putRequest.getValue().bucket());
    assertEquals(target.objectKey(), putRequest.getValue().key());
    assertEquals(bytes.length, putRequest.getValue().contentLength());
    assertEquals("application/octet-stream", putRequest.getValue().contentType());
    assertEquals(Map.of("sha256", sha), putRequest.getValue().metadata());
    try (var uploaded = putBody.getValue().contentStreamProvider().newStream()) {
      assertArrayEquals(bytes, uploaded.readAllBytes());
    }
    verify(client, never()).createMultipartUpload(any(CreateMultipartUploadRequest.class));

    // Abandoned single-PUT cleanup must delete directly even when ListMultipartUploads returns 403.
    S3Client singlePutCleanupClient = mock(S3Client.class);
    S3BlobStorage singlePutCleanupStorage = new S3BlobStorage(singlePutCleanupClient, config(1));
    org.mockito.Mockito.doThrow(S3Exception.builder().statusCode(403).build())
        .when(singlePutCleanupClient)
        .listMultipartUploads(any(software.amazon.awssdk.services.s3.model.ListMultipartUploadsRequest.class));
    singlePutCleanupStorage.discardVerifiedUpload(target, null);
    verify(singlePutCleanupClient, never())
        .listMultipartUploads(any(software.amazon.awssdk.services.s3.model.ListMultipartUploadsRequest.class));
    verify(singlePutCleanupClient, never()).abortMultipartUpload(any(AbortMultipartUploadRequest.class));
    var directDeleted = ArgumentCaptor.forClass(DeleteObjectRequest.class);
    verify(singlePutCleanupClient).deleteObject(directDeleted.capture());
    assertEquals(target.objectKey(), directDeleted.getValue().key());
    singlePutCleanupStorage.close();

    // Legacy small attempts without the single-PUT suffix still require multipart-upload recovery.
    S3Client legacyClient = mock(S3Client.class);
    S3BlobStorage legacyStorage = new S3BlobStorage(legacyClient, config(1));
    var legacyTarget = new BlobReference(target.bucket(),
        BlobObjectKeys.immutableObjectKey("prefix", "lfs", sha), sha, bytes.length);
    org.mockito.Mockito.doReturn(software.amazon.awssdk.services.s3.model.ListMultipartUploadsResponse.builder().uploads(
            software.amazon.awssdk.services.s3.model.MultipartUpload.builder()
                .key(legacyTarget.objectKey()).uploadId("legacy-handle").build()).build())
        .when(legacyClient)
        .listMultipartUploads(any(software.amazon.awssdk.services.s3.model.ListMultipartUploadsRequest.class));
    legacyStorage.discardVerifiedUpload(legacyTarget, null);
    verify(legacyClient)
        .listMultipartUploads(any(software.amazon.awssdk.services.s3.model.ListMultipartUploadsRequest.class));
    var legacyAborted = ArgumentCaptor.forClass(AbortMultipartUploadRequest.class);
    verify(legacyClient).abortMultipartUpload(legacyAborted.capture());
    assertEquals("legacy-handle", legacyAborted.getValue().uploadId());
    assertEquals(legacyTarget.objectKey(), legacyAborted.getValue().key());
    var legacyDeleted = ArgumentCaptor.forClass(DeleteObjectRequest.class);
    verify(legacyClient).deleteObject(legacyDeleted.capture());
    assertEquals(legacyTarget.objectKey(), legacyDeleted.getValue().key());
    legacyStorage.close();

    clearInvocations(client);
    byte[] oversized = new byte[bytes.length + 1];
    System.arraycopy(bytes, 0, oversized, 0, bytes.length);
    var badSha = storage.prepareVerifiedUpload("lfs", "0".repeat(64), bytes.length);
    assertThrows(BlobIntegrityException.class,
        () -> storage.uploadVerified(badSha, new ByteArrayInputStream(bytes),
            id -> fail("Corrupt object must not start multipart upload")));
    assertThrows(BlobIntegrityException.class,
        () -> storage.uploadVerified(target, InputStream.nullInputStream(),
            id -> fail("Truncated object must not start multipart upload")));
    assertThrows(BlobIntegrityException.class,
        () -> storage.uploadVerified(target, new ByteArrayInputStream(oversized),
            id -> fail("Oversized object must not start multipart upload")));
    verify(client, never()).putObject(any(PutObjectRequest.class), any(RequestBody.class));

    clearInvocations(client);
    byte[] exactPart = new byte[VerifiedBlobReader.PART_BYTES];
    String partSha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(exactPart));
    var exactTarget = storage.prepareVerifiedUpload("lfs", partSha, exactPart.length);
    assertTrue(exactTarget.objectKey().endsWith(BlobObjectKeys.SINGLE_PUT_VERIFIED_SUFFIX));
    assertEquals(exactPart.length, storage.uploadVerified(exactTarget, new ByteArrayInputStream(exactPart),
        id -> fail("Exact PART_BYTES object must not start multipart upload")).size());
    var exactPut = ArgumentCaptor.forClass(PutObjectRequest.class);
    verify(client).putObject(exactPut.capture(), any(RequestBody.class));
    assertEquals((long) exactPart.length, exactPut.getValue().contentLength());
    verify(client, never()).createMultipartUpload(any(CreateMultipartUploadRequest.class));
    storage.discardVerifiedUpload(exactTarget, null);
    verify(client, never()).listMultipartUploads(any(software.amazon.awssdk.services.s3.model.ListMultipartUploadsRequest.class));
    var exactDeleted = ArgumentCaptor.forClass(DeleteObjectRequest.class);
    verify(client).deleteObject(exactDeleted.capture());
    assertEquals(exactTarget.objectKey(), exactDeleted.getValue().key());
    assertFalse(BlobObjectKeys.isSinglePutVerifiedSize(-1));
    assertFalse(BlobObjectKeys.isSinglePutVerifiedAttempt(new BlobReference("b", null, sha, bytes.length)));
    assertFalse(BlobObjectKeys.isSinglePutVerifiedAttempt(
        new BlobReference("b", "key" + BlobObjectKeys.SINGLE_PUT_VERIFIED_SUFFIX, sha, VerifiedBlobReader.PART_BYTES + 1L)));
    storage.close();
  }

  @Test
  void verifiedEmptyObjectsAndCrashRecoveryNeverDeleteAnotherAttempt() {
    S3Client client = mock(S3Client.class);
    var storage = new S3BlobStorage(client, config(1));
    var emptyTarget = storage.prepareVerifiedUpload("lfs",
        "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855", 0);
    assertTrue(emptyTarget.objectKey().endsWith(BlobObjectKeys.SINGLE_PUT_VERIFIED_SUFFIX));
    assertEquals(0, storage.uploadVerified(emptyTarget, InputStream.nullInputStream(), id -> org.junit.jupiter.api.Assertions.fail()).size());
    verify(client).putObject(any(PutObjectRequest.class), any(RequestBody.class));
    verify(client, never()).createMultipartUpload(any(CreateMultipartUploadRequest.class));
    storage.discardVerifiedUpload(emptyTarget, null);
    verify(client, never()).listMultipartUploads(any(software.amazon.awssdk.services.s3.model.ListMultipartUploadsRequest.class));
    var emptyDeleted = ArgumentCaptor.forClass(DeleteObjectRequest.class);
    verify(client).deleteObject(emptyDeleted.capture());
    assertEquals(emptyTarget.objectKey(), emptyDeleted.getValue().key());

    clearInvocations(client);
    var target = new BlobReference(emptyTarget.bucket(),
        BlobObjectKeys.immutableObjectKey("prefix", "lfs", "a".repeat(64)),
        "a".repeat(64), VerifiedBlobReader.PART_BYTES + 1L);
    when(client.listMultipartUploads(any(software.amazon.awssdk.services.s3.model.ListMultipartUploadsRequest.class)))
        .thenReturn(software.amazon.awssdk.services.s3.model.ListMultipartUploadsResponse.builder().uploads(
            software.amazon.awssdk.services.s3.model.MultipartUpload.builder().key(target.objectKey()).uploadId("lost-handle").build(),
            software.amazon.awssdk.services.s3.model.MultipartUpload.builder().key(target.objectKey() + "-other").uploadId("other").build()).build());
    storage.discardVerifiedUpload(target, null);
    var aborted = ArgumentCaptor.forClass(AbortMultipartUploadRequest.class);
    verify(client).abortMultipartUpload(aborted.capture());
    assertEquals("lost-handle", aborted.getValue().uploadId());
    assertEquals(target.objectKey(), aborted.getValue().key());
    var deleted = ArgumentCaptor.forClass(DeleteObjectRequest.class);
    verify(client).deleteObject(deleted.capture());
    assertEquals(target.objectKey(), deleted.getValue().key());
    org.mockito.Mockito.doThrow(S3Exception.builder().statusCode(404).build())
        .when(client).abortMultipartUpload(any(AbortMultipartUploadRequest.class));
    storage.discardVerifiedUpload(target, "already-completed");
    org.mockito.Mockito.doThrow(S3Exception.builder().statusCode(503).build())
        .when(client).abortMultipartUpload(any(AbortMultipartUploadRequest.class));
    assertThrows(S3Exception.class, () -> storage.discardVerifiedUpload(target, "retry-later"));
    storage.close();
  }

  @Test
  void putUploadsReplayableAndOneShotStreamsWithSanitizedMetadata() throws Exception {
    S3Client client = mock(S3Client.class);
    List<byte[]> uploaded = new ArrayList<>();
    when(client.putObject(any(PutObjectRequest.class), any(RequestBody.class))).thenAnswer(invocation -> {
      RequestBody body = invocation.getArgument(1);
      try (InputStream in = body.contentStreamProvider().newStream()) {
        uploaded.add(in.readAllBytes());
      }
      return PutObjectResponse.builder().build();
    });
    S3BlobStorage storage = new S3BlobStorage(client, config(64 * 1024 * 1024L));
    try {
      byte[] first = "first".getBytes(java.nio.charset.StandardCharsets.UTF_8);
      byte[] second = "second".getBytes(java.nio.charset.StandardCharsets.UTF_8);
      BlobReference firstRef = storage.put(
          "maven\nhosted", "com/acme/a.jar", new ByteArrayInputStream(first), first.length, "a".repeat(64));
      BlobReference secondRef = storage.put(
          "raw", "files/data.bin", oneShot(second), second.length, "b".repeat(64));

      assertEquals(List.of(first.length, second.length), uploaded.stream().map(bytes -> bytes.length).toList());
      assertArrayEquals(first, uploaded.get(0));
      assertArrayEquals(second, uploaded.get(1));
      assertTrue(firstRef.objectKey().contains("a".repeat(64)));
      assertTrue(secondRef.objectKey().contains("b".repeat(64)));

      ArgumentCaptor<PutObjectRequest> requests = ArgumentCaptor.forClass(PutObjectRequest.class);
      verify(client, atLeastOnce()).putObject(requests.capture(), any(RequestBody.class));
      assertEquals("maven_hosted", requests.getAllValues().get(0).metadata().get("repository"));
      assertEquals("com/acme/a.jar", requests.getAllValues().get(0).metadata().get("logical-path"));
    } finally {
      storage.close();
    }
  }

  @Test
  void getRangeStatAndDeletePreserveBlobSemantics() throws Exception {
    S3Client client = mock(S3Client.class);
    AtomicReference<GetObjectRequest> lastGet = new AtomicReference<>();
    when(client.getObject(any(GetObjectRequest.class))).thenAnswer(invocation -> {
      GetObjectRequest request = invocation.getArgument(0);
      lastGet.set(request);
      byte[] bytes = request.range() == null
          ? "0123456789".getBytes(java.nio.charset.StandardCharsets.US_ASCII)
          : "3456".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
      return new ResponseInputStream<>(
          GetObjectResponse.builder().contentLength((long) bytes.length).build(),
          new ByteArrayInputStream(bytes));
    });
    Instant modified = Instant.parse("2026-01-02T03:04:05Z");
    when(client.headObject(any(HeadObjectRequest.class))).thenReturn(HeadObjectResponse.builder()
        .contentLength(10L)
        .eTag("\"etag\"")
        .contentType("application/octet-stream")
        .lastModified(modified)
        .metadata(Map.of("sha256", "f".repeat(64)))
        .build());
    S3BlobStorage storage = new S3BlobStorage(client, config(64 * 1024 * 1024L));
    BlobReference reference = new BlobReference("bucket", "prefix/object", "old", 1);
    try {
      try (InputStream full = storage.get(reference).orElseThrow()) {
        assertEquals("0123456789", new String(full.readAllBytes(), java.nio.charset.StandardCharsets.US_ASCII));
        BlobRangeReader rangeReader = assertInstanceOf(BlobRangeReader.class, full);
        try (InputStream range = rangeReader.openRange(3, 4)) {
          assertEquals("3456", new String(range.readAllBytes(), java.nio.charset.StandardCharsets.US_ASCII));
        }
      }
      assertEquals("bytes=3-6", lastGet.get().range());

      BlobObjectMetadata metadata = storage.stat(reference).orElseThrow();
      assertEquals(10, metadata.reference().size());
      assertEquals("f".repeat(64), metadata.reference().sha256());
      assertEquals("\"etag\"", metadata.eTag());
      assertEquals(modified, metadata.lastModified());
      assertTrue(storage.exists(reference));

      storage.delete(reference);
      ArgumentCaptor<DeleteObjectRequest> deleted = ArgumentCaptor.forClass(DeleteObjectRequest.class);
      verify(client).deleteObject(deleted.capture());
      assertEquals("prefix/object", deleted.getValue().key());
    } finally {
      storage.close();
    }
  }

  @Test
  void missingObjectsAndInvalidRangesAreHandledWithoutMaskingOtherErrors() {
    S3Client client = mock(S3Client.class);
    when(client.getObject(any(GetObjectRequest.class)))
        .thenThrow(NoSuchKeyException.builder().message("missing").build());
    when(client.headObject(any(HeadObjectRequest.class)))
        .thenThrow(S3Exception.builder().statusCode(404).message("missing").build());
    S3BlobStorage storage = new S3BlobStorage(client, config(64 * 1024 * 1024L));
    BlobReference reference = new BlobReference("bucket", "missing", "a", 1);
    try {
      assertTrue(storage.get(reference).isEmpty());
      assertTrue(storage.getRange(reference, 0, 1).isEmpty());
      assertTrue(storage.stat(reference).isEmpty());
      assertFalse(storage.exists(reference));
      assertEquals(0, storage.getRange(reference, 0, 0).orElseThrow().readAllBytes().length);
      assertThrows(IllegalArgumentException.class, () -> storage.getRange(reference, -1, 1));
      assertThrows(IllegalArgumentException.class, () -> storage.getRange(reference, 0, -1));
    } catch (IOException e) {
      throw new AssertionError(e);
    } finally {
      storage.close();
    }
  }

  @Test
  void multipartFileUploadCompletesSortedParts() throws Exception {
    S3Client client = mock(S3Client.class);
    when(client.createMultipartUpload(any(CreateMultipartUploadRequest.class)))
        .thenReturn(CreateMultipartUploadResponse.builder().uploadId("upload-1").build());
    when(client.uploadPart(any(UploadPartRequest.class), any(RequestBody.class))).thenAnswer(invocation -> {
      UploadPartRequest request = invocation.getArgument(0);
      return UploadPartResponse.builder().eTag("etag-" + request.partNumber()).build();
    });
    when(client.completeMultipartUpload(any(CompleteMultipartUploadRequest.class)))
        .thenReturn(CompleteMultipartUploadResponse.builder().build());
    Path file = tempDir.resolve("large.bin");
    Files.write(file, new byte[6 * 1024 * 1024]);
    S3BlobStorage storage = new S3BlobStorage(client, config(1));
    try {
      BlobReference reference = storage.putFile("maven", "large.bin", file, "c".repeat(64));

      assertEquals(Files.size(file), reference.size());
      ArgumentCaptor<CompleteMultipartUploadRequest> completed =
          ArgumentCaptor.forClass(CompleteMultipartUploadRequest.class);
      verify(client).completeMultipartUpload(completed.capture());
      assertEquals(
          List.of(1, 2),
          completed.getValue().multipartUpload().parts().stream().map(part -> part.partNumber()).toList());
      verify(client, never()).abortMultipartUpload(any(AbortMultipartUploadRequest.class));
    } finally {
      storage.close();
    }
  }

  @Test
  void multipartFailureAbortsUploadAndSurfacesOriginalError() throws Exception {
    S3Client client = mock(S3Client.class);
    when(client.createMultipartUpload(any(CreateMultipartUploadRequest.class)))
        .thenReturn(CreateMultipartUploadResponse.builder().uploadId("upload-2").build());
    S3Exception.Builder failureBuilder = S3Exception.builder();
    failureBuilder.statusCode(500);
    failureBuilder.message("upload failed");
    S3Exception failure = (S3Exception) failureBuilder.build();
    when(client.uploadPart(any(UploadPartRequest.class), any(RequestBody.class))).thenThrow(failure);
    Path file = tempDir.resolve("large-failure.bin");
    Files.write(file, new byte[6 * 1024 * 1024]);
    S3BlobStorage storage = new S3BlobStorage(client, config(1));
    try {
      assertEquals(failure, assertThrows(
          S3Exception.class,
          () -> storage.putFile("maven", "large.bin", file, "d".repeat(64))));
      verify(client).abortMultipartUpload(any(AbortMultipartUploadRequest.class));
    } finally {
      storage.close();
    }
  }

  @Test
  void aFileBelowTheMultipartThresholdIsUploadedInOneRequest() throws Exception {
    S3Client client = mock(S3Client.class);
    S3BlobStorage storage = new S3BlobStorage(client, config(64 * 1024 * 1024L));
    Path file = Files.writeString(tempDir.resolve("small.bin"), "payload");
    try {
      BlobReference reference = storage.putFile("repo", "path/small.bin", file, "sha");

      assertEquals(7, reference.size());
      verify(client).putObject(any(PutObjectRequest.class), any(RequestBody.class));
    } finally {
      storage.close();
    }
  }

  private static S3BlobStoreConfig config(long multipartThreshold) {
    return S3BlobStoreConfig.of(
        1,
        "test",
        "http://localhost:9000",
        "us-east-1",
        "bucket",
        "prefix",
        Map.of(
            "multipartThresholdBytes", multipartThreshold,
            "multipartPartSizeBytes", 5L * 1024 * 1024,
            "multipartConcurrency", 2));
  }

  private static InputStream oneShot(byte[] bytes) {
    return new FilterInputStream(new ByteArrayInputStream(bytes)) {
      @Override
      public boolean markSupported() {
        return false;
      }
    };
  }
}
