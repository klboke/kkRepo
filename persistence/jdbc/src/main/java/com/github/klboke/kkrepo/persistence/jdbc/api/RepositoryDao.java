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

  Optional<RepositoryRecord> findByName(String name);

  default Map<String, RepositoryRecord> findByNames(List<String> names) {
    Map<String, RepositoryRecord> result = new java.util.LinkedHashMap<>();
    for (String name : names) findByName(name).ifPresent(record -> result.put(name, record));
    return result;
  }

  /** Lock an existing configuration row until the caller's transaction commits. */
  Optional<RepositoryRecord> lockByName(String name);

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

  /** A former repository name that still resolves to its repository. */
  record RepositoryAlias(String alias, long repositoryId, Instant createdAt) {
  }

  /** The repository a former name points to. Callers look up the exact name first. */
  Optional<RepositoryRecord> findByAlias(String alias);

  /** Aliases of one repository, oldest first. */
  List<RepositoryAlias> listAliases(long repositoryId);

  int deleteAlias(long repositoryId, String alias);

  /**
   * Rename a repository in the caller's transaction. Names and aliases form one namespace, and the
   * database arbitrates concurrent claims: taking a name or an alias owned by another repository
   * raises {@link org.springframework.dao.DuplicateKeyException}. Renaming to one of the
   * repository's own aliases consumes that alias. Pending data migrations follow the new name.
   *
   * @return false when the repository no longer carries {@code currentName}
   */
  boolean rename(long repositoryId, String currentName, String newName, boolean keepAlias);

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
