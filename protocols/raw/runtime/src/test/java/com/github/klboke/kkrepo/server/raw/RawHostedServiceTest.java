package com.github.klboke.kkrepo.server.raw;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.github.klboke.kkrepo.core.BlobStorage;
import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.persistence.jdbc.api.AssetDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.AssetBlobRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.AssetRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.ComponentRecord;
import com.github.klboke.kkrepo.server.cache.AssetMetadataCache;
import com.github.klboke.kkrepo.server.cache.CachedAssetMetadata;
import com.github.klboke.kkrepo.server.runtime.BlobStorageRegistry;
import com.github.klboke.kkrepo.server.runtime.RepositoryExceptions;
import com.github.klboke.kkrepo.server.runtime.RepositoryResponse;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class RawHostedServiceTest {
  @Test
  void rawAssetIdDeletionCannotDeleteAssetsOfAnotherHostedFormat() {
    var fixture = fixture();
    var yum = new RepositoryRuntime(1L, "rpm", RepositoryFormat.YUM, RepositoryType.HOSTED,
        "yum-hosted", true, 1L, "ALLOW", null, null, true, null, null, null, null, null, List.of());
    assertThrows(RepositoryExceptions.MethodNotAllowed.class, () -> fixture.service.deleteById(yum, 12L));
    verifyNoInteractions(fixture.writer);
  }

  @Test
  void normalizesAssetAndDirectoryPaths() {
    assertTrue(RawHostedService.isDirectoryRequest(null));
    assertTrue(RawHostedService.isDirectoryRequest(" "));
    assertTrue(RawHostedService.isDirectoryRequest("docs/"));
    assertFalse(RawHostedService.isDirectoryRequest("docs/file.txt"));
    assertEquals("docs/file.txt", RawHostedService.normalizeAssetPath(" //docs///file.txt/ "));
    assertEquals("docs", RawHostedService.normalizeDirectoryPath("///docs///"));
    assertArrayEquals(
        new String[] {"index.html", "index.htm"},
        RawHostedService.indexCandidates(""));
    assertArrayEquals(
        new String[] {"docs/index.html", "docs/index.htm"},
        RawHostedService.indexCandidates("docs"));
    assertThrows(RepositoryExceptions.NotFoundException.class,
        () -> RawHostedService.normalizeAssetPath("///"));
  }

  @Test
  void verifiedDownloadsServeOnlyTheCheckedBlobBinding() {
    var fixture = fixture();
    var repo = runtime(RepositoryType.HOSTED, 1L, "ALLOW");
    var asset = snapshot("tool.msi").toAssetRecord();
    var digest = "a".repeat(64);
    var blob = new AssetBlobRecord(2L, 1L, "blob://bucket/file", null, "file", null,
        "sha1", digest, "md5", 4L, "application/octet-stream", "winget", null,
        Instant.EPOCH, Instant.EPOCH, Map.of());
    when(fixture.assetDao.findAssetByPath(repo.id(), "tool.msi")).thenReturn(Optional.of(asset));
    when(fixture.assetDao.findBlobById(2L)).thenReturn(Optional.empty(), Optional.of(blob));
    for (String expected : List.of(digest, "b".repeat(64))) {
      assertThrows(RepositoryExceptions.NotFoundException.class,
          () -> fixture.service.getInternalVerified(repo, "tool.msi", false, expected));
    }
    verifyNoInteractions(fixture.reader, fixture.cache);
    var result = RepositoryResponse.noBody(200);
    when(fixture.reader.serveSnapshot(CachedAssetMetadata.of(asset, blob), true, "tool.msi", "ATTACHMENT"))
        .thenReturn(result);
    assertSame(result, fixture.service.getInternalVerified(repo, "tool.msi", true, digest));
  }

  @Test
  void servesDirectoryIndexFallback() {
    Fixture fixture = fixture();
    RepositoryRuntime runtime = runtime(RepositoryType.HOSTED, 1L, "ALLOW");
    CachedAssetMetadata snapshot = snapshot("docs/index.htm");
    RepositoryResponse expected = RepositoryResponse.noBody(200);
    when(fixture.cache.find(eq(runtime.id()), any(String.class), any()))
        .thenAnswer(invocation -> invocation.getArgument(1).equals("docs/index.htm")
            ? Optional.of(snapshot)
            : Optional.empty());
    when(fixture.reader.serveSnapshot(
        snapshot, true, "docs/index.htm", "ATTACHMENT")).thenReturn(expected);

    assertSame(expected, fixture.service.get(runtime, "/docs/", true));
  }

  @Test
  void enforcesRepositoryTypeWritePolicyAndBlobAssignment() {
    Fixture fixture = fixture();
    ByteArrayInputStream body = new ByteArrayInputStream(new byte[] {1});

    assertThrows(RepositoryExceptions.MethodNotAllowed.class,
        () -> fixture.service.get(runtime(RepositoryType.PROXY, 1L, "ALLOW"), "file", false));
    assertThrows(RepositoryExceptions.WritePolicyDenied.class,
        () -> fixture.service.put(
            runtime(RepositoryType.HOSTED, 1L, "DENY"), "file", body,
            null, "user", "127.0.0.1"));

    RepositoryRuntime allowOnce = runtime(RepositoryType.HOSTED, 1L, "ALLOW_ONCE");
    when(fixture.assetDao.findAssetByPath(allowOnce.id(), "file"))
        .thenReturn(Optional.of(snapshot("file").toAssetRecord()));
    assertThrows(RepositoryExceptions.WritePolicyDenied.class,
        () -> fixture.service.put(
            allowOnce, "file", new ByteArrayInputStream(new byte[] {1}),
            null, "user", "127.0.0.1"));

    for (var repo : List.of(allowOnce, runtime(RepositoryType.HOSTED, 1L, "DENY"))) {
      assertThrows(RepositoryExceptions.WritePolicyDenied.class,
          () -> fixture.service.putWithComponent(repo, "file", body, null, "user", null,
              file -> { throw new AssertionError("rejected uploads must not be parsed"); }));
    }
    assertEquals(1, body.available());
    verifyNoInteractions(fixture.writer);

    assertThrows(IllegalStateException.class,
        () -> fixture.service.putInternal(
            runtime(RepositoryType.HOSTED, null, "ALLOW"), "file",
            new ByteArrayInputStream(new byte[] {1}), null, null, "user", "127.0.0.1"));
  }

  @Test
  void discardsStagedFileIfReadingComponentMetadataFails(@TempDir Path dir) throws IOException {
    Fixture fixture = fixture();
    var storage = mock(BlobStorage.class);
    when(fixture.registry.forBlobStoreId(1L)).thenReturn(storage);
    when(storage.stagingDirectory()).thenReturn(Optional.of(dir));
    var failure = new IOException("header read failed");

    var error = assertThrows(IllegalStateException.class, () -> fixture.service.putWithComponent(
        runtime(RepositoryType.HOSTED, 1L, "ALLOW"), "demo.rpm", new ByteArrayInputStream(new byte[] {1}),
        "application/x-rpm", "alice", null, file -> {
          assertEquals(dir, file.getParent());
          assertTrue(Files.exists(file));
          throw failure;
        }));

    assertSame(failure, error.getCause());
    try (var files = Files.list(dir)) {
      assertTrue(files.findAny().isEmpty());
    }
    verifyNoInteractions(fixture.writer);
  }

  @Test
  void recordsYumProvenanceOnTheAssetEvenWhenTheContentIsIdentical() {
    Fixture fixture = fixture();
    var yum = new RepositoryRuntime(1L, "rpm", RepositoryFormat.YUM, RepositoryType.HOSTED,
        "yum-hosted", true, 1L, "ALLOW", null, null, true, null, null, null, null, null, List.of());
    var storage = mock(BlobStorage.class);
    when(fixture.registry.forBlobStoreId(1L)).thenReturn(storage);
    String path = "repodata/repomd.xml";
    byte[] content = {1, 2};
    fixture.service.putGenerated(yum, path, new ByteArrayInputStream(content), "text/xml", "system", null);
    fixture.service.put(yum, path, new ByteArrayInputStream(content), "text/xml", "user", null);
    var component = mock(ComponentRecord.class);
    var metadata = new RawHostedService.ComponentMetadata(component, Map.of("yum.rpm.name", "demo"));
    assertEquals(201, fixture.service.putWithComponent(yum, "demo.rpm", new ByteArrayInputStream(content),
        "application/x-rpm", "user", null, file -> metadata).status());

    verify(fixture.writer).writeBuffered(eq(yum), eq(storage), eq(1L), eq("demo.rpm"), any(),
        eq("application/x-rpm"), eq(metadata.blobAttributes()), eq("user"), eq(null), eq(component),
        eq("demo.rpm"), eq(RawAssetWriter.OnConflict.REPLACE), eq(Map.of("yumGeneratedMetadata", false)));
    verify(fixture.writer).write(eq(yum), eq(storage), eq(1L), eq(path), any(), eq("text/xml"),
        eq(Map.of()), eq("system"), eq(null), eq(Map.of("yumGeneratedMetadata", true)));
    verify(fixture.writer).write(eq(yum), eq(storage), eq(1L), eq(path), any(), eq("text/xml"),
        eq(Map.of()), eq("user"), eq(null), eq(Map.of("yumGeneratedMetadata", false)));
  }

  @Test
  void delegatesInternalWritesAndMapsDeleteResults() {
    Fixture fixture = fixture();
    RepositoryRuntime runtime = runtime(RepositoryType.HOSTED, 1L, "ALLOW");
    BlobStorage storage = mock(BlobStorage.class);
    when(fixture.registry.forBlobStoreId(1L)).thenReturn(storage);
    when(fixture.writer.deleteAsset(runtime, storage, "file")).thenReturn(0, 1);

    RepositoryResponse created = fixture.service.putInternal(
        runtime, "/file", new ByteArrayInputStream(new byte[] {1}),
        "text/plain", null, "user", "127.0.0.1");
    assertEquals(201, created.status());
    verify(fixture.writer).write(
        eq(runtime), eq(storage), eq(1L), eq("file"), any(),
        eq("text/plain"), eq(Map.of()), eq("user"), eq("127.0.0.1"));

    assertEquals(404, fixture.service.delete(runtime, "file").status());
    assertEquals(204, fixture.service.delete(runtime, "file").status());
  }

  @Test
  void internalStorageVariantsKeepCreationAndDeletionStatuses() {
    Fixture fixture = fixture();
    var runtime = runtime(RepositoryType.HOSTED, 1L, "ALLOW");
    BlobStorage storage = mock(BlobStorage.class);
    when(fixture.registry.forBlobStoreId(1L)).thenReturn(storage);
    var service = fixture.service;
    var component = mock(ComponentRecord.class);
    var file = java.nio.file.Path.of("demo");
    var stream = new ByteArrayInputStream(new byte[] {1});
    assertEquals(201, service.putInternalUnindexed(runtime, "a", stream, "text/plain", null, "alice", null).status());
    assertEquals(201, service.putInternalHidden(runtime, "b", stream, "text/plain", null, "alice", null).status());
    assertEquals(201, service.putInternalWithComponent(
        runtime, "c", stream, "text/plain", null, "alice", null, component).status());
    assertEquals(201, service.putInternalUnindexedFile(
        runtime, "d", file, "text/plain", null, "alice", null).status());
    assertEquals(201, service.putInternalWithComponentFile(
        runtime, "e", file, "text/plain", null, "alice", null, component).status());
    assertEquals(201, service.putInternalWithComponentFileAtBrowsePath(
        runtime, "f", file, "text/plain", null, "alice", null, component, "dir/f").status());
    when(fixture.writer.deleteAsset(runtime, storage, "a")).thenReturn(1, 0);
    assertEquals(204, service.deleteInternal(runtime, "/a").status());
    assertEquals(404, service.deleteInternal(runtime, "/a").status());
    assertThrows(RepositoryExceptions.NotFoundException.class,
        () -> service.get(runtime, "absent/", false));
  }

  @Test
  void delegatesExistingBlobLinksWithNormalizedProtocolAndBrowsePaths() {
    Fixture fixture = fixture();
    RepositoryRuntime runtime = runtime(RepositoryType.HOSTED, 1L, "ALLOW");
    BlobStorage storage = mock(BlobStorage.class);
    AssetBlobRecord blob = new AssetBlobRecord(
        2L, 1L, "blob://bucket/staging", null, "staging", null,
        "sha1", "sha256", "md5", 4L, "application/octet-stream", "ansible", null,
        Instant.EPOCH, Instant.EPOCH, Map.of());
    ComponentRecord component = new ComponentRecord(
        null, 1L, RepositoryFormat.RAW, "acme", "tools", "1.0.0", "logical",
        new byte[32], Map.of(), Instant.EPOCH);
    when(fixture.registry.forBlobStoreId(1L)).thenReturn(storage);
    when(fixture.writer.linkExistingBlobAtBrowsePathIfAbsent(
        runtime, storage, 1L, "file", blob, "application/octet-stream",
        "user", "127.0.0.1", component, "acme/tools/1.0.0/file"))
        .thenReturn(new RawAssetWriter.Stored(null, blob, null, true, null));

    assertTrue(fixture.service.linkInternalBlobWithComponentAtBrowsePathIfAbsent(
        runtime, "/file", blob, "application/octet-stream", "user", "127.0.0.1",
        component, "/acme//tools/1.0.0/file"));

    verify(fixture.writer).linkExistingBlobAtBrowsePathIfAbsent(
        runtime, storage, 1L, "file", blob, "application/octet-stream",
        "user", "127.0.0.1", component, "acme/tools/1.0.0/file");

    assertEquals(201, fixture.service.linkInternalBlobWithComponentAtBrowsePath(
        runtime, "/file", blob, "application/octet-stream", "user", "127.0.0.1",
        component, "/acme//tools/1.0.0/file").status());
    verify(fixture.writer).linkExistingBlobAtBrowsePath(
        runtime, storage, 1L, "file", blob, "application/octet-stream",
        "user", "127.0.0.1", component, "acme/tools/1.0.0/file");
  }

  @Test
  void findsAndServesInternalProtocolAssetsWithoutRepositoryTypeChecks() {
    Fixture fixture = fixture();
    RepositoryRuntime runtime = runtime(RepositoryType.PROXY, 1L, "ALLOW");
    CachedAssetMetadata cached = snapshot(".conda/generated/repodata.json");
    RepositoryResponse expected = RepositoryResponse.noBody(200);
    when(fixture.cache.find(eq(runtime.id()), eq(".conda/generated/repodata.json"), any()))
        .thenReturn(Optional.of(cached));
    when(fixture.reader.serveSnapshot(
        cached, true, ".conda/generated/repodata.json", "ATTACHMENT"))
        .thenReturn(expected);

    assertEquals(Optional.of(cached), fixture.service.findInternal(
        runtime, "//.conda//generated/repodata.json"));
    assertSame(expected, fixture.service.getInternal(
        runtime, "//.conda//generated/repodata.json", true));
    assertThrows(RepositoryExceptions.NotFoundException.class,
        () -> fixture.service.getInternal(runtime, "missing", false));
  }

  @Test
  void deletesRawHostedAssetByDatabaseIdOnly() {
    Fixture fixture = fixture();
    RepositoryRuntime runtime = runtime(RepositoryType.HOSTED, 1L, "ALLOW");
    when(fixture.writer.deleteAssetById(runtime, 12L)).thenReturn(0, 1);

    assertEquals(404, fixture.service.deleteById(runtime, 12L).status());
    assertEquals(204, fixture.service.deleteById(runtime, 12L).status());
    assertThrows(RepositoryExceptions.MethodNotAllowed.class,
        () -> fixture.service.deleteById(
            runtime(RepositoryType.PROXY, 1L, "ALLOW"), 12L));
  }

  @Test
  void allowOnceKeepsYumPackagesImmutableButLetsMavenDeployUpdateItsMetadata() throws Exception {
    Fixture fixture = fixture();
    AssetRecord stored = new AssetRecord(1L, 1L, null, 2L, RepositoryFormat.YUM, "stored", null,
        "stored", "yum", "text/xml", 1L, null, Instant.EPOCH, Map.of());
    when(fixture.assetDao.findAssetByPath(eq(1L), any())).thenReturn(Optional.of(stored));
    for (String name : List.of("maven-metadata.xml", "maven-metadata.xml.sha1", "maven-metadata.xml.md5",
        "maven-metadata.xml.sha256", "maven-metadata.xml.sha512")) {
      assertFalse(deniesOverwrite(fixture, hosted(RepositoryFormat.YUM, "ALLOW_ONCE"), "com/acme/demo/" + name));
      assertTrue(deniesOverwrite(fixture, hosted(RepositoryFormat.YUM, "DENY"), "com/acme/demo/" + name));
      assertTrue(deniesOverwrite(fixture, hosted(RepositoryFormat.RAW, "ALLOW_ONCE"), "com/acme/demo/" + name));
    }
    for (String path : List.of("com/acme/demo/1/demo-1.rpm", "com/acme/demo/1/demo-1.pom",
        "com/acme/demo/not-maven-metadata.xml", "maven-metadata.xml/demo-1.rpm",
        "maven-metadata.xml.sha1.bak", "maven-metadata.xml-extra", "maven-metadata.xml.asc")) {
      assertTrue(deniesOverwrite(fixture, hosted(RepositoryFormat.YUM, "ALLOW_ONCE"), path), path);
    }
  }

  private static boolean deniesOverwrite(Fixture fixture, RepositoryRuntime runtime, String path) {
    try {
      fixture.service.put(runtime, path, new ByteArrayInputStream(new byte[] {1}), "text/xml", "ci", null);
      return false;
    } catch (RepositoryExceptions.WritePolicyDenied denied) {
      return true;
    }
  }

  private static RepositoryRuntime hosted(RepositoryFormat format, String writePolicy) {
    return new RepositoryRuntime(1L, "hosted", format, RepositoryType.HOSTED, "hosted", true, 1L,
        writePolicy, null, null, true, null, null, null, null, null, List.of());
  }

  private static Fixture fixture() {
    AssetDao assetDao = mock(AssetDao.class);
    BlobStorageRegistry registry = mock(BlobStorageRegistry.class);
    RawAssetWriter writer = mock(RawAssetWriter.class);
    RawAssetReader reader = mock(RawAssetReader.class);
    AssetMetadataCache cache = mock(AssetMetadataCache.class);
    return new Fixture(
        assetDao,
        registry,
        writer,
        reader,
        cache,
        new RawHostedService(assetDao, registry, writer, reader, cache));
  }

  private static RepositoryRuntime runtime(
      RepositoryType type, Long blobStoreId, String writePolicy) {
    return new RepositoryRuntime(
        1L, "raw", RepositoryFormat.RAW, type, "raw", true, blobStoreId,
        writePolicy, null, null, true, "https://upstream.example.test/",
        60, 60, true, "ATTACHMENT", List.of());
  }

  private static CachedAssetMetadata snapshot(String path) {
    AssetRecord asset = new AssetRecord(
        1L, 1L, null, 2L, RepositoryFormat.RAW, path, null, path, "raw",
        "text/plain", 1L, null, Instant.EPOCH, Map.of());
    return CachedAssetMetadata.of(asset, null);
  }

  private record Fixture(
      AssetDao assetDao,
      BlobStorageRegistry registry,
      RawAssetWriter writer,
      RawAssetReader reader,
      AssetMetadataCache cache,
      RawHostedService service) {
  }
}
