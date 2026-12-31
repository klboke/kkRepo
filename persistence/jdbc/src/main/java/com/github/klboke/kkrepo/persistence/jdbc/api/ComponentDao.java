package com.github.klboke.kkrepo.persistence.jdbc.api;

import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.ComponentRecord;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

public interface ComponentDao {
  long insert(ComponentRecord record);

  Optional<ComponentRecord> findByCoordinateHash(long repositoryId, byte[] coordinateHash);

  Optional<ComponentRecord> findById(long componentId);

  /** Reads only the attributes for a bounded page of visible components. */
  Map<Long, Map<String, Object>> findAttributesByIds(List<Long> ids);

  /** Locks the native component identity for cleanup revalidation. */
  default Optional<ComponentRecord> findByIdForUpdate(long componentId) {
    return findById(componentId);
  }

  long upsertReturningId(ComponentRecord record);

  Optional<ComponentRecord> findByGav(long repositoryId, String groupId, String artifactId, String version);

  Optional<ComponentRecord> findByNameAndVersion(long repositoryId, String name, String version);

  List<ComponentRecord> listByRepositoryId(long repositoryId);

  default List<ComponentRecord> listByRepositoryId(long repositoryId, int maxItems) {
    return listByRepositoryId(repositoryId).stream().limit(Math.max(1, maxItems)).toList();
  }

  /**
   * Returns a bounded, stable page starting strictly after a complete cleanup family.
   *
   * <p>For continuation inside an oversized family use listCleanupFamilyPage. Production
   * implementations use case-sensitive database ordering.
   */
  default List<ComponentRecord> listCleanupPage(
      long repositoryId, CleanupFamilyCursor afterFamily, int maxItems) {
    return listByRepositoryId(repositoryId).stream()
        .filter(component -> afterFamily == null || compareFamily(component, afterFamily) > 0)
        .sorted(java.util.Comparator
            .comparing((ComponentRecord component) -> cleanupValue(component.namespace()))
            .thenComparing(component -> cleanupValue(component.name()))
            .thenComparing(component -> cleanupValue(component.kind()))
            .thenComparingLong(ComponentRecord::id))
        .limit(Math.max(1, maxItems))
        .toList();
  }

  record CleanupWitness(long id, RepositoryFormat format, String namespace, String name, String kind, String version) {
    public static CleanupWitness from(ComponentRecord row) {
      return new CleanupWitness(row.id(), row.format(), row.namespace(), row.name(), row.kind(), row.version());
    }
  }

  default List<CleanupWitness> findCleanupWitnesses(long repositoryId, List<Long> ids, boolean lock) {
    return ids.stream().map(id -> lock ? findByIdForUpdate(id) : findById(id))
        .flatMap(java.util.Optional::stream).filter(row -> row.repositoryId() == repositoryId)
        .map(CleanupWitness::from).toList();
  }

  /** Reads one family by id. Ranking can combine kinds for migrated Go modules. */
  default List<ComponentRecord> listCleanupFamilyPage(long repositoryId,
      CleanupFamilyCursor family, boolean allKinds, long afterId, int limit) {
    return listByRepositoryId(repositoryId).stream()
        .filter(row -> row.id() > afterId
            && cleanupValue(row.namespace()).equals(cleanupValue(family.namespace()))
            && cleanupValue(row.name()).equals(cleanupValue(family.name()))
            && (allKinds || cleanupValue(row.kind()).equals(cleanupValue(family.kind()))))
        .sorted(java.util.Comparator.comparingLong(ComponentRecord::id)).limit(limit).toList();
  }

  /**
   * Returns a bounded keyset page of one repository's components in ascending id order.
   *
   * <p>Used by the Nexus component search API. {@code format} is the repository format and
   * {@code filter} selects components with the semantics of {@link ComponentSearchFilter#matches};
   * keyword words follow the backend full-text parser. A keyword that no index narrows is decided
   * on the stored documents; the page then stops after {@code maxExamined} of them, possibly
   * without a match, and resumes at {@link SearchPage#resumeAfter()}. The default keeps
   * lightweight adapters source-compatible and must not be used for large repositories.
   */
  default SearchPage listSearchPage(
      long repositoryId,
      RepositoryFormat format,
      ComponentSearchFilter filter,
      long afterComponentId,
      int maxItems,
      int maxExamined) {
    return SearchPage.narrowed(listByRepositoryId(repositoryId).stream()
        .filter(component -> component.id() != null && component.id() > afterComponentId)
        .filter(component -> component.format() == format)
        .filter(filter::matches)
        .sorted(java.util.Comparator.comparingLong(ComponentRecord::id))
        .limit(Math.max(1, maxItems))
        .toList(), maxItems, 0);
  }

  /**
   * One page of {@link #listSearchPage}. {@code resumeAfter} is the component id after which the
   * next page starts, or null when the repository is read to its end; {@code examined} counts the
   * documents read to decide a keyword that no index narrows.
   */
  record SearchPage(List<ComponentRecord> components, Long resumeAfter, int examined) {
    /** A page whose criteria are narrowed by indexes: only a full one may have more after it. */
    public static SearchPage narrowed(List<ComponentRecord> components, int maxItems, int examined) {
      return new SearchPage(
          components, components.size() < Math.max(1, maxItems) ? null : components.getLast().id(), examined);
    }
  }

  List<String> listDistinctNamesByRepositoryId(long repositoryId);

  List<ComponentRecord> listByName(long repositoryId, String name);

  /** A qualified literal can narrow the scan when the component has field-specific keywords. */
  record CandidateWord(String text, String qualified) {
    boolean matches(ComponentRecord row) {
      if (qualified != null && row.attributes().get("fieldKeywords") instanceof String fields) {
        return fields.contains(qualified);
      }
      return !(row.attributes().get("keywords") instanceof String keywords) || keywords.contains(text);
    }
  }

  /** Candidate names only. A match in one version can require returning the entire family. */
  default List<String> listCandidateNames(long repositoryId, CleanupFamilyCursor after, String namePrefix,
      List<CandidateWord> words, boolean matchAny, int limit) {
    return listCleanupPage(repositoryId, after, Integer.MAX_VALUE).stream()
        .filter(row -> namePrefix == null || row.name().startsWith(namePrefix))
        .filter(row -> words.isEmpty() || (matchAny ? words.stream().anyMatch(word -> word.matches(row))
            : words.stream().allMatch(word -> word.matches(row))))
        .limit(limit).map(ComponentRecord::name).distinct().toList();
  }

  /** Read a bounded slice of the selected families in binary name order. */
  default List<ComponentRecord> listByNames(long repositoryId, List<String> names, int limit) {
    return names.stream().flatMap(name -> listByName(repositoryId, name).stream()).limit(limit).toList();
  }

  /**
   * Returns the unordered version projection for one format-specific component name.
   *
   * <p>Protocol callers must apply their own version validation and ordering. The default keeps
   * lightweight adapters source-compatible; production implementations should avoid loading the
   * full component row for this lookup.
   */
  default List<String> listVersionsByName(
      long repositoryId, RepositoryFormat format, String name) {
    return listByName(repositoryId, name).stream()
        .filter(component -> component.format() == format)
        .map(ComponentRecord::version)
        .filter(Objects::nonNull)
        .toList();
  }

  List<ComponentRecord> listByGa(long repositoryId, String groupId, String artifactId);

  List<ComponentSearchRow> search(String keyword, RepositoryFormat format, int limit);

  List<ComponentSearchRow> searchByRepositoryIds(List<Long> repositoryIds, String keyword, int limit);

  List<ComponentSearchRow> searchByRepositoryIds(
      List<Long> repositoryIds,
      RepositoryFormat format,
      String keyword,
      int limit);

  /**
   * Returns a stable search page scoped to repositories the caller has already authorized.
   *
   * <p>The cursor follows {@code last_updated_at DESC, id DESC}. The default keeps lightweight
   * adapters source-compatible for the first page; production implementations must override this
   * method when callers need to continue after a cursor.
   */
  default List<ComponentSearchRow> searchPageByRepositoryIds(
      List<Long> repositoryIds,
      RepositoryFormat format,
      String keyword,
      ComponentSearchCursor after,
      int limit) {
    if (after != null) {
      throw new UnsupportedOperationException("component search cursor is not supported");
    }
    return searchByRepositoryIds(repositoryIds, format, keyword, limit);
  }

  /** Pushes only conservative path constraints down; callers still perform exact authorization. */
  default List<ComponentSearchRow> searchPageByRepositoryIds(
      List<Long> repositoryIds, RepositoryFormat format, String keyword,
      ComponentSearchCursor after, int limit, Map<Long, AssetPathFilter> filters) {
    return searchPageByRepositoryIds(repositoryIds, format, keyword, after, limit);
  }

  /**
   * The same page narrowed by {@code filter}. Without a {@link ComponentSearchFilter#keyword()},
   * {@code keyword} keeps matching word prefixes as in the other overloads, so adding a coordinate
   * never changes which components the keyword accepts; with one, its words decide instead.
   */
  default List<ComponentSearchRow> searchPageByRepositoryIds(
      List<Long> repositoryIds, RepositoryFormat format, String keyword, ComponentSearchFilter filter,
      ComponentSearchCursor after, int limit, Map<Long, AssetPathFilter> filters) {
    if (!ComponentSearchFilter.NONE.equals(filter)) {
      throw new UnsupportedOperationException("component search filter is not supported");
    }
    return searchPageByRepositoryIds(repositoryIds, format, keyword, after, limit, filters);
  }

  List<ComponentRecord> searchComponentsByRepositoryIds(
      List<Long> repositoryIds,
      RepositoryFormat format,
      String keyword,
      int limit);

  /** Lock a sorted, distinct selection before locking its assets. False if any ID no longer belongs. */
  boolean lockComponentsForDeletion(long repositoryId, List<Long> componentIds);

  /** Remove only locked components left empty by the deletion. */
  void deleteEmptyComponents(long repositoryId, List<Long> componentIds);

  int deleteIfNoAssets(long componentId);

  int deleteByRepositoryIdAndFormat(long repositoryId, RepositoryFormat format);

  int touchLastUpdated(long componentId, java.time.Instant when);

  int updateAttributes(long componentId, Map<String, Object> attributes, java.time.Instant when);

  long countByRepositoryId(long repositoryId);

  record ComponentSearchRow(
      long id,
      long repositoryId,
      String repositoryName,
      RepositoryFormat format,
      String namespace,
      String name,
      String version,
      String kind,
      java.time.Instant lastUpdatedAt,
      String storagePath) {
  }

  record ComponentSearchCursor(java.time.Instant lastUpdatedAt, long id) {
    public static ComponentSearchCursor after(ComponentSearchRow row) {
      return new ComponentSearchCursor(row.lastUpdatedAt(), row.id());
    }
  }

  record CleanupFamilyCursor(String namespace, String name, String kind) {
  }

  private static int compareFamily(
      ComponentRecord component, CleanupFamilyCursor cursor) {
    int namespace = cleanupValue(component.namespace()).compareTo(cleanupValue(cursor.namespace()));
    if (namespace != 0) return namespace;
    int name = cleanupValue(component.name()).compareTo(cleanupValue(cursor.name()));
    if (name != 0) return name;
    return cleanupValue(component.kind()).compareTo(cleanupValue(cursor.kind()));
  }

  private static String cleanupValue(String value) {
    return value == null ? "" : value;
  }
}
