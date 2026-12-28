package com.github.klboke.kkrepo.persistence.jdbc.internal;

import static com.github.klboke.kkrepo.persistence.jdbc.internal.support.JdbcRows.nullableInstant;
import static com.github.klboke.kkrepo.persistence.jdbc.internal.support.JdbcRows.nullableLong;

import com.github.klboke.kkrepo.persistence.jdbc.api.BrowseNodeDao.BrowseChild;
import com.github.klboke.kkrepo.persistence.jdbc.internal.support.HashColumns;
import com.github.klboke.kkrepo.persistence.jdbc.internal.support.JdbcInserts;
import com.github.klboke.kkrepo.persistence.jdbc.spi.DatabaseDialect;
import com.github.klboke.kkrepo.persistence.jdbc.spi.DirectoryDeletionSql;
import com.github.klboke.kkrepo.persistence.jdbc.spi.MigrationPersistenceDialect;
import java.nio.ByteBuffer;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Repository
public class JdbcBrowseNodeDao implements com.github.klboke.kkrepo.persistence.jdbc.api.BrowseNodeDao {
  private final JdbcTemplate jdbcTemplate;
  private final boolean guardMissingRoot;
  private final MigrationPersistenceDialect directoryGuard;
  private final DirectoryDeletionSql deletion;
  private final String parentLock;
  private final RowMapper<BrowseChild> childRowMapper = (rs, rowNum) -> new BrowseChild(
      rs.getLong("id"),
      rs.getString("path"),
      rs.getString("display_name"),
      rs.getInt("depth"),
      nullableLong(rs, "asset_id"),
      nullableLong(rs, "component_id"),
      nullableLong(rs, "asset_size"),
      rs.getString("asset_content_type"),
      rs.getString("asset_sha1"),
      nullableInstant(rs, "asset_last_updated_at"),
      rs.getBoolean("has_children"),
      rs.getBoolean("has_asset_subtree"));

  @Autowired
  public JdbcBrowseNodeDao(JdbcTemplate jdbcTemplate, DatabaseDialect dialect) {
    this.jdbcTemplate = jdbcTemplate;
    this.guardMissingRoot = dialect.migrations().requiresBrowseRootGuard();
    this.directoryGuard = guardMissingRoot ? dialect.migrations() : null;
    this.deletion = dialect.directoryDeletion();
    this.parentLock = dialect.foreignKeyReferenceLock();
  }

  JdbcBrowseNodeDao(JdbcTemplate jdbcTemplate, boolean guardMissingRoot) {
    this.jdbcTemplate = jdbcTemplate;
    this.guardMissingRoot = guardMissingRoot;
    this.directoryGuard = null;
    this.deletion = null;
    this.parentLock = "FOR SHARE";
  }

  /**
   * Ensures every ancestor directory of {@code fullPath} has a browse_node row, then ensures the
   * leaf row for the asset itself exists. Idempotent: re-running with the same arguments is a no-op
   * apart from refreshing the asset linkage.
   *
   * <p>Implementation note: the naive form (one SELECT + INSERT/UPDATE per segment) costs ~2N
   * round trips per asset, and we call it 5 times per primary PUT (main + 4 checksum siblings)
   * over the same directory chain. The batched form below issues a single
   * {@code WHERE path_hash IN (...)} lookup for all segments, then only INSERTs the missing ones
   * (in order, because each child needs its parent's auto-generated id) and updates the leaf row
   * if the asset/component linkage changed. An existing path needs one lookup and at most
   * one update. Extending a path also locks the reused parent by ID until the insert commits.
   */
  @Override
  @Transactional
  public void upsertPathAncestors(long repositoryId, String fullPath, Long assetId, Long componentId) {
    linkAsset(repositoryId, fullPath, assetId, componentId, null);
  }

  @Override
  @Transactional
  public void upsertMigratedPath(long repositoryId, String fullPath, long assetId, Long componentId) {
    linkAsset(repositoryId, fullPath, assetId, componentId, directoryGuard);
  }

  private void linkAsset(long repositoryId, String fullPath, Long assetId, Long componentId,
      MigrationPersistenceDialect guard) {
    List<Segment> levels = segments(fullPath);
    if (levels.isEmpty()) return;
    var existing = batchFindIds(repositoryId, levels);
    int leaf = levels.size() - 1;
    if (guard != null && leaf > 1 && !existing.containsKey(ByteBuffer.wrap(levels.get(leaf - 1).pathHash))) {
      // The root is guarded before taking asset FK locks. A shared root can still
      // have many missing subdirectories. Coordinate only on the first missing
      // directory so publishers of different branches can continue in parallel.
      for (int i = 1; i < leaf; i++) {
        byte[] hash = levels.get(i).pathHash;
        if (existing.containsKey(ByteBuffer.wrap(hash))) continue;
        guard.guardBrowseDirectory(jdbcTemplate, repositoryId, hash);
        // At READ COMMITTED this sees the winner's directories after any wait.
        existing.putAll(batchFindIds(repositoryId, levels.subList(i, leaf)));
        break;
      }
    }
    upsertPath(repositoryId, levels, assetId, componentId, existing);
  }

  @Override
  public void guardRootCreation(long repositoryId, String fullPath) {
    if (!guardMissingRoot) return;
    int start = 0;
    while (start < fullPath.length() && fullPath.charAt(start) == '/') start++;
    int slash = fullPath.indexOf('/', start);
    if (slash < 0) return;
    byte[] root = HashColumns.pathHash(fullPath.substring(start, slash));
    if (findIdByPathHash(repositoryId, root) == null) {
      // Serialize cold root creation before taking any asset FK locks. A competing
      // insert on the same MySQL unique key can otherwise block the winner's
      // children on an insert-intention gap lock. Re-read after waiting.
      if (jdbcTemplate.queryForList("SELECT id FROM repository WHERE id = ? FOR UPDATE SKIP LOCKED",
          Long.class, repositoryId).isEmpty()) {
        // Waiters can resume together once the first publisher commits.
        jdbcTemplate.queryForObject("SELECT id FROM repository WHERE id = ? FOR SHARE", Long.class, repositoryId);
      }
    }
    // Read the actual path only when linking the persisted asset. A concurrent
    // delete can remove a formerly visible leaf before the asset lock is taken.
  }

  @Override
  @Transactional
  public void upsertSiblingAssets(long repositoryId, Map<String, Long> paths, Long componentId) {
    Map<Long, List<Segment>> byAsset = new LinkedHashMap<>();
    Map<String, Segment> unique = new LinkedHashMap<>();
    paths.forEach((path, assetId) -> {
      var levels = segments(path);
      if (levels.isEmpty()) return;
      byAsset.put(assetId, levels);
      levels.forEach(segment -> unique.put(segment.path(), segment));
    });
    if (unique.isEmpty()) return;
    var existing = batchFindIds(repositoryId, List.copyOf(unique.values()));
    byAsset.forEach((id, levels) -> upsertPath(repositoryId, levels, id, componentId, existing));
  }

  private static List<Segment> segments(String fullPath) {
    String[] segments = fullPath.split("/");
    List<Segment> levels = new ArrayList<>(segments.length);
    StringBuilder running = new StringBuilder();
    int depth = 0;
    for (String segment : segments) {
      if (segment.isEmpty()) continue;
      if (running.length() > 0) running.append('/');
      running.append(segment);
      String path = running.toString();
      levels.add(new Segment(path, segment, depth, HashColumns.pathHash(path)));
      depth++;
    }
    return levels;
  }

  // Lock only the closest existing parent, once per sibling batch. Avoid range locks on missing paths.
  // A prune can commit after the batch lookup. Walk back to a surviving prefix and recreate
  // any missing directories, even when a repeatable-read snapshot still contains the old IDs.
  private void lockExistingParent(List<Segment> levels, Map<ByteBuffer, ExistingNode> existing) {
    if (existing.isEmpty() || existing.containsKey(ByteBuffer.wrap(levels.getLast().pathHash))) return;
    for (int i = levels.size() - 2; i >= 0; i--) {
      ByteBuffer key = ByteBuffer.wrap(levels.get(i).pathHash);
      ExistingNode parent = existing.get(key);
      if (parent == null) continue;
      if (parent.locked()) return;
      var current = jdbcTemplate.queryForList(
          "SELECT has_asset_subtree FROM browse_node WHERE id = ? " + parentLock, Boolean.class, parent.id());
      if (!current.isEmpty()) {
        existing.put(key, new ExistingNode(parent.id(), current.getFirst(), true));
        return;
      }
      existing.remove(key);
    }
  }

  private void upsertPath(long repositoryId, List<Segment> levels, Long assetId, Long componentId,
      Map<ByteBuffer, ExistingNode> existingByHash) {
    lockExistingParent(levels, existingByHash);
    boolean containsAsset = assetId != null;
    int last = levels.size() - 1;
    Long parentId = null;
    for (int i = 0; i <= last; i++) {
      Segment level = levels.get(i);
      boolean leaf = (i == last);
      Long assetForRow = leaf ? assetId : null;
      Long componentForRow = leaf ? componentId : null;
      ExistingNode existing = existingByHash.get(ByteBuffer.wrap(level.pathHash));
      if (existing == null) {
        Long expectedParentId = parentId;
        OptionalLong inserted = JdbcInserts.tryInsert(jdbcTemplate, """
            INSERT INTO browse_node
              (repository_id, parent_id, component_id, asset_id, path, path_hash,
               display_name, depth, has_asset_subtree)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
            """, ps -> {
          ps.setLong(1, repositoryId);
          if (expectedParentId == null) ps.setNull(2, java.sql.Types.BIGINT);
          else ps.setLong(2, expectedParentId);
          if (componentForRow == null) ps.setNull(3, java.sql.Types.BIGINT);
          else ps.setLong(3, componentForRow);
          if (assetForRow == null) ps.setNull(4, java.sql.Types.BIGINT);
          else ps.setLong(4, assetForRow);
          ps.setString(5, level.path);
          ps.setBytes(6, level.pathHash);
          ps.setString(7, level.displayName);
          ps.setInt(8, level.depth);
          ps.setBoolean(9, containsAsset);
        });
        if (inserted.isPresent()) {
          parentId = inserted.getAsLong();
        } else {
          // InnoDB grants concurrent duplicate inserts shared locks on the unique key.
          // Even a no-op UPDATE can deadlock when every sibling tries to upgrade that lock.
          if (guardMissingRoot && !leaf && containsAsset) {
            var parents = jdbcTemplate.queryForList("""
                SELECT id FROM browse_node
                WHERE repository_id = ? AND path_hash = ? AND has_asset_subtree = true
                  AND (parent_id IS NOT NULL OR ?)
                FOR SHARE
                """, Long.class, repositoryId, level.pathHash, expectedParentId == null);
            if (!parents.isEmpty()) {
              parentId = parents.getFirst();
              existingByHash.put(ByteBuffer.wrap(level.pathHash), new ExistingNode(parentId, true, true));
              continue;
            }
          }
          // A leaf or an incomplete ancestor still needs its linkage reconciled.
          jdbcTemplate.update(
              """
              UPDATE browse_node
              SET parent_id = COALESCE(parent_id, ?),
                  component_id = CASE WHEN ? THEN ? ELSE component_id END,
                  asset_id = CASE WHEN ? THEN ? ELSE asset_id END,
                  has_asset_subtree = CASE WHEN ? THEN true ELSE has_asset_subtree END
              WHERE repository_id = ? AND path_hash = ?
                AND ((parent_id IS NULL AND ?) OR ? OR (? AND has_asset_subtree = false))
              """,
              expectedParentId, assetForRow != null, componentForRow,
              assetForRow != null, assetForRow, containsAsset, repositoryId, level.pathHash,
              expectedParentId != null, assetForRow != null, containsAsset);
          // A concurrent insert may have committed after the initial snapshot. Read its
          // current ID under lock before using it as a parent for another segment.
          var winners = jdbcTemplate.queryForList(
              "SELECT id FROM browse_node WHERE repository_id = ? AND path_hash = ? " + parentLock,
              Long.class, repositoryId, level.pathHash);
          if (winners.isEmpty()) {
            throw new org.springframework.dao.CannotAcquireLockException(
                "Browse node was pruned while reconciling a concurrent insert");
          }
          parentId = winners.getFirst();
        }
      } else {
        if (leaf && (assetForRow != null || componentForRow != null)) {
          jdbcTemplate.update(
              "UPDATE browse_node SET asset_id = ?, component_id = ? WHERE id = ?",
              assetForRow, componentForRow, existing.id());
        }
        if (containsAsset && !existing.hasAssetSubtree()) {
          jdbcTemplate.update(
              "UPDATE browse_node SET has_asset_subtree = ? WHERE id = ? AND has_asset_subtree = ?",
              true, existing.id(), false);
        }
        parentId = existing.id();
      }
      if (!leaf && containsAsset && (existing == null || !existing.hasAssetSubtree())) {
        existingByHash.put(ByteBuffer.wrap(level.pathHash), new ExistingNode(parentId, true, true));
      }
    }
  }

  private Map<ByteBuffer, ExistingNode> batchFindIds(long repositoryId, List<Segment> levels) {
    StringBuilder placeholders = new StringBuilder(levels.size() * 2);
    for (int i = 0; i < levels.size(); i++) {
      if (i > 0) placeholders.append(',');
      placeholders.append('?');
    }
    Object[] args = new Object[levels.size() + 1];
    args[0] = repositoryId;
    for (int i = 0; i < levels.size(); i++) {
      args[i + 1] = levels.get(i).pathHash;
    }
    String sql = "SELECT id, path_hash, has_asset_subtree FROM browse_node WHERE repository_id = ? AND path_hash IN ("
        + placeholders + ")";
    Map<ByteBuffer, ExistingNode> map = new HashMap<>(levels.size() * 2);
    jdbcTemplate.query(sql, rs -> {
      byte[] hash = rs.getBytes("path_hash");
      map.put(ByteBuffer.wrap(hash), new ExistingNode(rs.getLong("id"), rs.getBoolean("has_asset_subtree"), false));
    }, args);
    return map;
  }

  private record Segment(String path, String displayName, int depth, byte[] pathHash) {}

  private record ExistingNode(long id, boolean hasAssetSubtree, boolean locked) {}

  private Long findIdByPathHash(long repositoryId, byte[] pathHash) {
    List<Long> ids = jdbcTemplate.queryForList(
        "SELECT id FROM browse_node WHERE repository_id = ? AND path_hash = ?",
        Long.class, repositoryId, pathHash);
    return ids.isEmpty() ? null : ids.get(0);
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public boolean deleteFlatLeaves(long repositoryId, long directoryId, List<Long> assetIds) {
    if (assetIds.isEmpty() || jdbcTemplate.queryForList(
        "SELECT id FROM browse_node WHERE repository_id = ? AND id = ? AND asset_id IS NULL FOR UPDATE",
        Long.class, repositoryId, directoryId).isEmpty()) return false;
    List<Long> leaves = jdbcTemplate.queryForList(deletion.lockLeaves(), Long.class,
        DirectoryDeletionSql.ids(assetIds), repositoryId, directoryId);
    // The asset index is unique. Only remove the exact bindings we locked, never new siblings.
    if (leaves.size() != assetIds.size()) return false;
    String ids = DirectoryDeletionSql.ids(leaves);
    // A previously flat file can acquire children during a lock wait. Probe after locking all
    // parents (including children with no asset) so the self-FK cascade cannot remove them.
    if (!jdbcTemplate.queryForList(deletion.findChild(), Long.class, ids).isEmpty()) return false;
    if (jdbcTemplate.update(deletion.deleteLeaves(), ids, repositoryId, directoryId) != leaves.size()) {
      throw new IllegalStateException("Locked Browse leaf count changed during directory deletion");
    }
    refreshAndPruneAncestors(directoryId);
    return true;
  }

  @Transactional
  public int deleteByAssetId(long assetId) {
    List<Long> candidates = jdbcTemplate.queryForList(
        "SELECT id FROM browse_node WHERE asset_id = ?", Long.class, assetId);
    if (!candidates.isEmpty()) lockPrunableAncestors(candidates.getFirst());
    List<Long> ids = jdbcTemplate.queryForList(
        "SELECT id FROM browse_node WHERE asset_id = ? FOR UPDATE", Long.class, assetId);
    if (ids.isEmpty()) return 0;
    // An asset node may also be a directory. Clear only its binding; retain children
    // committed by another upload instead of cascading through their Browse entries.
    int deleted = jdbcTemplate.update(
        "UPDATE browse_node SET asset_id = NULL, component_id = NULL WHERE asset_id = ?", assetId);
    for (long id : ids) refreshAndPruneAncestors(id);
    return deleted;
  }

  public int deleteAllForRepository(long repositoryId) {
    return jdbcTemplate.update("DELETE FROM browse_node WHERE repository_id = ?", repositoryId);
  }

  public List<String> listChildPaths(long repositoryId, String parentPath) {
    // Root listing → filter by depth=0 directly; otherwise resolve parent id via the
    // (repository_id, path_hash) unique index so the child lookup hits idx_browse_node_parent
    // instead of scanning by parent.path (varchar(2048), no index).
    if (parentPath == null || parentPath.isEmpty()) {
      return jdbcTemplate.queryForList(
          "SELECT path FROM browse_node WHERE repository_id = ? AND depth = 0 ORDER BY path",
          String.class, repositoryId);
    }
    Long parentId = findIdByPathHash(repositoryId, HashColumns.pathHash(parentPath));
    if (parentId == null) return List.of();
    return jdbcTemplate.queryForList(
        "SELECT path FROM browse_node WHERE parent_id = ? ORDER BY path",
        String.class, parentId);
  }

  /**
   * Returns child browse_node rows under {@code parentPath} ({@code null} or empty for the root).
   * Leaf rows are joined with their asset + asset_blob so the UI can render size/sha1/contentType
   * in a single query.
   *
   * <p>Non-root listings resolve the parent id via the unique (repository_id, path_hash) index
   * first, then walk children through idx_browse_node_parent. Earlier versions joined on
   * parent.path which forced a full scan once browse_node grew into the millions.
   */
  public List<BrowseChild> listChildren(long repositoryId, String parentPath) {
    String join = "LEFT JOIN asset a ON a.id = bn.asset_id "
        + "LEFT JOIN asset_blob ab ON ab.id = a.asset_blob_id ";
    String columns = "bn.id AS id, bn.path AS path, bn.display_name AS display_name, "
        + "bn.depth AS depth, bn.asset_id AS asset_id, bn.component_id AS component_id, "
        + "a.size AS asset_size, a.content_type AS asset_content_type, "
        + "ab.sha1 AS asset_sha1, a.last_updated_at AS asset_last_updated_at, "
        + "EXISTS (SELECT 1 FROM browse_node child WHERE child.parent_id = bn.id) AS has_children, "
        + "bn.has_asset_subtree AS has_asset_subtree ";
    if (parentPath == null || parentPath.isEmpty()) {
      String sql = "SELECT " + columns + "FROM browse_node bn " + join
          + "WHERE bn.repository_id = ? AND bn.depth = 0 "
          + "ORDER BY bn.asset_id IS NULL DESC, bn.path";
      return jdbcTemplate.query(sql, childRowMapper, repositoryId);
    }
    Long parentId = findIdByPathHash(repositoryId, HashColumns.pathHash(parentPath));
    if (parentId == null) return List.of();
    String sql = "SELECT " + columns + "FROM browse_node bn " + join
        + "WHERE bn.parent_id = ? "
        + "ORDER BY bn.asset_id IS NULL DESC, bn.path";
    return jdbcTemplate.query(sql, childRowMapper, parentId);
  }

  @Override
  public Optional<BrowseChild> findNode(long repositoryId, String path) {
    if (path == null || path.isBlank()) return Optional.empty();
    String sql = "SELECT bn.id AS id, bn.path AS path, bn.display_name AS display_name, "
        + "bn.depth AS depth, bn.asset_id AS asset_id, bn.component_id AS component_id, "
        + "a.size AS asset_size, a.content_type AS asset_content_type, "
        + "ab.sha1 AS asset_sha1, a.last_updated_at AS asset_last_updated_at, "
        + "EXISTS (SELECT 1 FROM browse_node child WHERE child.parent_id = bn.id) AS has_children, "
        + "bn.has_asset_subtree AS has_asset_subtree "
        + "FROM browse_node bn "
        + "LEFT JOIN asset a ON a.id = bn.asset_id "
        + "LEFT JOIN asset_blob ab ON ab.id = a.asset_blob_id "
        + "WHERE bn.repository_id = ? AND bn.path_hash = ?";
    return jdbcTemplate.query(sql, childRowMapper, repositoryId, HashColumns.pathHash(path)).stream()
        .filter(node -> path.equals(node.path()))
        .findFirst();
  }

  @Override
  public Map<Long, String> findPathsByAssetIds(List<Long> assetIds) {
    List<Long> ids = assetIds == null
        ? List.of()
        : assetIds.stream().filter(java.util.Objects::nonNull).distinct().toList();
    if (ids.isEmpty()) return Map.of();
    String placeholders = String.join(",", java.util.Collections.nCopies(ids.size(), "?"));
    Map<Long, String> paths = new HashMap<>(ids.size() * 2);
    jdbcTemplate.query(
        "SELECT asset_id, path FROM browse_node WHERE asset_id IN (" + placeholders + ")",
        rs -> {
          paths.put(rs.getLong("asset_id"), rs.getString("path"));
        },
        ids.toArray());
    return Map.copyOf(paths);
  }

  @Override
  public List<DeletionNode> listDeletionChildren(long repositoryId, List<Long> parentIds, int limit) {
    if (parentIds == null || parentIds.isEmpty() || limit <= 0) return List.of();
    List<Object> args = new ArrayList<>();
    args.add(repositoryId);
    args.addAll(parentIds);
    args.add(limit);
    return jdbcTemplate.query(
        "SELECT id, path, asset_id FROM browse_node WHERE repository_id = ? AND parent_id IN ("
            + placeholders(parentIds.size()) + ") ORDER BY id LIMIT ?",
        (rs, rowNum) -> new DeletionNode(
            rs.getLong("id"), rs.getString("path"), nullableLong(rs, "asset_id")),
        args.toArray());
  }

  /**
   * Locks, parents first, the ancestors that {@link #refreshAndPruneAncestors} is expected to visit.
   * That walk goes from the leaf up and also locks a child of each ancestor, so parallel deletions
   * under one directory would otherwise wait for each other. The reads here only choose what to
   * lock. The walk rechecks every node, and callers still retry if a concurrent change extends it.
   */
  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public void lockPrunableAncestors(long nodeId) {
    List<Long> ancestors = new ArrayList<>();
    while (true) {
      List<PrunableParent> parents = jdbcTemplate.query(
          "SELECT parent.id AS id, (parent.asset_id IS NOT NULL OR EXISTS ("
              + "SELECT 1 FROM browse_node sibling WHERE sibling.parent_id = parent.id "
              + "AND sibling.id <> node.id AND sibling.has_asset_subtree = true)) AS retained "
              + "FROM browse_node node JOIN browse_node parent ON parent.id = node.parent_id "
              + "WHERE node.id = ?",
          (rs, rowNum) -> new PrunableParent(rs.getLong("id"), rs.getBoolean("retained")), nodeId);
      if (parents.isEmpty()) break;
      PrunableParent parent = parents.getFirst();
      ancestors.add(parent.id());
      if (parent.retained()) break;
      nodeId = parent.id();
    }
    for (long id : ancestors.reversed()) {
      jdbcTemplate.query("SELECT id FROM browse_node WHERE id = ? FOR UPDATE",
          (rs, rowNum) -> rs.getLong("id"), id);
    }
  }

  private void refreshAndPruneAncestors(Long nodeId) {
    while (nodeId != null) {
      // Lock first, then inspect children. An uploader's FK lock may make this wait;
      // the following current read must include its newly committed child on MySQL RR too.
      List<AncestorNode> rows = jdbcTemplate.query(
          "SELECT parent_id, asset_id, has_asset_subtree FROM browse_node WHERE id = ? FOR UPDATE",
          (rs, rowNum) -> new AncestorNode(nullableLong(rs, "parent_id"), nullableLong(rs, "asset_id"),
              rs.getBoolean("has_asset_subtree")), nodeId);
      if (rows.isEmpty()) return;
      AncestorNode node = rows.getFirst();
      List<Boolean> child = node.assetId() != null ? List.of(true) : jdbcTemplate.queryForList(
          "SELECT has_asset_subtree FROM browse_node WHERE parent_id = ? "
              + "ORDER BY has_asset_subtree DESC, id LIMIT 1 FOR UPDATE", Boolean.class, nodeId);
      if (child.isEmpty()) {
        jdbcTemplate.update("DELETE FROM browse_node WHERE id = ?", nodeId);
      } else {
        boolean hasAssetSubtree = child.getFirst();
        if (node.hasAssetSubtree() == hasAssetSubtree) return;
        jdbcTemplate.update("UPDATE browse_node SET has_asset_subtree = ? WHERE id = ?", hasAssetSubtree, nodeId);
      }
      nodeId = node.parentId();
    }
  }

  private String placeholders(int count) {
    StringBuilder builder = new StringBuilder(count * 2);
    for (int i = 0; i < count; i++) {
      if (i > 0) builder.append(',');
      builder.append('?');
    }
    return builder.toString();
  }

  private record PrunableParent(long id, boolean retained) {}

  private record AncestorNode(Long parentId, Long assetId, boolean hasAssetSubtree) {}
}
