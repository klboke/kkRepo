package com.github.klboke.kkrepo.persistence.jdbc.spi;

import com.github.klboke.kkrepo.persistence.jdbc.api.ComponentSearchFilter.KeywordCriterion;
import java.util.List;

/** Component full-text query preparation and SQL predicate generation. */
public interface SearchPersistenceDialect {
  String componentSearchPredicate(String searchAlias);

  String prepareComponentQuery(String keyword);

  /**
   * Predicate selecting the {@code component_search} rows aliased {@code searchAlias} that match a
   * Nexus {@code q} keyword with at least one word, with the semantics of {@link KeywordCriterion}.
   */
  KeywordMatch matchKeyword(String searchAlias, KeywordCriterion keyword);

  /**
   * A keyword predicate, its bind values, and the full-text query for cardinality estimates.
   * An empty index query requires a bounded document walk.
   */
  record KeywordMatch(String sql, List<Object> arguments, String indexQuery) {
    public KeywordMatch {
      arguments = List.copyOf(arguments);
    }

    public boolean indexed() {
      return !indexQuery.isEmpty();
    }
  }

  /** Join the search document by primary key after selecting components in cursor order. */
  default String orderedDocumentJoin() {
    return "JOIN";
  }

  /** Stable newest-first order with null timestamps placed last. */
  String componentSearchOrderBy(String componentAlias);

  /**
   * Whether broad full-text searches should probe cardinality before choosing the access path.
   *
   * <p>This is an execution-plan choice only. Both paths must enforce the same repository scope
   * and return the same ordered rows.
   */
  default boolean supportsAdaptiveComponentSearch() {
    return false;
  }

  /**
   * Optional optimizer hint for a time-ordered component search.
   *
   * <p>The hint is inserted immediately after {@code SELECT}. Backends that cost full-text and
   * B-tree plans reliably can return an empty string.
   */
  default String orderedComponentSearchHint(
      boolean formatScoped, boolean singleRepository, boolean fullText) {
    return "";
  }
}
