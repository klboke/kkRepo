package com.github.klboke.kkrepo.server.repository;

import com.github.klboke.kkrepo.core.BlobStorage;
import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.persistence.jdbc.api.RepositoryIndexRebuildDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.RepositoryIndexRebuildDao.Claim;
import com.github.klboke.kkrepo.server.helm.HelmHostedService;
import com.github.klboke.kkrepo.server.helm.HelmGroupIndexCache;
import com.github.klboke.kkrepo.server.runtime.BlobStorageRegistry;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntimeRegistry;
import com.github.klboke.kkrepo.server.pypi.PypiHostedService;
import com.github.klboke.kkrepo.server.runtime.metrics.KkRepoMetrics;
import com.github.klboke.kkrepo.server.rubygems.RubygemsService;
import com.github.klboke.kkrepo.server.swift.SwiftComponentService;
import com.github.klboke.kkrepo.server.terraform.TerraformComponentService;
import com.github.klboke.kkrepo.server.yum.YumService;
import io.micrometer.core.instrument.Timer;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

@Component
class RepositoryIndexRebuildWorker {
  private static final Logger log = LoggerFactory.getLogger(RepositoryIndexRebuildWorker.class);

  private final RepositoryIndexRebuildDao dao;
  private final RepositoryRuntimeRegistry runtimeRegistry;
  private final BlobStorageRegistry blobStorageRegistry;
  private final HelmHostedService helmHostedService;
  private final HelmGroupIndexCache helmGroupIndexCache;
  private final PypiHostedService pypiHostedService;
  private final YumService yumService;
  private final RubygemsService rubygemsService;
  private final TerraformComponentService terraformComponentService;
  private final SwiftComponentService swiftComponentService;
  private final TransactionTemplate transactionTemplate;
  private final TransactionTemplate yumTransactionTemplate;
  private final KkRepoMetrics metrics;
  private final int batchSize;
  private final boolean enabled;
  // This flag only chooses which durable queue is claimed first; it is not correctness state.
  private final AtomicBoolean helmInvalidationsFirst = new AtomicBoolean(true);

  RepositoryIndexRebuildWorker(
      RepositoryIndexRebuildDao dao,
      RepositoryRuntimeRegistry runtimeRegistry,
      BlobStorageRegistry blobStorageRegistry,
      HelmHostedService helmHostedService,
      HelmGroupIndexCache helmGroupIndexCache,
      PypiHostedService pypiHostedService,
      YumService yumService,
      RubygemsService rubygemsService,
      TerraformComponentService terraformComponentService,
      SwiftComponentService swiftComponentService,
      PlatformTransactionManager transactionManager,
      @Value("${kkrepo.repository-index-rebuild.batch-size:16}") int batchSize,
      @Value("${kkrepo.repository-index-rebuild.enabled:true}") boolean enabled,
      KkRepoMetrics metrics) {
    this.dao = dao;
    this.runtimeRegistry = runtimeRegistry;
    this.blobStorageRegistry = blobStorageRegistry;
    this.helmHostedService = helmHostedService;
    this.helmGroupIndexCache = helmGroupIndexCache;
    this.pypiHostedService = pypiHostedService;
    this.yumService = yumService;
    this.rubygemsService = rubygemsService;
    this.terraformComponentService = terraformComponentService;
    this.swiftComponentService = swiftComponentService;
    this.transactionTemplate = new TransactionTemplate(transactionManager);
    this.yumTransactionTemplate = new TransactionTemplate(transactionManager);
    this.yumTransactionTemplate.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    this.metrics = metrics;
    this.batchSize = batchSize;
    this.enabled = enabled;
  }

  @Scheduled(fixedDelayString = "${kkrepo.repository-index-rebuild.poll-interval-ms:1000}")
  public void drain() {
    if (!enabled) return;
    Timer.Sample batchSample = metrics.startTimer();
    try {
      // A separate transaction reads the current catalog after taking repository locks. This
      // prevents full and per-directory publications from racing, including on MySQL's default RR.
      yumTransactionTemplate.executeWithoutResult(status -> runYumBatch());
      transactionTemplate.executeWithoutResult(status -> runBatch());
      metrics.recordWorkerBatch("repository_index_rebuild", "success", batchSample);
    } catch (RuntimeException e) {
      metrics.recordWorkerBatch("repository_index_rebuild", "error", batchSample);
      log.warn("repository index rebuild batch failed; will retry next cycle", e);
    }
  }

  private void runBatch() {
    boolean helmFirst = claimHelmInvalidationsFirst();
    List<Claim> claims = helmFirst
        ? new ArrayList<>(dao.claimHelmGroupInvalidations(batchSize))
        : new ArrayList<>(dao.claim(batchSize));
    int remaining = batchSize - claims.size();
    if (remaining > 0) {
      claims.addAll(helmFirst
          ? dao.claim(remaining)
          : dao.claimHelmGroupInvalidations(remaining));
    }
    processClaims(claims);
  }

  private void runYumBatch() {
    List<Claim> claims = dao.claimYum(batchSize);
    Set<Long> fullRebuilds = claims.stream()
        .filter(claim -> claim.scopeKey() == null || claim.scopeKey().isEmpty())
        .map(Claim::repositoryId).collect(Collectors.toSet());
    // Full repairs cover the directory markers claimed in this transaction. If publication fails,
    // its full marker is retried; rollback restores every claimed marker.
    processClaims(claims.stream().filter(claim -> !fullRebuilds.contains(claim.repositoryId())
        || claim.scopeKey() == null || claim.scopeKey().isEmpty()).toList());
  }

  private void processClaims(List<Claim> claims) {
    if (claims.isEmpty()) return;
    metrics.incrementWorkerItems("repository_index_rebuild", "claim", "claimed", claims.size());
    for (Claim claim : claims) {
      Timer.Sample itemSample = metrics.startTimer();
      String kind = claim.indexKind() == null ? "unknown" : claim.indexKind();
      try {
        execute(claim);
        metrics.recordWorkerItem("repository_index_rebuild", kind, "success", itemSample);
      } catch (RuntimeException e) {
        metrics.recordWorkerItem("repository_index_rebuild", kind, "error", itemSample);
        log.warn("repository index rebuild failed for repo={} kind={} scope={}",
            claim.repositoryId(), claim.indexKind(), claim.scopeKey(), e);
        dao.reenqueueFailure(claim, e);
      }
    }
  }

  private boolean claimHelmInvalidationsFirst() {
    while (true) {
      boolean current = helmInvalidationsFirst.get();
      if (helmInvalidationsFirst.compareAndSet(current, !current)) return current;
    }
  }

  private void execute(Claim claim) {
    if (RepositoryIndexRebuildDao.HELM_GROUP_INVALIDATION.equals(claim.indexKind())
        || RepositoryIndexRebuildDao.HELM_GROUP_CONTENT_INVALIDATION.equals(claim.indexKind())) {
      helmGroupIndexCache.retryInvalidation(claim.repositoryId(), claim.indexKind());
      return;
    }
    // A settings transaction can publish this marker before sibling catalog caches are invalidated.
    // Consume the durable configuration with the marker, never a node-local runtime snapshot.
    RepositoryRuntime runtime = runtimeRegistry.resolveFreshById(claim.repositoryId()).orElse(null);
    if (runtime == null) {
      return;
    }
    if (RepositoryIndexRebuildDao.TERRAFORM_COMPONENTS.equals(claim.indexKind())) {
      if (runtime.format() == RepositoryFormat.TERRAFORM) {
        terraformComponentService.rebuild(runtime);
      }
      return;
    }
    if (RepositoryIndexRebuildDao.SWIFT_COMPONENTS.equals(claim.indexKind())) {
      if (runtime.format() == RepositoryFormat.SWIFT) {
        swiftComponentService.rebuild(runtime);
      }
      return;
    }
    if (!runtime.isHosted() || runtime.blobStoreId() == null) {
      return;
    }
    switch (claim.indexKind()) {
      case RepositoryIndexRebuildDao.HELM_INDEX -> rebuildHelm(runtime);
      case RepositoryIndexRebuildDao.PYPI_ROOT -> rebuildPypiRoot(runtime);
      case RepositoryIndexRebuildDao.PYPI_PROJECT -> rebuildPypiProject(runtime, claim.scopeKey());
      case RepositoryIndexRebuildDao.YUM_METADATA -> rebuildYum(runtime, claim.scopeKey());
      case RepositoryIndexRebuildDao.RUBYGEMS_METADATA -> rebuildRubygems(runtime);
      default -> log.warn("unknown repository index kind, dropping marker: {}", claim.indexKind());
    }
  }

  private void rebuildHelm(RepositoryRuntime runtime) {
    if (runtime.format() != RepositoryFormat.HELM) return;
    BlobStorage storage = blobStorageRegistry.forBlobStoreId(runtime.blobStoreId());
    helmHostedService.rebuildIndex(runtime, storage, runtime.blobStoreId(), "system", null);
  }

  private void rebuildPypiRoot(RepositoryRuntime runtime) {
    if (runtime.format() != RepositoryFormat.PYPI) return;
    BlobStorage storage = blobStorageRegistry.forBlobStoreId(runtime.blobStoreId());
    pypiHostedService.rebuildRootIndex(runtime, storage, runtime.blobStoreId(), "system", null);
  }

  private void rebuildPypiProject(RepositoryRuntime runtime, String scopeKey) {
    if (runtime.format() != RepositoryFormat.PYPI || scopeKey == null || scopeKey.isBlank()) return;
    BlobStorage storage = blobStorageRegistry.forBlobStoreId(runtime.blobStoreId());
    pypiHostedService.rebuildProjectIndex(runtime, storage, runtime.blobStoreId(), scopeKey, "system", null);
  }

  private void rebuildYum(RepositoryRuntime runtime, String scopeKey) {
    if (runtime.format() != RepositoryFormat.YUM) return;
    yumService.rebuildMetadata(runtime, scopeKey, "system", null);
  }

  private void rebuildRubygems(RepositoryRuntime runtime) {
    if (runtime.format() != RepositoryFormat.RUBYGEMS) return;
    rubygemsService.rebuildGeneratedMetadata(runtime);
  }
}
