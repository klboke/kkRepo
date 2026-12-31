package com.github.klboke.kkrepo.persistence.jdbc.internal;

import com.github.klboke.kkrepo.persistence.jdbc.api.AssetPathFilter;
import static com.github.klboke.kkrepo.persistence.jdbc.internal.support.JdbcRows.nullableInstant;
import static com.github.klboke.kkrepo.persistence.jdbc.internal.support.JdbcRows.nullableTimestamp;

import com.github.klboke.kkrepo.cache.InvalidatableLoadingCache;
import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.persistence.jdbc.api.ComponentDao.ComponentSearchCursor;
import com.github.klboke.kkrepo.persistence.jdbc.api.ComponentDao.ComponentSearchRow;
import com.github.klboke.kkrepo.persistence.jdbc.api.ComponentDao.CleanupFamilyCursor;
import com.github.klboke.kkrepo.persistence.jdbc.api.ComponentSearchFilter;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.ComponentRecord;
import com.github.klboke.kkrepo.persistence.jdbc.internal.support.EnumColumns;
import com.github.klboke.kkrepo.persistence.jdbc.internal.support.HashColumns;
import com.github.klboke.kkrepo.persistence.jdbc.internal.support.JdbcInserts;
import com.github.klboke.kkrepo.persistence.jdbc.internal.support.JsonColumns;
import com.github.klboke.kkrepo.persistence.jdbc.spi.ComponentPersistenceDialect;
import com.github.klboke.kkrepo.persistence.jdbc.spi.ComponentPersistenceDialect.ComponentSearchDocument;
import com.github.klboke.kkrepo.persistence.jdbc.spi.ComponentPersistenceDialect.ComponentUpsert;
import com.github.klboke.kkrepo.persistence.jdbc.spi.ComponentPersistenceDialect.TextMatchClause;
import com.github.klboke.kkrepo.persistence.jdbc.spi.DatabaseDialect;
import com.github.klboke.kkrepo.persistence.jdbc.spi.DirectoryDeletionSql;
import com.github.klboke.kkrepo.persistence.jdbc.spi.SearchPersistenceDialect;
import com.github.klboke.kkrepo.persistence.jdbc.spi.SearchPersistenceDialect.KeywordMatch;
import com.github.klboke.kkrepo.persistence.jdbc.spi.TextPrefixes;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Repository
public class JdbcComponentDao implements com.github.klboke.kkrepo.persistence.jdbc.api.ComponentDao {
  private static final int FULLTEXT_PLAN_PROBE_THRESHOLD = 5_000;
  /**
   * Documents one statement decides when no index narrows a keyword: about 10 ms on MySQL, while a
   * frequent word still fills its page from a fraction of the first window.
   */
  private static final int SEARCH_DOCUMENT_WINDOW = 2_000;
  /**
   * A group or name criterion selecting fewer components decides such a keyword on their documents
   * alone, so a narrow search does not walk the repository over several requests.
   */
  private static final int SEARCH_COORDINATE_RANGE = 10_000;
  private static final int ORDERED_PAGE_WINDOW = 256;
  /** Newest components read for whole words that no index narrows, when no group or name does. */
  private static final int UNINDEXED_SEARCH_WINDOW = 50_000;
  // Avoid computing the virtual cleanup hashes for every candidate on MySQL.
  private static final String COMPONENT_COLUMNS =
      "id, repository_id, format, namespace, name, version, kind, coordinate_hash, attributes_json, last_updated_at";
  private static final String INSERT_SQL = """
      INSERT INTO component
        (repository_id, format, namespace, name, version, kind, coordinate_hash,
         attributes_json, last_updated_at)
      VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
      """;
  private static final String SEARCH_VISIBLE_PREDICATE = """
      (c.format <> 'composer'
       OR (c.name <> '_composer' AND LEFT(c.name, 10) <> '_composer/'))
      AND
      (c.format <> 'terraform'
       OR (c.name <> '.terraform'
           AND c.name NOT LIKE '.terraform/%'
           AND c.name NOT LIKE 'v1/providers/%/package/%'
           AND c.name NOT LIKE 'v1/providers/%/metadata-%'))
      """;

  private final JdbcTemplate jdbcTemplate;
  private final JsonColumns jsonColumns;
  private final ComponentPersistenceDialect componentDialect;
  private final SearchPersistenceDialect searchDialect;
  private final String searchProjection;
  private final String searchSelect;
  private final DatabaseDialect databaseDialect;
  private final String searchCrawlTable;
  private final String searchDocumentWalkTable;
  private final List<String> cleanupFamilyOrder;
  private final RowMapper<ComponentRecord> rowMapper;
  // Advisory node-local cache only: both plans enforce identical repository predicates and
  // ordering. Cache loss, expiry, or disagreement across replicas can only change query cost.
  private final InvalidatableLoadingCache<ComponentSearchPlanKey, Boolean> searchPlanCache =
      new InvalidatableLoadingCache<>("component-search-plans", Duration.ofSeconds(30), 256);

  @Autowired
  public JdbcComponentDao(
      JdbcTemplate jdbcTemplate,
      JsonColumns jsonColumns,
      DatabaseDialect databaseDialect) {
    this.jdbcTemplate = jdbcTemplate;
    this.jsonColumns = jsonColumns;
    this.componentDialect = databaseDialect.components();
    this.searchDialect = databaseDialect.search();
    this.databaseDialect = databaseDialect;
    this.cleanupFamilyOrder = List.copyOf(componentDialect.cleanupFamilyOrderExpressions());
    // Its InnoDB key ends with the primary key, so MySQL walks it in id order without a filesort.
    this.searchCrawlTable = databaseDialect.tableReferenceWithPreferredIndex(
        "component", "idx_component_repository_format");
    this.searchDocumentWalkTable = databaseDialect.tableReferenceWithPreferredIndex(
        "component_search cs", "idx_component_search_repository");
    if (cleanupFamilyOrder.isEmpty()) {
      throw new IllegalStateException("cleanup family order must not be empty");
    }
    this.searchProjection = """
        SELECT c.id, c.repository_id, r.name AS repository_name, c.format, c.namespace,
               c.name, c.version, c.kind, c.last_updated_at,
               CASE
                    WHEN c.format = 'composer'
                      THEN COALESCE(NULLIF(%s, 'null'), c.name)
                    WHEN c.format = 'terraform'
                      THEN NULLIF(%s, 'null')
                    WHEN c.format = 'conda'
                      THEN NULLIF(%s, 'null')
                    WHEN c.format = 'apt'
                      THEN NULLIF(%s, 'null')
                    WHEN c.format = 'alpine'
                      THEN NULLIF(%s, 'null')
                    WHEN c.format = 'r'
                      THEN NULLIF(%s, 'null')
                    ELSE NULL
               END AS storage_path
        """.formatted(
        jsonColumns.extractText("c.attributes_json", "distPath"),
        jsonColumns.extractText("c.attributes_json", "browsePath"),
        jsonColumns.extractText("c.attributes_json", "browsePath"),
        jsonColumns.extractText("c.attributes_json", "assetPath"),
        jsonColumns.extractText("c.attributes_json", "assetPath"),
        jsonColumns.extractText("c.attributes_json", "assetPath"));
    this.searchSelect = searchProjection + """
        FROM component c
        JOIN repository r ON r.id = c.repository_id
        """;
    this.rowMapper = (rs, rowNum) -> new ComponentRecord(
        rs.getLong("id"),
        rs.getLong("repository_id"),
        EnumColumns.read(RepositoryFormat.class, rs.getString("format")),
        rs.getString("namespace"),
        rs.getString("name"),
        rs.getString("version"),
        rs.getString("kind"),
        rs.getBytes("coordinate_hash"),
        jsonColumns.read(rs.getString("attributes_json")),
        nullableInstant(rs, "last_updated_at"));
  }

  public long insert(ComponentRecord record) {
    long id = JdbcInserts.insert(jdbcTemplate, INSERT_SQL, ps -> setInsertParameters(ps, record));
    upsertSearchIndex(id, record);
    return id;
  }

  public Optional<ComponentRecord> findByCoordinateHash(long repositoryId, byte[] coordinateHash) {
    return jdbcTemplate.query("""
        SELECT * FROM component
        WHERE repository_id = ? AND coordinate_hash = ?
        """, rowMapper, repositoryId, coordinateHash).stream().findFirst();
  }

  public Optional<ComponentRecord> findById(long componentId) {
    return jdbcTemplate.query("""
        SELECT * FROM component
        WHERE id = ?
        """, rowMapper, componentId).stream().findFirst();
  }

  @Override
  public Map<Long, Map<String, Object>> findAttributesByIds(List<Long> ids) {
    if (ids.isEmpty()) return Map.of();
    String placeholders = String.join(",", Collections.nCopies(ids.size(), "?"));
    return jdbcTemplate.query(
        "SELECT id, attributes_json FROM component WHERE id IN (" + placeholders + ")", rs -> {
          Map<Long, Map<String, Object>> attributes = new LinkedHashMap<>();
          while (rs.next()) {
            attributes.put(rs.getLong("id"), jsonColumns.read(rs.getString("attributes_json")));
          }
          return attributes;
        }, ids.toArray());
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public Optional<ComponentRecord> findByIdForUpdate(long componentId) {
    return jdbcTemplate.query("""
        SELECT * FROM component
        WHERE id = ?
        FOR UPDATE
        """, rowMapper, componentId).stream().findFirst();
  }

  public long upsertReturningId(ComponentRecord record) {
    long id = upsertReturningIdFromDatabase(record);
    return id;
  }

  public Optional<ComponentRecord> findByGav(long repositoryId, String groupId, String artifactId, String version) {
    return findByCoordinateHash(
        repositoryId,
        HashColumns.componentCoordinateHash(groupId, artifactId, version));
  }

  public Optional<ComponentRecord> findByNameAndVersion(long repositoryId, String name, String version) {
    return findByCoordinateHash(
        repositoryId,
        HashColumns.componentCoordinateHash(null, name, version));
  }

  public List<ComponentRecord> listByRepositoryId(long repositoryId) {
    return jdbcTemplate.query("""
        SELECT * FROM component
        WHERE repository_id = ?
        ORDER BY name, version
        """, rowMapper, repositoryId);
  }

  @Override
  public List<ComponentRecord> listByRepositoryId(long repositoryId, int maxItems) {
    return jdbcTemplate.query("""
        SELECT * FROM component
        WHERE repository_id = ?
        ORDER BY COALESCE(namespace, ''), name, COALESCE(kind, ''), id
        LIMIT ?
        """, rowMapper, repositoryId, Math.max(1, maxItems));
  }

  @Override
  public List<ComponentRecord> listCleanupPage(
      long repositoryId, CleanupFamilyCursor afterFamily, int maxItems) {
    int limit = Math.max(1, maxItems);
    String familyOrder = String.join(", ", cleanupFamilyOrder);
    String order = " ORDER BY " + familyOrder + ", id LIMIT ?";
    if (afterFamily == null) {
      return jdbcTemplate.query(
          "SELECT * FROM component WHERE repository_id = ?" + order,
          rowMapper,
          repositoryId,
          limit);
    }
    var cursorClause = componentDialect.cleanupFamilyCursorClause(
        afterFamily.namespace(), afterFamily.name(), afterFamily.kind());
    List<Object> arguments = new ArrayList<>();
    arguments.add(repositoryId);
    arguments.addAll(cursorClause.arguments());
    arguments.add(limit);
    return jdbcTemplate.query(
        "SELECT * FROM component WHERE repository_id = ? AND " + cursorClause.sql() + order,
        rowMapper,
        arguments.toArray());
  }

  @Override
  public List<CleanupWitness> findCleanupWitnesses(long repositoryId, List<Long> ids, boolean lock) {
    if (ids.isEmpty()) return List.of();
    var args = new ArrayList<Object>();
    args.add(repositoryId);
    args.addAll(ids);
    String parameters = String.join(",", Collections.nCopies(ids.size(), "?"));
    return jdbcTemplate.query("SELECT id, format, namespace, name, kind, version FROM component"
        + " WHERE repository_id = ? AND id IN (" + parameters + ") ORDER BY id" + (lock ? " FOR UPDATE" : ""),
        (rs, index) -> new CleanupWitness(rs.getLong("id"), EnumColumns.read(RepositoryFormat.class, rs.getString("format")),
            rs.getString("namespace"), rs.getString("name"), rs.getString("kind"), rs.getString("version")), args.toArray());
  }

  @Override
  public List<ComponentRecord> listCleanupFamilyPage(long repositoryId, CleanupFamilyCursor family,
      boolean allKinds, long afterId, int limit) {
    var values = componentDialect.cleanupFamilyCursorValues(family.namespace(), family.name(), family.kind());
    int fields = cleanupFamilyOrder.size() - (allKinds ? 1 : 0);
    String predicate = String.join(" = ? AND ", cleanupFamilyOrder.subList(0, fields)) + " = ?";
    List<Object> args = new ArrayList<>();
    args.add(repositoryId);
    args.addAll(values.subList(0, fields));
    args.add(afterId);
    args.add(limit);
    return jdbcTemplate.query("SELECT * FROM component WHERE repository_id = ? AND " + predicate
        + " AND id > ? ORDER BY id LIMIT ?", rowMapper, args.toArray());
  }

  @Override
  public SearchPage listSearchPage(
      long repositoryId,
      RepositoryFormat format,
      ComponentSearchFilter filter,
      long afterComponentId,
      int maxItems,
      int maxExamined) {
    java.util.Objects.requireNonNull(format, "format");
    ComponentSearchFilter criteria = filter == null ? ComponentSearchFilter.NONE : filter;
    List<Object> arguments = new ArrayList<>();
    StringBuilder sql;
    int examined = 0;
    if (criteria.keyword() == null) {
      if (criteria.namespace() != null && criteria.name() == null && searchDialect.supportsAdaptiveComponentSearch()) {
        SearchPage ordered = tryOrderedPage(repositoryId, format, criteria, null, afterComponentId, maxItems);
        if (ordered != null) return ordered;
      }
      // The repository keyset can stop as soon as enough versions match.
      sql = new StringBuilder("SELECT ").append(COMPONENT_COLUMNS).append(" FROM ")
          .append(criteria.namespace() == null && criteria.name() == null ? searchCrawlTable : "component");
      appendSearchPredicates(sql, arguments, repositoryId, format, criteria);
    } else {
      if (criteria.keyword().words().isEmpty()) {
        return SearchPage.narrowed(List.of(), maxItems, 0);
      }
      KeywordMatch match = searchDialect.matchKeyword("cs", criteria.keyword());
      String componentTable = "component c";
      String documentJoin = "JOIN";
      if (!match.indexed()) {
        CoordinateRange range = narrowCoordinateRange(
            repositoryId, criteria, Math.min(SEARCH_COORDINATE_RANGE, Math.max(1, maxExamined)));
        if (range == null) {
          return walkSearchDocuments(
              repositoryId, format, criteria, match, afterComponentId, maxItems, maxExamined);
        }
        componentTable = range.table();
        examined = range.components();
      } else if (preferComponentsFirst(List.of(repositoryId), format, criteria, match.indexQuery(), "?")) {
        if (criteria.namespace() == null && criteria.name() == null && criteria.version() == null) {
          SearchPage ordered = tryOrderedPage(repositoryId, format, criteria, match, afterComponentId, maxItems);
          if (ordered != null) return ordered;
        } else {
          // Filter the coordinates before looking up their documents.
          documentJoin = searchDialect.orderedDocumentJoin();
        }
      }
      // Keyword words come from the full-text index of the component_search documents. The derived
      // table exposes only component_id, so the unqualified predicates below still name component.
      sql = new StringBuilder("SELECT c.* FROM ").append(componentTable)
          .append(" ").append(documentJoin).append(" (SELECT cs.component_id FROM component_search cs")
          .append(" WHERE cs.repository_id = ? AND cs.component_id > ? AND ").append(match.sql())
          .append(") matched ON matched.component_id = c.id");
      arguments.add(repositoryId);
      // A merge join can otherwise restart the document scan at the beginning on every page.
      arguments.add(Math.max(0, afterComponentId));
      arguments.addAll(match.arguments());
      appendSearchPredicates(sql, arguments, repositoryId, format, criteria);
    }
    sql.append(" AND id > ? ORDER BY id LIMIT ?");
    arguments.add(Math.max(0, afterComponentId));
    arguments.add(Math.max(1, maxItems));
    return SearchPage.narrowed(
        jdbcTemplate.query(sql.toString(), rowMapper, arguments.toArray()), maxItems, examined);
  }

  /**
   * Try the next few components in id order before sorting a large match set. Use an index-only
   * boundary so gaps and interleaved repositories do not shrink the window. If it fails to fill a
   * page, retry the normal query from the original cursor. Neither the probe nor the cached plan
   * estimate can change which rows or continuation token the caller receives.
   */
  private SearchPage tryOrderedPage(
      long repositoryId, RepositoryFormat format, ComponentSearchFilter criteria, KeywordMatch match,
      long afterComponentId, int maxItems) {
    long after = Math.max(0, afterComponentId);
    List<Long> end = jdbcTemplate.queryForList("SELECT id FROM " + searchCrawlTable
            + " WHERE repository_id = ? AND format = ? AND id > ? ORDER BY id LIMIT 1 OFFSET ?",
        Long.class, repositoryId, EnumColumns.write(format), after, ORDERED_PAGE_WINDOW - 1);
    if (end.isEmpty()) return null;

    List<Object> args = new ArrayList<>();
    StringBuilder sql = new StringBuilder("SELECT component.* FROM ").append(searchCrawlTable);
    if (match == null) {
      appendSearchPredicates(sql, args, repositoryId, format, criteria);
    } else {
      sql.append(" ").append(searchDialect.orderedDocumentJoin())
          .append(" component_search cs ON cs.component_id = component.id")
          .append(" WHERE component.repository_id = ? AND component.format = ? AND cs.repository_id = ? AND ")
          .append(match.sql());
      args.add(repositoryId);
      args.add(EnumColumns.write(format));
      args.add(repositoryId);
      args.addAll(match.arguments());
    }
    sql.append(" AND component.id > ? AND component.id <= ? ORDER BY component.id LIMIT ?");
    args.add(after);
    args.add(end.getFirst());
    args.add(Math.max(1, maxItems));
    List<ComponentRecord> rows = jdbcTemplate.query(sql.toString(), rowMapper, args.toArray());
    return rows.size() == maxItems ? SearchPage.narrowed(rows, maxItems, 0) : null;
  }

  /** The components of one repository selected by a coordinate index, and the table reference using it. */
  private record CoordinateRange(String table, int components) {}

  /**
   * The index range of the group or name criterion when it holds fewer than {@code limit}
   * components, null when there is no such criterion or it selects more.
   */
  private CoordinateRange narrowCoordinateRange(long repositoryId, ComponentSearchFilter filter, int limit) {
    ComponentSearchFilter.TextCriterion namespace = filter.namespace();
    ComponentSearchFilter.TextCriterion name = filter.name();
    CoordinateRange range = null;
    if (namespace != null) {
      // Only an exact namespace lets the index continue with the name.
      range = coordinateRange(
          repositoryId, "idx_component_repo_ns_name", namespace, namespace.prefix() ? null : name, limit);
    }
    if (range == null && name != null) {
      range = coordinateRange(repositoryId, "idx_component_repo_name", null, name, limit);
    }
    return range;
  }

  /**
   * Counts an index range up to {@code limit}. It leaves out the case-sensitive comparison, which
   * the index cannot decide: names of another case would be read without being counted.
   */
  private CoordinateRange coordinateRange(
      long repositoryId,
      String index,
      ComponentSearchFilter.TextCriterion namespace,
      ComponentSearchFilter.TextCriterion name,
      int limit) {
    String table = databaseDialect.tableReferenceWithPreferredIndex("component c", index);
    StringBuilder sql = new StringBuilder("SELECT COUNT(*) FROM (SELECT 1 FROM ").append(table)
        .append(" WHERE repository_id = ?");
    List<Object> arguments = new ArrayList<>(List.of(repositoryId));
    appendIndexRange(sql, arguments, "namespace", namespace);
    appendIndexRange(sql, arguments, "name", name);
    arguments.add(limit);
    int components = jdbcTemplate.queryForObject(
        sql.append(" LIMIT ?) selected").toString(), Integer.class, arguments.toArray());
    return components < limit ? new CoordinateRange(table, components) : null;
  }

  private static void appendIndexRange(
      StringBuilder sql, List<Object> arguments, String column, ComponentSearchFilter.TextCriterion criterion) {
    if (criterion != null) {
      sql.append(" AND ").append(column).append(criterion.prefix() ? " LIKE ? ESCAPE '!'" : " = ?");
      arguments.add(criterion.prefix() ? TextPrefixes.likePrefixPattern(criterion.value()) : criterion.value());
    }
  }

  /**
   * Reads the repository's search documents in component id order, window by window, until the page
   * is full or {@code maxExamined} documents are read: the path of keywords that neither the
   * full-text index nor a coordinate index can narrow. The ids of a window come from the index
   * alone, so the criteria are decided on that many documents at most, whatever they match.
   */
  private SearchPage walkSearchDocuments(
      long repositoryId,
      RepositoryFormat format,
      ComponentSearchFilter filter,
      KeywordMatch match,
      long afterComponentId,
      int maxItems,
      int maxExamined) {
    List<ComponentRecord> found = new ArrayList<>();
    long after = Math.max(0, afterComponentId);
    int limit = Math.max(1, maxItems);
    int budget = Math.max(1, maxExamined);
    int examined = 0;
    while (examined < budget) {
      int window = Math.min(SEARCH_DOCUMENT_WINDOW, budget - examined);
      List<Long> ids = jdbcTemplate.query("SELECT component_id FROM " + searchDocumentWalkTable
              + " WHERE repository_id = ? AND component_id > ? ORDER BY component_id LIMIT ?",
          (rs, rowNum) -> rs.getLong(1), repositoryId, after, window);
      if (!ids.isEmpty()) {
        found.addAll(matchSearchDocuments(
            repositoryId, format, filter, match, after, ids.getLast(), limit - found.size()));
      }
      if (found.size() == limit) {
        long last = found.getLast().id();
        return new SearchPage(found, last, examined + (int) ids.stream().filter(id -> id <= last).count());
      }
      examined += ids.size();
      if (ids.size() < window) {
        return new SearchPage(found, null, examined);
      }
      after = ids.getLast();
    }
    return new SearchPage(found, after, examined);
  }

  /**
   * The matching components of one window of search documents. The documents repeat the component
   * coordinates, so every criterion applies before the limit.
   */
  private List<ComponentRecord> matchSearchDocuments(
      long repositoryId,
      RepositoryFormat format,
      ComponentSearchFilter filter,
      KeywordMatch match,
      long afterComponentId,
      long lastComponentId,
      int maxItems) {
    List<Object> arguments = new ArrayList<>();
    StringBuilder sql = new StringBuilder("SELECT c.* FROM component c JOIN (SELECT component_id FROM ")
        .append(searchDocumentWalkTable);
    appendSearchPredicates(sql, arguments, repositoryId, format, filter);
    sql.append(" AND ").append(match.sql())
        .append(" AND component_id > ? AND component_id <= ? ORDER BY component_id LIMIT ?")
        .append(") matched ON matched.component_id = c.id ORDER BY c.id");
    arguments.addAll(match.arguments());
    arguments.add(afterComponentId);
    arguments.add(lastComponentId);
    arguments.add(maxItems);
    return jdbcTemplate.query(sql.toString(), rowMapper, arguments.toArray());
  }

  private void appendSearchPredicates(
      StringBuilder sql,
      List<Object> arguments,
      long repositoryId,
      RepositoryFormat format,
      ComponentSearchFilter filter) {
    sql.append(" WHERE repository_id = ? AND format = ?");
    arguments.add(repositoryId);
    arguments.add(EnumColumns.write(format));
    appendTextCriterion(sql, arguments, "namespace", filter.namespace(), true);
    appendTextCriterion(sql, arguments, "name", filter.name(), true);
    appendTextCriterion(sql, arguments, "version", filter.version(), false);
  }

  private void appendTextCriterion(
      StringBuilder sql,
      List<Object> arguments,
      String column,
      ComponentSearchFilter.TextCriterion criterion,
      boolean indexed) {
    if (criterion == null) {
      return;
    }
    if (!criterion.prefix()) {
      appendExactCoordinate(sql, arguments, column, criterion.value(), indexed);
      return;
    }
    TextMatchClause clause = componentDialect.caseSensitivePrefix(column, criterion.value());
    sql.append(" AND ").append(clause.sql());
    arguments.addAll(clause.arguments());
  }

  /**
   * The plain equality reaches the MySQL prefix indexes, the LEFT() copy reaches the PostgreSQL
   * expression indexes, and the case-sensitive copy makes the match exact on every backend.
   */
  private void appendExactCoordinate(
      StringBuilder sql, List<Object> arguments, String column, String value, boolean indexed) {
    if (value == null) {
      return;
    }
    sql.append(" AND ").append(column).append(" = ?");
    arguments.add(value);
    if (indexed && componentDialect.requiresCoordinatePrefixEquality()) {
      sql.append(" AND LEFT(").append(column).append(", 191) = LEFT(?, 191)");
      arguments.add(value);
    }
    sql.append(" AND ").append(componentDialect.caseSensitiveText(column)).append(" = ?");
    arguments.add(value);
  }

  public List<String> listDistinctNamesByRepositoryId(long repositoryId) {
    return jdbcTemplate.queryForList("""
        SELECT DISTINCT name
        FROM component
        WHERE repository_id = ? AND name IS NOT NULL AND name <> ''
        ORDER BY name
        """, String.class, repositoryId);
  }

  public List<ComponentRecord> listByName(long repositoryId, String name) {
    if (componentDialect.requiresCoordinatePrefixEquality()) {
      return jdbcTemplate.query("""
          SELECT * FROM component
          WHERE repository_id = ? AND LEFT(name, 191) = LEFT(?, 191) AND name = ?
          ORDER BY version
          """, rowMapper, repositoryId, name, name);
    }
    return jdbcTemplate.query("""
        SELECT * FROM component
        WHERE repository_id = ? AND name = ?
        ORDER BY version
        """, rowMapper, repositoryId, name);
  }

  @Override
  public List<String> listCandidateNames(long repositoryId, CleanupFamilyCursor after, String namePrefix,
      List<CandidateWord> words, boolean matchAny, int limit) {
    var sql = new StringBuilder("SELECT name FROM component WHERE repository_id = ?");
    var args = new ArrayList<Object>();
    args.add(repositoryId);
    if (after != null) {
      var cursor = componentDialect.cleanupFamilyCursorClause(after.namespace(), after.name(), after.kind());
      sql.append(" AND ").append(cursor.sql());
      args.addAll(cursor.arguments());
    }
    if (namePrefix != null) {
      var prefix = componentDialect.caseSensitivePrefix("name", namePrefix);
      sql.append(" AND ").append(prefix.sql());
      args.addAll(prefix.arguments());
    }
    if (!words.isEmpty()) {
      // Older rows can have only the flat keywords or neither projection.
      String flat = "POSITION(? IN " + jsonColumns.extractText("attributes_json", "keywords") + ")";
      String fields = "POSITION(? IN " + jsonColumns.extractText("attributes_json", "fieldKeywords") + ")";
      var conditions = new ArrayList<String>();
      for (var word : words) {
        boolean qualified = word.qualified() != null;
        conditions.add("COALESCE(" + (qualified ? fields + ", " : "") + flat + ", 1) > 0");
        if (qualified) args.add(word.qualified());
        args.add(word.text());
      }
      sql.append(" AND (").append(String.join(matchAny ? " OR " : " AND ", conditions)).append(")");
    }
    // Deduplicate after LIMIT so a dense match can stop at the first index page.
    sql.append(" ORDER BY ").append(String.join(", ", cleanupFamilyOrder)).append(", id LIMIT ?");
    args.add(limit);
    return jdbcTemplate.queryForList(sql.toString(), String.class, args.toArray()).stream().distinct().toList();
  }

  @Override
  public List<ComponentRecord> listByNames(long repositoryId, List<String> names, int limit) {
    if (names.isEmpty()) return List.of();
    var args = new ArrayList<Object>();
    args.add(repositoryId);
    String slots = String.join(",", Collections.nCopies(names.size(), "?"));
    var sql = new StringBuilder("SELECT * FROM component WHERE repository_id = ? AND name IN (")
        .append(slots).append(")");
    args.addAll(names);
    String binary = componentDialect.caseSensitiveText("name");
    if (componentDialect.requiresCoordinatePrefixEquality()) {
      sql.append(" AND LEFT(name, 191) IN (")
          .append(String.join(",", Collections.nCopies(names.size(), "LEFT(?, 191)"))).append(")");
    } else {
      sql.append(" AND ").append(binary).append(" IN (").append(slots).append(")");
    }
    args.addAll(names);
    sql.append(" ORDER BY ").append(binary).append(", id LIMIT ?");
    args.add(limit);
    return jdbcTemplate.query(sql.toString(), rowMapper, args.toArray());
  }

  @Override
  public List<String> listVersionsByName(
      long repositoryId, RepositoryFormat format, String name) {
    return jdbcTemplate.queryForList("""
        SELECT version
        FROM component
        WHERE repository_id = ? AND name = ? AND format = ? AND version IS NOT NULL
        """, String.class, repositoryId, name, EnumColumns.write(format));
  }

  public List<ComponentRecord> listByGa(long repositoryId, String groupId, String artifactId) {
    return jdbcTemplate.query("""
        SELECT * FROM component
        WHERE repository_id = ? AND namespace = ? AND name = ?
        ORDER BY version
        """, rowMapper, repositoryId, groupId, artifactId);
  }

  public List<ComponentSearchRow> search(String keyword, RepositoryFormat format, int limit) {
    String normalized = keyword == null ? "" : keyword.trim();
    int safeLimit = Math.max(1, Math.min(limit, 300));
    if (normalized.isEmpty() && format == null) {
      return jdbcTemplate.query(searchSelect + "WHERE " + SEARCH_VISIBLE_PREDICATE + """
          ORDER BY c.last_updated_at DESC, c.id DESC
          LIMIT ?
          """, searchRowMapper, safeLimit);
    }
    if (normalized.isEmpty()) {
      return jdbcTemplate.query(searchSelect + """
          WHERE c.format = ?
            AND
          """ + SEARCH_VISIBLE_PREDICATE + """
          ORDER BY c.last_updated_at DESC, c.id DESC
          LIMIT ?
          """, searchRowMapper, EnumColumns.write(format), safeLimit);
    }
    String booleanQuery = searchDialect.prepareComponentQuery(normalized);
    if (booleanQuery.isBlank()) {
      return List.of();
    }
    if (format == null) {
      String sql = (searchProjection + """
          FROM component_search cs
          JOIN component c ON c.id = cs.component_id
          JOIN repository r ON r.id = c.repository_id
          WHERE %s
            AND
          """ + SEARCH_VISIBLE_PREDICATE + """
          ORDER BY c.last_updated_at DESC, r.name, c.namespace, c.name, c.version
          LIMIT ?
          """).replace("%s", searchDialect.componentSearchPredicate("cs"));
      return jdbcTemplate.query(sql, searchRowMapper, booleanQuery, safeLimit);
    }
    String sql = (searchProjection + """
        FROM component_search cs
        JOIN component c ON c.id = cs.component_id
        JOIN repository r ON r.id = c.repository_id
        WHERE c.format = ?
          AND %s
          AND
        """ + SEARCH_VISIBLE_PREDICATE + """
        ORDER BY c.last_updated_at DESC, r.name, c.namespace, c.name, c.version
        LIMIT ?
        """).replace("%s", searchDialect.componentSearchPredicate("cs"));
    return jdbcTemplate.query(
        sql, searchRowMapper, EnumColumns.write(format), booleanQuery, safeLimit);
  }

  public List<ComponentSearchRow> searchByRepositoryIds(List<Long> repositoryIds, String keyword, int limit) {
    return searchByRepositoryIds(repositoryIds, RepositoryFormat.NPM, keyword, limit);
  }

  public List<ComponentSearchRow> searchByRepositoryIds(
      List<Long> repositoryIds,
      RepositoryFormat format,
      String keyword,
      int limit) {
    return searchPageByRepositoryIds(repositoryIds, format, keyword, null, limit);
  }

  @Override
  public List<ComponentSearchRow> searchPageByRepositoryIds(
      List<Long> repositoryIds,
      RepositoryFormat format,
      String keyword,
      ComponentSearchCursor after,
      int limit) {
    return searchPageByRepositoryIds(repositoryIds, format, keyword, after, limit, Map.of());
  }

  @Override
  public List<ComponentSearchRow> searchPageByRepositoryIds(
      List<Long> repositoryIds, RepositoryFormat format, String keyword,
      ComponentSearchCursor after, int limit,
      Map<Long, AssetPathFilter> filters) {
    return searchPageByRepositoryIds(
        repositoryIds, format, keyword, ComponentSearchFilter.NONE, after, limit, filters);
  }

  @Override
  public List<ComponentSearchRow> searchPageByRepositoryIds(
      List<Long> repositoryIds, RepositoryFormat format, String keyword, ComponentSearchFilter filter,
      ComponentSearchCursor after, int limit,
      Map<Long, AssetPathFilter> filters) {
    if (repositoryIds == null || repositoryIds.isEmpty()) {
      return List.of();
    }
    KeywordMatch match = searchKeywordMatch(keyword, filter.keyword());
    if (match != null && match.sql().isEmpty()) {
      return List.of();
    }
    int safeLimit = Math.max(1, Math.min(limit, 300));
    String placeholders = String.join(",", Collections.nCopies(repositoryIds.size(), "?"));
    boolean fullText = match != null;
    boolean byCoordinate = filter.namespace() != null || filter.name() != null;
    boolean windowed = fullText && !match.indexed() && !byCoordinate;
    boolean componentsFirst = fullText && match.indexed()
        && preferComponentsFirst(repositoryIds, format, filter, match.indexQuery(), placeholders);
    // With coordinates, the component row can discard candidates before we visit their
    // documents. For a common keyword alone, keep scanning the narrower ordering index.
    boolean orderedPlan = !byCoordinate && (!fullText || windowed || (componentsFirst && filter.version() == null));
    String hint = orderedPlan && !windowed
        ? searchDialect.orderedComponentSearchHint(
            format != null, repositoryIds.size() == 1, fullText)
        : "";
    List<Object> args = new ArrayList<>();
    StringBuilder sql = new StringBuilder(hintedSearchProjection(hint));
    if (componentsFirst && !orderedPlan) {
      sql.append("FROM component c ").append(searchDialect.orderedDocumentJoin())
          .append(" component_search cs ON cs.component_id = c.id\n");
    } else if (!orderedPlan) {
      sql.append(fullText ? """
          FROM component_search cs
          JOIN component c ON c.id = cs.component_id
          """ : """
          FROM component c
          """);
    } else {
      sql.append("FROM ");
      if (windowed) {
        appendNewestComponents(sql, args, repositoryIds, placeholders, format, after);
      } else {
        sql.append("component");
      }
      sql.append(" search_order\n");
      if (fullText) {
        sql.append("JOIN component_search cs ON cs.component_id = search_order.id\n");
      }
      // Keep the ordered scan index-only until the permission/full-text predicates have selected
      // a result. This avoids fetching every skipped component row for sparse repository scopes.
      sql.append("JOIN component c ON c.id = search_order.id\n");
    }
    sql.append("JOIN repository r ON r.id = c.repository_id\nWHERE ")
        .append(orderedPlan ? "search_order" : "c")
        .append(".repository_id IN (\n");
    sql.append(placeholders).append(")\n");
    args.addAll(repositoryIds);
    if (format != null) {
      sql.append("  AND ")
          .append(orderedPlan ? "search_order" : "c")
          .append(".format = ?\n");
      args.add(EnumColumns.write(format));
    }
    if (fullText) {
      // component_search is the cheapest place to discard unauthorized full-text hits. Keep the
      // component predicate above as the authoritative defense if a denormalized row ever drifts.
      sql.append("  AND cs.repository_id IN (").append(placeholders).append(")\n");
      args.addAll(repositoryIds);
      sql.append("  AND ").append(match.sql()).append('\n');
      args.addAll(match.arguments());
    }
    appendTextCriterion(sql, args, "c.namespace", filter.namespace(), true);
    appendTextCriterion(sql, args, "c.name", filter.name(), true);
    appendTextCriterion(sql, args, "c.version", filter.version(), false);
    sql.append('\n');
    if (!filters.isEmpty()) {
      sql.append(" AND EXISTS (SELECT 1 FROM asset selector_asset WHERE selector_asset.component_id = c.id")
          .append(" AND selector_asset.repository_id = c.repository_id AND ")
          .append(SelectorCandidateSql.repositories("selector_asset", filters, args)).append(")\n");
    }
    sql.append("  AND ").append(SEARCH_VISIBLE_PREDICATE).append('\n');
    String orderAlias = orderedPlan ? "search_order" : "c";
    appendSearchCursor(sql, args, orderAlias, after);
    sql.append("ORDER BY ")
        .append(searchDialect.componentSearchOrderBy(orderAlias))
        .append("\nLIMIT ?\n");
    args.add(safeLimit);
    return jdbcTemplate.query(sql.toString(), searchRowMapper, args.toArray());
  }

  /** Null without a keyword; an empty predicate for a keyword that holds no word. */
  private KeywordMatch searchKeywordMatch(String keyword, ComponentSearchFilter.KeywordCriterion wholeWords) {
    if (wholeWords != null) {
      return wholeWords.words().isEmpty()
          ? new KeywordMatch("", List.of(), "") : searchDialect.matchKeyword("cs", wholeWords);
    }
    if (keyword == null || keyword.isBlank()) {
      return null;
    }
    String query = searchDialect.prepareComponentQuery(keyword.trim());
    return query.isBlank()
        ? new KeywordMatch("", List.of(), "")
        : new KeywordMatch(searchDialect.componentSearchPredicate("cs"), List.of(query), query);
  }

  /** The newest components of the scope after the cursor, read from the ordering indexes alone. */
  private void appendNewestComponents(
      StringBuilder sql, List<Object> args, List<Long> repositoryIds, String placeholders,
      RepositoryFormat format, ComponentSearchCursor after) {
    sql.append("(SELECT newest.id, newest.repository_id, newest.format, newest.last_updated_at FROM component newest")
        .append(" WHERE newest.repository_id IN (").append(placeholders).append(")\n");
    args.addAll(repositoryIds);
    if (format != null) {
      sql.append("  AND newest.format = ?\n");
      args.add(EnumColumns.write(format));
    }
    appendSearchCursor(sql, args, "newest", after);
    sql.append("ORDER BY ").append(searchDialect.componentSearchOrderBy("newest")).append(" LIMIT ?)");
    args.add(UNINDEXED_SEARCH_WINDOW);
  }

  private static void appendSearchCursor(
      StringBuilder sql, List<Object> args, String orderAlias, ComponentSearchCursor after) {
    if (after != null && after.lastUpdatedAt() != null) {
      sql.append("  AND (").append(orderAlias).append(".last_updated_at < ?\n")
          .append("       OR (").append(orderAlias).append(".last_updated_at = ? AND ")
          .append(orderAlias).append(".id < ?)\n")
          .append("       OR ").append(orderAlias).append(".last_updated_at IS NULL)\n");
      args.add(nullableTimestamp(after.lastUpdatedAt()));
      args.add(nullableTimestamp(after.lastUpdatedAt()));
      args.add(after.id());
    } else if (after != null) {
      sql.append("  AND ").append(orderAlias).append(".last_updated_at IS NULL AND ")
          .append(orderAlias).append(".id < ?\n");
      args.add(after.id());
    }
  }

  private boolean preferComponentsFirst(
      List<Long> repositoryIds, RepositoryFormat format, ComponentSearchFilter filter,
      String booleanQuery, String placeholders) {
    if (!searchDialect.supportsAdaptiveComponentSearch()) return false;
    // The full-text probe itself can be expensive for common words. A small coordinate
    // range is already a good starting point, even on the first request for a keyword.
    // Do not cache that choice under the keyword: another request may omit the filter.
    if (repositoryIds.size() == 1
        && narrowCoordinateRange(repositoryIds.getFirst(), filter, ORDERED_PAGE_WINDOW) != null) {
      return true;
    }
    ComponentSearchPlanKey key = new ComponentSearchPlanKey(
        repositoryIds.stream().distinct().sorted().toList(), format, booleanQuery);
    return searchPlanCache.get(key, () -> probeFullTextSearch(repositoryIds, format, booleanQuery, placeholders));
  }

  private boolean probeFullTextSearch(
      List<Long> repositoryIds, RepositoryFormat format, String booleanQuery, String placeholders) {
    List<Object> args = new ArrayList<>(repositoryIds);
    StringBuilder sql = new StringBuilder("""
        SELECT 1
        FROM component_search cs
        WHERE cs.repository_id IN (
        """).append(placeholders).append(")\n");
    if (format != null) {
      sql.append("  AND cs.format = ?\n");
      args.add(EnumColumns.write(format));
    }
    sql.append("  AND ").append(searchDialect.componentSearchPredicate("cs")).append('\n');
    args.add(booleanQuery);
    // Only the existence of the first match beyond the threshold affects the plan.
    sql.append("LIMIT 1 OFFSET ?");
    args.add(FULLTEXT_PLAN_PROBE_THRESHOLD);
    return !jdbcTemplate.queryForList(sql.toString(), Long.class, args.toArray()).isEmpty();
  }

  private String hintedSearchProjection(String hint) {
    if (hint == null || hint.isBlank()) {
      return searchProjection;
    }
    if (!searchProjection.startsWith("SELECT ")) {
      throw new IllegalStateException("component search projection must start with SELECT");
    }
    return "SELECT " + hint + " " + searchProjection.substring("SELECT ".length());
  }

  public List<ComponentRecord> searchComponentsByRepositoryIds(
      List<Long> repositoryIds,
      RepositoryFormat format,
      String keyword,
      int limit) {
    if (repositoryIds == null || repositoryIds.isEmpty()) {
      return List.of();
    }
    String normalized = keyword == null ? "" : keyword.trim();
    int safeLimit = Math.max(1, Math.min(limit, 300));
    String placeholders = String.join(",", Collections.nCopies(repositoryIds.size(), "?"));
    List<Object> args = new ArrayList<>(repositoryIds);
    args.add(EnumColumns.write(format));
    StringBuilder sql = new StringBuilder("""
        SELECT c.*
        FROM component c
        WHERE c.repository_id IN (
        """);
    sql.append(placeholders).append(") AND c.format = ?");
    if (!normalized.isEmpty()) {
      String booleanQuery = searchDialect.prepareComponentQuery(normalized);
      if (booleanQuery.isBlank()) return List.of();
      int fromIndex = sql.indexOf("FROM component c");
      sql.replace(fromIndex, fromIndex + "FROM component c".length(), """
          FROM component_search cs
          JOIN component c ON c.id = cs.component_id""");
      sql.append("\n  AND ").append(searchDialect.componentSearchPredicate("cs")).append('\n');
      args.add(booleanQuery);
    }
    sql.append("""
        ORDER BY c.last_updated_at DESC, c.namespace, c.name, c.version
        LIMIT ?
        """);
    args.add(safeLimit);
    return jdbcTemplate.query(sql.toString(), rowMapper, args.toArray());
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public boolean lockComponentsForDeletion(long repositoryId, List<Long> componentIds) {
    return componentIds.isEmpty() || jdbcTemplate.queryForList(databaseDialect.directoryDeletion().lockComponents(),
        Long.class, DirectoryDeletionSql.ids(componentIds), repositoryId).equals(componentIds);
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public void deleteEmptyComponents(long repositoryId, List<Long> componentIds) {
    if (componentIds.isEmpty()) return;
    jdbcTemplate.update(databaseDialect.directoryDeletion().deleteEmptyComponents(),
        DirectoryDeletionSql.ids(componentIds), repositoryId);
  }

  public int deleteIfNoAssets(long componentId) {
    return jdbcTemplate.update("""
        DELETE FROM component
        WHERE id = ? AND NOT EXISTS (SELECT 1 FROM asset WHERE component_id = ?)
        """, componentId, componentId);
  }

  public int deleteByRepositoryIdAndFormat(long repositoryId, RepositoryFormat format) {
    return jdbcTemplate.update(
        "DELETE FROM component WHERE repository_id = ? AND format = ?",
        repositoryId,
        EnumColumns.write(format));
  }

  public int touchLastUpdated(long componentId, java.time.Instant when) {
    int updated = jdbcTemplate.update("""
        UPDATE component SET last_updated_at = ? WHERE id = ?
        """, nullableTimestamp(when), componentId);
    jdbcTemplate.update("""
        UPDATE component_search SET refreshed_at = CURRENT_TIMESTAMP WHERE component_id = ?
        """, componentId);
    return updated;
  }

  public int updateAttributes(long componentId, Map<String, Object> attributes, java.time.Instant when) {
    int updated = jdbcTemplate.update("""
        UPDATE component
        SET attributes_json = ?, last_updated_at = ?
        WHERE id = ?
        """, jsonColumns.parameter(attributes), nullableTimestamp(when), componentId);
    findById(componentId).ifPresent(record -> upsertSearchIndex(componentId, record));
    return updated;
  }

  private void upsertSearchIndex(long componentId, ComponentRecord record) {
    componentDialect.upsertSearchDocument(jdbcTemplate, new ComponentSearchDocument(
        componentId,
        record.repositoryId(),
        EnumColumns.write(record.format()),
        record.namespace(),
        record.name(),
        record.version(),
        searchKeywords(record)));
  }

  private long upsertReturningIdFromDatabase(ComponentRecord record) {
    long componentId = componentDialect.upsertAndReturnId(jdbcTemplate, new ComponentUpsert(
        record.repositoryId(),
        EnumColumns.write(record.format()),
        record.namespace(),
        record.name(),
        record.version(),
        record.kind(),
        record.coordinateHash(),
        jsonColumns.write(record.attributes()),
        nullableTimestamp(record.lastUpdatedAt())));
    upsertSearchIndex(componentId, record);
    return componentId;
  }

  private void setInsertParameters(PreparedStatement ps, ComponentRecord record) throws SQLException {
    ps.setLong(1, record.repositoryId());
    ps.setString(2, EnumColumns.write(record.format()));
    ps.setString(3, record.namespace());
    ps.setString(4, record.name());
    ps.setString(5, record.version());
    ps.setString(6, record.kind());
    ps.setBytes(7, record.coordinateHash());
    jsonColumns.bind(ps, 8, record.attributes());
    ps.setTimestamp(9, nullableTimestamp(record.lastUpdatedAt()));
  }

  private String searchKeywords(ComponentRecord record) {
    List<String> tokens = new ArrayList<>();
    addToken(tokens, record.namespace());
    addToken(tokens, record.name());
    addToken(tokens, record.version());
    addToken(tokens, record.kind());
    addToken(tokens, record.format() == null ? null : record.format().name().toLowerCase(Locale.ROOT));
    if (record.attributes() != null) {
      record.attributes().forEach((key, value) -> {
        addToken(tokens, key);
        if (value instanceof String s) addToken(tokens, s);
      });
    }
    return String.join(" ", tokens);
  }

  private static void addToken(List<String> tokens, String value) {
    if (value == null || value.isBlank()) return;
    tokens.add(value);
  }

  public long countByRepositoryId(long repositoryId) {
    Long count = jdbcTemplate.queryForObject(
        "SELECT COUNT(*) FROM component WHERE repository_id = ?",
        Long.class,
        repositoryId);
    return count == null ? 0 : count;
  }

  private final RowMapper<ComponentSearchRow> searchRowMapper = (rs, rowNum) -> new ComponentSearchRow(
      rs.getLong("id"),
      rs.getLong("repository_id"),
      rs.getString("repository_name"),
      EnumColumns.read(RepositoryFormat.class, rs.getString("format")),
      rs.getString("namespace"),
      rs.getString("name"),
      rs.getString("version"),
      rs.getString("kind"),
      nullableInstant(rs, "last_updated_at"),
      rs.getString("storage_path"));

  private record ComponentSearchPlanKey(
      List<Long> repositoryIds, RepositoryFormat format, String booleanQuery) {
    private ComponentSearchPlanKey {
      repositoryIds = List.copyOf(repositoryIds);
    }
  }

}
