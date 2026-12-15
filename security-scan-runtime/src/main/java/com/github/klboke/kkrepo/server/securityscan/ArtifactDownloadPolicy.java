package com.github.klboke.kkrepo.server.securityscan;

import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.persistence.jdbc.api.AssetDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.SecurityScanDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.SecurityScanDao.AssetPolicyState;
import com.github.klboke.kkrepo.persistence.jdbc.api.SecurityScanDao.AssetSecurityState;
import com.github.klboke.kkrepo.persistence.jdbc.api.SecurityScanDao.DownloadPolicyContext;
import com.github.klboke.kkrepo.persistence.jdbc.api.SecurityScanDao.DownloadPolicySnapshot;
import com.github.klboke.kkrepo.persistence.jdbc.api.SecurityScanDao.RepositoryScanConfig;
import com.github.klboke.kkrepo.persistence.jdbc.api.SecurityScanDao.ScanCandidate;
import com.github.klboke.kkrepo.persistence.jdbc.api.SecurityScanDao.ScanPolicy;
import com.github.klboke.kkrepo.persistence.jdbc.api.SecurityScanDao.ScanProfile;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.RepositoryRecord;
import com.github.klboke.kkrepo.security.scan.ScanEnums.CandidateDisposition;
import com.github.klboke.kkrepo.security.scan.ScanEnums.EnforcementMode;
import com.github.klboke.kkrepo.security.scan.ScanEnums.PolicyAction;
import com.github.klboke.kkrepo.security.scan.ScanEnums.PolicyDecision;
import com.github.klboke.kkrepo.security.scan.ScanEnums.ScanState;
import com.github.klboke.kkrepo.server.cleanup.CleanupUsageTracker;
import com.github.klboke.kkrepo.server.runtime.OciReadPolicy;
import com.github.klboke.kkrepo.server.runtime.RepositoryRequestAttributes;
import io.micrometer.core.instrument.Timer;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

/**
 * Evaluates the concrete member asset after repository resolution and before any response body is
 * opened. All authoritative inputs are loaded in one database snapshot query; no node-local cache
 * is used for blocking.
 */
@Service
public class ArtifactDownloadPolicy implements OciReadPolicy {
  public static final String INTERNAL_SCANNER_REQUEST_ATTRIBUTE =
      RepositoryRequestAttributes.INTERNAL_SCANNER_REQUEST;
  private static final int DEFAULT_RETRY_AFTER_SECONDS = 30;

  private final SecurityScanDao scans;
  private final SecurityScanCandidateClassifier classifier;
  private final SecurityScanningProperties properties;
  private final SecurityScanMetrics metrics;
  private final AssetDao assets;
  private final CleanupUsageTracker cleanupUsage;

  @Autowired
  public ArtifactDownloadPolicy(
      SecurityScanDao scans,
      SecurityScanCandidateClassifier classifier,
      SecurityScanningProperties properties,
      SecurityScanMetrics metrics,
      AssetDao assets,
      CleanupUsageTracker cleanupUsage) {
    this.scans = scans;
    this.classifier = classifier;
    this.properties = properties;
    this.metrics = metrics;
    this.assets = assets;
    this.cleanupUsage = cleanupUsage;
  }

  public ArtifactDownloadPolicy(
      SecurityScanDao scans,
      SecurityScanCandidateClassifier classifier,
      SecurityScanningProperties properties,
      SecurityScanMetrics metrics,
      AssetDao assets) {
    this(scans, classifier, properties, metrics, assets, null);
  }

  public ArtifactDownloadPolicy(
      SecurityScanDao scans,
      SecurityScanCandidateClassifier classifier,
      SecurityScanningProperties properties,
      SecurityScanMetrics metrics) {
    this(scans, classifier, properties, metrics, null, null);
  }

  public Decision beforeRead(long assetId, long servedBlobId) {
    return beforeRead(assetId, servedBlobId, requestEntryRepositoryId());
  }

  public Decision beforeRead(long assetId, long servedBlobId, Long entryRepositoryId) {
    return beforeRead(assetId, servedBlobId, entryRepositoryId, entryRepositoryId);
  }

  /** Evaluates against the request entry while recording usage for the concrete source. */
  @Override
  public void beforeReadFromRepository(
      long assetId, long servedBlobId, long sourceRepositoryId) {
    beforeRead(
        assetId, servedBlobId, sourceRepositoryId, requestEntryRepositoryId());
  }

  private Decision beforeRead(
      long assetId,
      long servedBlobId,
      Long sourceRepositoryId,
      Long entryRepositoryId) {
    Decision decision = shouldEvaluateCurrentRequest()
        ? evaluateSnapshots(
            () -> scans.findDownloadPolicySnapshots(assetId, entryRepositoryId).stream()
                .map(snapshot -> bindServedBlobSnapshot(snapshot, servedBlobId))
                .toList(),
            false)
        : Decision.allow();
    recordDownload(assetId, sourceRepositoryId);
    return decision;
  }

  /**
   * Prevents a cached or just-written asset row from borrowing policy state from another blob
   * generation with the same stable asset ID.
   */
  private static DownloadPolicySnapshot bindServedBlobSnapshot(
      DownloadPolicySnapshot snapshot, long servedBlobId) {
    ScanCandidate candidate = snapshot.candidate();
    if (candidate == null
        || candidate.assetBlobId() == null
        || candidate.assetBlobId() != servedBlobId) {
      return pendingSnapshot(
          snapshot.sourceRepositoryId(),
          snapshot.format(),
          snapshot.path(),
          snapshot.kind(),
          snapshot.contentType(),
          snapshot.blobSize(),
          new DownloadPolicyContext(snapshot.config(), snapshot.profile()));
    }
    return snapshot;
  }

  @Override
  public void beforeGroupCacheRead(GroupCacheRead read) {
    beforeGroupCacheRead(
        read.sourceAssetId(), read.sourceBlobId(), read.sourceRepositoryId(), read.format(),
        read.path(), read.kind(), read.contentType(), read.contentLength(), read.entryRepositoryId());
  }

  /**
   * Enforces a Maven group cache hit against its concrete hosted/proxy source.
   *
   * <p>The persisted source identity keeps ordinary cache hits on the same single snapshot query
   * as direct reads. If the source asset disappeared while the group cache is still fresh, policy
   * contexts are evaluated as pending instead of silently allowing an empty synthetic-group
   * result.
   */
  public Decision beforeGroupCacheRead(
      long sourceAssetId,
      long sourceBlobId,
      long sourceRepositoryId,
      RepositoryFormat format,
      String path,
      String kind,
      String contentType,
      long contentLength,
      long entryRepositoryId) {
    Decision decision = shouldEvaluateCurrentRequest()
        ? evaluateSnapshots(
            () -> {
              List<DownloadPolicySnapshot> snapshots =
                  scans.findDownloadPolicySnapshots(sourceAssetId, entryRepositoryId);
              if (!snapshots.isEmpty()) {
                return snapshots.stream()
                    .map(snapshot -> bindGroupCacheSnapshot(
                        snapshot,
                        sourceBlobId,
                        sourceRepositoryId,
                        format,
                        path,
                        kind,
                        contentType,
                        contentLength))
                    .toList();
              }
              return scans.findDownloadPolicyContexts(sourceRepositoryId, entryRepositoryId).stream()
                  .map(context -> pendingSnapshot(
                      sourceRepositoryId,
                      format,
                      path,
                      kind,
                      contentType,
                      contentLength,
                      context))
                  .toList();
            },
            false)
        : Decision.allow();
    recordDownload(sourceAssetId, sourceRepositoryId);
    return decision;
  }

  /**
   * Binds a group-cache policy decision to the blob whose bytes the cache row actually serves.
   *
   * <p>A Maven member overwrite keeps the asset ID stable. If candidate discovery has already
   * advanced that asset to another blob, reusing its policy state for the old cached bytes would
   * authorize the wrong content generation. Such rows deliberately follow the configured pending
   * action. When discovery still points at the cached blob, its existing generation-specific scan
   * state remains valid even if the member asset has concurrently moved on.
   */
  private static DownloadPolicySnapshot bindGroupCacheSnapshot(
      DownloadPolicySnapshot snapshot,
      long sourceBlobId,
      long sourceRepositoryId,
      RepositoryFormat format,
      String path,
      String kind,
      String contentType,
      long contentLength) {
    ScanCandidate candidate = snapshot.candidate();
    if (candidate == null
        || candidate.assetBlobId() == null
        || candidate.assetBlobId() != sourceBlobId) {
      return pendingSnapshot(
          sourceRepositoryId,
          format,
          path,
          kind,
          contentType,
          contentLength,
          new DownloadPolicyContext(snapshot.config(), snapshot.profile()));
    }
    return new DownloadPolicySnapshot(
        snapshot.assetId(),
        sourceRepositoryId,
        format,
        path,
        kind,
        contentType,
        Math.max(0, contentLength),
        snapshot.config(),
        snapshot.profile(),
        candidate,
        snapshot.assetState(),
        snapshot.policy(),
        snapshot.policyState(),
        snapshot.requiredWaiverRevision());
  }

  private Decision beforePendingRead(
      long sourceRepositoryId,
      RepositoryFormat format,
      String path,
      String kind,
      String contentType,
      long contentLength) {
    if (!shouldEvaluateCurrentRequest()) return Decision.allow();
    Long entryRepositoryId = requestEntryRepositoryId();
    return evaluateSnapshots(
        () -> scans.findDownloadPolicyContexts(sourceRepositoryId, entryRepositoryId).stream()
            .map(context -> pendingSnapshot(
                sourceRepositoryId,
                format,
                path,
                kind,
                contentType,
                contentLength,
                context))
            .toList(),
        false);
  }

  @Override
  public void checkPendingOciImage(long sourceRepositoryId, String imageName) {
    beforePendingOciImageRead(sourceRepositoryId, imageName);
  }

  @Override
  public void checkManifestReferences(
      List<Long> assetIds, boolean referencesTruncated, long sourceRepositoryId) {
    beforeReadAll(assetIds, referencesTruncated, sourceRepositoryId);
  }

  /**
   * Applies pending policy to a proxy layer whose OCI manifest is not cached yet.
   *
   * <p>A hosted unreferenced blob can legitimately be part of an upload in progress, but a proxy
   * blob is already downloadable remote content. Until its manifest provides the scan subject,
   * model that image as an applicable pending OCI manifest instead of classifying the layer itself
   * as non-applicable.
   */
  public Decision beforePendingOciImageRead(long sourceRepositoryId, String imageName) {
    return beforePendingRead(
        sourceRepositoryId,
        RepositoryFormat.DOCKER,
        "docker/manifests/" + (imageName == null ? "" : imageName) + "/pending",
        "MANIFEST",
        "application/vnd.oci.image.manifest.v1+json",
        0);
  }

  /**
   * Evaluates a bounded set of manifest assets that authorize one shared Docker blob.
   *
   * <p>The DAO loads the batch in one statement; the strictest applicable manifest decision wins.
   */
  public Decision beforeReadAll(List<Long> assetIds) {
    return beforeReadAll(assetIds, false, requestEntryRepositoryId());
  }

  /**
   * Evaluates a bounded shared-blob reference set.
   *
   * <p>If {@code referencesTruncated} is true, an applicable enforcement configuration fails
   * closed instead of issuing additional hot-path queries whose count depends on tag cardinality.
   */
  public Decision beforeReadAll(List<Long> assetIds, boolean referencesTruncated) {
    return beforeReadAll(assetIds, referencesTruncated, requestEntryRepositoryId());
  }

  public Decision beforeReadAll(
      List<Long> assetIds, boolean referencesTruncated, Long sourceRepositoryId) {
    List<Long> ids = assetIds == null
        ? List.of()
        : assetIds.stream()
            .filter(java.util.Objects::nonNull)
            .filter(id -> id > 0)
            .distinct()
            .toList();
    if (ids.isEmpty()) return Decision.allow();
    boolean truncated =
        referencesTruncated || ids.size() > SecurityScanDao.MAX_DOWNLOAD_POLICY_BATCH;
    if (ids.size() > SecurityScanDao.MAX_DOWNLOAD_POLICY_BATCH) {
      ids = ids.subList(0, SecurityScanDao.MAX_DOWNLOAD_POLICY_BATCH);
    }
    List<Long> boundedIds = ids;
    Decision decision = shouldEvaluateCurrentRequest()
        ? evaluateSnapshots(
            () -> scans.findDownloadPolicySnapshots(boundedIds, requestEntryRepositoryId()),
            truncated)
        : Decision.allow();
    boundedIds.forEach(assetId -> recordDownload(assetId, sourceRepositoryId));
    return decision;
  }

  private Decision evaluateSnapshots(
      java.util.function.Supplier<List<DownloadPolicySnapshot>> snapshotLoader,
      boolean referencesTruncated) {
    Timer.Sample sample = metrics.start();
    String format = null;
    String outcome = "allow";
    try {
      List<DownloadPolicySnapshot> snapshots = snapshotLoader.get();
      for (DownloadPolicySnapshot snapshot : snapshots) {
        if (format == null && snapshot.format() != null) {
          format = snapshot.format().name();
        }
      }
      boolean enforcedOverflow = referencesTruncated
          && snapshots.stream()
              .map(DownloadPolicySnapshot::config)
              .anyMatch(config ->
                  config.enabled() && config.enforcementMode() == EnforcementMode.ENFORCE);
      if (enforcedOverflow) {
        metrics.recordPolicy(format, PolicyDecision.BLOCK_PENDING, true);
        outcome = "block";
        throw new ArtifactPolicyException(
            PolicyDecision.BLOCK_PENDING, DEFAULT_RETRY_AFTER_SECONDS);
      }
      List<Evaluation> evaluations = new ArrayList<>(snapshots.size());
      for (DownloadPolicySnapshot snapshot : snapshots) {
        RepositoryScanConfig config = snapshot.config();
        if (!config.enabled()) continue;
        ScanProfile profile = snapshot.profile();
        if (profile == null || !profile.enabled()) {
          evaluations.add(action(
              config, config.failureAction(), PolicyDecision.BLOCK_SCAN_FAILED));
          continue;
        }
        var classification = classifier.classify(
            snapshot.format(),
            snapshot.path(),
            snapshot.kind(),
            snapshot.contentType(),
            snapshot.blobSize(),
            profile);
        if (classification.disposition() == CandidateDisposition.NOT_APPLICABLE) {
          evaluations.add(new Evaluation(config, PolicyDecision.ALLOW, false));
          continue;
        }
        if (classification.disposition() == CandidateDisposition.REJECTED_BY_LIMIT) {
          evaluations.add(action(
              config, config.failureAction(), PolicyDecision.BLOCK_SCAN_FAILED));
          continue;
        }
        evaluations.add(evaluate(snapshot));
      }
      Evaluation strictest = evaluations.stream()
          .max(Comparator.comparingInt(ArtifactDownloadPolicy::rank))
          .orElse(null);
      if (strictest == null) return Decision.allow();
      boolean enforce = strictest.config().enforcementMode() == EnforcementMode.ENFORCE;
      metrics.recordPolicy(format, strictest.decision(), enforce);
      if (enforce && strictest.blocked()) {
        outcome = "block";
        throw new ArtifactPolicyException(
            strictest.decision(), DEFAULT_RETRY_AFTER_SECONDS);
      }
      outcome = !enforce && strictest.blocked() ? "shadow" : "allow";
      return new Decision(strictest.decision(), enforce, !enforce && strictest.blocked());
    } catch (RuntimeException e) {
      if (!"block".equals(outcome)) outcome = "error";
      throw e;
    } finally {
      metrics.recordPolicyEvaluation(format, outcome, sample);
    }
  }

  private Evaluation evaluate(DownloadPolicySnapshot snapshot) {
    RepositoryScanConfig config = snapshot.config();
    ScanCandidate candidate = snapshot.candidate();
    AssetSecurityState state = snapshot.assetState();
    if (candidate == null || state == null
        || state.contentGeneration() != candidate.contentGeneration()) {
      return action(config, config.pendingAction(), PolicyDecision.BLOCK_PENDING);
    }
    if (state.scanState() == ScanState.NOT_APPLICABLE) {
      return new Evaluation(config, PolicyDecision.ALLOW, false);
    }
    return switch (state.scanState()) {
      case PENDING, RUNNING, STALE ->
          action(config, config.pendingAction(), PolicyDecision.BLOCK_PENDING);
      case FAILED, CANCELLED ->
          action(config, config.failureAction(), PolicyDecision.BLOCK_SCAN_FAILED);
      case PARTIAL, COMPLETE -> evaluateMaterializedPolicy(snapshot, candidate, state);
      case NOT_APPLICABLE -> new Evaluation(config, PolicyDecision.ALLOW, false);
    };
  }

  private static DownloadPolicySnapshot pendingSnapshot(
      long sourceRepositoryId,
      RepositoryFormat format,
      String path,
      String kind,
      String contentType,
      long contentLength,
      DownloadPolicyContext context) {
    return new DownloadPolicySnapshot(
        0,
        sourceRepositoryId,
        format,
        path,
        kind,
        contentType,
        Math.max(0, contentLength),
        context.config(),
        context.profile(),
        null,
        null,
        null,
        null,
        0);
  }

  private Evaluation evaluateMaterializedPolicy(
      DownloadPolicySnapshot snapshot,
      ScanCandidate candidate,
      AssetSecurityState state) {
    RepositoryScanConfig config = snapshot.config();
    Instant now = Instant.now();
    ScanPolicy currentPolicy = snapshot.policy();
    AssetPolicyState policyState = snapshot.policyState();
    boolean policyMismatch = config.policyId() == null
        ? policyState != null
            && (policyState.policyId() != null || policyState.policyRevision() != null)
        : currentPolicy == null
            || policyState == null
            || policyState.policyId() == null
            || !policyState.policyId().equals(currentPolicy.id())
            || policyState.policyRevision() == null
            || policyState.policyRevision() != currentPolicy.revision();
    if (policyState == null
        || policyState.contentGeneration() != candidate.contentGeneration()
        || !java.util.Objects.equals(policyState.latestScanRunId(), state.latestScanRunId())
        || policyState.configRevision() != config.configRevision()
        || policyState.waiverRevision() < snapshot.requiredWaiverRevision()
        || policyMismatch
        || (policyState.staleAt() != null && !policyState.staleAt().isAfter(now))
        || (policyState.nextWaiverExpiry() != null
            && !policyState.nextWaiverExpiry().isAfter(now))) {
      return action(config, config.pendingAction(), PolicyDecision.BLOCK_PENDING);
    }
    PolicyDecision decision = policyState.policyDecision() == null
        ? PolicyDecision.ALLOW : policyState.policyDecision();
    return new Evaluation(config, decision, decision.blocked());
  }

  private static Evaluation action(
      RepositoryScanConfig config, PolicyAction action, PolicyDecision blockedDecision) {
    return action == PolicyAction.BLOCK
        ? new Evaluation(config, blockedDecision, true)
        : new Evaluation(config, PolicyDecision.ALLOW, false);
  }

  private static int rank(Evaluation evaluation) {
    if (!evaluation.blocked()) return 0;
    int enforcementRank =
        evaluation.config().enforcementMode() == EnforcementMode.ENFORCE ? 100 : 0;
    return enforcementRank + switch (evaluation.decision()) {
      case BLOCK_PENDING -> 1;
      case BLOCK_PARTIAL -> 2;
      case BLOCK_SCAN_FAILED -> 3;
      case BLOCK_VULNERABILITY -> 4;
      case ALLOW -> 0;
    };
  }

  private Long requestEntryRepositoryId() {
    if (!(RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attrs)) {
      return null;
    }
    Object repositoryId = attrs.getRequest().getAttribute(
        RepositoryRequestAttributes.ENTRY_REPOSITORY_ID);
    if (repositoryId instanceof Number number) {
      return number.longValue();
    }
    Object value = attrs.getRequest().getAttribute(
        RepositoryRequestAttributes.REPOSITORY_RECORD);
    return value instanceof RepositoryRecord repository ? repository.id() : null;
  }

  /**
   * Returns whether download enforcement can affect the current request.
   *
   * <p>Protocol adapters use this cheap check before issuing any security-scanning lookup. It also
   * keeps the scanner's own artifact stream outside the enforcement path.
   */
  public boolean shouldEvaluateCurrentRequest() {
    return properties.isEnabled() && !internalScannerRequest();
  }

  /** Cold bytes may be released only when neither the source nor entry group enables scanning. */
  @Override
  public boolean allowsProgressiveRead(long sourceRepositoryId) {
    if (!shouldEvaluateCurrentRequest()) return true;
    return scans.findDownloadPolicyContexts(sourceRepositoryId, requestEntryRepositoryId()).stream()
        .noneMatch(context -> context.config() != null && context.config().enabled());
  }

  /** Cheap guard for protocol paths that need a repository-wide reference lookup. */
  @Override
  public boolean shouldInspectDownload(Long sourceRepositoryId) {
    return shouldEvaluateCurrentRequest()
        || (isExternalGetRequest()
            && cleanupUsage != null
            && cleanupUsage.isTracked(sourceRepositoryId));
  }

  private void recordDownload(long assetId, Long sourceRepositoryId) {
    if (assetId <= 0 || !isExternalGetRequest()) {
      return;
    }
    if (cleanupUsage != null) {
      cleanupUsage.record(assetId, sourceRepositoryId);
    } else if (assets != null) {
      assets.touchLastDownloaded(assetId, Instant.now());
    }
  }

  private boolean isExternalGetRequest() {
    if (internalScannerRequest()
        || !(RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attrs)) {
      return false;
    }
    return "GET".equalsIgnoreCase(attrs.getRequest().getMethod());
  }

  private boolean internalScannerRequest() {
    if (!(RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attrs)) {
      return false;
    }
    return Boolean.TRUE.equals(
        attrs.getRequest().getAttribute(INTERNAL_SCANNER_REQUEST_ATTRIBUTE));
  }

  private record Evaluation(
      RepositoryScanConfig config, PolicyDecision decision, boolean blocked) {}

  public record Decision(PolicyDecision decision, boolean enforced, boolean shadowBlocked) {
    static Decision allow() {
      return new Decision(PolicyDecision.ALLOW, false, false);
    }
  }
}
