package com.github.klboke.kkrepo.server.migration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.argThat;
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

  @Test
  void anEqualYumFileIsImportedAgainWhenItsChecksumIsOutdated() {
    String xml = "org/acme/maven-metadata.xml";
    var checksums = Map.<String, Object>of("checksum", Map.of("sha256", "a".repeat(64)));
    // The file that must be queued: the checksum, else its document, else a different checksum of the document.
    var pages = Map.of(xml + ".sha1", List.of(xml, xml + ".md5", xml + ".sha1"), xml, List.of(xml, xml + ".md5"),
        xml + ".md5", List.of(xml + ".md5"));
    pages.forEach((queued, paths) -> {
      Fixture fixture = fixture();
      try {
        when(fixture.writer.findOutdatedYumChecksums(eq(9L), any())).thenReturn(List.of(
            new RepositoryDataMigrationWriter.OutdatedYumChecksum(yumAsset(xml), yumAsset(xml + ".sha1"), null, null, null)));
        invoke(fixture.worker, "processDiscoveryPage", new Class<?>[] {
            RepositoryDataMigrationRepositoryRecord.class, RepositoryAssetPage.class, Instant.class, String.class, boolean.class
        }, repositoryJob(RepositoryFormat.YUM, Map.of("sourceType", "HOSTED")),
            new RepositoryAssetPage("source", null, xml, true,
                paths.stream().map(path -> yumFile(path, 1L, "blob", checksums)).toList(), List.of()), null, null, false);
        var compared = new java.util.HashMap<ByteBuffer, RepositoryDataMigrationDao.ExpectedContent>();
        paths.stream().filter(path -> !path.equals(queued)).forEach(path -> compared.put(
            ByteBuffer.wrap(PersistenceHashes.pathHash(path)),
            new RepositoryDataMigrationDao.ExpectedContent("a".repeat(64), 1)));
        if (compared.isEmpty()) verify(fixture.migrationDao, never()).findMatchingTargetAssets(eq(9L), any());
        else verify(fixture.migrationDao).findMatchingTargetAssets(9L, compared);
      } finally {
        fixture.worker.shutdown();
      }
    });
  }

  private static com.github.klboke.kkrepo.persistence.jdbc.api.model.AssetRecord yumAsset(String path) {
    return new com.github.klboke.kkrepo.persistence.jdbc.api.model.AssetRecord(1L, 9L, null, 1L, RepositoryFormat.YUM,
        path, PersistenceHashes.pathHash(path), path, "METADATA", "text/plain", 1L, null, null, Map.of());
  }

  @Test
  void yumChecksumsAreRepairedAfterTheLastImportAndBeforeTheRepositoryIsFinished() {
    String xml = "org/acme/maven-metadata.xml";
    var error = new IllegalStateException("storage is not available");
    // The failed file, or the document if the job does not contain that file.
    assertYumRepair("HOSTED", false, Map.of(xml + ".sha1", error), xml + ".sha1",
        "IllegalStateException: storage is not available");
    // A retry of the document cannot restore a checksum file that only the target has.
    assertYumRepair("HOSTED", false, Map.of(xml + ".sha512", error), xml, xml + ".sha512 is not a file of this job. "
        + "If Retry failed does not repair it, restore its content on the target or remove it. "
        + "IllegalStateException: storage is not available");
    assertYumRepair("HOSTED", false, Map.of(), null, null);
    assertYumRepair("HOSTED", true, Map.of(), null, null);
    assertYumRepair("PROXY", false, Map.of(), null, null);
  }

  private static void assertYumRepair(String type, boolean outstanding, Map<String, Exception> failures,
      String failedPath, String error) {
    String xml = "org/acme/maven-metadata.xml";
    var paths = List.of(xml + ".md5", xml, xml + ".sha1", "a/maven-metadata.xml.rpm");
    boolean examined = "HOSTED".equals(type) && !outstanding;
    Fixture fixture = fixture();
    try {
      when(fixture.migrationDao.listRepositories(100L)).thenReturn(List.of(yumJob("migrating", type)));
      if (outstanding) when(fixture.migrationDao.claimVerification(8L, 300)).thenReturn(Optional.empty());
      yumPaths(fixture, 8L, paths);
      when(fixture.writer.repairYumChecksums(eq(9L), any(), any())).thenReturn(failures);
      fixture.worker.runPackages(100L);
      var order = org.mockito.Mockito.inOrder(fixture.writer, fixture.migrationDao);
      order.verify(fixture.writer, org.mockito.Mockito.times(examined ? 1 : 0)).repairYumChecksums(eq(9L), eq(List.of(xml)), any());
      order.verify(fixture.migrationDao, org.mockito.Mockito.times(examined ? 1 : 0)).retargetYumMavenMetadata(8L, paths);
      // If a file is still open, its worker finishes the repository. This one did not see all files.
      order.verify(fixture.migrationDao, org.mockito.Mockito.times(examined ? 1 : 0)).endVerification(
          8L, CLAIMED, failedPath == null ? Map.of() : Map.of(failedPath, error), null);
      verify(fixture.migrationDao, org.mockito.Mockito.times("PROXY".equals(type) ? 1 : 0)).refreshRepositoryProgress(8L);
    } finally {
      fixture.worker.shutdown();
    }
  }

  private static RepositoryDataMigrationRepositoryRecord yumJob(String status, String type) {
    return new RepositoryDataMigrationRepositoryRecord(8L, 100L, "source", "target", 9L,
        RepositoryFormat.YUM, status, null, 100, 2, 2, 2, 0, null, null, Map.of("sourceType", type), null, null);
  }

  private static void yumPaths(Fixture fixture, long repositoryJobId, List<String> paths) {
    when(fixture.migrationDao.listYumMavenMetadataPaths(repositoryJobId)).thenReturn(paths);
  }

  @Test
  void aDeadlockWhileAFailedFileIsRecordedIsRetried() {
    Fixture fixture = fixture();
    try {
      when(fixture.migrationDao.listRepositories(100L)).thenReturn(List.of(yumJob("migrating", "HOSTED")));
      yumPaths(fixture, 8L, List.of("a/maven-metadata.xml.md5"));
      // Only the MD5 file is a file of the job.
      when(fixture.writer.repairYumChecksums(eq(9L), any(), any()))
          .thenReturn(Map.of("a/maven-metadata.xml.sha1", new IllegalStateException("not readable")));
      when(fixture.migrationDao.endVerification(anyLong(), any(), any(), any()))
          .thenThrow(new org.springframework.dao.CannotAcquireLockException("deadlock")).thenReturn(true);
      fixture.worker.runPackages(100L);
      verify(fixture.migrationDao, org.mockito.Mockito.times(2)).endVerification(eq(8L), eq(CLAIMED),
          argThat(files -> files.get("a/maven-metadata.xml.md5")
              .startsWith("a/maven-metadata.xml.sha1 is not a file of this job.")), eq(null));
    } finally {
      fixture.worker.shutdown();
    }
  }

  @Test
  void anErrorOfAPackageRunIsNotLost() {
    Fixture fixture = fixture();
    try {
      when(fixture.migrationDao.listRepositories(100L)).thenReturn(List.of())
          .thenThrow(new IllegalStateException("database is not available")).thenReturn(List.of());
      fixture.worker.triggerPackages(100L);
      verify(fixture.migrationDao, timeout(5000).atLeast(2)).listRepositories(100L);
      // The next click starts a run.
      org.junit.jupiter.api.Assertions.assertTimeoutPreemptively(java.time.Duration.ofSeconds(5), () -> {
        while (org.mockito.Mockito.mockingDetails(fixture.migrationService).getInvocations().isEmpty()) {
          fixture.worker.triggerPackages(100L);
          Thread.sleep(10);
        }
      });
    } finally {
      fixture.worker.shutdown();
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

  @Test
  void discoveryComparesTheYumFilesOfThePage() {
    Fixture fixture = fixture();
    try {
      String xml = "org/acme/maven-metadata.xml";
      var checksums = Map.<String, Object>of("checksum", Map.of("sha256", "a".repeat(64)));
      invoke(fixture.worker, "processDiscoveryPage", new Class<?>[] {
          RepositoryDataMigrationRepositoryRecord.class, RepositoryAssetPage.class, Instant.class, String.class, boolean.class
      }, repositoryJob(RepositoryFormat.YUM, Map.of("sourceType", "HOSTED")),
          new RepositoryAssetPage("source", null, xml, true, List.of(yumFile(xml, 1L, "blob", checksums)), List.of()), null, null, false);
      verify(fixture.writer).findOutdatedYumChecksums(9L, java.util.Set.of(xml));
    } finally {
      fixture.worker.shutdown();
    }
  }

  @Test
  void aRepairUpdatesTheRowOfTheJob() {
    Fixture fixture = fixture();
    try {
      String xml = "org/acme/maven-metadata.xml";
      var active = new RepositoryDataMigrationRepositoryRecord(8L, 100L, "source", "target", 9L,
          RepositoryFormat.YUM, "migrating", null, 100, 2, 2, 2, 0, null, null, Map.of("sourceType", "hosted"), null, null);
      when(fixture.migrationDao.listRepositories(100L)).thenReturn(List.of(active));
      yumPaths(fixture, 8L, List.of(xml));
      when(fixture.writer.repairYumChecksums(eq(9L), any(), any())).thenAnswer(call -> {
        java.util.function.BiConsumer<String, RepositoryDataMigrationWriter.WriteResult> repaired = call.getArgument(2);
        repaired.accept(xml + ".sha1", new RepositoryDataMigrationWriter.WriteResult(20L, 30L, 40L, "object"));
        return Map.of(xml + ".sha1", new IllegalStateException("storage is not available"));
      });
      fixture.worker.runPackages(100L);
      verify(fixture.migrationDao).retargetMigratedAsset(8L, xml + ".sha1", 20L, 30L, 40L);
      verify(fixture.migrationDao).endVerification(eq(8L), eq(CLAIMED),
          argThat(files -> files.get(xml).contains("storage is not available")), eq(null));
    } finally {
      fixture.worker.shutdown();
    }
  }

  @Test
  void aGroupThatCannotBeExaminedStopsTheEndOfTheRepositoryButNotTheOtherGroups() {
    Fixture fixture = fixture();
    try {
      var active = new RepositoryDataMigrationRepositoryRecord(8L, 100L, "source", "target", 9L,
          RepositoryFormat.YUM, "migrating", null, 100, 2, 2, 2, 0, null, null, Map.of("sourceType", "HOSTED"), null, null);
      when(fixture.migrationDao.listRepositories(100L)).thenReturn(List.of(active));
      yumPaths(fixture, 8L, java.util.stream.IntStream.range(0, 1001)
          .mapToObj(index -> "g" + index + "/maven-metadata.xml").toList());
      var groups = new java.util.ArrayList<List<String>>();
      when(fixture.writer.repairYumChecksums(eq(9L), any(), any())).thenAnswer(call -> {
        groups.add(List.copyOf(call.<java.util.Collection<String>>getArgument(1)));
        if (groups.size() == 2) throw new IllegalStateException("database is not available");
        return Map.of();
      });
      fixture.worker.runPackages(100L);
      assertEquals(List.of(200, 200, 200, 200, 200, 1), groups.stream().map(List::size).toList());
      assertEquals(1001, groups.stream().flatMap(List::stream).distinct().count());
      // The files of the group can be correct. The repository shows the error, and is not finished.
      verify(fixture.migrationDao).endVerification(
          8L, CLAIMED, Map.of(), "IllegalStateException: database is not available");
    } finally {
      fixture.worker.shutdown();
    }
  }

  @Test
  void aYumRepositoryThatCannotBeFinishedDoesNotStopTheOthers() {
    Fixture fixture = fixture();
    try {
      var yum = new RepositoryDataMigrationRepositoryRecord(8L, 100L, "source", "target", 9L,
          RepositoryFormat.YUM, "migrating", null, 100, 2, 2, 2, 0, null, null, Map.of("sourceType", "HOSTED"), null, null);
      var maven = new RepositoryDataMigrationRepositoryRecord(11L, 100L, "source2", "target2", 12L,
          RepositoryFormat.MAVEN2, "migrating", null, 100, 2, 2, 2, 0, null, null, Map.of("sourceType", "HOSTED"), null, null);
      when(fixture.migrationDao.listRepositories(100L)).thenReturn(List.of(yum, maven));
      yumPaths(fixture, 8L, List.of("a/maven-metadata.xml"));
      when(fixture.migrationDao.endVerification(anyLong(), any(), any(), any())).thenThrow(new IllegalStateException("not available"));
      when(fixture.migrationDao.retargetYumMavenMetadata(8L, List.of("a/maven-metadata.xml"))).thenThrow(new IllegalStateException("database is not available"));
      fixture.worker.runPackages(100L);
      verify(fixture.migrationDao).endVerification(8L, CLAIMED, Map.of(), "IllegalStateException: database is not available");
      verify(fixture.migrationDao).refreshRepositoryProgress(11L);
    } finally {
      fixture.worker.shutdown();
    }
  }

  @Test
  void aFinishedYumRepositoryIsActiveAgainBeforeItsNewCheckStarts() throws Exception {
    Fixture fixture = fixture();
    var started = new java.util.concurrent.CountDownLatch(1);
    var release = new java.util.concurrent.CountDownLatch(1);
    try {
      var yum = new RepositoryDataMigrationRepositoryRecord(8L, 100L, "source", "target", 9L,
          RepositoryFormat.YUM, "finished", null, 100, 2, 2, 2, 0, null, null, Map.of("sourceType", "HOSTED"), null, null);
      var proxy = new RepositoryDataMigrationRepositoryRecord(11L, 100L, "source2", "target2", 12L,
          RepositoryFormat.YUM, "finished", null, 100, 2, 2, 2, 0, null, null, Map.of("sourceType", "PROXY"), null, null);
      when(fixture.migrationDao.listRepositories(100L)).thenReturn(List.of(yum, proxy));
      when(fixture.migrationDao.reopenFinishedRepository(8L))
          .thenThrow(new IllegalStateException("database is not available")).thenReturn(true);
      when(fixture.migrationDao.listYumMavenMetadataPaths(8L)).thenAnswer(call -> {
        started.countDown();
        release.await();
        return List.of();
      });
      // A click that fails must not prevent the next one.
      assertThrows(IllegalStateException.class, () -> fixture.worker.triggerPackages(100L));
      fixture.worker.triggerPackages(100L);
      verify(fixture.migrationDao, org.mockito.Mockito.times(2)).reopenFinishedRepository(8L);
      verify(fixture.migrationService).refreshJobSummary(100L);
      verify(fixture.migrationDao, never()).endVerification(anyLong(), any(), any(), any());
      // This click opens the repository again only after the active run, which then runs one more time. A click before
      // the task starts does not make it run again, because its first run already finds the work.
      assertTrue(started.await(5, java.util.concurrent.TimeUnit.SECONDS));
      fixture.worker.triggerPackages(100L);
      verify(fixture.migrationDao, org.mockito.Mockito.times(2)).reopenFinishedRepository(8L);
      verify(fixture.migrationDao, never()).reopenFinishedRepository(11L);
      release.countDown();
      verify(fixture.migrationDao, timeout(5000).times(2)).endVerification(8L, CLAIMED, Map.of(), null);
      var ordered = org.mockito.Mockito.inOrder(fixture.migrationDao);
      for (int run = 0; run < 2; run++) {
        ordered.verify(fixture.migrationDao).reopenFinishedRepository(8L);
        ordered.verify(fixture.migrationDao).endVerification(8L, CLAIMED, Map.of(), null);
      }
    } finally {
      release.countDown();
      fixture.worker.shutdown();
    }
  }

  @Test
  void aClickDuringARunStartsAnotherRunAlsoIfItCannotOpenTheRepositories() throws Exception {
    Fixture fixture = fixture();
    var started = new java.util.concurrent.CountDownLatch(1);
    var release = new java.util.concurrent.CountDownLatch(1);
    try {
      when(fixture.migrationDao.listRepositories(100L)).thenReturn(List.of(yumJob("migrating", "HOSTED")));
      when(fixture.migrationDao.reopenFinishedRepository(8L)).thenReturn(false)
          .thenThrow(new IllegalStateException("no database"));
      when(fixture.migrationDao.listYumMavenMetadataPaths(8L)).thenAnswer(call -> {
        started.countDown();
        release.await();
        return List.of();
      });
      fixture.worker.triggerPackages(100L);
      assertTrue(started.await(5, java.util.concurrent.TimeUnit.SECONDS));
      fixture.worker.triggerPackages(100L);
      release.countDown();
      verify(fixture.migrationDao, timeout(5000).times(2)).endVerification(8L, CLAIMED, Map.of(), null);
      verify(fixture.migrationDao, org.mockito.Mockito.times(2)).reopenFinishedRepository(8L);
    } finally {
      release.countDown();
      fixture.worker.shutdown();
    }
  }

  @Test
  void theNextClickCorrectsTheStatusThatAFailedClickDidNotStore() {
    Fixture fixture = fixture();
    try {
      when(fixture.migrationDao.listRepositories(100L)).thenReturn(List.of(yumJob("finished", "HOSTED")));
      when(fixture.migrationDao.reopenFinishedRepository(8L)).thenReturn(true, false);
      org.mockito.Mockito.doThrow(new IllegalStateException("no database")).doNothing()
          .when(fixture.migrationService).refreshJobSummary(100L);
      assertThrows(IllegalStateException.class, () -> fixture.worker.triggerPackages(100L));
      verify(fixture.migrationDao, never()).claimVerification(anyLong(), anyInt());
      fixture.worker.triggerPackages(100L);
      var ordered = org.mockito.Mockito.inOrder(fixture.migrationService, fixture.migrationDao);
      ordered.verify(fixture.migrationService, org.mockito.Mockito.calls(2)).refreshJobSummary(100L);
      ordered.verify(fixture.migrationDao, timeout(5000)).claimVerification(anyLong(), anyInt());
    } finally {
      fixture.worker.shutdown();
    }
  }

  @Test
  void theFilesOfALargeRepositoryAreUpdatedInGroups() {
    Fixture fixture = fixture();
    try {
      var active = new RepositoryDataMigrationRepositoryRecord(8L, 100L, "source", "target", 9L,
          RepositoryFormat.YUM, "migrating", null, 100, 2, 2, 2, 0, null, null, Map.of("sourceType", "HOSTED"), null, null);
      when(fixture.migrationDao.listRepositories(100L)).thenReturn(List.of(active));
      yumPaths(fixture, 8L, java.util.stream.IntStream.range(0, 1001)
          .mapToObj(index -> "g" + index + "/maven-metadata.xml").toList());
      var groups = new java.util.ArrayList<List<String>>();
      when(fixture.migrationDao.retargetYumMavenMetadata(eq(8L), any())).thenAnswer(call -> {
        groups.add(List.copyOf(call.<java.util.Collection<String>>getArgument(1)));
        return groups.size() == 1 ? 3 : 0;
      });
      fixture.worker.runPackages(100L);
      // The first group changed. Thus it is updated again until nothing changes.
      assertEquals(List.of(500, 500, 500, 1), groups.stream().map(List::size).toList());
      assertEquals(groups.get(0), groups.get(1));
      assertEquals(1001, groups.stream().flatMap(List::stream).distinct().count());
    } finally {
      fixture.worker.shutdown();
    }
  }

  @Test
  void theLeaseOfTheFinalCheckIsRenewedWhileASlowStorageDelaysIt() {
    Fixture fixture = fixture();
    try {
      when(fixture.migrationDao.listRepositories(100L)).thenReturn(List.of(new RepositoryDataMigrationRepositoryRecord(
          8L, 100L, "source", "target", 9L, RepositoryFormat.YUM, "migrating", null, 100, 2, 2, 2, 0, null, null,
          Map.of("sourceType", "HOSTED"), null, null)));
      yumPaths(fixture, 8L, List.of("a/maven-metadata.xml"));
      when(fixture.writer.repairYumChecksums(eq(9L), any(), any())).thenAnswer(call -> {
        verify(fixture.migrationDao, timeout(5000)).renewVerification(8L, CLAIMED.plusSeconds(2));
        verify(fixture.migrationDao, never()).endVerification(anyLong(), any(), any(), any());
        return Map.of();
      });
      var renewals = new java.util.concurrent.atomic.AtomicReference<>(CLAIMED);
      when(fixture.migrationDao.renewVerification(eq(8L), any())).thenAnswer(call -> {
        // Each renewal gives the owner a new claim, and the next update must use it.
        assertEquals(renewals.get(), call.getArgument(1));
        return Optional.of(renewals.updateAndGet(claim -> claim.plusSeconds(1)));
      });
      fixture.worker.runPackages(100L, java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(5));
      // Nothing renews the lease after the result is stored.
      var order = org.mockito.Mockito.inOrder(fixture.migrationDao);
      order.verify(fixture.migrationDao).endVerification(8L, renewals.get(), Map.of(), null);
      order.verify(fixture.migrationDao, never()).renewVerification(anyLong(), any());
    } finally {
      fixture.worker.shutdown();
    }
  }

  @Test
  void aCheckThatLostItsLeaseStopsWithoutAResult() throws Exception {
    Fixture fixture = fixture();
    var stopped = new java.util.concurrent.CountDownLatch(1);
    try {
      when(fixture.migrationDao.listRepositories(100L)).thenReturn(List.of(yumJob("migrating", "HOSTED")));
      when(fixture.migrationDao.renewVerification(8L, CLAIMED)).thenReturn(Optional.empty());
      when(fixture.migrationDao.listYumMavenMetadataPaths(8L)).thenAnswer(call -> {
        try {
          Thread.sleep(60_000);
        } catch (InterruptedException e) {
          stopped.countDown();
        }
        return List.of();
      });
      fixture.worker.runPackages(100L, java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(50));
      assertTrue(stopped.await(5, java.util.concurrent.TimeUnit.SECONDS));
      verify(fixture.migrationDao, never()).endVerification(anyLong(), any(), any(), any());
    } finally {
      fixture.worker.shutdown();
    }
  }

  @Test
  void aWorkerThatStopsDoesNotKeepOrTakeTheCheck() {
    Fixture fixture = fixture();
    when(fixture.migrationDao.listRepositories(100L)).thenReturn(List.of(yumJob("migrating", "HOSTED")));
    Thread.currentThread().interrupt();
    fixture.worker.runPackages(100L);
    assertTrue(Thread.interrupted());
    verify(fixture.migrationDao, never()).claimVerification(anyLong(), anyInt());
    // The threads of the worker are stopped, but the run is not interrupted yet.
    fixture.worker.shutdown();
    fixture.worker.runPackages(100L);
    verify(fixture.migrationDao).endVerification(eq(8L), eq(CLAIMED), eq(Map.of()), argThat(error -> error.contains("Rejected")));
  }

  @Test
  void aCheckThatCannotRenewItsLeaseOrStoreItsResultShowsTheCause() {
    for (boolean renewal : List.of(true, false)) {
      Fixture fixture = fixture();
      try {
        when(fixture.migrationDao.listRepositories(100L)).thenReturn(List.of(yumJob("migrating", "HOSTED")));
        var failure = new IllegalStateException("database is not available");
        if (renewal) {
          when(fixture.migrationDao.renewVerification(8L, CLAIMED)).thenThrow(failure);
          when(fixture.migrationDao.listYumMavenMetadataPaths(8L)).thenAnswer(call -> {
            Thread.sleep(60_000);
            return List.of();
          });
        } else {
          when(fixture.migrationDao.endVerification(8L, CLAIMED, Map.of(), null)).thenThrow(failure);
        }
        fixture.worker.runPackages(100L, java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(renewal ? 50 : 5000));
        verify(fixture.migrationDao).endVerification(
            8L, CLAIMED, Map.of(), "IllegalStateException: database is not available");
      } finally {
        fixture.worker.shutdown();
      }
    }
  }

  @Test
  void aCheckThatIsInterruptedIsNotFinished() throws Exception {
    Fixture fixture = fixture();
    var started = new java.util.concurrent.CountDownLatch(1);
    var stopped = new java.util.concurrent.CountDownLatch(1);
    try {
      when(fixture.migrationDao.listRepositories(100L)).thenReturn(List.of(new RepositoryDataMigrationRepositoryRecord(
          8L, 100L, "source", "target", 9L, RepositoryFormat.YUM, "migrating", null, 100, 2, 2, 2, 0, null, null,
          Map.of("sourceType", "HOSTED"), null, null)));
      when(fixture.migrationDao.listYumMavenMetadataPaths(8L)).thenAnswer(call -> {
        started.countDown();
        try {
          Thread.sleep(60_000);
        } catch (InterruptedException e) {
          stopped.countDown();
        }
        return List.of();
      });
      Thread run = new Thread(() -> fixture.worker.runPackages(100L));
      run.start();
      assertTrue(started.await(5, java.util.concurrent.TimeUnit.SECONDS));
      run.interrupt();
      run.join(5000);
      assertTrue(stopped.await(5, java.util.concurrent.TimeUnit.SECONDS));
      verify(fixture.migrationDao).endVerification(8L, CLAIMED, Map.of(), "The final check was interrupted");
    } finally {
      fixture.worker.shutdown();
    }
  }

  @Test
  void otherJobsThatDoNotStopCannotKeepTheCheckForever() {
    Fixture fixture = fixture();
    try {
      var active = new RepositoryDataMigrationRepositoryRecord(8L, 100L, "source", "target", 9L,
          RepositoryFormat.YUM, "migrating", null, 100, 2, 2, 2, 0, null, null, Map.of("sourceType", "HOSTED"), null, null);
      when(fixture.migrationDao.listRepositories(100L)).thenReturn(List.of(active));
      yumPaths(fixture, 8L, java.util.stream.IntStream.range(0, 501)
          .mapToObj(index -> "g" + index + "/maven-metadata.xml").toList());
      when(fixture.migrationDao.retargetYumMavenMetadata(eq(8L), any())).thenReturn(1);
      fixture.worker.runPackages(100L);
      // Each of the two groups has its own limit.
      verify(fixture.migrationDao, org.mockito.Mockito.times(20)).retargetYumMavenMetadata(eq(8L), any());
      verify(fixture.migrationDao).endVerification(8L, CLAIMED, Map.of(), "IllegalStateException: Another job continues to replace Yum"
          + " metadata of target. When that job is finished, click Sync packages again");
      // The same job can continue after the other jobs stop.
      when(fixture.migrationDao.retargetYumMavenMetadata(eq(8L), any())).thenReturn(1, 0);
      fixture.worker.runPackages(100L);
      verify(fixture.migrationDao).endVerification(8L, CLAIMED, Map.of(), null);
    } finally {
      fixture.worker.shutdown();
    }
  }

  @Test
  void aHostedMavenRepositoryIsNotRepaired() {
    Fixture fixture = fixture();
    try {
      var active = new RepositoryDataMigrationRepositoryRecord(8L, 100L, "source", "target", 9L,
          RepositoryFormat.MAVEN2, "migrating", null, 100, 2, 2, 2, 0, null, null, Map.of("sourceType", "HOSTED"), null, null);
      when(fixture.migrationDao.listRepositories(100L)).thenReturn(List.of(active));
      fixture.worker.runPackages(100L);
      verify(fixture.migrationDao, never()).listYumMavenMetadataPaths(anyLong());
      verify(fixture.migrationDao, never()).claimVerification(anyLong(), anyInt());
    } finally {
      fixture.worker.shutdown();
    }
  }

  @Test
  void yumMavenMetadataIsStoredOnlyWithItsClaim() throws Exception {
    for (boolean owner : List.of(true, false)) {
      Fixture fixture = fixture();
      try {
        String md5 = "a/maven-metadata.xml.md5";
        AssetClaim claim = claim(8L, 100L, RepositoryFormat.YUM, md5);
        when(fixture.migrationDao.markAssetMigrated(any(), any(), any(), any())).thenReturn(owner);
        when(fixture.writer.write(anyLong(), any(), any(), any(), anyBoolean(), any(), any()))
            .thenAnswer(stored(20L, 30L, 40L));
        migrate(fixture, claim, okClient(md5));
        verify(fixture.migrationDao).markAssetMigrated(claim, 20L, 30L, 40L);
        // The exception rolls back the transaction of the writer. The result of the other worker does not change.
        verify(fixture.migrationDao, owner ? never() : org.mockito.Mockito.times(1)).markAssetFailed(eq(claim), anyInt(),
            argThat(error -> error.contains("The claim on " + md5 + " expired and has another owner")));
      } finally {
        fixture.worker.shutdown();
      }
    }
  }

  @Test
  void otherMetadataIsStoredBeforeItsResult() throws Exception {
    for (var file : Map.of(RepositoryFormat.NPM, "@scope/demo", RepositoryFormat.MAVEN2, "com/acme/maven-metadata.xml",
        RepositoryFormat.YUM, "repodata/repomd.xml").entrySet()) {
      Fixture fixture = fixture();
      try {
        AssetClaim claim = claim(8L, 100L, file.getKey(), file.getValue());
        when(fixture.writer.write(anyLong(), any(), any(), any(), anyBoolean(), any()))
            .thenReturn(new RepositoryDataMigrationWriter.WriteResult(20L, 30L, 40L, "object"));
        migrate(fixture, claim, okClient(file.getValue()));
        var ordered = org.mockito.Mockito.inOrder(fixture.writer, fixture.migrationDao);
        ordered.verify(fixture.writer).write(anyLong(), any(), any(), any(), anyBoolean(), any());
        ordered.verify(fixture.migrationDao).markAssetMigrated(claim, 20L, 30L, 40L);
        verify(fixture.migrationDao, never()).markAssetFailed(any(), anyInt(), any());
      } finally {
        fixture.worker.shutdown();
      }
    }
  }

  /** Reports the stored file in the transaction, as the writer does. */
  private static org.mockito.stubbing.Answer<RepositoryDataMigrationWriter.WriteResult> stored(
      Long componentId, long assetId, long blobId) {
    return call -> {
      var result = new RepositoryDataMigrationWriter.WriteResult(componentId, assetId, blobId, "object");
      java.util.function.Consumer<RepositoryDataMigrationWriter.WriteResult> stored = call.getArgument(6);
      stored.accept(result);
      return result;
    };
  }

  @Test
  void aCheckThatStopsKeepsTheFilesThatCannotBeRepaired() {
    Fixture fixture = fixture();
    try {
      String xml = "a/maven-metadata.xml";
      when(fixture.migrationDao.listRepositories(100L)).thenReturn(List.of(yumJob("migrating", "HOSTED")));
      yumPaths(fixture, 8L, List.of(xml));
      when(fixture.writer.repairYumChecksums(anyLong(), any(), any())).thenReturn(Map.of(xml, new IllegalStateException("broken")));
      when(fixture.migrationDao.retargetYumMavenMetadata(anyLong(), any())).thenAnswer(call -> {
        Thread.sleep(60_000);
        return 0;
      });
      when(fixture.migrationDao.renewVerification(8L, CLAIMED)).thenThrow(new IllegalStateException("no database"));
      fixture.worker.runPackages(100L, java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(1000));
      verify(fixture.migrationDao).endVerification(8L, CLAIMED, Map.of(xml, "IllegalStateException: broken"),
          "IllegalStateException: no database");
    } finally {
      fixture.worker.shutdown();
    }
  }

  @Test
  void aTaskThatEndsAbnormallyDoesNotBlockTheNextClick() {
    Fixture fixture = fixture();
    try {
      when(fixture.migrationDao.claimAssetsForMigration(anyLong(), anyInt(), anyInt(), anyInt()))
          .thenThrow(new AssertionError("stopped")).thenReturn(List.of());
      fixture.worker.triggerPackages(100L);
      verify(fixture.migrationDao, timeout(5000)).claimAssetsForMigration(anyLong(), anyInt(), anyInt(), anyInt());
      // The key is free after the first task ended. A click before that moment has no effect.
      verify(fixture.migrationService, timeout(5000).atLeastOnce()).refreshJobSummary(clickUntilItRuns(fixture));
    } finally {
      fixture.worker.shutdown();
    }
  }

  private static long clickUntilItRuns(Fixture fixture) {
    for (int click = 0; click < 50; click++) {
      fixture.worker.triggerPackages(100L);
      java.util.concurrent.locks.LockSupport.parkNanos(java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(20));
    }
    return 100L;
  }

  @Test
  void aFailedReferenceUpdateKeepsTheFilesThatCannotBeRepaired() {
    Fixture fixture = fixture();
    try {
      String xml = "a/maven-metadata.xml";
      when(fixture.migrationDao.listRepositories(100L)).thenReturn(List.of(yumJob("migrating", "HOSTED")));
      yumPaths(fixture, 8L, List.of(xml));
      when(fixture.writer.repairYumChecksums(anyLong(), any(), any())).thenReturn(Map.of(xml, new IllegalStateException("broken")));
      when(fixture.migrationDao.retargetYumMavenMetadata(anyLong(), any())).thenThrow(new IllegalStateException("no database"));
      fixture.worker.runPackages(100L);
      verify(fixture.migrationDao).endVerification(8L, CLAIMED, Map.of(xml, "IllegalStateException: broken"),
          "IllegalStateException: no database");
    } finally {
      fixture.worker.shutdown();
    }
  }

  @Test
  void aDeadlockInTheUpdateOfASkippedOrFailedItemIsRetried() throws Exception {
    Fixture fixture = fixture();
    try {
      for (var claim : List.of(claim(10L, 100L, RepositoryFormat.MAVEN2, "com/acme/app.jar"),
          claim(11L, 100L, RepositoryFormat.CARGO, "config.json"))) {
        boolean skipped = claim.repositoryFormat() == RepositoryFormat.CARGO;
        NexusRestClient client = okClient("com/acme/app.jar");
        when(fixture.writer.write(eq(1L), eq(claim.asset()), any(), any(), eq(true))).thenThrow(new IllegalStateException("x"));
        var stub = org.mockito.Mockito.doThrow(new org.springframework.dao.CannotAcquireLockException("deadlock")).doAnswer(
            call -> skipped ? true : null).when(fixture.migrationDao);
        if (skipped) stub.markAssetMigrated(claim, null, null, null);
        else stub.markAssetFailed(eq(claim), anyInt(), any());
        migrate(fixture, claim, client);
        verify(fixture.migrationDao, org.mockito.Mockito.times(skipped ? 0 : 2)).markAssetFailed(eq(claim), anyInt(), any());
        verify(fixture.migrationDao, org.mockito.Mockito.times(skipped ? 2 : 0)).markAssetMigrated(claim, null, null, null);
      }
    } finally {
      fixture.worker.shutdown();
    }
  }

  @Test
  void aDeadlockInTheDiscoveryTransactionIsRetried() {
    Fixture fixture = fixture();
    try {
      when(fixture.migrationDao.storeDiscoveryPage(anyLong(), any(), any(), anyBoolean(), anyBoolean(), any(), any()))
          .thenThrow(new org.springframework.dao.CannotAcquireLockException("deadlock")).thenReturn(true);
      invoke(fixture.worker, "processDiscoveryPage", new Class<?>[] {
          RepositoryDataMigrationRepositoryRecord.class, RepositoryAssetPage.class, Instant.class, String.class, boolean.class
      }, repositoryJob(RepositoryFormat.YUM, Map.of("sourceType", "HOSTED")),
          new RepositoryAssetPage("source", null, "a", true, List.of(), List.of()), null, null, false);
      verify(fixture.migrationDao, org.mockito.Mockito.times(2))
          .storeDiscoveryPage(anyLong(), any(), any(), anyBoolean(), anyBoolean(), any(), any());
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
      org.mockito.Mockito.doThrow(new org.springframework.dao.CannotAcquireLockException("deadlock")).doReturn(true)
          .when(fixture.migrationDao).markAssetMigrated(claim, 20L, 30L, 40L);
      migrate(fixture, claim, client);
      verify(fixture.migrationDao, org.mockito.Mockito.times(2)).markAssetMigrated(claim, 20L, 30L, 40L);
      verify(client).getRepositoryAsset("source", "com/acme/app.jar");
      verify(fixture.migrationDao, never()).markAssetFailed(any(), anyInt(), any());
    } finally {
      fixture.worker.shutdown();
    }
  }

  @Test
  void aYumDocumentThatDoesNotMatchIsDownloadedAgainOnlyIfTheSourceHasANewOne() throws Exception {
    String xml = "org/acme/maven-metadata.xml";
    var published = yumFile(xml, 2L, "blob", Map.of());
    var published2 = yumFile(xml, 3L, "blob", Map.of());
    var unchanged = yumFile(xml, 1L, "blob", Map.of());
    var noSize = yumFile(xml, null, null, Map.of());
    var other = yumFile(xml + ".sha1", 2L, "blob", Map.of());
    var before = yumFile("org/acme/maven-metadata.xm0", 1L, "blob", Map.of());
    // The files that the source has at each recheck, the number of downloads, and the result.
    assertYumRecheck(List.of(List.of(published)), 2, true);
    assertYumRecheck(List.of(List.of(published), List.of(published2)), 3, true);
    assertYumRecheck(List.of(List.of(published), List.of(published)), 2, false);
    assertYumRecheck(List.of(List.of(unchanged)), 1, false);
    assertYumRecheck(List.of(List.of(noSize)), 1, false);
    // A new document can have the size of the old one.
    var sameSize = yumFile(xml, 1L, "blob", Map.of("checksum", Map.of("sha256", "a".repeat(64))));
    assertYumRecheck(List.of(List.of(sameSize)), 2, true);
    var upper = yumFile(xml, 1L, "blob", Map.of("checksum", Map.of("sha256", "A".repeat(64))));
    var noDigest = yumFile(xml, 1L, "blob", Map.of());
    assertYumRecheck(List.of(List.of(sameSize), List.of(upper)), 2, false);
    assertYumRecheck(List.of(List.of(sameSize), List.of(noDigest)), 2, false);
    assertYumRecheck(List.of(List.of(sameSize), List.of(sameSize)), 2, false);
    // A new size is a new document, also if the source does not give the digest any more.
    assertYumRecheck(List.of(List.of(sameSize), List.of(published)), 3, true);
    // The digest is sufficient if the source does not give a size.
    var digestOnly = yumFile(xml, null, "blob", Map.of("checksum", Map.of("sha256", "a".repeat(64))));
    var digestOnly2 = yumFile(xml, null, "blob", Map.of("checksum", Map.of("sha256", "b".repeat(64))));
    assertYumRecheck(List.of(List.of(digestOnly), List.of(digestOnly2)), 3, true);
    assertYumRecheck(List.of(List.of(digestOnly), List.of(digestOnly)), 2, false);
    assertYumRecheck(List.of(List.of(other)), 1, false);
    assertYumRecheck(List.of(List.of()), 1, false);
    assertYumRecheck(List.of(), 1, false);
    // The last download is not followed by a recheck, because its result cannot be used.
    assertYumRecheck(List.of(List.of(published), List.of(published2), List.of(published), List.of(published2)), 5, false);
    // The document can be on a later page, but the other files of the repository are not read.
    assertYumRecheck(List.of(List.of(before), List.of(published)), 2, true);
    assertYumRecheck(List.of(List.of(other), List.of(published)), 1, false);
    assertYumRecheck(List.of(List.of(before), List.of(published)), 1, false, true, false);
    assertYumRecheck(List.of(List.of(published)), 2, true, true, true);
    // A source that does not advance must not keep the worker.
    assertYumRecheck(List.of(List.of(before), List.of(before), List.of(published)), 1, false);
  }

  private static void assertYumRecheck(List<List<RepositoryAssetMetadata>> pages, int downloads, boolean imported)
      throws Exception {
    assertYumRecheck(pages, downloads, imported, false, false);
  }

  private static void assertYumRecheck(List<List<RepositoryAssetMetadata>> pages, int downloads, boolean imported,
      boolean complete, boolean closeFails) throws Exception {
    String xml = "org/acme/maven-metadata.xml";
    Fixture fixture = fixture();
    try {
      AssetClaim base = claim(10L, 100L, RepositoryFormat.YUM, xml);
      AssetClaim claim = new AssetClaim(base.asset(), 100L, "source", "target", 1L, RepositoryFormat.YUM,
          base.sourceBaseUrl(), Map.of("sourceProfile", Map.of("metadataEngine", "ORIENTDB")), Instant.EPOCH);
      NexusRestClient client = okClient(xml);
      var script = mock(NexusRestClient.RepositoryDataScriptSession.class);
      if (pages.isEmpty()) when(client.openRepositoryDataScript()).thenThrow(new java.io.IOException("no script API"));
      else org.mockito.Mockito.doReturn(script).when(client).openRepositoryDataScript();
      if (closeFails) org.mockito.Mockito.doThrow(new java.io.IOException("cannot remove the script")).when(script).close();
      var remaining = new java.util.ArrayDeque<>(pages);
      when(script.readPage(eq("source"), eq("yum"), eq("ORIENTDB"), any(), anyInt(), org.mockito.ArgumentMatchers.isNull())).thenAnswer(call -> {
        String cursor = call.getArgument(3);
        assertTrue(java.util.Set.of("org/acme/maven-metadata.xm", "org/acme/maven-metadata.xm0").contains(cursor), cursor);
        var assets = remaining.removeFirst();
        String last = assets.isEmpty() ? null : "org/acme/maven-metadata.xml.sha1".equals(assets.getLast().path())
            ? "org/acme/other" : assets.getLast().path();
        return new RepositoryAssetPage("source", null, last, complete, assets, List.of());
      });
      when(fixture.migrationDao.findRepositoryJob(10L)).thenReturn(Optional.of(repositoryJob(RepositoryFormat.YUM, Map.of())));
      var attempts = new java.util.concurrent.atomic.AtomicInteger();
      var recorded = new java.util.ArrayList<String>();
      when(fixture.writer.write(eq(1L), any(), any(), any(), eq(true), any(), any())).thenAnswer(call -> {
        RepositoryDataMigrationAssetRecord asset = call.getArgument(1);
        recorded.add(asset.size() + " " + RepositoryDataMigrationWorker.blobSha256(asset));
        if (imported && attempts.incrementAndGet() == downloads) {
          return stored(null, 30L, 40L).answer(call);
        }
        throw new RepositoryDataMigrationWriter.YumDocumentMismatchException(asset,
            new RepositoryDataMigrationWriter.Digests("", "", "", "", 9));
      });
      migrate(fixture, claim, client);
      verify(client, org.mockito.Mockito.times(downloads)).getRepositoryAsset("source", xml);
      verify(fixture.migrationDao, imported ? org.mockito.Mockito.times(1) : never())
          .markAssetMigrated(claim, null, 30L, 40L);
      var error = org.mockito.ArgumentCaptor.forClass(String.class);
      verify(fixture.migrationDao, imported ? never() : org.mockito.Mockito.times(1))
          .markAssetFailed(eq(claim), anyInt(), error.capture());
      if (!imported) {
        assertTrue(error.getValue().contains("is not the file that the source recorded"));
        // The operator sees why the download was not repeated.
        if (downloads < 5) assertTrue(error.getValue().contains(". The source has no newer file")
            || error.getValue().contains(". The source does not list this file")
            || pages.isEmpty() && error.getValue().endsWith(". Cannot read the source metadata again: IOException: no script API"),
            error.getValue());
      }
      // Each new download is compared with the file that the source had at the last recheck.
      var documents = pages.stream().flatMap(List::stream).filter(asset -> xml.equals(asset.path())).toList();
      for (int i = 1; i < downloads; i++) {
        var checksums = (Map<?, ?>) documents.get(i - 1).attributes().get("checksum");
        assertEquals(documents.get(i - 1).size() + " " + (checksums == null ? null : checksums.get("sha256")), recorded.get(i));
      }
    } finally {
      fixture.worker.shutdown();
    }
  }

  @Test
  void aYumRepositoryThatAnotherWorkerFinishedIsCheckedAfterTheLastImport() throws Exception {
    Fixture fixture = fixture();
    try {
      var finished = new RepositoryDataMigrationRepositoryRecord(10L, 100L, "source", "target", 9L,
          RepositoryFormat.YUM, "finished", null, 100, 1, 1, 1, 0, null, null, Map.of("sourceType", "HOSTED"), null, null);
      String xml = "org/acme/maven-metadata.xml";
      AssetClaim claim = claim(10L, 100L, RepositoryFormat.YUM, xml);
      when(fixture.migrationDao.listRepositories(100L)).thenReturn(List.of(finished));
      when(fixture.migrationDao.claimAssetsForMigration(eq(100L), anyInt(), anyInt(), anyInt()))
          .thenReturn(List.of(claim)).thenReturn(List.of());
      yumPaths(fixture, 10L, List.of(xml));
      when(fixture.writer.write(eq(1L), any(), any(), any(), anyBoolean(), any(), any()))
          .thenAnswer(stored(null, 30L, 40L));
      NexusRestClient source = okClient(xml);
      try (var clients = org.mockito.Mockito.mockConstruction(NexusRestClient.class, (client, context) ->
          when(client.getRepositoryAsset(any(), any())).thenAnswer(call -> source.getRepositoryAsset("source", xml)))) {
        fixture.worker.runPackages(100L);
      }
      var order = org.mockito.Mockito.inOrder(fixture.migrationDao, fixture.writer);
      order.verify(fixture.migrationDao).markAssetMigrated(claim, null, 30L, 40L);
      order.verify(fixture.writer).repairYumChecksums(eq(9L), eq(List.of(xml)), any());
      order.verify(fixture.migrationDao).endVerification(10L, CLAIMED, Map.of(), null);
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

  private static final Instant CLAIMED = Instant.parse("2026-01-01T00:00:00Z");

  private static Fixture fixture() {
    MigrationJobDao migrationJobDao = mock(MigrationJobDao.class);
    RepositoryDataMigrationDao migrationDao = mock(RepositoryDataMigrationDao.class);
    RepositoryDataMigrationService migrationService = mock(RepositoryDataMigrationService.class);
    RepositoryDataMigrationWriter writer = mock(RepositoryDataMigrationWriter.class);
    PlatformTransactionManager transactions = mock(PlatformTransactionManager.class);
    when(transactions.getTransaction(any(TransactionDefinition.class)))
        .thenReturn(mock(TransactionStatus.class));
    when(migrationDao.claimVerification(anyLong(), anyInt())).thenReturn(Optional.of(CLAIMED));
    when(migrationDao.renewVerification(anyLong(), any())).thenReturn(Optional.of(CLAIMED));
    when(migrationDao.endVerification(anyLong(), any(), any(), any())).thenReturn(true);
    when(migrationDao.markAssetMigrated(any(), any(), any(), any())).thenReturn(true);
    return new Fixture(
        migrationJobDao,
        migrationDao,
        migrationService,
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
      RepositoryDataMigrationService migrationService,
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
        1L,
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
