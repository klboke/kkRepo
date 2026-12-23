package com.github.klboke.kkrepo.server.securityscan;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.persistence.jdbc.api.AssetDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.AssetDao.AssetWithBlob;
import com.github.klboke.kkrepo.persistence.jdbc.api.AssetDao.RepositoryAsset;
import com.github.klboke.kkrepo.persistence.jdbc.api.ConanRegistryDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.MaintenanceCursorDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.RepositoryDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.SecurityScanDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.SecurityScanDao.AssetSecurityState;
import com.github.klboke.kkrepo.persistence.jdbc.api.SecurityScanDao.PolicyEvaluationTarget;
import com.github.klboke.kkrepo.persistence.jdbc.api.SecurityScanDao.RepositoryScanConfig;
import com.github.klboke.kkrepo.persistence.jdbc.api.SecurityScanDao.ScanCandidate;
import com.github.klboke.kkrepo.persistence.jdbc.api.SecurityScanDao.ScanProfile;
import com.github.klboke.kkrepo.persistence.jdbc.api.SecurityScanDao.ScannerSnapshot;
import com.github.klboke.kkrepo.persistence.jdbc.api.SecurityScanDao.SnapshotRematch;
import com.github.klboke.kkrepo.persistence.jdbc.api.SecurityScanDao.SnapshotRematchCandidate;
import com.github.klboke.kkrepo.persistence.jdbc.api.SecurityScanDao.TaskDraft;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.AssetBlobRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.AssetRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.RepositoryRecord;
import com.github.klboke.kkrepo.security.scan.ScanEnums.CandidateDisposition;
import com.github.klboke.kkrepo.security.scan.ScanEnums.EnforcementMode;
import com.github.klboke.kkrepo.security.scan.ScanEnums.OciPlatformPolicy;
import com.github.klboke.kkrepo.security.scan.ScanEnums.PolicyAction;
import com.github.klboke.kkrepo.security.scan.ScanEnums.RequestReason;
import com.github.klboke.kkrepo.security.scan.ScanEnums.ScanCompleteness;
import com.github.klboke.kkrepo.security.scan.ScanEnums.ScanStage;
import com.github.klboke.kkrepo.security.scan.ScanEnums.ScanState;
import com.github.klboke.kkrepo.security.scan.ScanEnums.SubjectKind;
import com.github.klboke.kkrepo.security.scan.ScanEnums.TargetClassification;
import com.github.klboke.kkrepo.security.scan.ScannerContract;
import com.github.klboke.kkrepo.security.scan.ScannerContract.Adapter;
import com.github.klboke.kkrepo.security.scan.ScannerContract.Capabilities;
import com.github.klboke.kkrepo.security.scan.ScannerContract.MatchResponse;
import com.github.klboke.kkrepo.security.scan.ScannerContract.Observation;
import com.github.klboke.kkrepo.security.scan.ScannerContract.Readiness;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class SecurityScanSchedulingServicesTest {
  @Test
  void candidateBatchHandlesEveryDispositionAndAlwaysAdvancesTheMarker() {
    SecurityScanDao scans = mock(SecurityScanDao.class);
    AssetDao assets = mock(AssetDao.class);
    SecurityScanCandidateClassifier classifier = mock(SecurityScanCandidateClassifier.class);
    SecurityScanningProperties properties = new SecurityScanningProperties();
    properties.getWorker().setCandidateBatchSize(20);
    SecurityScanRepositoryScope scope = mock(SecurityScanRepositoryScope.class);
    SecurityScanCandidateService service = new SecurityScanCandidateService(
        scans, assets, classifier, properties, scope);
    List<ScanCandidate> candidates = java.util.stream.LongStream.rangeClosed(1, 9)
        .mapToObj(id -> new ScanCandidate(id, id, 2, 1, Instant.now(), Instant.now()))
        .toList();
    when(scans.claimCandidates(20)).thenReturn(candidates);

    for (long id = 2; id <= 9; id++) {
      AssetWithBlob content = content(id, 100 + id, id == 2 ? 20 : id);
      RepositoryType type = id == 3 ? RepositoryType.GROUP : RepositoryType.HOSTED;
      when(assets.findRepositoryAssetById(id))
          .thenReturn(Optional.of(new RepositoryAsset(content, type)));
      when(scope.effectiveConfigsForSource(100 + id, type))
          .thenReturn(id < 5 ? List.of() : List.of(config(100 + id, id * 10)));
    }
    ScanProfile disabled = profile(60, false);
    ScanProfile scannable = profile(70, true);
    ScanProfile rejected = profile(80, true);
    ScanProfile notApplicable = profile(90, true);
    when(scans.findProfile(50L)).thenReturn(Optional.empty());
    when(scans.findProfile(60L)).thenReturn(Optional.of(disabled));
    when(scans.findProfile(70L)).thenReturn(Optional.of(scannable));
    when(scans.findProfile(80L)).thenReturn(Optional.of(rejected));
    when(scans.findProfile(90L)).thenReturn(Optional.of(notApplicable));
    when(scans.latestScannerSnapshot()).thenReturn(Optional.of(
        snapshot(99L, false, "db-failed", Instant.now(), "failed-snapshot")));
    when(classifier.classify(any(), any(), eq(scannable)))
        .thenReturn(classification(CandidateDisposition.SCANNABLE));
    when(classifier.classify(any(), any(), eq(rejected)))
        .thenReturn(new SecurityScanCandidateClassifier.Classification(
            CandidateDisposition.REJECTED_BY_LIMIT, null, null, "INPUT_SIZE_LIMIT"));
    when(classifier.classify(any(), any(), eq(notApplicable)))
        .thenReturn(new SecurityScanCandidateClassifier.Classification(
            CandidateDisposition.NOT_APPLICABLE, null, null, "METADATA"));

    assertEquals(9, service.processBatch());

    verify(scope, never()).effectiveConfigsForSource(103L, RepositoryType.GROUP);
    verify(scans, org.mockito.Mockito.times(9)).markCandidateEnqueued(anyLong(), eq(2L));
    ArgumentCaptor<TaskDraft> draft = ArgumentCaptor.forClass(TaskDraft.class);
    ArgumentCaptor<RepositoryScanConfig> policy = ArgumentCaptor.forClass(RepositoryScanConfig.class);
    verify(scans).enqueueCandidateTask(draft.capture(), policy.capture());
    assertEquals(107, policy.getValue().repositoryId());
    assertEquals(70, policy.getValue().profileId());
    assertNull(
        draft.getValue().requestedScannerSnapshotId(),
        "a failed observation must leave new work unpinned for recovery");
    verify(scans, org.mockito.Mockito.times(3))
        .upsertAssetStateIfCurrent(any(AssetSecurityState.class));
  }

  @Test
  void unchangedCandidateBackfillCreatesFreshDeterministicWork() {
    SecurityScanDao scans = mock(SecurityScanDao.class);
    AssetDao assets = mock(AssetDao.class);
    SecurityScanCandidateClassifier classifier = mock(SecurityScanCandidateClassifier.class);
    SecurityScanningProperties properties = new SecurityScanningProperties();
    properties.getWorker().setCandidateBatchSize(1);
    SecurityScanRepositoryScope scope = mock(SecurityScanRepositoryScope.class);
    SecurityScanCandidateService service = new SecurityScanCandidateService(
        scans, assets, classifier, properties, scope);
    Instant firstMarker = Instant.parse("2026-07-28T12:00:00Z");
    Instant secondMarker = firstMarker.plusSeconds(1);
    ScanCandidate first = new ScanCandidate(11, 21L, 1, 0, firstMarker, firstMarker);
    ScanCandidate requeued = new ScanCandidate(11, 21L, 1, 0, firstMarker, secondMarker);
    when(scans.claimCandidates(1))
        .thenReturn(List.of(first))
        .thenReturn(List.of(requeued));
    AssetWithBlob content = content(11, 7, 21);
    ScanProfile profile = profile(3L, true);
    when(assets.findRepositoryAssetById(11L))
        .thenReturn(Optional.of(new RepositoryAsset(content, RepositoryType.HOSTED)));
    when(scope.effectiveConfigsForSource(7L, RepositoryType.HOSTED)).thenReturn(List.of(config(7, 3)));
    when(scans.findProfile(3L)).thenReturn(Optional.of(profile));
    when(classifier.classify(any(), any(), eq(profile)))
        .thenReturn(classification(CandidateDisposition.SCANNABLE));

    assertEquals(1, service.processBatch());
    assertEquals(1, service.processBatch());

    ArgumentCaptor<TaskDraft> drafts = ArgumentCaptor.forClass(TaskDraft.class);
    verify(scans, org.mockito.Mockito.times(2)).enqueueCandidateTask(drafts.capture(), any());
    assertEquals(
        drafts.getAllValues().getFirst().contentGeneration(),
        drafts.getAllValues().getLast().contentGeneration());
    assertNotEquals(
        drafts.getAllValues().getFirst().requestUuid(),
        drafts.getAllValues().getLast().requestUuid());
    assertNull(drafts.getAllValues().getFirst().requestedScannerSnapshotId());
    assertNull(drafts.getAllValues().getLast().requestedScannerSnapshotId());
  }

  @Test
  void keepsConanPackagePendingUntilItsConanInfoIdentityIsComplete() {
    SecurityScanDao scans = mock(SecurityScanDao.class);
    AssetDao assets = mock(AssetDao.class);
    SecurityScanCandidateClassifier classifier = mock(SecurityScanCandidateClassifier.class);
    SecurityScanningProperties properties = new SecurityScanningProperties();
    properties.getWorker().setCandidateBatchSize(1);
    SecurityScanRepositoryScope scope = mock(SecurityScanRepositoryScope.class);
    SecurityScanCandidateService service = new SecurityScanCandidateService(
        scans, assets, classifier, properties, scope);
    ScanCandidate candidate = new ScanCandidate(
        11L, 21L, 2L, 0L, Instant.now(), Instant.now());
    AssetWithBlob content = content(11L, 7L, 21L);
    when(content.asset().format()).thenReturn(RepositoryFormat.CONAN);
    ScanProfile profile = profile(3L, true);
    when(scans.claimCandidates(1)).thenReturn(List.of(candidate));
    when(assets.findRepositoryAssetById(11L))
        .thenReturn(Optional.of(new RepositoryAsset(content, RepositoryType.HOSTED)));
    when(scope.effectiveConfigsForSource(7L, RepositoryType.HOSTED)).thenReturn(List.of(config(7L, 3L)));
    when(scans.findProfile(3L)).thenReturn(Optional.of(profile));
    when(classifier.classify(content.asset(), content.blob(), profile))
        .thenReturn(classification(CandidateDisposition.SCANNABLE));
    when(classifier.subjectIdentity(content.asset(), content.blob()))
        .thenReturn(new SecurityScanCandidateClassifier.SubjectIdentity(
            "conan-package:pending", Map.of(), false));

    assertEquals(1, service.processBatch());

    verify(scans, never()).enqueueCandidateTask(any(), any());
    ArgumentCaptor<AssetSecurityState> state = ArgumentCaptor.forClass(AssetSecurityState.class);
    verify(scans).upsertAssetStateIfCurrent(state.capture());
    assertEquals("CONANINFO_IDENTITY_PENDING", state.getValue().policyReasonCode());
    assertEquals(com.github.klboke.kkrepo.security.scan.ScanEnums.PolicyDecision.BLOCK_PENDING,
        state.getValue().policyDecision());
  }

  @Test
  void requeuesTheConanPackageArchiveWhenItsSidecarChanges() {
    SecurityScanDao scans = mock(SecurityScanDao.class);
    AssetDao assets = mock(AssetDao.class);
    SecurityScanCandidateClassifier classifier = mock(SecurityScanCandidateClassifier.class);
    SecurityScanningProperties properties = new SecurityScanningProperties();
    properties.getWorker().setCandidateBatchSize(1);
    SecurityScanRepositoryScope scope = mock(SecurityScanRepositoryScope.class);
    SecurityScanCandidateService service = new SecurityScanCandidateService(
        scans, assets, classifier, properties, scope);
    ScanCandidate candidate = new ScanCandidate(
        12L, 22L, 1L, 0L, Instant.now(), Instant.now());
    AssetWithBlob content = content(12L, 7L, 22L);
    when(content.asset().format()).thenReturn(RepositoryFormat.CONAN);
    when(scans.claimCandidates(1)).thenReturn(List.of(candidate));
    when(assets.findRepositoryAssetById(12L))
        .thenReturn(Optional.of(new RepositoryAsset(content, RepositoryType.HOSTED)));
    when(scope.effectiveConfigsForSource(7L, RepositoryType.HOSTED)).thenReturn(List.of());
    ConanRegistryDao.RevisionFile archive = new ConanRegistryDao.RevisionFile(
        1L, ConanRegistryDao.OWNER_PACKAGE, 20L, "conan_package.tgz", 10L,
        "a".repeat(32), "b".repeat(40), "c".repeat(64), 42L,
        "application/gzip", 7L, Instant.EPOCH, Instant.EPOCH);
    ConanRegistryDao.RevisionFile info = new ConanRegistryDao.RevisionFile(
        2L, ConanRegistryDao.OWNER_PACKAGE, 20L, "conaninfo.txt", 12L,
        "d".repeat(32), "e".repeat(40), "f".repeat(64), 42L,
        "text/plain", 7L, Instant.EPOCH, Instant.EPOCH);
    ConanRegistryDao.AssetFile assetFile = new ConanRegistryDao.AssetFile(
        archive, new ConanRegistryDao.RecipeCoordinate(7L, "demo", "1.0", null, null),
        "rrev", "pkg", "prev");
    when(classifier.conanPackageScanContext(12L)).thenReturn(Optional.of(
        new ConanRegistryDao.PackageScanContext(assetFile, info)));

    assertEquals(1, service.processBatch());

    verify(scans).markRepositoryAssetsForBackfill(7L, 9L, 1);
    verify(scans).markCandidateEnqueued(12L, 1L);
  }

  @Test
  void snapshotServiceUsesSharedFreshObservationsAndValidatesProvenance() {
    Adapter adapter = mock(Adapter.class);
    SecurityScanDao scans = mock(SecurityScanDao.class);
    SecurityScanningProperties properties = new SecurityScanningProperties();
    SecurityScanMetrics metrics = mock(SecurityScanMetrics.class);
    SecurityScannerSnapshotService service =
        new SecurityScannerSnapshotService(adapter, scans, properties, metrics);
    ScannerSnapshot fresh = snapshot(1L, true, "db-1", Instant.now(), "fingerprint-1");
    ScannerSnapshot authoritative =
        snapshot(9L, true, "db-2", Instant.now(), "authoritative-fingerprint");
    when(scans.latestScannerSnapshot()).thenReturn(Optional.of(fresh));
    when(scans.latestReadyScannerSnapshot(any()))
        .thenReturn(Optional.of(authoritative));

    assertEquals(authoritative, service.readySnapshot());
    verify(metrics).observeScanner(true, authoritative.vulnerabilityDatabaseUpdatedAt());

    ScannerSnapshot notReady =
        snapshot(2L, false, "db-1", Instant.now(), "fingerprint-2");
    when(scans.latestScannerSnapshot()).thenReturn(Optional.of(notReady));
    assertEquals(
        "SCANNER_NOT_READY",
        assertThrows(ScannerAdapterException.class, service::readySnapshot).code());

    ScannerSnapshot unknownDb =
        snapshot(3L, true, " ", Instant.now(), "fingerprint-3");
    when(scans.latestScannerSnapshot()).thenReturn(Optional.of(unknownDb));
    assertEquals(
        "SCANNER_DATABASE_UNKNOWN",
        assertThrows(ScannerAdapterException.class, service::readySnapshot).code());

    ScannerSnapshot unknownAge = new ScannerSnapshot(
        31L,
        "adapter",
        ScannerContract.API_VERSION,
        "grype",
        "2",
        "db-1",
        null,
        "cap",
        "fingerprint-31",
        Instant.now(),
        true,
        Map.of());
    when(scans.latestScannerSnapshot()).thenReturn(Optional.of(unknownAge));
    assertEquals(
        "SCANNER_DATABASE_AGE_UNKNOWN",
        assertThrows(ScannerAdapterException.class, service::readySnapshot).code());

    properties.setScannerDatabaseMaxAge(Duration.ofHours(1));
    ScannerSnapshot stale =
        snapshot(4L, true, "db-1", Instant.now().minusSeconds(7200), "fingerprint-4");
    when(scans.latestScannerSnapshot()).thenReturn(Optional.of(stale));
    assertEquals(
        "SCANNER_DATABASE_STALE",
        assertThrows(ScannerAdapterException.class, service::readySnapshot).code());

    ScannerSnapshot futureDatabase =
        snapshot(5L, true, "db-1", Instant.now().plus(Duration.ofHours(1)), "fingerprint-5");
    when(scans.latestScannerSnapshot()).thenReturn(Optional.of(futureDatabase));
    assertEquals(
        "SCANNER_DATABASE_STALE",
        assertThrows(ScannerAdapterException.class, service::readySnapshot).code());
  }

  @Test
  void snapshotServiceObservesAdapterAndPersistsMatchProvenance() {
    Adapter adapter = mock(Adapter.class);
    SecurityScanDao scans = mock(SecurityScanDao.class);
    SecurityScanningProperties properties = new SecurityScanningProperties();
    SecurityScanMetrics metrics = mock(SecurityScanMetrics.class);
    SecurityScannerSnapshotService service =
        new SecurityScannerSnapshotService(adapter, scans, properties, metrics);
    Instant persistedFutureObservation = Instant.now().plus(Duration.ofDays(2));
    ScannerSnapshot futureSnapshot = new ScannerSnapshot(
        7L,
        "adapter",
        ScannerContract.API_VERSION,
        "grype",
        "2",
        "future-db",
        Instant.now(),
        "capability",
        "future-fingerprint",
        persistedFutureObservation,
        true,
        Map.of());
    when(scans.latestScannerSnapshot()).thenReturn(Optional.of(futureSnapshot));
    Capabilities capabilities = new Capabilities(
        ScannerContract.API_VERSION,
        "adapter",
        "1",
        List.of("CATALOG", "MATCH"),
        List.of("PACKAGE"),
        1024,
        2048,
        "capability");
    Instant adapterObservedAt = Instant.now().plus(Duration.ofDays(1));
    Instant databaseUpdatedAt =
        Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS)
            .plusNanos(123_456_789);
    Readiness readiness = new Readiness(
        true,
        "READY",
        "grype",
        "2",
        "db-2",
        databaseUpdatedAt,
        adapterObservedAt,
        Map.of("catalogEngineVersion", "1"));
    when(adapter.observation()).thenReturn(new Observation(capabilities, readiness));
    when(scans.insertSnapshotOrFindExisting(any()))
        .thenAnswer(invocation -> {
          ScannerSnapshot proposed = invocation.getArgument(0);
          return new ScannerSnapshot(
              8L,
              proposed.adapterName(),
              proposed.adapterApiVersion(),
              proposed.engineName(),
              proposed.engineVersion(),
              proposed.vulnerabilityDatabaseRevision(),
              proposed.vulnerabilityDatabaseUpdatedAt(),
              proposed.capabilityDigest(),
              proposed.snapshotFingerprint(),
              proposed.observedAt(),
              proposed.ready(),
              proposed.details());
        });

    ScannerSnapshot observed = service.readySnapshot();
    ScannerSnapshot matched = service.snapshotFor(matchResponse(databaseUpdatedAt), observed);

    assertEquals(8L, observed.id());
    assertEquals("grype", matched.engineName());
    assertEquals(
        databaseUpdatedAt.truncatedTo(java.time.temporal.ChronoUnit.MILLIS),
        observed.vulnerabilityDatabaseUpdatedAt());
    assertEquals(
        databaseUpdatedAt.truncatedTo(java.time.temporal.ChronoUnit.MILLIS),
        matched.vulnerabilityDatabaseUpdatedAt());
    assertEquals("1", matched.details().get("catalogEngineVersion"));
    assertEquals(List.of("CATALOG", "MATCH"), matched.details().get("operations"));

    when(adapter.observation()).thenReturn(new Observation(
        new Capabilities(
            "v2", "adapter", "1", List.of(), List.of(), 1, 1, "cap"),
        readiness));
    assertEquals(
        "SCANNER_API_UNSUPPORTED",
        assertThrows(ScannerAdapterException.class, service::readySnapshot).code());

    when(adapter.observation())
        .thenThrow(new ScannerAdapterException("ADAPTER_DOWN", "down", true));
    assertEquals(
        "ADAPTER_DOWN",
        assertThrows(ScannerAdapterException.class, service::readySnapshot).code());
    org.mockito.Mockito.doReturn(null).when(adapter).observation();
    ScannerAdapterException observationFailure =
        assertThrows(ScannerAdapterException.class, service::readySnapshot);
    assertEquals("SCANNER_OBSERVATION_FAILED", observationFailure.code());
    assertTrue(observationFailure.retryable());
    assertTrue(observationFailure.getCause() instanceof NullPointerException);
    ArgumentCaptor<ScannerSnapshot> snapshots =
        ArgumentCaptor.forClass(ScannerSnapshot.class);
    verify(scans, org.mockito.Mockito.atLeast(4))
        .insertSnapshotOrFindExisting(snapshots.capture());
    ScannerSnapshot receivedObservation = snapshots.getAllValues().getFirst();
    assertTrue(
        receivedObservation.observedAt().isBefore(adapterObservedAt),
        "adapter clock time must not become the shared freshness timestamp");
    assertEquals(
        adapterObservedAt.toString(),
        receivedObservation.details().get("adapterObservedAt"));
    assertEquals(false, snapshots.getAllValues().getLast().ready());
    assertEquals(
        "SCANNER_OBSERVATION_FAILED",
        snapshots.getAllValues().getLast().details().get("reasonCode"));
  }

  @Test
  void snapshotServiceRejectsFutureDatabaseBuildsBeforePersistence() {
    Adapter adapter = mock(Adapter.class);
    SecurityScanDao scans = mock(SecurityScanDao.class);
    SecurityScanningProperties properties = new SecurityScanningProperties();
    SecurityScanMetrics metrics = mock(SecurityScanMetrics.class);
    SecurityScannerSnapshotService service =
        new SecurityScannerSnapshotService(adapter, scans, properties, metrics);
    Capabilities capabilities = new Capabilities(
        ScannerContract.API_VERSION,
        "adapter",
        "1",
        List.of("MATCH"),
        List.of("PACKAGE"),
        1024,
        2048,
        "capability");
    Readiness readiness = new Readiness(
        true,
        "READY",
        "grype",
        "2",
        "db-future",
        Instant.now().plus(Duration.ofDays(1)),
        Instant.now(),
        Map.of());
    when(scans.latestScannerSnapshot()).thenReturn(Optional.empty());
    when(adapter.observation()).thenReturn(new Observation(capabilities, readiness));

    assertEquals(
        "SCANNER_DATABASE_STALE",
        assertThrows(ScannerAdapterException.class, service::readySnapshot).code());
    verify(scans, never()).insertSnapshotOrFindExisting(any());
  }

  @Test
  void snapshotWatcherSchedulesOnlyCurrentAssetsAndAuditsAChangedSnapshot() {
    SecurityScanDao scans = mock(SecurityScanDao.class);
    SecurityScannerSnapshotService snapshots = mock(SecurityScannerSnapshotService.class);
    SecurityScannerSnapshotRematchService rematches =
        mock(SecurityScannerSnapshotRematchService.class);
    SecurityScanAuditService audit = mock(SecurityScanAuditService.class);
    SecurityScanningProperties properties = new SecurityScanningProperties();
    properties.setEnabled(true);
    SecurityScannerSnapshotWatcher watcher =
        new SecurityScannerSnapshotWatcher(scans, snapshots, rematches, audit, properties);
    ScannerSnapshot previous =
        snapshot(1L, true, "db-1", Instant.now(), "old");
    ScannerSnapshot current =
        snapshot(2L, true, "db-2", Instant.now(), "new");
    when(scans.latestReadyScannerSnapshot(any())).thenReturn(Optional.of(previous));
    when(snapshots.readySnapshot()).thenReturn(current);
    ScanProfile profile = profile(3L, true);
    when(scans.listProfiles()).thenReturn(List.of(profile, profile(4L, false)));
    when(rematches.reconcileProfile(profile, current)).thenReturn(2);

    watcher.reconcile();

    verify(rematches).reconcileProfile(profile, current);
    verify(audit).recordSystem(
        eq("SCANNER_SNAPSHOT_CHANGED"), eq(null), any());

    when(snapshots.readySnapshot())
        .thenThrow(new ScannerAdapterException("DOWN", "down", true))
        .thenThrow(new IllegalStateException("down"));
    watcher.reconcile();
    watcher.reconcile();
  }

  @Test
  void snapshotRematchPersistsProgressPastStillEligibleEarlyAssets() {
    SecurityScanDao scans = mock(SecurityScanDao.class);
    AssetDao assets = mock(AssetDao.class);
    MaintenanceCursorDao cursors = mock(MaintenanceCursorDao.class);
    SecurityScanningProperties properties = new SecurityScanningProperties();
    properties.getWorker().setSnapshotRematchBatchSize(1);
    properties.getWorker().setSnapshotRematchMaxBatches(2);
    SecurityScannerSnapshotRematchService rematches =
        new SecurityScannerSnapshotRematchService(scans, assets, cursors, properties);
    ScanProfile profile = profile(3L, true);
    ScannerSnapshot snapshot = snapshot(2L, true, "db-2", Instant.now(), "new");
    String cursorName = SecurityScannerSnapshotRematchService.cursorName(3L, 2L);
    AtomicLong durableCursor = new AtomicLong();
    when(cursors.tryLockLastSeenId(cursorName))
        .thenAnswer(invocation -> OptionalLong.of(durableCursor.get()));
    when(cursors.updateLastSeenId(eq(cursorName), anyLong())).thenAnswer(invocation -> {
      durableCursor.set(invocation.getArgument(1));
      return 1;
    });
    when(scans.listSnapshotRematchCandidates(eq(3L), eq(1L), eq(2L), anyLong(), eq(1)))
        .thenAnswer(invocation -> {
          long after = invocation.getArgument(3);
          if (after >= 14) {
            return List.of();
          }
          long assetId = after == 0 ? 11 : after + 1;
          return List.of(new SnapshotRematchCandidate(assetId, 1L, 100L + assetId, false));
        });
    for (long assetId = 11; assetId <= 14; assetId++) {
      long blobId = 200 + assetId;
      AssetWithBlob currentContent = content(assetId, 7, blobId);
      when(assets.findAssetsByIds(List.of(assetId)))
          .thenReturn(Map.of(assetId, currentContent.asset()));
      when(assets.findBlobsByIds(List.of(blobId))).thenReturn(Map.of(blobId, currentContent.blob()));
    }
    when(scans.enqueueSnapshotRematches(any(), eq(snapshot))).thenReturn(1);

    assertEquals(2, rematches.reconcileProfile(profile, snapshot));
    assertEquals(12, durableCursor.get());
    assertEquals(2, rematches.reconcileProfile(profile, snapshot));
    assertEquals(14, durableCursor.get());

    ArgumentCaptor<List<SnapshotRematch>> batches = ArgumentCaptor.captor();
    verify(scans, org.mockito.Mockito.times(4)).enqueueSnapshotRematches(batches.capture(), eq(snapshot));
    assertEquals(4, batches.getAllValues().stream().flatMap(List::stream)
        .map(item -> item.task().requestUuid()).distinct().count());
    verify(scans).listSnapshotRematchCandidates(3L, 1L, 2L, 12L, 1);
  }

  @Test
  void snapshotRematchLoadsSharedBlobsOnceAndEnqueuesOneBatchPerPage() {
    SecurityScanDao scans = mock(SecurityScanDao.class);
    AssetDao assets = mock(AssetDao.class);
    MaintenanceCursorDao cursors = mock(MaintenanceCursorDao.class);
    var service = new SecurityScannerSnapshotRematchService(
        scans, assets, cursors, new SecurityScanningProperties());
    var snapshot = snapshot(2L, true, "db-2", Instant.now(), "new");
    String cursor = SecurityScannerSnapshotRematchService.cursorName(3L, 2L);
    when(cursors.tryLockLastSeenId(cursor)).thenReturn(OptionalLong.of(0));
    when(cursors.updateLastSeenId(cursor, 14L)).thenReturn(1);
    when(scans.listSnapshotRematchCandidates(3L, 1L, 2L, 0L, 200)).thenReturn(List.of(
        new SnapshotRematchCandidate(11L, 1L, 101L, false),
        new SnapshotRematchCandidate(12L, 1L, 102L, true),
        new SnapshotRematchCandidate(13L, 2L, 103L, false),
        new SnapshotRematchCandidate(14L, 1L, 104L, false)));
    var first = content(11L, 7L, 211L);
    var second = content(13L, 8L, 211L);
    // Asset 14 was removed after the cursor read.
    when(assets.findAssetsByIds(List.of(11L, 13L, 14L)))
        .thenReturn(Map.of(11L, first.asset(), 13L, second.asset()));
    when(assets.findBlobsByIds(List.of(211L))).thenReturn(Map.of(211L, first.blob()));
    when(scans.enqueueSnapshotRematches(any(), eq(snapshot))).thenReturn(2);

    assertEquals(2, service.reconcileProfile(profile(3L, true), snapshot));
    ArgumentCaptor<List<SnapshotRematch>> batch = ArgumentCaptor.captor();
    verify(scans).enqueueSnapshotRematches(batch.capture(), eq(snapshot));
    assertEquals(List.of(11L, 13L), batch.getValue().stream().map(r -> r.task().assetId()).toList());
    assertEquals(List.of(7L, 8L), batch.getValue().stream().map(r -> r.task().repositoryId()).toList());
    verify(assets).findBlobsByIds(List.of(211L));
    verify(assets, never()).findAssetWithBlobById(anyLong());
    verify(scans, never()).findCandidate(anyLong());
    verify(cursors).updateLastSeenId(cursor, 14L);
  }

  @Test
  void snapshotRematchAdvancesThroughAQueuedPageWithoutTouchingItsAssets() {
    SecurityScanDao scans = mock(SecurityScanDao.class);
    AssetDao assets = mock(AssetDao.class);
    MaintenanceCursorDao cursors = mock(MaintenanceCursorDao.class);
    var properties = new SecurityScanningProperties();
    properties.getWorker().setSnapshotRematchBatchSize(2);
    properties.getWorker().setSnapshotRematchMaxBatches(2);
    var rematches = new SecurityScannerSnapshotRematchService(scans, assets, cursors, properties);
    String cursorName = SecurityScannerSnapshotRematchService.cursorName(3L, 2L);
    when(cursors.tryLockLastSeenId(cursorName)).thenReturn(OptionalLong.of(0));
    when(scans.listSnapshotRematchCandidates(3L, 1L, 2L, 0L, 2)).thenReturn(List.of(
        new SnapshotRematchCandidate(11L, 1L, 101L, true),
        new SnapshotRematchCandidate(12L, 1L, 102L, true)));
    when(scans.listSnapshotRematchCandidates(3L, 1L, 2L, 12L, 2)).thenReturn(List.of(
        new SnapshotRematchCandidate(13L, 1L, null, false),
        new SnapshotRematchCandidate(14L, 1L, 104L, true)));
    when(scans.requeueCandidateAfterObservationFailure(eq(13L), eq(3L), eq(1L), any()))
        .thenReturn(true);
    when(cursors.updateLastSeenId(cursorName, 14L)).thenReturn(1);

    assertEquals(1, rematches.reconcileProfile(
        profile(3L, true), snapshot(2L, true, "db-2", Instant.now(), "new")));

    verify(cursors).updateLastSeenId(cursorName, 14L);
    verify(assets, never()).findAssetsByIds(any());
    verify(assets, never()).findBlobsByIds(any());
    verify(scans, never()).enqueueSnapshotRematches(any(), any());
    verify(scans, never()).createTask(any());
  }

  @Test
  void snapshotRematchAdvancesPastAnAssetPublishedWhileWaitingForTheCandidate() {
    SecurityScanDao scans = mock(SecurityScanDao.class);
    AssetDao assets = mock(AssetDao.class);
    MaintenanceCursorDao cursors = mock(MaintenanceCursorDao.class);
    var rematches = new SecurityScannerSnapshotRematchService(
        scans, assets, cursors, new SecurityScanningProperties());
    String cursorName = SecurityScannerSnapshotRematchService.cursorName(3L, 2L);
    when(cursors.tryLockLastSeenId(cursorName)).thenReturn(OptionalLong.of(0));
    when(cursors.updateLastSeenId(cursorName, 11L)).thenReturn(1);
    when(scans.listSnapshotRematchCandidates(eq(3L), eq(1L), eq(2L), eq(0L), anyInt()))
        .thenReturn(List.of(new SnapshotRematchCandidate(11L, 4L, 111L, false)));
    AssetWithBlob currentContent = content(11L, 7, 211L);
    when(assets.findAssetsByIds(List.of(11L))).thenReturn(Map.of(11L, currentContent.asset()));
    when(assets.findBlobsByIds(List.of(211L))).thenReturn(Map.of(211L, currentContent.blob()));
    var current = snapshot(2L, true, "db-2", Instant.now(), "new");
    when(scans.enqueueSnapshotRematches(any(), eq(current))).thenReturn(0);

    assertEquals(0, rematches.reconcileProfile(profile(3L, true), current));

    ArgumentCaptor<List<SnapshotRematch>> batch = ArgumentCaptor.captor();
    verify(scans).enqueueSnapshotRematches(batch.capture(), eq(current));
    var observed = batch.getValue().getFirst();
    assertEquals(4L, observed.task().contentGeneration());
    assertEquals(211L, observed.assetBlobId());
    assertEquals(111L, observed.expectedScanRunId());
    verify(scans, never()).createTask(any());
    verify(cursors).updateLastSeenId(cursorName, 11L);
  }

  @Test
  void snapshotRematchRequeuesAFirstScanAfterObservationRecovers() {
    SecurityScanDao scans = mock(SecurityScanDao.class);
    MaintenanceCursorDao cursors = mock(MaintenanceCursorDao.class);
    SecurityScanningProperties properties = new SecurityScanningProperties();
    properties.getWorker().setSnapshotRematchBatchSize(10);
    properties.getWorker().setSnapshotRematchMaxBatches(1);
    SecurityScannerSnapshotRematchService rematches =
        new SecurityScannerSnapshotRematchService(
            scans, mock(AssetDao.class), cursors, properties);
    ScanProfile profile = profile(3L, true);
    ScannerSnapshot snapshot = snapshot(2L, true, "db-2", Instant.now(), "new");
    var failed = new SnapshotRematchCandidate(11L, 1L, null, false);
    String cursorName = SecurityScannerSnapshotRematchService.cursorName(3L, 2L);
    when(cursors.tryLockLastSeenId(cursorName)).thenReturn(OptionalLong.of(0));
    when(cursors.updateLastSeenId(cursorName, 11L)).thenReturn(1);
    when(scans.listSnapshotRematchCandidates(3L, 1L, 2L, 0, 10))
        .thenReturn(List.of(failed));
    when(scans.requeueCandidateAfterObservationFailure(eq(11L), eq(3L), eq(1L), any()))
        .thenReturn(true);

    assertEquals(1, rematches.reconcileProfile(profile, snapshot));

    verify(scans)
        .requeueCandidateAfterObservationFailure(eq(11L), eq(3L), eq(1L), any());
    verify(cursors).updateLastSeenId(cursorName, 11L);
  }

  @Test
  void policyReconcilerSchedulesFreshAndPolicyOnlyWorkAndMaterializesTerminalAssets() {
    SecurityScanDao scans = mock(SecurityScanDao.class);
    RepositoryDao repositories = mock(RepositoryDao.class);
    AssetDao assets = mock(AssetDao.class);
    SecurityScanCandidateClassifier classifier = mock(SecurityScanCandidateClassifier.class);
    SecurityScanningProperties properties = new SecurityScanningProperties();
    properties.setEnabled(true);
    SecurityPolicyReconciler reconciler =
        new SecurityPolicyReconciler(
            scans, repositories, assets, classifier, properties, mock(MaintenanceCursorDao.class));
    ScanProfile profile = profile(3L, true);
    RepositoryScanConfig context = config(7L, 3L);
    Instant now = Instant.now();

    PolicyEvaluationTarget missing =
        new PolicyEvaluationTarget(10, 7, 1, null, null, null, 1, null);
    reconciler.reconcile(context, profile, missing, now);

    AssetWithBlob currentContent = content(11, 7, 21);
    when(assets.findAssetWithBlobById(11L)).thenReturn(Optional.of(currentContent));
    PolicyEvaluationTarget noCandidate =
        new PolicyEvaluationTarget(11, 7, 1, null, null, null, 1, null);
    reconciler.reconcile(context, profile, noCandidate, now);
    verify(scans).markRepositoryAssetsForBackfill(7L, 10L, 1);

    when(scans.findCandidate(11L))
        .thenReturn(Optional.of(new ScanCandidate(11, 21L, 1, 0, now, now)));
    when(classifier.classify(any(), any(), eq(profile)))
        .thenReturn(new SecurityScanCandidateClassifier.Classification(
            CandidateDisposition.NOT_APPLICABLE, null, null, "METADATA"));
    reconciler.reconcile(context, profile, noCandidate, now);
    verify(scans).upsertAssetStateIfCurrent(any());

    when(classifier.classify(any(), any(), eq(profile)))
        .thenReturn(classification(CandidateDisposition.SCANNABLE));
    PolicyEvaluationTarget fresh =
        new PolicyEvaluationTarget(11, 7, 1, null, null, ScanState.PENDING, 2, null, 4);
    PolicyEvaluationTarget reusable =
        new PolicyEvaluationTarget(
            11, 7, 1, 1L, 44L, ScanState.COMPLETE, 3, now.plusSeconds(30), 4);
    PolicyEvaluationTarget reusableAfterWaiver =
        new PolicyEvaluationTarget(
            11, 7, 1, 1L, 44L, ScanState.COMPLETE, 3, now.plusSeconds(30), 5);
    PolicyEvaluationTarget ageExpired =
        new PolicyEvaluationTarget(
            11,
            7,
            1,
            1L,
            44L,
            ScanState.COMPLETE,
            3,
            now.minusSeconds(1),
            null,
            5);
    reconciler.reconcile(context, profile, fresh, now);
    reconciler.reconcile(context, profile, reusable, now);
    reconciler.reconcile(context, profile, reusableAfterWaiver, now);
    reconciler.reconcile(context, profile, ageExpired, now);

    ArgumentCaptor<TaskDraft> drafts = ArgumentCaptor.forClass(TaskDraft.class);
    verify(scans, org.mockito.Mockito.times(4)).createTask(drafts.capture());
    assertEquals(ScanStage.CATALOG_AND_MATCH, drafts.getAllValues().getFirst().stage());
    assertEquals(ScanStage.POLICY_ONLY, drafts.getAllValues().get(1).stage());
    assertEquals(ScanStage.POLICY_ONLY, drafts.getAllValues().get(2).stage());
    assertEquals(ScanStage.MATCH_ONLY, drafts.getAllValues().getLast().stage());
    assertEquals(
        RequestReason.MAX_AGE_EXPIRED,
        drafts.getAllValues().getLast().requestReason());
    assertNotEquals(
        drafts.getAllValues().get(1).requestUuid(),
        drafts.getAllValues().get(2).requestUuid());
  }

  @Test
  void groupPolicyReconciliationReusesCompletedMembersAndScansMissingResults() {
    SecurityScanDao scans = mock(SecurityScanDao.class);
    RepositoryDao repositories = mock(RepositoryDao.class);
    AssetDao assets = mock(AssetDao.class);
    SecurityScanCandidateClassifier classifier = mock(SecurityScanCandidateClassifier.class);
    SecurityScanningProperties properties = new SecurityScanningProperties();
    properties.setEnabled(true);
    MaintenanceCursorDao cursors = mock(MaintenanceCursorDao.class);
    SecurityPolicyReconciler reconciler = new SecurityPolicyReconciler(
        scans, repositories, assets, classifier, properties, cursors);
    RepositoryRecord group = repository(100, RepositoryType.GROUP);
    RepositoryRecord member = repository(101, RepositoryType.HOSTED);
    RepositoryScanConfig config = config(100, 3);
    ScanProfile profile = profile(3L, true);
    Instant now = Instant.now();
    when(repositories.list()).thenReturn(List.of(group, member));
    when(repositories.listAllGroupMembers())
        .thenReturn(Map.of(100L, List.of("repository-101")));
    when(scans.findRepositoryConfigs(List.of(100L, 101L))).thenReturn(List.of(config));
    when(scans.listProfiles()).thenReturn(List.of(profile));
    when(cursors.tryLockLastSeenId(SecurityPolicyReconciler.WORK_CURSOR))
        .thenReturn(OptionalLong.of(0));
    when(cursors.tryLockLastSeenId(SecurityPolicyReconciler.assetCursorName(100L, 101L)))
        .thenReturn(OptionalLong.of(0));
    when(cursors.updateLastSeenId(any(), anyLong())).thenReturn(1);
    when(scans.listPolicyEvaluationTargets(
        eq(101L), eq(100L), eq(3L), eq(config.configRevision()),
        eq(null), eq(null), eq(0L), any(), anyInt()))
        .thenReturn(List.of(
            // A completed scan needs only the newly enabled group's policy context.
            new PolicyEvaluationTarget(11, 101, 1, 1L, 44L, ScanState.COMPLETE, 0, null),
            // No result for the group's profile must still schedule a full scan.
            new PolicyEvaluationTarget(12, 101, 1, null, null, null, 0, null),
            // A completed result from an older content generation cannot be reused.
            new PolicyEvaluationTarget(13, 101, 2, 1L, 45L, ScanState.COMPLETE, 0, null),
            // Previously untracked content needs its initial candidate marker.
            new PolicyEvaluationTarget(14, 101, 0, null, null, null, 0, null)));
    for (long id = 11; id <= 14; id++) {
      AssetWithBlob content = content(id, 101, id + 10);
      when(assets.findAssetWithBlobById(id)).thenReturn(Optional.of(content));
      if (id != 14) {
        long generation = id == 13 ? 2 : 1;
        when(scans.findCandidate(id)).thenReturn(Optional.of(
            new ScanCandidate(id, id + 10, generation, generation, now, now)));
      }
    }
    when(classifier.classify(any(), any(), eq(profile)))
        .thenReturn(classification(CandidateDisposition.SCANNABLE));

    reconciler.runOnce();

    ArgumentCaptor<TaskDraft> drafts = ArgumentCaptor.forClass(TaskDraft.class);
    verify(scans, org.mockito.Mockito.times(3)).createTask(drafts.capture());
    assertEquals(List.of(11L, 12L, 13L),
        drafts.getAllValues().stream().map(TaskDraft::assetId).toList());
    assertEquals(List.of(ScanStage.POLICY_ONLY, ScanStage.CATALOG_AND_MATCH,
        ScanStage.CATALOG_AND_MATCH),
        drafts.getAllValues().stream().map(TaskDraft::stage).toList());
    assertTrue(drafts.getAllValues().stream()
        .allMatch(task -> task.repositoryId() == 101 && task.profileId() == 3));
    verify(scans).markRepositoryAssetsForBackfill(101L, 13L, 1);
    verify(scans, org.mockito.Mockito.times(1))
        .markRepositoryAssetsForBackfill(anyLong(), anyLong(), anyInt());
    verify(scans, never()).upsertAssetStateIfCurrent(any());
    verify(cursors).updateLastSeenId(SecurityPolicyReconciler.assetCursorName(100L, 101L), 14L);
  }

  @Test
  void policyReconcilerTraversesGroupSourcesAndPropagatesBatchFailuresForRollback() {
    SecurityScanDao scans = mock(SecurityScanDao.class);
    RepositoryDao repositories = mock(RepositoryDao.class);
    AssetDao assets = mock(AssetDao.class);
    SecurityScanCandidateClassifier classifier = mock(SecurityScanCandidateClassifier.class);
    SecurityScanningProperties properties = new SecurityScanningProperties();
    properties.setEnabled(true);
    MaintenanceCursorDao cursors = mock(MaintenanceCursorDao.class);
    SecurityPolicyReconciler reconciler =
        new SecurityPolicyReconciler(
            scans, repositories, assets, classifier, properties, cursors);
    RepositoryRecord group = repository(100, RepositoryType.GROUP);
    RepositoryRecord member = repository(101, RepositoryType.HOSTED);
    RepositoryScanConfig config = config(100, 3);
    ScanProfile profile = profile(3L, true);
    when(repositories.list()).thenReturn(List.of(group, member));
    when(repositories.listAllGroupMembers())
        .thenReturn(Map.of(100L, List.of("repository-101")));
    when(scans.findRepositoryConfigs(List.of(100L, 101L))).thenReturn(List.of(config));
    when(scans.listProfiles()).thenReturn(List.of(profile));
    when(scans.listPolicies()).thenReturn(List.of());
    when(cursors.tryLockLastSeenId(SecurityPolicyReconciler.WORK_CURSOR))
        .thenReturn(OptionalLong.of(0));
    when(cursors.tryLockLastSeenId(
        SecurityPolicyReconciler.assetCursorName(100L, 101L)))
        .thenReturn(OptionalLong.of(0));
    when(cursors.updateLastSeenId(any(), anyLong())).thenReturn(1);
    when(scans.listPolicyEvaluationTargets(
        eq(101L), eq(100L), eq(3L), anyLong(), eq(null), eq(null), eq(0L), any(), anyInt()))
        .thenReturn(List.of());

    reconciler.runOnce();

    verify(scans).listPolicyEvaluationTargets(
        eq(101L), eq(100L), eq(3L), anyLong(), eq(null), eq(null), eq(0L), any(), anyInt());
    when(repositories.list()).thenThrow(new IllegalStateException("temporary"));
    assertThrows(IllegalStateException.class, reconciler::runOnce);
  }

  @Test
  void policyReconcilerChargesEmptyContextsAgainstTheVisitBudget() {
    SecurityScanDao scans = mock(SecurityScanDao.class);
    RepositoryDao repositories = mock(RepositoryDao.class);
    SecurityScanningProperties properties = new SecurityScanningProperties();
    properties.setEnabled(true);
    properties.getWorker().setSnapshotRematchBatchSize(10);
    properties.getWorker().setSnapshotRematchMaxBatches(2);
    MaintenanceCursorDao cursors = mock(MaintenanceCursorDao.class);
    SecurityPolicyReconciler reconciler = new SecurityPolicyReconciler(
        scans,
        repositories,
        mock(AssetDao.class),
        mock(SecurityScanCandidateClassifier.class),
        properties,
        cursors);
    RepositoryRecord first = repository(10, RepositoryType.HOSTED);
    RepositoryRecord second = repository(20, RepositoryType.HOSTED);
    RepositoryRecord third = repository(30, RepositoryType.HOSTED);
    when(repositories.list()).thenReturn(List.of(first, second, third));
    when(repositories.listAllGroupMembers()).thenReturn(Map.of());
    when(scans.findRepositoryConfigs(List.of(10L, 20L, 30L))).thenReturn(List.of(
        config(10, 3), config(20, 3), config(30, 3)));
    when(scans.listProfiles()).thenReturn(List.of(profile(3L, true)));
    when(scans.listPolicies()).thenReturn(List.of());
    when(cursors.tryLockLastSeenId(any())).thenReturn(OptionalLong.of(0));
    when(cursors.updateLastSeenId(any(), anyLong())).thenReturn(1);

    reconciler.runOnce();

    verify(scans).listPolicyEvaluationTargets(
        eq(10L), eq(10L), eq(3L), anyLong(), eq(null), eq(null), eq(0L), any(), eq(10));
    verify(scans).listPolicyEvaluationTargets(
        eq(20L), eq(20L), eq(3L), anyLong(), eq(null), eq(null), eq(0L), any(), eq(10));
    verify(scans, org.mockito.Mockito.never()).listPolicyEvaluationTargets(
        eq(30L), eq(30L), eq(3L), anyLong(), eq(null), eq(null), eq(0L), any(), anyInt());
    verify(cursors).updateLastSeenId(SecurityPolicyReconciler.WORK_CURSOR, 2L);
  }

  @Test
  void policyReconcilerRotatesAOneItemBudgetAcrossRepositoryContexts() {
    SecurityScanDao scans = mock(SecurityScanDao.class);
    RepositoryDao repositories = mock(RepositoryDao.class);
    AssetDao assets = mock(AssetDao.class);
    SecurityScanCandidateClassifier classifier = mock(SecurityScanCandidateClassifier.class);
    SecurityScanningProperties properties = new SecurityScanningProperties();
    properties.setEnabled(true);
    properties.getWorker().setSnapshotRematchBatchSize(1);
    properties.getWorker().setSnapshotRematchMaxBatches(1);
    MaintenanceCursorDao cursors = mock(MaintenanceCursorDao.class);
    SecurityPolicyReconciler reconciler =
        new SecurityPolicyReconciler(
            scans, repositories, assets, classifier, properties, cursors);
    RepositoryRecord first = repository(10, RepositoryType.HOSTED);
    RepositoryRecord second = repository(20, RepositoryType.HOSTED);
    RepositoryScanConfig firstConfig = config(10, 3);
    RepositoryScanConfig secondConfig = config(20, 3);
    ScanProfile profile = profile(3L, true);
    when(repositories.list()).thenReturn(List.of(first, second));
    when(repositories.listAllGroupMembers()).thenReturn(Map.of());
    when(scans.findRepositoryConfigs(List.of(10L, 20L)))
        .thenReturn(List.of(firstConfig, secondConfig));
    when(scans.listProfiles()).thenReturn(List.of(profile));
    when(scans.listPolicies()).thenReturn(List.of());
    Map<String, Long> durableCursors = new HashMap<>();
    when(cursors.tryLockLastSeenId(any())).thenAnswer(invocation ->
        OptionalLong.of(durableCursors.getOrDefault(invocation.getArgument(0), 0L)));
    when(cursors.updateLastSeenId(any(), anyLong())).thenAnswer(invocation -> {
      durableCursors.put(invocation.getArgument(0), invocation.getArgument(1));
      return 1;
    });
    Instant now = Instant.now();
    PolicyEvaluationTarget firstTarget =
        new PolicyEvaluationTarget(101, 10, 1, null, null, ScanState.PENDING, 0, null);
    PolicyEvaluationTarget secondTarget =
        new PolicyEvaluationTarget(201, 20, 1, null, null, ScanState.PENDING, 0, null);
    when(scans.listPolicyEvaluationTargets(
        eq(10L), eq(10L), eq(3L), anyLong(), eq(null), eq(null), eq(0L), any(), eq(1)))
        .thenReturn(List.of(firstTarget));
    when(scans.listPolicyEvaluationTargets(
        eq(20L), eq(20L), eq(3L), anyLong(), eq(null), eq(null), eq(0L), any(), eq(1)))
        .thenReturn(List.of(secondTarget));
    AssetWithBlob firstContent = content(101, 10, 301);
    AssetWithBlob secondContent = content(201, 20, 401);
    when(assets.findAssetWithBlobById(101L)).thenReturn(Optional.of(firstContent));
    when(assets.findAssetWithBlobById(201L)).thenReturn(Optional.of(secondContent));
    when(scans.findCandidate(101L))
        .thenReturn(Optional.of(new ScanCandidate(101, 301L, 1, 0, now, now)));
    when(scans.findCandidate(201L))
        .thenReturn(Optional.of(new ScanCandidate(201, 401L, 1, 0, now, now)));
    when(classifier.classify(any(), any(), eq(profile)))
        .thenReturn(classification(CandidateDisposition.SCANNABLE));

    reconciler.runOnce();
    reconciler.runOnce();

    verify(scans).listPolicyEvaluationTargets(
        eq(10L), eq(10L), eq(3L), anyLong(), eq(null), eq(null), eq(0L), any(), eq(1));
    verify(scans).listPolicyEvaluationTargets(
        eq(20L), eq(20L), eq(3L), anyLong(), eq(null), eq(null), eq(0L), any(), eq(1));
    verify(scans, org.mockito.Mockito.times(2)).createTask(any());
    assertEquals(2, durableCursors.get(SecurityPolicyReconciler.WORK_CURSOR));
  }

  private static SecurityScanCandidateClassifier.Classification classification(
      CandidateDisposition disposition) {
    return new SecurityScanCandidateClassifier.Classification(
        disposition, SubjectKind.ASSET_BLOB, TargetClassification.PACKAGE, "SCANNABLE");
  }

  private static ScanProfile profile(long id, boolean enabled) {
    return new ScanProfile(
        id,
        "profile-" + id,
        enabled,
        "syft",
        "grype",
        List.of("vulnerability"),
        Map.of(),
        1024 * 1024,
        1000,
        4 * 1024 * 1024,
        1024 * 1024,
        2,
        60,
        OciPlatformPolicy.REQUIRED_SET,
        List.of("linux/amd64"),
        "a".repeat(64),
        1,
        Instant.now(),
        Instant.now());
  }

  private static RepositoryScanConfig config(long repositoryId, long profileId) {
    return new RepositoryScanConfig(
        repositoryId,
        true,
        profileId,
        true,
        true,
        EnforcementMode.AUDIT,
        PolicyAction.BLOCK,
        PolicyAction.BLOCK,
        PolicyAction.BLOCK,
        3600L,
        null,
        1,
        Instant.now(),
        Instant.now());
  }

  private static RepositoryRecord repository(long id, RepositoryType type) {
    RepositoryRecord repository = mock(RepositoryRecord.class);
    when(repository.id()).thenReturn(id);
    when(repository.name()).thenReturn("repository-" + id);
    when(repository.type()).thenReturn(type);
    return repository;
  }

  private static AssetWithBlob content(long assetId, long repositoryId, long blobId) {
    AssetRecord asset = mock(AssetRecord.class);
    when(asset.id()).thenReturn(assetId);
    when(asset.assetBlobId()).thenReturn(blobId);
    when(asset.repositoryId()).thenReturn(repositoryId);
    when(asset.format()).thenReturn(RepositoryFormat.MAVEN2);
    when(asset.kind()).thenReturn("artifact");
    AssetBlobRecord blob = mock(AssetBlobRecord.class);
    when(blob.id()).thenReturn(blobId);
    when(blob.sha256()).thenReturn("a".repeat(64));
    when(blob.size()).thenReturn(100L);
    return new AssetWithBlob(asset, blob);
  }

  private static ScannerSnapshot snapshot(
      long id, boolean ready, String database, Instant updatedAt, String fingerprint) {
    return new ScannerSnapshot(
        id,
        "adapter",
        ScannerContract.API_VERSION,
        "grype",
        "2",
        database,
        updatedAt,
        "cap",
        fingerprint,
        Instant.now(),
        ready,
        Map.of());
  }

  private static MatchResponse matchResponse(Instant databaseUpdatedAt) {
    return new MatchResponse(
        "adapter",
        "1",
        "grype",
        "2",
        "db-2",
        databaseUpdatedAt,
        "capability",
        ScanCompleteness.COMPLETE,
        "{}".getBytes(),
        List.of(),
        Map.of());
  }
}
