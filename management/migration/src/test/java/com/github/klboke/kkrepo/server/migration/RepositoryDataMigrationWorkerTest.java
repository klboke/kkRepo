package com.github.klboke.kkrepo.server.migration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.migration.nexus.NexusRestClient;
import com.github.klboke.kkrepo.migration.nexus.NexusRestClient.RepositoryAssetMetadata;
import com.github.klboke.kkrepo.migration.nexus.NexusRestClient.RepositoryAssetPage;
import com.github.klboke.kkrepo.persistence.jdbc.api.MigrationJobDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.PersistenceHashes;
import com.github.klboke.kkrepo.persistence.jdbc.api.RepositoryDataMigrationDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.RepositoryDataMigrationDao.AssetClaim;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.MigrationJobRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.RepositoryDataMigrationAssetRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.RepositoryDataMigrationRepositoryRecord;
import com.github.klboke.kkrepo.protocol.maven.path.HashType;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.http.HttpHeaders;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;

class RepositoryDataMigrationWorkerTest {
  @Test
  void cargoDynamicConfigIsNotMigratedAsSourceBlob() {
    assertFalse(RepositoryDataMigrationWorker.shouldMigrateSourceAsset(RepositoryFormat.CARGO, "config.json"));
    assertFalse(RepositoryDataMigrationWorker.shouldMigrateSourceAsset(RepositoryFormat.CARGO, "/config.json"));
    assertTrue(RepositoryDataMigrationWorker.shouldMigrateSourceAsset(
        RepositoryFormat.CARGO,
        "crates/demo/0.1.0/download"));
    assertTrue(RepositoryDataMigrationWorker.shouldMigrateSourceAsset(
        RepositoryFormat.CARGO,
        "de/mo/demo"));
    assertTrue(RepositoryDataMigrationWorker.shouldMigrateSourceAsset(RepositoryFormat.NPM, "config.json"));
  }

  @Test
  void pubDerivedApiEndpointsAreNotMigratedAsSourceBlob() {
    assertTrue(RepositoryDataMigrationWorker.shouldMigrateSourceAsset(
        RepositoryFormat.PUB,
        "api/archives/demo_pkg-1.0.0.tar.gz"));
    assertTrue(RepositoryDataMigrationWorker.shouldMigrateSourceAsset(
        RepositoryFormat.PUB,
        "packages/demo_pkg/versions/1.0.0.tar.gz"));
    assertTrue(RepositoryDataMigrationWorker.shouldMigrateSourceAsset(
        RepositoryFormat.PUB,
        "api/packages/demo_pkg"));

    assertFalse(RepositoryDataMigrationWorker.shouldMigrateSourceAsset(
        RepositoryFormat.PUB,
        "api/packages/demo_pkg/versions/1.0.0"));
    assertFalse(RepositoryDataMigrationWorker.shouldMigrateSourceAsset(
        RepositoryFormat.PUB,
        "api/packages/versions/new"));
  }

  @Test
  void rubygemsDependencyIndexUsesDownloadedBytesInsteadOfSourceMetadataSize() {
    assertFalse(RepositoryDataMigrationWorker.shouldValidateDownloadedSize(
        claim(10L, 100L, RepositoryFormat.RUBYGEMS, "dependencies/demo.ruby")));
    assertFalse(RepositoryDataMigrationWorker.shouldValidateDownloadedSize(
        claim(10L, 100L, RepositoryFormat.RUBYGEMS, "/dependencies/demo.ruby")));

    assertTrue(RepositoryDataMigrationWorker.shouldValidateDownloadedSize(
        claim(10L, 100L, RepositoryFormat.RUBYGEMS, "gems/demo-1.0.0.gem")));
    assertTrue(RepositoryDataMigrationWorker.shouldValidateDownloadedSize(
        claim(10L, 100L, RepositoryFormat.MAVEN2, "dependencies/demo.ruby")));
  }

  @Test
  void composerRootMetadataUsesNexusGeneratedRepresentationSize() {
    assertFalse(RepositoryDataMigrationWorker.shouldValidateDownloadedSize(
        claim(10L, 100L, RepositoryFormat.COMPOSER, "packages.json")));
    assertFalse(RepositoryDataMigrationWorker.shouldValidateDownloadedSize(
        claim(10L, 100L, RepositoryFormat.COMPOSER, "/packages.json")));

    assertTrue(RepositoryDataMigrationWorker.shouldValidateDownloadedSize(
        claim(10L, 100L, RepositoryFormat.COMPOSER, "p2/psr/log.json")));
    assertTrue(RepositoryDataMigrationWorker.shouldValidateDownloadedSize(
        claim(10L, 100L, RepositoryFormat.COMPOSER, "psr/log/3.0.2/psr-log-3.0.2.zip")));
    assertTrue(RepositoryDataMigrationWorker.shouldValidateDownloadedSize(
        claim(10L, 100L, RepositoryFormat.MAVEN2, "packages.json")));
  }

  @Test
  void discoveryRetainsTheLastCommittedCursorWhenTheSourceStopsAdvancing() throws Exception {
    Fixture fixture = fixture();
    var repo = repositoryJob(RepositoryFormat.CARGO, Map.of());
    when(fixture.migrationDao.claimRepositoryForDiscovery(100L, 300)).thenReturn(Optional.of(repo));
    when(fixture.migrationJobDao.findById(100L)).thenReturn(Optional.of(new MigrationJobRecord(
        100L, null, "http://nexus", "running", Map.of(), Map.of(), null, null)));
    var page = new RepositoryAssetPage("source", null, "last", false, List.of(), List.of());
    var script = mock(NexusRestClient.RepositoryDataScriptSession.class);
    when(script.readPage(eq("source"), eq("cargo"), any(), any(), eq(100), any())).thenReturn(page);
    when(fixture.migrationDao.storeDiscoveryPage(7L, null, "last", false, false, List.of(), Map.of())).thenReturn(true);
    try (var clients = org.mockito.Mockito.mockConstruction(NexusRestClient.class,
        (client, context) -> when(client.openRepositoryDataScript()).thenReturn(script))) {
      assertTrue((Boolean) invoke(fixture.worker, "discoverOneRepository", new Class<?>[] {Long.class}, 100L));
      verify(fixture.migrationDao).markDiscoveryFailure(eq(7L), eq("last"), any());
      verify(script).close();
      verify(clients.constructed().getFirst()).close();
    } finally {
      fixture.worker.shutdown();
    }
  }

  @Test
  void discoveryPageFiltersOldAndDynamicAssetsAndPersistsCursor() {
    Fixture fixture = fixture();
    try {
      RepositoryDataMigrationRepositoryRecord repository = repositoryJob(
          RepositoryFormat.CARGO, Map.of("metadataSince", "2026-01-02T00:00:00Z"));
      RepositoryAssetPage page = new RepositoryAssetPage(
          "cargo",
          null,
          "de/mo/demo",
          true,
          List.of(
              metadata("config.json", "2026-01-03T00:00:00Z"),
              metadata("old/crate", "2026-01-01T00:00:00Z"),
              metadata("de/mo/demo", "2026-01-03T00:00:00Z")),
          List.of("source warning"));
      when(fixture.migrationDao.findTargetAssetsByPathHash(eq(9L), any())).thenReturn(Map.of());

      assertTrue((Boolean) invoke(
          fixture.worker, "processDiscoveryPage",
          new Class<?>[] {
              RepositoryDataMigrationRepositoryRecord.class,
              RepositoryAssetPage.class,
              Instant.class, String.class, boolean.class
          },
          repository, page, Instant.parse("2026-01-02T00:00:00Z"), null, false));

      @SuppressWarnings("unchecked")
      ArgumentCaptor<List<RepositoryDataMigrationAssetRecord>> records =
          ArgumentCaptor.forClass(List.class);
      verify(fixture.migrationDao).storeDiscoveryPage(eq(7L), eq(null), eq("de/mo/demo"),
          eq(true), eq(false), records.capture(), eq(Map.of()));
      assertEquals(List.of("de/mo/demo"),
          records.getValue().stream().map(RepositoryDataMigrationAssetRecord::sourcePath).toList());
    } finally {
      fixture.worker.shutdown();
    }
  }

  @Test
  void discoveryDoesNotTreatExistingNpmPackumentsAsCompleted() {
    assertOnlyPackageCanBeSkipped(RepositoryFormat.NPM, "demo", "@scope/demo", "@scope/demo/-/demo-1.0.0.tgz");
  }

  @Test
  void discoveryRefreshesYumMetadataAndChecksumsButReusesExistingRpms() {
    String xml = "org/acme/dist/maven-metadata.xml";
    assertOnlyPackageCanBeSkipped(RepositoryFormat.YUM, xml, xml + ".sha1", "packages/demo-1.0.noarch.rpm");
  }

  private static void assertOnlyPackageCanBeSkipped(
      RepositoryFormat format, String first, String second, String packagePath) {
    Fixture fixture = fixture();
    try {
      var repository = repositoryJob(format, Map.of());
      var paths = List.of(first, second, packagePath);
      var page = new RepositoryAssetPage("source", null, packagePath, true,
          paths.stream().map(path -> metadata(path, "2026-01-03T00:00:00Z")).toList(), List.of());
      var packageHash = ByteBuffer.wrap(
          PersistenceHashes.pathHash(packagePath));
      var existing = Map.of(packageHash, new RepositoryDataMigrationDao.TargetAssetRef(1L, 2L, 3L));
      when(fixture.migrationDao.findTargetAssetsByPathHash(eq(9L), any())).thenAnswer(invocation -> {
        List<byte[]> hashes = invocation.getArgument(1);
        assertEquals(List.of(packageHash), hashes.stream().map(ByteBuffer::wrap).toList());
        return existing;
      });
      invoke(fixture.worker, "processDiscoveryPage", new Class<?>[] {
          RepositoryDataMigrationRepositoryRecord.class, RepositoryAssetPage.class, Instant.class, String.class, boolean.class
      }, repository, page, null, null, false);
      @SuppressWarnings("unchecked")
      ArgumentCaptor<List<RepositoryDataMigrationAssetRecord>> records = ArgumentCaptor.forClass(List.class);
      verify(fixture.migrationDao).storeDiscoveryPage(eq(7L), eq(null), eq(packagePath),
          eq(true), eq(false), records.capture(), eq(existing));
      assertEquals(paths,
          records.getValue().stream().map(RepositoryDataMigrationAssetRecord::sourcePath).toList());
    } finally {
      fixture.worker.shutdown();
    }
  }

  @Test
  void hostedYumChecksOnlyStoredFileDigestsInOneBatchBeforeReusingMutablePaths() {
    String xml = "org/acme/dist/maven-metadata.xml";
    String index = "repodata/primary.xml.gz";
    String digest = "a".repeat(64);
    var checksums = Map.<String, Object>of("checksum", Map.of("sha256", digest));
    var page = new RepositoryAssetPage("source", null, index, true, List.of(
        yumFile(xml, 12L, "xml", checksums),
        yumFile(xml + ".md5", 32L, "md5", Map.of("checksums", Map.of("SHA-256", digest.toUpperCase()))),
        yumFile(xml + ".sha1", 40L, "sha1", Map.of("checksum", Map.of("sha1", "b".repeat(40)))),
        yumFile(xml + ".sha256", 64L, "sha256", Map.of("checksum", Map.of("sha256", "z".repeat(64)))),
        yumFile(xml + ".sha512", 128L, "sha512", Map.of("checksum",
            Map.of("sha256", digest, "sha-256", "b".repeat(64)))),
        yumFile("repodata/missing", 10L, null, checksums),
        yumFile("repodata/unknown-size", null, "blob", checksums),
        yumFile("repodata/unknown-checksum", 10L, "blob", Map.of("other", Map.of("sha256", digest))),
        yumFile(index, 500L, "index", Map.of("checksums", Map.of("sha-256", digest)))), List.of());
    var expected = Map.of(
        ByteBuffer.wrap(PersistenceHashes.pathHash(xml)), new RepositoryDataMigrationDao.ExpectedContent(digest, 12),
        ByteBuffer.wrap(PersistenceHashes.pathHash(xml + ".md5")),
        new RepositoryDataMigrationDao.ExpectedContent(digest.toUpperCase(), 32),
        ByteBuffer.wrap(PersistenceHashes.pathHash(index)), new RepositoryDataMigrationDao.ExpectedContent(digest, 500));
    var matches = Map.of(ByteBuffer.wrap(PersistenceHashes.pathHash(index)),
        new RepositoryDataMigrationDao.TargetAssetRef(null, 2L, 3L));
    for (String type : List.of("HOSTED", "PROXY")) {
      Fixture fixture = fixture();
      try {
        var repo = repositoryJob(RepositoryFormat.YUM, Map.of("sourceType", type));
        when(fixture.migrationDao.findMatchingTargetAssets(9L, expected)).thenReturn(matches);
        invoke(fixture.worker, "processDiscoveryPage", new Class<?>[] {
            RepositoryDataMigrationRepositoryRecord.class, RepositoryAssetPage.class, Instant.class, String.class, boolean.class
        }, repo, page, null, null, false);
        verify(fixture.migrationDao).findTargetAssetsByPathHash(9L, List.of());
        if ("HOSTED".equals(type)) {
          verify(fixture.migrationDao).findMatchingTargetAssets(9L, expected);
        } else {
          verify(fixture.migrationDao, never()).findMatchingTargetAssets(eq(9L), any());
        }
        verify(fixture.migrationDao).storeDiscoveryPage(eq(7L), eq(null), eq(index),
            eq(true), eq(false), any(), eq("HOSTED".equals(type) ? matches : Map.of()));
      } finally {
        fixture.worker.shutdown();
      }
    }
  }

  private static RepositoryAssetMetadata yumFile(String path, Long size, String blob, Map<String, Object> attributes) {
    return new RepositoryAssetMetadata("source", path, null, path, "yum", null, null, null, "NON_YUM",
        "application/octet-stream", size, blob, null, null, null, null, null, null, attributes,
        Map.of("sha256", "e".repeat(64)));
  }

  @Test
  void resumedPackageWorkerChecksForDrainedRepositoriesWithoutNewClaims() {
    Fixture fixture = fixture();
    try {
      var active = new RepositoryDataMigrationRepositoryRecord(8L, 100L, "source", "target", 9L,
          RepositoryFormat.MAVEN2, "migrating", null, 100, 8, 8, 8, 0, null, null, Map.of(), null, null);
      when(fixture.migrationDao.listRepositories(100L)).thenReturn(
          List.of(repositoryJob(RepositoryFormat.MAVEN2, Map.of()), active));
      fixture.worker.triggerPackages(100L);
      verify(fixture.migrationDao, timeout(5000)).refreshRepositoryProgress(8L);
      verify(fixture.migrationDao, never()).refreshRepositoryProgress(7L);
    } finally {
      fixture.worker.shutdown();
    }
  }

  @Test
  void packageConcurrencyUsesConfiguredBoundsAndFallback() {
    Fixture fixture = fixture();
    try {
      when(fixture.migrationJobDao.findById(100L)).thenReturn(Optional.of(
          new MigrationJobRecord(
              100L, null, "http://nexus", "RUNNING", Map.of("concurrency", 200),
              Map.of(), null, null)));
      assertEquals(64, invoke(
          fixture.worker, "packageConcurrency", new Class<?>[] {Long.class}, 100L));

      when(fixture.migrationJobDao.findById(101L)).thenReturn(Optional.of(
          new MigrationJobRecord(
              101L, null, "http://nexus", "RUNNING", Map.of("concurrency", "invalid"),
              Map.of(), null, null)));
      assertEquals(8, invoke(
          fixture.worker, "packageConcurrency", new Class<?>[] {Long.class}, 101L));
      assertEquals(8, invoke(
          fixture.worker, "packageConcurrency", new Class<?>[] {Long.class}, (Object) null));
    } finally {
      fixture.worker.shutdown();
    }
  }

  @Test
  void aSlowDownloadKeepsItsClaimWhileFreeSlotsRefillUsingOneClient() throws Exception {
    Fixture fixture = fixture();
    AssetClaim slow = claim(10, 100, "slow.jar");
    AssetClaim fast = claim(11, 100, "fast.jar");
    AssetClaim replacement = claim(12, 100, "replacement.jar");
    var refilled = new CountDownLatch(1);
    var renewed = new CountDownLatch(1);
    when(fixture.migrationJobDao.findById(100L)).thenReturn(Optional.of(new MigrationJobRecord(
        100L, null, "http://nexus", "RUNNING", Map.of("concurrency", 2), Map.of(), null, null)));
    when(fixture.migrationDao.claimAssetsForMigration(100L, 2, 5, 300))
        .thenReturn(List.of(slow, fast)).thenReturn(List.of());
    when(fixture.migrationDao.claimAssetsForMigration(100L, 1, 5, 300))
        .thenReturn(List.of(replacement)).thenReturn(List.of());
    org.mockito.Mockito.doAnswer(invocation -> {
      if (((java.util.Collection<?>) invocation.getArgument(0)).contains(slow)) renewed.countDown();
      return null;
    }).when(fixture.migrationDao).renewAssetClaims(any());
    when(fixture.writer.write(eq(1L), any(), any(), any(), eq(true)))
        .thenReturn(new RepositoryDataMigrationWriter.WriteResult(20L, 30L, 40L, "object"));
    try (var clients = org.mockito.Mockito.mockConstruction(NexusRestClient.class, (client, context) -> {
      when(client.getRepositoryAsset(eq("source"), any())).thenAnswer(invocation -> {
        String path = invocation.getArgument(1);
        if (path.equals("replacement.jar")) refilled.countDown();
        if (path.equals("slow.jar")) {
          assertTrue(refilled.await(5, TimeUnit.SECONDS));
          assertTrue(renewed.await(5, TimeUnit.SECONDS));
        }
        @SuppressWarnings("unchecked")
        HttpResponse<InputStream> response = mock(HttpResponse.class);
        when(response.statusCode()).thenReturn(200);
        when(response.headers()).thenReturn(HttpHeaders.of(Map.of(), (a, b) -> true));
        when(response.body()).thenReturn(new ByteArrayInputStream(new byte[] {1}));
        return response;
      });
    })) {
      fixture.worker.runPackages(100L, TimeUnit.MILLISECONDS.toNanos(20));
      assertEquals(1, clients.constructed().size());
      verify(clients.constructed().getFirst()).close();
      for (var asset : List.of(slow, fast, replacement)) {
        verify(fixture.migrationDao).markAssetMigrated(asset, 20L, 30L, 40L);
        verify(fixture.migrationDao).refreshRepositoryProgress(asset.asset().repositoryJobId());
      }
      verify(fixture.migrationDao, never()).markAssetFailed(any(), anyInt(), any());
    } finally {
      fixture.worker.shutdown();
    }
  }

  @Test
  void migrateOneMarksSuccessfulDownloadAndTargetIds() throws Exception {
    Fixture fixture = fixture();
    try {
      AssetClaim claim = claim(10L, 100L, RepositoryFormat.MAVEN2, "com/acme/app.jar");
      NexusRestClient client = mock(NexusRestClient.class);
      @SuppressWarnings("unchecked")
      HttpResponse<InputStream> response = mock(HttpResponse.class);
      when(response.statusCode()).thenReturn(200);
      when(response.headers()).thenReturn(HttpHeaders.of(
          Map.of("Content-Type", List.of("application/java-archive")), (a, b) -> true));
      when(response.body()).thenReturn(
          new ByteArrayInputStream("jar".getBytes(java.nio.charset.StandardCharsets.UTF_8)));
      when(client.getRepositoryAsset("source", "com/acme/app.jar")).thenReturn(response);
      when(fixture.writer.write(eq(1L), eq(claim.asset()), any(), eq("application/java-archive"), eq(true)))
          .thenReturn(new RepositoryDataMigrationWriter.WriteResult(20L, 30L, 40L, "object"));

      invoke(
          fixture.worker, "migrateOne",
          new Class<?>[] {AssetClaim.class, NexusRestClient.class, boolean.class},
          claim, client, true);

      verify(fixture.migrationDao).markAssetMigrated(
          claim, 20L, 30L, 40L);
      verify(fixture.migrationDao, never()).markAssetFailed(any(), anyInt(), any());
    } finally {
      fixture.worker.shutdown();
    }
  }

  @Test
  void stalePackumentRetriesSnapshotAndSourceDownloadBeforeCompleting() throws Exception {
    Fixture fixture = fixture();
    try {
      AssetClaim claim = claim(10L, 100L, RepositoryFormat.NPM, "@scope/demo");
      NexusRestClient client = mock(NexusRestClient.class);
      @SuppressWarnings("unchecked")
      HttpResponse<InputStream> response = mock(HttpResponse.class);
      when(response.statusCode()).thenReturn(200);
      when(response.headers()).thenReturn(HttpHeaders.of(Map.of(), (a, b) -> true));
      when(response.body()).thenReturn(new ByteArrayInputStream(new byte[0]),
          new ByteArrayInputStream(new byte[0]));
      when(client.getRepositoryAsset("source", "@scope/demo")).thenReturn(response);
      var first = new RepositoryDataMigrationWriter.NpmPackumentSnapshot(20L, 30L);
      var second = new RepositoryDataMigrationWriter.NpmPackumentSnapshot(20L, 31L);
      when(fixture.writer.captureNpmPackument(1L, "@scope/demo")).thenReturn(first, second);
      when(fixture.writer.write(eq(1L), eq(claim.asset()), any(), any(), eq(false), eq(first)))
          .thenThrow(new RepositoryDataMigrationWriter.StaleNpmPackumentException());
      when(fixture.writer.write(eq(1L), eq(claim.asset()), any(), any(), eq(false), eq(second)))
          .thenReturn(new RepositoryDataMigrationWriter.WriteResult(null, 20L, 32L, "object"));
      invoke(fixture.worker, "migrateOne", new Class<?>[] {AssetClaim.class, NexusRestClient.class, boolean.class},
          claim, client, true);
      var ordered = org.mockito.Mockito.inOrder(fixture.writer, client);
      for (var snapshot : List.of(first, second)) {
        ordered.verify(fixture.writer).captureNpmPackument(1L, "@scope/demo");
        ordered.verify(client).getRepositoryAsset("source", "@scope/demo");
        ordered.verify(fixture.writer).write(eq(1L), eq(claim.asset()), any(), any(), eq(false), eq(snapshot));
      }
      verify(fixture.migrationDao).markAssetMigrated(claim,
          null, 20L, 32L);
      verify(fixture.migrationDao, never()).markAssetFailed(any(), anyInt(), any());
    } finally {
      fixture.worker.shutdown();
    }
  }

  private static final String YUM_XML = "org/acme/dist/maven-metadata.xml";

  @Test
  void yumChecksumIsWrittenFromTheTargetDocumentWithoutADownload() {
    Fixture fixture = fixture();
    try {
      // Also the item of a job that an older version discovered, or that did not discover the document.
      AssetClaim claim = claim(10L, 100L, RepositoryFormat.YUM, YUM_XML + ".sha1", 40L);
      NexusRestClient client = mock(NexusRestClient.class);
      when(fixture.writer.writeYumMetadataChecksum(1L, claim.asset(),
          new RepositoryDataMigrationPaths.YumMetadataChecksum(YUM_XML, HashType.SHA1)))
          .thenThrow(new RepositoryDataMigrationWriter.StaleNpmPackumentException())
          .thenReturn(Optional.of(new RepositoryDataMigrationWriter.WriteResult(null, 30L, 40L, "object")));
      migrate(fixture, claim, client);
      verify(fixture.migrationDao).markAssetMigrated(claim, null, 30L, 40L);
      org.mockito.Mockito.verifyNoInteractions(client);
    } finally {
      fixture.worker.shutdown();
    }
  }

  @Test
  void yumChecksumFailsAfterTheTargetDocumentKeepsChanging() {
    Fixture fixture = fixture();
    try {
      AssetClaim claim = claim(10L, 100L, RepositoryFormat.YUM, YUM_XML + ".sha1", 40L);
      when(fixture.writer.writeYumMetadataChecksum(anyLong(), any(), any()))
          .thenThrow(new RepositoryDataMigrationWriter.StaleNpmPackumentException());
      migrate(fixture, claim, mock(NexusRestClient.class));
      verify(fixture.writer, org.mockito.Mockito.times(5)).writeYumMetadataChecksum(anyLong(), any(), any());
      verify(fixture.migrationDao).markAssetFailed(eq(claim), eq(5), any());
    } finally {
      fixture.worker.shutdown();
    }
  }

  @Test
  void yumChecksumKeepsItsSourceBytesWhenGenerationDoesNotCoverIt() throws Exception {
    record Case(String path, long size, String absentDocument) {}
    for (Case item : List.of(
        new Case(YUM_XML + ".SHA1", 40, null),
        new Case(YUM_XML + ".sha1", 41, null),
        // The target has no document yet, thus the write checks that it stays absent.
        new Case(YUM_XML + ".sha1", 40, YUM_XML))) {
      Fixture fixture = fixture();
      try {
        AssetClaim claim = claim(10L, 100L, RepositoryFormat.YUM, item.path(), item.size());
        NexusRestClient client = okClient(item.path());
        var before = new RepositoryDataMigrationWriter.NpmPackumentSnapshot(null, null);
        var written = new RepositoryDataMigrationWriter.WriteResult(null, 30L, 40L, "object");
        when(fixture.writer.captureNpmPackument(1L, item.path())).thenReturn(before);
        when(fixture.writer.writeYumMetadataChecksum(anyLong(), any(), any())).thenReturn(Optional.empty());
        when(fixture.writer.write(eq(1L), eq(claim.asset()), any(), any(), eq(true), eq(before)))
            .thenReturn(written);
        when(fixture.writer.write(eq(1L), eq(claim.asset()), any(), any(), eq(true), eq(before),
            eq(Set.of()), eq(YUM_XML))).thenReturn(written);
        migrate(fixture, claim, client);
        verify(client).getRepositoryAsset("source", item.path());
        if (item.absentDocument() == null) {
          verify(fixture.writer, never()).writeYumMetadataChecksum(anyLong(), any(), any());
          verify(fixture.writer).write(eq(1L), eq(claim.asset()), any(), any(), eq(true), eq(before));
        } else {
          verify(fixture.writer).write(eq(1L), eq(claim.asset()), any(), any(), eq(true), eq(before),
              eq(Set.of()), eq(YUM_XML));
        }
        verify(fixture.migrationDao).markAssetMigrated(claim, null, 30L, 40L);
      } finally {
        fixture.worker.shutdown();
      }
    }
  }

  @Test
  void yumDocumentIsWrittenAgainWithItsDiscoveredChecksumsAfterTheTargetChanged() throws Exception {
    Fixture fixture = fixture();
    try {
      AssetClaim claim = claim(10L, 100L, RepositoryFormat.YUM, YUM_XML, 12L);
      var before = new RepositoryDataMigrationWriter.NpmPackumentSnapshot(20L, 30L);
      var discovered = new java.util.HashMap<String, Long>();
      discovered.put(YUM_XML + ".sha1", 40L);
      discovered.put(YUM_XML + ".sha256", 65L);
      discovered.put(YUM_XML + ".sha512", null);
      when(fixture.migrationDao.findDiscoveredAssetSizes(eq(10L), any())).thenReturn(discovered);
      when(fixture.writer.captureNpmPackument(1L, YUM_XML)).thenReturn(before);
      when(fixture.writer.write(eq(1L), eq(claim.asset()), any(), any(), eq(false), eq(before),
          eq(Set.of(HashType.SHA1)), org.mockito.ArgumentMatchers.isNull()))
          .thenThrow(new RepositoryDataMigrationWriter.StaleNpmPackumentException())
          .thenReturn(new RepositoryDataMigrationWriter.WriteResult(null, 20L, 31L, "object"));
      NexusRestClient client = okClient(YUM_XML);
      migrate(fixture, claim, client);
      verify(client, org.mockito.Mockito.times(2)).getRepositoryAsset("source", YUM_XML);
      verify(fixture.migrationDao).markAssetMigrated(claim, null, 20L, 31L);
    } finally {
      fixture.worker.shutdown();
    }
  }

  @Test
  void aDeadlockInTheCompletionUpdateIsRetriedWithoutAnotherDownload() throws Exception {
    Fixture fixture = fixture();
    try {
      AssetClaim claim = claim(10L, 100L, RepositoryFormat.MAVEN2, "com/acme/app.jar");
      NexusRestClient client = okClient("com/acme/app.jar");
      when(fixture.writer.write(eq(1L), eq(claim.asset()), any(), any(), eq(true)))
          .thenReturn(new RepositoryDataMigrationWriter.WriteResult(20L, 30L, 40L, "object"));
      org.mockito.Mockito.doThrow(new org.springframework.dao.CannotAcquireLockException("deadlock")).doNothing()
          .when(fixture.migrationDao).markAssetMigrated(claim, 20L, 30L, 40L);
      migrate(fixture, claim, client);
      verify(fixture.migrationDao, org.mockito.Mockito.times(2)).markAssetMigrated(claim, 20L, 30L, 40L);
      verify(client).getRepositoryAsset("source", "com/acme/app.jar");
      verify(fixture.migrationDao, never()).markAssetFailed(any(), anyInt(), any());
    } finally {
      fixture.worker.shutdown();
    }
  }

  private static void migrate(Fixture fixture, AssetClaim claim, NexusRestClient client) {
    invoke(fixture.worker, "migrateOne", new Class<?>[] {AssetClaim.class, NexusRestClient.class, boolean.class},
        claim, client, true);
  }

  private static NexusRestClient okClient(String path) throws Exception {
    NexusRestClient client = mock(NexusRestClient.class);
    @SuppressWarnings("unchecked")
    HttpResponse<InputStream> response = mock(HttpResponse.class);
    when(response.statusCode()).thenReturn(200);
    when(response.headers()).thenReturn(HttpHeaders.of(Map.of(), (a, b) -> true));
    when(response.body()).thenReturn(new ByteArrayInputStream(new byte[0]));
    when(client.getRepositoryAsset("source", path)).thenReturn(response);
    return client;
  }

  @Test
  void migrateOneMarksHttpFailureAndSkipsDerivedCargoConfig() throws Exception {
    Fixture fixture = fixture();
    try {
      AssetClaim failed = claim(10L, 100L, RepositoryFormat.MAVEN2, "missing.jar");
      NexusRestClient client = mock(NexusRestClient.class);
      @SuppressWarnings("unchecked")
      HttpResponse<InputStream> response = mock(HttpResponse.class);
      InputStream body = mock(InputStream.class);
      when(response.statusCode()).thenReturn(404);
      when(response.body()).thenReturn(body);
      when(client.getRepositoryAsset("source", "missing.jar")).thenReturn(response);

      invoke(
          fixture.worker, "migrateOne",
          new Class<?>[] {AssetClaim.class, NexusRestClient.class, boolean.class},
          failed, client, true);

      verify(body).close();
      verify(fixture.migrationDao).markAssetFailed(
          eq(failed), eq(5),
          org.mockito.ArgumentMatchers.contains("HTTP 404"));

      AssetClaim skipped = claim(11L, 100L, RepositoryFormat.CARGO, "/config.json");
      invoke(
          fixture.worker, "migrateOne",
          new Class<?>[] {AssetClaim.class, NexusRestClient.class, boolean.class},
          skipped, client, true);
      verify(fixture.migrationDao).markAssetMigrated(
          skipped, null, null, null);
      verify(client, never()).getRepositoryAsset("source", "/config.json");
    } finally {
      fixture.worker.shutdown();
    }
  }

  @Test
  void metadataEngineRecognizesProfilesAndMigrationAdapters() {
    assertEquals("ORIENTDB", invokeStatic(
        "metadataEngine", new Class<?>[] {Map.class},
        Map.of("migrationPlan", Map.of("adapter", "NexusOrientDbAdapter"))));
    assertEquals("DATASTORE_H2", invokeStatic(
        "metadataEngine", new Class<?>[] {Map.class},
        Map.of("migrationPlan", Map.of("adapter", "NexusDatastoreH2Adapter"))));
    assertEquals("DATASTORE_POSTGRESQL", invokeStatic(
        "metadataEngine", new Class<?>[] {Map.class},
        Map.of("migrationPlan", Map.of("adapter", "NexusDatastorePostgresqlAdapter"))));
    assertEquals("CUSTOM", invokeStatic(
        "metadataEngine", new Class<?>[] {Map.class},
        Map.of("sourceProfile", Map.of("metadataEngine", "CUSTOM"))));
    assertEquals("UNKNOWN", invokeStatic(
        "metadataEngine", new Class<?>[] {Map.class}, Map.of()));
  }

  private static Fixture fixture() {
    MigrationJobDao migrationJobDao = mock(MigrationJobDao.class);
    RepositoryDataMigrationDao migrationDao = mock(RepositoryDataMigrationDao.class);
    RepositoryDataMigrationService migrationService = mock(RepositoryDataMigrationService.class);
    RepositoryDataMigrationWriter writer = mock(RepositoryDataMigrationWriter.class);
    PlatformTransactionManager transactions = mock(PlatformTransactionManager.class);
    when(transactions.getTransaction(any(TransactionDefinition.class)))
        .thenReturn(mock(TransactionStatus.class));
    return new Fixture(
        migrationJobDao,
        migrationDao,
        writer,
        new RepositoryDataMigrationWorker(
            new ObjectMapper(), migrationJobDao, migrationDao, migrationService, writer, transactions,
            new com.github.klboke.kkrepo.server.transaction.TransientTransactionRetry(transactions, 3, 0)));
  }

  private static RepositoryDataMigrationRepositoryRecord repositoryJob(
      RepositoryFormat format, Map<String, Object> options) {
    return new RepositoryDataMigrationRepositoryRecord(
        7L, 100L, "source", "target", 9L, format,
        RepositoryDataMigrationDao.REPOSITORY_DISCOVERING, null, 100,
        0, 0, 0, 0, null, null, options, null, null);
  }

  private static RepositoryAssetMetadata metadata(String path, String updatedAt) {
    return new RepositoryAssetMetadata(
        "source", "asset-" + path, null, path, "cargo", null,
        "demo", "1.0.0", "asset", "application/octet-stream", 1L,
        null, updatedAt, null, null, updatedAt, "admin", null, Map.of(), Map.of());
  }

  private static Object invoke(
      Object target, String methodName, Class<?>[] parameterTypes, Object... args) {
    try {
      Method method = target.getClass().getDeclaredMethod(methodName, parameterTypes);
      method.setAccessible(true);
      return method.invoke(target, args);
    } catch (InvocationTargetException e) {
      if (e.getCause() instanceof RuntimeException runtime) {
        throw runtime;
      }
      throw new IllegalStateException(e.getCause());
    } catch (ReflectiveOperationException e) {
      throw new IllegalStateException(e);
    }
  }

  private static Object invokeStatic(
      String methodName, Class<?>[] parameterTypes, Object... args) {
    try {
      Method method = RepositoryDataMigrationWorker.class.getDeclaredMethod(methodName, parameterTypes);
      method.setAccessible(true);
      return method.invoke(null, args);
    } catch (InvocationTargetException e) {
      if (e.getCause() instanceof RuntimeException runtime) {
        throw runtime;
      }
      throw new IllegalStateException(e.getCause());
    } catch (ReflectiveOperationException e) {
      throw new IllegalStateException(e);
    }
  }

  private record Fixture(
      MigrationJobDao migrationJobDao,
      RepositoryDataMigrationDao migrationDao,
      RepositoryDataMigrationWriter writer,
      RepositoryDataMigrationWorker worker) {
  }

  private static AssetClaim claim(long repositoryJobId, long migrationJobId, String path) {
    return claim(repositoryJobId, migrationJobId, RepositoryFormat.MAVEN2, path);
  }

  private static AssetClaim claim(
      long repositoryJobId,
      long migrationJobId,
      RepositoryFormat format,
      String path) {
    return claim(repositoryJobId, migrationJobId, format, path, 1L);
  }

  private static AssetClaim claim(
      long repositoryJobId, long migrationJobId, RepositoryFormat format, String path, Long size) {
    RepositoryDataMigrationAssetRecord asset = new RepositoryDataMigrationAssetRecord(
        repositoryJobId + 1000,
        repositoryJobId,
        null,
        null,
        path,
        null,
        format,
        "com.acme",
        "app",
        "1.0",
        "artifact",
        "application/octet-stream",
        size,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        RepositoryDataMigrationDao.ASSET_PENDING,
        0,
        null,
        null,
        null,
        null,
        null,
        null,
        Map.of(),
        null);
    return new AssetClaim(
        asset,
        migrationJobId,
        "source",
        "target",
        1L,
        format,
        "http://nexus.example",
        Map.of(), Instant.EPOCH);
  }
}
