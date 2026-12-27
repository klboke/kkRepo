package com.github.klboke.kkrepo.server.migration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.security.EncryptionSecrets;
import com.github.klboke.kkrepo.core.security.SecretCipher;
import com.github.klboke.kkrepo.persistence.jdbc.api.AssetDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.MigrationJobDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.PersistenceHashes;
import com.github.klboke.kkrepo.persistence.jdbc.api.RepositoryDataMigrationDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.RepositoryDataMigrationAssetRecord;
import com.github.klboke.kkrepo.server.BlobStoresController;
import com.github.klboke.kkrepo.server.BlobStoresController.BlobStoreRequest;
import com.github.klboke.kkrepo.server.KkRepoApplication;
import com.github.klboke.kkrepo.server.blob.BlobReferenceCodec;
import com.github.klboke.kkrepo.server.catalog.RepositoryCommands.CreateCommand;
import com.github.klboke.kkrepo.server.catalog.RepositoryCommands.HostedSettings;
import com.github.klboke.kkrepo.server.catalog.RepositoryCommands.ProxySettings;
import com.github.klboke.kkrepo.server.repositories.RepositoryService;
import com.github.klboke.kkrepo.server.runtime.BlobStorageRegistry;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.testcontainers.containers.JdbcDatabaseContainer;
import org.testcontainers.mysql.MySQLContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** Runs the package phase with real row locks. Each source file is served by a local HTTP server. */
class YumMetadataMigrationRuntimeTest {
  private static final Map<String, String> ALGORITHMS = Map.of(
      ".md5", "MD5", ".sha1", "SHA-1", ".sha256", "SHA-256", ".sha512", "SHA-512");

  @TempDir Path temporary;

  @ParameterizedTest
  @ValueSource(strings = {"mysql", "postgresql"})
  void yumMetadataAndItsChecksumsStayConsistent(String type) throws Exception {
    try (var database = database(type)) {
      database.start();
      try (var source = new Source(); var context = start(type, database)) {
        context.getBean(BlobStoresController.class).create(new BlobStoreRequest(
            "default", "file", "file", null, null, null, null, temporary.resolve("blobs").toString(),
            null, null, null));
        var target = new Target(context, source);
        concurrentFirstImportsFinishWithoutARestart(target);
        replicasShareTheFilesOfOneJob(target);
        overlappingJobsServeTheChecksumOfTheServedDocument(target);
        firstImportsDoNotWaitForAnotherUpload(target, context);
        checksumsWithoutTheirDocumentAreRepairedByTheJobThatEndsLast(target);
        swappedChecksumsAreRepairedTogether(target);
        aWrongDocumentResponseIsNotImported(target);
        aDocumentThatIsPublishedAfterDiscoveryIsImported(target);
        aRepairUpdatesTheFilesOfTheJob(target, context);
        aRepairOfAnotherJobUpdatesTheFilesOfTheJobThatEndsLast(target, context);
        aFinishedJobRepairsItsChecksumsAgain(target);
        anOldCheckCannotChangeAJobThatAnotherWorkerFinished(target, context);
        anOldCheckCannotEndTheCheckOfAnotherWorker(target, context);
        onlyOneWorkerStartsTheCheckAndAnotherOneCanRecoverIt(target, context);
        aRetryDuringTheCheckIsDoneByTheSameRun(target, context);
        anOldStatusDoesNotReplaceANewOne(target, context);
        aFileThatArrivesLateIsNotStored(target, context);
        anUpdateThatWaitedForAnotherReplicaDoesNotKeepAnOldReference(target, context);
      }
    }
  }

  private static void concurrentFirstImportsFinishWithoutARestart(Target target) throws Exception {
    List<String> unfinished = new ArrayList<>();
    for (int job = 0; job < 12; job++) {
      String repository = "first-import-" + job;
      long targetId = target.create(repository);
      int documents = job < 8 ? 1 : 20;
      if (job % 2 == 1) {
        // The checksum files of an older document are on the target, without that document.
        List<String> checksums = publish(target, repository, documents, 0).stream()
            .filter(path -> !path.endsWith(".xml")).toList();
        target.worker.runPackages(target.discover(repository, targetId, checksums));
      }
      List<String> paths = publish(target, repository, documents, 1);
      long migration = target.discover(repository, targetId, paths);
      target.worker.runPackages(migration);
      collectUnfinished(target, migration, paths.size(), unfinished);
      if (unfinished.isEmpty()) assertServed(target, repository, targetId, paths);
    }
    assertEquals(List.of(), unfinished);
  }

  /** Two runs of one job divide a document and its checksum files, as two replicas do. */
  private static void replicasShareTheFilesOfOneJob(Target target) throws Exception {
    List<String> unfinished = new ArrayList<>();
    for (int round = 0; round < 6; round++) {
      String repository = "replicas-" + round;
      long targetId = target.create(repository);
      for (int version = 1; version <= 2; version++) {
        List<String> paths = publish(target, repository, 10, version);
        long migration = target.discover(repository, targetId, paths);
        CompletableFuture.allOf(
            CompletableFuture.runAsync(() -> target.worker.runPackages(migration)),
            CompletableFuture.runAsync(() -> target.worker.runPackages(migration))).get(60, TimeUnit.SECONDS);
        collectUnfinished(target, migration, paths.size(), unfinished);
        if (unfinished.isEmpty()) assertServed(target, repository, targetId, paths);
      }
    }
    assertEquals(List.of(), unfinished);
  }

  private static List<String> publish(Target target, String repository, int documents, int version) {
    List<String> paths = new ArrayList<>();
    for (int index = 0; index < documents; index++) {
      String document = "org/acme/group%04d/maven-metadata.xml".formatted(index);
      byte[] xml = "<metadata>%s %d v%d</metadata>".formatted(repository, index, version)
          .getBytes(StandardCharsets.UTF_8);
      target.source.put(repository, document, xml);
      paths.add(document);
      for (String suffix : List.of(".md5", ".sha1", ".sha256", ".sha512")) {
        target.source.put(repository, document + suffix, checksum(suffix, xml));
        paths.add(document + suffix);
      }
    }
    return paths;
  }

  private static void collectUnfinished(Target target, long migration, int files, List<String> unfinished) {
    var progress = target.migrations.jobProgress(migration);
    if (progress.migratedAssets() != files || progress.active()) unfinished.add(migration + ": " + progress);
  }

  private static void assertServed(Target target, String repository, long targetId, List<String> paths)
      throws Exception {
    for (String path : paths) {
      assertEquals(new String(target.source.get(repository, path), StandardCharsets.UTF_8),
          target.read(targetId, path), repository + "/" + path);
    }
  }

  private static void overlappingJobsServeTheChecksumOfTheServedDocument(Target target) throws Exception {
    String repository = "overlapping-jobs";
    String document = "org/acme/maven-metadata.xml";
    String sha1 = document + ".sha1";
    long targetId = target.create(repository);
    byte[] first = "<metadata>v1</metadata>".getBytes(StandardCharsets.UTF_8);
    byte[] second = "<metadata>v2</metadata>".getBytes(StandardCharsets.UTF_8);
    target.source.put(repository, document, first);
    target.source.put(repository, sha1, checksum(".sha1", first));
    target.worker.runPackages(target.discover(repository, targetId, List.of(document)));

    // The first job has only the checksum left, the second job discovered only the new document.
    long checksumJob = target.discover(repository, targetId, List.of(sha1));
    target.source.put(repository, document, second);
    long documentJob = target.discover(repository, targetId, List.of(document));
    var hold = target.source.hold(repository, document);
    var documentRun = CompletableFuture.runAsync(() -> target.worker.runPackages(documentJob));
    try {
      assertTrue(hold.reached().await(30, TimeUnit.SECONDS), "The document was not requested");
      target.source.put(repository, sha1, checksum(".sha1", second));
      target.worker.runPackages(checksumJob);
      assertEquals(new String(checksum(".sha1", first), StandardCharsets.UTF_8), target.read(targetId, sha1));
    } finally {
      hold.release().countDown();
    }
    documentRun.get(60, TimeUnit.SECONDS);

    for (long job : List.of(checksumJob, documentJob)) {
      assertEquals(1, target.migrations.jobProgress(job).migratedAssets());
      assertEquals(0, target.migrations.jobProgress(job).failedAssets());
    }
    assertEquals(new String(second, StandardCharsets.UTF_8), target.read(targetId, document));
    assertEquals(new String(checksum(".sha1", second), StandardCharsets.UTF_8), target.read(targetId, sha1));
  }

  /** An upload keeps a shared lock on its repository until it commits. It must not stop the import of other files. */
  private static void firstImportsDoNotWaitForAnotherUpload(Target target, ConfigurableApplicationContext context)
      throws Exception {
    String repository = "open-upload";
    long targetId = target.create(repository);
    target.worker.runPackages(target.discover(repository, targetId, publish(target, repository, 1, 1)));
    // The new files have a folder that exists. The first file of a folder tree is a different lock.
    List<String> paths = publish(target, repository, 3, 1).stream().filter(path -> !path.contains("group0000")).toList();
    long migration = target.discover(repository, targetId, paths);
    try (var connection = context.getBean(javax.sql.DataSource.class).getConnection();
        var statement = connection.createStatement()) {
      connection.setAutoCommit(false);
      try {
        statement.executeQuery("SELECT id FROM repository WHERE id = " + targetId + " FOR SHARE").close();
        CompletableFuture.runAsync(() -> target.worker.runPackages(migration)).get(20, TimeUnit.SECONDS);
      } finally {
        connection.rollback();
        connection.setAutoCommit(true);
      }
    }
    List<String> unfinished = new ArrayList<>();
    collectUnfinished(target, migration, paths.size(), unfinished);
    assertEquals(List.of(), unfinished);
    assertServed(target, repository, targetId, paths);
  }

  /** One job has the new documents, another has the checksum files of the older ones. Both start together. */
  private static void checksumsWithoutTheirDocumentAreRepairedByTheJobThatEndsLast(Target target) throws Exception {
    for (int round = 0; round < 10; round++) {
      String repository = "separate-jobs-" + round;
      long targetId = target.create(repository);
      List<String> checksums = publish(target, repository, 10, 1).stream()
          .filter(path -> !path.endsWith(".xml")).toList();
      long checksumJob = target.discover(repository, targetId, checksums);
      Map<String, byte[]> older = new HashMap<>();
      checksums.forEach(path -> older.put(path, target.source.get(repository, path)));
      List<String> paths = publish(target, repository, 10, 2);
      older.forEach((path, content) -> target.source.put(repository, path, content));
      long documentJob = target.discover(repository, targetId,
          paths.stream().filter(path -> path.endsWith(".xml")).toList());
      CompletableFuture.allOf(
          CompletableFuture.runAsync(() -> target.worker.runPackages(checksumJob)),
          CompletableFuture.runAsync(() -> target.worker.runPackages(documentJob))).get(60, TimeUnit.SECONDS);
      List<String> unfinished = new ArrayList<>();
      collectUnfinished(target, checksumJob, checksums.size(), unfinished);
      collectUnfinished(target, documentJob, 10, unfinished);
      assertEquals(List.of(), unfinished);
      publish(target, repository, 10, 2);
      assertServed(target, repository, targetId, paths);
    }
  }

  /** The correct content of each file is the current, only used blob of another file. */
  private static void swappedChecksumsAreRepairedTogether(Target target) throws Exception {
    for (int round = 0; round < 10; round++) {
      String repository = "swapped-" + round;
      long targetId = target.create(repository);
      List<String> paths = publish(target, repository, 10, 1);
      List<String> checksums = paths.stream().filter(path -> path.endsWith(".sha1")).toList();
      for (int index = 0; index < 10; index++) {
        String document = paths.get((index ^ 1) * 5);
        target.source.put(repository, checksums.get(index), checksum(".sha1", target.source.get(repository, document)));
      }
      target.worker.runPackages(target.discover(repository, targetId, checksums));
      long documents = target.discover(repository, targetId,
          paths.stream().filter(path -> path.endsWith(".xml")).toList());
      long repair = target.discover(repository, targetId, checksums);
      CompletableFuture.allOf(
          CompletableFuture.runAsync(() -> target.worker.runPackages(documents)),
          CompletableFuture.runAsync(() -> target.worker.runPackages(repair))).get(60, TimeUnit.SECONDS);
      List<String> unfinished = new ArrayList<>();
      collectUnfinished(target, documents, 10, unfinished);
      collectUnfinished(target, repair, 10, unfinished);
      assertEquals(List.of(), unfinished);
      publish(target, repository, 10, 1);
      assertServed(target, repository, targetId, checksums);
    }
  }

  /** The source has the correct file, but its response is short or has other bytes of the same length. */
  private static void aWrongDocumentResponseIsNotImported(Target target) throws Exception {
    String document = "org/acme/maven-metadata.xml";
    byte[] xml = "<metadata>v1</metadata>".getBytes(StandardCharsets.UTF_8);
    for (String recipe : List.of("yum-hosted", "yum-proxy")) {
      for (String response : List.of("<me", "<html>an error </html>\n")) {
        String repository = recipe + "-wrong-response-" + response.length();
        long targetId = target.create(repository, recipe);
        target.source.put(repository, document, xml);
        target.source.put(repository, document + ".sha1", checksum(".sha1", xml));
        long migration = target.discover(repository, targetId, List.of(document, document + ".sha1"));
        target.source.respond(repository, document, response.getBytes(StandardCharsets.UTF_8));
        target.worker.runPackages(migration);
        assertEquals(1, target.migrations.jobProgress(migration).migratedAssets(), repository);
        assertTrue(target.assets.findAssetByPath(targetId, document).isEmpty(), repository);
        assertEquals(new String(checksum(".sha1", xml), StandardCharsets.UTF_8),
            target.read(targetId, document + ".sha1"), repository);
      }
    }
  }

  private static void aDocumentThatIsPublishedAfterDiscoveryIsImported(Target target) throws Exception {
    for (String recipe : List.of("yum-hosted", "yum-proxy")) {
      String repository = recipe + "-published";
      long targetId = target.create(repository, recipe);
      List<String> paths = publish(target, repository, 3, 1);
      long migration = target.discover(repository, targetId, paths);
      publish(target, repository, 3, 1000);
      // These files are between the start of the recheck and the document.
      for (int index = 0; index < 250; index++) {
        target.source.put(repository, "org/acme/group0001/maven-metadata.xm%03d".formatted(index), new byte[1]);
      }
      target.worker.runPackages(migration);
      List<String> unfinished = new ArrayList<>();
      collectUnfinished(target, migration, paths.size(), unfinished);
      assertEquals(List.of(), unfinished);
      assertServed(target, repository, targetId, paths);
    }
  }

  private static void aRepairUpdatesTheFilesOfTheJob(Target target, ConfigurableApplicationContext context)
      throws Exception {
    String repository = "repaired-files";
    long targetId = target.create(repository);
    List<String> paths = publish(target, repository, 2, 1);
    for (String path : paths) {
      if (!path.endsWith(".xml")) {
        target.source.put(repository, path, checksum(path.substring(path.lastIndexOf('.')), new byte[] {1}));
      }
    }
    long migration = target.discover(repository, targetId, paths);
    target.worker.runPackages(migration);
    List<String> unfinished = new ArrayList<>();
    collectUnfinished(target, migration, paths.size(), unfinished);
    assertEquals(List.of(), unfinished);
    publish(target, repository, 2, 1);
    assertServed(target, repository, targetId, paths);
    assertCurrentFiles(context, migration, paths.size());
  }

  private static void aRepairOfAnotherJobUpdatesTheFilesOfTheJobThatEndsLast(
      Target target, ConfigurableApplicationContext context) throws Exception {
    String repository = "repaired-by-another-job";
    long targetId = target.create(repository);
    List<String> paths = publish(target, repository, 1, 1).stream()
        .filter(path -> path.endsWith(".xml") || path.endsWith(".sha1")).toList();
    String document = paths.getFirst();
    String sha1 = paths.getLast();
    target.worker.runPackages(target.discover(repository, targetId, List.of(document)));
    target.source.put(repository, sha1, checksum(".sha1", new byte[] {1}));
    long last = target.discover(repository, targetId, paths);
    var hold = target.source.hold(repository, document);
    var run = CompletableFuture.runAsync(() -> target.worker.runPackages(last));
    try {
      assertTrue(hold.reached().await(30, TimeUnit.SECONDS), "The document was not requested");
      for (int wait = 0; wait < 600 && target.migrations.jobProgress(last).migratedAssets() == 0; wait++) Thread.sleep(50);
      assertEquals(1, target.migrations.jobProgress(last).migratedAssets(), "The outdated checksum was not imported");
      long other = target.discover(repository, targetId, List.of(sha1));
      target.worker.runPackages(other);
      assertCurrentFiles(context, other, 1);
    } finally {
      hold.release().countDown();
    }
    run.get(60, TimeUnit.SECONDS);
    publish(target, repository, 1, 1);
    assertServed(target, repository, targetId, paths);
    assertCurrentFiles(context, last, 2);
  }

  /** A client replaced a checksum after the job finished. */
  private static void aFinishedJobRepairsItsChecksumsAgain(Target target) throws Exception {
    String repository = "finished-job";
    long targetId = target.create(repository);
    List<String> paths = publish(target, repository, 1, 1);
    long migration = target.discover(repository, targetId, paths);
    target.worker.runPackages(migration);
    var yum = target.yum;
    yum.put(target.runtimes.resolve(repository).orElseThrow(), paths.getLast(),
        new java.io.ByteArrayInputStream(checksum(".sha512", new byte[] {1})), "text/plain", "client", "127.0.0.1");
    target.worker.triggerPackages(migration);
    awaitFinished(target, migration);
    assertServed(target, repository, targetId, paths);
    List<String> unfinished = new ArrayList<>();
    collectUnfinished(target, migration, paths.size(), unfinished);
    assertEquals(List.of(), unfinished);
  }

  /** Worker B finishes the job after the lease of worker A expired. Then the check of A is interrupted. */
  private static void anOldCheckCannotChangeAJobThatAnotherWorkerFinished(
      Target target, ConfigurableApplicationContext context) throws Exception {
    long migration = checkedJob(target, "old-check-after-finish");
    try (var a = new PausedWorker(context); var b = new PausedWorker(context)) {
      a.start(migration);
      expireCheck(context, migration);
      b.start(migration);
      b.finish();
      assertFinished(target, context, migration);
      a.interrupt();
      assertFinished(target, context, migration);
    }
  }

  /** The check of worker A is interrupted while worker B checks the same job. */
  private static void anOldCheckCannotEndTheCheckOfAnotherWorker(
      Target target, ConfigurableApplicationContext context) throws Exception {
    long migration = checkedJob(target, "old-check-during-new-check");
    try (var a = new PausedWorker(context); var b = new PausedWorker(context)) {
      a.start(migration);
      expireCheck(context, migration);
      b.start(migration);
      a.interrupt();
      var status = context.getBean(RepositoryDataMigrationService.class).status(migration);
      assertTrue(status.verifying(), "The old check removed the lease of the new one");
      assertNull(target.migrations.listRepositories(migration).getFirst().lastError());
      b.finish();
      assertFinished(target, context, migration);
    }
  }

  private static void onlyOneWorkerStartsTheCheckAndAnotherOneCanRecoverIt(
      Target target, ConfigurableApplicationContext context) throws Exception {
    long migration = checkedJob(target, "one-check");
    try (var a = new PausedWorker(context)) {
      a.start(migration);
      // This run ends without a check, and does not finish the job.
      target.worker.runPackages(migration);
      var service = context.getBean(RepositoryDataMigrationService.class);
      assertTrue(service.status(migration).verifying());
      a.interrupt();
      assertTrue(target.migrations.jobProgress(migration).active());
      assertTrue(!service.status(migration).verifying());
      assertEquals("The final check was interrupted", target.migrations.listRepositories(migration).getFirst().lastError());
      // The owner ended its lease, so that the next run does not wait.
      target.worker.runPackages(migration);
      assertFinished(target, context, migration);
    }
  }

  /** The trigger of Retry failed arrives while the worker of this job is active. */
  private static void aRetryDuringTheCheckIsDoneByTheSameRun(
      Target target, ConfigurableApplicationContext context) throws Exception {
    long migration = checkedJob(target, "retry-during-check");
    long repository = target.migrations.listRepositories(migration).getFirst().id();
    try (var worker = new PausedWorker(context)) {
      worker.trigger(migration);
      assertEquals(1, new org.springframework.jdbc.core.JdbcTemplate(context.getBean(javax.sql.DataSource.class)).update(
          "UPDATE repository_data_migration_asset SET status = 'failed' WHERE repository_job_id = ? AND source_path LIKE '%.md5'",
          repository));
      var service = context.getBean(RepositoryDataMigrationService.class);
      service.retryFailedPackages(migration);
      worker.trigger(migration);
      worker.release.countDown();
      for (int wait = 0; wait < 600 && !"finished".equals(service.status(migration).status()); wait++) Thread.sleep(50);
      assertFinished(target, context, migration);
    }
  }

  /** A replica reads an active repository. Before it stores the status of the job, another one finishes the repository. */
  private static void anOldStatusDoesNotReplaceANewOne(
      Target target, ConfigurableApplicationContext context) throws Exception {
    long migration = checkedJob(target, "old-status");
    long repository = target.migrations.listRepositories(migration).getFirst().id();
    var service = context.getBean(RepositoryDataMigrationService.class);
    var transaction = new org.springframework.transaction.support.TransactionTemplate(
        context.getBean(org.springframework.transaction.PlatformTransactionManager.class));
    var slow = transaction.execute(status -> {
      target.migrations.lockMigrationJob(migration);
      var update = CompletableFuture.runAsync(() -> service.refreshJobSummary(migration));
      try {
        Thread.sleep(1000);
      } catch (InterruptedException e) {
        throw new IllegalStateException(e);
      }
      CompletableFuture.runAsync(() -> {
        var claim = target.migrations.claimVerification(repository, 300).orElseThrow();
        assertTrue(target.migrations.endVerification(repository, claim, Map.of(), null));
      }).orTimeout(30, TimeUnit.SECONDS).join();
      return update;
    });
    slow.get(30, TimeUnit.SECONDS);
    assertFinished(target, context, migration);
  }

  /** The claim of a download expires, another worker finishes the job, and then the first worker gets its old file. */
  private static void aFileThatArrivesLateIsNotStored(
      Target target, ConfigurableApplicationContext context) throws Exception {
    String repository = "late-file";
    long targetId = target.create(repository);
    List<String> paths = publish(target, repository, 1, 1);
    String sha1 = paths.get(2);
    // The target has the correct file. Thus the other worker does not change it, and the late one cannot see its import.
    target.worker.runPackages(target.discover(repository, targetId, paths));
    long migration = target.discover(repository, targetId, paths);
    target.source.put(repository, sha1, checksum(".sha1", new byte[] {1}));
    var hold = target.source.hold(repository, sha1);
    var late = CompletableFuture.runAsync(() -> target.worker.runPackages(migration));
    try {
      assertTrue(hold.reached().await(30, TimeUnit.SECONDS), "The checksum was not requested");
      for (int wait = 0; wait < 600 && target.migrations.jobProgress(migration).migratedAssets() < 4; wait++) Thread.sleep(50);
      publish(target, repository, 1, 1);
      // Each lease is expired. The file fails for its new owner, and Retry failed queues it again.
      var expired = new org.springframework.transaction.support.TransactionTemplate(
          context.getBean(org.springframework.transaction.PlatformTransactionManager.class))
          .execute(status -> target.migrations.claimAssetsForMigration(migration, 10, 5, -60));
      assertEquals(List.of(sha1), expired.stream().map(claim -> claim.asset().sourcePath()).toList());
      target.migrations.markAssetFailed(expired.getFirst(), 1, "not available");
      assertEquals(1, target.migrations.retryFailedAssets(migration));
      target.worker.runPackages(migration);
      assertFinished(target, context, migration);
      assertServed(target, repository, targetId, paths);
    } finally {
      hold.release().countDown();
    }
    late.get(60, TimeUnit.SECONDS);
    assertFinished(target, context, migration);
    assertServed(target, repository, targetId, paths);
  }

  /** A job with one document and four checksum files whose final check must run again. */
  private static long checkedJob(Target target, String repository) throws Exception {
    long targetId = target.create(repository);
    long migration = target.discover(repository, targetId, publish(target, repository, 1, 1));
    target.worker.runPackages(migration);
    assertTrue(!target.migrations.jobProgress(migration).active());
    assertTrue(target.migrations.reopenFinishedRepository(target.migrations.listRepositories(migration).getFirst().id()));
    return migration;
  }

  private static void expireCheck(ConfigurableApplicationContext context, long migration) {
    var past = java.sql.Timestamp.from(java.time.Instant.now().minus(java.time.Duration.ofDays(2)));
    assertEquals(1, new org.springframework.jdbc.core.JdbcTemplate(context.getBean(javax.sql.DataSource.class)).update(
        "UPDATE repository_data_migration_repository SET claimed_at = ? WHERE migration_job_id = ? AND claimed_at IS NOT NULL",
        past, migration));
  }

  private static void assertFinished(Target target, ConfigurableApplicationContext context, long migration) {
    var repository = target.migrations.listRepositories(migration).getFirst();
    assertEquals(RepositoryDataMigrationDao.REPOSITORY_FINISHED, repository.status());
    assertNull(repository.lastError());
    var status = context.getBean(RepositoryDataMigrationService.class).status(migration);
    assertTrue(!status.active() && !status.verifying());
    assertEquals("finished", status.status());
    assertEquals(5, status.migratedAssets());
    assertEquals(0, status.failedAssets());
  }

  private static void awaitFinished(Target target, long migration) throws InterruptedException {
    for (int wait = 0; wait < 600 && target.migrations.jobProgress(migration).active(); wait++) Thread.sleep(50);
    assertTrue(!target.migrations.jobProgress(migration).active());
  }

  /** An independent worker on the same database, as another replica. Its final check waits after it read the paths. */
  private static final class PausedWorker implements AutoCloseable {
    private final CountDownLatch reached = new CountDownLatch(1);
    private final CountDownLatch release = new CountDownLatch(1);
    private final RepositoryDataMigrationWorker worker;
    private Thread run;

    private PausedWorker(ConfigurableApplicationContext context) {
      var dao = context.getBean(RepositoryDataMigrationDao.class);
      var paused = (RepositoryDataMigrationDao) java.lang.reflect.Proxy.newProxyInstance(
          getClass().getClassLoader(), new Class<?>[] {RepositoryDataMigrationDao.class}, (proxy, method, arguments) -> {
            Object result;
            try {
              result = method.invoke(dao, arguments);
            } catch (java.lang.reflect.InvocationTargetException e) {
              throw e.getCause();
            }
            if (method.getName().equals("listYumMavenMetadataPaths")) {
              reached.countDown();
              try {
                release.await(60, TimeUnit.SECONDS);
              } catch (InterruptedException e) {
                throw new IllegalStateException(e);
              }
            }
            return result;
          });
      worker = new RepositoryDataMigrationWorker(context.getBean(ObjectMapper.class), context.getBean(MigrationJobDao.class),
          paused, context.getBean(RepositoryDataMigrationService.class), context.getBean(RepositoryDataMigrationWriter.class),
          context.getBean(org.springframework.transaction.PlatformTransactionManager.class),
          context.getBean(com.github.klboke.kkrepo.server.transaction.TransientTransactionRetry.class));
    }

    private void start(long migration) throws InterruptedException {
      run = new Thread(() -> worker.runPackages(migration));
      run.start();
      assertTrue(reached.await(30, TimeUnit.SECONDS), "The final check did not start");
    }

    private void trigger(long migration) throws InterruptedException {
      worker.triggerPackages(migration);
      assertTrue(reached.await(30, TimeUnit.SECONDS), "The final check did not start");
    }

    private void finish() throws InterruptedException {
      release.countDown();
      join();
    }

    private void interrupt() throws InterruptedException {
      run.interrupt();
      join();
    }

    private void join() throws InterruptedException {
      run.join(30_000);
      assertTrue(!run.isAlive(), "The worker did not stop");
    }

    @Override
    public void close() {
      release.countDown();
      worker.shutdown();
    }
  }

  /** Another replica changes a file and the row of the job, while this one waits for that row. */
  private static void anUpdateThatWaitedForAnotherReplicaDoesNotKeepAnOldReference(
      Target target, ConfigurableApplicationContext context) throws Exception {
    String repository = "waiting-replica";
    long targetId = target.create(repository);
    List<String> paths = publish(target, repository, 1, 1);
    long migration = target.discover(repository, targetId, paths);
    target.worker.runPackages(migration);
    // A file that is not a bare SHA-1 is not repaired, so that only the references of the job change.
    var sha1 = target.assets.findAssetByPath(targetId, paths.get(2)).orElseThrow();
    long older = target.assets.findAssetByPath(targetId, paths.get(1)).orElseThrow().assetBlobId();
    long newer = target.assets.findAssetByPath(targetId, paths.get(3)).orElseThrow().assetBlobId();
    var dataSource = context.getBean(javax.sql.DataSource.class);
    new org.springframework.jdbc.core.JdbcTemplate(dataSource)
        .update("UPDATE asset SET asset_blob_id = ? WHERE id = ?", older, sha1.id());
    assertTrue(!target.migrations.jobProgress(migration).active());
    try (var connection = dataSource.getConnection(); var statement = connection.createStatement()) {
      connection.setAutoCommit(false);
      try {
        statement.executeUpdate("UPDATE asset SET asset_blob_id = " + newer + " WHERE id = " + sha1.id());
        assertEquals(1, statement.executeUpdate("UPDATE repository_data_migration_asset SET target_asset_blob_id = "
            + newer + " WHERE target_asset_id = " + sha1.id()));
        target.worker.triggerPackages(migration);
        // The job must not show that it is finished while it examines the checksums again.
        assertTrue(target.migrations.jobProgress(migration).active());
        Thread.sleep(2000);
        assertTrue(target.migrations.jobProgress(migration).active(), "The update did not wait");
        var status = context.getBean(RepositoryDataMigrationService.class).status(migration);
        assertTrue(status.verifying(), "The final check runs, but the status does not show it");
        assertEquals(status.totalAssets(), status.migratedAssets());
        connection.commit();
      } finally {
        connection.rollback();
        connection.setAutoCommit(true);
      }
    }
    awaitFinished(target, migration);
    assertEquals(newer, target.assets.findAssetByPath(targetId, paths.get(2)).orElseThrow().assetBlobId());
    assertCurrentFiles(context, migration, paths.size());
  }

  private static void assertCurrentFiles(ConfigurableApplicationContext context, long migration, int files) {
    var jdbc = new org.springframework.jdbc.core.JdbcTemplate(context.getBean(javax.sql.DataSource.class));
    assertEquals(files, jdbc.queryForObject("""
        SELECT COUNT(*) FROM repository_data_migration_asset m
        JOIN repository_data_migration_repository r ON r.id = m.repository_job_id
        JOIN asset a ON a.id = m.target_asset_id AND a.asset_blob_id = m.target_asset_blob_id
        JOIN asset_blob b ON b.id = a.asset_blob_id AND b.deleted_at IS NULL
        WHERE r.migration_job_id = ? AND m.status = 'migrated'
        """, Integer.class, migration));
  }

  private static byte[] checksum(String suffix, byte[] content) {
    try {
      return HexFormat.of().formatHex(MessageDigest.getInstance(ALGORITHMS.get(suffix)).digest(content))
          .getBytes(StandardCharsets.UTF_8);
    } catch (java.security.NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  private static JdbcDatabaseContainer<?> database(String type) {
    JdbcDatabaseContainer<?> database = "mysql".equals(type)
        ? new MySQLContainer("mysql:8.0") : new PostgreSQLContainer("postgres:12");
    return database.withDatabaseName("kkrepo").withUsername("kkrepo").withPassword("kkrepo");
  }

  private ConfigurableApplicationContext start(String type, JdbcDatabaseContainer<?> database) {
    var properties = new LinkedHashMap<String, Object>();
    properties.put("server.port", "0");
    properties.put("management.server.port", "0");
    properties.put("spring.datasource.url", database.getJdbcUrl() + ("mysql".equals(type)
        ? "?useSSL=false&allowPublicKeyRetrieval=true&connectionTimeZone=UTC" : ""));
    properties.put("spring.datasource.username", database.getUsername());
    properties.put("spring.datasource.password", database.getPassword());
    properties.put("spring.datasource.hikari.maximum-pool-size", "20");
    properties.put("kkrepo.database.type", type);
    properties.put("kkrepo.storage.file.base-dir", temporary.toString());
    properties.put("kkrepo.security.encryption.credential-secret", "yum-runtime-credential-secret-test");
    properties.put("kkrepo.security.encryption.api-key-payload-secret", "yum-runtime-api-key-secret-test");
    properties.put("kkrepo.blob-gc.enabled", "false");
    properties.put("kkrepo.repository-index-rebuild.enabled", "false");
    properties.put("kkrepo.maven.metadata-rebuild.enabled", "false");
    properties.put("kkrepo.storage.file.temp-cleanup-enabled", "false");
    properties.put("kkrepo.security.outbound.allow-private-addresses", "true");
    return new SpringApplicationBuilder(KkRepoApplication.class).profiles("test").run(properties.entrySet().stream()
        .map(entry -> "--" + entry.getKey() + "=" + entry.getValue()).toArray(String[]::new));
  }

  private static final class Target {
    private final Source source;
    private final RepositoryService repositories;
    private final MigrationJobDao jobs;
    private final RepositoryDataMigrationDao migrations;
    private final RepositoryDataMigrationWorker worker;
    private final AssetDao assets;
    private final BlobStorageRegistry storages;
    private final com.github.klboke.kkrepo.server.yum.YumService yum;
    private final com.github.klboke.kkrepo.server.runtime.RepositoryRuntimeRegistry runtimes;

    private Target(ConfigurableApplicationContext context, Source source) {
      this.source = source;
      repositories = context.getBean(RepositoryService.class);
      jobs = context.getBean(MigrationJobDao.class);
      migrations = context.getBean(RepositoryDataMigrationDao.class);
      worker = context.getBean(RepositoryDataMigrationWorker.class);
      assets = context.getBean(AssetDao.class);
      storages = context.getBean(BlobStorageRegistry.class);
      yum = context.getBean(com.github.klboke.kkrepo.server.yum.YumService.class);
      runtimes = context.getBean(com.github.klboke.kkrepo.server.runtime.RepositoryRuntimeRegistry.class);
    }

    private long create(String name) {
      return create(name, "yum-hosted");
    }

    private long create(String name, String recipe) {
      boolean hosted = "yum-hosted".equals(recipe);
      return repositories.create(new CreateCommand(name, recipe, true, "default", false,
          hosted ? new HostedSettings("ALLOW", null, null) : null,
          hosted ? null : new ProxySettings(source.url(), 60, 5, false),
          null, null, null, null)).id();
    }

    /** Stores the result of a discovery, without the reuse of files that are already on the target. */
    private long discover(String repository, long targetId, List<String> paths) {
      Map<String, Object> options = new HashMap<>();
      options.put("sourceBaseUrl", source.url());
      options.put("sourceUsername", "admin");
      options.put("sourcePassword", new SecretCipher(EncryptionSecrets.credentialSecret()).encrypt("secret"));
      options.put("concurrency", 8);
      options.put("checksumValidation", true);
      options.put("packageMigrationEnabled", true);
      long job = jobs.create("3.70.1", source.url(), options);
      long repositoryJob = migrations.createRepositoryJob(job, repository, repository, targetId,
          RepositoryFormat.YUM, 100, Map.of("sourceType",
              repositories.get(repository).type().name().toLowerCase(java.util.Locale.ROOT)));
      migrations.upsertDiscoveredAssets(repositoryJob, paths.stream()
          .map(path -> new RepositoryDataMigrationAssetRecord(null, repositoryJob, path, null, path,
              PersistenceHashes.pathHash(path), RepositoryFormat.YUM, null, path, null, null, "text/plain",
              (long) source.get(repository, path).length, "blob", null, null, null, null, null, null,
              RepositoryDataMigrationDao.ASSET_PENDING, 0, null, null, null, null, null, null, Map.of("attributes", source.attributes(repository, path)), null))
          .toList(), Map.of());
      migrations.finishDiscoveryPage(repositoryJob, null, true);
      return job;
    }

    private String read(long repositoryId, String path) throws Exception {
      var asset = assets.findAssetByPath(repositoryId, path).orElseThrow();
      var blob = assets.findBlobById(asset.assetBlobId()).orElseThrow();
      try (var content = storages.forBlobStoreId(blob.blobStoreId()).get(BlobReferenceCodec.reference(
          blob.blobRef(), blob.objectKey(), blob.sha256(), blob.size())).orElseThrow()) {
        return new String(content.readAllBytes(), StandardCharsets.UTF_8);
      }
    }
  }

  private record Hold(CountDownLatch reached, CountDownLatch release) {
  }

  private static final class Source implements AutoCloseable {
    private final Map<String, byte[]> files = new ConcurrentHashMap<>();
    private final Map<String, Hold> holds = new ConcurrentHashMap<>();
    private final Map<String, byte[]> responses = new ConcurrentHashMap<>();
    private final java.util.concurrent.ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
    private final HttpServer server;

    private Source() throws Exception {
      server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
      server.setExecutor(executor);
      server.createContext("/repository/", exchange -> {
        try (exchange) {
          String path = exchange.getRequestURI().getPath().substring("/repository/".length());
          byte[] body = responses.getOrDefault(path, files.get(path));
          Hold hold = holds.remove(path);
          if (hold != null) {
            hold.reached().countDown();
            hold.release().await(60, TimeUnit.SECONDS);
          }
          exchange.sendResponseHeaders(body == null ? 404 : 200, body == null ? -1 : body.length);
          if (body != null) exchange.getResponseBody().write(body);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
        }
      });
      server.createContext("/service/rest/v1/script", exchange -> {
        try (exchange) {
          byte[] body = exchange.getRequestURI().getPath().endsWith("/run")
              ? page(new ObjectMapper().readTree(exchange.getRequestBody())) : new byte[0];
          exchange.sendResponseHeaders(body.length == 0 ? 204 : 200, body.length == 0 ? -1 : body.length);
          if (body.length > 0) exchange.getResponseBody().write(body);
        }
      });
      server.start();
    }

    /** The result of the export script: the files after a path, with the size and the digest of the stored bytes. */
    private byte[] page(com.fasterxml.jackson.databind.JsonNode request) throws java.io.IOException {
      String repository = request.path("repositoryName").asText();
      List<Map<String, Object>> assets = files.keySet().stream().filter(key -> key.startsWith(repository + "/"))
          .map(key -> key.substring(repository.length() + 1))
          .filter(path -> path.compareTo(request.path("afterPath").asText()) > 0).sorted()
          .limit(request.path("pageSize").asInt())
          .map(path -> Map.<String, Object>of("path", path, "format", "yum", "size", get(repository, path).length,
              "sourceBlobRef", "blob", "attributes", attributes(repository, path)))
          .toList();
      var json = new ObjectMapper();
      return json.writeValueAsBytes(Map.of("result", json.writeValueAsString(Map.of("repositoryName", repository,
          "nextAfterPath", assets.isEmpty() ? "" : assets.getLast().get("path"),
          "complete", assets.size() < request.path("pageSize").asInt(), "assets", assets))));
    }

    private Map<String, Object> attributes(String repository, String path) {
      return Map.of("checksums", Map.of(
          "sha256", new String(checksum(".sha256", get(repository, path)), StandardCharsets.UTF_8)));
    }

    /** The response has other bytes than the stored file. */
    private void respond(String repository, String path, byte[] content) {
      responses.put(repository + "/" + path, content);
    }

    private String url() {
      return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    private void put(String repository, String path, byte[] content) {
      files.put(repository + "/" + path, content);
    }

    private byte[] get(String repository, String path) {
      return files.get(repository + "/" + path);
    }

    /** Reads the current content for the next request, then keeps the response until release. */
    private Hold hold(String repository, String path) {
      var hold = new Hold(new CountDownLatch(1), new CountDownLatch(1));
      assertNull(holds.put(repository + "/" + path, hold));
      return hold;
    }

    @Override
    public void close() {
      server.stop(0);
      executor.shutdownNow();
    }
  }
}
