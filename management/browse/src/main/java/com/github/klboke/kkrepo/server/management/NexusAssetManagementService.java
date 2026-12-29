package com.github.klboke.kkrepo.server.management;

import com.github.klboke.kkrepo.server.config.RepositoryUrlPrefix;
import com.fasterxml.jackson.annotation.JsonAnyGetter;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.github.klboke.kkrepo.auth.PermissionAction;
import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.persistence.jdbc.api.AssetDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.AssetDao.AssetWithBlob;
import com.github.klboke.kkrepo.persistence.jdbc.api.BlobStoreDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.ComponentDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.RepositoryDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.AssetBlobRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.AssetRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.ComponentRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.RepositoryRecord;
import com.github.klboke.kkrepo.protocol.maven.path.Coordinates;
import com.github.klboke.kkrepo.protocol.maven.path.MavenPathParser;
import com.github.klboke.kkrepo.server.management.NexusAssetIdCodec.DecodedAssetId;
import com.github.klboke.kkrepo.server.management.NexusAssetIdCodec.DecodedContinuation;
import com.github.klboke.kkrepo.server.runtime.RepositoryResponse;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntimeRegistry;
import com.github.klboke.kkrepo.server.raw.RawHostedService;
import com.github.klboke.kkrepo.server.security.ForwardedHeaderPolicy;
import jakarta.servlet.http.HttpServletRequest;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import com.github.klboke.kkrepo.core.WritePolicy;
import com.github.klboke.kkrepo.server.browse.RepositoryContentDeletionService;
import com.github.klboke.kkrepo.server.security.SecurityManagementService.RepositoryAccessMode;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.util.UriUtils;

/**
 * Search and detail reads authenticate lazily through the asset authorizer. Keep them outside
 * a surrounding transaction so login can commit a profile sync or password upgrade in its own
 * transaction before the asset read proceeds.
 */
@Service
public class NexusAssetManagementService {
  static final int PAGE_SIZE = 50;
  private static final int FETCH_SIZE = PAGE_SIZE + 1;

  private final RepositoryDao repositoryDao;
  private final AssetDao assetDao;
  private final ComponentDao componentDao;
  private final BlobStoreDao blobStoreDao;
  private final RepositoryRuntimeRegistry runtimeRegistry;
  private final RawHostedService rawHostedService;
  private final NexusAssetAuthorizer authorizer;
  private final NexusAssetIdCodec idCodec;
  private final ForwardedHeaderPolicy forwardedHeaderPolicy;
  private final NexusComponentSearchBackend searchBackend;
  private com.github.klboke.kkrepo.server.gitlfs.GitLfsHostedService gitLfs;

  @org.springframework.beans.factory.annotation.Autowired
  void setGitLfsHostedService(com.github.klboke.kkrepo.server.gitlfs.GitLfsHostedService gitLfs) {
    this.gitLfs = gitLfs;
  }

  private RepositoryContentDeletionService contentDeletion;

  /** Lazy: the implementation lives in the cleanup module, which depends on this one. */
  @org.springframework.beans.factory.annotation.Autowired
  void setContentDeletion(
      @org.springframework.context.annotation.Lazy RepositoryContentDeletionService contentDeletion) {
    this.contentDeletion = contentDeletion;
  }

  private final MavenPathParser mavenPathParser = new MavenPathParser();

  public NexusAssetManagementService(
      RepositoryDao repositoryDao,
      AssetDao assetDao,
      ComponentDao componentDao,
      BlobStoreDao blobStoreDao,
      RepositoryRuntimeRegistry runtimeRegistry,
      RawHostedService rawHostedService,
      NexusAssetAuthorizer authorizer,
      NexusAssetIdCodec idCodec,
      ForwardedHeaderPolicy forwardedHeaderPolicy,
      NexusComponentSearchBackend searchBackend) {
    this.repositoryDao = repositoryDao;
    this.assetDao = assetDao;
    this.componentDao = componentDao;
    this.blobStoreDao = blobStoreDao;
    this.runtimeRegistry = runtimeRegistry;
    this.rawHostedService = rawHostedService;
    this.authorizer = authorizer;
    this.idCodec = idCodec;
    this.forwardedHeaderPolicy = forwardedHeaderPolicy;
    this.searchBackend = searchBackend;
  }

  public AssetPage search(
      String repositoryName,
      String name,
      String continuationToken,
      HttpServletRequest request) {
    if (repositoryName == null || repositoryName.isBlank()) {
      throw new InvalidSearchRequestException("repository is required for asset search");
    }
    authorizer.requireSearch(request);
    RepositoryRecord repository = repositoryDao.findByName(repositoryName).orElse(null);
    if (repository == null) {
      return new AssetPage(List.of(), null);
    }
    return page(repository, name, continuationToken, request);
  }

  /**
   * Nexus-compatible repository listing ({@code GET /service/rest/v1/assets}). It needs the BROWSE
   * permission of the repository, not the search permission. Content selectors apply per asset.
   */
  public AssetPage list(
      String repositoryName, String continuationToken, HttpServletRequest request) {
    // Authenticate first, so that the answer does not show which repository names exist.
    authorizer.requireUserId(request);
    RepositoryRecord repository = repositoryDao.findByName(repositoryName)
        .orElseThrow(AssetNotFoundException::new);
    if (authorizer.repositoryBrowseModes(request, List.of(repository)).get(repository.id())
        == RepositoryAccessMode.DENIED) {
      throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Repository access denied");
    }
    return repository.type() == RepositoryType.GROUP
        ? groupPage(repository, continuationToken, request)
        : page(repository, null, continuationToken, request);
  }

  /**
   * Like Nexus, a group lists the assets of its members, one member after the other, under the name
   * and the URL of the group. The permissions of the group apply.
   */
  private AssetPage groupPage(
      RepositoryRecord group, String continuationToken, HttpServletRequest request) {
    List<RepositoryRecord> members = leafMembers(group);
    int start = 0;
    long cursor = 0;
    if (continuationToken != null && !continuationToken.isBlank()) {
      DecodedContinuation continuation = idCodec.decodeContinuation(continuationToken);
      while (start < members.size() && members.get(start).id() != continuation.repositoryId()) {
        start++;
      }
      if (start == members.size()) {
        throw new InvalidSearchRequestException("continuationToken belongs to another repository");
      }
      cursor = continuation.lastAssetId();
    }
    List<AssetWithBlob> items = new ArrayList<>(PAGE_SIZE);
    for (RepositoryRecord member : members.subList(start, members.size())) {
      List<AssetWithBlob> batch;
      do {
        batch = loadPage(member, null, cursor);
        for (AssetWithBlob candidate : batch) {
          AssetRecord asset = candidate.asset();
          cursor = asset.id();
          if (!authorizer.repositoryActionAllowed(
              request, group, asset.path(), PermissionAction.BROWSE)) {
            continue;
          }
          if (items.size() == PAGE_SIZE) {
            AssetRecord last = items.getLast().asset();
            return new AssetPage(searchAssets(group, items, request),
                idCodec.encodeContinuation(last.repositoryId(), last.id()));
          }
          items.add(candidate);
        }
      } while (batch.size() == FETCH_SIZE);
      cursor = 0;
    }
    return new AssetPage(searchAssets(group, items, request), null);
  }

  /** Hosted and proxy repositories of a group, in member order, each one time. */
  private List<RepositoryRecord> leafMembers(RepositoryRecord group) {
    Map<Long, RepositoryRecord> leaves = new java.util.LinkedHashMap<>();
    collectLeafMembers(group, leaves, new java.util.HashSet<>());
    return List.copyOf(leaves.values());
  }

  private void collectLeafMembers(
      RepositoryRecord group, Map<Long, RepositoryRecord> leaves, java.util.Set<Long> visited) {
    if (!visited.add(group.id())) {
      return;
    }
    for (RepositoryRecord member : repositoryDao.listMembers(group.id())) {
      if (member.type() == RepositoryType.GROUP) {
        collectLeafMembers(member, leaves, visited);
      } else {
        leaves.putIfAbsent(member.id(), member);
      }
    }
  }

  private AssetPage page(
      RepositoryRecord repository,
      String name,
      String continuationToken,
      HttpServletRequest request) {
    if (repository.type() == RepositoryType.GROUP) {
      throw new InvalidSearchRequestException(
          "Asset search does not support group repositories");
    }

    long afterAssetId = 0;
    if (continuationToken != null && !continuationToken.isBlank()) {
      DecodedContinuation continuation = idCodec.decodeContinuation(continuationToken);
      if (continuation.repositoryId() != repository.id()) {
        throw new InvalidSearchRequestException("continuationToken belongs to another repository");
      }
      afterAssetId = continuation.lastAssetId();
    }
    return searchPage(repository, blankToNull(name), afterAssetId, request);
  }

  private AssetPage searchPage(
      RepositoryRecord repository,
      String componentName,
      long afterAssetId,
      HttpServletRequest request) {
    List<AssetWithBlob> items = new ArrayList<>(PAGE_SIZE);
    long cursor = Math.max(0, afterAssetId);
    while (items.size() < PAGE_SIZE) {
      long batchStart = cursor;
      List<AssetWithBlob> stored = loadPage(repository, componentName, cursor);
      if (stored.isEmpty()) {
        break;
      }
      for (int index = 0; index < stored.size(); index++) {
        AssetWithBlob candidate = stored.get(index);
        AssetRecord asset = candidate.asset();
        if (asset.id() == null || asset.id() <= cursor) {
          continue;
        }
        cursor = asset.id();
        if (belongsTo(asset, repository)
            && authorizer.repositoryActionAllowed(
                request, repository, asset.path(), PermissionAction.BROWSE)) {
          items.add(candidate);
        }
        if (items.size() == PAGE_SIZE) {
          long pageCursor = cursor;
          String next = hasVisibleAfter(
              repository, componentName, stored, index + 1, cursor, request)
                  ? idCodec.encodeContinuation(repository.id(), pageCursor) : null;
          return new AssetPage(searchAssets(repository, items, request), next);
        }
      }
      if (cursor == batchStart || stored.size() < FETCH_SIZE) {
        break;
      }
    }
    return new AssetPage(searchAssets(repository, items, request), null);
  }

  /** Search views of one repository page, reading the component attributes in one query. */
  private List<SearchAssetView> searchAssets(
      RepositoryRecord repository, List<AssetWithBlob> page, HttpServletRequest request) {
    Map<Long, Map<String, Object>> componentAttributes =
        repository.format() == RepositoryFormat.MAVEN2 || repository.format() == RepositoryFormat.RAW
            ? Map.of()
            : searchBackend.componentAttributes(page.stream()
                .map(stored -> stored.asset().componentId())
                .filter(java.util.Objects::nonNull)
                .distinct()
                .toList());
    return page.stream()
        .map(stored -> searchAsset(repository, stored, formatAttributes(
            repository, stored.asset(), null, stored.asset().componentId() == null
                ? null : componentAttributes.get(stored.asset().componentId())), request))
        .toList();
  }

  private List<AssetWithBlob> loadPage(
      RepositoryRecord repository, String componentName, long afterAssetId) {
    return searchBackend.repositoryAssets(repository.id(), componentName, afterAssetId, FETCH_SIZE);
  }

  private boolean hasVisibleAfter(
      RepositoryRecord repository,
      String componentName,
      List<AssetWithBlob> initialBatch,
      int initialIndex,
      long afterAssetId,
      HttpServletRequest request) {
    List<AssetWithBlob> batch = initialBatch;
    int startIndex = initialIndex;
    long cursor = afterAssetId;
    boolean loadedPage = false;
    while (true) {
      long batchStart = cursor;
      for (int index = startIndex; index < batch.size(); index++) {
        AssetRecord asset = batch.get(index).asset();
        if (asset.id() == null || asset.id() <= cursor) {
          continue;
        }
        cursor = asset.id();
        if (belongsTo(asset, repository)
            && authorizer.repositoryActionAllowed(
                request, repository, asset.path(), PermissionAction.BROWSE)) {
          return true;
        }
      }
      if (batch.size() < FETCH_SIZE || (loadedPage && cursor == batchStart)) {
        return false;
      }
      batch = loadPage(repository, componentName, cursor);
      if (batch.isEmpty()) {
        return false;
      }
      startIndex = 0;
      loadedPage = true;
    }
  }

  public AssetDetailView get(String encodedId, HttpServletRequest request) {
    DecodedAssetId decoded = idCodec.decodeAssetId(encodedId);
    RepositoryRecord repository = repositoryDao.findByName(decoded.repositoryName())
        .orElseThrow(AssetNotFoundException::new);
    authorizer.checkAssetRepositoryAccess(request, repository, PermissionAction.READ);
    AssetWithBlob stored = assetDao.findAssetWithBlobById(decoded.assetId())
        .filter(candidate -> availableIn(candidate.asset(), repository))
        .filter(candidate -> !authorizer.assetHiddenFromAnonymous(request, repository, candidate.asset().path()))
        .orElseThrow(AssetNotFoundException::new);
    authorizer.requireRepositoryAction(
        request, repository, stored.asset().path(), PermissionAction.READ);
    return toDetail(repository, stored, request);
  }

  public int delete(String encodedId, HttpServletRequest request) {
    DecodedAssetId decoded = idCodec.decodeAssetId(encodedId);
    RepositoryRecord repository = repositoryDao.findByName(decoded.repositoryName())
        .orElseThrow(AssetNotFoundException::new);
    authorizer.checkAssetRepositoryAccess(request, repository, PermissionAction.DELETE);
    AssetRecord asset = assetDao.findAssetById(decoded.assetId())
        .filter(candidate -> availableIn(candidate, repository))
        .filter(candidate -> !authorizer.assetHiddenFromAnonymous(request, repository, candidate.path()))
        .orElseThrow(AssetNotFoundException::new);
    authorizer.requireRepositoryAction(request, repository, asset.path(), PermissionAction.DELETE);
    if (repository.type() == RepositoryType.HOSTED
        && !WritePolicy.parse(repository.writePolicy()).checkDeleteAllowed()) {
      throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Write policy forbids deletion");
    }
    if (repository.format() == RepositoryFormat.GITLFS && repository.type() == RepositoryType.HOSTED) {
      return gitLfs.deleteById(repository.id(), asset.id());
    }
    if (repository.type() == RepositoryType.HOSTED && deletesThroughProtocol(repository, asset)) {
      int deleted = contentDeletion.deleteAsset(
          repository.name(), asset.id(), asset.path(), authorizer.requireUserId(request));
      return deleted == 0 ? 404 : 204;
    }
    if (repository.format() != RepositoryFormat.RAW || repository.type() != RepositoryType.HOSTED) {
      throw new UnsupportedAssetDeleteException(
          "Asset deletion by ID is not supported for this repository format, type or asset");
    }
    RepositoryRuntime runtime = runtimeRegistry.resolve(repository.name())
        .orElseThrow(AssetNotFoundException::new);
    RepositoryResponse response = rawHostedService.deleteById(runtime, asset.id());
    return response.status();
  }

  @Transactional(readOnly = true)
  public ComponentPage components(
      String repositoryName, String continuationToken, HttpServletRequest request) {
    if (repositoryName == null || repositoryName.isBlank()) {
      throw new InvalidSearchRequestException("repository is required for component search");
    }
    authorizer.requireSearch(request);
    RepositoryRecord repository = repositoryDao.findByName(repositoryName)
        .orElseThrow(AssetNotFoundException::new);
    if (repository.type() == RepositoryType.GROUP) {
      throw new InvalidSearchRequestException(
          "Component search does not support group repositories");
    }
    long afterComponentId = 0;
    if (continuationToken != null && !continuationToken.isBlank()) {
      DecodedContinuation continuation = idCodec.decodeContinuation(continuationToken);
      if (continuation.repositoryId() != repository.id()) {
        throw new InvalidSearchRequestException("continuationToken belongs to another repository");
      }
      afterComponentId = continuation.lastAssetId();
    }
    NexusComponentIdCodec componentIds = new NexusComponentIdCodec();
    List<ComponentSummaryView> items = new ArrayList<>(PAGE_SIZE);
    final long cursor = afterComponentId;
    List<ComponentRecord> components = componentDao.listByRepositoryId(repository.id()).stream()
        .filter(component -> component.id() != null && component.id() > cursor)
        .sorted(java.util.Comparator.comparingLong(ComponentRecord::id))
        .toList();
    long scanned = afterComponentId;
    for (ComponentRecord component : components) {
      scanned = component.id();
      ComponentSummaryView view = component(repository, component, request, componentIds);
      if (view != null) {
        items.add(view);
      }
      if (items.size() == PAGE_SIZE) break;
    }
    // Only a full page can be followed by another one, and only when rows remain after the last
    // scanned component: components the caller may not browse are skipped, so counting visible
    // items against the repository's component count produced a trailing token and an empty page.
    final long lastScanned = scanned;
    boolean hasMore = components.stream().anyMatch(component -> component.id() > lastScanned);
    String next = hasMore
        ? idCodec.encodeContinuation(repository.id(), lastScanned) : null;
    return new ComponentPage(List.copyOf(items), next);
  }

  @Transactional(readOnly = true)
  public ComponentSummaryView getComponent(String id, HttpServletRequest request) {
    NexusComponentIdCodec componentIds = new NexusComponentIdCodec();
    NexusComponentIdCodec.Decoded decoded;
    try {
      decoded = componentIds.decode(id);
    } catch (NexusComponentIdCodec.InvalidComponentIdException error) {
      throw new AssetNotFoundException();
    }
    RepositoryRecord repository = repositoryDao.findByName(decoded.repositoryName())
        .orElseThrow(AssetNotFoundException::new);
    ComponentRecord component = componentDao.findById(decoded.componentId())
        .filter(candidate -> candidate.repositoryId() == repository.id())
        .orElseThrow(AssetNotFoundException::new);
    authorizer.requireRepositoryAction(
        request, repository, null, PermissionAction.READ);
    ComponentSummaryView view = component(repository, component, request, componentIds);
    if (view == null) throw new AssetNotFoundException();
    return view;
  }

  private ComponentSummaryView component(
      RepositoryRecord repository,
      ComponentRecord component,
      HttpServletRequest request,
      NexusComponentIdCodec componentIds) {
    List<AssetSummaryView> assets = new ArrayList<>();
    for (AssetRecord asset : assetDao.listAssetsByComponent(component.id())) {
      if (!authorizer.repositoryActionAllowed(
          request, repository, asset.path(), PermissionAction.BROWSE)) {
        continue;
      }
      AssetBlobRecord blob = asset.assetBlobId() == null
          ? null : assetDao.findBlobById(asset.assetBlobId()).orElse(null);
      assets.add(toSummary(repository, new AssetWithBlob(asset, blob), request));
    }
    if (assets.isEmpty()) return null;
    return new ComponentSummaryView(
        componentIds.encode(repository.name(), component.id()),
        repository.name(),
        repository.format().id(),
        component.namespace(),
        component.name(),
        component.version(),
        component.kind(),
        List.copyOf(assets));
  }

  private boolean deletesThroughProtocol(RepositoryRecord repository, AssetRecord asset) {
    return contentDeletion != null && switch (repository.format()) {
      case MAVEN2, YUM -> true;
      case NPM -> asset.componentId() != null;
      default -> false;
    };
  }

  private AssetSummaryView toSummary(
      RepositoryRecord repository, AssetWithBlob stored, HttpServletRequest request) {
    AssetRecord asset = stored.asset();
    return new AssetSummaryView(
        downloadUrl(repository.name(), asset.path(), request),
        asset.path(),
        idCodec.encodeAssetId(repository.name(), asset.id()),
        repository.name(),
        repository.format().id(),
        checksums(stored.blob()));
  }

  private AssetDetailView toDetail(
      RepositoryRecord repository, AssetWithBlob stored, HttpServletRequest request) {
    AssetRecord asset = stored.asset();
    AssetBlobRecord blob = stored.blob();
    AssetSummaryView summary = toSummary(repository, stored, request);
    return new AssetDetailView(
        summary.downloadUrl(),
        summary.path(),
        summary.id(),
        summary.repository(),
        summary.format(),
        summary.checksum(),
        firstNonBlank(asset.contentType(), blob == null ? null : blob.contentType()),
        asset.lastUpdatedAt(),
        asset.lastDownloadedAt(),
        blob == null ? null : blob.createdBy(),
        blob == null ? null : blob.createdByIp(),
        asset.size() != null ? asset.size() : blob == null ? null : blob.size(),
        blob == null ? null : blob.blobCreatedAt(),
        blobStoreName(repository, blob),
        Map.of(repository.format().id(), formatAttributes(repository, asset)));
  }

  /**
   * The Nexus search asset shape, built from records the caller already loaded: no query per
   * asset. It is the detail view without {@code blobStoreName}, which Nexus search omits.
   */
  public SearchAssetView toSearchAsset(
      RepositoryRecord repository, AssetWithBlob stored, ComponentRecord component,
      HttpServletRequest request) {
    return searchAsset(repository, stored, formatAttributes(repository, stored.asset(), component), request);
  }

  private SearchAssetView searchAsset(
      RepositoryRecord repository, AssetWithBlob stored, Map<String, Object> formatAttributes,
      HttpServletRequest request) {
    AssetRecord asset = stored.asset();
    AssetBlobRecord blob = stored.blob();
    AssetSummaryView summary = toSummary(repository, stored, request);
    return new SearchAssetView(
        summary.downloadUrl(),
        summary.path(),
        summary.id(),
        summary.repository(),
        summary.format(),
        summary.checksum(),
        firstNonBlank(asset.contentType(), blob == null ? null : blob.contentType()),
        asset.lastUpdatedAt(),
        asset.lastDownloadedAt(),
        blob == null ? null : blob.createdBy(),
        blob == null ? null : blob.createdByIp(),
        asset.size() != null ? asset.size() : blob == null ? null : blob.size(),
        blob == null ? null : blob.blobCreatedAt(),
        Map.of(repository.format().id(), formatAttributes));
  }

  private String blobStoreName(RepositoryRecord repository, AssetBlobRecord blob) {
    Long blobStoreId = blob == null ? repository.blobStoreId() : blob.blobStoreId();
    if (blobStoreId == null) {
      return null;
    }
    return blobStoreDao.findById(blobStoreId).map(record -> record.name()).orElse(null);
  }

  private Map<String, Object> formatAttributes(
      RepositoryRecord repository, AssetRecord asset) {
    ComponentRecord component = asset.componentId() == null
        ? null
        : componentDao.findById(asset.componentId()).orElse(null);
    return formatAttributes(repository, asset, component);
  }

  private Map<String, Object> formatAttributes(
      RepositoryRecord repository, AssetRecord asset, ComponentRecord stored) {
    ComponentRecord component = stored != null
        && stored.repositoryId() == asset.repositoryId()
        && stored.format() == repository.format() ? stored : null;
    return formatAttributes(repository, asset, component, component == null ? null : component.attributes());
  }

  private Map<String, Object> formatAttributes(
      RepositoryRecord repository, AssetRecord asset, ComponentRecord component,
      Map<String, Object> componentAttributes) {
    if (repository.format() == RepositoryFormat.MAVEN2) {
      return mavenAttributes(asset, component);
    }
    if (repository.format() == RepositoryFormat.RAW) {
      return Map.of();
    }
    return componentAttributes == null ? Map.of() : Map.copyOf(componentAttributes);
  }

  private Map<String, Object> mavenAttributes(AssetRecord asset, ComponentRecord component) {
    Coordinates coordinates = mavenPathParser.parsePath(asset.path()).coordinates();
    LinkedHashMap<String, Object> attributes = new LinkedHashMap<>();
    putIfPresent(attributes, "extension", coordinates == null ? null : coordinates.extension());
    putIfPresent(attributes, "groupId",
        component == null ? coordinates == null ? null : coordinates.groupId() : component.namespace());
    putIfPresent(attributes, "artifactId",
        component == null ? coordinates == null ? null : coordinates.artifactId() : component.name());
    putIfPresent(attributes, "version",
        component == null ? coordinates == null ? null : coordinates.baseVersion() : component.version());
    putIfPresent(attributes, "classifier", coordinates == null ? null : coordinates.classifier());
    return Map.copyOf(attributes);
  }

  private String downloadUrl(
      String repositoryName, String path, HttpServletRequest request) {
    String contextPath = request.getContextPath() == null ? "" : request.getContextPath();
    return forwardedHeaderPolicy.serverBaseUrl(request)
        + contextPath
        + RepositoryUrlPrefix.path(request)
        + UriUtils.encodePathSegment(repositoryName, StandardCharsets.UTF_8)
        + "/"
        + encodePath(path);
  }

  private static String encodePath(String path) {
    if (path == null || path.isEmpty()) {
      return "";
    }
    return java.util.Arrays.stream(path.split("/", -1))
        .map(segment -> UriUtils.encodePathSegment(segment, StandardCharsets.UTF_8))
        .collect(java.util.stream.Collectors.joining("/"));
  }

  private static Map<String, String> checksums(AssetBlobRecord blob) {
    if (blob == null) {
      return Map.of();
    }
    LinkedHashMap<String, String> checksums = new LinkedHashMap<>();
    putIfPresent(checksums, "sha1", blob.sha1());
    putIfPresent(checksums, "sha256", blob.sha256());
    putIfPresent(checksums, "md5", blob.md5());
    return Map.copyOf(checksums);
  }

  private static <T> void putIfPresent(Map<String, T> target, String key, T value) {
    if (value instanceof String text && text.isBlank()) {
      return;
    }
    if (value != null) {
      target.put(key, value);
    }
  }

  private static String firstNonBlank(String first, String second) {
    return first == null || first.isBlank() ? second : first;
  }

  private static String blankToNull(String value) {
    return value == null || value.isBlank() ? null : value;
  }

  /** A group gives IDs of the assets of its members. */
  private boolean availableIn(AssetRecord asset, RepositoryRecord repository) {
    return belongsTo(asset, repository) || (repository.type() == RepositoryType.GROUP
        && leafMembers(repository).stream().anyMatch(member -> belongsTo(asset, member)));
  }

  private static boolean belongsTo(AssetRecord asset, RepositoryRecord repository) {
    return asset.id() != null
        && asset.repositoryId() == repository.id()
        && asset.format() == repository.format();
  }

  public record ComponentPage(
      List<ComponentSummaryView> items,
      @JsonInclude(JsonInclude.Include.ALWAYS) String continuationToken) {
  }

  public record ComponentSummaryView(
      String id,
      String repository,
      String format,
      String group,
      String name,
      String version,
      String kind,
      List<AssetSummaryView> assets) {
  }

  public record AssetSummaryView(
      String downloadUrl,
      String path,
      String id,
      String repository,
      String format,
      Map<String, String> checksum) {}

  @JsonInclude(JsonInclude.Include.ALWAYS)
  public record AssetDetailView(
      String downloadUrl,
      String path,
      String id,
      String repository,
      String format,
      Map<String, String> checksum,
      String contentType,
      Instant lastModified,
      Instant lastDownloaded,
      String uploader,
      String uploaderIp,
      Long fileSize,
      Instant blobCreated,
      String blobStoreName,
      @JsonIgnore Map<String, Object> formatAttributes) {

    @JsonIgnore
    @Override
    public Map<String, Object> formatAttributes() {
      return formatAttributes;
    }

    @JsonAnyGetter
    public Map<String, Object> formatSpecificAttributes() {
      return formatAttributes;
    }
  }

  /** {@link AssetDetailView} without {@code blobStoreName}, in Nexus search property order. */
  @JsonInclude(JsonInclude.Include.ALWAYS)
  public record SearchAssetView(
      String downloadUrl,
      String path,
      String id,
      String repository,
      String format,
      Map<String, String> checksum,
      String contentType,
      Instant lastModified,
      Instant lastDownloaded,
      String uploader,
      String uploaderIp,
      Long fileSize,
      Instant blobCreated,
      @JsonIgnore Map<String, Object> formatAttributes) {

    @JsonIgnore
    @Override
    public Map<String, Object> formatAttributes() {
      return formatAttributes;
    }

    @JsonAnyGetter
    public Map<String, Object> formatSpecificAttributes() {
      return formatAttributes;
    }
  }

  public record AssetPage(
      List<SearchAssetView> items,
      @JsonInclude(JsonInclude.Include.ALWAYS) String continuationToken) {}

  public static final class InvalidSearchRequestException extends RuntimeException {
    public InvalidSearchRequestException(String message) {
      super(message);
    }
  }

  public static final class AssetNotFoundException extends RuntimeException {}

  public static final class UnsupportedAssetDeleteException extends RuntimeException {
    public UnsupportedAssetDeleteException(String message) {
      super(message);
    }
  }
}
