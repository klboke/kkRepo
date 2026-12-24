package com.github.klboke.kkrepo.persistence.jdbc.spi;

/** Semantic database capabilities consumed by the shared JDBC implementation. */
public interface DatabaseDialect {
  DatabaseType type();

  /** SQL equivalent of PersistenceHashes.sha256 for a single non-null UTF-8 field. */
  String persistenceHash(String expression);

  /** Weakest row lock that protects a parent key for a subsequent foreign-key check. */
  default String foreignKeyReferenceLock() {
    return "FOR SHARE";
  }

  /** Invalid datetime format or overflow after conversion in the JDBC connection timezone. */
  default boolean isInvalidDatetime(java.sql.SQLException exception) {
    return "22007".equals(exception.getSQLState()) || "22008".equals(exception.getSQLState());
  }

  /** Keeps fixed-NULL index columns in ORDER BY where needed to preserve index ordering. */
  default boolean orderByNullEqualityColumns() {
    return true;
  }

  /** Returns a backend-specific table reference that prefers the named production index. */
  default String tableReferenceWithPreferredIndex(String tableName, String indexName) {
    return tableName;
  }

  /**
   * Wraps a text expression so that comparisons with it are case-sensitive, matching Java
   * {@code String.equals}, on backends whose column collation ignores case.
   */
  default String caseSensitiveText(String expression) {
    return expression;
  }

  /** Indexed prefix for the legacy Docker blob digest on the asset row. */
  default String dockerDigestPrefix(String assetAlias) {
    return "LEFT(" + json().extractText(assetAlias + ".attributes_json", "docker", "digest") + ", 191)";
  }

  /** Optional keyword that prevents a bounded CTE from being merged into an outer fetch. */
  default String materializedCteModifier() {
    return "";
  }

  /** Repository key used by the unbound-asset cleanup index and its matching predicate. */
  default String unboundAssetRepositoryExpression() {
    return "repository_id";
  }

  DirectoryDeletionSql directoryDeletion();

  ComponentPersistenceDialect components();

  AlpinePersistenceDialect alpine();

  RPersistenceDialect r();

  CondaPersistenceDialect conda();

  ConanPersistenceDialect conan();

  HuggingFacePersistenceDialect huggingFace();

  /** Forward-only cursor fetch size suitable for this JDBC backend. */
  default int streamingFetchSize() {
    return conda().streamingFetchSize();
  }

  CoordinationPersistenceDialect coordination();

  JsonPersistenceDialect json();

  SearchPersistenceDialect search();

  SecurityPersistenceDialect security();

  MigrationPersistenceDialect migrations();
}
