package com.github.klboke.kkrepo.server.repository;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.github.klboke.kkrepo.core.BlobStorage;
import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.persistence.jdbc.api.RepositoryIndexRebuildDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.RepositoryDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.RepositoryRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.RepositoryIndexRebuildDao.Claim;
import com.github.klboke.kkrepo.server.helm.HelmHostedService;
import com.github.klboke.kkrepo.server.helm.HelmGroupIndexCache;
import com.github.klboke.kkrepo.server.runtime.BlobStorageRegistry;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntimeRegistry;
import com.github.klboke.kkrepo.server.runtime.metrics.KkRepoMetrics;
import com.github.klboke.kkrepo.server.pypi.PypiHostedService;
import com.github.klboke.kkrepo.server.rubygems.RubygemsService;
import com.github.klboke.kkrepo.server.swift.SwiftComponentService;
import com.github.klboke.kkrepo.server.terraform.TerraformComponentService;
import com.github.klboke.kkrepo.server.yum.YumService;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;

class RepositoryIndexRebuildWorkerTest {

  @Test
  void disabledWorkerDoesNotClaimMarkers() {
    RepositoryIndexRebuildDao dao = mock(RepositoryIndexRebuildDao.class);

    worker(
        dao,
        mock(RepositoryRuntimeRegistry.class),
        mock(BlobStorageRegistry.class),
        mock(HelmHostedService.class),
        mock(PypiHostedService.class),
        mock(YumService.class),
        mock(RubygemsService.class),
        false).drain();

    verifyNoInteractions(dao);
  }

  @Test
  void dispatchesSupportedHostedIndexKinds() {
    RepositoryIndexRebuildDao dao = mock(RepositoryIndexRebuildDao.class);
    RepositoryRuntimeRegistry runtimes = mock(RepositoryRuntimeRegistry.class);
    BlobStorageRegistry storages = mock(BlobStorageRegistry.class);
    HelmHostedService helm = mock(HelmHostedService.class);
    PypiHostedService pypi = mock(PypiHostedService.class);
    YumService yum = mock(YumService.class);
    RubygemsService rubygems = mock(RubygemsService.class);
    BlobStorage storage = mock(BlobStorage.class);
    RepositoryRuntime helmRuntime = runtime(1L, RepositoryFormat.HELM, 7L);
    RepositoryRuntime pypiRuntime = runtime(2L, RepositoryFormat.PYPI, 7L);
    RepositoryRuntime yumRuntime = runtime(3L, RepositoryFormat.YUM, 7L);
    RepositoryRuntime rubygemsRuntime = runtime(4L, RepositoryFormat.RUBYGEMS, 7L);
    Instant now = Instant.now();
    when(dao.claim(8)).thenReturn(List.of(
        claim(1L, RepositoryIndexRebuildDao.HELM_INDEX, null, now),
        claim(2L, RepositoryIndexRebuildDao.PYPI_ROOT, null, now),
        claim(2L, RepositoryIndexRebuildDao.PYPI_PROJECT, "demo", now),
        claim(3L, RepositoryIndexRebuildDao.YUM_METADATA, null, now),
        claim(4L, RepositoryIndexRebuildDao.RUBYGEMS_METADATA, null, now)));
    when(runtimes.resolveFreshById(1L)).thenReturn(Optional.of(helmRuntime));
    when(runtimes.resolveFreshById(2L)).thenReturn(Optional.of(pypiRuntime));
    when(runtimes.resolveFreshById(3L)).thenReturn(Optional.of(yumRuntime));
    when(runtimes.resolveFreshById(4L)).thenReturn(Optional.of(rubygemsRuntime));
    when(storages.forBlobStoreId(7L)).thenReturn(storage);

    worker(dao, runtimes, storages, helm, pypi, yum, rubygems, true).drain();

    verify(helm).rebuildIndex(helmRuntime, storage, 7L, "system", null);
    verify(pypi).rebuildRootIndex(pypiRuntime, storage, 7L, "system", null);
    verify(pypi).rebuildProjectIndex(pypiRuntime, storage, 7L, "demo", "system", null);
    verify(yum).rebuildMetadata(yumRuntime, null, "system", null);
    verify(rubygems).rebuildGeneratedMetadata(rubygemsRuntime);
  }

  @Test
  void fullYumRepairCoversCoClaimedDirectoryMarkers() {
    RepositoryIndexRebuildDao queue = mock(RepositoryIndexRebuildDao.class);
    RepositoryRuntimeRegistry runtimes = mock(RepositoryRuntimeRegistry.class);
    RepositoryRuntime runtime = runtime(11L, RepositoryFormat.YUM, 7L);
    when(runtimes.resolveFreshById(11L)).thenReturn(Optional.of(runtime));
    when(queue.claimYum(8)).thenReturn(List.of(
        claim(11L, RepositoryIndexRebuildDao.YUM_METADATA, "", Instant.now()),
        claim(11L, RepositoryIndexRebuildDao.YUM_METADATA, "d1:6665646f72612d34352f", Instant.now())));
    YumService yum = mock(YumService.class);
    worker(queue, runtimes, mock(BlobStorageRegistry.class), mock(HelmHostedService.class),
        mock(PypiHostedService.class), yum, mock(RubygemsService.class), true).drain();
    verify(yum).rebuildMetadata(runtime, "", "system", null);
    org.mockito.Mockito.verifyNoMoreInteractions(yum);
  }

  @Test
  void rebuildUsesCommittedDepthBeforeSiblingCatalogInvalidationArrives() {
    RepositoryDao repositories = mock(RepositoryDao.class);
    RepositoryRuntimeRegistry runtimes = new RepositoryRuntimeRegistry(repositories, 300);
    when(repositories.findById(11L)).thenReturn(Optional.of(yumRepository(0)));
    assertEquals(0, runtimes.resolveById(11L).orElseThrow().yumRepodataDepth());

    // Another replica commits the settings and marker. This replica has not polled invalidation yet.
    when(repositories.findById(11L)).thenReturn(Optional.of(yumRepository(1)));
    assertEquals(0, runtimes.resolveById(11L).orElseThrow().yumRepodataDepth());
    RepositoryIndexRebuildDao queue = mock(RepositoryIndexRebuildDao.class);
    when(queue.claimYum(8)).thenReturn(List.of(claim(11, RepositoryIndexRebuildDao.YUM_METADATA, null, Instant.now())));
    YumService yum = mock(YumService.class);
    worker(queue, runtimes, mock(BlobStorageRegistry.class), mock(HelmHostedService.class),
        mock(PypiHostedService.class), yum, mock(RubygemsService.class), true).drain();

    verify(yum).rebuildMetadata(argThat(runtime -> runtime.yumRepodataDepth() == 1), eq(null), eq("system"), eq(null));
    verify(queue, never()).reenqueueFailure(any(), any());
  }

  private static RepositoryRecord yumRepository(int depth) {
    return new RepositoryRecord(11L, "yum-depth", RepositoryFormat.YUM, RepositoryType.HOSTED,
        "yum-hosted", true, 7L, null, null, null, null, "ALLOW", true,
        Map.of("yum", Map.of("repodataDepth", depth)));
  }

  @Test
  void retriesDurableHelmGroupInvalidationMarkers() {
    RepositoryIndexRebuildDao dao = mock(RepositoryIndexRebuildDao.class);
    HelmGroupIndexCache groupIndexCache = mock(HelmGroupIndexCache.class);
    Claim claim = claim(
        21L,
        RepositoryIndexRebuildDao.HELM_GROUP_INVALIDATION,
        RepositoryIndexRebuildDao.ROOT_SCOPE,
        Instant.now());
    when(dao.claimHelmGroupInvalidations(8)).thenReturn(List.of(claim));

    new RepositoryIndexRebuildWorker(
        dao,
        mock(RepositoryRuntimeRegistry.class),
        mock(BlobStorageRegistry.class),
        mock(HelmHostedService.class),
        groupIndexCache,
        mock(PypiHostedService.class),
        mock(YumService.class),
        mock(RubygemsService.class),
        mock(TerraformComponentService.class),
        mock(SwiftComponentService.class),
        new RecordingTransactionManager(),
        8,
        true,
        new KkRepoMetrics(new SimpleMeterRegistry())).drain();

    verify(groupIndexCache).retryInvalidation(
        21L, RepositoryIndexRebuildDao.HELM_GROUP_INVALIDATION);
  }

  @Test
  void reenqueuesFailedHelmGroupInvalidationMarkers() {
    RepositoryIndexRebuildDao dao = mock(RepositoryIndexRebuildDao.class);
    HelmGroupIndexCache groupIndexCache = mock(HelmGroupIndexCache.class);
    Claim claim = claim(
        21L,
        RepositoryIndexRebuildDao.HELM_GROUP_INVALIDATION,
        RepositoryIndexRebuildDao.ROOT_SCOPE,
        Instant.now());
    IllegalStateException failure = new IllegalStateException("watermark unavailable");
    when(dao.claimHelmGroupInvalidations(8)).thenReturn(List.of(claim));
    doThrow(failure)
        .when(groupIndexCache)
        .retryInvalidation(21L, RepositoryIndexRebuildDao.HELM_GROUP_INVALIDATION);

    new RepositoryIndexRebuildWorker(
        dao,
        mock(RepositoryRuntimeRegistry.class),
        mock(BlobStorageRegistry.class),
        mock(HelmHostedService.class),
        groupIndexCache,
        mock(PypiHostedService.class),
        mock(YumService.class),
        mock(RubygemsService.class),
        mock(TerraformComponentService.class),
        mock(SwiftComponentService.class),
        new RecordingTransactionManager(),
        8,
        true,
        new KkRepoMetrics(new SimpleMeterRegistry())).drain();

    verify(dao).reenqueueFailure(claim, failure);
  }

  @Test
  void alternatesSaturatedQueuesSoSingleItemBatchesCannotStarve() {
    RepositoryIndexRebuildDao dao = mock(RepositoryIndexRebuildDao.class);
    RepositoryRuntimeRegistry runtimes = mock(RepositoryRuntimeRegistry.class);
    BlobStorageRegistry storages = mock(BlobStorageRegistry.class);
    HelmGroupIndexCache groupIndexCache = mock(HelmGroupIndexCache.class);
    PypiHostedService pypi = mock(PypiHostedService.class);
    BlobStorage storage = mock(BlobStorage.class);
    RepositoryRuntime pypiRuntime = runtime(22L, RepositoryFormat.PYPI, 7L);
    Claim helmClaim = claim(
        21L,
        RepositoryIndexRebuildDao.HELM_GROUP_INVALIDATION,
        RepositoryIndexRebuildDao.ROOT_SCOPE,
        Instant.now());
    Claim genericClaim = claim(
        pypiRuntime.id(), RepositoryIndexRebuildDao.PYPI_ROOT, null, Instant.now());
    when(dao.claimHelmGroupInvalidations(1)).thenReturn(List.of(helmClaim));
    when(dao.claim(1)).thenReturn(List.of(genericClaim));
    when(runtimes.resolveFreshById(pypiRuntime.id())).thenReturn(Optional.of(pypiRuntime));
    when(storages.forBlobStoreId(7L)).thenReturn(storage);
    RepositoryIndexRebuildWorker worker = new RepositoryIndexRebuildWorker(
        dao,
        runtimes,
        storages,
        mock(HelmHostedService.class),
        groupIndexCache,
        pypi,
        mock(YumService.class),
        mock(RubygemsService.class),
        mock(TerraformComponentService.class),
        mock(SwiftComponentService.class),
        new RecordingTransactionManager(),
        1,
        true,
        new KkRepoMetrics(new SimpleMeterRegistry()));

    worker.drain();
    worker.drain();

    verify(dao).claimHelmGroupInvalidations(1);
    verify(dao).claim(1);
    verify(groupIndexCache).retryInvalidation(
        helmClaim.repositoryId(), RepositoryIndexRebuildDao.HELM_GROUP_INVALIDATION);
    verify(pypi).rebuildRootIndex(pypiRuntime, storage, 7L, "system", null);
  }

  @Test
  void ignoresMissingNonHostedWrongFormatAndBlankProjectClaims() {
    RepositoryIndexRebuildDao dao = mock(RepositoryIndexRebuildDao.class);
    RepositoryRuntimeRegistry runtimes = mock(RepositoryRuntimeRegistry.class);
    BlobStorageRegistry storages = mock(BlobStorageRegistry.class);
    HelmHostedService helm = mock(HelmHostedService.class);
    PypiHostedService pypi = mock(PypiHostedService.class);
    YumService yum = mock(YumService.class);
    RubygemsService rubygems = mock(RubygemsService.class);
    Instant now = Instant.now();
    when(dao.claim(8)).thenReturn(List.of(
        claim(1L, RepositoryIndexRebuildDao.HELM_INDEX, null, now),
        claim(2L, RepositoryIndexRebuildDao.HELM_INDEX, null, now),
        claim(3L, RepositoryIndexRebuildDao.HELM_INDEX, null, now),
        claim(4L, RepositoryIndexRebuildDao.PYPI_PROJECT, " ", now),
        claim(5L, "unknown", null, now)));
    when(runtimes.resolveFreshById(1L)).thenReturn(Optional.empty());
    when(runtimes.resolveFreshById(2L)).thenReturn(Optional.of(
        runtime(2L, RepositoryFormat.HELM, RepositoryType.PROXY, 7L)));
    when(runtimes.resolveFreshById(3L)).thenReturn(Optional.of(runtime(3L, RepositoryFormat.PYPI, 7L)));
    when(runtimes.resolveFreshById(4L)).thenReturn(Optional.of(runtime(4L, RepositoryFormat.PYPI, 7L)));
    when(runtimes.resolveFreshById(5L)).thenReturn(Optional.of(runtime(5L, RepositoryFormat.HELM, 7L)));

    worker(dao, runtimes, storages, helm, pypi, yum, rubygems, true).drain();

    verifyNoInteractions(helm, pypi, yum, rubygems, storages);
  }

  @Test
  void failedItemIsReenqueuedAndLaterClaimStillRuns() {
    RepositoryIndexRebuildDao dao = mock(RepositoryIndexRebuildDao.class);
    RepositoryRuntimeRegistry runtimes = mock(RepositoryRuntimeRegistry.class);
    BlobStorageRegistry storages = mock(BlobStorageRegistry.class);
    HelmHostedService helm = mock(HelmHostedService.class);
    PypiHostedService pypi = mock(PypiHostedService.class);
    YumService yum = mock(YumService.class);
    RubygemsService rubygems = mock(RubygemsService.class);
    BlobStorage storage = mock(BlobStorage.class);
    RepositoryRuntime helmRuntime = runtime(1L, RepositoryFormat.HELM, 7L);
    RepositoryRuntime pypiRuntime = runtime(2L, RepositoryFormat.PYPI, 7L);
    Instant now = Instant.now();
    Claim failing = claim(1L, RepositoryIndexRebuildDao.HELM_INDEX, null, now);
    Claim succeeding = claim(2L, RepositoryIndexRebuildDao.PYPI_ROOT, null, now);
    when(dao.claim(8)).thenReturn(List.of(failing, succeeding));
    when(runtimes.resolveFreshById(1L)).thenReturn(Optional.of(helmRuntime));
    when(runtimes.resolveFreshById(2L)).thenReturn(Optional.of(pypiRuntime));
    when(storages.forBlobStoreId(7L)).thenReturn(storage);
    IllegalStateException failure = new IllegalStateException("index write failed");
    doThrow(failure).when(helm).rebuildIndex(helmRuntime, storage, 7L, "system", null);

    worker(dao, runtimes, storages, helm, pypi, yum, rubygems, true).drain();

    verify(dao).reenqueueFailure(failing, failure);
    verify(pypi).rebuildRootIndex(pypiRuntime, storage, 7L, "system", null);
  }

  @Test
  void dispatchesTerraformComponentRebuildForProxyRepositories() {
    RepositoryIndexRebuildDao dao = mock(RepositoryIndexRebuildDao.class);
    RepositoryRuntimeRegistry runtimes = mock(RepositoryRuntimeRegistry.class);
    TerraformComponentService terraform = mock(TerraformComponentService.class);
    RepositoryRuntime proxy = runtime(
        6L, RepositoryFormat.TERRAFORM, RepositoryType.PROXY, 7L);
    when(dao.claim(8)).thenReturn(List.of(claim(
        proxy.id(), RepositoryIndexRebuildDao.TERRAFORM_COMPONENTS, null, Instant.now())));
    when(runtimes.resolveFreshById(proxy.id())).thenReturn(Optional.of(proxy));

    worker(
        dao,
        runtimes,
        mock(BlobStorageRegistry.class),
        mock(HelmHostedService.class),
        mock(PypiHostedService.class),
        mock(YumService.class),
        mock(RubygemsService.class),
        terraform,
        true).drain();

    verify(terraform).rebuild(proxy);
  }

  @Test
  void dispatchesSwiftComponentRebuildForHostedAndProxyRepositories() {
    RepositoryIndexRebuildDao dao = mock(RepositoryIndexRebuildDao.class);
    RepositoryRuntimeRegistry runtimes = mock(RepositoryRuntimeRegistry.class);
    SwiftComponentService swift = mock(SwiftComponentService.class);
    RepositoryRuntime hosted = runtime(
        7L, RepositoryFormat.SWIFT, RepositoryType.HOSTED, 7L);
    RepositoryRuntime proxy = runtime(
        8L, RepositoryFormat.SWIFT, RepositoryType.PROXY, 7L);
    when(dao.claim(8)).thenReturn(List.of(
        claim(hosted.id(), RepositoryIndexRebuildDao.SWIFT_COMPONENTS, null, Instant.now()),
        claim(proxy.id(), RepositoryIndexRebuildDao.SWIFT_COMPONENTS, null, Instant.now())));
    when(runtimes.resolveFreshById(hosted.id())).thenReturn(Optional.of(hosted));
    when(runtimes.resolveFreshById(proxy.id())).thenReturn(Optional.of(proxy));

    worker(
        dao,
        runtimes,
        mock(BlobStorageRegistry.class),
        mock(HelmHostedService.class),
        mock(PypiHostedService.class),
        mock(YumService.class),
        mock(RubygemsService.class),
        mock(TerraformComponentService.class),
        swift,
        true).drain();

    verify(swift).rebuild(hosted);
    verify(swift).rebuild(proxy);
  }

  private static RepositoryIndexRebuildWorker worker(
      RepositoryIndexRebuildDao dao,
      RepositoryRuntimeRegistry runtimes,
      BlobStorageRegistry storages,
      HelmHostedService helm,
      PypiHostedService pypi,
      YumService yum,
      RubygemsService rubygems,
      boolean enabled) {
    return worker(
        dao, runtimes, storages, helm, pypi, yum, rubygems,
        mock(TerraformComponentService.class), mock(SwiftComponentService.class), enabled);
  }

  private static RepositoryIndexRebuildWorker worker(
      RepositoryIndexRebuildDao dao,
      RepositoryRuntimeRegistry runtimes,
      BlobStorageRegistry storages,
      HelmHostedService helm,
      PypiHostedService pypi,
      YumService yum,
      RubygemsService rubygems,
      TerraformComponentService terraform,
      boolean enabled) {
    return worker(
        dao, runtimes, storages, helm, pypi, yum, rubygems, terraform,
        mock(SwiftComponentService.class), enabled);
  }

  private static RepositoryIndexRebuildWorker worker(
      RepositoryIndexRebuildDao dao,
      RepositoryRuntimeRegistry runtimes,
      BlobStorageRegistry storages,
      HelmHostedService helm,
      PypiHostedService pypi,
      YumService yum,
      RubygemsService rubygems,
      TerraformComponentService terraform,
      SwiftComponentService swift,
      boolean enabled) {
    return new RepositoryIndexRebuildWorker(
        dao,
        runtimes,
        storages,
        helm,
        mock(HelmGroupIndexCache.class),
        pypi,
        yum,
        rubygems,
        terraform,
        swift,
        new RecordingTransactionManager(),
        8,
        enabled,
        new KkRepoMetrics(new SimpleMeterRegistry()));
  }

  private static Claim claim(long repositoryId, String kind, String scope, Instant requestedAt) {
    return new Claim(repositoryId, kind, scope, requestedAt, 0, null);
  }

  private static RepositoryRuntime runtime(long id, RepositoryFormat format, Long blobStoreId) {
    return runtime(id, format, RepositoryType.HOSTED, blobStoreId);
  }

  private static RepositoryRuntime runtime(
      long id,
      RepositoryFormat format,
      RepositoryType type,
      Long blobStoreId) {
    return new RepositoryRuntime(
        id,
        format.id() + "-" + id,
        format,
        type,
        format.id() + "-" + type.name().toLowerCase(),
        true,
        blobStoreId,
        "ALLOW",
        null,
        null,
        true,
        null,
        null,
        null,
        true,
        null,
        List.of());
  }

  private static final class RecordingTransactionManager implements PlatformTransactionManager {
    @Override
    public TransactionStatus getTransaction(TransactionDefinition definition) throws TransactionException {
      return new SimpleTransactionStatus();
    }

    @Override
    public void commit(TransactionStatus status) throws TransactionException {
    }

    @Override
    public void rollback(TransactionStatus status) throws TransactionException {
    }
  }
}
