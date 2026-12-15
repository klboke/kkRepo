package com.github.klboke.kkrepo.server.management;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.github.klboke.kkrepo.auth.PermissionAction;
import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.persistence.jdbc.api.AssetDao.AssetWithBlob;
import com.github.klboke.kkrepo.persistence.jdbc.api.ComponentSearchFilter;
import com.github.klboke.kkrepo.persistence.jdbc.api.ComponentSearchFilter.KeywordCriterion;
import com.github.klboke.kkrepo.persistence.jdbc.api.ComponentSearchFilter.TextCriterion;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.AssetRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.ComponentRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.RepositoryRecord;
import com.github.klboke.kkrepo.server.catalog.BrowseAssetVisibility;
import com.github.klboke.kkrepo.server.management.NexusAssetIdCodec.DecodedAssetSearchContinuation;
import com.github.klboke.kkrepo.server.management.NexusAssetIdCodec.DecodedComponentContinuation;
import com.github.klboke.kkrepo.server.management.NexusAssetManagementService.AssetPage;
import com.github.klboke.kkrepo.server.management.NexusAssetManagementService.InvalidSearchRequestException;
import com.github.klboke.kkrepo.server.management.NexusAssetManagementService.SearchAssetView;
import com.github.klboke.kkrepo.server.management.NexusComponentSearchBackend.Candidate;
import com.github.klboke.kkrepo.server.management.NexusComponentSearchBackend.CandidatePage;
import com.github.klboke.kkrepo.server.management.NexusComponentSearchBackend.Cursor;
import com.github.klboke.kkrepo.server.catalog.RepositoryCatalogCache;
import com.github.klboke.kkrepo.server.catalog.RepositoryCatalogCache.RepositoryCatalog;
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
 * Nexus-compatible component search ({@code GET /service/rest/v1/search}) and its asset variant
 * ({@code GET /service/rest/v1/search/assets} with component criteria).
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
  /** Bounds the rows one request reads when permissions hide most components of a repository. */
  static final int MAX_SCANNED_COMPONENTS = 50 * PAGE_SIZE;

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
    Scope scope = scope(parsed, request);
    if (scope == null) {
      return new ComponentPage(List.of(), null);
    }
    Cursor cursor = start == null ? null : new Cursor(start.repositoryId(), start.lastComponentId());
    return searchPage(scope.filter(), scope.repositories(), scope.modes(), cursor, request);
  }

  /**
   * Nexus-compatible filtered asset search ({@code GET /service/rest/v1/search/assets} with
   * component criteria): the visible assets of the matching components, in component order and
   * then ascending asset id. The token carries the component and the last asset returned in it.
   */
  public AssetPage searchAssets(SearchCriteria criteria, String continuationToken, HttpServletRequest request) {
    if (criteria.listsOneRepository() && !isGroup(criteria.repository())) {
      // Unchanged repository listing, in asset id order with its own token format.
      return assetService.search(criteria.repository(), criteria.name(), continuationToken, request);
    }
    authorizer.requireSearch(request);
    ParsedCriteria parsed = criteria.parse();
    DecodedAssetSearchContinuation start = continuationToken == null || continuationToken.isBlank()
        ? null : idCodec.decodeAssetSearchContinuation(continuationToken);
    Scope scope = scope(parsed, request);
    if (scope == null) {
      return new AssetPage(List.of(), null);
    }
    List<FoundAsset> found = new ArrayList<>(PAGE_SIZE);
    Cursor cursor = start == null ? null : new Cursor(start.repositoryId(), start.componentId() - 1);
    int scanned = 0;
    while (true) {
      if (scanned >= MAX_SCANNED_COMPONENTS) {
        return assetPage(found, request, idCodec.encodeAssetSearchContinuation(
            cursor.repositoryId(), cursor.componentId() + 1, 0));
      }
      CandidatePage batch = backend.fetch(scope.repositories(), scope.filter(), cursor, PAGE_SIZE);
      scanned += batch.items().size();
      for (int position = 0; position < batch.items().size(); position++) {
        Candidate candidate = batch.items().get(position);
        RepositoryRecord repository = candidate.repository();
        ComponentRecord component = candidate.component();
        cursor = new Cursor(repository.id(), component.id());
        long afterAssetId = start != null && start.repositoryId() == repository.id()
            && start.componentId() == component.id() ? start.lastAssetId() : 0;
        List<AssetRecord> visible = visibleAssets(candidate, scope.modes(), request).stream()
            .filter(asset -> asset.id() > afterAssetId)
            .toList();
        for (int index = 0; index < visible.size(); index++) {
          found.add(new FoundAsset(repository, component, visible.get(index)));
          if (found.size() == PAGE_SIZE) {
            boolean more = index + 1 < visible.size()
                || position + 1 < batch.items().size()
                || batch.next() != null;
            return assetPage(found, request, more
                ? idCodec.encodeAssetSearchContinuation(
                    repository.id(), component.id(), visible.get(index).id())
                : null);
          }
        }
      }
      if (batch.next() == null) {
        return assetPage(found, request, null);
      }
      cursor = batch.next();
    }
  }

  /** Shapes one page; blob metadata is read for the returned assets only. */
  private AssetPage assetPage(List<FoundAsset> found, HttpServletRequest request, String continuationToken) {
    List<AssetWithBlob> stored = backend.withBlobs(found.stream().map(FoundAsset::asset).toList());
    List<SearchAssetView> items = new ArrayList<>(found.size());
    for (int index = 0; index < found.size(); index++) {
      FoundAsset at = found.get(index);
      items.add(assetService.toSearchAsset(at.repository(), stored.get(index), at.component(), request));
    }
    return new AssetPage(List.copyOf(items), continuationToken);
  }

  private boolean isGroup(String repositoryName) {
    return repositoryCatalog.snapshot().records().stream()
        .anyMatch(record -> repositoryName.equals(record.name()) && record.type() == RepositoryType.GROUP);
  }

  /** The authorized leaf repositories to search, or null when the criteria cannot match anything. */
  private Scope scope(ParsedCriteria parsed, HttpServletRequest request) {
    if (parsed.filter() == null) {
      return null;
    }
    List<RepositoryRecord> candidates = candidateRepositories(parsed);
    if (candidates.isEmpty()) {
      return null;
    }
    Map<Long, RepositoryAccessMode> modes = authorizer.repositoryBrowseModes(request, candidates);
    List<RepositoryRecord> repositories = candidates.stream()
        .filter(repository -> modes.getOrDefault(repository.id(), RepositoryAccessMode.DENIED)
            != RepositoryAccessMode.DENIED)
        .toList();
    return new Scope(parsed.filter(), repositories, modes);
  }

  private ComponentPage searchPage(
      ComponentSearchFilter filter,
      List<RepositoryRecord> repositories,
      Map<Long, RepositoryAccessMode> modes,
      Cursor start,
      HttpServletRequest request) {
    List<Candidate> found = new ArrayList<>(PAGE_SIZE);
    int scanned = 0;
    Cursor cursor = start;
    while (true) {
      if (scanned >= MAX_SCANNED_COMPONENTS) {
        return page(found, request, token(cursor));
      }
      CandidatePage batch = backend.fetch(repositories, filter, cursor, PAGE_SIZE);
      scanned += batch.items().size();
      for (int position = 0; position < batch.items().size(); position++) {
        Candidate candidate = batch.items().get(position);
        cursor = new Cursor(candidate.repository().id(), candidate.component().id());
        List<AssetRecord> assets = visibleAssets(candidate, modes, request);
        if (assets.isEmpty()) {
          continue;
        }
        found.add(new Candidate(candidate.repository(), candidate.component(), assets));
        if (found.size() == PAGE_SIZE) {
          boolean more = position + 1 < batch.items().size() || batch.next() != null;
          return page(found, request, more ? token(cursor) : null);
        }
      }
      if (batch.next() == null) {
        return page(found, request, null);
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
  private List<AssetRecord> visibleAssets(
      Candidate candidate, Map<Long, RepositoryAccessMode> modes, HttpServletRequest request) {
    RepositoryRecord repository = candidate.repository();
    ComponentRecord component = candidate.component();
    if (BrowseAssetVisibility.hidden(repository.format(), component.name())) {
      return List.of();
    }
    boolean fullAccess = modes.get(repository.id()) == RepositoryAccessMode.FULL;
    List<AssetRecord> visible = new ArrayList<>();
    for (AssetRecord asset : candidate.assets()) {
      String path = asset.path();
      if (BrowseAssetVisibility.hidden(repository.format(), path)) {
        continue;
      }
      if (fullAccess || authorizer.repositoryActionAllowed(request, repository, path, PermissionAction.BROWSE)) {
        visible.add(asset);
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

  private ComponentView toView(Candidate candidate, List<AssetWithBlob> assets, HttpServletRequest request) {
    RepositoryRecord repository = candidate.repository();
    ComponentRecord component = candidate.component();
    return new ComponentView(
        idCodec.encodeComponentId(repository.name(), component.id()),
        repository.name(),
        repository.format().id(),
        component.namespace(),
        component.name(),
        component.version(),
        assets.stream().map(stored -> assetService.toSearchAsset(repository, stored, component, request)).toList());
  }

  /** Shapes one page; blob metadata is read for the returned assets only. */
  private ComponentPage page(List<Candidate> found, HttpServletRequest request, String continuationToken) {
    List<AssetWithBlob> stored =
        backend.withBlobs(found.stream().flatMap(candidate -> candidate.assets().stream()).toList());
    List<ComponentView> items = new ArrayList<>(found.size());
    int offset = 0;
    for (Candidate candidate : found) {
      int end = offset + candidate.assets().size();
      items.add(toView(candidate, stored.subList(offset, end), request));
      offset = end;
    }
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

    /**
     * True for the original {@code /v1/search/assets} request: one repository, optionally an exact
     * component name, and nothing else.
     */
    boolean listsOneRepository() {
      return blankToNull(repository) != null && blankToNull(format) == null && blankToNull(group) == null
          && blankToNull(version) == null && blankToNull(q) == null
          && (name == null || (name.indexOf('*') < 0 && name.indexOf('?') < 0));
    }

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

  private record FoundAsset(RepositoryRecord repository, ComponentRecord component, AssetRecord asset) {}

  private record Scope(
      ComponentSearchFilter filter, List<RepositoryRecord> repositories, Map<Long, RepositoryAccessMode> modes) {}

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
