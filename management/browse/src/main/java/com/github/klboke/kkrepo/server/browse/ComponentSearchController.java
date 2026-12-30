package com.github.klboke.kkrepo.server.browse;

import com.github.klboke.kkrepo.persistence.jdbc.api.AssetPathFilter;
import com.github.klboke.kkrepo.auth.AccessDecision;
import com.github.klboke.kkrepo.auth.PermissionAction;
import com.github.klboke.kkrepo.auth.RepositoryPermission;
import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.persistence.jdbc.api.AssetDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.ComponentDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.DockerRegistryDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.ComponentDao.ComponentSearchCursor;
import com.github.klboke.kkrepo.persistence.jdbc.api.ComponentDao.ComponentSearchRow;
import com.github.klboke.kkrepo.persistence.jdbc.api.ComponentSearchFilter;
import com.github.klboke.kkrepo.persistence.jdbc.api.ComponentSearchFilter.KeywordCriterion;
import com.github.klboke.kkrepo.persistence.jdbc.api.ComponentSearchFilter.TextCriterion;
import com.github.klboke.kkrepo.persistence.jdbc.api.AnsibleGalaxyRegistryDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.AptRegistryDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.AlpineRegistryDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.CondaRegistryDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.SwiftRegistryDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.RRegistryDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.AssetRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.RepositoryRecord;
import com.github.klboke.kkrepo.protocol.conda.CondaPath;
import com.github.klboke.kkrepo.protocol.ohpm.OhpmPackageId;
import com.github.klboke.kkrepo.server.catalog.BrowseAssetVisibility;
import com.github.klboke.kkrepo.server.conda.CondaBrowsePaths;
import com.github.klboke.kkrepo.server.catalog.RepositoryCatalogCache;
import com.github.klboke.kkrepo.server.security.AuthenticatedSubject;
import com.github.klboke.kkrepo.server.security.SecurityAuthenticationService;
import com.github.klboke.kkrepo.server.security.SecurityManagementService;
import com.github.klboke.kkrepo.server.security.SecurityManagementService.RepositoryAccessMode;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Instant;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;
import org.springframework.aot.hint.annotation.RegisterReflectionForBinding;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RegisterReflectionForBinding({
    ComponentSearchController.ComponentSearchResponse.class,
    ComponentSearchController.ComponentSearchItem.class
})
@RestController
@RequestMapping("/internal/search/components")
public class ComponentSearchController {
  private static final int DEFAULT_LIMIT = 300;
  private static final int SELECTOR_PAGE_SIZE = 200;
  private static final int MAX_SELECTOR_CANDIDATES = 1_000;
  private static final Comparator<ComponentSearchCursor> NEWEST_FIRST = Comparator
      .comparing(ComponentSearchCursor::lastUpdatedAt, Comparator.nullsLast(Comparator.<Instant>reverseOrder()))
      .thenComparing(ComponentSearchCursor::id, Comparator.reverseOrder());

  private final ComponentDao componentDao;
  private final AssetDao assetDao;
  private final SecurityAuthenticationService authenticationService;
  private final SecurityManagementService securityService;
  private final SwiftRegistryDao swiftRegistry;
  private final RepositoryCatalogCache repositoryCatalogCache;
  private AnsibleGalaxyRegistryDao ansibleRegistry;
  private AptRegistryDao aptRegistry;
  private AlpineRegistryDao alpineRegistry;
  private RRegistryDao rRegistry;
  private CondaRegistryDao condaRegistry;
  private DockerRegistryDao dockerRegistry;

  @Autowired
  void setDockerRegistry(DockerRegistryDao dockerRegistry) {
    this.dockerRegistry = dockerRegistry;
  }

  @Autowired
  public ComponentSearchController(
      ComponentDao componentDao,
      AssetDao assetDao,
      SecurityAuthenticationService authenticationService,
      SecurityManagementService securityService,
      SwiftRegistryDao swiftRegistry,
      RepositoryCatalogCache repositoryCatalogCache) {
    this.componentDao = componentDao;
    this.assetDao = assetDao;
    this.authenticationService = authenticationService;
    this.securityService = securityService;
    this.swiftRegistry = swiftRegistry;
    this.repositoryCatalogCache = repositoryCatalogCache;
  }

  @Autowired(required = false)
  void setAnsibleGalaxyRegistry(AnsibleGalaxyRegistryDao ansibleRegistry) {
    this.ansibleRegistry = ansibleRegistry;
  }

  @Autowired(required = false)
  void setAptRegistry(AptRegistryDao aptRegistry) {
    this.aptRegistry = aptRegistry;
  }

  @Autowired(required = false)
  void setAlpineRegistry(AlpineRegistryDao alpineRegistry) {
    this.alpineRegistry = alpineRegistry;
  }

  @Autowired(required = false)
  void setRRegistry(RRegistryDao rRegistry) {
    this.rRegistry = rRegistry;
  }

  @Autowired(required = false)
  void setCondaRegistry(CondaRegistryDao condaRegistry) {
    this.condaRegistry = condaRegistry;
  }

  @GetMapping
  public ComponentSearchResponse search(
      @RequestParam(value = "q", required = false) String keyword,
      @RequestParam(value = "format", required = false) String format,
      @RequestParam(value = "limit", required = false) Integer limit,
      @RequestParam(value = "distribution", required = false) String distribution,
      @RequestParam(value = "component", required = false) String component,
      @RequestParam(value = "architecture", required = false) String architecture,
      @RequestParam(value = "sourcePackage", required = false) String sourcePackage,
      @RequestParam(value = "checksum", required = false) String checksum,
      @RequestParam(value = "repository", required = false) String repository,
      @RequestParam(value = "group", required = false) String group,
      @RequestParam(value = "name", required = false) String name,
      @RequestParam(value = "version", required = false) String version,
      @RequestParam(value = "continuationToken", required = false) String continuationToken,
      HttpServletRequest request) {
    return searchInternal(
        keyword,
        format,
        limit,
        new AptSearchFilters(
            distribution, component, architecture, sourcePackage, checksum),
        new Coordinates(repository, group, name, version),
        continuationToken,
        request);
  }

  ComponentSearchResponse search(
      String keyword,
      String format,
      Integer limit,
      HttpServletRequest request) {
    return searchInternal(keyword, format, limit, AptSearchFilters.EMPTY, Coordinates.NONE, null, request);
  }

  private ComponentSearchResponse searchInternal(
      String keyword,
      String format,
      Integer limit,
      AptSearchFilters aptFilters,
      Coordinates coordinates,
      String continuationToken,
      HttpServletRequest request) {
    AuthenticatedSubject subject = currentOrAnonymous(request).orElseThrow(() ->
        new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Authentication required"));
    requireSearch(subject);
    int effectiveLimit = limit == null
        ? DEFAULT_LIMIT : Math.max(1, Math.min(limit, DEFAULT_LIMIT));
    RepositoryFormat repositoryFormat = parseFormat(format);
    AptSearchFilters normalizedFilters = aptFilters.normalized();
    if (normalizedFilters.present() && repositoryFormat != RepositoryFormat.APT) {
      throw new ResponseStatusException(
          HttpStatus.BAD_REQUEST, "APT coordinate filters require format=apt");
    }
    ComponentSearchCursor dockerCursor = decodeDockerCursor(request.getParameter("dockerCursor"));
    if (dockerCursor != null) {
      if (repositoryFormat != null && repositoryFormat != RepositoryFormat.DOCKER) {
        throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Docker cursor requires Docker search");
      }
      repositoryFormat = RepositoryFormat.DOCKER;
    }
    ComponentSearchCursor start = decodeCursor(continuationToken, "Invalid search continuation token");
    if (!coordinates.present()) {
      if (start != null) {
        throw new ResponseStatusException(
            HttpStatus.BAD_REQUEST, "A continuation token requires a repository, group, name or version");
      }
      return searchAuthorized(
          subject, Keyword.parse(keyword), repositoryFormat, effectiveLimit, normalizedFilters, dockerCursor);
    }
    if (repositoryFormat == RepositoryFormat.DOCKER) {
      throw new ResponseStatusException(
          HttpStatus.BAD_REQUEST, "Docker images can only be searched by keyword");
    }
    return searchByCoordinates(
        subject, Keyword.parse(keyword), repositoryFormat, coordinates, effectiveLimit, normalizedFilters, start);
  }

  /**
   * The newest components accepted by the keyword, as in a search without coordinates, and by every
   * coordinate. Each page continues after the last position both access paths have read.
   */
  private ComponentSearchResponse searchByCoordinates(
      AuthenticatedSubject subject,
      Keyword keyword,
      RepositoryFormat repositoryFormat,
      Coordinates coordinates,
      int requestedLimit,
      AptSearchFilters aptFilters,
      ComponentSearchCursor start) {
    if (repositoryFormat == RepositoryFormat.WINGET && coordinates.name() != null) {
      coordinates = new Coordinates(coordinates.repository(), coordinates.group(),
          coordinates.name().toLowerCase(Locale.ROOT), coordinates.version());
    }
    ComponentSearchFilter filter = coordinates.filter(keyword.wholeWords());
    RepositoryCatalogCache.RepositoryCatalog catalog = repositoryCatalogCache.snapshot();
    List<RepositoryRecord> repositories = coordinates.repositories(catalog).stream()
        .filter(record -> record.id() != null && record.name() != null && record.format() != null)
        .filter(record -> record.format() != RepositoryFormat.DOCKER)
        .filter(record -> repositoryFormat == null || record.format() == repositoryFormat)
        .toList();
    SearchAccessScope scope = buildSearchAccessScope(
        repositories, catalog, repositoryAccessModes(subject, repositories));
    // One more row tells whether another page exists; the store returns DEFAULT_LIMIT rows at most.
    int limit = Math.min(requestedLimit, DEFAULT_LIMIT - 1);
    List<ComponentSearchRow> found = new ArrayList<>();
    ComponentSearchCursor end = null;
    if (!scope.fullRepositoryIds().isEmpty()) {
      List<ComponentSearchRow> rows = componentDao.searchPageByRepositoryIds(
          scope.fullRepositoryIds(), repositoryFormat, keyword.prefixes(), filter, start, limit + 1, Map.of());
      rows.stream()
          .filter(ComponentSearchController::searchVisible)
          .map(row -> withBrowseContext(row, scope.fullContext(row.repositoryId()), row.storagePath()))
          .forEach(found::add);
      end = rows.size() > limit ? ComponentSearchCursor.after(rows.getLast()) : null;
    }
    if (!scope.selectorRepositoryIds().isEmpty()) {
      SelectorSearchResult selected = searchSelectorRows(
          subject, scope, keyword.prefixes(), filter, repositoryFormat, start, limit + 1, false);
      found.addAll(selected.rows());
      if (selected.resumeAfter() != null
          && (end == null || NEWEST_FIRST.compare(selected.resumeAfter(), end) < 0)) {
        end = selected.resumeAfter();
      }
    }
    ComponentSearchCursor readUntil = end;
    List<ComponentSearchRow> page = found.stream()
        .filter(row -> readUntil == null
            || NEWEST_FIRST.compare(ComponentSearchCursor.after(row), readUntil) <= 0)
        .sorted(Comparator.comparing(ComponentSearchCursor::after, NEWEST_FIRST))
        .limit(limit + 1L)
        .toList();
    ComponentSearchCursor next = readUntil;
    if (page.size() > limit) {
      page = page.subList(0, limit);
      next = ComponentSearchCursor.after(page.getLast());
    }
    var detailsByRow = pageDetails(page);
    List<ComponentSearchItem> items = page.stream()
        .map(row -> toItem(row, detailsByRow))
        .filter(aptFilters::matches)
        .toList();
    return new ComponentSearchResponse(limit, items.size(), items, false, null, encodeCursor(next));
  }

  private Map<RepositoryPermission, RepositoryAccessMode> repositoryAccessModes(
      AuthenticatedSubject subject, List<RepositoryRecord> repositories) {
    return securityService.repositoryAccessModes(subject.permissionSubject(), repositories.stream()
        .map(ComponentSearchController::repositoryPermission)
        .distinct()
        .toList());
  }

  private ComponentSearchResponse searchAuthorized(
      AuthenticatedSubject subject,
      Keyword keyword,
      RepositoryFormat repositoryFormat,
      int effectiveLimit,
      AptSearchFilters filters,
      ComponentSearchCursor dockerCursor) {
    RepositoryCatalogCache.RepositoryCatalog catalog = repositoryCatalogCache.snapshot();
    List<RepositoryRecord> searchableRepositories = catalog.records().stream()
        .filter(record -> record.id() != null && record.name() != null && record.format() != null)
        .filter(record -> repositoryFormat == null || record.format() == repositoryFormat)
        .toList();
    Map<RepositoryPermission, RepositoryAccessMode> accessModes =
        repositoryAccessModes(subject, searchableRepositories);
    SearchAccessScope scope = buildSearchAccessScope(
        searchableRepositories.stream().filter(record -> record.format() != RepositoryFormat.DOCKER).toList(),
        catalog, accessModes);
    SearchAccessScope dockerScope = buildSearchAccessScope(
        searchableRepositories.stream().filter(record -> record.format() == RepositoryFormat.DOCKER).toList(),
        catalog, accessModes);
    if (scope.empty() && dockerScope.empty()) {
      return new ComponentSearchResponse(effectiveLimit, 0, List.of());
    }

    ComponentSearchFilter filter = Coordinates.NONE.filter(keyword.wholeWords());
    int candidateLimit = filters.present() ? DEFAULT_LIMIT : effectiveLimit;
    List<ComponentSearchRow> visible = new ArrayList<>();
    boolean truncated = false;
    if (!scope.fullRepositoryIds().isEmpty()) {
      componentDao.searchPageByRepositoryIds(
              scope.fullRepositoryIds(), repositoryFormat, keyword.prefixes(), filter, null, candidateLimit,
              Map.of()).stream()
          .filter(ComponentSearchController::searchVisible)
          .map(row -> withBrowseContext(
              row, scope.fullContext(row.repositoryId()), row.storagePath()))
          .filter(java.util.Objects::nonNull)
          .forEach(visible::add);
    }
    if (!scope.selectorRepositoryIds().isEmpty()) {
      SelectorSearchResult selectorResult = searchSelectorRows(
          subject, scope, keyword.prefixes(), filter, repositoryFormat, null, candidateLimit,
          filters.present());
      visible.addAll(selectorResult.rows());
      truncated = selectorResult.truncated();
    }

    DockerSearchResult dockerResults = searchDockerRows(
        subject, dockerScope, keyword.text(), candidateLimit, dockerCursor);
    visible.addAll(dockerResults.rows());
    truncated |= dockerResults.truncated();

    // Only APT filters can remove rows after enrichment. Keep their full candidate window.
    List<ComponentSearchRow> page = visible.stream()
        .sorted(Comparator.comparing(ComponentSearchCursor::after, NEWEST_FIRST))
        .limit(filters.present() ? visible.size() : effectiveLimit)
        .toList();
    var detailsByRow = pageDetails(page);
    List<ComponentSearchItem> items = page.stream()
        .map(row -> toItem(row, detailsByRow))
        .filter(filters::matches)
        .limit(effectiveLimit)
        .toList();
    return new ComponentSearchResponse(effectiveLimit, items.size(), items, truncated,
        encodeCursor(dockerResults.continuation()), null);
  }

  private DockerSearchResult searchDockerRows(
      AuthenticatedSubject subject, SearchAccessScope scope, String keyword, int limit,
      ComponentSearchCursor startCursor) {
    if (dockerRegistry == null || scope.empty()) return new DockerSearchResult(List.of(), false, null);
    Set<Long> repositoryIds = new LinkedHashSet<>(scope.fullRepositoryIds());
    repositoryIds.addAll(scope.selectorRepositoryIds());
    Map<Long, AssetPathFilter> filters = new LinkedHashMap<>();
    for (Long id : scope.fullRepositoryIds()) filters.put(id, AssetPathFilter.ALL);
    for (Long id : scope.selectorRepositoryIds()) {
      AssetPathFilter filter = AssetPathFilter.NONE;
      for (BrowseContext context : scope.selectorContexts(id)) {
        filter = AssetPathFilter.or(filter, securityService.selectorCandidateFilter(subject.permissionSubject(),
            new RepositoryPermission(context.repositoryName(), RepositoryFormat.DOCKER, "", PermissionAction.BROWSE)));
      }
      filters.merge(id, filter, AssetPathFilter::or);
    }
    List<ComponentSearchRow> visible = new ArrayList<>();
    ComponentSearchCursor cursor = startCursor;
    int scanned = 0;
    boolean reachedEnd = false;
    while (scanned < MAX_SELECTOR_CANDIDATES && visible.size() < limit) {
      int pageLimit = Math.min(SELECTOR_PAGE_SIZE, MAX_SELECTOR_CANDIDATES - scanned);
      List<ComponentSearchRow> page = dockerRegistry.searchTagsByRepositoryIds(
          List.copyOf(repositoryIds), keyword, cursor, pageLimit, filters);
      if (page.isEmpty()) { reachedEnd = true; break; }
      scanned += page.size();
      List<RepositoryPermission> permissions = new ArrayList<>();
      for (ComponentSearchRow row : page) {
        for (BrowseContext context : scope.selectorContexts(row.repositoryId())) {
          permissions.add(pathPermission(context, RepositoryFormat.DOCKER, row.name()));
        }
      }
      Map<RepositoryPermission, AccessDecision> decisions = permissions.isEmpty() ? Map.of()
          : securityService.decideAll(subject.permissionSubject(), permissions);
      for (ComponentSearchRow row : page) {
        BrowseContext context = scope.fullContext(row.repositoryId());
        if (context == null) {
          for (BrowseContext candidate : scope.selectorContexts(row.repositoryId())) {
            AccessDecision decision = decisions.get(pathPermission(candidate, RepositoryFormat.DOCKER, row.name()));
            if (decision != null && decision.allowed()) { context = candidate; break; }
          }
        }
        if (context != null) visible.add(withBrowseContext(row, context, row.storagePath()));
      }
      cursor = ComponentSearchCursor.after(page.getLast());
      if (page.size() < pageLimit) { reachedEnd = true; break; }
    }
    boolean truncated = !reachedEnd && scanned >= MAX_SELECTOR_CANDIDATES && visible.size() < limit;
    return new DockerSearchResult(List.copyOf(visible), truncated, truncated ? cursor : null);
  }

  private static String encodeCursor(ComponentSearchCursor cursor) {
    if (cursor == null) return null;
    String value = cursor.id() + "|" + (cursor.lastUpdatedAt() == null ? "" : cursor.lastUpdatedAt());
    return Base64.getUrlEncoder().withoutPadding().encodeToString(value.getBytes(StandardCharsets.UTF_8));
  }

  private static ComponentSearchCursor decodeDockerCursor(String token) {
    ComponentSearchCursor cursor = decodeCursor(token, "Invalid Docker search cursor");
    if (cursor != null && cursor.lastUpdatedAt() == null) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid Docker search cursor");
    }
    return cursor;
  }

  private static ComponentSearchCursor decodeCursor(String token, String error) {
    if (token == null || token.isBlank()) return null;
    try {
      if (token.length() > 128) throw new IllegalArgumentException();
      String[] parts = new String(Base64.getUrlDecoder().decode(token), StandardCharsets.UTF_8).split("\\|", -1);
      if (parts.length != 2) throw new IllegalArgumentException();
      long id = Long.parseLong(parts[0]);
      if (id < 0) throw new IllegalArgumentException();
      return new ComponentSearchCursor(parts[1].isEmpty() ? null : Instant.parse(parts[1]), id);
    } catch (RuntimeException invalid) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, error);
    }
  }

  private record DockerSearchResult(
      List<ComponentSearchRow> rows, boolean truncated, ComponentSearchCursor continuation) { }

  private SelectorSearchResult searchSelectorRows(
      AuthenticatedSubject subject,
      SearchAccessScope scope,
      String keyword,
      ComponentSearchFilter criteria,
      RepositoryFormat repositoryFormat,
      ComponentSearchCursor start,
      int candidateLimit,
      boolean scanForCoordinateFilters) {
    Map<Long, AssetPathFilter> candidateFilters = new LinkedHashMap<>();
    Map<String, RepositoryRecord> records = new LinkedHashMap<>();
    repositoryCatalogCache.snapshot().records().forEach(record -> records.put(record.name(), record));
    for (Long repositoryId : scope.selectorRepositoryIds()) {
      var filter = AssetPathFilter.NONE;
      for (BrowseContext context : scope.selectorContexts(repositoryId)) {
        RepositoryRecord repository = records.get(context.repositoryName());
        if (repository == null) continue;
        filter = AssetPathFilter.or(filter,
            securityService.selectorCandidateFilter(subject.permissionSubject(), repositoryPermission(repository)));
      }
      candidateFilters.put(repositoryId, filter);
    }
    List<ComponentSearchRow> visible = new ArrayList<>();
    ComponentSearchCursor cursor = start;
    int scanned = 0;
    boolean reachedEnd = false;
    while (scanned < MAX_SELECTOR_CANDIDATES
        && (scanForCoordinateFilters || visible.size() < candidateLimit)) {
      int pageLimit = Math.min(SELECTOR_PAGE_SIZE, MAX_SELECTOR_CANDIDATES - scanned);
      List<ComponentSearchRow> page = componentDao.searchPageByRepositoryIds(
          scope.selectorRepositoryIds(), repositoryFormat, keyword, criteria, cursor, pageLimit,
          candidateFilters);
      if (page.isEmpty()) {
        reachedEnd = true;
        break;
      }
      scanned += page.size();
      List<ComponentSearchRow> searchablePage = page.stream()
          .filter(ComponentSearchController::searchVisible)
          .toList();
      visible.addAll(authorizeSelectorPage(subject, scope, searchablePage));
      cursor = ComponentSearchCursor.after(page.getLast());
      if (page.size() < pageLimit) {
        reachedEnd = true;
        break;
      }
    }
    boolean truncated = !reachedEnd
        && scanned >= MAX_SELECTOR_CANDIDATES
        && (scanForCoordinateFilters || visible.size() < candidateLimit);
    return new SelectorSearchResult(List.copyOf(visible), truncated, reachedEnd ? null : cursor);
  }

  private List<ComponentSearchRow> authorizeSelectorPage(
      AuthenticatedSubject subject,
      SearchAccessScope scope,
      List<ComponentSearchRow> rows) {
    if (rows.isEmpty()) {
      return List.of();
    }
    Map<Long, List<AssetRecord>> assetsByComponent = new LinkedHashMap<>();
    assetDao.listAssetsByComponents(rows.stream().map(ComponentSearchRow::id).toList())
        .forEach(asset -> {
          if (asset.componentId() != null && asset.path() != null
              && !BrowseAssetVisibility.hidden(asset.format(), asset.path())) {
            assetsByComponent.computeIfAbsent(asset.componentId(), ignored -> new ArrayList<>())
                .add(asset);
          }
        });

    List<RepositoryPermission> pathPermissions = new ArrayList<>();
    for (ComponentSearchRow row : rows) {
      for (BrowseContext context : scope.selectorContexts(row.repositoryId())) {
        for (AssetRecord asset : assetsByComponent.getOrDefault(row.id(), List.of())) {
          if (asset.repositoryId() == row.repositoryId()) {
            pathPermissions.add(pathPermission(context, row.format(), asset.path()));
          }
        }
      }
    }
    Map<RepositoryPermission, AccessDecision> decisions = securityService.decideAll(
        subject.permissionSubject(), pathPermissions);

    List<ComponentSearchRow> allowed = new ArrayList<>();
    for (ComponentSearchRow row : rows) {
      ComponentSearchRow authorized = null;
      for (BrowseContext context : scope.selectorContexts(row.repositoryId())) {
        for (AssetRecord asset : assetsByComponent.getOrDefault(row.id(), List.of())) {
          if (asset.repositoryId() != row.repositoryId()) {
            continue;
          }
          AccessDecision decision = decisions.get(
              pathPermission(context, row.format(), asset.path()));
          if (decision != null && decision.allowed()) {
            authorized = withBrowseContext(row, context, asset.path());
            break;
          }
        }
        if (authorized != null) {
          break;
        }
      }
      if (authorized != null) {
        allowed.add(authorized);
      }
    }
    return allowed;
  }

  private SearchAccessScope buildSearchAccessScope(
      List<RepositoryRecord> records,
      RepositoryCatalogCache.RepositoryCatalog catalog,
      Map<RepositoryPermission, RepositoryAccessMode> accessModes) {
    SearchAccessScope scope = new SearchAccessScope();
    Map<String, RepositoryRecord> recordsByName = new LinkedHashMap<>();
    records.forEach(record -> recordsByName.put(record.name(), record));

    for (RepositoryRecord record : records) {
      RepositoryAccessMode mode = accessModes.getOrDefault(
          repositoryPermission(record), RepositoryAccessMode.DENIED);
      scope.add(record.id(), new BrowseContext(record.name()), mode);
    }
    for (RepositoryRecord group : records) {
      if (group.type() != RepositoryType.GROUP) {
        continue;
      }
      RepositoryAccessMode mode = accessModes.getOrDefault(
          repositoryPermission(group), RepositoryAccessMode.DENIED);
      if (mode == RepositoryAccessMode.DENIED) {
        continue;
      }
      for (Long memberId : groupMemberRepositoryIds(group, catalog, recordsByName)) {
        scope.add(memberId, new BrowseContext(group.name()), mode);
      }
    }
    return scope;
  }

  private static Set<Long> groupMemberRepositoryIds(
      RepositoryRecord group,
      RepositoryCatalogCache.RepositoryCatalog catalog,
      Map<String, RepositoryRecord> recordsByName) {
    Set<Long> members = new LinkedHashSet<>();
    collectGroupMembers(group, group.format(), catalog, recordsByName, new HashSet<>(), members);
    return members;
  }

  private static void collectGroupMembers(
      RepositoryRecord group,
      RepositoryFormat groupFormat,
      RepositoryCatalogCache.RepositoryCatalog catalog,
      Map<String, RepositoryRecord> recordsByName,
      Set<Long> visitedGroups,
      Set<Long> members) {
    if (group.id() == null || !visitedGroups.add(group.id())) {
      return;
    }
    for (String memberName : catalog.membersOf(group.id())) {
      RepositoryRecord member = recordsByName.get(memberName);
      if (member == null || member.id() == null || member.format() != groupFormat) {
        continue;
      }
      members.add(member.id());
      if (member.type() == RepositoryType.GROUP) {
        collectGroupMembers(
            member, groupFormat, catalog, recordsByName, visitedGroups, members);
      }
    }
  }

  private static RepositoryPermission repositoryPermission(RepositoryRecord record) {
    return new RepositoryPermission(
        record.name(), record.format(), "", PermissionAction.BROWSE);
  }

  private static RepositoryPermission pathPermission(
      BrowseContext context,
      RepositoryFormat format,
      String path) {
    return new RepositoryPermission(
        context.repositoryName(), format, path, PermissionAction.BROWSE);
  }

  private static boolean searchVisible(ComponentSearchRow row) {
    return !BrowseAssetVisibility.hidden(row.format(), row.name())
        && !BrowseAssetVisibility.hidden(row.format(), row.storagePath());
  }

  private static ComponentSearchRow withBrowseContext(
      ComponentSearchRow row,
      BrowseContext context,
      String browsePath) {
    if (context == null) {
      return null;
    }
    return new ComponentSearchRow(
        row.id(),
        row.repositoryId(),
        context.repositoryName(),
        row.format(),
        row.namespace(),
        row.name(),
        row.version(),
        row.kind(),
        row.lastUpdatedAt(),
        browsePath);
  }

  private ComponentSearchItem toItem(
      ComponentSearchRow row, Map<ComponentSearchRow, Map<String, Object>> detailsByRow) {
    if (row.format() == RepositoryFormat.WINGET) {
      var details = detailsByRow.getOrDefault(row, Map.of());
      String identifier = (String) details.getOrDefault("identifier", row.name());
      String path = row.version() == null ? identifier : identifier + "/" + row.version();
      return new ComponentSearchItem(row.repositoryName(), formatLabel(row.format()), row.namespace(), identifier,
          row.version(), row.kind(), row.lastUpdatedAt(), path, details);
    }
    return new ComponentSearchItem(
        row.repositoryName(),
        formatLabel(row.format()),
        row.namespace(),
        row.name(),
        row.version(),
        row.kind(),
        row.lastUpdatedAt(),
        browsePath(row),
        row.format() == RepositoryFormat.HUGGINGFACE ? detailsByRow.get(row) : componentDetails(row));
  }

  private Map<String, Object> componentDetails(ComponentSearchRow row) {
    if (row.format() == RepositoryFormat.DOCKER) {
      String source = repositoryCatalogCache.snapshot().records().stream()
          .filter(record -> record.id() != null && record.id().equals(row.repositoryId()))
          .map(RepositoryRecord::name).findFirst().orElse(row.repositoryName());
      return Map.of("sourceRepository", source);
    }
    if (row.format() == RepositoryFormat.ANSIBLEGALAXY) {
      return ansibleDetails(row);
    }
    if (row.format() == RepositoryFormat.CONDA) {
      return condaDetails(row);
    }
    if (row.format() == RepositoryFormat.APT) {
      return aptDetails(row);
    }
    if (row.format() == RepositoryFormat.ALPINE) {
      return alpineDetails(row);
    }
    if (row.format() == RepositoryFormat.R) {
      return rDetails(row);
    }
    return swiftDetails(row);
  }

  private Map<ComponentSearchRow, Map<String, Object>> pageDetails(List<ComponentSearchRow> page) {
    var rows = page.stream().filter(row -> row.format() == RepositoryFormat.HUGGINGFACE
        || row.format() == RepositoryFormat.WINGET).toList();
    if (rows.isEmpty()) return Map.of();

    var attributes = componentDao.findAttributesByIds(rows.stream().map(ComponentSearchRow::id).distinct().toList());
    // Use the source repository ID for storage lookups even when browsing through a group.
    Map<Long, List<String>> paths = new LinkedHashMap<>();
    for (var row : rows) {
      if (row.format() == RepositoryFormat.HUGGINGFACE && row.storagePath() != null) {
        paths.computeIfAbsent(row.repositoryId(), ignored -> new ArrayList<>()).add(row.storagePath());
      }
    }
    Map<Long, Map<String, AssetRecord>> files = new LinkedHashMap<>();
    paths.forEach((id, names) -> files.put(id, assetDao.findAssetsByPaths(id, names)));

    Map<ComponentSearchRow, Map<String, Object>> result = new LinkedHashMap<>();
    for (var row : rows) {
      Map<String, Object> details = new LinkedHashMap<>();
      if (row.format() == RepositoryFormat.WINGET) {
        copyDetails(details, attributes.get(row.id()), List.of("identifier", "packageName", "publisher"));
        result.put(row, Map.copyOf(details));
        continue;
      }
      copyDetails(details, attributes.get(row.id()), List.of(
          "repoId", "commit", "requestedRef", "library", "pipeline", "license", "private", "gated"));
      if (row.storagePath() != null) {
        AssetRecord asset = files.get(row.repositoryId()).get(row.storagePath());
        if (asset != null) {
          copyDetails(details, asset.attributes(), List.of(
              "filePath", "fileKind", "gitOid", "lfsSha256", "expectedSize"));
          details.put("cacheState", "READY");
          details.put("sourceRepository", row.repositoryName());
        }
      }
      result.put(row, Map.copyOf(details));
    }
    return result;
  }

  private static void copyDetails(Map<String, Object> details, Map<String, Object> attributes, List<String> keys) {
    if (attributes == null) return;
    for (String key : keys) {
      Object value = attributes.get(key);
      if (value != null) details.put(key, value);
    }
  }

  private Map<String, Object> aptDetails(ComponentSearchRow row) {
    if (aptRegistry == null || row.storagePath() == null) {
      return Map.of();
    }
    return aptRegistry.findPackageByPath(row.repositoryId(), row.storagePath())
        .map(record -> {
          LinkedHashMap<String, Object> details = new LinkedHashMap<>();
          details.put("distribution", record.distribution());
          details.put("component", record.component());
          details.put("architecture", record.architecture());
          if (record.sourcePackage() != null) details.put("sourcePackage", record.sourcePackage());
          details.put("filename", record.filename());
          details.put("sha256", record.sha256());
          details.put("size", record.size());
          details.put("sourceKind", record.sourceKind());
          details.put("sourceRepository", row.repositoryName());
          for (String field : List.of("Section", "Priority", "Maintainer", "Description", "Depends")) {
            Object value = record.controlFields().get(field);
            if (value != null) details.put(field.substring(0, 1).toLowerCase(Locale.ROOT)
                + field.substring(1), value);
          }
          return Map.copyOf(details);
        })
        .orElseGet(Map::of);
  }

  private Map<String, Object> alpineDetails(ComponentSearchRow row) {
    if (alpineRegistry == null || row.storagePath() == null) return Map.of();
    return alpineRegistry.findPackageByPath(row.repositoryId(), row.storagePath())
        .map(record -> {
          LinkedHashMap<String, Object> details = new LinkedHashMap<>();
          details.put("namespace", record.distribution());
          details.put("channel", record.component());
          details.put("repositoryArchitecture", record.architecture());
          details.put("packageArchitecture", record.packageArchitecture());
          details.put("filename", record.filename());
          details.put("identity", record.identity());
          details.put("dataSha256", record.dataSha256());
          details.put("sha256", record.sha256());
          details.put("size", record.size());
          details.put("sourceKind", record.sourceKind());
          details.put("sourceRepository", row.repositoryName());
          for (Map.Entry<String, String> field : Map.of(
              "T", "description",
              "U", "url",
              "L", "license",
              "o", "origin",
              "m", "maintainer",
              "D", "depends",
              "p", "provides",
              "i", "installIf").entrySet()) {
            Object value = record.controlFields().get(field.getKey());
            if (value != null) details.put(field.getValue(), value);
          }
          return Map.copyOf(details);
        })
        .orElseGet(Map::of);
  }

  private Map<String, Object> rDetails(ComponentSearchRow row) {
    if (rRegistry == null || row.storagePath() == null) return Map.of();
    return rRegistry.findPackageByPath(row.repositoryId(), row.storagePath())
        .map(record -> {
          LinkedHashMap<String, Object> details = new LinkedHashMap<>();
          details.put("namespace", record.distribution());
          details.put("filename", record.filename());
          details.put("md5", record.identity());
          details.put("sha256", record.sha256());
          details.put("size", record.size());
          details.put("sourceKind", record.sourceKind());
          details.put("sourceRepository", row.repositoryName());
          for (String field : List.of(
              "License", "Depends", "Imports", "LinkingTo", "Suggests", "Enhances",
              "NeedsCompilation")) {
            Object value = record.controlFields().get(field);
            if (value != null) details.put(field, value);
          }
          return Map.copyOf(details);
        })
        .orElseGet(Map::of);
  }

  private Map<String, Object> condaDetails(ComponentSearchRow row) {
    if (condaRegistry == null || row.storagePath() == null) {
      return Map.of();
    }
    Optional<CondaPath> coordinate = CondaBrowsePaths.packagePath(row.storagePath());
    if (coordinate.isEmpty()) {
      return Map.of();
    }
    CondaPath path = coordinate.orElseThrow();
    return condaRegistry.findPackage(
            row.repositoryId(), path.channel(), path.subdir(), path.filename())
        .map(record -> {
          LinkedHashMap<String, Object> details = new LinkedHashMap<>();
          details.put("channel", record.channel());
          details.put("subdir", record.subdir());
          details.put("build", record.build());
          details.put("buildNumber", record.buildNumber());
          details.put("archiveFormat", record.archiveFormat());
          if (record.md5() != null) details.put("md5", record.md5());
          if (record.sha256() != null) details.put("sha256", record.sha256());
          details.put("size", record.size());
          details.put("sourceKind", record.sourceKind());
          details.put("sourceRepository", row.repositoryName());
          Object depends = record.metadata().get("depends");
          if (depends != null) details.put("depends", depends);
          return Map.copyOf(details);
        })
        .orElseGet(Map::of);
  }

  private Map<String, Object> ansibleDetails(ComponentSearchRow row) {
    if (ansibleRegistry == null || row.namespace() == null || row.name() == null
        || row.version() == null) {
      return Map.of();
    }
    return ansibleRegistry.findVersion(
            row.repositoryId(), row.namespace(), row.name(), row.version())
        .map(version -> {
          LinkedHashMap<String, Object> details = new LinkedHashMap<>();
          details.put("artifactSha256", version.artifactSha256());
          details.put("artifactSize", version.artifactSize());
          details.put("dependencies", version.dependencies());
          if (version.requiresAnsible() != null) {
            details.put("requiresAnsible", version.requiresAnsible());
          }
          details.put("signatureCount", ansibleRegistry.listSignatures(version.id()).size());
          details.put("sourceKind", version.sourceKind());
          details.put("sourceRepository", row.repositoryName());
          return Map.copyOf(details);
        })
        .orElseGet(Map::of);
  }

  private Map<String, Object> swiftDetails(ComponentSearchRow row) {
    if (swiftRegistry == null || row.format() != RepositoryFormat.SWIFT
        || row.namespace() == null || row.name() == null || row.version() == null) {
      return Map.of();
    }
    return swiftRegistry.findRelease(
            row.repositoryId(),
            row.namespace().toLowerCase(Locale.ROOT),
            row.name().toLowerCase(Locale.ROOT),
            row.version())
        .map(release -> {
          LinkedHashMap<String, Object> details = new LinkedHashMap<>();
          details.put("checksum", release.archiveSha256());
          details.put("signatureStatus",
              release.signatureFormat() == null ? "unsigned" : "signed");
          if (release.signatureFormat() != null) {
            details.put("signatureFormat", release.signatureFormat());
          }
          details.put("sourceKind", release.sourceKind());
          details.put("sourceRepository", row.repositoryName());
          List<String> toolsVersions = swiftRegistry.listManifests(release.id()).stream()
              .map(SwiftRegistryDao.Manifest::toolsVersion)
              .filter(value -> value != null && !value.isBlank())
              .distinct()
              .sorted()
              .toList();
          details.put("swiftToolsVersions", toolsVersions);
          return Map.copyOf(details);
        })
        .orElseGet(Map::of);
  }

  private static String browsePath(ComponentSearchRow row) {
    if (row.format() == RepositoryFormat.OHPM) {
      var packageId = new OhpmPackageId(row.namespace(), row.name());
      return packageId.id() + "/" + row.version();
    }
    if (row.storagePath() == null || row.storagePath().isBlank()) {
      return null;
    }
    if (row.format() == RepositoryFormat.DOCKER && row.storagePath().startsWith("v2/")) {
      return row.storagePath().substring(3);
    }
    return row.storagePath();
  }

  private static RepositoryFormat parseFormat(String value) {
    if (value == null || value.isBlank()) {
      return null;
    }
    String normalized = value.trim().toLowerCase(Locale.ROOT);
    if ("custom".equals(normalized)) {
      return null;
    }
    if ("ansible".equals(normalized)) {
      return RepositoryFormat.ANSIBLEGALAXY;
    }
    try {
      return RepositoryFormat.fromJson(normalized);
    } catch (IllegalArgumentException exception) {
      throw new ResponseStatusException(
          HttpStatus.BAD_REQUEST, "Unsupported repository format: " + normalized, exception);
    }
  }

  private static String formatLabel(RepositoryFormat format) {
    return format == null ? "" : format.name().toLowerCase(Locale.ROOT);
  }

  private Optional<AuthenticatedSubject> currentOrAnonymous(HttpServletRequest request) {
    Optional<AuthenticatedSubject> authenticated = currentSubject(request)
        .or(() -> authenticationService.authenticate(request));
    if (authenticated.isPresent()) {
      request.setAttribute(AuthenticatedSubject.REQUEST_ATTRIBUTE, authenticated.get());
      return authenticated;
    }
    return authenticationService.hasPresentedCredentials(request)
        ? Optional.empty() : authenticationService.authenticateAnonymous(request);
  }

  private Optional<AuthenticatedSubject> currentSubject(HttpServletRequest request) {
    Object subject = request.getAttribute(AuthenticatedSubject.REQUEST_ATTRIBUTE);
    if (subject instanceof AuthenticatedSubject authenticated
        && authenticated.userId() != null
        && !authenticated.userId().isBlank()) {
      return Optional.of(authenticated);
    }
    return Optional.empty();
  }

  private void requireSearch(AuthenticatedSubject subject) {
    AccessDecision decision = securityService.decide(subject.permissionSubject(), "nexus:search:read");
    if (!decision.allowed()) {
      throw new ResponseStatusException(HttpStatus.FORBIDDEN, decision.reason());
    }
  }

  private static final class SearchAccessScope {
    private final Map<Long, List<BrowseContext>> full = new LinkedHashMap<>();
    private final Map<Long, List<BrowseContext>> selectors = new LinkedHashMap<>();

    void add(long repositoryId, BrowseContext context, RepositoryAccessMode mode) {
      if (mode == RepositoryAccessMode.FULL) {
        full.computeIfAbsent(repositoryId, ignored -> new ArrayList<>()).add(context);
        selectors.remove(repositoryId);
      } else if (mode == RepositoryAccessMode.CONTENT_SELECTOR
          && !full.containsKey(repositoryId)) {
        selectors.computeIfAbsent(repositoryId, ignored -> new ArrayList<>()).add(context);
      }
    }

    boolean empty() {
      return full.isEmpty() && selectors.isEmpty();
    }

    List<Long> fullRepositoryIds() {
      return List.copyOf(full.keySet());
    }

    List<Long> selectorRepositoryIds() {
      return List.copyOf(selectors.keySet());
    }

    BrowseContext fullContext(long repositoryId) {
      List<BrowseContext> contexts = full.get(repositoryId);
      return contexts == null || contexts.isEmpty() ? null : contexts.getFirst();
    }

    List<BrowseContext> selectorContexts(long repositoryId) {
      return selectors.getOrDefault(repositoryId, List.of());
    }
  }

  private record BrowseContext(String repositoryName) {
  }

  /** {@code resumeAfter} is the last position read, or null when nothing follows it. */
  private record SelectorSearchResult(
      List<ComponentSearchRow> rows, boolean truncated, ComponentSearchCursor resumeAfter) {
  }

  /**
   * A keyword in double quotes matches whole words; otherwise each word also matches the longer
   * ones it starts. Docker tags are matched by the text itself.
   */
  private record Keyword(String text, boolean quoted) {
    static Keyword parse(String value) {
      String text = value == null ? "" : value.trim();
      boolean quoted = text.length() > 1 && text.startsWith("\"") && text.endsWith("\"");
      text = quoted ? text.substring(1, text.length() - 1).trim() : text;
      return new Keyword(text.isEmpty() ? null : text, quoted);
    }

    String prefixes() {
      return quoted ? null : text;
    }

    KeywordCriterion wholeWords() {
      return quoted && text != null ? new KeywordCriterion(text) : null;
    }
  }

  /** Case-sensitive coordinates; a single {@code *} at the end of a value makes it a prefix. */
  private record Coordinates(String repository, String group, String name, String version) {
    private static final Coordinates NONE = new Coordinates(null, null, null, null);

    boolean present() {
      return Stream.of(repository, group, name, version).anyMatch(value -> value != null && !value.isBlank());
    }

    ComponentSearchFilter filter(KeywordCriterion wholeWords) {
      return new ComponentSearchFilter(
          criterion("group", group), criterion("name", name), criterion("version", version), wholeWords);
    }

    /** Every repository, or the named one with the members that a group reads. */
    List<RepositoryRecord> repositories(RepositoryCatalogCache.RepositoryCatalog catalog) {
      if (repository == null || repository.isBlank()) {
        return catalog.records();
      }
      RepositoryRecord named = catalog.records().stream()
          .filter(record -> repository.equals(record.name())).findFirst().orElse(null);
      if (named == null) {
        return List.of();
      }
      if (named.format() == RepositoryFormat.DOCKER) {
        throw new ResponseStatusException(
            HttpStatus.BAD_REQUEST, "Docker images can only be searched by keyword");
      }
      if (named.type() != RepositoryType.GROUP) {
        return List.of(named);
      }
      Map<String, RepositoryRecord> byName = new LinkedHashMap<>();
      catalog.records().forEach(record -> byName.put(record.name(), record));
      Set<Long> members = groupMemberRepositoryIds(named, catalog, byName);
      return catalog.records().stream()
          .filter(record -> record == named || members.contains(record.id())).toList();
    }

    private static TextCriterion criterion(String parameter, String value) {
      if (value == null || value.isBlank() || value.equals("*")) {
        return null;
      }
      int wildcard = value.indexOf('*');
      if (value.indexOf('?') >= 0 || (wildcard >= 0 && wildcard != value.length() - 1)) {
        throw new ResponseStatusException(
            HttpStatus.BAD_REQUEST, "Only a single trailing * wildcard is supported in " + parameter);
      }
      return wildcard < 0
          ? new TextCriterion(value, false) : new TextCriterion(value.substring(0, wildcard), true);
    }
  }

  private record AptSearchFilters(
      String distribution,
      String component,
      String architecture,
      String sourcePackage,
      String checksum) {
    private static final AptSearchFilters EMPTY =
        new AptSearchFilters(null, null, null, null, null);

    AptSearchFilters normalized() {
      String normalizedChecksum = normalized(checksum);
      if (normalizedChecksum != null
          && (normalizedChecksum.length() < 8
              || normalizedChecksum.length() > 64
              || !normalizedChecksum.matches("[0-9a-fA-F]+"))) {
        throw new ResponseStatusException(
            HttpStatus.BAD_REQUEST, "APT checksum must be an 8-64 character hexadecimal prefix");
      }
      return new AptSearchFilters(
          normalized(distribution),
          normalized(component),
          normalized(architecture),
          normalized(sourcePackage),
          normalizedChecksum == null ? null : normalizedChecksum.toLowerCase(Locale.ROOT));
    }

    boolean present() {
      return distribution != null || component != null || architecture != null
          || sourcePackage != null || checksum != null;
    }

    boolean matches(ComponentSearchItem item) {
      if (!present()) return true;
      Map<String, Object> details = item.details();
      return matchesExact(distribution, details.get("distribution"))
          && matchesExact(component, details.get("component"))
          && matchesExact(architecture, details.get("architecture"))
          && matchesExact(sourcePackage, details.get("sourcePackage"))
          && matchesChecksum(checksum, details.get("sha256"));
    }

    private static boolean matchesExact(String expected, Object actual) {
      return expected == null
          || (actual != null && expected.equalsIgnoreCase(actual.toString()));
    }

    private static boolean matchesChecksum(String expected, Object actual) {
      return expected == null
          || (actual != null
              && actual.toString().toLowerCase(Locale.ROOT).startsWith(expected));
    }

    private static String normalized(String value) {
      return value == null || value.isBlank() ? null : value.trim();
    }
  }

  public record ComponentSearchResponse(
      int limit,
      int count,
      List<ComponentSearchItem> items,
      boolean truncated,
      String dockerCursor,
      String continuationToken) {
    public ComponentSearchResponse(int limit, int count, List<ComponentSearchItem> items) {
      this(limit, count, items, false, null, null);
    }
  }

  public record ComponentSearchItem(
      String repository,
      String format,
      String group,
      String name,
      String version,
      String kind,
      Instant lastUpdatedAt,
      String browsePath,
      Map<String, Object> details) {
  }
}
