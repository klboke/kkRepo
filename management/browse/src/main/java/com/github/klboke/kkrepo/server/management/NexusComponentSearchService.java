package com.github.klboke.kkrepo.server.management;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.github.klboke.kkrepo.auth.PermissionAction;
import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.persistence.jdbc.api.AssetDao.AssetWithBlob;
import com.github.klboke.kkrepo.persistence.jdbc.api.ComponentSearchFilter;
import com.github.klboke.kkrepo.persistence.jdbc.api.ComponentSearchFilter.KeywordCriterion;
import com.github.klboke.kkrepo.persistence.jdbc.api.ComponentSearchFilter.TextCriterion;
import com.github.klboke.kkrepo.persistence.jdbc.api.RepositoryDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.AssetRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.ComponentRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.RepositoryRecord;
import com.github.klboke.kkrepo.server.management.NexusAssetIdCodec.DecodedAssetSearchContinuation;
import com.github.klboke.kkrepo.server.management.NexusAssetIdCodec.DecodedComponentContinuation;
import com.github.klboke.kkrepo.server.management.NexusAssetManagementService.AssetPage;
import com.github.klboke.kkrepo.server.management.NexusAssetManagementService.InvalidSearchRequestException;
import com.github.klboke.kkrepo.server.management.NexusAssetManagementService.SearchAssetView;
import com.github.klboke.kkrepo.server.management.NexusComponentSearchBackend.Candidate;
import com.github.klboke.kkrepo.server.management.NexusComponentSearchBackend.CandidatePage;
import com.github.klboke.kkrepo.server.management.NexusComponentSearchBackend.ComponentAsset;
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
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Autowired;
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
  /** The same bound for one filtered asset search, counted in components and assets. */
  static final int MAX_SCANNED_ASSET_ROWS = 100 * PAGE_SIZE;
  /**
   * Bounds the search documents one request reads, over all its repositories, for a keyword that no
   * index narrows (short words and stopwords on MySQL).
   */
  static final int MAX_EXAMINED_DOCUMENTS = 50_000;

  private RepositoryDao repositories;

  @Autowired
  void setRepositories(RepositoryDao repositories) {
    this.repositories = repositories;
  }

  private final RepositoryCatalogCache repositoryCatalog;
  private final NexusComponentSearchBackend backend;
  private final NexusAssetAuthorizer authorizer;
  private final NexusAssetIdCodec idCodec;
  private final NexusAssetManagementService assetService;
  private final NexusSearchPublications publications;

  public NexusComponentSearchService(
      RepositoryCatalogCache repositoryCatalog,
      NexusComponentSearchBackend backend,
      NexusAssetAuthorizer authorizer,
      NexusAssetIdCodec idCodec,
      NexusAssetManagementService assetService,
      NexusSearchPublications publications) {
    this.repositoryCatalog = repositoryCatalog;
    this.backend = backend;
    this.authorizer = authorizer;
    this.idCodec = idCodec;
    this.assetService = assetService;
    this.publications = publications;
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
    List<ComponentAsset> found = new ArrayList<>(PAGE_SIZE);
    Cursor cursor = start == null ? null : new Cursor(start.repositoryId(), start.componentId() - 1);
    int scanned = 0;
    int examined = 0;
    while (true) {
      CandidatePage batch = backend.fetch(
          scope.repositories(), scope.filter(), cursor, PAGE_SIZE, MAX_EXAMINED_DOCUMENTS - examined);
      scanned += batch.items().size();
      examined += batch.examined();
      var published = publications.load(batch.items());
      List<Candidate> pending = batch.items();
      long afterAssetId = start != null && !pending.isEmpty() && isAt(pending.getFirst(), start)
          ? start.lastAssetId() : 0;
      while (!pending.isEmpty()) {
        List<ComponentAsset> stored = backend.assets(pending, afterAssetId, PAGE_SIZE + 1);
        scanned += stored.size();
        for (ComponentAsset candidate : stored) {
          AssetRecord visible = visible(published, candidate.owner(), candidate.asset(), scope.modes(), request);
          if (visible == null) {
            continue;
          }
          if (found.size() == PAGE_SIZE) {
            return assetPage(found, request, assetToken(found.getLast()));
          }
          found.add(new ComponentAsset(candidate.owner(), visible));
        }
        if (stored.size() <= PAGE_SIZE) {
          break;
        }
        ComponentAsset last = stored.getLast();
        if (scanned >= MAX_SCANNED_ASSET_ROWS) {
          return assetPage(found, request, assetToken(last));
        }
        pending = pending.subList(pending.indexOf(last.owner()), pending.size());
        afterAssetId = last.asset().id();
      }
      if (batch.next() == null) {
        return assetPage(found, request, null);
      }
      cursor = batch.next();
      if (scanned >= MAX_SCANNED_ASSET_ROWS || examined >= MAX_EXAMINED_DOCUMENTS) {
        return assetPage(found, request, idCodec.encodeAssetSearchContinuation(
            cursor.repositoryId(), cursor.componentId() + 1, 0));
      }
    }
  }

  private static boolean isAt(Candidate candidate, DecodedAssetSearchContinuation start) {
    return candidate.repository().id() == start.repositoryId() && candidate.component().id() == start.componentId();
  }

  private String assetToken(ComponentAsset last) {
    return idCodec.encodeAssetSearchContinuation(
        last.owner().repository().id(), last.owner().component().id(), last.asset().id());
  }

  /** Shapes one page; blob metadata is read for the returned assets only. */
  private AssetPage assetPage(
      List<ComponentAsset> found, HttpServletRequest request, String continuationToken) {
    List<AssetWithBlob> stored = backend.withBlobs(found.stream().map(ComponentAsset::asset).toList());
    List<SearchAssetView> items = new ArrayList<>(found.size());
    for (int index = 0; index < found.size(); index++) {
      Candidate owner = found.get(index).owner();
      items.add(assetService.toSearchAsset(owner.repository(), stored.get(index), owner.component(), request));
    }
    return new AssetPage(List.copyOf(items), continuationToken);
  }

  private boolean isGroup(String repositoryName) {
    RepositoryRecord named = named(repositoryName, repositoryCatalog.snapshot());
    return named != null && named.type() == RepositoryType.GROUP;
  }

  /** Scripts may still search by a former repository name. */
  private RepositoryRecord named(String name, RepositoryCatalog catalog) {
    return catalog.records().stream().filter(record -> name.equals(record.name())).findFirst()
        .or(() -> repositories == null ? Optional.empty() : repositories.findByAlias(name)
            .flatMap(renamed -> catalog.records().stream()
                .filter(record -> renamed.id().equals(record.id())).findFirst()))
        .orElse(null);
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
    List<FoundComponent> found = new ArrayList<>(PAGE_SIZE);
    int scanned = 0;
    int examined = 0;
    Cursor cursor = start;
    while (true) {
      if (scanned >= MAX_SCANNED_COMPONENTS || examined >= MAX_EXAMINED_DOCUMENTS) {
        return page(found, request, token(cursor));
      }
      CandidatePage batch = backend.fetch(
          repositories, filter, cursor, PAGE_SIZE, MAX_EXAMINED_DOCUMENTS - examined);
      scanned += batch.items().size();
      examined += batch.examined();
      var published = publications.load(batch.items());
      Map<Long, List<AssetRecord>> stored = backend.assetsByComponent(batch.items());
      for (int position = 0; position < batch.items().size(); position++) {
        Candidate candidate = batch.items().get(position);
        cursor = new Cursor(candidate.repository().id(), candidate.component().id());
        // A component without a visible asset is not listed, like in Nexus search.
        List<AssetRecord> assets = stored.getOrDefault(candidate.component().id(), List.of()).stream()
            .map(asset -> visible(published, candidate, asset, modes, request))
            .filter(Objects::nonNull)
            .toList();
        if (assets.isEmpty()) {
          continue;
        }
        found.add(new FoundComponent(candidate, assets));
        if (found.size() == PAGE_SIZE) {
          // The batch may have been read beyond its last component.
          Cursor next = position + 1 < batch.items().size() ? cursor : batch.next();
          return page(found, request, token(next));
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

  private AssetRecord visible(
      NexusSearchPublications.Page published, Candidate owner, AssetRecord asset,
      Map<Long, RepositoryAccessMode> modes, HttpServletRequest request) {
    RepositoryRecord repository = owner.repository();
    return published.visible(owner, asset, path -> modes.get(repository.id()) == RepositoryAccessMode.FULL
        || authorizer.repositoryActionAllowed(request, repository, path, PermissionAction.BROWSE));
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
      RepositoryRecord named = named(criteria.repository(), catalog);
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
  private ComponentPage page(
      List<FoundComponent> found, HttpServletRequest request, String continuationToken) {
    List<AssetWithBlob> stored =
        backend.withBlobs(found.stream().flatMap(component -> component.assets().stream()).toList());
    List<ComponentView> items = new ArrayList<>(found.size());
    int offset = 0;
    for (FoundComponent component : found) {
      int end = offset + component.assets().size();
      items.add(toView(component.candidate(), stored.subList(offset, end), request));
      offset = end;
    }
    return new ComponentPage(List.copyOf(items), continuationToken);
  }

  /**
   * Raw request values. Blank values mean "no criterion", as in Nexus. {@code group}, {@code name}
   * and {@code version} match case-sensitively, and a single trailing {@code *} makes them a prefix.
   * {@code q} is a {@code group:name[:version]} coordinate or a keyword whose words must each be a
   * word of the component, the last one a prefix with a trailing {@code *} (see
   * {@link KeywordCriterion}).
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
          int wildcard = query.indexOf('*');
          if (wildcard >= 0 && wildcard != query.length() - 1) {
            throw new InvalidSearchRequestException("Only a single trailing * wildcard is supported in q");
          }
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

  private record FoundComponent(Candidate candidate, List<AssetRecord> assets) {}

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
