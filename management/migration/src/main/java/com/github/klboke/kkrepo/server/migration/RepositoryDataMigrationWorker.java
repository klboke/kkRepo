package com.github.klboke.kkrepo.server.migration;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.security.EncryptionSecrets;
import com.github.klboke.kkrepo.core.security.SecretCipher;
import com.github.klboke.kkrepo.migration.nexus.NexusRestClient;
import com.github.klboke.kkrepo.migration.nexus.NexusRestClient.RepositoryAssetMetadata;
import com.github.klboke.kkrepo.migration.nexus.NexusRestClient.RepositoryAssetPage;
import com.github.klboke.kkrepo.persistence.jdbc.api.MigrationJobDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.RepositoryDataMigrationDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.RepositoryDataMigrationDao.AssetClaim;
import com.github.klboke.kkrepo.persistence.jdbc.api.RepositoryDataMigrationDao.ExpectedContent;
import com.github.klboke.kkrepo.persistence.jdbc.api.RepositoryDataMigrationDao.TargetAssetRef;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.MigrationJobRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.RepositoryDataMigrationAssetRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.RepositoryDataMigrationRepositoryRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.PersistenceHashes;
import com.github.klboke.kkrepo.protocol.maven.path.HashType;
import com.github.klboke.kkrepo.server.transaction.TransientTransactionRetry;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.io.InputStream;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.time.Instant;
import java.util.stream.Collectors;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@Component
class RepositoryDataMigrationWorker {
  private static final Logger log = LoggerFactory.getLogger(RepositoryDataMigrationWorker.class);
  private static final Pattern SHA256 = Pattern.compile("[0-9a-fA-F]{64}");
  private static final int DEFAULT_CONCURRENCY = 8;
  private static final int MAX_CONCURRENCY = 64;
  private static final int DISCOVERY_PAGES_PER_RUN = 100;
  private static final int MAX_ATTEMPTS = 5;
  static final int CLAIM_RETRY_SECONDS = 300;
  private static final int SOURCE_RECHECK_PAGE_SIZE = 100;
  private static final int YUM_DOCUMENTS_PER_REPAIR = 200;
  private static final int YUM_PATHS_PER_UPDATE = 500;
  private static final int YUM_UPDATE_ATTEMPTS = 10;

  private final ObjectMapper objectMapper;
  private final MigrationJobDao migrationJobDao;
  private final RepositoryDataMigrationDao migrationDao;
  private final RepositoryDataMigrationService migrationService;
  private final RepositoryDataMigrationWriter writer;
  private final TransactionTemplate transactionTemplate;
  private final TransientTransactionRetry transactionRetry;
  private final ExecutorService executor;
  private final ExecutorService triggerExecutor;
  // The value tells that a trigger arrived while the task was active.
  private final Map<String, Boolean> runningTriggers = new ConcurrentHashMap<>();

  RepositoryDataMigrationWorker(
      ObjectMapper objectMapper,
      MigrationJobDao migrationJobDao,
      RepositoryDataMigrationDao migrationDao,
      RepositoryDataMigrationService migrationService,
      RepositoryDataMigrationWriter writer,
      PlatformTransactionManager transactionManager,
      TransientTransactionRetry transactionRetry) {
    this.objectMapper = objectMapper;
    this.migrationJobDao = migrationJobDao;
    this.migrationDao = migrationDao;
    this.migrationService = migrationService;
    this.writer = writer;
    this.transactionTemplate = new TransactionTemplate(transactionManager);
    this.transactionRetry = transactionRetry;
    this.executor = Executors.newFixedThreadPool(MAX_CONCURRENCY, threadFactory("repository-data-migration-"));
    this.triggerExecutor = Executors.newCachedThreadPool(threadFactory("repository-data-migration-trigger-"));
  }

  void triggerMetadata(long migrationJobId) {
    trigger("metadata:" + migrationJobId, () -> { }, () -> {
      while (discoverOneRepository(migrationJobId)) {
        if (Thread.currentThread().isInterrupted()) {
          return;
        }
      }
      migrationService.refreshJobSummary(migrationJobId);
    });
  }

  void triggerPackages(long migrationJobId) {
    trigger("packages:" + migrationJobId, () -> reopenFinishedYumRepositories(migrationJobId),
        () -> runPackages(migrationJobId));
  }

  // The checksums are examined again. Until that is successful, the job must not show that it is finished.
  private void reopenFinishedYumRepositories(long migrationJobId) {
    boolean hostedYum = false;
    for (var repository : migrationDao.listRepositories(migrationJobId)) {
      if (isHostedYum(repository)) {
        migrationDao.reopenFinishedRepository(repository.id());
        hostedYum = true;
      }
    }
    // An earlier trigger can have opened a repository and then failed before it stored the status of the job.
    if (hostedYum) migrationService.refreshJobSummary(migrationJobId);
  }

  void runPackages(long migrationJobId) {
    runPackages(migrationJobId, TimeUnit.SECONDS.toNanos(CLAIM_RETRY_SECONDS / 3));
  }

  void runPackages(long migrationJobId, long heartbeatNanos) {
    int concurrency = packageConcurrency(migrationJobId);
    List<AssetClaim> first = claim(migrationJobId, concurrency);
    if (!first.isEmpty()) {
      SourceAccess source = sourceAccess(first.getFirst());
      try (NexusRestClient client = source.client()) {
        transfer(migrationJobId, concurrency, first, client, source.checksumValidation(), heartbeatNanos);
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        return;
      }
    }
    // A restart can fall between the last asset commit and the final progress
    // refresh. No new claim will arrive to finish such a repository.
    for (var repository : migrationDao.listRepositories(migrationJobId)) {
      if (isHostedYum(repository)) {
        try {
          verifyYumRepository(repository, heartbeatNanos);
        } catch (RuntimeException e) {
          // The repository is not finished. The next run examines it again, and the other repositories continue.
          log.warn("Cannot finish hosted Yum repository {}", repository.targetRepositoryName(), e);
        }
      } else if (RepositoryDataMigrationDao.REPOSITORY_MIGRATING.equals(repository.status())
          || RepositoryDataMigrationDao.REPOSITORY_READY.equals(repository.status())) {
        migrationDao.refreshRepositoryProgress(repository.id());
      }
    }
    migrationService.refreshJobSummary(migrationJobId);
  }

  /**
   * Runs {@code prepare} before this method returns, but only if the task is not already active. An active task runs
   * {@code prepare} and itself one more time, because it can be past the work that this trigger is for, such as the
   * files of Retry failed or a repository that it already finished.
   */
  private void trigger(String key, Runnable prepare, Runnable task) {
    if (runningTriggers.merge(key, false, (active, first) -> true)) {
      log.info("repository data migration trigger already running: {}", key);
      return;
    }
    try {
      prepare.run();
      triggerExecutor.submit(() -> {
        boolean ended = false;
        try {
          do {
            // The task also runs if prepare fails. It finishes the work that is open and stores the status of the job.
            if (runningTriggers.put(key, false)) runAndLogFailure(key, prepare);
            runAndLogFailure(key, task);
            ended = runningTriggers.remove(key, false);
          } while (!ended && !Thread.currentThread().isInterrupted());
        } finally {
          // After a normal end, the key can already belong to the next trigger.
          if (!ended) runningTriggers.remove(key);
        }
      });
    } catch (RuntimeException e) {
      runningTriggers.remove(key);
      throw e;
    }
  }

  private static void runAndLogFailure(String key, Runnable step) {
    try {
      step.run();
    } catch (RuntimeException e) {
      log.warn("repository data migration task {} failed", key, e);
    }
  }

  private boolean discoverOneRepository(Long migrationJobId) {
    RepositoryDataMigrationRepositoryRecord repositoryJob = transactionTemplate.execute(status ->
        migrationDao.claimRepositoryForDiscovery(migrationJobId, CLAIM_RETRY_SECONDS).orElse(null));
    if (repositoryJob == null) {
      return false;
    }
    MigrationJobRecord job = migrationJobDao.findById(repositoryJob.migrationJobId())
        .orElseThrow(() -> new IllegalStateException("migration job not found: " + repositoryJob.migrationJobId()));
    SourceAccess source = sourceAccess(job);
    String cursor = repositoryJob.cursorPath();
    Instant metadataSince = metadataSince(repositoryJob);
    int pages = 0;
    try (NexusRestClient client = source.client();
         NexusRestClient.RepositoryDataScriptSession script = client.openRepositoryDataScript()) {
      boolean complete;
      do {
        RepositoryAssetPage page = script.readPage(
            repositoryJob.sourceRepositoryName(),
            repositoryJob.format().id(),
            source.metadataEngine(),
            cursor,
            repositoryJob.pageSize(),
            metadataSince);
        complete = processDiscoveryPage(repositoryJob, page, metadataSince, cursor, pages + 1 == DISCOVERY_PAGES_PER_RUN);
        cursor = page.nextAfterPath();
        pages++;
      } while (!complete && pages < DISCOVERY_PAGES_PER_RUN);
      migrationService.refreshJobSummary(repositoryJob.migrationJobId());
      return true;
    } catch (Exception e) {
      log.warn("repository data discovery failed for repo={}", repositoryJob.sourceRepositoryName(), e);
      migrationDao.markDiscoveryFailure(repositoryJob.id(), cursor, errorSummary(e));
      migrationService.refreshJobSummary(repositoryJob.migrationJobId());
      return true;
    }
  }

  private boolean processDiscoveryPage(
      RepositoryDataMigrationRepositoryRecord repositoryJob,
      RepositoryAssetPage page,
      Instant metadataSince,
      String expectedCursor,
      boolean release) {
    List<RepositoryDataMigrationAssetRecord> records = page.assets().stream()
        .filter(asset -> changedSince(asset, metadataSince))
        .filter(asset -> RepositoryDataMigrationPaths.shouldDiscoverAsset(repositoryJob.format(), asset.path()))
        .filter(asset -> shouldMigrateSourceAsset(repositoryJob.format(), asset.path()))
        .map(asset -> assetRecord(repositoryJob, asset))
        .toList();
    boolean complete = page.complete();
    String nextCursor = page.nextAfterPath();
    if (!complete && (nextCursor == null || nextCursor.isEmpty() || nextCursor.equals(expectedCursor))) {
      throw new IllegalStateException("Incomplete Nexus asset page did not advance the cursor");
    }
    List<byte[]> immutablePaths = new ArrayList<>(records.size());
    Map<ByteBuffer, ExpectedContent> expected = new LinkedHashMap<>();
    Set<String> yumMetadata = new LinkedHashSet<>();
    boolean hostedYum = isHostedYum(repositoryJob);
    for (var record : records) {
      if (!RepositoryDataMigrationPaths.requiresRefresh(repositoryJob.format(), record.sourcePath())) {
        immutablePaths.add(record.sourcePathHash());
      } else if (hostedYum) {
        ExpectedContent content = yumBlobContent(record);
        if (content != null) {
          expected.put(ByteBuffer.wrap(record.sourcePathHash()), content);
          yumMetadata.add(record.sourcePath());
        }
      }
    }
    // Equal files can still be a pair that was copied while the source replaced it. Import one file of the pair
    // again, so that the package run repairs the checksum.
    for (var outdated : writer.findOutdatedYumChecksums(repositoryJob.targetRepositoryId(), yumMetadata)) {
      String path = yumFileToImport(outdated.checksum().path(), yumMetadata);
      expected.remove(ByteBuffer.wrap(PersistenceHashes.pathHash(path)));
    }
    boolean stored = transactionRetry.execute("Store discovery page for " + repositoryJob.sourceRepositoryName(), () -> {
      long target = repositoryJob.targetRepositoryId();
      Map<ByteBuffer, TargetAssetRef> existingTargets = migrationDao.findTargetAssetsByPathHash(target, immutablePaths);
      if (!expected.isEmpty()) {
        existingTargets = new HashMap<>(existingTargets);
        existingTargets.putAll(migrationDao.findMatchingTargetAssets(target, expected));
      }
      return migrationDao.storeDiscoveryPage(repositoryJob.id(), expectedCursor, nextCursor,
          complete, release, records, existingTargets);
    });
    if (!page.warnings().isEmpty()) {
      log.warn("repository data discovery warnings for repo={}: {}",
          repositoryJob.sourceRepositoryName(), page.warnings());
    }
    return complete || !stored;
  }

  private static ExpectedContent yumBlobContent(RepositoryDataMigrationAssetRecord record) {
    String digest = blobSha256(record);
    return digest == null || record.sourceBlobRef() == null || record.size() == null || record.size() < 0
        ? null : new ExpectedContent(digest, record.size());
  }

  // Hosted Yum serves the stored bytes. Only trust the asset blob's own checksum,
  // never a package digest nested in component attributes or protocol metadata.
  static String blobSha256(RepositoryDataMigrationAssetRecord record) {
    if (!(record.metadata().get("attributes") instanceof Map<?, ?> attributes)) return null;
    // OrientDB exports checksum, the datastore exporter supplies checksums.
    Object raw = attributes.containsKey("checksums") ? attributes.get("checksums") : attributes.get("checksum");
    if (!(raw instanceof Map<?, ?> checksums)) return null;
    String digest = null;
    for (var entry : checksums.entrySet()) {
      String key = String.valueOf(entry.getKey());
      if (!"sha256".equalsIgnoreCase(key) && !"sha-256".equalsIgnoreCase(key)) continue;
      if (!(entry.getValue() instanceof String value) || !SHA256.matcher(value).matches()
          || (digest != null && !digest.equalsIgnoreCase(value))) {
        return null;
      }
      digest = value;
    }
    return digest;
  }

  private List<AssetClaim> claim(long jobId, int limit) {
    return transactionTemplate.execute(status ->
        migrationDao.claimAssetsForMigration(jobId, limit, MAX_ATTEMPTS, CLAIM_RETRY_SECONDS));
  }

  /** Does not finish hosted Yum repositories, because their checksum repair must not delay the renewal of claims. */
  private void transfer(long jobId, int width, List<AssetClaim> next,
      NexusRestClient client, boolean checksumValidation, long heartbeatNanos) throws InterruptedException {
    var completions = new ExecutorCompletionService<Void>(executor);
    Map<Future<Void>, AssetClaim> active = new HashMap<>();
    Set<Long> changed = new LinkedHashSet<>();
    Set<Long> hostedYum = migrationDao.listRepositories(jobId).stream()
        .filter(RepositoryDataMigrationWorker::isHostedYum)
        .map(RepositoryDataMigrationRepositoryRecord::id).collect(Collectors.toSet());
    int completed = 0;
    long heartbeat = System.nanoTime() + heartbeatNanos;
    try {
      while (true) {
        for (AssetClaim asset : next) {
          Future<Void> future = completions.submit(() -> migrateOne(asset, client, checksumValidation), null);
          active.put(future, asset);
        }
        next = List.of();
        if (active.isEmpty()) break;

        long wait = heartbeat - System.nanoTime();
        if (wait <= 0) {
          migrationDao.renewAssetClaims(active.values());
          heartbeat = System.nanoTime() + heartbeatNanos;
          continue;
        }
        Future<Void> finished = completions.poll(wait, TimeUnit.NANOSECONDS);
        if (finished == null) continue;
        AssetClaim asset = active.remove(finished);
        try {
          finished.get();
        } catch (ExecutionException failure) {
          log.warn("Failed to record migration result for asset {}", asset.asset().id(), failure.getCause());
        }
        long repositoryJobId = asset.asset().repositoryJobId();
        if (!hostedYum.contains(repositoryJobId)) changed.add(repositoryJobId);
        if (++completed == width) {
          changed.forEach(migrationDao::refreshRepositoryProgress);
          changed.clear();
          migrationService.refreshJobSummary(jobId);
          completed = 0;
        }
        // Bound claimed work to available slots. Refill half a window at a time,
        // preserving strict serial processing when the format requires width one.
        if (active.size() == width / 2 || active.isEmpty()) {
          next = claim(jobId, width - active.size());
        }
      }
      changed.forEach(migrationDao::refreshRepositoryProgress);
    } finally {
      active.keySet().forEach(task -> task.cancel(true));
    }
  }

  /**
   * One worker does the final check, after all files are imported, and only its owner changes the result. The check
   * runs in another thread, so that a slow storage does not delay the renewal of its lease.
   */
  private void verifyYumRepository(RepositoryDataMigrationRepositoryRecord job, long heartbeatNanos) {
    // An interrupted worker cannot do the check. Leave it to another one.
    if (Thread.currentThread().isInterrupted()) return;
    Instant claimedAt = transactionRetry.retryTransaction("Start the final check of " + job.targetRepositoryName(),
        () -> migrationDao.claimVerification(job.id(), CLAIM_RETRY_SECONDS)).orElse(null);
    if (claimedAt == null) return;
    // A check that stops does not lose the files that it already found.
    Map<String, String> failedFiles = new ConcurrentHashMap<>();
    String error = null;
    Future<String> check = null;
    try {
      // The downloads of all jobs can use each thread of the other executor.
      check = triggerExecutor.submit(() -> repairYumChecksums(job, failedFiles));
      for (boolean running = true; running; ) {
        try {
          error = check.get(heartbeatNanos, TimeUnit.NANOSECONDS);
          running = false;
        } catch (TimeoutException e) {
          Instant renewed = migrationDao.renewVerification(job.id(), claimedAt).orElse(null);
          if (renewed == null) {
            log.info("The final check of {} stops, because its lease has another owner or none", job.targetRepositoryName());
            return;
          }
          claimedAt = renewed;
        }
      }
    } catch (ExecutionException e) {
      log.warn("The final check of {} failed", job.targetRepositoryName(), e.getCause());
      error = errorSummary(e.getCause());
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      error = "The final check was interrupted";
    } catch (RuntimeException e) {
      log.warn("Cannot continue the final check of {}", job.targetRepositoryName(), e);
      error = errorSummary(e);
    } finally {
      if (check != null) check.cancel(true);
    }
    try {
      endVerification(job, claimedAt, failedFiles, error);
    } catch (RuntimeException e) {
      if (error == null) endVerification(job, claimedAt, failedFiles, errorSummary(e));
      throw e;
    }
  }

  private void endVerification(RepositoryDataMigrationRepositoryRecord job, Instant claimedAt,
      Map<String, String> failedFiles, String error) {
    Map<String, String> files = Map.copyOf(failedFiles);
    boolean ended = transactionRetry.retryTransaction("End the final check of " + job.targetRepositoryName(),
        () -> migrationDao.endVerification(job.id(), claimedAt, files, error));
    if (!ended) log.info("The result of an old final check of {} is ignored", job.targetRepositoryName());
  }

  /**
   * The final check of a hosted Yum repository. A file that cannot be repaired is a failed asset.
   *
   * @return the error that prevents the end of the repository, or null
   */
  private String repairYumChecksums(RepositoryDataMigrationRepositoryRecord job, Map<String, String> failedFiles) {
    List<RuntimeException> failures = new ArrayList<>();
    List<String> paths = migrationDao.listYumMavenMetadataPaths(job.id());
    List<String> documents = paths.stream().map(RepositoryDataMigrationPaths::yumMavenMetadataDocument)
        .filter(Objects::nonNull).distinct().toList();
    Set<String> files = new HashSet<>(paths);
    for (int i = 0; i < documents.size(); i += YUM_DOCUMENTS_PER_REPAIR) {
      List<String> group = documents.subList(i, Math.min(i + YUM_DOCUMENTS_PER_REPAIR, documents.size()));
      try {
        writer.repairYumChecksums(job.targetRepositoryId(), group, (path, result) ->
                migrationDao.retargetMigratedAsset(job.id(), path, result.componentId(), result.assetId(), result.assetBlobId()))
            .forEach((path, failure) -> failYumFile(job, path, files, failure, failedFiles));
      } catch (RuntimeException e) {
        // The files of this group can be correct. Examine the other groups, but do not finish the repository.
        log.warn("Cannot examine {} Yum documents from {} of repo={}", group.size(), group.getFirst(), job.targetRepositoryName(), e);
        failures.add(e);
      }
    }
    // An overlapping job can replace a file of this job, also after this job repaired it. An update that waited for
    // another replica can write the reference that it read before. Thus the last update must find nothing to change.
    // If other jobs do not stop, the repository is not finished, and the next run examines it again.
    for (int i = 0; i < paths.size(); i += YUM_PATHS_PER_UPDATE) {
      List<String> group = paths.subList(i, Math.min(i + YUM_PATHS_PER_UPDATE, paths.size()));
      int changed = 1;
      try {
        for (int attempt = 0; changed > 0 && attempt < YUM_UPDATE_ATTEMPTS; attempt++) {
          changed = transactionRetry.retryTransaction("Update migrated Yum metadata of " + job.targetRepositoryName(),
              () -> migrationDao.retargetYumMavenMetadata(job.id(), group));
        }
      } catch (RuntimeException e) {
        // Do not lose the files that cannot be repaired.
        log.warn("Cannot update the migrated Yum metadata of {}", job.targetRepositoryName(), e);
        failures.add(e);
        break;
      }
      if (changed > 0) {
        failures.add(new IllegalStateException("Another job continues to replace Yum metadata of "
            + job.targetRepositoryName() + ". When that job is finished, click Sync packages again"));
      }
    }
    return failures.isEmpty() ? null : errorSummary(failures.getFirst());
  }

  private void failYumFile(RepositoryDataMigrationRepositoryRecord job, String path, Set<String> files,
      Exception failure, Map<String, String> failedFiles) {
    String file = yumFileToImport(path, files);
    // A retry imports only a file of the job. It cannot restore a file that only the target has.
    String error = (file.equals(path) ? "" : path + " is not a file of this job. If Retry failed does not repair it,"
        + " restore its content on the target or remove it. ") + errorSummary(failure);
    log.warn("Yum checksum repair failed for repo={} failed asset={}: {}", job.targetRepositoryName(), file, error, failure);
    failedFiles.putIfAbsent(file, error);
  }

  // The target can have more files than the source. Then another file of the same document is imported again.
  private static String yumFileToImport(String path, Set<String> files) {
    String document = RepositoryDataMigrationPaths.yumMavenMetadataDocument(path);
    return Stream.concat(Stream.of(path, document), Stream.of(HashType.values()).map(type -> document + "." + type.ext()))
        .filter(files::contains).findFirst().orElseThrow();
  }

  private static boolean isHostedYum(RepositoryDataMigrationRepositoryRecord job) {
    return job.format() == RepositoryFormat.YUM && "HOSTED".equalsIgnoreCase(optionString(job, "sourceType"));
  }

  private void migrateOne(AssetClaim claim, NexusRestClient client, boolean checksumValidation) {
    try {
      if (!shouldMigrateSourceAsset(claim.repositoryFormat(), claim.asset().sourcePath())) {
        recordCompletion(claim, () -> migrationDao.markAssetMigrated(claim, null, null, null));
        return;
      }
      RepositoryDataMigrationWriter.WriteResult result = downloadAndWrite(claim, client, checksumValidation);
      if (!isYumMavenMetadata(claim)) {
        recordCompletion(claim, () -> migrationDao.markAssetMigrated(claim,
            result.componentId(),
            result.assetId(),
            result.assetBlobId()));
      }
    } catch (Exception e) {
      log.warn("repository data asset migration failed for repo={} path={}",
          claim.sourceRepositoryName(), claim.asset().sourcePath(), e);
      recordCompletion(claim, () -> migrationDao.markAssetFailed(claim, MAX_ATTEMPTS, errorSummary(e)));
    }
  }

  // The file is already stored. A deadlock on its foreign keys must not send the item back to the queue,
  // where it stays until its lease expires and nothing starts the job again.
  private void recordCompletion(AssetClaim claim, Runnable update) {
    transactionRetry.retryTransaction("Record migration result for asset " + claim.asset().id(), () -> {
      update.run();
      return null;
    });
  }

  // The file and its result are stored together. If the claim expired, another worker imported this file, and the final
  // check can be finished. Then this older file must not replace it.
  private void completeYumMetadata(AssetClaim claim, RepositoryDataMigrationWriter.WriteResult result) {
    if (!migrationDao.markAssetMigrated(claim, result.componentId(), result.assetId(), result.assetBlobId())) {
      throw new IllegalStateException("The claim on " + claim.asset().sourcePath()
          + " expired and has another owner. The downloaded file is not stored");
    }
  }

  private static boolean isYumMavenMetadata(AssetClaim claim) {
    return claim.repositoryFormat() == RepositoryFormat.YUM
        && RepositoryDataMigrationPaths.yumMavenMetadataDocument(claim.asset().sourcePath()) != null;
  }

  private RepositoryDataMigrationWriter.WriteResult downloadAndWrite(
      AssetClaim claim, NexusRestClient client, boolean checksumValidation) throws IOException, InterruptedException {
    boolean packument = RepositoryDataMigrationPaths.requiresRefresh(
        claim.repositoryFormat(), claim.asset().sourcePath());
    RepositoryDataMigrationAssetRecord asset = claim.asset();
    for (int attempt = 1; ; attempt++) {
      var expected = packument
          ? writer.captureNpmPackument(claim.targetRepositoryId(), claim.asset().sourcePath()) : null;
      HttpResponse<InputStream> response = client.getRepositoryAsset(
          claim.sourceRepositoryName(), claim.asset().sourcePath());
      try (InputStream body = response.body()) {
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
          throw new IOException("Source asset returned HTTP " + response.statusCode()
              + " for " + claim.sourceRepositoryName() + "/" + claim.asset().sourcePath());
        }
        String contentType = response.headers().firstValue("Content-Type").orElse(claim.asset().contentType());
        boolean validateSize = checksumValidation && shouldValidateDownloadedSize(claim);
        if (isYumMavenMetadata(claim)) {
          return writer.write(claim.targetRepositoryId(), asset, body, contentType, validateSize, expected,
              result -> completeYumMetadata(claim, result));
        }
        if (packument) {
          return writer.write(claim.targetRepositoryId(), asset, body, contentType, validateSize, expected);
        }
        return writer.write(claim.targetRepositoryId(), claim.asset(), body, contentType, validateSize);
      } catch (RepositoryDataMigrationWriter.StaleNpmPackumentException stale) {
        if (attempt >= MAX_ATTEMPTS) throw stale;
      } catch (RepositoryDataMigrationWriter.YumDocumentMismatchException mismatch) {
        // The source can publish a new document after discovery. Download it again only if the source has one.
        if (attempt >= MAX_ATTEMPTS) throw mismatch;
        RepositoryDataMigrationAssetRecord current = currentSourceAsset(claim, client, mismatch);
        if (sameContent(asset, current)) throw mismatch.because("The source has no newer file");
        asset = current;
      }
    }
  }

  private RepositoryDataMigrationAssetRecord currentSourceAsset(AssetClaim claim, NexusRestClient client,
      RepositoryDataMigrationWriter.YumDocumentMismatchException mismatch) throws InterruptedException {
    String path = claim.asset().sourcePath();
    // A page contains the paths after its cursor. A path without its last character is always before the path.
    String prefix = path.substring(0, path.length() - 1);
    String cursor = prefix;
    var job = migrationDao.findRepositoryJob(claim.asset().repositoryJobId()).orElseThrow(() -> mismatch);
    RepositoryDataMigrationAssetRecord current = null;
    try (var script = client.openRepositoryDataScript()) {
      while (current == null) {
        RepositoryAssetPage page = script.readPage(claim.sourceRepositoryName(), claim.repositoryFormat().id(),
            metadataEngine(claim.jobOptions()), cursor, SOURCE_RECHECK_PAGE_SIZE, null);
        for (var asset : page.assets()) {
          if (path.equals(asset.path())) current = assetRecord(job, asset);
        }
        String next = page.nextAfterPath();
        // The paths with the same prefix follow each other. Do not read the remaining repository.
        if (current == null
            && (page.complete() || next == null || next.equals(cursor) || !next.startsWith(prefix))) {
          throw mismatch.because("The source does not list this file"
              + (page.warnings().isEmpty() ? "" : ": " + page.warnings()));
        }
        cursor = next;
      }
    } catch (IOException e) {
      // The answer of the source is valid also if only the removal of the script failed.
      if (current == null) throw mismatch.because("Cannot read the source metadata again: " + errorSummary(e));
      log.warn("Cannot remove the export script after a recheck of {}", path, e);
    }
    return current;
  }

  private static boolean sameContent(RepositoryDataMigrationAssetRecord known, RepositoryDataMigrationAssetRecord current) {
    // A size or a digest that the source does not give any more is not a new document.
    String digest = blobSha256(current);
    return (current.size() == null || current.size().equals(known.size()))
        && (digest == null || digest.equalsIgnoreCase(blobSha256(known)));
  }

  private int packageConcurrency(Long migrationJobId) {
    if (migrationJobId == null) {
      return DEFAULT_CONCURRENCY;
    }
    if (migrationDao.listRepositories(migrationJobId).stream()
        .anyMatch(repository -> repository.format() == RepositoryFormat.CONAN)) {
      // Conan manifests are the publication barrier. Source paths are discovered in lexical
      // order, so one worker preserves files-before-manifest while durable upload sessions make
      // restart/resume safe.
      return 1;
    }
    return migrationJobDao.findById(migrationJobId)
        .map(job -> intOption(job.options().get("concurrency"), DEFAULT_CONCURRENCY, 1, MAX_CONCURRENCY))
        .orElse(DEFAULT_CONCURRENCY);
  }

  static boolean shouldValidateDownloadedSize(AssetClaim claim) {
    if (claim.repositoryFormat() == RepositoryFormat.NPM
        && !claim.asset().sourcePath().toLowerCase().endsWith(".tgz")) {
      return false;
    }
    if (claim.repositoryFormat() == RepositoryFormat.COMPOSER
        && isComposerRootMetadata(claim.asset().sourcePath())) {
      // Nexus stores the upstream packages.json blob, but serves a generated capability document
      // whose metadata-url points back to the Nexus repository. The public representation is the
      // content kkrepo must migrate, so its length is intentionally different from blob_size.
      return false;
    }
    if (claim.repositoryFormat() == RepositoryFormat.RUBYGEMS
        && isRubygemsDependencyIndex(claim.asset().sourcePath())) {
      return false;
    }
    return true;
  }

  private static boolean isComposerRootMetadata(String path) {
    if (path == null) {
      return false;
    }
    String normalized = path.trim();
    while (normalized.startsWith("/")) {
      normalized = normalized.substring(1);
    }
    return "packages.json".equals(normalized);
  }

  static boolean shouldMigrateSourceAsset(RepositoryFormat format, String path) {
    if (format == RepositoryFormat.CARGO && isCargoDynamicConfig(path)) {
      return false;
    }
    if ((format == RepositoryFormat.PUB || format == RepositoryFormat.TERRAFORM
        || format == RepositoryFormat.SWIFT || format == RepositoryFormat.ANSIBLEGALAXY
        || format == RepositoryFormat.CONDA || format == RepositoryFormat.APT
        || format == RepositoryFormat.ALPINE
        || format == RepositoryFormat.R
        || format == RepositoryFormat.HUGGINGFACE
        || format == RepositoryFormat.CONAN)
        && !RepositoryDataMigrationPaths.shouldDiscoverAsset(format, path)) {
      return false;
    }
    return true;
  }

  private static boolean isCargoDynamicConfig(String path) {
    if (path == null) {
      return false;
    }
    String normalized = path.trim();
    while (normalized.startsWith("/")) {
      normalized = normalized.substring(1);
    }
    return "config.json".equals(normalized);
  }

  private static boolean isRubygemsDependencyIndex(String path) {
    if (path == null) {
      return false;
    }
    String normalized = path.trim();
    while (normalized.startsWith("/")) {
      normalized = normalized.substring(1);
    }
    return normalized.startsWith("dependencies/") && normalized.endsWith(".ruby");
  }

  private static boolean changedSince(RepositoryAssetMetadata asset, Instant since) {
    if (since == null) {
      return true;
    }
    Instant blobUpdated = instant(asset.blobUpdated());
    if (blobUpdated != null && !blobUpdated.isBefore(since)) {
      return true;
    }
    Instant blobCreated = instant(asset.blobCreated());
    if (blobCreated != null && !blobCreated.isBefore(since)) {
      return true;
    }
    if (blobUpdated == null && blobCreated == null) {
      Instant lastUpdated = instant(asset.lastUpdated());
      return lastUpdated != null && !lastUpdated.isBefore(since);
    }
    return false;
  }

  private SourceAccess sourceAccess(MigrationJobRecord job) {
    return sourceAccess(job.options(), job.sourceDataPath());
  }

  private SourceAccess sourceAccess(AssetClaim claim) {
    return sourceAccess(claim.jobOptions(), claim.sourceBaseUrl());
  }

  private SourceAccess sourceAccess(Map<String, Object> options, String fallbackBaseUrl) {
    String sourceBaseUrl = firstNonBlank(string(options.get("sourceBaseUrl")), fallbackBaseUrl);
    String sourceUsername = string(options.get("sourceUsername"));
    String encryptedPassword = string(options.get("sourcePassword"));
    String sourcePassword = new SecretCipher(EncryptionSecrets.credentialSecret()).decrypt(encryptedPassword);
    boolean checksumValidation = bool(options.get("checksumValidation"), true);
    return new SourceAccess(
        new NexusRestClient(sourceBaseUrl, sourceUsername, sourcePassword, objectMapper),
        metadataEngine(options),
        checksumValidation);
  }

  private static String metadataEngine(Map<String, Object> options) {
    if (options == null) {
      return "UNKNOWN";
    }
    Object sourceProfile = options.get("sourceProfile");
    if (sourceProfile instanceof Map<?, ?> profile) {
      Object engine = profile.get("metadataEngine");
      if (engine != null && !String.valueOf(engine).isBlank()) {
        return String.valueOf(engine);
      }
    }
    Object migrationPlan = options.get("migrationPlan");
    if (migrationPlan instanceof Map<?, ?> plan) {
      Object adapter = plan.get("adapter");
      if (adapter != null) {
        String value = String.valueOf(adapter);
        if (value.contains("OrientDb")) {
          return "ORIENTDB";
        }
        if (value.contains("DatastoreH2")) {
          return "DATASTORE_H2";
        }
        if (value.contains("DatastorePostgresql")) {
          return "DATASTORE_POSTGRESQL";
        }
      }
    }
    return "UNKNOWN";
  }

  private static RepositoryDataMigrationAssetRecord assetRecord(
      RepositoryDataMigrationRepositoryRecord repositoryJob,
      RepositoryAssetMetadata source) {
    Map<String, Object> metadata = metadata(repositoryJob, source);
    return new RepositoryDataMigrationAssetRecord(
        null,
        repositoryJob.id(),
        source.assetId(),
        source.componentId(),
        source.path(),
        PersistenceHashes.pathHash(source.path()),
        repositoryJob.format(),
        blankToNull(source.namespace()),
        blankToNull(source.name()),
        blankToNull(source.version()),
        blankToNull(source.assetKind()),
        blankToNull(source.contentType()),
        source.size(),
        blankToNull(source.sourceBlobRef()),
        instant(source.lastUpdated()),
        instant(source.lastDownloaded()),
        instant(source.blobCreated()),
        instant(source.blobUpdated()),
        blankToNull(source.createdBy()),
        blankToNull(source.createdByIp()),
        RepositoryDataMigrationDao.ASSET_PENDING,
        0,
        null,
        null,
        null,
        null,
        null,
        null,
        metadata,
        null);
  }

  private static Map<String, Object> metadata(
      RepositoryDataMigrationRepositoryRecord repositoryJob,
      RepositoryAssetMetadata source) {
    LinkedHashMap<String, Object> metadata = new LinkedHashMap<>();
    putIfPresent(metadata, "repositoryName", source.repositoryName());
    putIfPresent(metadata, "format", source.format());
    putIfPresent(metadata, "migrationMode", optionString(repositoryJob, "migrationMode"));
    putIfPresent(metadata, "sourceRepositoryType", optionString(repositoryJob, "sourceType"));
    putIfPresent(metadata, "targetRepositoryType", optionString(repositoryJob, "targetType"));
    putIfPresent(metadata, "attributes", source.attributes());
    putIfPresent(metadata, "componentAttributes", source.componentAttributes());
    return Map.copyOf(metadata);
  }

  private static Instant metadataSince(RepositoryDataMigrationRepositoryRecord repositoryJob) {
    return instant(optionString(repositoryJob, "metadataSince"));
  }

  private static String optionString(RepositoryDataMigrationRepositoryRecord repositoryJob, String key) {
    if (repositoryJob == null || repositoryJob.options() == null) {
      return null;
    }
    Object value = repositoryJob.options().get(key);
    if (value == null) {
      return null;
    }
    String text = value.toString().trim();
    return text.isEmpty() ? null : text;
  }

  private static Instant instant(String value) {
    if (value == null || value.isBlank()) {
      return null;
    }
    try {
      return Instant.parse(value);
    } catch (RuntimeException e) {
      return null;
    }
  }

  private ThreadFactory threadFactory(String prefix) {
    AtomicInteger counter = new AtomicInteger();
    return task -> {
      Thread thread = new Thread(task, prefix + counter.incrementAndGet());
      thread.setDaemon(true);
      return thread;
    };
  }

  @PreDestroy
  void shutdown() {
    triggerExecutor.shutdown();
    executor.shutdown();
    try {
      if (!triggerExecutor.awaitTermination(10, TimeUnit.SECONDS)) {
        triggerExecutor.shutdownNow();
      }
      if (!executor.awaitTermination(10, TimeUnit.SECONDS)) {
        executor.shutdownNow();
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      triggerExecutor.shutdownNow();
      executor.shutdownNow();
    }
  }

  private static boolean bool(Object value, boolean fallback) {
    if (value == null) {
      return fallback;
    }
    if (value instanceof Boolean bool) {
      return bool;
    }
    return Boolean.parseBoolean(String.valueOf(value));
  }

  private static int intOption(Object value, int fallback, int min, int max) {
    if (value == null) {
      return fallback;
    }
    try {
      int parsed = value instanceof Number number
          ? number.intValue()
          : Integer.parseInt(String.valueOf(value).trim());
      return Math.max(min, Math.min(max, parsed));
    } catch (RuntimeException e) {
      return fallback;
    }
  }

  private static String firstNonBlank(String value, String fallback) {
    return value == null || value.isBlank() ? fallback : value;
  }

  private static String blankToNull(String value) {
    return value == null || value.isBlank() ? null : value;
  }

  private static String string(Object value) {
    if (value == null) {
      return null;
    }
    String text = String.valueOf(value).trim();
    return text.isEmpty() ? null : text;
  }

  private static void putIfPresent(Map<String, Object> target, String key, Object value) {
    if (value != null) {
      target.put(key, value);
    }
  }

  private static String errorSummary(Throwable error) {
    if (error == null) {
      return "";
    }
    String message = error.getMessage();
    return error.getClass().getSimpleName() + (message == null || message.isBlank() ? "" : ": " + message);
  }

  private record SourceAccess(NexusRestClient client, String metadataEngine, boolean checksumValidation) {
  }

}
