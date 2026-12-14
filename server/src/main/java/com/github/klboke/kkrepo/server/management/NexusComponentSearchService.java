package com.github.klboke.kkrepo.server.management;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.github.klboke.kkrepo.auth.PermissionAction;
import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.persistence.jdbc.api.AssetDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.AssetDao.AssetWithBlob;
import com.github.klboke.kkrepo.persistence.jdbc.api.ComponentDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.AssetBlobRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.AssetRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.ComponentRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.RepositoryRecord;
import com.github.klboke.kkrepo.server.browse.BrowseAssetVisibility;
import com.github.klboke.kkrepo.server.management.NexusAssetIdCodec.DecodedComponentContinuation;
import com.github.klboke.kkrepo.server.management.NexusAssetManagementService.AssetSummaryView;
import com.github.klboke.kkrepo.server.management.NexusAssetManagementService.InvalidSearchRequestException;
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
import java.util.Objects;
import java.util.Set;
import org.springframework.stereotype.Service;

/**
 * Nexus-compatible component search ({@code GET /service/rest/v1/search}).
 *
 * <p>Components are enumerated repository by repository in ascending repository ID, and by
 * ascending component ID inside each repository. The continuation token carries only that
 * position, so any replica can serve the next page; filters are sent again by the client on every
 * request, as Nexus clients do.
 */
@Service
public class NexusComponentSearchService {
  static final int PAGE_SIZE = 50;
  private static final int FETCH_SIZE = PAGE_SIZE + 1;
  /** Bounds the rows one request reads when permissions hide most components of a repository. */
  static final int MAX_SCANNED_COMPONENTS = 50 * FETCH_SIZE;

  private final RepositoryCatalogCache repositoryCatalog;
  private final ComponentDao componentDao;
  private final AssetDao assetDao;
  private final NexusAssetAuthorizer authorizer;
  private final NexusAssetIdCodec idCodec;
  private final NexusAssetManagementService assetService;

  public NexusComponentSearchService(
      RepositoryCatalogCache repositoryCatalog,
      ComponentDao componentDao,
      AssetDao assetDao,
      NexusAssetAuthorizer authorizer,
      NexusAssetIdCodec idCodec,
      NexusAssetManagementService assetService) {
    this.repositoryCatalog = repositoryCatalog;
    this.componentDao = componentDao;
    this.assetDao = assetDao;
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
    SearchCriteria normalized = criteria.normalized();
    DecodedComponentContinuation start = continuationToken == null || continuationToken.isBlank()
        ? null : idCodec.decodeComponentContinuation(continuationToken);
    List<RepositoryRecord> candidates = candidateRepositories(normalized);
    if (candidates.isEmpty()) {
      return new ComponentPage(List.of(), null);
    }
    Map<Long, RepositoryAccessMode> modes = authorizer.repositoryBrowseModes(request, candidates);
    List<RepositoryRecord> repositories = candidates.stream()
        .filter(repository -> modes.getOrDefault(repository.id(), RepositoryAccessMode.DENIED)
            != RepositoryAccessMode.DENIED)
        .filter(repository -> start == null || repository.id() >= start.repositoryId())
        .toList();
    return searchPage(normalized, repositories, modes, start, request);
  }

  private ComponentPage searchPage(
      SearchCriteria criteria,
      List<RepositoryRecord> repositories,
      Map<Long, RepositoryAccessMode> modes,
      DecodedComponentContinuation start,
      HttpServletRequest request) {
    List<ComponentView> items = new ArrayList<>(PAGE_SIZE);
    int scanned = 0;
    for (int index = 0; index < repositories.size(); index++) {
      RepositoryRecord repository = repositories.get(index);
      boolean fullAccess = modes.get(repository.id()) == RepositoryAccessMode.FULL;
      long cursor = start != null && start.repositoryId() == repository.id()
          ? start.lastComponentId() : 0;
      while (true) {
        if (scanned >= MAX_SCANNED_COMPONENTS) {
          return page(items, idCodec.encodeComponentContinuation(repository.id(), cursor));
        }
        List<ComponentRecord> batch = componentDao.listSearchPage(
            repository.id(), repository.format(), criteria.group(), criteria.name(),
            criteria.version(), cursor, FETCH_SIZE);
        scanned += batch.size();
        Map<Long, List<AssetSummaryView>> visibleAssets =
            visibleAssets(repository, fullAccess, batch, request);
        for (int position = 0; position < batch.size(); position++) {
          ComponentRecord component = batch.get(position);
          cursor = component.id();
          List<AssetSummaryView> componentAssets = visibleAssets.get(component.id());
          if (componentAssets == null) {
            continue;
          }
          items.add(toView(repository, component, componentAssets));
          if (items.size() == PAGE_SIZE) {
            boolean more = position + 1 < batch.size()
                || batch.size() == FETCH_SIZE
                || index + 1 < repositories.size();
            return page(items, more
                ? idCodec.encodeComponentContinuation(repository.id(), cursor) : null);
          }
        }
        if (batch.size() < FETCH_SIZE) {
          break;
        }
      }
    }
    return page(items, null);
  }

  /**
   * Loads the assets of one batch in a bounded number of queries and keeps, per component, the
   * assets the caller may browse. Components without a visible asset are absent from the map, so
   * they are not listed, like in Nexus search.
   */
  private Map<Long, List<AssetSummaryView>> visibleAssets(
      RepositoryRecord repository,
      boolean fullAccess,
      List<ComponentRecord> batch,
      HttpServletRequest request) {
    List<Long> componentIds = batch.stream()
        .filter(component -> !BrowseAssetVisibility.hidden(repository.format(), component.name()))
        .map(ComponentRecord::id)
        .toList();
    if (componentIds.isEmpty()) {
      return Map.of();
    }
    List<AssetRecord> visible = assetDao.listAssetsByComponents(componentIds).stream()
        .filter(asset -> asset.id() != null
            && asset.componentId() != null
            && asset.repositoryId() == repository.id()
            && asset.format() == repository.format()
            && !BrowseAssetVisibility.hidden(repository.format(), asset.path()))
        .filter(asset -> fullAccess || authorizer.repositoryActionAllowed(
            request, repository, asset.path(), PermissionAction.BROWSE))
        .toList();
    Map<Long, AssetBlobRecord> blobs = assetDao.findBlobsByIds(visible.stream()
        .map(AssetRecord::assetBlobId)
        .filter(Objects::nonNull)
        .toList());
    Map<Long, List<AssetSummaryView>> byComponent = new LinkedHashMap<>();
    for (AssetRecord asset : visible) {
      AssetBlobRecord blob = asset.assetBlobId() == null ? null : blobs.get(asset.assetBlobId());
      byComponent.computeIfAbsent(asset.componentId(), ignored -> new ArrayList<>())
          .add(assetService.toSummary(repository, new AssetWithBlob(asset, blob), request));
    }
    return byComponent;
  }

  private List<RepositoryRecord> candidateRepositories(SearchCriteria criteria) {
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

  private ComponentView toView(
      RepositoryRecord repository, ComponentRecord component, List<AssetSummaryView> componentAssets) {
    return new ComponentView(
        idCodec.encodeComponentId(repository.name(), component.id()),
        repository.name(),
        repository.format().id(),
        component.namespace(),
        component.name(),
        component.version(),
        List.copyOf(componentAssets));
  }

  private static ComponentPage page(List<ComponentView> items, String continuationToken) {
    return new ComponentPage(List.copyOf(items), continuationToken);
  }

  /** Exact-match criteria. Blank values mean "no criterion", as in Nexus. */
  public record SearchCriteria(
      String repository, String format, String group, String name, String version) {

    SearchCriteria normalized() {
      SearchCriteria result = new SearchCriteria(
          blankToNull(repository), blankToNull(format), blankToNull(group), blankToNull(name),
          blankToNull(version));
      for (String value : Arrays.asList(result.group, result.name, result.version)) {
        if (value != null && value.contains("*")) {
          throw new InvalidSearchRequestException("Wildcard component search is not supported");
        }
      }
      return result;
    }

    private static String blankToNull(String value) {
      return value == null || value.isBlank() ? null : value;
    }
  }

  @JsonInclude(JsonInclude.Include.ALWAYS)
  public record ComponentView(
      String id,
      String repository,
      String format,
      String group,
      String name,
      String version,
      List<AssetSummaryView> assets) {}

  public record ComponentPage(
      List<ComponentView> items,
      @JsonInclude(JsonInclude.Include.ALWAYS) String continuationToken) {}
}
