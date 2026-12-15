package com.github.klboke.kkrepo.server.management;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.github.klboke.kkrepo.auth.PermissionAction;
import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.persistence.jdbc.api.AssetDao.AssetWithBlob;
import com.github.klboke.kkrepo.persistence.jdbc.api.ComponentSearchFilter;
import com.github.klboke.kkrepo.persistence.jdbc.api.ComponentSearchFilter.KeywordCriterion;
import com.github.klboke.kkrepo.persistence.jdbc.api.ComponentSearchFilter.TextCriterion;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.ComponentRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.RepositoryRecord;
import com.github.klboke.kkrepo.server.browse.BrowseAssetVisibility;
import com.github.klboke.kkrepo.server.management.NexusAssetIdCodec.DecodedComponentContinuation;
import com.github.klboke.kkrepo.server.management.NexusAssetManagementService.InvalidSearchRequestException;
import com.github.klboke.kkrepo.server.management.NexusAssetManagementService.SearchAssetView;
import com.github.klboke.kkrepo.server.management.NexusComponentSearchBackend.Candidate;
import com.github.klboke.kkrepo.server.management.NexusComponentSearchBackend.CandidatePage;
import com.github.klboke.kkrepo.server.management.NexusComponentSearchBackend.Cursor;
import com.github.klboke.kkrepo.server.repositories.RepositoryCatalogCache;
import com.github.klboke.kkrepo.server.repositories.RepositoryCatalogCache.RepositoryCatalog;
import com.github.klboke.kkrepo.server.security.SecurityManagementService.RepositoryAccessMode;
import jakarta.servlet.http.HttpServletRequest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.stereotype.Service;

/**
 * Nexus-compatible component search ({@code GET /service/rest/v1/search}).
 *
 * <p>Components are enumerated repository by repository in ascending repository ID, and by
 * ascending component ID inside each repository. The continuation token carries only that
 * position, so any replica can serve the next page; filters are sent again by the client on every
 * request, as Nexus clients do. Matching runs in {@link NexusComponentSearchBackend}; this class
 * parses the request, resolves and authorizes repositories, filters assets by permission and
 * shapes the Nexus response.
 */
@Service
public class NexusComponentSearchService {
  static final int PAGE_SIZE = 50;
  private static final int FETCH_SIZE = PAGE_SIZE + 1;
  /** Bounds the rows one request reads when permissions hide most components of a repository. */
  static final int MAX_SCANNED_COMPONENTS = 50 * FETCH_SIZE;

  private final RepositoryCatalogCache repositoryCatalog;
  private final NexusComponentSearchBackend backend;
  private final NexusAssetAuthorizer authorizer;
  private final NexusAssetIdCodec idCodec;
  private final NexusAssetManagementService assetService;

  public NexusComponentSearchService(
      RepositoryCatalogCache repositoryCatalog,
      NexusComponentSearchBackend backend,
      NexusAssetAuthorizer authorizer,
      NexusAssetIdCodec idCodec,
      NexusAssetManagementService assetService) {
    this.repositoryCatalog = repositoryCatalog;
    this.backend = backend;
    this.authorizer = authorizer;
    this.idCodec = idCodec;
    this.assetService = assetService;
  }

  /**
   * Runs without a surrounding transaction: {@code requireSearch} may authenticate a Basic caller,
   * and that login can write the user row, which a read-only transaction rejects. Each query is a
   * keyset page on its own, so the pages need no shared snapshot.
   */
  public ComponentPage search(SearchCriteria criteria, String continuationToken, HttpServletRequest request) {
    authorizer.requireSearch(request);
    ParsedCriteria parsed = criteria.parse();
    DecodedComponentContinuation start = continuationToken == null || continuationToken.isBlank()
        ? null : idCodec.decodeComponentContinuation(continuationToken);
    if (parsed.filter() == null) {
      return new ComponentPage(List.of(), null);
    }
    List<RepositoryRecord> candidates = candidateRepositories(parsed);
    if (candidates.isEmpty()) {
      return new ComponentPage(List.of(), null);
    }
    Map<Long, RepositoryAccessMode> modes = authorizer.repositoryBrowseModes(request, candidates);
    List<RepositoryRecord> repositories = candidates.stream()
        .filter(repository -> modes.getOrDefault(repository.id(), RepositoryAccessMode.DENIED)
            != RepositoryAccessMode.DENIED)
        .toList();
    Cursor cursor = start == null ? null : new Cursor(start.repositoryId(), start.lastComponentId());
    return searchPage(parsed.filter(), repositories, modes, cursor, request);
  }

  private ComponentPage searchPage(
      ComponentSearchFilter filter,
      List<RepositoryRecord> repositories,
      Map<Long, RepositoryAccessMode> modes,
      Cursor start,
      HttpServletRequest request) {
    List<ComponentView> items = new ArrayList<>(PAGE_SIZE);
    int scanned = 0;
    Cursor cursor = start;
    while (true) {
      if (scanned >= MAX_SCANNED_COMPONENTS) {
        return page(items, token(cursor));
      }
      CandidatePage batch = backend.fetch(repositories, filter, cursor, FETCH_SIZE);
      scanned += batch.items().size();
      for (int position = 0; position < batch.items().size(); position++) {
        Candidate candidate = batch.items().get(position);
        cursor = new Cursor(candidate.repository().id(), candidate.component().id());
        List<SearchAssetView> assets = visibleAssets(candidate, modes, request);
        if (assets.isEmpty()) {
          continue;
        }
        items.add(toView(candidate, assets));
        if (items.size() == PAGE_SIZE) {
          boolean more = position + 1 < batch.items().size() || batch.next() != null;
          return page(items, more ? token(cursor) : null);
        }
      }
      if (batch.next() == null) {
        return page(items, null);
      }
      cursor = batch.next();
    }
  }

  private String token(Cursor cursor) {
    return cursor == null ? null : idCodec.encodeComponentContinuation(cursor.repositoryId(), cursor.componentId());
  }

  /**
   * The assets of one candidate the caller may browse, in ascending id order. A component without
   * a visible asset is not listed, like in Nexus search.
   */
  private List<SearchAssetView> visibleAssets(
      Candidate candidate, Map<Long, RepositoryAccessMode> modes, HttpServletRequest request) {
    RepositoryRecord repository = candidate.repository();
    ComponentRecord component = candidate.component();
    if (BrowseAssetVisibility.hidden(repository.format(), component.name())) {
      return List.of();
    }
    boolean fullAccess = modes.get(repository.id()) == RepositoryAccessMode.FULL;
    List<SearchAssetView> visible = new ArrayList<>();
    for (AssetWithBlob stored : candidate.assets()) {
      String path = stored.asset().path();
      if (BrowseAssetVisibility.hidden(repository.format(), path)) {
        continue;
      }
      if (fullAccess || authorizer.repositoryActionAllowed(request, repository, path, PermissionAction.BROWSE)) {
        visible.add(assetService.toSearchAsset(repository, stored, component, request));
      }
    }
    return visible;
  }

  private List<RepositoryRecord> candidateRepositories(ParsedCriteria criteria) {
    RepositoryFormat format = null;
    if (criteria.format() != null) {
      format = Arrays.stream(RepositoryFormat.values())
          .filter(candidate -> candidate.id().equals(criteria.format()))
          .findFirst()
          .orElse(null);
      if (format == null) {
        return List.of();
      }
    }
    RepositoryCatalog catalog = repositoryCatalog.snapshot();
    List<RepositoryRecord> scope = catalog.records();
    if (criteria.repository() != null) {
      RepositoryRecord named = catalog.records().stream()
          .filter(record -> criteria.repository().equals(record.name()))
          .findFirst()
          .orElse(null);
      if (named == null) {
        return List.of();
      }
      // Nexus searches the leaf members of a group; their components keep the member name.
      scope = named.type() == RepositoryType.GROUP ? leafMembers(named, catalog) : List.of(named);
    }
    RepositoryFormat requestedFormat = format;
    return scope.stream()
        .filter(record -> record.id() != null && record.name() != null && record.format() != null)
        .filter(record -> record.type() != RepositoryType.GROUP && record.online())
        .filter(record -> requestedFormat == null || record.format() == requestedFormat)
        .sorted(Comparator.comparingLong(RepositoryRecord::id))
        .toList();
  }

  private static List<RepositoryRecord> leafMembers(RepositoryRecord group, RepositoryCatalog catalog) {
    Map<String, RepositoryRecord> byName = new LinkedHashMap<>();
    catalog.records().forEach(record -> byName.put(record.name(), record));
    Set<RepositoryRecord> members = new LinkedHashSet<>();
    collectLeafMembers(group, group.format(), catalog, byName, new HashSet<>(), members);
    return List.copyOf(members);
  }

  private static void collectLeafMembers(
      RepositoryRecord group,
      RepositoryFormat format,
      RepositoryCatalog catalog,
      Map<String, RepositoryRecord> byName,
      Set<Long> visitedGroups,
      Set<RepositoryRecord> members) {
    if (group.id() == null || !visitedGroups.add(group.id())) {
      return;
    }
    for (String memberName : catalog.membersOf(group.id())) {
      RepositoryRecord member = byName.get(memberName);
      if (member == null || member.format() != format) {
        continue;
      }
      if (member.type() == RepositoryType.GROUP) {
        collectLeafMembers(member, format, catalog, byName, visitedGroups, members);
      } else {
        members.add(member);
      }
    }
  }

  private ComponentView toView(Candidate candidate, List<SearchAssetView> assets) {
    RepositoryRecord repository = candidate.repository();
    ComponentRecord component = candidate.component();
    return new ComponentView(
        idCodec.encodeComponentId(repository.name(), component.id()),
        repository.name(),
        repository.format().id(),
        component.namespace(),
        component.name(),
        component.version(),
        List.copyOf(assets));
  }

  private static ComponentPage page(List<ComponentView> items, String continuationToken) {
    return new ComponentPage(List.copyOf(items), continuationToken);
  }

  /**
   * Raw request values. Blank values mean "no criterion", as in Nexus. {@code group}, {@code name}
   * and {@code version} match case-sensitively, and a single trailing {@code *} makes them a prefix.
   * {@code q} is a {@code group:name[:version]} coordinate or a keyword whose words must each
   * start a word of the component (see {@link KeywordCriterion}).
   */
  public record SearchCriteria(
      String repository, String format, String group, String name, String version, String q) {

    // KeywordElasticSearchContribution's dependency pattern (Nexus 3.70).
    private static final Pattern COORDINATE = Pattern.compile(
        "^(?<group>[^\\s:]+):(?<name>[^\\s:]+)(:(?<version>[^\\s:]+))?(:(?<extension>[^\\s:]+))?"
            + "(:(?<classifier>[^\\s:]+))?$");

    ParsedCriteria parse() {
      TextCriterion group = text("group", this.group);
      TextCriterion name = text("name", this.name);
      TextCriterion version = text("version", this.version);
      KeywordCriterion keyword = null;
      String query = blankToNull(q) == null ? null : q.trim();
      if (query != null) {
        Matcher coordinate = COORDINATE.matcher(query);
        if (coordinate.matches()) {
          if (coordinate.group("extension") != null || coordinate.group("classifier") != null) {
            throw new InvalidSearchRequestException(
                "q with an extension or classifier coordinate is not supported");
          }
          group = narrow(group, coordinate.group("group"));
          name = narrow(name, coordinate.group("name"));
          version = narrow(version, coordinate.group("version"));
          if (group == null || name == null
              || (coordinate.group("version") != null && version == null)) {
            return new ParsedCriteria(blankToNull(repository), blankToNull(format), null);
          }
        } else if (query.chars().anyMatch(Character::isWhitespace)) {
          // Nexus joins several terms with OR; matching them all would hide components.
          throw new InvalidSearchRequestException("q with several terms is not supported");
        } else if (query.indexOf('?') >= 0) {
          throw new InvalidSearchRequestException("The ? wildcard is not supported in q");
        } else if (!query.chars().allMatch(character -> character == '*')) {
          // Every word already matches as a prefix, so * only separates words.
          keyword = new KeywordCriterion(query);
          if (keyword.words().isEmpty()) {
            return new ParsedCriteria(blankToNull(repository), blankToNull(format), null);
          }
        }
      }
      return new ParsedCriteria(blankToNull(repository), blankToNull(format),
          new ComponentSearchFilter(group, name, version, keyword));
    }

    /** A coordinate taken literally from {@code q}, combined with the explicit parameter; null if they conflict. */
    private static TextCriterion narrow(TextCriterion explicit, String coordinate) {
      if (coordinate == null) {
        return explicit;
      }
      return explicit == null || explicit.matches(coordinate) ? TextCriterion.exact(coordinate) : null;
    }

    private static TextCriterion text(String parameter, String value) {
      String present = blankToNull(value);
      if (present == null || present.equals("*")) {
        return null;
      }
      int wildcard = present.indexOf('*');
      if (present.indexOf('?') >= 0 || (wildcard >= 0 && wildcard != present.length() - 1)) {
        throw new InvalidSearchRequestException(
            "Only a single trailing * wildcard is supported in " + parameter);
      }
      return wildcard < 0
          ? new TextCriterion(present, false)
          : new TextCriterion(present.substring(0, wildcard), true);
    }

    private static String blankToNull(String value) {
      return value == null || value.isBlank() ? null : value;
    }
  }

  /** Validated criteria; a null {@code filter} means the criteria cannot match anything. */
  record ParsedCriteria(String repository, String format, ComponentSearchFilter filter) {}

  @JsonInclude(JsonInclude.Include.ALWAYS)
  public record ComponentView(
      String id,
      String repository,
      String format,
      String group,
      String name,
      String version,
      List<SearchAssetView> assets) {}

  public record ComponentPage(
      List<ComponentView> items,
      @JsonInclude(JsonInclude.Include.ALWAYS) String continuationToken) {}
}
