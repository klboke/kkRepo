package com.github.klboke.kkrepo.server.cache;

import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.persistence.jdbc.api.AssetDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.MaintenanceCursorDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.RepositoryDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.AssetRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.RepositoryRecord;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Walk one indexed group page per tick. Rotate groups so a busy repository cannot starve others.
 * Cursor updates and unlinks commit together. Revisit old IDs to cover rolling upgrades and
 * membership changes, including groups that no longer have any members.
 */
@Component
public class GroupCacheReconciler {
  private static final Logger log = LoggerFactory.getLogger(GroupCacheReconciler.class);
  private static final String CURSOR = "group_cache_reconcile";
  private final MaintenanceCursorDao cursors;
  private final RepositoryDao repositories;
  private final AssetDao assets;
  private final GroupCacheAssets caches;
  private final List<GroupCachePolicy> policies;
  private final TransactionTemplate transactions;
  private final boolean enabled;
  private final int batchSize;

  public GroupCacheReconciler(
      MaintenanceCursorDao cursors, RepositoryDao repositories, AssetDao assets,
      GroupCacheAssets caches, List<GroupCachePolicy> policies, PlatformTransactionManager manager,
      @Value("${kkrepo.blob-gc.enabled:true}") boolean enabled,
      @Value("${kkrepo.blob-gc.batch-size:64}") int batchSize) {
    this.cursors = cursors;
    this.repositories = repositories;
    this.assets = assets;
    this.caches = caches;
    this.policies = policies;
    this.transactions = new TransactionTemplate(manager);
    this.enabled = enabled;
    this.batchSize = Math.max(1, batchSize);
  }

  @Scheduled(fixedDelayString = "${kkrepo.blob-gc.poll-interval-ms:30000}")
  public void drain() {
    if (!enabled) return;
    try {
      reconcilePage();
    } catch (RuntimeException e) {
      log.warn("Failed reconciling group caches, will retry next cycle", e);
    }
  }

  public void reconcilePage() {
    cursors.ensureCursor(CURSOR);
    transactions.executeWithoutResult(status -> cursors.tryLockLastSeenId(CURSOR).ifPresent(last -> {
      var groups = repositories.list().stream()
          .filter(r -> r.type() == RepositoryType.GROUP && policy(r) != null)
          .sorted(Comparator.comparingLong(RepositoryRecord::id)).toList();
      if (groups.isEmpty()) return;
      var group = groups.stream().filter(r -> r.id() > last).findFirst().orElse(groups.getFirst());
      String cursor = CURSOR + "_" + group.id();
      cursors.ensureCursor(cursor);
      long after = cursors.lastSeenId(cursor);
      var page = assets.listAssetWithBlobPage(group.id(), after, batchSize);
      if (!page.isEmpty()) reconcile(group, policy(group), page);
      cursors.updateLastSeenId(cursor, page.size() < batchSize ? 0 : page.getLast().asset().id());
      cursors.updateLastSeenId(CURSOR, group.id());
    }));
  }

  private void reconcile(
      RepositoryRecord group, GroupCachePolicy policy, List<AssetDao.AssetWithBlob> page) {
    // One batched path lookup per member, including when both npm variants share a root.
    Map<String, List<AssetRecord>> candidates = new LinkedHashMap<>();
    for (var item : page) {
      String path = policy.memberPath(item.asset());
      if (path != null) candidates.computeIfAbsent(path, ignored -> new ArrayList<>()).add(item.asset());
    }
    if (candidates.isEmpty()) return;
    Set<Long> members = new HashSet<>();
    collectMembers(group.id(), members, new HashSet<>());
    for (long member : members) {
      var sources = assets.findAssetsByPaths(member, candidates.keySet());
      sources.forEach((path, source) ->
          candidates.get(path).removeIf(cache -> policy.matchesMember(cache, source)));
      candidates.values().removeIf(List::isEmpty);
      if (candidates.isEmpty()) return;
    }
    for (var rows : candidates.values()) {
      for (var candidate : rows) {
        // A concurrent fill can replace the blob or refresh the same ID after the page read.
        caches.evict(group, candidate.path(), current ->
            current.id().equals(candidate.id())
                && Objects.equals(current.assetBlobId(), candidate.assetBlobId())
                && Objects.equals(current.lastUpdatedAt(), candidate.lastUpdatedAt())
                && Objects.equals(current.attributes(), candidate.attributes()));
      }
    }
  }

  private GroupCachePolicy policy(RepositoryRecord group) {
    return policies.stream().filter(p -> p.format() == group.format()).findFirst().orElse(null);
  }

  private void collectMembers(long group, Set<Long> members, Set<Long> visited) {
    if (!visited.add(group)) return;
    for (var member : repositories.listMembers(group)) {
      if (member.type() == RepositoryType.GROUP) collectMembers(member.id(), members, visited);
      else members.add(member.id());
    }
  }
}
