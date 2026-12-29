package com.github.klboke.kkrepo.persistence.jdbc.api;

import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.RepositoryRecord;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;

public interface RepositoryDao {
  long insert(RepositoryRecord record);

  Optional<RepositoryRecord> findById(long id);

  /**
   * Loads several repositories in one query. Callers that display or authorize a list of targets
   * must use this instead of resolving each id separately.
   */
  default List<RepositoryRecord> findByIds(java.util.Collection<Long> ids) {
    if (ids == null || ids.isEmpty()) {
      return List.of();
    }
    return ids.stream()
        .distinct()
        .map(this::findById)
        .flatMap(Optional::stream)
        .toList();
  }

  Optional<RepositoryRecord> findByName(String name);

  default Map<String, RepositoryRecord> findByNames(List<String> names) {
    Map<String, RepositoryRecord> result = new java.util.LinkedHashMap<>();
    for (String name : names) findByName(name).ifPresent(record -> result.put(name, record));
    return result;
  }

  /** Lock an existing configuration row until the caller's transaction commits. */
  Optional<RepositoryRecord> lockByName(String name);

  /**
   * Takes the repository row lock without waiting: returns false when another writer holds it.
   * Deletion uses this so a busy repository fails fast instead of waiting behind an upload,
   * migration cleanup or staging registration.
   */
  boolean lockRepositoryForDeletion(long repositoryId);

  /** Durable repository configuration timestamp used to fence pre-configuration cache entries. */
  Optional<Instant> findUpdatedAt(long id);

  List<RepositoryRecord> list();

  List<DockerConnectorRepository> listDockerConnectorRepositories();

  record DockerConnectorRepository(long id, String name, RepositoryType type, Map<String, Object> settings) {
  }

  void update(RepositoryRecord record);

  RepositoryRecord upsertByName(RepositoryRecord record);

  int deleteById(long id);

  boolean existsByName(String name);

  void addMember(long groupRepositoryId, long memberRepositoryId, int sortOrder);

  List<RepositoryRecord> listMembers(long groupRepositoryId);

  Map<Long, List<String>> listAllGroupMembers();

  void clearMembers(long groupRepositoryId);

  void replaceMembers(long groupRepositoryId, List<Long> memberRepositoryIds);

  List<RepositoryRecord> listGroupsContaining(long memberRepositoryId);

  /** Direct parent group IDs for the supplied members, read from shared persistence. */
  Map<Long, List<Long>> findParentGroupIds(List<Long> memberRepositoryIds);

  List<String> findNamesUsingBlobStore(long blobStoreId);

  boolean hasComponents(long repositoryId);
}
