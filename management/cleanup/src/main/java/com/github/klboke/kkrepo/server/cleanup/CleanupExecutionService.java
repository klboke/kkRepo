package com.github.klboke.kkrepo.server.cleanup;

import com.github.klboke.kkrepo.persistence.jdbc.api.CleanupPolicyDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.CleanupPolicyDao.ClaimedRunRepository;
import com.github.klboke.kkrepo.persistence.jdbc.api.CleanupPolicyDao.CleanupProtection;
import com.github.klboke.kkrepo.persistence.jdbc.api.CleanupPolicyDao.CleanupRun;
import com.github.klboke.kkrepo.persistence.jdbc.api.CleanupPolicyDao.CleanupRunItem;
import com.github.klboke.kkrepo.persistence.jdbc.api.RepositoryDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.RepositoryRecord;
import com.github.klboke.kkrepo.server.browse.RepositoryContentDeletionService;
import com.github.klboke.kkrepo.server.browse.RepositoryContentDeletionService.CleanupDeleteSubject;
import com.github.klboke.kkrepo.server.cleanup.CleanupSubjectScanner.Candidate;
import com.github.klboke.kkrepo.server.cleanup.CleanupSubjectScanner.Subject;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.annotation.Isolation;

/** Performs the final native lock, fence, usage, protection and content checks with deletion. */
@Service
public class CleanupExecutionService {
  private final CleanupPolicyDao cleanupDao;
  private final RepositoryDao repositoryDao;
  private final CleanupSubjectScanner scanner;
  private final RepositoryContentDeletionService deletionService;
  private final Clock clock;

  @Autowired
  public CleanupExecutionService(
      CleanupPolicyDao cleanupDao,
      RepositoryDao repositoryDao,
      CleanupSubjectScanner scanner,
      RepositoryContentDeletionService deletionService) {
    this(cleanupDao, repositoryDao, scanner, deletionService, Clock.systemUTC());
  }

  CleanupExecutionService(
      CleanupPolicyDao cleanupDao,
      RepositoryDao repositoryDao,
      CleanupSubjectScanner scanner,
      RepositoryContentDeletionService deletionService,
      Clock clock) {
    this.cleanupDao = cleanupDao;
    this.repositoryDao = repositoryDao;
    this.scanner = scanner;
    this.deletionService = deletionService;
    this.clock = clock;
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public ExecutionResult apply(
      ClaimedRunRepository claim,
      CleanupRun run,
      Candidate candidate,
      String actorId) {
    return applyBatch(claim, run, List.of(candidate), actorId).getFirst();
  }

  /** Revalidates and deletes one bounded protocol family in a single fenced transaction. */
  @Transactional(isolation = Isolation.READ_COMMITTED)
  public List<ExecutionResult> applyBatch(
      ClaimedRunRepository claim,
      CleanupRun run,
      List<Candidate> candidates,
      String actorId) {
    if (candidates == null || candidates.isEmpty()) return List.of();
    Instant now = databaseNow();
    if (!cleanupDao.lockCurrentRunRepositoryLease(
        claim.id(), claim.leaseToken(), claim.fencingToken(), now)) {
      throw new CleanupFenceLostException(claim.id());
    }
    if (cleanupDao.isRunCancellationRequested(run.id())) {
      return persistRunItems(claim.id(), candidates, repeated(
          candidates.size(),
          new ExecutionResult("CANCELLED", 0, null, Map.of("cancelled", true))), now);
    }
    if (cleanupDao.findPolicy(run.policyId()).isEmpty()) {
      return persistRunItems(
          claim.id(), candidates,
          repeated(candidates.size(), stale("policy is no longer active")), now);
    }
    boolean stillTargeted = cleanupDao.listTargets(run.policyId()).stream()
        .anyMatch(target -> target.id() == claim.repositoryId());
    if (!stillTargeted) {
      return persistRunItems(
          claim.id(), candidates,
          repeated(
              candidates.size(),
              stale("repository is no longer targeted by the policy")),
          now);
    }

    RepositoryRecord repository = repositoryDao.findById(claim.repositoryId()).orElse(null);
    if (repository == null || !repository.online() || repository.format() != claim.format()
        || repository.format() == com.github.klboke.kkrepo.core.RepositoryFormat.GITLFS
        || repository.format() == com.github.klboke.kkrepo.core.RepositoryFormat.OHPM
        || repository.format() == com.github.klboke.kkrepo.core.RepositoryFormat.WINGET) {
      return persistRunItems(
          claim.id(), candidates,
          repeated(candidates.size(), stale("repository state changed")), now);
    }
    scanner.lockPackageRoots(repository, candidates.stream()
        .map(candidate -> candidate.subject().deletePath()).toList());
    List<ExecutionResult> results = new ArrayList<>(
        java.util.Collections.nCopies(candidates.size(), null));
    List<CleanupDeleteSubject> deletions = new ArrayList<>();
    List<Integer> deletionIndexes = new ArrayList<>();
    var boundaries = new java.util.HashMap<String, java.util.function.Predicate<Subject>>();
    for (int index = 0; index < candidates.size(); index++) {
      Subject expected = candidates.get(index).subject();
      Subject current = scanner.resolveLocked(
          repository, expected.kind(), expected.identityId(), expected.deletePath()).orElse(null);
      if (current == null) {
        results.set(index,
            new ExecutionResult("SKIPPED_MISSING", 0, null, Map.of("missing", true)));
        continue;
      }
      if (expected.contentToken() != null
          && !Objects.equals(expected.contentToken(), current.contentToken())) {
        results.set(index, stale("content token changed"));
        continue;
      }
      if (expected.usageRevision() != current.usageRevision()) {
        results.set(index, stale("usage revision changed"));
        continue;
      }
      if (Boolean.TRUE.equals(run.criteriaSnapshot().get(CleanupCriteria.DOWNLOAD_FALLBACK))
          && (!Objects.equals(expected.downloadAgeAt(), current.downloadAgeAt())
              || !Objects.equals(expected.lastDownloadedAt(), current.lastDownloadedAt()))) {
        results.set(index, stale("download activity changed"));
        continue;
      }
      var retained = candidates.get(index).retainedIds();
      if (!retained.isEmpty() && boundaries.computeIfAbsent(current.familyKey(), family ->
          scanner.retainedBoundary(repository, run.criteriaSnapshot(), retained, family)).test(current)) {
        results.set(index, stale("newer retained versions changed"));
        continue;
      }
      String snapshotChange = scanner.revalidateForDeletion(repository, run.criteriaSnapshot(), current, run.createdAt());
      if (snapshotChange != null) {
        results.set(index, stale(snapshotChange));
        continue;
      }
      CleanupProtection protection = scanner.inheritedProtection(repository.id(), current, now);
      if (protection == null) protection = cleanupDao.findActiveProtection(
          repository.id(),
          current.kind(),
          current.key(),
          current.keyHash(),
          now).orElse(null);
      if (protection != null) {
        results.set(index, new ExecutionResult(
            "KEEP_PROTECTED",
            0,
            protection.id(),
            Map.of(
                "protectionId", protection.id(),
                "protectionReason", protection.reason())));
        continue;
      }
      deletionIndexes.add(index);
      deletions.add(new CleanupDeleteSubject(
          current.kind(), current.identityId(), current.deletePath()));
    }
    List<Integer> deletedCounts = deletionService.deleteBatchForCleanup(
        repository.name(), deletions, actorId);
    if (deletedCounts.size() != deletions.size()) {
      throw new IllegalStateException("cleanup deletion batch returned an invalid result count");
    }
    for (int deletionIndex = 0; deletionIndex < deletionIndexes.size(); deletionIndex++) {
      int affected = Math.max(0, deletedCounts.get(deletionIndex));
      boolean tagOnly = "DOCKER_TAG".equals(deletions.get(deletionIndex).subjectKind());
      int deletedAssets = tagOnly ? 0 : affected;
      results.set(deletionIndexes.get(deletionIndex), new ExecutionResult(
          affected > 0 ? "DELETED" : "SKIPPED_MISSING", deletedAssets, null,
          tagOnly ? Map.of("deletedTags", affected, "deletedAssets", 0) : Map.of("deletedAssets", deletedAssets)));
    }
    return persistRunItems(claim.id(), candidates, List.copyOf(results), now);
  }

  /**
   * Persists the final decision before the surrounding delete transaction commits. A takeover can
   * therefore recover an already-committed deletion from durable audit state instead of losing the
   * only evidence when a worker exits between deletion and shard completion.
   */
  private List<ExecutionResult> persistRunItems(
      long runRepositoryId,
      List<Candidate> candidates,
      List<ExecutionResult> results,
      Instant evaluatedAt) {
    if (results.size() != candidates.size()) {
      throw new IllegalStateException("cleanup execution returned an invalid result count");
    }
    List<CleanupRunItem> items = new ArrayList<>(candidates.size());
    for (int index = 0; index < candidates.size(); index++) {
      Candidate candidate = candidates.get(index);
      ExecutionResult result = results.get(index);
      Map<String, Object> reason = new LinkedHashMap<>(candidate.reason());
      reason.putAll(result.reason());
      Subject subject = candidate.subject();
      items.add(new CleanupRunItem(
          null,
          runRepositoryId,
          subject.kind(),
          subject.key(),
          subject.keyHash(),
          subject.familyKey(),
          subject.displayName(),
          subject.version(),
          subject.deletePath(),
          subject.lastDownloadedAt(),
          subject.publishedAt(),
          subject.assetCount(),
          subject.estimatedBytes(),
          subject.contentToken(),
          subject.usageRevision(),
          result.protectionId(),
          evaluatedAt,
          result.decision(),
          Map.copyOf(reason),
          null,
          null,
          null));
    }
    cleanupDao.upsertRunItems(items);
    return results;
  }

  private static List<ExecutionResult> repeated(int count, ExecutionResult result) {
    return List.copyOf(java.util.Collections.nCopies(count, result));
  }

  private static ExecutionResult stale(String reason) {
    return new ExecutionResult("SKIPPED_STALE", 0, null, Map.of("staleReason", reason));
  }

  private Instant databaseNow() {
    Instant value = cleanupDao.currentTime();
    return value == null ? clock.instant() : value;
  }

  public record ExecutionResult(
      String decision, int deletedAssets, Long protectionId, Map<String, Object> reason) {
  }
}
