package com.github.klboke.kkrepo.persistence.jdbc.api;

import com.github.klboke.kkrepo.persistence.jdbc.api.model.StagingItemRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.StagingManifestRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.StagingReportRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.StagingRepositoryRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.StagingSessionRecord;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;

/**
 * Shared durable state for multi-repository staging sessions.
 *
 * <p>Every mutating method is safe to call from any replica. Lifecycle transitions use the session
 * revision and a locked current row so two promoters can never apply the same session twice.
 */
public interface StagingDao {
  String SESSION_OPEN = "OPEN";
  String SESSION_FROZEN = "FROZEN";
  String SESSION_PROMOTED = "PROMOTED";
  String SESSION_CANCELLED = "CANCELLED";

  String ITEM_ADD = "ADD";
  String ITEM_REPLACE = "REPLACE";

  String ITEM_STAGED = "STAGED";
  String ITEM_VALIDATED = "VALIDATED";
  String ITEM_CONFLICT = "CONFLICT";
  String ITEM_PROMOTED = "PROMOTED";

  String REPORT_PREFLIGHT = "PREFLIGHT";
  String REPORT_PROMOTION = "PROMOTION";

  /** Owner type under which staging items hold blob_reference ownership. */
  String ITEM_BLOB_OWNER_TYPE = "staging_item";

  long insertSession(StagingSessionRecord record);

  Optional<StagingSessionRecord> findSessionById(long id);

  Optional<StagingSessionRecord> findSessionByName(String name);

  /** Locks the session row; call inside the transaction that owns the lifecycle transition. */
  Optional<StagingSessionRecord> lockSession(long id);

  Optional<StagingSessionRecord> lockSessionByName(String name);

  List<StagingSessionRecord> listSessions(String state, int limit);

  /** Returns active sessions whose expiry has passed, oldest deadline first. */
  List<StagingSessionRecord> listExpiredActive(Instant now, int limit);

  /**
   * Applies one lifecycle transition when the locked row still has the expected revision and one
   * of the allowed states.
   */
  boolean transitionSession(
      long id,
      long expectedRevision,
      Collection<String> allowedStates,
      String nextState,
      Instant frozenAt,
      Instant finishedAt);

  boolean updateSessionMetadata(
      long id, long expectedRevision, Instant expiresAt, Map<String, Object> attributes);

  void addRepository(long sessionId, long repositoryId, String format);

  boolean removeRepository(long sessionId, long repositoryId);

  boolean hasRepository(long sessionId, long repositoryId);

  List<StagingRepositoryRecord> listRepositories(long sessionId);

  /**
   * Sessions that include the repository as a member, any state. Repository deletion coordinates
   * with this: active sessions reject the deletion, terminal ones release blob ownership first.
   */
  List<StagingSessionRecord> listSessionsByRepository(long repositoryId);

  /**
   * Loads the repository memberships of several sessions in one query. Listing sessions must use
   * this instead of calling {@link #listRepositories(long)} per session.
   */
  default List<StagingRepositoryRecord> listRepositoriesBySessionIds(Collection<Long> sessionIds) {
    if (sessionIds == null || sessionIds.isEmpty()) {
      return List.of();
    }
    return sessionIds.stream()
        .distinct()
        .flatMap(id -> listRepositories(id).stream())
        .toList();
  }

  /**
   * Locks target repository rows in ascending id order with an exclusive lock, returning only ids
   * that exist. Session creation and membership changes use this so they serialize against
   * repository deletion.
   */
  List<Long> lockRepositories(Collection<Long> repositoryIds);

  /**
   * Locks target repository rows in ascending id order with a shared lock, returning only ids that
   * exist. Promotion uses the shared lock: it blocks repository deletion and settings changes but
   * not normal uploads to other paths.
   */
  List<Long> lockRepositoriesShared(Collection<Long> repositoryIds);

  OptionalLong tryInsertItem(StagingItemRecord record);

  Optional<StagingItemRecord> findItem(long sessionId, long repositoryId, byte[] logicalPathHash);

  Optional<StagingItemRecord> lockItem(long itemId);

  List<StagingItemRecord> listItems(long sessionId);

  /** Number of staged items in one session, without materializing the rows. */
  long countItems(long sessionId);

  /**
   * Counts staged items per session in one grouped query. Sessions without items are absent from
   * the result. Listing sessions must use this instead of {@link #countItems(long)} per session.
   */
  default Map<Long, Long> countItemsBySessionIds(Collection<Long> sessionIds) {
    if (sessionIds == null || sessionIds.isEmpty()) {
      return Map.of();
    }
    Map<Long, Long> counts = new java.util.LinkedHashMap<>();
    sessionIds.stream().distinct().forEach(id -> counts.put(id, countItems(id)));
    return counts;
  }

  int updateItem(StagingItemRecord record);

  int updateItemStatus(long itemId, String status);

  int deleteItem(long itemId);

  int deleteItems(long sessionId);

  /** Removes every membership row of a session (used by cancel and expiry). */
  int removeRepositories(long sessionId);

  Map<String, Long> countSessionsByState();

  Map<String, Long> countItemsByStatus();

  int deleteSession(long sessionId);

  /** Writes the immutable manifest of a freeze; exactly one row per session. */
  long insertManifest(StagingManifestRecord record);

  Optional<StagingManifestRecord> findManifestBySession(long sessionId);

  /** Locks the manifest row inside the promotion transaction. */
  Optional<StagingManifestRecord> lockManifestBySession(long sessionId);

  /** Stores a preflight or promotion report; reports are append-only history. */
  long insertReport(StagingReportRecord record);

  Optional<StagingReportRecord> findLatestReport(long sessionId);

  Optional<StagingReportRecord> findLatestReport(long sessionId, String kind);
}
