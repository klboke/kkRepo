package com.github.klboke.kkrepo.server.openvsx;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.klboke.kkrepo.cache.SharedCache;
import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.persistence.jdbc.api.ComponentDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.PersistenceHashes;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.ComponentRecord;
import com.github.klboke.kkrepo.protocol.openvsx.OpenVsxCoordinates;
import com.github.klboke.kkrepo.protocol.openvsx.OpenVsxPath;
import com.github.klboke.kkrepo.server.runtime.RepositoryExceptions;
import com.github.klboke.kkrepo.server.runtime.RepositoryResponse;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import com.github.klboke.kkrepo.server.raw.RawProxyService;
import java.io.IOException;
import java.io.InputStream;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/** Open VSX proxy reads backed by the shared durable asset/proxy cache. */
@Service
public class OpenVsxProxyService {
  private static final int MAX_METADATA_BYTES = 16 * 1024 * 1024;
  private static final int MAX_PROJECTED_VERSIONS = 100;
  private static final Set<String> EXTENSION_FIELDS = Set.of(
      "url", "allVersions", "allVersionsUrl", "allTargetPlatformVersions", "versionAlias",
      "downloads", "downloadSizes", "downloadCount", "reviewCount", "averageRating");

  private final RawProxyService proxy;
  private final ComponentDao components;
  private final OpenVsxMetadata metadata;
  private final ObjectMapper objectMapper;
  private final SharedCache sharedCache;
  private final long maxExtensionSize;
  private static final String REFRESH_ALL_NAMESPACE = "openvsx-refresh-all";
  private static final java.time.Duration REFRESH_ALL_TTL = java.time.Duration.ofSeconds(30);

  public OpenVsxProxyService(
      RawProxyService proxy,
      ComponentDao components,
      OpenVsxMetadata metadata,
      ObjectMapper objectMapper,
      SharedCache sharedCache,
      @Value("${kkrepo.openvsx.max-extension-size:268435456}") long maxExtensionSize) {
    this.proxy = proxy;
    this.components = components;
    this.metadata = metadata;
    this.objectMapper = objectMapper;
    this.sharedCache = sharedCache;
    this.maxExtensionSize = Math.max(1, maxExtensionSize);
  }

  public RepositoryResponse get(
      RepositoryRuntime runtime,
      OpenVsxPath path,
      OpenVsxQuery query,
      String baseUrl,
      String repository,
      boolean headOnly) {
    requireProxy(runtime);
    return switch (path.kind()) {
      case ROOT -> info(headOnly);
      case REGISTRY_VERSION -> metadata.json(
          metadata.registryVersion("kkrepo-openvsx-1", maxExtensionSize), headOnly);
      case NAMESPACE -> metadata.json(
          metadata.namespaceJson(path.namespace(),
              refreshAll(runtime).stream()
                  .filter(view -> view.namespace().equalsIgnoreCase(path.namespace()))
                  .toList(),
              baseUrl, repository), headOnly);
      case EXTENSION -> {
        List<OpenVsxExtensionView> views = refresh(runtime, path.namespace(), path.extension());
        OpenVsxExtensionView selected = metadata.latest(views, query.targetPlatform());
        if (selected == null) throw notFound(path.rawPath());
        yield metadata.json(
            metadata.extensionJson(baseUrl, repository, views, selected,
                query.targetPlatform()), headOnly);
      }
      case EXTENSION_VERSION, PLATFORM_VERSION -> {
        List<OpenVsxExtensionView> views = refresh(runtime, path.namespace(), path.extension());
        OpenVsxExtensionView selected = resolveVersion(runtime, views, path.namespace(),
            path.extension(), path.version(), path.targetPlatform());
        if (selected == null) throw notFound(path.rawPath());
        views = views(runtime, path.namespace(), path.extension());
        yield metadata.json(
            metadata.extensionJson(baseUrl, repository, views, selected,
                path.targetPlatform()), headOnly);
      }
      case PLATFORM_EXTENSION -> {
        List<OpenVsxExtensionView> views = refresh(runtime, path.namespace(), path.extension());
        OpenVsxExtensionView selected = metadata.latest(views, path.targetPlatform());
        if (selected == null) throw notFound(path.rawPath());
        yield metadata.json(
            metadata.extensionJson(baseUrl, repository, views, selected,
                path.targetPlatform()), headOnly);
      }
      case EXTENSION_VERSIONS, PLATFORM_VERSIONS -> metadata.json(
          metadata.versionsJson(baseUrl, repository,
              refresh(runtime, path.namespace(), path.extension()), query.offset(), query.size(),
              path.targetPlatform()),
          headOnly);
      case VERSION_REFERENCES, PLATFORM_VERSION_REFERENCES -> metadata.json(
          metadata.versionReferencesJson(baseUrl, repository,
              refresh(runtime, path.namespace(), path.extension()), query.offset(), query.size(),
              path.targetPlatform()),
          headOnly);
      case VSCODE_QUERY -> metadata.json(
          metadata.vscodeQueryJson(baseUrl, repository, refreshAll(runtime), query), headOnly);
      case SEARCH, QUERY -> {
        List<OpenVsxExtensionView> views = filter(refreshAll(runtime), query);
        List<OpenVsxExtensionView> latest = metadata.latestPerExtension(views);
        Object body = path.kind() == OpenVsxPath.Kind.SEARCH
            ? metadata.searchJson(baseUrl, repository, latest, query.offset(), query.size(),
                query.includeAllVersions(), views)
            : metadata.queryJson(baseUrl, repository, views, query.offset(), query.size(), views);
        yield metadata.json(body, headOnly);
      }
      case VSCODE_LATEST -> {
        List<OpenVsxExtensionView> views = refresh(runtime, path.namespace(), path.extension());
        Map<String, Object> latest = metadata.vscodeLatestJson(baseUrl, repository, views);
        if (latest == null) throw notFound(path.rawPath());
        yield metadata.json(latest, headOnly);
      }
      case REVIEWS -> metadata.json(
          Map.of("reviews", List.of(), "offset", 0, "totalSize", 0), headOnly);
      case FILE, PLATFORM_FILE -> {
        OpenVsxExtensionView view = requireView(runtime, path.namespace(), path.extension(),
            path.version(), path.targetPlatform());
        String member = path.filePath();
        if (member == null || member.isBlank() || member.equals(view.fileName())) {
          yield fetchVsix(runtime, view, headOnly);
        }
        yield fetchMember(runtime, view, member, headOnly);
      }
      case VSCODE_VSPACKAGE -> fetchVsix(runtime,
          requireView(runtime, path.namespace(), path.extension(), path.version(),
              query.targetPlatform()), headOnly);
      case VSCODE_ASSET -> {
        OpenVsxExtensionView view = requireView(runtime, path.namespace(), path.extension(),
            path.version(), query.targetPlatform());
        if (isVsixPackageAsset(path.assetType())) {
          yield fetchVsix(runtime, view, headOnly);
        }
        yield fetchMember(runtime, view, assetMember(path.assetType(), view), headOnly);
      }
      case VSCODE_UNPKG -> {
        OpenVsxExtensionView view = requireView(runtime, path.namespace(), path.extension(),
            path.version(), query.targetPlatform());
        yield fetchMember(runtime, view, path.filePath(), headOnly);
      }
      default -> throw notFound(path.rawPath());
    };
  }

  private List<OpenVsxExtensionView> refreshAll(RepositoryRuntime runtime) {
    String cacheKey = Long.toString(runtime.id());
    try {
      if (sharedCache.getString(REFRESH_ALL_NAMESPACE, cacheKey).isPresent()) {
        return views(runtime);
      }
    } catch (RuntimeException ignored) {
      // A cache outage must only cost performance, not correctness.
    }
    Set<String> seen = new HashSet<>();
    for (ComponentRecord component : components.listByRepositoryId(runtime.id())) {
      if (component.format() != RepositoryFormat.OPENVSX
          || component.namespace() == null || component.namespace().isBlank()
          || component.name() == null || component.name().isBlank()) {
        continue;
      }
      if (!seen.add(component.namespace() + "\u0000" + component.name())) continue;
      try {
        refresh(runtime, component.namespace(), component.name());
      } catch (RepositoryExceptions.NotFoundException | RepositoryExceptions.BadUpstreamException e) {
        // One broken upstream extension must not hide the other already-known extensions.
      }
    }
    try {
      sharedCache.putString(REFRESH_ALL_NAMESPACE, cacheKey, "1", REFRESH_ALL_TTL);
    } catch (RuntimeException ignored) {
      // Performance hint only.
    }
    return views(runtime);
  }

  List<OpenVsxExtensionView> extensionViews(
      RepositoryRuntime runtime, String namespace, String name) {
    return refresh(runtime, namespace, name);
  }

  /**
   * Resolves one explicit version through its own upstream metadata, like a direct proxy read.
   * Group reads reuse this so the first group request for a historical version does not serve a
   * synthetic projection of a different version.
   */
  public List<OpenVsxExtensionView> resolveVersionViews(
      RepositoryRuntime runtime, String namespace, String name, String version,
      String targetPlatform) {
    List<OpenVsxExtensionView> views = refresh(runtime, namespace, name);
    resolveVersion(runtime, views, namespace, name, version, targetPlatform);
    return views(runtime, namespace, name);
  }

  /** The upstream publisher of one version metadata document, if it names one. */
  private static String upstreamPublisher(Map<String, Object> metadata) {
    if (metadata.get("publishedBy") instanceof Map<?, ?> publishedBy) {
      return string(publishedBy.get("loginName"), null);
    }
    return null;
  }

  List<OpenVsxExtensionView> allViews(RepositoryRuntime runtime) {
    return refreshAll(runtime);
  }

  public RepositoryResponse getItem(
      RepositoryRuntime runtime,
      String namespace,
      String extension,
      OpenVsxQuery query,
      String baseUrl,
      String repository,
      boolean headOnly) {
    requireProxy(runtime);
    List<OpenVsxExtensionView> views = refresh(runtime, namespace, extension);
    OpenVsxExtensionView selected = metadata.latest(views, query.targetPlatform());
    if (selected == null) {
      throw notFound(namespace + "/" + extension);
    }
    return metadata.json(metadata.itemJson(baseUrl, repository, selected), headOnly);
  }

  private List<OpenVsxExtensionView> refresh(
      RepositoryRuntime runtime, String namespace, String extension) {
    String remoteBase = remoteBase(runtime);
    String metadataPath = metadataCachePath(namespace, extension);
    Map<String, Object> latest = fetchJson(runtime, metadataPath,
        remoteBase + "api/" + namespace + "/" + extension);
    // Requests may use any case; keep one set of rows under the upstream spelling.
    String publisher = spelling(latest.get("namespace"), namespace);
    String name = spelling(latest.get("name"), extension);

    Map<String, Map<String, Object>> versions = new LinkedHashMap<>();
    Map<String, Object> page = fetchOptionalJson(runtime, metadataPath + "/-/versions",
        remoteBase + "api/v2/-/query?namespaceName=" + encodePathSegments(publisher)
            + "&extensionName=" + encodePathSegments(name)
            + "&includeAllVersions=true&size=" + MAX_PROJECTED_VERSIONS);
    if (page.get("extensions") instanceof List<?> entries) {
      for (Object entry : entries) {
        if (!(entry instanceof Map<?, ?> map)
            || !publisher.equalsIgnoreCase(string(map.get("namespace"), null))
            || !name.equalsIgnoreCase(string(map.get("name"), null))) {
          continue;
        }
        Map<String, Object> version = new LinkedHashMap<>();
        map.forEach((key, value) -> version.put(String.valueOf(key), value));
        versions.putIfAbsent(versionKey(version), version);
        if (versions.size() >= MAX_PROJECTED_VERSIONS) break;
      }
    }
    boolean listed = !versions.isEmpty();
    versions.putIfAbsent(versionKey(latest), latest);
    versions.values().forEach(version -> project(runtime, publisher, name, version, null));

    if (!listed) {
      projectVersionNames(runtime, publisher, name, latest);
    } else if (page.get("totalSize") instanceof Number total
        && total.longValue() > versions.size()) {
      projectLatestReleases(runtime, publisher, name, latest, versions.keySet());
    }
    return views(runtime, publisher, name);
  }

  /** Upstreams without the version query only name their versions in the latest metadata. */
  private void projectVersionNames(
      RepositoryRuntime runtime, String namespace, String extension, Map<String, Object> latest) {
    if (!(latest.get("allVersions") instanceof Map<?, ?> map)) return;
    int projected = 0;
    for (Object key : map.keySet()) {
      if (projected++ >= MAX_PROJECTED_VERSIONS) break;
      String version = key.toString();
      if (!OpenVsxCoordinates.validVersion(version) || OpenVsxMetadata.versionAlias(version)
          || version.equals(latest.get("version"))) {
        continue;
      }
      projectSynthetic(runtime, namespace, extension, latest, version,
          string(latest.get("targetPlatform"), null), version.contains("-"));
    }
  }

  /**
   * Frequent pre-releases can fill the whole version page. The latest release of each platform is
   * what an editor installs by default, so it is taken from the upstream gallery in that case.
   */
  private void projectLatestReleases(
      RepositoryRuntime runtime, String namespace, String extension, Map<String, Object> latest,
      Set<String> known) {
    Map<String, Object> gallery = fetchOptionalJson(runtime,
        metadataCachePath(namespace, extension) + "/-/latest",
        remoteBase(runtime) + "vscode/gallery/" + namespace + "/" + extension + "/latest");
    if (!(gallery.get("versions") instanceof List<?> entries)) return;
    for (Object entry : entries) {
      if (!(entry instanceof Map<?, ?> map)) continue;
      String version = string(map.get("version"), null);
      String platform = string(map.get("targetPlatform"), null);
      if (!OpenVsxCoordinates.validVersion(version)
          || known.contains(OpenVsxComponentFactory.versionKey(version, platform))) {
        continue;
      }
      projectSynthetic(runtime, namespace, extension, latest, version, platform,
          "true".equals(property(map, "Microsoft.VisualStudio.Code.PreRelease")));
    }
  }

  private static String property(Map<?, ?> galleryVersion, String key) {
    if (galleryVersion.get("properties") instanceof List<?> properties) {
      for (Object property : properties) {
        if (property instanceof Map<?, ?> map && key.equals(map.get("key"))) {
          return string(map.get("value"), null);
        }
      }
    }
    return null;
  }

  private static String versionKey(Map<String, Object> metadata) {
    return OpenVsxComponentFactory.versionKey(
        string(metadata.get("version"), ""), string(metadata.get("targetPlatform"), null));
  }

  private static String spelling(Object upstream, String requested) {
    return requested.equalsIgnoreCase(string(upstream, null)) ? upstream.toString() : requested;
  }

  private void projectSynthetic(
      RepositoryRuntime runtime,
      String namespace,
      String extension,
      Map<String, Object> latest,
      String version,
      String targetPlatform,
      boolean prerelease) {
    Map<String, Object> synthetic = new LinkedHashMap<>(latest);
    synthetic.put("version", version);
    synthetic.remove("files");
    synthetic.put("targetPlatform", targetPlatform);
    synthetic.put("preRelease", prerelease);
    project(runtime, namespace, extension, synthetic, version, false);
  }

  /**
   * Finds one version with its own upstream metadata. The version list is bounded and an upstream
   * may only name versions, so a missing platform or version is looked up before giving up.
   */
  private OpenVsxExtensionView resolveVersion(
      RepositoryRuntime runtime, List<OpenVsxExtensionView> views, String namespace, String name,
      String version, String targetPlatform) {
    OpenVsxExtensionView view = metadata.findVersion(views, version, targetPlatform);
    if (OpenVsxMetadata.versionAlias(version)) return view;
    boolean exact = view != null && (targetPlatform == null || targetPlatform.isBlank()
        || view.versionKey().equals(
            OpenVsxComponentFactory.versionKey(version, targetPlatform)));
    if (exact && isAuthoritative(runtime, view)) return view;
    try {
      fetchVersionMetadata(runtime,
          view == null ? namespace : view.namespace(), view == null ? name : view.name(), version,
          targetPlatform == null && view != null ? view.targetPlatform() : targetPlatform);
    } catch (RepositoryExceptions.NotFoundException missing) {
      return view;
    } catch (RepositoryExceptions.BadUpstreamException unavailable) {
      // An outage must not hide the already known universal package of this version.
      if (view == null || exact) throw unavailable;
      return view;
    }
    return metadata.findVersion(views(runtime, namespace, name), version, targetPlatform);
  }

  private void project(
      RepositoryRuntime runtime,
      String namespace,
      String extension,
      Map<String, Object> metadata,
      String fallbackVersion) {
    project(runtime, namespace, extension, metadata, fallbackVersion, true);
  }

  private void project(
      RepositoryRuntime runtime,
      String namespace,
      String extension,
      Map<String, Object> metadata,
      String fallbackVersion,
      boolean authoritative) {
    String version = string(metadata.get("version"), fallbackVersion);
    if (!OpenVsxCoordinates.validVersion(version)) return;
    String targetPlatform = string(metadata.get("targetPlatform"), null);
    if (!OpenVsxCoordinates.validTargetPlatform(targetPlatform)
        || targetPlatform == null || targetPlatform.isBlank()) {
      targetPlatform = null;
    }
    String fileName = fileName(namespace, extension, version, targetPlatform);
    Object files = metadata.get("files");
    String remoteFile = null;
    if (files instanceof Map<?, ?> map) {
      Object download = map.get("download");
      if (download != null) {
        remoteFile = download.toString();
        int slash = remoteFile.lastIndexOf('/');
        if (slash >= 0 && slash + 1 < remoteFile.length()) {
          String candidate = remoteFile.substring(slash + 1);
          if (safeFileName(candidate)) fileName = candidate;
        }
      }
    }
    if (!authoritative) {
      remoteFile = null;
    }
    String path = OpenVsxComponentFactory.storagePath(
        namespace, extension, version, targetPlatform, fileName);
    String versionKey = OpenVsxComponentFactory.versionKey(version, targetPlatform);
    Map<String, Object> attributes = new LinkedHashMap<>();
    attributes.put("openvsxNamespace", namespace);
    attributes.put("openvsxExtension", extension);
    attributes.put("openvsxVersion", version);
    attributes.put("openvsxTargetPlatform", targetPlatform);
    attributes.put("openvsxPrerelease", Boolean.TRUE.equals(metadata.get("preRelease"))
        || version.contains("-"));
    attributes.put("openvsxFileName", fileName);
    attributes.put("openvsxPath", path);
    attributes.put("openvsxPackageJson", versionFields(metadata));
    attributes.put("openvsxTimestamp", string(metadata.get("timestamp"), Instant.EPOCH.toString()));
    attributes.put("openvsxSize", 0L);
    attributes.put("openvsxDisplayName", string(metadata.get("displayName"), null));
    attributes.put("openvsxDescription", string(metadata.get("description"), null));
    // Preserve the upstream identity: the publisher and the verification status are the
    // upstream's, they are never derived from the proxied namespace.
    attributes.put("openvsxPublisher",
        string(upstreamPublisher(metadata), string(namespace, null)));
    attributes.put("openvsxVerified", Boolean.TRUE.equals(metadata.get("verified")));
    attributes.put("cacheSource", "proxy");
    if (authoritative) attributes.put("openvsxAuthoritative", true);
    Map<String, String> recordedFiles = proxyFiles(metadata);
    if (!recordedFiles.isEmpty()) attributes.put("openvsxFiles", recordedFiles);
    if (remoteFile != null) attributes.put("openvsxRemoteFile", remoteFile);
    byte[] coordinateHash = PersistenceHashes.componentCoordinateHash(namespace,
        OpenVsxCoordinates.normalizeName(extension), versionKey);
    Optional<ComponentRecord> existing = components.findByCoordinateHash(
        runtime.id(), coordinateHash);
    if (existing.isPresent()) {
      Map<String, Object> previous = existing.get().attributes() == null
          ? Map.of() : existing.get().attributes();
      if (!authoritative && Boolean.TRUE.equals(previous.get("openvsxAuthoritative"))) {
        return;
      }
      if (sameAttributes(previous, attributes)) return;
    }
    ComponentRecord component = new ComponentRecord(
        null, runtime.id(), RepositoryFormat.OPENVSX, namespace,
        OpenVsxCoordinates.normalizeName(extension), versionKey,
        OpenVsxComponentFactory.KIND, coordinateHash,
        java.util.Collections.unmodifiableMap(attributes), Instant.now());
    if (existing.isPresent()) {
      // The upsert only touches an existing row, it never replaces its attributes.
      components.updateAttributes(existing.get().id(), component.attributes(), Instant.now());
    } else {
      components.upsertReturningId(component);
    }
  }

  /**
   * Drops the fields that describe the whole extension or change with every download. They would
   * rewrite unchanged versions, and the download maps would send clients past the proxy.
   */
  private static Map<String, Object> versionFields(Map<String, Object> metadata) {
    Map<String, Object> fields = new LinkedHashMap<>(metadata);
    fields.keySet().removeAll(EXTENSION_FIELDS);
    return fields;
  }

  private static Map<String, String> proxyFiles(Map<String, Object> metadata) {
    Object raw = metadata.get("files");
    if (!(raw instanceof Map<?, ?> files)) return Map.of();
    Map<String, String> recorded = new LinkedHashMap<>();
    for (String key : List.of("manifest", "icon", "readme", "license", "changelog")) {
      Object value = files.get(key);
      if (!(value instanceof String url)) continue;
      int marker = url.indexOf("/file/");
      if (marker < 0) continue;
      String member = url.substring(marker + "/file/".length());
      if (!member.isBlank()) recorded.put(key, member);
    }
    return recorded.isEmpty() ? Map.of() : Map.copyOf(recorded);
  }

  private boolean sameAttributes(Map<String, Object> left, Map<String, Object> right) {
    try {
      return objectMapper.writeValueAsString(canonical(left))
          .equals(objectMapper.writeValueAsString(canonical(right)));
    } catch (IOException error) {
      return false;
    }
  }

  private static Object canonical(Object value) {
    if (value instanceof Map<?, ?> map) {
      java.util.TreeMap<String, Object> sorted = new java.util.TreeMap<>();
      map.forEach((key, item) -> sorted.put(String.valueOf(key), canonical(item)));
      return sorted;
    }
    if (value instanceof List<?> list) {
      List<Object> copy = new ArrayList<>(list.size());
      for (Object item : list) copy.add(canonical(item));
      return copy;
    }
    return value;
  }

  private RepositoryResponse fetchVsix(
      RepositoryRuntime runtime, OpenVsxExtensionView view, boolean headOnly) {
    view = ensureVersionProjected(runtime, view);
    String remote = string(attributes(runtime, view).get("openvsxRemoteFile"), null);
    if (remote == null || remote.isBlank()) {
      remote = remoteBase(runtime) + "api/" + view.namespace() + "/" + view.name() + "/"
          + view.version() + "/file/" + view.fileName();
    }
    ComponentRecord component = component(runtime, view);
    return proxy.getPinnedAssetFromUrlWithComponent(
        runtime, view.storagePath(), remote, component, headOnly);
  }

  private RepositoryResponse fetchMember(
      RepositoryRuntime runtime, OpenVsxExtensionView view, String member, boolean headOnly) {
    if (member == null || member.isBlank() || member.endsWith("/")) {
      throw new RepositoryExceptions.NotFoundException(member);
    }
    view = ensureVersionProjected(runtime, view);
    // Each target platform is a separate archive with its own members.
    String version = (view.universal() ? "" : view.targetPlatform() + "/") + view.version();
    String remote = remoteBase(runtime) + "api/" + view.namespace() + "/" + view.name() + "/"
        + version + "/file/" + encodePathSegments(member);
    String cachePath = ".openvsx/files/" + view.namespace() + "/" + view.name() + "/"
        + version + "/" + member;
    return proxy.getPinnedAssetFromUrlUnindexed(runtime, cachePath, remote, headOnly);
  }

  private OpenVsxExtensionView ensureVersionProjected(
      RepositoryRuntime runtime, OpenVsxExtensionView view) {
    if (isAuthoritative(runtime, view)) return view;
    fetchVersionMetadata(runtime, view.namespace(), view.name(), view.version(),
        view.targetPlatform());
    return views(runtime, view.namespace(), view.name()).stream()
        .filter(candidate -> candidate.versionKey().equals(view.versionKey()))
        .findFirst()
        .orElse(view);
  }

  private boolean isAuthoritative(RepositoryRuntime runtime, OpenVsxExtensionView view) {
    Map<String, Object> attributes = attributes(runtime, view);
    return attributes.get("openvsxRemoteFile") != null
        || Boolean.TRUE.equals(attributes.get("openvsxAuthoritative"));
  }

  private void fetchVersionMetadata(
      RepositoryRuntime runtime, String namespace, String name, String version,
      String targetPlatform) {
    String platform = targetPlatform == null || targetPlatform.isBlank()
        || "universal".equals(targetPlatform) ? null : targetPlatform;
    String cachePath = metadataCachePath(namespace, name)
        + (platform == null ? "" : "/" + platform) + "/" + version;
    String remoteUrl = remoteBase(runtime) + "api/" + namespace + "/" + name + "/"
        + (platform == null ? "" : platform + "/") + version;
    Map<String, Object> metadata = fetchJson(runtime, cachePath, remoteUrl);
    project(runtime, namespace, name, metadata, version, true);
  }

  private Map<String, Object> attributes(
      RepositoryRuntime runtime, OpenVsxExtensionView view) {
    return components.findByCoordinateHash(runtime.id(), PersistenceHashes.componentCoordinateHash(
            view.namespace(), OpenVsxCoordinates.normalizeName(view.name()), view.versionKey()))
        .map(ComponentRecord::attributes)
        .orElse(Map.of());
  }

  private ComponentRecord component(RepositoryRuntime runtime, OpenVsxExtensionView view) {
    Map<String, Object> attributes = attributes(runtime, view);
    String remote = string(attributes.get("openvsxRemoteFile"), null);
    Map<String, Object> updated = new LinkedHashMap<>(attributes);
    if (remote != null) updated.put("openvsxRemoteFile", remote);
    return new ComponentRecord(
        null, runtime.id(), RepositoryFormat.OPENVSX, view.namespace(),
        OpenVsxCoordinates.normalizeName(view.name()), view.versionKey(),
        OpenVsxComponentFactory.KIND,
        PersistenceHashes.componentCoordinateHash(view.namespace(),
            OpenVsxCoordinates.normalizeName(view.name()), view.versionKey()),
        java.util.Collections.unmodifiableMap(updated), Instant.now());
  }

  private OpenVsxExtensionView requireView(
      RepositoryRuntime runtime, String namespace, String name, String version,
      String targetPlatform) {
    List<OpenVsxExtensionView> views = refresh(runtime, namespace, name);
    OpenVsxExtensionView view = version == null
        ? metadata.latest(views, targetPlatform)
        : resolveVersion(runtime, views, namespace, name, version, targetPlatform);
    if (view == null) throw notFound(namespace + "/" + name + "/" + version);
    return view;
  }

  private List<OpenVsxExtensionView> views(RepositoryRuntime runtime) {
    return components.listByRepositoryId(runtime.id()).stream()
        .filter(component -> component.format() == RepositoryFormat.OPENVSX)
        .map(OpenVsxExtensionView::fromComponent)
        .toList();
  }

  private List<OpenVsxExtensionView> views(
      RepositoryRuntime runtime, String namespace, String name) {
    return components.listByName(runtime.id(), OpenVsxCoordinates.normalizeName(name)).stream()
        .filter(component -> component.format() == RepositoryFormat.OPENVSX)
        .filter(component -> component.namespace() != null
            && component.namespace().equalsIgnoreCase(namespace))
        .map(OpenVsxExtensionView::fromComponent)
        .toList();
  }

  private List<OpenVsxExtensionView> filter(
      List<OpenVsxExtensionView> views, OpenVsxQuery query) {
    return OpenVsxFilters.apply(views, query);
  }

  private Map<String, Object> fetchJson(
      RepositoryRuntime runtime, String cachePath, String remoteUrl) {
    RepositoryResponse response = proxy.getMetadataFromUrlHidden(runtime, cachePath, remoteUrl, false);
    try (InputStream body = response.body()) {
      if (body == null) throw new RepositoryExceptions.NotFoundException(cachePath);
      byte[] bytes = body.readNBytes(MAX_METADATA_BYTES + 1);
      if (bytes.length > MAX_METADATA_BYTES) {
        throw new RepositoryExceptions.BadUpstreamException("Open VSX metadata is too large");
      }
      return objectMapper.readValue(bytes, new TypeReference<LinkedHashMap<String, Object>>() {});
    } catch (IOException error) {
      throw new RepositoryExceptions.BadUpstreamException("Invalid Open VSX upstream metadata", error);
    }
  }

  private Map<String, Object> fetchOptionalJson(
      RepositoryRuntime runtime, String cachePath, String remoteUrl) {
    try {
      return fetchJson(runtime, cachePath, remoteUrl);
    } catch (RepositoryExceptions.NotFoundException
        | RepositoryExceptions.BadUpstreamException unavailable) {
      return Map.of();
    }
  }

  private static String metadataCachePath(String namespace, String extension) {
    return ".openvsx/meta/" + namespace + "/" + OpenVsxCoordinates.normalizeName(extension);
  }

  private static String remoteBase(RepositoryRuntime runtime) {
    String base = runtime.proxyRemoteUrl();
    if (base == null || base.isBlank()) {
      throw new RepositoryExceptions.BadUpstreamException("Open VSX proxy has no remote URL");
    }
    return base.endsWith("/") ? base : base + "/";
  }

  private static String fileName(
      String namespace, String name, String version, String targetPlatform) {
    return namespace + "." + name + "-" + version
        + (targetPlatform == null || targetPlatform.isBlank() || "universal".equals(targetPlatform)
            ? "" : "-" + targetPlatform)
        + ".vsix";
  }

  private static String encodePathSegments(String value) {
    return java.util.Arrays.stream(value.split("/", -1))
        .map(segment -> java.net.URLEncoder.encode(segment, java.nio.charset.StandardCharsets.UTF_8)
            .replace("+", "%20"))
        .collect(java.util.stream.Collectors.joining("/"));
  }

  private static boolean safeFileName(String value) {
    if (value == null || value.isBlank() || value.length() > 255
        || value.equals(".") || value.equals("..")
        || value.indexOf('/') >= 0 || value.indexOf('\\') >= 0) {
      return false;
    }
    return value.codePoints().noneMatch(ch -> ch < 0x20 || ch == 0x7f);
  }

  private static boolean isVsixPackageAsset(String assetType) {
    return "Microsoft.VisualStudio.Services.VSIXPackage".equals(assetType);
  }

  private static String memberOr(OpenVsxExtensionView view, String key, String fallback) {
    String member = view.files() == null ? null : view.files().get(key);
    return member != null && !member.isBlank() ? member : fallback;
  }

  private static String assetMember(String assetType, OpenVsxExtensionView view) {
    if (assetType == null) return "";
    return switch (assetType) {
      case "Microsoft.VisualStudio.Services.Icons.Default" -> memberOr(view, "icon",
          stringOr(view.packageJson().get("icon"), "extension/icon.png"));
      case "Microsoft.VisualStudio.Services.Content.Details" -> memberOr(
          view, "readme", "extension/README.md");
      case "Microsoft.VisualStudio.Services.Content.Changelog" -> memberOr(
          view, "changelog", "extension/CHANGELOG.md");
      case "Microsoft.VisualStudio.Code.Manifest" -> memberOr(
          view, "manifest", "extension/package.json");
      case "Microsoft.VisualStudio.Services.Content.License" -> memberOr(
          view, "license", "extension/LICENSE");
      case "Microsoft.VisualStudio.Services.VsixManifest" -> "extension.vsixmanifest";
      case "Microsoft.VisualStudio.Services.VsixSignature" -> "extension.vsixsignature";
      default -> "";
    };
  }

  private static String stringOr(Object value, String fallback) {
    return value == null || value.toString().isBlank() ? fallback : value.toString();
  }

  private static String string(Object value, String fallback) {
    return value == null || value.toString().isBlank() ? fallback : value.toString();
  }

  private static RepositoryResponse info(boolean headOnly) {
    byte[] bytes = "Open VSX proxy repository\n".getBytes(java.nio.charset.StandardCharsets.UTF_8);
    if (headOnly) return RepositoryResponse.noBody(200, bytes.length, "text/plain", null, null);
    return RepositoryResponse.ok(new java.io.ByteArrayInputStream(bytes), bytes.length, "text/plain",
        null, null);
  }

  private static RepositoryExceptions.NotFoundException notFound(String path) {
    return new RepositoryExceptions.NotFoundException(path);
  }

  private static void requireProxy(RepositoryRuntime runtime) {
    if (!runtime.isProxy()) {
      throw new RepositoryExceptions.MethodNotAllowed(
          "Open VSX proxy reads are only available on proxy repositories");
    }
    if (!runtime.online()) {
      throw new RepositoryExceptions.BadUpstreamException("Repository is offline");
    }
  }
}
