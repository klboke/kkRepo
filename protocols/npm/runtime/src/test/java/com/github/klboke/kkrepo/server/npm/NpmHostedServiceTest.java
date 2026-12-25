package com.github.klboke.kkrepo.server.npm;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.klboke.kkrepo.core.BlobStorage;
import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.persistence.jdbc.api.AssetDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.AssetBlobRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.AssetRecord;
import com.github.klboke.kkrepo.protocol.npm.NpmPackageId;
import com.github.klboke.kkrepo.server.cache.AssetMetadataCache;
import com.github.klboke.kkrepo.server.cache.CachedAssetMetadata;
import com.github.klboke.kkrepo.server.runtime.BlobStorageRegistry;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import com.github.klboke.kkrepo.server.runtime.RepositoryReadPolicy;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream;
import org.apache.commons.compress.compressors.gzip.GzipCompressorOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;
import org.springframework.mock.web.MockMultipartFile;

class NpmHostedServiceTest {
  private static final TypeReference<Map<String, Object>> MAP = new TypeReference<>() {
  };
  private static final NpmPackageId PACKAGE = NpmPackageId.parse("demo");

  @Test
  void headReportsLengthsWithoutOpeningAttachmentBodies() throws Exception {
    var fixture = fixture();
    var runtime = runtime("ALLOW", 7L);
    String json = "{\"name\":\"demo\",\"dist-tags\":{\"latest\":\"1.0.0\"},\"versions\":{}}";
    stubPackageRoot(fixture, json);
    var snapshot = packageSnapshot(json);
    when(fixture.cache.find(eq(10L), eq("demo"), any())).thenReturn(Optional.of(snapshot));
    var packageHead = fixture.service.getPackage(runtime, PACKAGE, "https://repo.test", true);
    assertFalse(packageHead.hasBody());
    var tags = fixture.service.getDistTags(runtime, PACKAGE, false);
    var tagsHead = fixture.service.getDistTags(runtime, PACKAGE, true);
    assertEquals(tags.body().readAllBytes().length, tagsHead.contentLength());
    assertFalse(tagsHead.hasBody());

    var asset = packageAsset(3L, (long) json.length());
    var head = fixture.service.serveAsset(asset, true);
    assertFalse(head.hasBody());
    assertEquals(head.contentLength(), fixture.service.serveAsset(asset, false).body().readAllBytes().length);
    when(fixture.cache.find(eq(10L), eq("demo/-/demo-1.0.0.tgz"), any())).thenReturn(Optional.of(snapshot));
    assertFalse(fixture.service.getTarball(runtime, PACKAGE, "demo-1.0.0.tgz", true).hasBody());
  }

  @Test
  void publishesPackageRootAndAttachmentWithGeneratedRevision() throws Exception {
    Fixture fixture = fixture();
    when(fixture.assetDao.findAssetByPath(10L, "demo")).thenReturn(Optional.empty());
    when(fixture.assetDao.findAssetByPath(10L, "demo/-/demo-1.0.0.tgz"))
        .thenReturn(Optional.empty());
    String attachment = Base64.getEncoder()
        .encodeToString("tarball".getBytes(StandardCharsets.UTF_8));
    AtomicReference<byte[]> uploadedTarball = new AtomicReference<>();
    when(fixture.writer.writeTarball(
        eq(runtime("ALLOW", 7L)), eq(fixture.storage), eq(7L), eq(PACKAGE),
        eq("1.0.0"), eq("demo-1.0.0.tgz"), any(), eq("application/octet-stream"),
        eq("alice"), eq("127.0.0.1"), eq(Map.of())))
        .thenAnswer(invocation -> {
          uploadedTarball.set(((InputStream) invocation.getArgument(6)).readAllBytes());
          return null;
        });
    String body = """
        {
          "name":"demo",
          "versions":{"1.0.0":{"name":"demo","version":"1.0.0",
            "dist":{"tarball":"https://upstream/download/-/signed%%2Fdemo-1.0.0.tgz"}}},
          "dist-tags":{"latest":"1.0.0"},
          "_attachments":{"demo-1.0.0.tgz":{"data":"%s","content_type":"application/octet-stream"}}
        }
        """.formatted(attachment);

    assertEquals(200, fixture.service.putPackage(
        runtime("ALLOW", 7L), PACKAGE, null,
        new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8)),
        "alice", "127.0.0.1").status());

    verify(fixture.writer).writeTarball(
        eq(runtime("ALLOW", 7L)), eq(fixture.storage), eq(7L), eq(PACKAGE),
        eq("1.0.0"), eq("demo-1.0.0.tgz"), any(), eq("application/octet-stream"),
        eq("alice"), eq("127.0.0.1"), eq(Map.of()));
    assertArrayEquals("tarball".getBytes(StandardCharsets.UTF_8), uploadedTarball.get());
    ArgumentCaptor<byte[]> json = ArgumentCaptor.forClass(byte[].class);
    verify(fixture.writer).writePackageRoot(
        eq(runtime("ALLOW", 7L)), eq(fixture.storage), eq(7L), eq(PACKAGE),
        json.capture(), eq("alice"), eq("127.0.0.1"));
    Map<String, Object> stored = fixture.mapper.readValue(json.getValue(), MAP);
    assertNotNull(stored.get("_rev"));
    assertEquals(null, stored.get("_attachments"));
    assertEquals("demo-1.0.0.tgz", map(map(map(stored.get("versions")).get("1.0.0")).get("dist")).get("tarball"));
  }

  @Test
  void invalidBase64AndTruncatedJsonReturnBadRequestAndCleanStaging(@TempDir Path tempDir) {
    Fixture fixture = fixture(tempDir);
    String invalidBase64 = """
        {"name":"demo","_attachments":{"demo-1.0.0.tgz":{"data":"AAAA*"}}}
        """;

    NpmExceptions.BadRequestException invalidBase64Error = assertThrows(
        NpmExceptions.BadRequestException.class,
        () -> fixture.service.putPackage(
            runtime("ALLOW", 7L),
            PACKAGE,
            null,
            new ByteArrayInputStream(invalidBase64.getBytes(StandardCharsets.UTF_8)),
            "alice",
            null));
    assertEquals("Invalid npm publish JSON", invalidBase64Error.getMessage());
    assertDirectoryEmpty(tempDir);

    String truncated = """
        {"name":"demo","_attachments":{"demo-1.0.0.tgz":{"data":"AAAA"
        """;
    NpmExceptions.BadRequestException truncatedError = assertThrows(
        NpmExceptions.BadRequestException.class,
        () -> fixture.service.putPackage(
            runtime("ALLOW", 7L),
            PACKAGE,
            null,
            new ByteArrayInputStream(truncated.getBytes(StandardCharsets.UTF_8)),
            "alice",
            null));
    assertEquals("Invalid npm publish JSON", truncatedError.getMessage());
    assertDirectoryEmpty(tempDir);
    verify(fixture.writer, never()).writeTarball(
        any(), any(), anyLong(), any(), anyString(), anyString(), any(),
        anyString(), anyString(), any(), any());
  }

  @Test
  void cleansStagedAttachmentWhenPersistenceFails(@TempDir Path tempDir) {
    Fixture fixture = fixture(tempDir);
    when(fixture.assetDao.findAssetByPath(10L, "demo")).thenReturn(Optional.empty());
    when(fixture.assetDao.findAssetByPath(10L, "demo/-/demo-1.0.0.tgz"))
        .thenReturn(Optional.empty());
    when(fixture.writer.writeTarball(
        any(), any(), anyLong(), any(), anyString(), anyString(), any(),
        anyString(), anyString(), any(), any()))
        .thenThrow(new IllegalStateException("storage failed"));
    String body = """
        {
          "name":"demo",
          "versions":{"1.0.0":{"name":"demo","version":"1.0.0",
            "dist":{"tarball":"demo-1.0.0.tgz"}}},
          "_attachments":{"demo-1.0.0.tgz":{"data":"dGFyYmFsbA=="}}
        }
        """;

    assertThrows(
        IllegalStateException.class,
        () -> fixture.service.putPackage(
            runtime("ALLOW", 7L),
            PACKAGE,
            null,
            new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8)),
            "alice",
            null));

    assertDirectoryEmpty(tempDir);
    verify(fixture.writer, never()).writePackageRoot(
        any(), any(), anyLong(), any(), any(), anyString(), any());
  }

  @Test
  void reportsStagedAttachmentReadFailureAndCleansRequest(@TempDir Path tempDir) {
    Fixture fixture = fixture(tempDir);
    when(fixture.assetDao.findAssetByPath(10L, "demo")).thenReturn(Optional.empty());
    AtomicInteger tarballLookups = new AtomicInteger();
    when(fixture.assetDao.findAssetByPath(10L, "demo/-/demo-1.0.0.tgz"))
        .thenAnswer(invocation -> {
          if (tarballLookups.incrementAndGet() == 2) {
            try (var files = Files.list(tempDir)) {
              Files.delete(files.findFirst().orElseThrow());
            }
          }
          return Optional.empty();
        });
    String body = """
        {
          "name":"demo",
          "versions":{"1.0.0":{"name":"demo","version":"1.0.0",
            "dist":{"tarball":"demo-1.0.0.tgz"}}},
          "_attachments":{"demo-1.0.0.tgz":{"data":"dGFyYmFsbA=="}}
        }
        """;

    IllegalStateException error = assertThrows(
        IllegalStateException.class,
        () -> fixture.service.putPackage(
            runtime("ALLOW", 7L),
            PACKAGE,
            null,
            new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8)),
            "alice",
            null));

    assertEquals(
        "Failed to read staged npm attachment demo-1.0.0.tgz",
        error.getMessage());
    assertDirectoryEmpty(tempDir);
    verify(fixture.writer, never()).writeTarball(
        any(), any(), anyLong(), any(), anyString(), anyString(), any(),
        anyString(), anyString(), any(), any());
    verify(fixture.writer, never()).writePackageRoot(
        any(), any(), anyLong(), any(), any(), anyString(), any());
  }

  @Test
  void rejectsPackageNameAndRevisionMismatches() {
    Fixture fixture = fixture();
    assertThrows(NpmExceptions.BadRequestException.class, () -> fixture.service.putPackage(
        runtime("ALLOW", 7L), PACKAGE, null,
        new ByteArrayInputStream("{\"name\":\"other\"}".getBytes(StandardCharsets.UTF_8)),
        "alice", null));

    stubPackageRoot(fixture, """
        {"name":"demo","_rev":"2-existing","versions":{},"dist-tags":{}}
        """);
    assertThrows(NpmExceptions.BadRequestException.class, () -> fixture.service.putPackage(
        runtime("ALLOW", 7L), PACKAGE, "1-stale",
        new ByteArrayInputStream("{\"name\":\"demo\"}".getBytes(StandardCharsets.UTF_8)),
        "alice", null));
    verify(fixture.writer, never()).writePackageRoot(
        any(), any(), anyLong(), any(), any(), anyString(), any());
  }

  @Test
  void validatesAttachmentsBeforeWritingAnyBlob() {
    Fixture fixture = fixture();
    when(fixture.assetDao.findAssetByPath(10L, "demo")).thenReturn(Optional.empty());
    String body = """
        {"name":"demo","versions":{},
         "_attachments":{"demo-1.0.0.tgz":{"data":"dGFyYmFsbA=="}}}
        """;

    assertThrows(NpmExceptions.BadRequestException.class, () -> fixture.service.putPackage(
        runtime("ALLOW", 7L), PACKAGE, null,
        new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8)),
        "alice", null));

    verify(fixture.registry, never()).forBlobStoreId(anyLong());
    verify(fixture.writer, never()).writeTarball(
        any(), any(), anyLong(), any(), anyString(), anyString(), any(),
        anyString(), anyString(), any(), any());
  }

  @Test
  void enforcesHostedWriteAndDeletePolicies() {
    Fixture fixture = fixture();
    assertThrows(NpmExceptions.MethodNotAllowed.class, () -> fixture.service.putPackage(
        proxyRuntime(), PACKAGE, null,
        new ByteArrayInputStream("{}".getBytes(StandardCharsets.UTF_8)), "alice", null));
    assertThrows(NpmExceptions.WritePolicyDenied.class, () -> fixture.service.putPackage(
        runtime("DENY", 7L), PACKAGE, null,
        new ByteArrayInputStream("{\"name\":\"demo\"}".getBytes(StandardCharsets.UTF_8)),
        "alice", null));
    assertThrows(NpmExceptions.WritePolicyDenied.class,
        () -> fixture.service.deletePackage(runtime("DENY", 7L), PACKAGE, null));
    assertThrows(IllegalStateException.class, () -> fixture.service.putPackage(
        runtime("ALLOW", null), PACKAGE, null,
        new ByteArrayInputStream("{\"name\":\"demo\"}".getBytes(StandardCharsets.UTF_8)),
        "alice", null));
  }

  @Test
  void validatesDistTagsAndMultipartUploads() throws Exception {
    Fixture fixture = fixture();
    RepositoryRuntime runtime = runtime("ALLOW", 7L);
    assertThrows(NpmExceptions.BadRequestException.class, () -> fixture.service.putDistTag(
        runtime, PACKAGE, "latest",
        new ByteArrayInputStream("\"1.0.0\"".getBytes(StandardCharsets.UTF_8)),
        "alice", null));
    assertThrows(NpmExceptions.BadRequestException.class, () -> fixture.service.deleteDistTag(
        runtime, PACKAGE, "latest", "alice", null));
    assertThrows(NpmExceptions.BadRequestException.class,
        () -> fixture.service.uploadTarball(runtime, null, "alice", null));
    assertThrows(NpmExceptions.BadRequestException.class,
        () -> fixture.service.uploadTarball(
            runtime,
            new MockMultipartFile("asset", "demo.zip", "application/zip", new byte[] {1}),
            "alice", null));

    assertEquals(200, fixture.service.putDistTag(
        runtime, PACKAGE, "beta",
        new ByteArrayInputStream("\"1.0.0\"".getBytes(StandardCharsets.UTF_8)),
        "alice", null).status());
  }

  @Test
  void multipartTarballUploadCreatesVersionDistAndLatestTag() throws Exception {
    Fixture fixture = fixture();
    RepositoryRuntime runtime = runtime("ALLOW", 7L);
    when(fixture.assetDao.findAssetByPath(10L, "demo")).thenReturn(Optional.empty());
    when(fixture.assetDao.findAssetByPath(10L, "demo/-/demo-1.0.0.tgz"))
        .thenReturn(Optional.empty());
    when(fixture.writer.writeTarball(
        eq(runtime), eq(fixture.storage), eq(7L), eq(PACKAGE), eq("1.0.0"),
        eq("demo-1.0.0.tgz"), any(), eq("application/gzip"), eq("alice"), eq("127.0.0.1"),
        eq(Map.of())))
        .thenReturn(new NpmAssetWriter.Stored(
            null,
            null,
            new NpmAssetWriter.Digests("md5", "sha1-value", "sha256", "sha512", 123L),
            true,
            null));
    MockMultipartFile upload = new MockMultipartFile(
        "asset",
        "demo-1.0.0.tgz",
        "application/gzip",
        tarball("package/package.json", """
            {"name":"demo","version":"1.0.0","description":"demo package"}
            """));

    assertEquals(201, fixture.service.uploadTarball(
        runtime, upload, "alice", "127.0.0.1").status());

    ArgumentCaptor<byte[]> json = ArgumentCaptor.forClass(byte[].class);
    verify(fixture.writer).writePackageRoot(
        eq(runtime), eq(fixture.storage), eq(7L), eq(PACKAGE),
        json.capture(), eq("alice"), eq("127.0.0.1"));
    Map<String, Object> stored = fixture.mapper.readValue(json.getValue(), MAP);
    assertEquals("1.0.0", map(stored.get("dist-tags")).get("latest"));
    Map<String, Object> version = map(map(stored.get("versions")).get("1.0.0"));
    assertEquals("demo-1.0.0.tgz", map(version.get("dist")).get("tarball"));
    assertEquals("sha1-value", map(version.get("dist")).get("shasum"));
    assertNotNull(stored.get("_rev"));
  }

  @Test
  void multipartTarballRequiresPackageJsonNameAndVersion() throws Exception {
    Fixture fixture = fixture();
    RepositoryRuntime runtime = runtime("ALLOW", 7L);

    assertThrows(NpmExceptions.BadRequestException.class, () -> fixture.service.uploadTarball(
        runtime,
        new MockMultipartFile(
            "asset", "demo-1.0.0.tgz", "application/gzip",
            tarball("package/README.md", "readme")),
        "alice",
        null));
    assertThrows(NpmExceptions.BadRequestException.class, () -> fixture.service.uploadTarball(
        runtime,
        new MockMultipartFile(
            "asset", "demo-1.0.0.tgz", "application/gzip",
            tarball("package/package.json", "{\"name\":\"demo\"}")),
        "alice",
        null));

    verify(fixture.writer, never()).writeTarball(
        any(), any(), anyLong(), any(), anyString(), anyString(), any(),
        anyString(), anyString(), any(), any());
  }

  @Test
  void deletingTarballRemovesVersionAndTagsThatPointToIt() throws Exception {
    Fixture fixture = fixture();
    RepositoryRuntime runtime = runtime("ALLOW", 7L);
    stubPackageRoot(fixture, """
        {
          "name":"demo",
          "_rev":"2-existing",
          "versions":{
            "1.0.0":{"name":"demo","version":"1.0.0",
              "dist":{"tarball":"demo-1.0.0.tgz"}},
            "2.0.0":{"name":"demo","version":"2.0.0",
              "dist":{"tarball":"demo-2.0.0.tgz"}}
          },
          "dist-tags":{"latest":"2.0.0","beta":"2.0.0","stable":"1.0.0"}
        }
        """);
    when(fixture.writer.deletePath(
        runtime, fixture.storage, "demo/-/demo-2.0.0.tgz")).thenReturn(1);

    assertEquals(200, fixture.service.deleteTarball(
        runtime, PACKAGE, "demo-2.0.0.tgz", "2-existing").status());

    ArgumentCaptor<byte[]> json = ArgumentCaptor.forClass(byte[].class);
    verify(fixture.writer).writePackageRoot(
        eq(runtime), eq(fixture.storage), eq(7L), eq(PACKAGE),
        json.capture(), eq("system"), eq(null));
    Map<String, Object> stored = fixture.mapper.readValue(json.getValue(), MAP);
    assertEquals(List.of("1.0.0"), map(stored.get("versions")).keySet().stream().toList());
    assertEquals(Map.of("stable", "1.0.0"), map(stored.get("dist-tags")));
  }

  @Test
  void packageDeletionChecksTheLockedRevisionBeforeDeleting() {
    Fixture fixture = fixture();
    RepositoryRuntime runtime = runtime("ALLOW", 7L);
    stubPackageRoot(fixture, """
        {"name":"demo","_rev":"3","versions":{},"dist-tags":{}}
        """);
    assertThrows(NpmExceptions.BadRequestException.class,
        () -> fixture.service.deletePackage(runtime, PACKAGE, "2"));
    verify(fixture.writer, never()).deletePackage(any(), any(), any());

    when(fixture.writer.deletePackage(runtime, fixture.storage, PACKAGE)).thenReturn(1);
    assertEquals(200, fixture.service.deletePackage(runtime, PACKAGE, "3").status());
    var order = org.mockito.Mockito.inOrder(fixture.assetDao, fixture.writer);
    order.verify(fixture.assetDao, times(2)).findAssetByIdForUpdate(1L);
    order.verify(fixture.writer).deletePackage(runtime, fixture.storage, PACKAGE);

    when(fixture.writer.deletePackage(runtime, fixture.storage, PACKAGE)).thenReturn(0);
    assertThrows(NpmExceptions.NpmNotFoundException.class,
        () -> fixture.service.deletePackage(runtime, PACKAGE, null));
  }

  @Test
  void distTagMutationValidatesTheCurrentVersionsAndPreservesOtherTags() throws Exception {
    Fixture fixture = fixture();
    RepositoryRuntime runtime = runtime("ALLOW", 7L);
    stubPackageRoot(fixture, """
        {"name":"demo","_rev":"3","versions":{"2.0.0":{"version":"2.0.0"}},
         "dist-tags":{"latest":"2.0.0"}}
        """);
    assertThrows(NpmExceptions.BadRequestException.class, () -> fixture.service.putDistTag(
        runtime, PACKAGE, "beta", new ByteArrayInputStream("\"1.0.0\"".getBytes(StandardCharsets.UTF_8)),
        "alice", null));
    verify(fixture.writer, never()).writePackageRoot(any(), any(), anyLong(), any(), any(), any(), any());

    assertEquals(200, fixture.service.putDistTag(runtime, PACKAGE, "beta",
        new ByteArrayInputStream("\"2.0.0\"".getBytes(StandardCharsets.UTF_8)), "alice", null).status());
    ArgumentCaptor<byte[]> json = ArgumentCaptor.forClass(byte[].class);
    verify(fixture.writer).writePackageRoot(eq(runtime), eq(fixture.storage), eq(7L), eq(PACKAGE),
        json.capture(), eq("alice"), eq(null));
    Map<String, Object> stored = fixture.mapper.readValue(json.getValue(), MAP);
    assertEquals(Map.of("latest", "2.0.0", "beta", "2.0.0"), stored.get("dist-tags"));
    assertEquals("4", stored.get("_rev"));
    assertEquals(List.of("2.0.0"), map(stored.get("versions")).keySet().stream().toList());
  }

  @Test
  void missingPackageAndTarballMutationsDoNotCreateMetadata() {
    Fixture fixture = fixture();
    RepositoryRuntime runtime = runtime("ALLOW", 7L);
    assertThrows(NpmExceptions.NpmNotFoundException.class,
        () -> fixture.service.deletePackage(runtime, PACKAGE, "1"));
    assertThrows(NpmExceptions.NpmNotFoundException.class,
        () -> fixture.service.deleteTarball(runtime, PACKAGE, "demo-1.0.0.tgz", null));
    assertEquals(200, fixture.service.deleteDistTag(runtime, PACKAGE, "beta", "alice", null).status());
    verify(fixture.writer, never()).writePackageRoot(any(), any(), anyLong(), any(), any(), any(), any());
  }

  @Test
  void cleanupDeletionRewritesHostedPackumentEvenWhenClientWritesAreDenied() throws Exception {
    Fixture fixture = fixture();
    RepositoryRuntime runtime = runtime("DENY", 7L);
    stubPackageRoot(fixture, """
        {
          "name":"demo",
          "_rev":"1-existing",
          "versions":{
            "1.0.0":{"name":"demo","version":"1.0.0",
              "dist":{"tarball":"demo-1.0.0.tgz"}}
          },
          "dist-tags":{"latest":"1.0.0"}
        }
        """);
    when(fixture.writer.deletePath(
        runtime, fixture.storage, "demo/-/demo-1.0.0.tgz")).thenReturn(1);

    assertEquals(1, fixture.service.deleteTarballForCleanup(
        runtime, "demo/-/demo-1.0.0.tgz", "cleanup-run:7"));

    ArgumentCaptor<byte[]> json = ArgumentCaptor.forClass(byte[].class);
    verify(fixture.writer).writePackageRoot(
        eq(runtime), eq(fixture.storage), eq(7L), eq(PACKAGE),
        json.capture(), eq("cleanup-run:7"), eq(null));
    Map<String, Object> stored = fixture.mapper.readValue(json.getValue(), MAP);
    assertTrue(map(stored.get("versions")).isEmpty());
    assertTrue(map(stored.get("dist-tags")).isEmpty());
  }

  @Test
  void deletionByIdKeepsAVersionThatWasPublishedAgainAtTheSamePath() {
    Fixture fixture = fixture();
    RepositoryRuntime runtime = runtime("ALLOW", 7L);
    stubPackageRoot(fixture, twoVersions());
    String path = "demo/-/demo-1.0.0.tgz";
    // The old row 50 is gone. The same path now has the row 51.
    when(fixture.assetDao.findAssetByIdForUpdate(50L)).thenReturn(Optional.empty());
    when(fixture.assetDao.findAssetByIdForUpdate(51L)).thenReturn(Optional.of(tarball(51L, 10L, path)));

    assertEquals(0, fixture.service.deleteTarballAsset(runtime, 50L, path, "alice"));

    verify(fixture.writer, never()).deleteLockedAsset(any(), any());
    verify(fixture.writer, never()).deletePath(any(), any(), any());
    verify(fixture.writer, never()).writePackageRoot(any(), any(), anyLong(), any(), any(), any(), any());
    var order = org.mockito.Mockito.inOrder(fixture.assetDao);
    order.verify(fixture.assetDao).findAssetByIdForUpdate(1L);
    order.verify(fixture.assetDao).findAssetByIdForUpdate(50L);

    when(fixture.assetDao.findAssetByIdForUpdate(52L)).thenReturn(Optional.of(tarball(52L, 11L, path)));
    when(fixture.assetDao.findAssetByIdForUpdate(53L))
        .thenReturn(Optional.of(tarball(53L, 10L, "demo/-/demo-2.0.0.tgz")));
    assertEquals(0, fixture.service.deleteTarballAsset(runtime, 52L, path, "alice"));
    assertEquals(0, fixture.service.deleteTarballAsset(runtime, 53L, path, "alice"));
    assertThrows(IllegalArgumentException.class,
        () -> fixture.service.deleteTarballAsset(runtime, 51L, "demo", "alice"));
  }

  @Test
  void deletionByIdRemovesTheVersionAndThenTheEmptyPackage() throws Exception {
    Fixture fixture = fixture();
    RepositoryRuntime runtime = runtime("ALLOW", 7L);
    stubPackageRoot(fixture, twoVersions());
    AssetRecord first = tarball(50L, 10L, "demo/-/demo-1.0.0.tgz");
    AssetRecord second = tarball(51L, 10L, "demo/-/demo-2.0.0.tgz");
    when(fixture.assetDao.findAssetByIdForUpdate(50L)).thenReturn(Optional.of(first));
    when(fixture.assetDao.findAssetByIdForUpdate(51L)).thenReturn(Optional.of(second));

    assertEquals(1, fixture.service.deleteTarballAsset(runtime, 50L, first.path(), "alice"));

    ArgumentCaptor<byte[]> json = ArgumentCaptor.forClass(byte[].class);
    verify(fixture.writer).deleteLockedAsset(fixture.storage, first);
    verify(fixture.writer).writePackageRoot(
        eq(runtime), eq(fixture.storage), eq(7L), eq(PACKAGE), json.capture(), eq("alice"), eq(null));
    assertEquals(java.util.Set.of("2.0.0"),
        map(fixture.mapper.readValue(json.getValue(), MAP).get("versions")).keySet());
    verify(fixture.writer, never()).deletePath(any(), any(), any());

    stubPackageRoot(fixture, new String(json.getValue(), StandardCharsets.UTF_8));
    assertEquals(1, fixture.service.deleteTarballAsset(runtime, 51L, second.path(), "alice"));

    verify(fixture.writer).deleteLockedAsset(fixture.storage, second);
    verify(fixture.writer).deletePath(runtime, fixture.storage, "demo");
    verify(fixture.writer, times(1)).writePackageRoot(any(), any(), anyLong(), any(), any(), any(), any());
  }

  @ParameterizedTest
  @CsvSource({"2.0.0, 1.10.0", "1.9.0, 1.9.0", "3.0.0-rc.1, 3.0.0-rc.1", ","})
  void deletionByIdRestoresOnlyTheRemovedLatestTagInVersionOrder(String latest, String expected) throws Exception {
    Fixture fixture = fixture();
    RepositoryRuntime runtime = runtime("ALLOW", 7L);
    var tags = new java.util.LinkedHashMap<>(Map.of("next", "2.0.0", "legacy", "1.9.0"));
    if (latest != null) tags.put("latest", latest);
    stubPackageRoot(fixture, """
        {"name":"demo","versions":{
          "1.10.0":{"version":"1.10.0","dist":{"tarball":"demo-1.10.0.tgz"}},
          "1.10.0-zzz":{"version":"1.10.0-zzz","dist":{"tarball":"demo-1.10.0-zzz.tgz"}},
          "3.0.0-rc.1":{"version":"3.0.0-rc.1","dist":{"tarball":"demo-3.0.0-rc.1.tgz"}},
          "1.9.0":{"version":"1.9.0","dist":{"tarball":"demo-1.9.0.tgz"}},
          "2.0.0":{"version":"2.0.0","dist":{"tarball":"demo-2.0.0.tgz"}}},
         "dist-tags":%s}
        """.formatted(fixture.mapper.writeValueAsString(tags)));
    AssetRecord asset = tarball(51L, 10L, "demo/-/demo-2.0.0.tgz");
    when(fixture.assetDao.findAssetByIdForUpdate(51L)).thenReturn(Optional.of(asset));

    assertEquals(1, fixture.service.deleteTarballAsset(runtime, 51L, asset.path(), "alice"));

    ArgumentCaptor<byte[]> json = ArgumentCaptor.forClass(byte[].class);
    verify(fixture.writer).writePackageRoot(
        eq(runtime), eq(fixture.storage), eq(7L), eq(PACKAGE), json.capture(), eq("alice"), eq(null));
    Map<String, Object> stored = fixture.mapper.readValue(json.getValue(), MAP);
    assertEquals(expected == null ? Map.of("legacy", "1.9.0") : Map.of("latest", expected, "legacy", "1.9.0"),
        stored.get("dist-tags"));
  }

  private static String twoVersions() {
    return """
        {"name":"demo","_rev":"2-existing","versions":{
          "1.0.0":{"name":"demo","version":"1.0.0","dist":{"tarball":"demo-1.0.0.tgz"}},
          "2.0.0":{"name":"demo","version":"2.0.0","dist":{"tarball":"demo-2.0.0.tgz"}}},
         "dist-tags":{"latest":"2.0.0"}}
        """;
  }

  private static AssetRecord tarball(long id, long repositoryId, String path) {
    return new AssetRecord(id, repositoryId, 2L, 4L, RepositoryFormat.NPM, path, null,
        path.substring(path.lastIndexOf('/') + 1), "tarball", "application/octet-stream", 1L,
        null, Instant.EPOCH, Map.of());
  }

  @Test
  void cleanupBatchReadsAndRewritesTheHostedPackumentOncePerFamily() throws Exception {
    Fixture fixture = fixture();
    RepositoryRuntime runtime = runtime("DENY", 7L);
    stubPackageRoot(fixture, """
        {
          "name":"demo",
          "_rev":"2-existing",
          "versions":{
            "1.0.0":{"name":"demo","version":"1.0.0",
              "dist":{"tarball":"demo-1.0.0.tgz"}},
            "2.0.0":{"name":"demo","version":"2.0.0",
              "dist":{"tarball":"demo-2.0.0.tgz"}}
          },
          "dist-tags":{"latest":"2.0.0","stable":"1.0.0"}
        }
        """);
    when(fixture.writer.deletePath(runtime, fixture.storage, "demo/-/demo-1.0.0.tgz"))
        .thenReturn(1);
    when(fixture.writer.deletePath(runtime, fixture.storage, "demo/-/demo-2.0.0.tgz"))
        .thenReturn(1);

    assertEquals(List.of(1, 1), fixture.service.deleteTarballsForCleanup(
        runtime,
        List.of("demo/-/demo-1.0.0.tgz", "demo/-/demo-2.0.0.tgz"),
        "cleanup-run:7"));

    verify(fixture.assetDao, times(1)).findAssetByPath(10L, "demo");
    verify(fixture.assetDao, times(1)).lockLiveBlobById(3L);
    verify(fixture.storage, times(1)).get(any());
    ArgumentCaptor<byte[]> json = ArgumentCaptor.forClass(byte[].class);
    verify(fixture.writer, times(1)).writePackageRoot(
        eq(runtime), eq(fixture.storage), eq(7L), eq(PACKAGE),
        json.capture(), eq("cleanup-run:7"), eq(null));
    Map<String, Object> stored = fixture.mapper.readValue(json.getValue(), MAP);
    assertTrue(map(stored.get("versions")).isEmpty());
    assertTrue(map(stored.get("dist-tags")).isEmpty());
  }

  @Test
  void readsPackageRootFromResolvedSnapshotAndRewritesServedTarballUrl() throws Exception {
    Fixture fixture = fixture();
    String json = """
        {"name":"demo","dist-tags":{"latest":"1.0.0"},"versions":{
          "1.0.0":{"name":"demo","version":"1.0.0",
            "dist":{"tarball":"https://registry.npmjs.org/demo/-/signed/demo-1.0.0.tgz"}}
        }}
        """;
    CachedAssetMetadata snapshot = packageSnapshot(json);
    when(fixture.storage.get(any())).thenReturn(Optional.of(
        new ByteArrayInputStream(json.getBytes(StandardCharsets.UTF_8))));

    assertEquals("demo", fixture.service.packageRoot(snapshot).orElseThrow().get("name"));

    stubPackageRoot(fixture, json);
    when(fixture.cache.find(eq(10L), eq("demo"), any()))
        .thenReturn(Optional.of(snapshot));
    String served = new String(fixture.service.getPackage(
        runtime("ALLOW", 7L), PACKAGE, "https://packages.example/edge/-/prod/repository/npm", false)
        .body().readAllBytes(), StandardCharsets.UTF_8);
    assertEquals(true, served.contains(
        "https://packages.example/edge/-/prod/repository/npm/demo/-/demo-1.0.0.tgz"));
    verify(fixture.downloadPolicy).beforeReadFromRepository(
        snapshot.assetId(), snapshot.blob().id(), snapshot.repositoryId());
  }

  @Test
  void snapshotPackageRootHandlesMissingMetadataBlobAndBody() {
    Fixture fixture = fixture();
    CachedAssetMetadata withoutBlob = CachedAssetMetadata.of(
        packageAsset(3L, 1L), null);

    assertEquals(Optional.empty(), fixture.service.packageRoot((CachedAssetMetadata) null));
    assertEquals(Optional.empty(), fixture.service.packageRoot(withoutBlob));

    CachedAssetMetadata snapshot = packageSnapshot("{}");
    when(fixture.storage.get(any())).thenReturn(Optional.empty());
    assertEquals(Optional.empty(), fixture.service.packageRoot(snapshot));
  }

  @Test
  void snapshotPackageRootWrapsBlobReadFailure() throws Exception {
    Fixture fixture = fixture();
    InputStream broken = mock(InputStream.class);
    when(broken.read(any(byte[].class), anyInt(), anyInt()))
        .thenThrow(new IOException("broken blob"));
    when(fixture.storage.get(any())).thenReturn(Optional.of(broken));

    IllegalStateException error = assertThrows(
        IllegalStateException.class,
        () -> fixture.service.packageRoot(packageSnapshot("{}")));

    assertEquals(true, error.getMessage().contains("Failed to read npm package root demo"));
  }

  private static void stubPackageRoot(Fixture fixture, String json) {
    AssetRecord asset = packageAsset(3L, (long) json.length());
    AssetBlobRecord blob = new AssetBlobRecord(
        3L, 7L, "blob://bucket/demo", null, "demo", null,
        "sha1", "sha256", "md5", (long) json.length(), "application/json",
        "alice", null, Instant.EPOCH, Instant.EPOCH, Map.of());
    when(fixture.assetDao.findAssetByPath(10L, "demo")).thenReturn(Optional.of(asset));
    when(fixture.assetDao.findAssetByIdForUpdate(asset.id())).thenReturn(Optional.of(asset));
    when(fixture.assetDao.lockLiveBlobById(3L)).thenReturn(Optional.of(blob));
    when(fixture.assetDao.findBlobById(3L)).thenReturn(Optional.of(blob));
    when(fixture.storage.get(any())).thenAnswer(invocation -> Optional.of(
        new ByteArrayInputStream(json.getBytes(StandardCharsets.UTF_8))));
  }

  private static CachedAssetMetadata packageSnapshot(String json) {
    AssetBlobRecord blob = new AssetBlobRecord(
        3L, 7L, "blob://bucket/demo", null, "demo", null,
        "sha1", "sha256", "md5", (long) json.length(), "application/json",
        "alice", null, Instant.EPOCH, Instant.EPOCH, Map.of());
    return CachedAssetMetadata.of(packageAsset(3L, (long) json.length()), blob);
  }

  private static AssetRecord packageAsset(Long blobId, Long size) {
    return new AssetRecord(
        1L, 10L, 2L, blobId, RepositoryFormat.NPM, "demo", null,
        "demo", "package-root", "application/json", size,
        null, Instant.EPOCH, Map.of());
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Object> map(Object value) {
    return (Map<String, Object>) value;
  }

  private static byte[] tarball(String entryName, String content) throws Exception {
    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    try (GzipCompressorOutputStream gzip = new GzipCompressorOutputStream(bytes);
        TarArchiveOutputStream tar = new TarArchiveOutputStream(gzip)) {
      byte[] body = content.getBytes(StandardCharsets.UTF_8);
      TarArchiveEntry entry = new TarArchiveEntry(entryName);
      entry.setSize(body.length);
      tar.putArchiveEntry(entry);
      tar.write(body);
      tar.closeArchiveEntry();
    }
    return bytes.toByteArray();
  }

  private static Fixture fixture() {
    return fixture(null);
  }

  private static Fixture fixture(Path tempDirectory) {
    AssetDao assetDao = mock(AssetDao.class);
    BlobStorageRegistry registry = mock(BlobStorageRegistry.class);
    NpmAssetWriter writer = mock(NpmAssetWriter.class);
    BlobStorage storage = mock(BlobStorage.class);
    AssetMetadataCache cache = mock(AssetMetadataCache.class);
    RepositoryReadPolicy downloadPolicy = mock(RepositoryReadPolicy.class);
    ObjectMapper mapper = new ObjectMapper();
    when(registry.forBlobStoreId(7L)).thenReturn(storage);
    NpmPublishParser publishParser = tempDirectory == null
        ? new NpmPublishParser(mapper)
        : new NpmPublishParser(mapper, tempDirectory);
    return new Fixture(
        assetDao, registry, writer, storage, cache, downloadPolicy, mapper,
        new NpmHostedService(
            assetDao,
            registry,
            writer,
            mapper,
            cache,
            downloadPolicy,
            publishParser));
  }

  private static void assertDirectoryEmpty(Path directory) {
    try (var files = Files.list(directory)) {
      assertFalse(files.findAny().isPresent());
    } catch (IOException e) {
      throw new AssertionError(e);
    }
  }

  private static RepositoryRuntime runtime(String writePolicy, Long blobStoreId) {
    return new RepositoryRuntime(
        10L, "npm-hosted", RepositoryFormat.NPM, RepositoryType.HOSTED, "npm-hosted", true,
        blobStoreId, writePolicy, null, null, true, null, null, null, null, null, List.of());
  }

  private static RepositoryRuntime proxyRuntime() {
    return new RepositoryRuntime(
        10L, "npm-proxy", RepositoryFormat.NPM, RepositoryType.PROXY, "npm-proxy", true,
        7L, null, null, null, true, "https://registry.npmjs.org/",
        60, 60, true, null, List.of());
  }

  private record Fixture(
      AssetDao assetDao,
      BlobStorageRegistry registry,
      NpmAssetWriter writer,
      BlobStorage storage,
      AssetMetadataCache cache,
      RepositoryReadPolicy downloadPolicy,
      ObjectMapper mapper,
      NpmHostedService service) {
  }
}
