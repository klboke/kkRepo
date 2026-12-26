package com.github.klboke.kkrepo.server.migration;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.klboke.kkrepo.core.BlobObjectMetadata;
import com.github.klboke.kkrepo.core.BlobReference;
import com.github.klboke.kkrepo.core.BlobStorage;
import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.persistence.jdbc.api.AssetDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.BrowseNodeDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.ComponentDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.DockerRegistryDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.HuggingFaceRegistryDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.PersistenceHashes;
import com.github.klboke.kkrepo.persistence.jdbc.api.RepositoryDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.RepositoryIndexRebuildDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.AssetBlobRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.AssetRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.ComponentRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.RepositoryDataMigrationAssetRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.RepositoryRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.docker.DockerManifestRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.docker.DockerManifestReferenceRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.docker.DockerTagRecord;
import com.github.klboke.kkrepo.protocol.docker.DockerConstants;
import com.github.klboke.kkrepo.protocol.docker.DockerProtocolException;
import com.github.klboke.kkrepo.protocol.maven.path.HashType;
import com.github.klboke.kkrepo.protocol.maven.path.MavenPath;
import com.github.klboke.kkrepo.protocol.maven.path.MavenPathParser;
import com.github.klboke.kkrepo.server.docker.DockerManifestParser;
import com.github.klboke.kkrepo.server.conda.CondaRepositoryDataMigrationWriter;
import com.github.klboke.kkrepo.server.conan.ConanRepositoryDataMigrationWriter;
import com.github.klboke.kkrepo.server.runtime.BlobStorageRegistry;
import com.github.klboke.kkrepo.server.r.RRepositoryDataMigrationWriter;
import com.github.klboke.kkrepo.server.support.dao.AssetDaoAdapter;
import com.github.klboke.kkrepo.server.transaction.TransientTransactionRetry;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.Set;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream;
import org.apache.commons.compress.compressors.gzip.GzipCompressorOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;

class RepositoryDataMigrationWriterTest {
  private static final byte[] SAMPLE = "kkrepo migration checksum\n".getBytes(StandardCharsets.UTF_8);
  private static final MavenPathParser MAVEN_PATH_PARSER = new MavenPathParser();

  @Test
  void npmMigrationReplacesMetadataAndInvalidatesHostedAndGroupCaches() {
    RepositoryRecord repository = new RepositoryRecord(
        16L, "npm-hosted", RepositoryFormat.NPM, RepositoryType.HOSTED,
        "npm-hosted", true, 1L, null, null, null, null, "ALLOW_ONCE", true, Map.of());
    RepositoryDao repositories = mock(RepositoryDao.class);
    when(repositories.findById(repository.id())).thenReturn(Optional.of(repository));
    RecordingAssetDao assets = new RecordingAssetDao();
    var metadataCache = mock(com.github.klboke.kkrepo.server.cache.AssetMetadataCache.class);
    var packumentCache = mock(com.github.klboke.kkrepo.server.npm.NpmGroupPackumentCache.class);
    var memberCache = mock(com.github.klboke.kkrepo.server.cache.GroupMemberAssetCache.class);
    RepositoryDataMigrationWriter writer = new RepositoryDataMigrationWriter(
        repositories, mock(ComponentDao.class), assets, mock(BrowseNodeDao.class),
        new FixedBlobStorageRegistry(new MemoryBlobStorage()), mock(RepositoryIndexRebuildDao.class),
        mock(DockerRegistryDao.class), new DockerManifestParser(new ObjectMapper()), null,
        new TransientTransactionRetry(new RecordingTransactionManager(), 1, 0));
    writer.setNpmMigrationCaches(metadataCache, packumentCache, memberCache);
    String path = "@scope/demo";
    RepositoryDataMigrationAssetRecord source = new RepositoryDataMigrationAssetRecord(
        1L, 2L, "source", null, path, PersistenceHashes.pathHash(path),
        RepositoryFormat.NPM, "@scope", "demo", null, "PACKAGE_ROOT", "application/json", 1L,
        "source-blob-ref", Instant.EPOCH, null, Instant.EPOCH, Instant.EPOCH, "nexus", null,
        "PENDING", 0, null, null, null, null, null, null, Map.of(), Instant.EPOCH);
    assertThrows(IllegalArgumentException.class, () -> writer.write(repository.id(), source,
        new ByteArrayInputStream(SAMPLE), "application/json", false));
    assertNull(assets.asset, "npm writes without a pre-download snapshot must be rejected");
    for (int versions = 1; versions <= 2; versions++) {
      byte[] body = ("{\"name\":\"@scope/demo\",\"revision\":" + versions + "}")
          .getBytes(StandardCharsets.UTF_8);
      writer.write(repository.id(), source, new ByteArrayInputStream(body), "application/json", false,
          writer.captureNpmPackument(repository.id(), path));
      assertEquals(sha256Unchecked(body), assets.blob.sha256());
      assertEquals("package-root", assets.asset.kind());
    }
    assertEquals(1, assets.lockedReads);
    String winnerDigest = assets.blob.sha256();
    assertThrows(RepositoryDataMigrationWriter.StaleNpmPackumentException.class, () ->
        writer.write(repository.id(), source, new ByteArrayInputStream(SAMPLE), "application/json", false,
            new RepositoryDataMigrationWriter.NpmPackumentSnapshot(200L, 100L)));
    assertEquals(winnerDigest, assets.blob.sha256(), "an older download must not replace the winner");
    assertThrows(RepositoryDataMigrationWriter.StaleNpmPackumentException.class, () ->
        writer.write(repository.id(), source, new ByteArrayInputStream(SAMPLE), "application/json", false,
            new RepositoryDataMigrationWriter.NpmPackumentSnapshot(null, null)));
    assertEquals(List.of(100L), assets.retiredBlobs, "stale writers must not retire the winning blob");
    // Another replica inserts the first root after our absent-row check but before our insert.
    assets.asset = null;
    assets.loseNextInsert = true;
    assertThrows(RepositoryDataMigrationWriter.StaleNpmPackumentException.class, () ->
        writer.write(repository.id(), source, new ByteArrayInputStream(SAMPLE), "application/json", false,
            writer.captureNpmPackument(repository.id(), path)));
    assertEquals(900L, assets.asset.assetBlobId(), "the winning first publication must stay bound");
    assertEquals(List.of(100L), assets.retiredBlobs, "the winner must not be retired by an insert loser");
    verify(metadataCache, times(2)).evictAfterCommit(repository.id(), path);
    verify(packumentCache, times(2)).invalidateMemberPackageAfterCommit(repository.id(), path);
    verify(memberCache, times(2)).invalidateMemberAfterCommit(repository.id());
  }

  @ParameterizedTest
  @CsvSource({
      "packages/demo-package/1.0/demo_package-1.0-py3-none-any.whl, package, demo-package",
      "packages/demo-package/1.0/demo_package-1.0-py3-none-any.whl.metadata, package-metadata, demo-package",
      "packages/demo-package/1.0/demo_package-1.0.tar.gz, package, demo-package",
      "packages/demo-package/1.0/demo_package-1.0.tar.gz.asc, package-signature, demo-package",
      "simple/demo-package/, index, demo-package",
      "simple/, root-index,"
  })
  void pypiMigrationPersistsProtocolKindsAndRebuildsIndexesOnEveryRun(
      String path, String expectedKind, String project) {
    RepositoryRecord repository = new RepositoryRecord(
        16L, "pypi-hosted", RepositoryFormat.PYPI, RepositoryType.HOSTED,
        "pypi-hosted", true, 1L, null, null, null, null, "ALLOW_ONCE", true, Map.of());
    RepositoryDao repositories = mock(RepositoryDao.class);
    when(repositories.findById(repository.id())).thenReturn(Optional.of(repository));
    ComponentDao components = mock(ComponentDao.class);
    when(components.upsertReturningId(any())).thenReturn(501L);
    RecordingAssetDao assets = new RecordingAssetDao();
    RepositoryIndexRebuildDao rebuilds = mock(RepositoryIndexRebuildDao.class);
    RepositoryDataMigrationWriter writer = new RepositoryDataMigrationWriter(
        repositories, components, assets, mock(BrowseNodeDao.class),
        new FixedBlobStorageRegistry(new MemoryBlobStorage()), rebuilds,
        mock(DockerRegistryDao.class), new DockerManifestParser(new ObjectMapper()), null,
        new TransientTransactionRetry(new RecordingTransactionManager(), 1, 0));
    RepositoryDataMigrationAssetRecord source = new RepositoryDataMigrationAssetRecord(
        1L, 2L, "source", project == null ? null : "component", path, PersistenceHashes.pathHash(path),
        RepositoryFormat.PYPI, null, project, project == null ? null : "1.0", "PACKAGE",
        "application/octet-stream", (long) SAMPLE.length, "source-blob-ref",
        Instant.EPOCH, null, Instant.EPOCH, Instant.EPOCH, "nexus", "127.0.0.1", "PENDING", 0,
        null, null, null, null, null, null, Map.of(), Instant.EPOCH);

    for (int run = 0; run < 2; run++) {
      var result = writer.write(repository.id(), source, new ByteArrayInputStream(SAMPLE),
          "application/octet-stream", true);
      assertEquals(200L, result.assetId());
      assertEquals(expectedKind, assets.asset.kind());
      assertEquals(path, assets.asset.path());
      assertEquals(sha256Unchecked(SAMPLE), assets.blob.sha256());
    }
    verify(rebuilds, times(2)).enqueue(repository.id(), RepositoryIndexRebuildDao.PYPI_ROOT);
    if (project != null) {
      verify(rebuilds, times(2)).enqueue(repository.id(), RepositoryIndexRebuildDao.PYPI_PROJECT, project);
    }
  }

  @Test
  void delegatesRSourcePackagesToTheProtocolMigrationWriter() {
    RepositoryDao repositories = mock(RepositoryDao.class);
    when(repositories.findById(15L)).thenReturn(Optional.of(rRepository()));
    RepositoryDataMigrationWriter writer = migrationWriter(
        repositories, mock(ComponentDao.class), mock(AssetDao.class), mock(BrowseNodeDao.class));
    RepositoryDataMigrationAssetRecord source = rSource(
        "src/contrib/demo_1.0.0.tar.gz", 7);

    assertEquals("R migration writer is not configured", assertThrows(
        IllegalStateException.class,
        () -> writer.write(15L, source, new ByteArrayInputStream(SAMPLE),
            "application/x-gzip", true)).getMessage());

    RRepositoryDataMigrationWriter r = mock(RRepositoryDataMigrationWriter.class);
    when(r.write(any(), any(), any(), anyBoolean())).thenReturn(
        new RRepositoryDataMigrationWriter.MigratedAsset(21L, 22L, 23L, "object"));
    writer.setRMigrationWriter(r);

    RepositoryDataMigrationWriter.WriteResult result = writer.write(
        15L, source, new ByteArrayInputStream(SAMPLE), "application/x-gzip", true);

    assertEquals(21L, result.componentId());
    assertEquals(22L, result.assetId());
    assertEquals(23L, result.assetBlobId());
    assertEquals("object", result.assetBlobObjectKey());
    verify(r).write(any(), any(), any(), anyBoolean());
  }

  @Test
  void classifiesRMigrationAssetsByCanonicalSourcePath() throws Exception {
    Method assetKind = RepositoryDataMigrationWriter.class.getDeclaredMethod(
        "assetKind", RepositoryFormat.class, RepositoryDataMigrationAssetRecord.class);
    assetKind.setAccessible(true);

    assertEquals("r-source-package", assetKind.invoke(
        null, RepositoryFormat.R, rSource("src/contrib/demo_1.0.0.tar.gz", 7)));
    assertEquals("r-metadata", assetKind.invoke(
        null, RepositoryFormat.R, rSource("src/contrib/PACKAGES.gz", 7)));
  }

  @Test
  void mavenMigrationStreamsFourExactChecksumsAndLinksSiblingsTogether() {
    var target = new RepositoryRecord(16L, "maven-hosted", RepositoryFormat.MAVEN2, RepositoryType.HOSTED,
        "maven2-hosted", true, 1L, null, null, null, null, "ALLOW_ONCE", true, Map.of());
    var repositories = mock(RepositoryDao.class);
    when(repositories.findById(16L)).thenReturn(Optional.of(target));
    var components = mock(ComponentDao.class);
    when(components.upsertReturningId(any())).thenReturn(501L);
    var storage = new MemoryBlobStorage();
    var browse = mock(BrowseNodeDao.class, org.mockito.Mockito.CALLS_REAL_METHODS);
    var writer = new RepositoryDataMigrationWriter(repositories, components, new RecordingAssetDao(), browse,
        new FixedBlobStorageRegistry(storage), mock(RepositoryIndexRebuildDao.class),
        mock(DockerRegistryDao.class), new DockerManifestParser(new ObjectMapper()), null,
        new TransientTransactionRetry(new RecordingTransactionManager(), 1, 0));
    String path = "com/acme/app/1.0/app-1.0.jar";
    var source = new RepositoryDataMigrationAssetRecord(
        1L, 2L, "source", "component", path, PersistenceHashes.pathHash(path),
        RepositoryFormat.MAVEN2, "com.acme", "app", "1.0", "ARTIFACT", "application/java-archive",
        (long) SAMPLE.length, "source-blob-ref", Instant.EPOCH, null, Instant.EPOCH, Instant.EPOCH,
        "nexus", "127.0.0.1", "PENDING", 0, null, null, null, null, null, null, Map.of(), Instant.EPOCH);
    writer.write(16L, source, new ByteArrayInputStream(SAMPLE), "application/java-archive", true);
    assertEquals(1, storage.fileUploads);
    assertEquals(4, storage.streams.size());
    Map<String, Long> expected = new java.util.LinkedHashMap<>();
    for (var checksum : RepositoryDataMigrationWriter.generatedMavenChecksums(
        MAVEN_PATH_PARSER.parsePath(path), digest(HashType.MD5), digest(HashType.SHA1),
        digest(HashType.SHA256), digest(HashType.SHA512))) {
      assertArrayEquals(checksum.payload(), storage.streams.get(checksum.path().path()));
      expected.put(checksum.path().path(), 200L);
    }
    verify(browse).upsertSiblingAssets(16L, expected, 501L);
  }

  private static final String YUM_XML = "org/acme/dist/maven-metadata.xml";
  private static final byte[] YUM_CONTENT = "<metadata>v2</metadata>".getBytes(StandardCharsets.UTF_8);

  @Test
  void outdatedYumChecksumsAreReplacedAndAllOtherFilesKeepTheirBytes() {
    var target = new YumTarget();
    target.store(YUM_XML, YUM_CONTENT);
    var kept = new java.util.LinkedHashMap<String, String>();
    kept.put(YUM_XML + ".md5", "0".repeat(31) + "\n");
    kept.put(YUM_XML + ".sha256", yumDigest("SHA-256").toUpperCase(java.util.Locale.ROOT));
    kept.put(YUM_XML + ".SHA1", "0".repeat(40));
    kept.put("org/acme/other/maven-metadata.xml.sha1", "0".repeat(40));
    kept.put("org/acme/dist/dist-1.0.rpm.sha1", "0".repeat(40));
    kept.forEach((path, content) -> target.store(path, content.getBytes(StandardCharsets.US_ASCII)));
    target.store(YUM_XML + ".sha1", "0".repeat(40).getBytes(StandardCharsets.US_ASCII));
    target.store(YUM_XML + ".sha512", "A".repeat(128).getBytes(StandardCharsets.US_ASCII));
    target.assets.dropRecordedSha512(YUM_XML);
    target.assets.updates = 0;

    assertEquals(Map.of(), target.writer.repairYumChecksums(17L,
        List.of(YUM_XML, "org/acme/other/maven-metadata.xml", "absent/maven-metadata.xml"), (path, result) -> { }));

    assertEquals(yumDigest("SHA-1"), target.text(YUM_XML + ".sha1"));
    assertEquals(yumDigest("SHA-512"), target.text(YUM_XML + ".sha512"));
    assertArrayEquals(YUM_CONTENT, target.served(YUM_XML));
    kept.forEach((path, content) -> assertEquals(content, target.text(path), path));
    assertEquals(2, target.assets.updates);
    assertEquals(7 + 1, target.assets.byPath.size());
    assertEquals(List.of(), target.writer.findOutdatedYumChecksums(17L, List.of(YUM_XML)));
  }

  @Test
  void yumChecksumsThatAgreeWithTheRecordedDigestsAreNotRead() {
    var target = new YumTarget();
    target.store(YUM_XML, YUM_CONTENT);
    target.store(YUM_XML + ".sha1", yumDigest("SHA-1").getBytes(StandardCharsets.US_ASCII));
    target.unreadable = target.assets.blobs.get(
        target.assets.byPath.get(YUM_XML + ".sha1").assetBlobId()).sha256();
    assertEquals(List.of(), target.writer.findOutdatedYumChecksums(17L, List.of(YUM_XML + ".sha1", "a/b.rpm")));
  }

  @Test
  void aYumFileWithoutABlobIsNotOutdated() {
    var target = new YumTarget();
    for (String path : List.of(YUM_XML, YUM_XML + ".sha1")) {
      target.store(path, YUM_CONTENT);
      target.assets.byPath.computeIfPresent(path, (key, asset) -> YumAssetDao.bind(asset, asset.id(), null, 0));
      assertEquals(List.of(), target.writer.findOutdatedYumChecksums(17L, List.of(YUM_XML)));
    }
  }

  @Test
  void aProxyKeepsYumChecksumsThatDoNotAgree() {
    var target = new YumTarget(RepositoryType.PROXY);
    target.store(YUM_XML, YUM_CONTENT);
    target.store(YUM_XML + ".sha1", "0".repeat(40).getBytes(StandardCharsets.US_ASCII));
    assertEquals(Map.of(), target.writer.repairYumChecksums(17L, List.of(YUM_XML), (path, result) -> { }));
    assertEquals("0".repeat(40), target.text(YUM_XML + ".sha1"));
  }

  @Test
  void aYumDocumentOrChecksumThatChangesDuringTheRepairIsReadAgain() {
    for (String changed : List.of("document", "checksum")) {
      var target = new YumTarget();
      target.store(YUM_XML, "older".getBytes(StandardCharsets.UTF_8));
      target.store(YUM_XML + ".sha1", "0".repeat(40).getBytes(StandardCharsets.US_ASCII));
      if (changed.equals("checksum")) target.store(YUM_XML, YUM_CONTENT);
      Runnable change = () -> {
        if (changed.equals("document")) target.store(YUM_XML, YUM_CONTENT);
        target.store(YUM_XML + ".sha1", (changed.equals("document") ? "1".repeat(40) : "1".repeat(39) + "\n")
            .getBytes(StandardCharsets.US_ASCII));
      };
      target.assets.beforeLock = change;
      assertEquals(Map.of(), target.writer.repairYumChecksums(17L, List.of(YUM_XML), (path, result) -> { }));
      assertEquals(changed.equals("document") ? yumDigest("SHA-1") : "1".repeat(39) + "\n",
          target.text(YUM_XML + ".sha1"));
    }
  }

  @Test
  void aRepairThatSucceedsOnTheLastAttemptIsNotAFailure() {
    var target = new YumTarget();
    target.store(YUM_XML, YUM_CONTENT);
    target.store(YUM_XML + ".sha1", "0".repeat(40).getBytes(StandardCharsets.US_ASCII));
    var calls = new java.util.concurrent.atomic.AtomicInteger();
    Runnable[] fail = new Runnable[1];
    fail[0] = () -> {
      if (calls.incrementAndGet() < 5) {
        target.assets.beforeLock = fail[0];
        throw new IllegalStateException("database is not available");
      }
    };
    target.assets.beforeLock = fail[0];
    assertEquals(Map.of(), target.writer.repairYumChecksums(17L, List.of(YUM_XML), (path, result) -> { }));
    assertEquals(5, calls.get());
    assertEquals(yumDigest("SHA-1"), target.text(YUM_XML + ".sha1"));
  }

  @Test
  void aYumDocumentAndItsChecksumFileAreLockedInTheOrderOfTheirIds() {
    var target = new YumTarget();
    target.store(YUM_XML + ".sha1", "0".repeat(40).getBytes(StandardCharsets.US_ASCII));
    target.store(YUM_XML, YUM_CONTENT);
    target.assets.lockedIds.clear();
    target.writer.repairYumChecksums(17L, List.of(YUM_XML), (path, result) -> { });
    assertEquals(List.of(target.assets.byPath.get(YUM_XML + ".sha1").id(), target.assets.byPath.get(YUM_XML).id()),
        target.assets.lockedIds.subList(0, 2));
  }

  @Test
  void anUnreadableYumChecksumFailsOnlyItsOwnDocument() {
    var target = new YumTarget();
    String other = "org/acme/other/maven-metadata.xml";
    target.store(YUM_XML, YUM_CONTENT);
    target.store(YUM_XML + ".sha1", "0".repeat(40).getBytes(StandardCharsets.US_ASCII));
    target.store(other, YUM_CONTENT);
    target.store(other + ".sha1", "1".repeat(40).getBytes(StandardCharsets.US_ASCII));
    target.unreadable = target.assets.blobs.get(
        target.assets.byPath.get(YUM_XML + ".sha1").assetBlobId()).sha256();
    assertEquals(2, target.writer.findOutdatedYumChecksums(17L, List.of(YUM_XML, other)).size());
    assertEquals(Set.of(YUM_XML + ".sha1"), target.writer.repairYumChecksums(17L, List.of(YUM_XML, other), (path, result) -> { }).keySet());
    assertEquals(yumDigest("SHA-1"), target.text(other + ".sha1"));
  }

  @Test
  void eachRepairedYumChecksumIsReportedWithItsNewBlob() {
    var target = new YumTarget();
    target.store(YUM_XML, YUM_CONTENT);
    target.store(YUM_XML + ".sha1", "0".repeat(40).getBytes(StandardCharsets.US_ASCII));
    target.store(YUM_XML + ".md5", yumDigest("MD5").getBytes(StandardCharsets.US_ASCII));
    var repaired = new java.util.HashMap<String, RepositoryDataMigrationWriter.WriteResult>();
    assertEquals(Map.of(), target.writer.repairYumChecksums(17L, List.of(YUM_XML), repaired::put));
    var checksum = target.assets.byPath.get(YUM_XML + ".sha1");
    assertEquals(Set.of(YUM_XML + ".sha1"), repaired.keySet());
    assertEquals(checksum.id(), repaired.get(YUM_XML + ".sha1").assetId());
    assertEquals(checksum.assetBlobId(), repaired.get(YUM_XML + ".sha1").assetBlobId());
  }

  @Test
  void aYumDocumentMustBeTheFileThatTheSourceRecorded() {
    var target = new YumTarget();
    byte[] sameSize = new byte[YUM_CONTENT.length];
    for (byte[] body : List.of(new byte[3], sameSize)) {
      assertThrows(RepositoryDataMigrationWriter.YumDocumentMismatchException.class,
          () -> target.importRecorded(YUM_XML, body, yumDigest("SHA-256"), true));
      assertFalse(target.assets.byPath.containsKey(YUM_XML));
    }
    assertTrue(assertThrows(RepositoryDataMigrationWriter.YumDocumentMismatchException.class,
        () -> target.importRecorded(YUM_XML, sameSize, yumDigest("SHA-256"), true)).getMessage()
        .contains("expected " + YUM_CONTENT.length + " bytes with SHA-256 " + yumDigest("SHA-256") + ", actual "));
    // Without a recorded digest only the size can be compared.
    assertThrows(RepositoryDataMigrationWriter.YumDocumentMismatchException.class,
        () -> target.importRecorded(YUM_XML, new byte[3], null, true));
    target.importRecorded(YUM_XML, YUM_CONTENT, yumDigest("SHA-256").toUpperCase(java.util.Locale.ROOT), true);
    assertEquals(new String(YUM_CONTENT, StandardCharsets.US_ASCII), target.text(YUM_XML));
    // Other files have only the size check. A job can disable that check, but not the check of the document.
    target.importRecorded(YUM_XML + ".sha1", sameSize, yumDigest("SHA-256"), true);
    assertThrows(IllegalStateException.class,
        () -> target.importRecorded(YUM_XML + ".sha1", new byte[3], null, true));
    target.importRecorded(YUM_XML + ".sha1", new byte[3], null, false);
    assertThrows(RepositoryDataMigrationWriter.YumDocumentMismatchException.class,
        () -> target.importRecorded(YUM_XML, sameSize, yumDigest("SHA-256"), false));
  }

  private static byte[] ascii(String text) {
    return text.getBytes(StandardCharsets.US_ASCII);
  }

  @Test
  void aRepairStopsIfOnlyTheDocumentWasReplaced() {
    var target = new YumTarget();
    target.store(YUM_XML, ascii("older"));
    target.store(YUM_XML + ".sha1", ascii(yumDigest("SHA-1")));
    target.assets.beforeLock = () -> target.store(YUM_XML, YUM_CONTENT);
    var repaired = new java.util.ArrayList<String>();
    assertEquals(Map.of(), target.writer.repairYumChecksums(17L, List.of(YUM_XML), (path, result) -> repaired.add(path)));
    assertEquals(yumDigest("SHA-1"), target.text(YUM_XML + ".sha1"));
    assertEquals(List.of(), repaired);
  }

  @Test
  void documentsOfMoreThanOneQueryAreCompared() {
    var target = new YumTarget();
    var documents = new java.util.ArrayList<String>();
    for (int i = 0; i < 401; i++) {
      String path = "g" + i + "/maven-metadata.xml";
      documents.add(path);
      target.store(path, YUM_CONTENT);
      target.store(path + ".sha1", ascii("0".repeat(40)));
    }
    assertEquals(401, target.writer.findOutdatedYumChecksums(17L, documents).size());
  }

  @Test
  void aMissingBlobIsAFailureAndTheChecksumIsKept() {
    for (String missing : List.of(YUM_XML, YUM_XML + ".sha512")) {
      var target = new YumTarget();
      target.store(YUM_XML, YUM_CONTENT);
      target.store(YUM_XML + ".sha512", ascii("0".repeat(128)));
      target.assets.dropRecordedSha512(YUM_XML);
      target.storage.streams.remove(target.assets.blobs.get(target.assets.byPath.get(missing).assetBlobId()).sha256());
      long before = target.assets.byPath.get(YUM_XML + ".sha512").assetBlobId();
      var failures = target.writer.repairYumChecksums(17L, List.of(YUM_XML), (path, result) -> { });
      // The file that is missing is imported again, and not only its checksum.
      assertEquals(Set.of(missing), failures.keySet());
      assertTrue(failures.get(missing).getMessage().startsWith("Cannot read " + missing + ": "));
      assertNotNull(failures.get(missing).getCause());
      assertEquals(before, target.assets.byPath.get(YUM_XML + ".sha512").assetBlobId());
    }
  }

  @Test
  void aDocumentIsComparedOneTimeForAllItsFiles() {
    var target = new YumTarget();
    target.store(YUM_XML, YUM_CONTENT);
    target.store(YUM_XML + ".sha1", ascii("0".repeat(40)));
    assertEquals(1, target.writer.findOutdatedYumChecksums(17L, List.of(YUM_XML, YUM_XML + ".sha1", "a/b.rpm")).size());
  }

  @Test
  void aDigestOfAnotherAlgorithmIsKept() {
    var target = new YumTarget();
    target.store(YUM_XML, YUM_CONTENT);
    target.store(YUM_XML + ".sha1", ascii("0".repeat(64)));
    assertEquals(List.of(), target.writer.findOutdatedYumChecksums(17L, List.of(YUM_XML)));
  }

  @Test
  void aDocumentWithoutABlobIsNotCompared() {
    var target = new YumTarget();
    target.assets.strict = true;
    target.store(YUM_XML, YUM_CONTENT);
    target.assets.byPath.computeIfPresent(YUM_XML, (key, asset) -> YumAssetDao.bind(asset, asset.id(), null, 0));
    assertEquals(List.of(), target.writer.findOutdatedYumChecksums(17L, List.of(YUM_XML)));
  }

  @Test
  void aRepairIsReportedBeforeItsCommitAndKeepsTheOtherFields() {
    var target = new YumTarget();
    target.store(YUM_XML, YUM_CONTENT);
    target.store(YUM_XML + ".sha1", ascii("0".repeat(40)));
    org.mockito.Mockito.clearInvocations(target.browse);
    target.transactions.commits = 0;
    var results = new java.util.ArrayList<RepositoryDataMigrationWriter.WriteResult>();
    target.writer.repairYumChecksums(17L, List.of(YUM_XML), (path, result) -> {
      assertEquals(0, target.transactions.commits);
      results.add(result);
    });
    assertEquals(1, target.transactions.commits);
    assertEquals("text/plain", target.assets.lastContentType);
    assertEquals(40, target.assets.byPath.get(YUM_XML + ".sha1").size());
    org.mockito.Mockito.verifyNoInteractions(target.browse);
    assertEquals("METADATA", target.assets.lastAttributes.get("sourceAssetKind"));
    assertEquals(List.of(), target.deleted);
  }

  @Test
  void aFileThatChangesAtEachAttemptIsReportedAsAYumFile() {
    var target = new YumTarget();
    target.store(YUM_XML, YUM_CONTENT);
    target.store(YUM_XML + ".sha1", ascii("0".repeat(40)));
    int[] version = {0};
    Runnable[] change = new Runnable[1];
    change[0] = () -> {
      target.store(YUM_XML, ascii("version " + ++version[0]));
      target.assets.beforeLock = change[0];
    };
    target.assets.beforeLock = change[0];
    var failures = target.writer.repairYumChecksums(17L, List.of(YUM_XML), (path, result) -> { });
    assertEquals(YUM_XML + ".sha1 or its document changed during the repair", failures.get(YUM_XML + ".sha1").getMessage());
  }

  @Test
  void aRepairKeepsTheAttributesOfTheChecksumFile() {
    var target = new YumTarget();
    target.store(YUM_XML, YUM_CONTENT);
    target.store(YUM_XML + ".sha1", ascii("0".repeat(40)));
    var before = target.assets.byPath.get(YUM_XML + ".sha1");
    var attributes = new java.util.LinkedHashMap<String, Object>(before.attributes());
    attributes.put("sourceBlobRef", "source-blob");
    attributes.put("sourceAttributes", Map.of("checksum", Map.of("sha1", "0".repeat(40))));
    attributes.put("addedOnTheTarget", "value");
    target.assets.byPath.put(before.path(), new AssetRecord(before.id(), before.repositoryId(), before.componentId(),
        before.assetBlobId(), before.format(), before.path(), before.pathHash(), before.name(), before.kind(),
        before.contentType(), before.size(), before.lastDownloadedAt(), before.lastUpdatedAt(), attributes));
    assertEquals(Map.of(), target.writer.repairYumChecksums(17L, List.of(YUM_XML), (path, result) -> { }));
    var expected = new java.util.LinkedHashMap<>(attributes);
    expected.put("sha512", java.util.HexFormat.of().formatHex(digestOf("SHA-512", ascii(yumDigest("SHA-1")))));
    assertEquals(expected, target.assets.lastAttributes);
  }

  @Test
  void aLargeDocumentWithoutARecordedDigestIsNotReadIntoMemory() {
    var target = new YumTarget();
    target.store(YUM_XML, YUM_CONTENT);
    target.store(YUM_XML + ".sha512", ascii("0".repeat(128)));
    target.assets.dropRecordedSha512(YUM_XML);
    target.largeFile = yumDigest("SHA-256");
    assertEquals(Map.of(), target.writer.repairYumChecksums(17L, List.of(YUM_XML), (path, result) -> { }));
    assertEquals(yumDigest("SHA-512"), target.text(YUM_XML + ".sha512"));
  }

  @Test
  void aRepairKeepsTheContentTypeAndKindThatChangedAfterTheComparison() {
    var target = new YumTarget();
    target.store(YUM_XML, YUM_CONTENT);
    target.store(YUM_XML + ".sha1", ascii("0".repeat(40)));
    target.assets.beforeLock = () -> target.assets.byPath.computeIfPresent(YUM_XML + ".sha1", (path, before) ->
        new AssetRecord(before.id(), before.repositoryId(), before.componentId(), before.assetBlobId(), before.format(),
            before.path(), before.pathHash(), before.name(), "yum", "application/x-checksum", before.size(),
            before.lastDownloadedAt(), before.lastUpdatedAt(), before.attributes()));
    assertEquals(Map.of(), target.writer.repairYumChecksums(17L, List.of(YUM_XML), (path, result) -> { }));
    assertEquals("application/x-checksum", target.assets.lastContentType);
    assertEquals("yum", target.assets.lastKind);
    assertEquals(yumDigest("SHA-1"), target.text(YUM_XML + ".sha1"));
  }

  private static byte[] digestOf(String algorithm, byte[] content) {
    try {
      return java.security.MessageDigest.getInstance(algorithm).digest(content);
    } catch (java.security.NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  @Test
  void anUploadThatIsNotUsedIsDeleted() {
    var target = new YumTarget();
    target.store(YUM_XML, YUM_CONTENT);
    target.store(YUM_XML + ".sha1", ascii("0".repeat(40)));
    target.store("other/file", ascii(yumDigest("SHA-1")));
    target.assets.live = false;
    target.assets.blobs.replaceAll((id, blob) -> blob.sha256().equals(target.assets.blobs.get(target.assets.byPath.get("other/file").assetBlobId()).sha256())
        ? new AssetBlobRecord(blob.id(), blob.blobStoreId(), "x@old", blob.blobRefHash(), "old", blob.objectKeyHash(), blob.sha1(), blob.sha256(), blob.md5(), blob.size(), blob.contentType(), null, null, null, null, blob.attributes()) : blob);
    assertEquals(Map.of(), target.writer.repairYumChecksums(17L, List.of(YUM_XML), (path, result) -> { }));
    assertEquals(1, target.deleted.size());
    assertEquals(target.assets.byPath.get("other/file").assetBlobId(), target.assets.byPath.get(YUM_XML + ".sha1").assetBlobId());
  }

  @Test
  void anUploadIsDeletedAfterAFailure() {
    var target = new YumTarget();
    target.store(YUM_XML, YUM_CONTENT);
    target.store(YUM_XML + ".sha1", ascii("0".repeat(40)));
    target.assets.live = false;
    target.assets.beforeLock = () -> { throw new IllegalStateException("database is not available"); };
    assertEquals(Map.of(), target.writer.repairYumChecksums(17L, List.of(YUM_XML), (path, result) -> { }));
    assertEquals(1, target.deleted.size());
  }

  private static String yumDigest(String algorithm) {
    try {
      return java.util.HexFormat.of().formatHex(
          java.security.MessageDigest.getInstance(algorithm).digest(YUM_CONTENT));
    } catch (java.security.NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  private static RepositoryDataMigrationAssetRecord yumSource(String path) {
    return yumSource(path, null);
  }

  private static RepositoryDataMigrationAssetRecord yumSource(String path, Long size) {
    return new RepositoryDataMigrationAssetRecord(
        1L, 2L, "source", null, path, PersistenceHashes.pathHash(path),
        RepositoryFormat.YUM, null, null, null, "METADATA", "text/plain",
        size, "source-blob-ref", Instant.EPOCH, null, Instant.EPOCH, Instant.EPOCH,
        "nexus", "127.0.0.1", "PENDING", 0, null, null, null, null, null, null, Map.of(), Instant.EPOCH);
  }


  private static final class YumTarget {
    private final RepositoryDao repositories = mock(RepositoryDao.class);
    private final YumAssetDao assets = new YumAssetDao();
    private final BrowseNodeDao browse = mock(BrowseNodeDao.class);
    private final RecordingTransactionManager transactions = new RecordingTransactionManager();
    private final MemoryBlobStorage storage = new MemoryBlobStorage() {
      @Override
      public BlobReference putFile(String repository, String logicalPath, Path file, String sha256) {
        try {
          return put(repository, sha256, Files.newInputStream(file), Files.size(file), sha256);
        } catch (java.io.IOException e) {
          throw new java.io.UncheckedIOException(e);
        }
      }

      @Override
      public void delete(BlobReference reference) {
        deleted.add(reference);
      }

      @Override
      public BlobReference put(String repository, String logicalPath, InputStream content, long size, String sha256) {
        return super.put(repository, sha256, content, size, sha256);
      }

      @Override
      public Optional<InputStream> get(BlobReference reference) {
        if (reference.sha256().equals(unreadable)) throw new IllegalStateException("storage is not available");
        return Optional.ofNullable(streams.get(reference.sha256())).map(content -> new ByteArrayInputStream(content) {
          @Override
          public byte[] readAllBytes() {
            if (reference.sha256().equals(largeFile)) throw new AssertionError("The whole file was read into memory");
            return super.readAllBytes();
          }
        });
      }
    };
    private final RepositoryDataMigrationWriter writer;

    private String unreadable;
    private String largeFile;
    private final List<BlobReference> deleted = new java.util.ArrayList<>();

    private YumTarget() {
      this(RepositoryType.HOSTED);
    }

    private YumTarget(RepositoryType type) {
      when(repositories.findById(17L)).thenReturn(Optional.of(new RepositoryRecord(17L, "yum-hosted",
          RepositoryFormat.YUM, type, "yum-hosted", true, 1L, null, null, null, null,
          "ALLOW", true, Map.of())));
      writer = new RepositoryDataMigrationWriter(repositories, mock(ComponentDao.class), assets,
          browse, new FixedBlobStorageRegistry(storage), mock(RepositoryIndexRebuildDao.class),
          mock(DockerRegistryDao.class), new DockerManifestParser(new ObjectMapper()), null,
          new TransientTransactionRetry(transactions, 1, 0));
    }

    private void store(String path, byte[] content) {
      writer.write(17L, yumSource(path), new ByteArrayInputStream(content), "text/plain", false,
          writer.captureNpmPackument(17L, path));
    }

    /** Imports a response for a file that the source recorded with the size of the XML and this digest. */
    private void importRecorded(String path, byte[] body, String sha256, boolean validate) {
      var source = yumSource(path, (long) YUM_CONTENT.length);
      if (sha256 != null) {
        source = new RepositoryDataMigrationAssetRecord(1L, 2L, "source", null, path, source.sourcePathHash(),
            RepositoryFormat.YUM, null, null, null, "METADATA", "text/plain", source.size(), null,
            null, null, null, null, null, null, "PENDING", 0, null, null, null, null, null, null,
            Map.of("attributes", Map.of("checksums", Map.of("sha256", sha256))), null);
      }
      writer.write(17L, source, new ByteArrayInputStream(body), "text/plain", validate,
          writer.captureNpmPackument(17L, path));
    }

    private byte[] served(String path) {
      return storage.streams.get(assets.blobs.get(assets.byPath.get(path).assetBlobId()).sha256());
    }

    private String text(String path) {
      return new String(served(path), StandardCharsets.US_ASCII);
    }
  }

  private static final class YumAssetDao extends AssetDaoAdapter {
    private final Map<String, AssetRecord> byPath = new java.util.TreeMap<>();
    private final Map<Long, AssetBlobRecord> blobs = new java.util.TreeMap<>();
    private long nextId = 1;
    private Runnable beforeLock = () -> { };
    private final List<Long> lockedIds = new java.util.ArrayList<>();
    private int updates;
    private boolean strict;
    private boolean live = true;
    private String lastContentType;
    private String lastKind;
    private Map<String, Object> lastAttributes;

    private YumAssetDao() {
      super(null, null);
    }

    private void dropRecordedSha512(String path) {
      blobs.computeIfPresent(byPath.get(path).assetBlobId(), (id, blob) -> blob.withAttributes(Map.of()));
    }

    @Override
    public Optional<AssetRecord> findAssetByPath(long repositoryId, String path) {
      return Optional.ofNullable(byPath.get(path));
    }

    @Override
    public Optional<AssetRecord> findAssetByIdForUpdate(long id) {
      Runnable action = beforeLock;
      beforeLock = () -> { };
      action.run();
      lockedIds.add(id);
      return byPath.values().stream().filter(asset -> asset.id() == id).findFirst();
    }

    @Override
    public Map<Long, AssetRecord> findAssetsByIdsForUpdate(java.util.Collection<Long> ids) {
      Map<Long, AssetRecord> found = new java.util.TreeMap<>();
      ids.stream().sorted().forEach(id -> findAssetByIdForUpdate(id).ifPresent(asset -> found.put(id, asset)));
      return found;
    }

    @Override
    public Map<String, AssetRecord> findAssetsByPaths(long repositoryId, java.util.Collection<String> paths) {
      var found = new java.util.TreeMap<>(byPath);
      found.keySet().retainAll(paths);
      return found;
    }

    @Override
    public Optional<AssetBlobRecord> findBlobById(long id) {
      return Optional.ofNullable(blobs.get(id));
    }

    @Override
    public int updateBlobAttributes(long id, Map<String, Object> attributes) {
      blobs.computeIfPresent(id, (key, blob) -> blob.withAttributes(attributes));
      return 1;
    }

    @Override
    public Map<Long, AssetBlobRecord> findBlobsByIds(java.util.Collection<Long> ids) {
      if (ids.isEmpty() || strict && ids.stream().allMatch(java.util.Objects::isNull)) return Map.of();
      var found = new java.util.LinkedHashMap<>(blobs);
      found.keySet().retainAll(ids);
      return found;
    }

    @Override
    public Optional<AssetBlobRecord> findReusableBlobBySha256(long blobStoreId, String sha256, long size) {
      var found = blobs.values().stream().filter(blob -> blob.sha256().equals(sha256) && blob.size() == size
          && blob.blobStoreId() == blobStoreId).findFirst();
      return found;
    }

    @Override
    public Map<String, AssetBlobRecord> findReusableBlobsBySha256(long storeId, Map<String, Long> sizes) {
      Map<String, AssetBlobRecord> found = new java.util.LinkedHashMap<>();
      sizes.forEach((hash, size) -> findReusableBlobBySha256(storeId, hash, size)
          .ifPresent(blob -> found.put(hash, blob)));
      return found;
    }

    @Override
    public AssetBlobRecord insertBlobOrFindExisting(AssetBlobRecord record) {
      var stored = record.withId(nextId++);
      blobs.put(stored.id(), stored);
      return stored;
    }

    @Override
    public OptionalLong tryInsertAsset(AssetRecord record) {
      long id = nextId++;
      byPath.put(record.path(), bind(record, id, record.assetBlobId(), record.size()));
      return OptionalLong.of(id);
    }

    @Override
    public int updateAssetBlobBindingAndMetadata(
        long assetId, Long componentId, long assetBlobId, String kind, String contentType,
        long size, Instant lastUpdatedAt, Map<String, Object> attributes) {
      updates++;
      lastContentType = contentType;
      lastKind = kind;
      lastAttributes = attributes;
      byPath.replaceAll((path, asset) -> asset.id() == assetId ? bind(asset, assetId, assetBlobId, size) : asset);
      return 1;
    }

    @Override
    public int markBlobDeletedIfUnreferenced(long id, String reason) {
      return 1;
    }

    @Override
    public boolean hasLiveBlobForObjectKeyHash(long blobStoreId, byte[] objectKeyHash) {
      return live;
    }

    private static AssetRecord bind(AssetRecord asset, long id, Long blobId, long size) {
      return new AssetRecord(id, asset.repositoryId(), asset.componentId(), blobId, asset.format(), asset.path(),
          asset.pathHash(), asset.name(), asset.kind(), asset.contentType(), size,
          asset.lastDownloadedAt(), asset.lastUpdatedAt(), asset.attributes());
    }
  }

  @Test
  void generatedMavenChecksumPayloadsMatchNexusUploadHandlerSemantics() {
    String md5 = "d66cfec994ca50e0a9830dd6c6be982a";
    String sha1 = "49e74bffd0f0c03a549168345d62e1ace42d39bd";
    String sha256 = "74398b43ab3feaa6d2231ff0318f6862a157b34991a515025d89325b9c458db2";
    String sha512 = "e6f835a1cec59cdf01b05765808a53a1980c6fea27cc466ea87bee6dcb9334cbd0dc4db659750552824c66261ceeafc5627179e26d40eeadc9527422926093fe";

    assertEquals(md5, digest(HashType.MD5));
    assertEquals(sha1, digest(HashType.SHA1));
    assertEquals(sha256, digest(HashType.SHA256));
    assertEquals(sha512, digest(HashType.SHA512));

    MavenPath mainPath = MAVEN_PATH_PARSER.parsePath("com/acme/app/1.0/app-1.0.jar");
    List<RepositoryDataMigrationWriter.GeneratedMavenChecksum> checksums =
        RepositoryDataMigrationWriter.generatedMavenChecksums(mainPath, md5, sha1, sha256, sha512);

    assertEquals(4, checksums.size());
    assertChecksum(checksums.get(0), "com/acme/app/1.0/app-1.0.jar.md5", md5);
    assertChecksum(checksums.get(1), "com/acme/app/1.0/app-1.0.jar.sha1", sha1);
    assertChecksum(checksums.get(2), "com/acme/app/1.0/app-1.0.jar.sha256", sha256);
    assertChecksum(checksums.get(3), "com/acme/app/1.0/app-1.0.jar.sha512", sha512);
  }

  @Test
  void reusableBlobAttributesAlreadyContainingSha512DoNotNeedUpdate() {
    RepositoryDataMigrationWriter.Digests digests = new RepositoryDataMigrationWriter.Digests(
        "md5", "sha1", "sha256", "sha512", 123L);

    assertNull(RepositoryDataMigrationWriter.mergeReusableBlobAttributes(
        Map.of("sha512", "sha512", "sourceAssetId", "#12:1"),
        digests));
  }

  @Test
  void reusableBlobAttributesOnlyBackfillMissingSha512() {
    RepositoryDataMigrationWriter.Digests digests = new RepositoryDataMigrationWriter.Digests(
        "md5", "sha1", "sha256", "sha512", 123L);

    Map<String, Object> attributes = RepositoryDataMigrationWriter.mergeReusableBlobAttributes(
        Map.of("sourceAssetId", "#12:1"),
        digests);

    assertEquals("sha512", attributes.get("sha512"));
    assertEquals("#12:1", attributes.get("sourceAssetId"));
    assertFalse(attributes.containsKey("sourceBlobRef"));
    assertFalse(attributes.containsKey("sourceMetadata"));
  }

  @Test
  void dockerManifestMigrationTargetParsesPlainDockerV2Path() {
    var target = RepositoryDataMigrationWriter
        .dockerManifestMigrationTarget("v2/team/app/manifests/release-2026")
        .orElseThrow();

    assertEquals("team/app", target.imageName());
    assertEquals("release-2026", target.reference());
  }

  @Test
  void dockerManifestMigrationTargetParsesSourceAssetPathWithoutV2Prefix() {
    var target = RepositoryDataMigrationWriter
        .dockerManifestMigrationTarget("library/alpine/manifests/sha256:"
            + "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa")
        .orElseThrow();

    assertEquals("library/alpine", target.imageName());
    assertEquals("sha256:aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa", target.reference());
  }

  @Test
  void dockerManifestMigrationTargetDecodesPathSegments() {
    var target = RepositoryDataMigrationWriter
        .dockerManifestMigrationTarget("/v2/team%2Fencoded/manifests/v1")
        .orElseThrow();

    assertEquals("team/encoded", target.imageName());
    assertEquals("v1", target.reference());
  }

  @Test
  void dockerMigrationTargetsValidateDecodedIdentitiesWithoutDecodingTwice() {
    String digest = "sha256:" + "a".repeat(64);
    var blob = RepositoryDataMigrationWriter
        .dockerBlobMigrationTarget("v2/team%2fencoded/blobs/" + digest.replace(":", "%3A"))
        .orElseThrow();

    assertEquals("team/encoded", blob.imageName());
    assertEquals(digest, blob.digest().value());
    for (String image : List.of("team%252Fencoded", "team%2F..%2Fapp", "team%2F%2Fapp")) {
      assertThrows(DockerProtocolException.class, () -> RepositoryDataMigrationWriter
          .dockerManifestMigrationTarget("v2/" + image + "/manifests/v1"), image);
      assertThrows(DockerProtocolException.class, () -> RepositoryDataMigrationWriter
          .dockerBlobMigrationTarget("v2/" + image + "/blobs/" + digest), image);
    }
    assertThrows(DockerProtocolException.class, () -> RepositoryDataMigrationWriter
        .dockerManifestMigrationTarget("v2/team%2Fapp/manifests/v1%2Fchild"));
    for (String image : List.of("team%2", "team%FFapp")) {
      assertThrows(IllegalArgumentException.class, () -> RepositoryDataMigrationWriter
          .dockerManifestMigrationTarget("v2/" + image + "/manifests/v1"), image);
    }
  }

  @Test
  void dockerManifestMigrationTargetIgnoresTagsAndBlobPaths() {
    assertTrue(RepositoryDataMigrationWriter
        .dockerManifestMigrationTarget("v2/team/app/tags/list")
        .isEmpty());
    assertTrue(RepositoryDataMigrationWriter
        .dockerManifestMigrationTarget("v2/team/app/blobs/sha256:"
            + "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb")
        .isEmpty());
  }

  @Test
  void dockerBlobMigrationTargetParsesBlobDigest() {
    var target = RepositoryDataMigrationWriter
        .dockerBlobMigrationTarget("v2/team/app/blobs/sha256:"
            + "cccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccc")
        .orElseThrow();

    assertEquals("team/app", target.imageName());
    assertEquals("sha256:cccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccc",
        target.digest().value());
  }

  @Test
  void dockerBlobMigrationTargetAcceptsRepositoryScopedBlobPathWithoutImageName() {
    var target = RepositoryDataMigrationWriter
        .dockerBlobMigrationTarget("v2/blobs/sha256:"
            + "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd")
        .orElseThrow();

    assertNull(target.imageName());
    assertEquals("sha256:dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd",
        target.digest().value());
  }

  @Test
  void dockerBlobMigrationTargetTreatsNexusDashPlaceholderAsRepositoryScopedBlob() {
    var target = RepositoryDataMigrationWriter
        .dockerBlobMigrationTarget("v2/-/blobs/sha256:"
            + "cccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccc")
        .orElseThrow();

    assertNull(target.imageName());
    assertEquals("sha256:cccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccc",
        target.digest().value());
  }

  @Test
  void writeIndexesMigratedDockerManifestAsReadableRegistryMetadata() throws Exception {
    byte[] manifest = dockerManifestBytes(
        "sha256:eeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeee");
    String manifestDigest = "sha256:" + sha256(manifest);
    RepositoryDao repositoryDao = mock(RepositoryDao.class);
    ComponentDao componentDao = mock(ComponentDao.class);
    RecordingAssetDao assetDao = new RecordingAssetDao();
    BrowseNodeDao browseNodeDao = mock(BrowseNodeDao.class);
    DockerRegistryDao dockerRegistryDao = mock(DockerRegistryDao.class);
    when(repositoryDao.findById(10L)).thenReturn(Optional.of(dockerRepository()));
    when(dockerRegistryDao.upsertManifest(any())).thenAnswer(invocation -> {
      DockerManifestRecord record = invocation.getArgument(0);
      return new DockerManifestRecord(
          500L,
          record.repositoryId(),
          record.imageName(),
          record.imageNameHash(),
          record.digestAlgorithm(),
          record.digest(),
          record.digestHash(),
          record.mediaType(),
          record.artifactType(),
          record.subjectDigest(),
          record.subjectDigestHash(),
          record.assetId(),
          record.size(),
          record.pushedBy(),
          record.pushedByIp(),
          record.deletedAt(),
          record.attributes(),
          record.createdAt(),
          record.updatedAt());
    });
    RepositoryDataMigrationWriter writer = new RepositoryDataMigrationWriter(
        repositoryDao,
        componentDao,
        assetDao,
        browseNodeDao,
        new FixedBlobStorageRegistry(new MemoryBlobStorage()),
        mock(RepositoryIndexRebuildDao.class),
        dockerRegistryDao,
        new DockerManifestParser(new ObjectMapper()),
        null,
        new TransientTransactionRetry(new RecordingTransactionManager(), 1, 0));

    RepositoryDataMigrationWriter.WriteResult result = writer.write(
        10L,
        dockerManifestSource("v2/team/app/manifests/latest", manifest.length),
        new ByteArrayInputStream(manifest),
        DockerConstants.MEDIA_TYPE_OCI_MANIFEST,
        true);

    assertEquals(200L, result.assetId());
    ArgumentCaptor<DockerManifestRecord> manifestCaptor = ArgumentCaptor.forClass(DockerManifestRecord.class);
    verify(dockerRegistryDao).upsertManifest(manifestCaptor.capture());
    DockerManifestRecord indexedManifest = manifestCaptor.getValue();
    assertEquals(10L, indexedManifest.repositoryId());
    assertEquals("team/app", indexedManifest.imageName());
    assertEquals(manifestDigest, indexedManifest.digest());
    assertEquals(200L, indexedManifest.assetId());
    assertEquals(DockerConstants.MEDIA_TYPE_OCI_MANIFEST, indexedManifest.mediaType());

    @SuppressWarnings("unchecked")
    ArgumentCaptor<List<DockerManifestReferenceRecord>> referencesCaptor = ArgumentCaptor.forClass(List.class);
    verify(dockerRegistryDao).replaceManifestReferences(anyLong(), referencesCaptor.capture());
    assertEquals(2, referencesCaptor.getValue().size());
    assertTrue(referencesCaptor.getValue().stream()
        .anyMatch(reference -> "CONFIG".equals(reference.referenceKind())));
    assertTrue(referencesCaptor.getValue().stream()
        .anyMatch(reference -> "LAYER".equals(reference.referenceKind())));

    ArgumentCaptor<DockerTagRecord> tagCaptor = ArgumentCaptor.forClass(DockerTagRecord.class);
    verify(dockerRegistryDao).upsertTag(tagCaptor.capture());
    assertEquals("latest", tagCaptor.getValue().tag());
    assertEquals(manifestDigest, tagCaptor.getValue().manifestDigest());
  }

  @Test
  void writeAcceptsNexusRepositoryScopedDockerBlobAsset() {
    byte[] blob = "docker blob".getBytes(StandardCharsets.UTF_8);
    RepositoryDataMigrationWriter writer = new RepositoryDataMigrationWriter(
        mockRepositoryDao(),
        mock(ComponentDao.class),
        new RecordingAssetDao(),
        mock(BrowseNodeDao.class),
        new FixedBlobStorageRegistry(new MemoryBlobStorage()),
        mock(RepositoryIndexRebuildDao.class),
        mock(DockerRegistryDao.class),
        new DockerManifestParser(new ObjectMapper()),
        null,
        new TransientTransactionRetry(new RecordingTransactionManager(), 1, 0));

    RepositoryDataMigrationWriter.WriteResult result = writer.write(
        10L,
        dockerBlobSource("v2/-/blobs/sha256:" + sha256Unchecked(blob), blob.length),
        new ByteArrayInputStream(blob),
        "application/octet-stream",
        true);

    assertEquals(200L, result.assetId());
  }

  @Test
  @SuppressWarnings("unchecked")
  void writeMigratedCargoCrateBuildsSparseIndexComponentMetadata() throws Exception {
    byte[] crate = cargoCrate("cargo_demo", "0.1.0", """
        [package]
        name = "cargo_demo"
        version = "0.1.0"
        description = "Migrated Cargo package"
        repository = "https://example.test/cargo_demo"

        [dependencies]
        serde = { version = "1", features = ["derive"] }
        """);
    RepositoryDao repositoryDao = mock(RepositoryDao.class);
    ComponentDao componentDao = mock(ComponentDao.class);
    when(repositoryDao.findById(11L)).thenReturn(Optional.of(cargoRepository()));
    when(componentDao.upsertReturningId(any())).thenReturn(501L);
    RepositoryDataMigrationWriter writer = new RepositoryDataMigrationWriter(
        repositoryDao,
        componentDao,
        new RecordingAssetDao(),
        mock(BrowseNodeDao.class),
        new FixedBlobStorageRegistry(new MemoryBlobStorage()),
        mock(RepositoryIndexRebuildDao.class),
        mock(DockerRegistryDao.class),
        new DockerManifestParser(new ObjectMapper()),
        null,
        new TransientTransactionRetry(new RecordingTransactionManager(), 1, 0));

    RepositoryDataMigrationWriter.WriteResult result = writer.write(
        11L,
        cargoSource("crates/cargo_demo/0.1.0/cargo_demo-0.1.0.crate", crate.length),
        new ByteArrayInputStream(crate),
        "application/x-tar",
        true);

    assertEquals(501L, result.componentId());
    ArgumentCaptor<ComponentRecord> componentCaptor = ArgumentCaptor.forClass(ComponentRecord.class);
    verify(componentDao).upsertReturningId(componentCaptor.capture());
    ComponentRecord component = componentCaptor.getValue();
    assertEquals(RepositoryFormat.CARGO, component.format());
    assertEquals("cargo_demo", component.name());
    assertEquals("0.1.0", component.version());
    assertEquals("crate", component.kind());
    assertEquals("crates/cargo_demo/0.1.0/cargo_demo-0.1.0.crate", component.attributes().get("cratePath"));
    Map<String, Object> indexEntry = (Map<String, Object>) component.attributes().get("indexEntry");
    assertEquals("cargo_demo", indexEntry.get("name"));
    assertEquals("0.1.0", indexEntry.get("vers"));
    assertEquals(false, indexEntry.get("yanked"));
    assertEquals(64, String.valueOf(indexEntry.get("cksum")).length());
    List<Map<String, Object>> deps = (List<Map<String, Object>>) indexEntry.get("deps");
    assertEquals("serde", deps.get(0).get("name"));
    assertEquals("1", deps.get(0).get("req"));
    assertEquals(List.of("derive"), deps.get(0).get("features"));
  }

  @Test
  void delegatesCondaMigrationAndFailsClosedWhenProtocolWriterIsUnavailable() {
    RepositoryDao repositories = mock(RepositoryDao.class);
    BlobStorageRegistry storages = mock(BlobStorageRegistry.class);
    BlobStorage storage = mock(BlobStorage.class);
    RepositoryRecord repository = condaRepository();
    RepositoryDataMigrationAssetRecord source = condaSource(
        "main/noarch/demo-1.0-0.conda", SAMPLE.length);
    when(repositories.findById(repository.id())).thenReturn(Optional.of(repository));
    when(storages.forBlobStoreId(repository.blobStoreId())).thenReturn(storage);
    RepositoryDataMigrationWriter writer = new RepositoryDataMigrationWriter(
        repositories,
        mock(ComponentDao.class),
        new RecordingAssetDao(),
        mock(BrowseNodeDao.class),
        storages,
        mock(RepositoryIndexRebuildDao.class),
        mock(DockerRegistryDao.class),
        new DockerManifestParser(new ObjectMapper()),
        null,
        new TransientTransactionRetry(new RecordingTransactionManager(), 1, 0));

    assertThrows(IllegalStateException.class, () -> writer.write(
        repository.id(), source, new ByteArrayInputStream(SAMPLE),
        "application/vnd.conda.package.v2", true));

    CondaRepositoryDataMigrationWriter conda = mock(CondaRepositoryDataMigrationWriter.class);
    when(conda.write(
        org.mockito.ArgumentMatchers.eq(repository),
        org.mockito.ArgumentMatchers.eq(source),
        any(InputStream.class),
        org.mockito.ArgumentMatchers.eq("application/vnd.conda.package.v2"),
        org.mockito.ArgumentMatchers.eq(true)))
        .thenReturn(new CondaRepositoryDataMigrationWriter.MigratedAsset(101L, 102L, 103L, "obj"));
    writer.setCondaMigrationWriter(conda);
    RepositoryDataMigrationWriter.WriteResult result = writer.write(
        repository.id(), source, new ByteArrayInputStream(SAMPLE),
        "application/vnd.conda.package.v2", true);

    assertEquals(101L, result.componentId());
    assertEquals(102L, result.assetId());
    assertEquals(103L, result.assetBlobId());
    assertEquals("obj", result.assetBlobObjectKey());
    verify(conda).write(
        org.mockito.ArgumentMatchers.eq(repository),
        org.mockito.ArgumentMatchers.eq(source),
        any(InputStream.class),
        org.mockito.ArgumentMatchers.eq("application/vnd.conda.package.v2"),
        org.mockito.ArgumentMatchers.eq(true));
  }

  @Test
  void delegatesConanMigrationAndFailsClosedWhenProtocolWriterIsUnavailable() {
    RepositoryDao repositories = mock(RepositoryDao.class);
    BlobStorageRegistry storages = mock(BlobStorageRegistry.class);
    BlobStorage storage = mock(BlobStorage.class);
    RepositoryRecord repository = conanRepository();
    RepositoryDataMigrationAssetRecord source = conanSource(
        "conans/demo/1.0/_/_/revisions/rrev/files/conan_export.tgz", SAMPLE.length);
    when(repositories.findById(repository.id())).thenReturn(Optional.of(repository));
    when(storages.forBlobStoreId(repository.blobStoreId())).thenReturn(storage);
    RepositoryDataMigrationWriter writer = new RepositoryDataMigrationWriter(
        repositories,
        mock(ComponentDao.class),
        new RecordingAssetDao(),
        mock(BrowseNodeDao.class),
        storages,
        mock(RepositoryIndexRebuildDao.class),
        mock(DockerRegistryDao.class),
        new DockerManifestParser(new ObjectMapper()),
        null,
        new TransientTransactionRetry(new RecordingTransactionManager(), 1, 0));

    assertThrows(IllegalStateException.class, () -> writer.write(
        repository.id(), source, new ByteArrayInputStream(SAMPLE),
        "application/gzip", true));

    ConanRepositoryDataMigrationWriter conan = mock(ConanRepositoryDataMigrationWriter.class);
    when(conan.write(
        org.mockito.ArgumentMatchers.eq(repository),
        org.mockito.ArgumentMatchers.eq(source),
        any(InputStream.class),
        org.mockito.ArgumentMatchers.eq("application/gzip"),
        org.mockito.ArgumentMatchers.eq(true)))
        .thenReturn(new ConanRepositoryDataMigrationWriter.MigratedAsset(
            101L, 102L, 103L, "obj", "a".repeat(40), SAMPLE.length, true));
    writer.setConanMigrationWriter(conan);

    RepositoryDataMigrationWriter.WriteResult result = writer.write(
        repository.id(), source, new ByteArrayInputStream(SAMPLE), "application/gzip", true);

    assertEquals(101L, result.componentId());
    assertEquals(102L, result.assetId());
    assertEquals(103L, result.assetBlobId());
    assertEquals("obj", result.assetBlobObjectKey());
  }

  @Test
  void classifiesConanPackageArchivesWithoutTreatingRecipeArchivesAsBinaryPackages()
      throws Exception {
    Method assetKind = RepositoryDataMigrationWriter.class.getDeclaredMethod(
        "assetKind", RepositoryFormat.class, RepositoryDataMigrationAssetRecord.class);
    assetKind.setAccessible(true);

    for (String archive : List.of(
        "conan_package.tgz", "conan_package.txz", "conan_package.tzst")) {
      assertEquals("conan-package", assetKind.invoke(
          null, RepositoryFormat.CONAN, conanSource(archive, SAMPLE.length)));
    }
    assertEquals("conan-revision-file", assetKind.invoke(
        null, RepositoryFormat.CONAN, conanSource("conan_export.tgz", SAMPLE.length)));
  }

  @Test
  void migratesCommitPinnedHuggingFaceFilesWithVerifiedIdentityAndLogicalBrowsePath() {
    byte[] model = "model-weights".getBytes(StandardCharsets.UTF_8);
    String commit = "0123456789abcdef0123456789abcdef01234567";
    String path = "org/model/resolve/" + commit + "/weights/model.safetensors";
    RepositoryDao repositories = mock(RepositoryDao.class);
    ComponentDao components = mock(ComponentDao.class);
    RecordingAssetDao assets = new RecordingAssetDao();
    BrowseNodeDao browse = mock(BrowseNodeDao.class);
    HuggingFaceRegistryDao registry = mock(HuggingFaceRegistryDao.class);
    when(repositories.findById(14L)).thenReturn(Optional.of(huggingFaceRepository()));
    when(components.upsertReturningId(any())).thenReturn(501L);
    when(registry.upsertRevision(any())).thenAnswer(invocation -> {
      HuggingFaceRegistryDao.ModelRevision value = invocation.getArgument(0);
      return new HuggingFaceRegistryDao.ModelRevision(
          601L, value.repositoryId(), value.repoId(), value.commitHash(), value.componentId(),
          value.rawMetadataAssetId(), value.author(), value.committedAt(), value.privateModel(),
          value.gated(), value.libraryName(), value.pipelineTag(), value.license(),
          value.observedAt(), value.updatedAt());
    });
    when(registry.upsertFileMetadata(any())).thenAnswer(invocation -> invocation.getArgument(0));
    RepositoryDataMigrationWriter writer = migrationWriter(
        repositories, components, assets, browse);
    writer.setHuggingFaceRegistry(registry);

    RepositoryDataMigrationWriter.WriteResult result = writer.write(
        14L,
        huggingFaceSource(path, "org", "model", commit, model.length,
            Map.of("checksums", List.of(Map.of("SHA-256", sha256Unchecked(model))))),
        new ByteArrayInputStream(model),
        "application/octet-stream",
        true);

    assertEquals(501L, result.componentId());
    assertEquals(200L, result.assetId());
    assertEquals("huggingface-model-file", assets.asset.kind());
    assertEquals("model-file", assets.asset.attributes().get("huggingfaceRole"));
    assertEquals("weights/model.safetensors", assets.asset.attributes().get("filePath"));
    assertEquals((long) model.length, assets.asset.attributes().get("expectedSize"));
    verify(browse).upsertPathAncestors(
        14L, "org/model/" + commit + "/weights/model.safetensors", 200L, 501L);

    ArgumentCaptor<ComponentRecord> component = ArgumentCaptor.forClass(ComponentRecord.class);
    verify(components).upsertReturningId(component.capture());
    assertEquals("model-revision", component.getValue().kind());
    assertEquals("org/model", component.getValue().attributes().get("repoId"));
    assertEquals(commit, component.getValue().attributes().get("commit"));

    ArgumentCaptor<HuggingFaceRegistryDao.ModelFile> file =
        ArgumentCaptor.forClass(HuggingFaceRegistryDao.ModelFile.class);
    verify(registry).upsertFileMetadata(file.capture());
    assertEquals(HuggingFaceRegistryDao.FILE_READY, file.getValue().state());
    assertEquals(200L, file.getValue().assetId());
    assertEquals(sha256Unchecked(model), file.getValue().internalSha256());
  }

  @Test
  void rejectsAmbiguousOrUnverifiableHuggingFaceMigrationRecords() {
    byte[] model = "model-weights".getBytes(StandardCharsets.UTF_8);
    String commit = "0123456789abcdef0123456789abcdef01234567";
    String canonical = "org/model/resolve/" + commit + "/model.bin";
    RepositoryDao repositories = mock(RepositoryDao.class);
    when(repositories.findById(14L)).thenReturn(Optional.of(huggingFaceRepository()));
    ComponentDao components = mock(ComponentDao.class);
    when(components.upsertReturningId(any())).thenReturn(501L);
    RepositoryDataMigrationWriter writer = migrationWriter(
        repositories, components, new RecordingAssetDao(), mock(BrowseNodeDao.class));
    writer.setHuggingFaceRegistry(mock(HuggingFaceRegistryDao.class));

    assertThrows(IllegalStateException.class, () -> writer.write(
        14L,
        huggingFaceSource("org/model/resolve/main/model.bin", "org", "model", commit,
            model.length, Map.of("sha256", sha256Unchecked(model))),
        new ByteArrayInputStream(model), null, true));
    assertThrows(IllegalStateException.class, () -> writer.write(
        14L,
        huggingFaceSource(canonical.replace(commit, commit.toUpperCase()), "org", "model", commit,
            model.length, Map.of("sha256", sha256Unchecked(model))),
        new ByteArrayInputStream(model), null, true));
    assertThrows(IllegalStateException.class, () -> writer.write(
        14L,
        huggingFaceSource(canonical, "org", "model", "f".repeat(40),
            model.length, Map.of("sha256", sha256Unchecked(model))),
        new ByteArrayInputStream(model), null, true));
    assertThrows(IllegalStateException.class, () -> writer.write(
        14L,
        huggingFaceSource(canonical, "wrong", "identity", commit,
            model.length, Map.of("sha256", sha256Unchecked(model))),
        new ByteArrayInputStream(model), null, true));
    assertThrows(IllegalStateException.class, () -> writer.write(
        14L,
        huggingFaceSource(canonical, "org", "model", commit, model.length, Map.of()),
        new ByteArrayInputStream(model), null, true));
    assertThrows(IllegalStateException.class, () -> writer.write(
        14L,
        huggingFaceSource(canonical, "org", "model", commit, model.length,
            Map.of("sha-256", "a".repeat(64))),
        new ByteArrayInputStream(model), null, true));
  }

  @Test
  void failsClosedWhenHuggingFaceRegistryProjectionIsUnavailable() {
    byte[] model = "model-weights".getBytes(StandardCharsets.UTF_8);
    String commit = "0123456789abcdef0123456789abcdef01234567";
    String path = "model/resolve/" + commit + "/config.json";
    RepositoryDao repositories = mock(RepositoryDao.class);
    when(repositories.findById(14L)).thenReturn(Optional.of(huggingFaceRepository()));
    ComponentDao components = mock(ComponentDao.class);
    when(components.upsertReturningId(any())).thenReturn(501L);
    RepositoryDataMigrationWriter writer = migrationWriter(
        repositories, components, new RecordingAssetDao(), mock(BrowseNodeDao.class));

    assertThrows(IllegalStateException.class, () -> writer.write(
        14L,
        huggingFaceSource(path, null, "model", commit, model.length,
            Map.of("sha256", sha256Unchecked(model))),
        new ByteArrayInputStream(model), "application/json", true));
  }

  private static void assertChecksum(
      RepositoryDataMigrationWriter.GeneratedMavenChecksum checksum,
      String expectedPath,
      String expectedHex) {
    assertEquals(expectedPath, checksum.path().path());
    assertArrayEquals(expectedHex.getBytes(StandardCharsets.UTF_8), checksum.payload());
    assertEquals(expectedHex, new String(checksum.payload(), StandardCharsets.UTF_8));
  }

  private static String digest(HashType hashType) {
    try {
      MessageDigest digest = MessageDigest.getInstance(hashType.javaAlgorithm());
      return HexFormat.of().formatHex(digest.digest(SAMPLE));
    } catch (NoSuchAlgorithmException e) {
      throw new AssertionError("Missing digest algorithm " + hashType.javaAlgorithm(), e);
    }
  }

  private static RepositoryRecord dockerRepository() {
    return new RepositoryRecord(
        10L,
        "docker-hosted",
        RepositoryFormat.DOCKER,
        RepositoryType.HOSTED,
        "docker-hosted",
        true,
        1L,
        null,
        null,
        null,
        null,
        "ALLOW",
        true,
        Map.of());
  }

  private static RepositoryRecord cargoRepository() {
    return new RepositoryRecord(
        11L,
        "cargo-hosted",
        RepositoryFormat.CARGO,
        RepositoryType.HOSTED,
        "cargo-hosted",
        true,
        1L,
        null,
        null,
        null,
        null,
        "ALLOW",
        true,
        Map.of());
  }

  private static RepositoryRecord huggingFaceRepository() {
    return new RepositoryRecord(
        14L,
        "huggingface-proxy",
        RepositoryFormat.HUGGINGFACE,
        RepositoryType.PROXY,
        "huggingface-proxy",
        true,
        1L,
        null,
        "https://huggingface.co",
        null,
        null,
        "ALLOW",
        true,
        Map.of());
  }

  private static RepositoryRecord rRepository() {
    return new RepositoryRecord(
        15L, "r-hosted", RepositoryFormat.R, RepositoryType.HOSTED,
        "r-hosted", true, 1L, null, null, null, null, "ALLOW_ONCE", true, Map.of());
  }

  private static RepositoryDataMigrationWriter migrationWriter(
      RepositoryDao repositories,
      ComponentDao components,
      AssetDao assets,
      BrowseNodeDao browse) {
    return new RepositoryDataMigrationWriter(
        repositories,
        components,
        assets,
        browse,
        new FixedBlobStorageRegistry(new MemoryBlobStorage()),
        mock(RepositoryIndexRebuildDao.class),
        mock(DockerRegistryDao.class),
        new DockerManifestParser(new ObjectMapper()),
        null,
        new TransientTransactionRetry(new RecordingTransactionManager(), 1, 0));
  }

  private static RepositoryDao mockRepositoryDao() {
    RepositoryDao repositoryDao = mock(RepositoryDao.class);
    when(repositoryDao.findById(10L)).thenReturn(Optional.of(dockerRepository()));
    return repositoryDao;
  }

  private static RepositoryDataMigrationAssetRecord dockerManifestSource(String path, int size) {
    return dockerSource(path, "MANIFEST", DockerConstants.MEDIA_TYPE_OCI_MANIFEST, size);
  }

  private static RepositoryDataMigrationAssetRecord dockerBlobSource(String path, int size) {
    return dockerSource(path, "BLOB", "application/octet-stream", size);
  }

  private static RepositoryDataMigrationAssetRecord cargoSource(String path, int size) {
    Instant now = Instant.now();
    return new RepositoryDataMigrationAssetRecord(
        1L,
        2L,
        "cargo-asset-1",
        "cargo-component-1",
        path,
        PersistenceHashes.pathHash(path),
        RepositoryFormat.CARGO,
        null,
        "cargo_demo",
        "0.1.0",
        "crate",
        "application/x-tar",
        (long) size,
        "source-blob-ref",
        now.minusSeconds(60),
        null,
        now.minusSeconds(120),
        now.minusSeconds(60),
        "nexus-admin",
        "127.0.0.1",
        null,
        0,
        null,
        null,
        null,
        null,
        null,
        null,
        Map.of(),
        now.minusSeconds(180));
  }

  private static RepositoryDataMigrationAssetRecord huggingFaceSource(
      String path,
      String namespace,
      String name,
      String version,
      int size,
      Map<String, Object> metadata) {
    Instant now = Instant.parse("2026-08-17T00:00:00Z");
    return new RepositoryDataMigrationAssetRecord(
        1L,
        2L,
        "hf-source-asset",
        "hf-source-component",
        path,
        PersistenceHashes.pathHash(path),
        RepositoryFormat.HUGGINGFACE,
        namespace,
        name,
        version,
        "huggingface-model-file",
        "application/octet-stream",
        (long) size,
        "source-blob-ref",
        now.minusSeconds(60),
        null,
        now.minusSeconds(120),
        now.minusSeconds(60),
        "nexus-admin",
        "127.0.0.1",
        null,
        0,
        null,
        null,
        null,
        null,
        null,
        null,
        metadata,
        now.minusSeconds(180));
  }

  private static RepositoryDataMigrationAssetRecord condaSource(String path, int size) {
    return new RepositoryDataMigrationAssetRecord(
        1L, 2L, "source", "component", path, PersistenceHashes.pathHash(path),
        RepositoryFormat.CONDA, "main/noarch", "demo", "1.0", "conda-package",
        "application/vnd.conda.package.v2", (long) size, null,
        Instant.EPOCH, Instant.EPOCH, Instant.EPOCH, Instant.EPOCH,
        "nexus", "127.0.0.1", "PENDING", 0, null, null,
        null, null, null, null, Map.of("sha256", "a".repeat(64)), Instant.EPOCH);
  }

  private static RepositoryDataMigrationAssetRecord rSource(String path, int size) {
    return new RepositoryDataMigrationAssetRecord(
        1L, 2L, "source", "component", path, PersistenceHashes.pathHash(path),
        RepositoryFormat.R, "src/contrib", "demo", "1.0.0", "r-source-package",
        "application/x-gzip", (long) size, null,
        Instant.EPOCH, Instant.EPOCH, Instant.EPOCH, Instant.EPOCH,
        "nexus", "127.0.0.1", "PENDING", 0, null, null,
        null, null, null, null, Map.of(), Instant.EPOCH);
  }

  private static RepositoryDataMigrationAssetRecord conanSource(String path, int size) {
    return new RepositoryDataMigrationAssetRecord(
        1L, 2L, "source", "component", path, PersistenceHashes.pathHash(path),
        RepositoryFormat.CONAN, null, "demo", "1.0", "conan-revision-file",
        "application/gzip", (long) size, null,
        Instant.EPOCH, Instant.EPOCH, Instant.EPOCH, Instant.EPOCH,
        "nexus", "127.0.0.1", "PENDING", 0, null, null,
        null, null, null, null, Map.of("sha1", "a".repeat(40)), Instant.EPOCH);
  }

  private static RepositoryRecord condaRepository() {
    return new RepositoryRecord(
        12L, "conda-hosted", RepositoryFormat.CONDA, RepositoryType.HOSTED,
        "conda-hosted", true, 1L, null, null, null, null, "ALLOW_ONCE", true, Map.of());
  }

  private static RepositoryRecord conanRepository() {
    return new RepositoryRecord(
        13L, "conan-hosted", RepositoryFormat.CONAN, RepositoryType.HOSTED,
        "conan-hosted", true, 1L, null, null, null, null, "ALLOW_ONCE", true, Map.of());
  }

  private static RepositoryDataMigrationAssetRecord dockerSource(
      String path,
      String assetKind,
      String contentType,
      int size) {
    Instant now = Instant.now();
    return new RepositoryDataMigrationAssetRecord(
        1L,
        2L,
        "#12:34",
        null,
        path,
        PersistenceHashes.pathHash(path),
        RepositoryFormat.DOCKER,
        null,
        "team/app",
        null,
        assetKind,
        contentType,
        (long) size,
        "source-blob-ref",
        now.minusSeconds(60),
        null,
        now.minusSeconds(120),
        now.minusSeconds(60),
        "nexus-admin",
        "127.0.0.1",
        null,
        0,
        null,
        null,
        null,
        null,
        null,
        null,
        Map.of(),
        now.minusSeconds(180));
  }

  private static byte[] dockerManifestBytes(String layerDigest) {
    return ("{"
        + "\"schemaVersion\":2,"
        + "\"mediaType\":\"" + DockerConstants.MEDIA_TYPE_OCI_MANIFEST + "\","
        + "\"config\":{\"mediaType\":\"application/vnd.oci.empty.v1+json\","
        + "\"digest\":\"sha256:e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855\","
        + "\"size\":0},"
        + "\"layers\":[{\"mediaType\":\"application/vnd.oci.image.layer.v1.tar\","
        + "\"digest\":\"" + layerDigest + "\","
        + "\"size\":11}]"
        + "}").getBytes(StandardCharsets.UTF_8);
  }

  private static String sha256(byte[] body) throws NoSuchAlgorithmException {
    return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(body));
  }

  private static String sha256Unchecked(byte[] body) {
    try {
      return sha256(body);
    } catch (NoSuchAlgorithmException e) {
      throw new AssertionError("Missing SHA-256", e);
    }
  }

  private static byte[] cargoCrate(String name, String version, String manifest) throws Exception {
    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    try (GzipCompressorOutputStream gzip = new GzipCompressorOutputStream(bytes);
        TarArchiveOutputStream tar = new TarArchiveOutputStream(gzip)) {
      byte[] manifestBytes = manifest.getBytes(StandardCharsets.UTF_8);
      TarArchiveEntry entry = new TarArchiveEntry(name + "-" + version + "/Cargo.toml");
      entry.setSize(manifestBytes.length);
      tar.putArchiveEntry(entry);
      tar.write(manifestBytes);
      tar.closeArchiveEntry();
      tar.finish();
    }
    return bytes.toByteArray();
  }

  private static final class RecordingAssetDao extends AssetDaoAdapter {
    private AssetBlobRecord blob;
    private AssetRecord asset;
    private int lockedReads;
    private long nextBlobId = 100L;
    private boolean loseNextInsert;
    private final java.util.List<Long> retiredBlobs = new java.util.ArrayList<>();

    private RecordingAssetDao() {
      super(null, null);
    }

    @Override
    public int markBlobDeletedIfUnreferenced(long id, String reason) {
      retiredBlobs.add(id);
      return 1;
    }

    @Override
    public Optional<AssetRecord> findAssetByIdForUpdate(long id) {
      lockedReads++;
      return Optional.ofNullable(asset);
    }

    @Override
    public Optional<AssetRecord> findAssetByPath(long repositoryId, String path) {
      return asset != null && asset.repositoryId() == repositoryId && asset.path().equals(path)
          ? Optional.of(asset)
          : Optional.empty();
    }

    @Override
    public Optional<AssetBlobRecord> findReusableBlobBySha256(long blobStoreId, String sha256, long size) {
      return blob != null && blob.blobStoreId() == blobStoreId && blob.sha256().equals(sha256)
          && blob.size() == size
          ? Optional.of(blob)
          : Optional.empty();
    }

    @Override
    public AssetBlobRecord insertBlobOrFindExisting(AssetBlobRecord record) {
      blob = record.withId(nextBlobId++);
      return blob;
    }

    @Override
    public OptionalLong tryInsertAsset(AssetRecord record) {
      asset = new AssetRecord(
          200L,
          record.repositoryId(),
          record.componentId(),
          loseNextInsert ? 900L : record.assetBlobId(),
          record.format(),
          record.path(),
          record.pathHash(),
          record.name(),
          record.kind(),
          record.contentType(),
          record.size(),
          record.lastDownloadedAt(),
          record.lastUpdatedAt(),
          record.attributes());
      return loseNextInsert ? OptionalLong.empty() : OptionalLong.of(asset.id());
    }

    @Override
    public int updateAssetBlobBindingAndMetadata(
        long assetId, Long componentId, long assetBlobId, String kind, String contentType,
        long size, Instant lastUpdatedAt, Map<String, Object> attributes) {
      assertEquals(asset.id(), assetId);
      asset = new AssetRecord(
          assetId, asset.repositoryId(), componentId, assetBlobId, asset.format(), asset.path(),
          asset.pathHash(), asset.name(), kind, contentType, size, asset.lastDownloadedAt(),
          lastUpdatedAt, attributes);
      return 1;
    }

    @Override
    public boolean hasLiveBlobForObjectKeyHash(long blobStoreId, byte[] objectKeyHash) {
      return blob != null && blob.blobStoreId() == blobStoreId;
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

  private static class MemoryBlobStorage implements BlobStorage {
    protected final Map<String, byte[]> streams = new java.util.LinkedHashMap<>();
    private int fileUploads;

    @Override
    public BlobReference put(String repository, String logicalPath, InputStream content, long size, String sha256) {
      try {
        streams.put(logicalPath, content.readAllBytes());
      } catch (java.io.IOException e) {
        throw new java.io.UncheckedIOException(e);
      }
      return new BlobReference("test", repository + "/" + logicalPath, sha256, size);
    }

    @Override
    public BlobReference putFile(String repository, String logicalPath, Path file, String sha256) {
      try {
        fileUploads++;
        return new BlobReference("test", repository + "/" + logicalPath, sha256, Files.size(file));
      } catch (java.io.IOException e) {
        throw new java.io.UncheckedIOException(e);
      }
    }

    @Override
    public Optional<InputStream> get(BlobReference reference) {
      return Optional.empty();
    }

    @Override
    public boolean exists(BlobReference reference) {
      return true;
    }

    @Override
    public Optional<BlobObjectMetadata> stat(BlobReference reference) {
      return Optional.empty();
    }

    @Override
    public void delete(BlobReference reference) {
    }
  }

  private static final class RecordingTransactionManager implements PlatformTransactionManager {
    private int commits;

    @Override
    public TransactionStatus getTransaction(TransactionDefinition definition) throws TransactionException {
      return new SimpleTransactionStatus();
    }

    @Override
    public void commit(TransactionStatus status) throws TransactionException {
      commits++;
    }

    @Override
    public void rollback(TransactionStatus status) throws TransactionException {
    }
  }
}
