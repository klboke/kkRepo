package com.github.klboke.kkrepo.server.openvsx;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.klboke.kkrepo.protocol.openvsx.OpenVsxVersions;
import com.github.klboke.kkrepo.server.runtime.RepositoryResponse;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;

/** Builds Open VSX registry JSON from the durable component projection. */
@Component
final class OpenVsxMetadata {
  private static final String LATEST = "latest";
  private static final String PRE_RELEASE = "pre-release";

  private final ObjectMapper objectMapper;

  OpenVsxMetadata(ObjectMapper objectMapper) {
    this.objectMapper = objectMapper;
  }

  RepositoryResponse json(Object value, boolean headOnly) {
    byte[] bytes;
    try {
      bytes = objectMapper.writeValueAsBytes(value);
    } catch (IOException error) {
      throw new IllegalStateException("Failed to serialize Open VSX metadata", error);
    }
    String etag = sha256(bytes);
    if (headOnly) {
      return RepositoryResponse.noBody(200, bytes.length, "application/json", etag, null);
    }
    return RepositoryResponse.ok(new ByteArrayInputStream(bytes), bytes.length, "application/json",
        etag, null);
  }

  Map<String, Object> registryVersion(String version, long maxExtensionSize) {
    Map<String, Object> body = new LinkedHashMap<>();
    body.put("version", version);
    body.put("maxExtensionSize", maxExtensionSize);
    return body;
  }

  Map<String, Object> namespaceJson(String namespace, List<OpenVsxExtensionView> extensions,
      String baseUrl, String repository) {
    Map<String, Object> body = new LinkedHashMap<>();
    body.put("name", namespace);
    // Open VSX derives verification from the publisher: a namespace is verified only when some
    // extension of it carries upstream (or recorded) verification evidence.
    body.put("verified", extensions.stream().anyMatch(OpenVsxExtensionView::verified));
    Map<String, Object> extensionUrls = new LinkedHashMap<>();
    extensions.stream()
        .collect(java.util.stream.Collectors.toMap(
            OpenVsxExtensionView::name, view -> extensionUrl(baseUrl, repository, view),
            (left, right) -> left, LinkedHashMap::new))
        .forEach(extensionUrls::put);
    body.put("extensions", extensionUrls);
    return body;
  }

  Map<String, Object> extensionJson(
      String baseUrl,
      String repository,
      List<OpenVsxExtensionView> allVersions,
      OpenVsxExtensionView selected,
      String targetPlatform) {
    if (selected == null) return null;
    // Historical version links are scoped to the requested target platform (the exact build or
    // its universal package), so a pinned download never crosses platforms.
    List<OpenVsxExtensionView> scopedVersions = scoped(allVersions, targetPlatform);
    Map<String, Object> body = new LinkedHashMap<>(selected.packageFields());
    for (String key : List.of("dependencies", "bundledExtensions")) {
      if (body.get(key) instanceof List<?> references) {
        body.put(key, localReferences(baseUrl, repository, references));
      }
    }
    body.put("namespace", selected.namespace());
    body.put("name", selected.name());
    body.put("namespaceDisplayName", selected.namespace());
    body.put("namespaceUrl", baseUrl + "/" + repository + "/api/" + selected.namespace());
    body.put("reviewsUrl", baseUrl + "/" + repository + "/api/" + selected.namespace() + "/"
        + selected.name() + "/reviews");
    body.put("version", selected.version());
    body.put("targetPlatform", platform(selected));
    body.put("preRelease", selected.prerelease());
    String publisher = selected.publishedBy() == null || selected.publishedBy().isBlank()
        ? selected.namespace() : selected.publishedBy();
    body.put("publishedBy", Map.of(
        "loginName", publisher,
        "fullName", publisher));
    body.put("publishedWithTrustedPublishing", false);
    // Verification follows the publisher, like Open VSX: hosted publications have no
    // namespace-ownership evidence, a proxy preserves what its upstream reported.
    body.put("verified", selected.verified());
    body.put("timestamp", selected.timestamp().toString());
    body.put("downloadCount", 0);
    body.put("reviewCount", 0);
    body.put("averageRating", 0);
    body.put("files", files(baseUrl, repository, selected));
    body.put("allVersions", allVersionsMap(baseUrl, repository, scopedVersions));
    body.put("allVersionsUrl", baseUrl + "/" + repository + "/api/" + selected.namespace() + "/"
        + selected.name() + "/versions");
    body.put("versionAlias", aliases(scopedVersions));
    return body;
  }

  /** Points the extension references of upstream metadata at this repository. */
  private static List<Object> localReferences(
      String baseUrl, String repository, List<?> references) {
    List<Object> local = new ArrayList<>();
    for (Object reference : references) {
      if (reference instanceof Map<?, ?> map && map.containsKey("url")) {
        Map<Object, Object> copy = new LinkedHashMap<>(map);
        copy.put("url", baseUrl + "/" + repository + "/api/" + map.get("namespace") + "/"
            + map.get("extension"));
        local.add(copy);
      } else {
        local.add(reference);
      }
    }
    return local;
  }

  Map<String, Object> itemJson(
      String baseUrl, String repository, OpenVsxExtensionView view) {
    Map<String, Object> body = new LinkedHashMap<>();
    body.put("itemName", view.extensionId());
    body.put("publisher", view.namespace());
    body.put("publisherDisplayName", view.namespace());
    body.put("name", view.name());
    body.put("version", view.version());
    body.put("displayName", view.displayName() == null ? view.name() : view.displayName());
    body.put("description", view.description());
    body.put("lastUpdated", view.timestamp().toString());
    body.put("downloadCount", 0);
    String icon = files(baseUrl, repository, view).get("icon");
    if (icon != null) body.put("icon", icon);
    return body;
  }

  Map<String, Object> versionsJson(
      String baseUrl, String repository, List<OpenVsxExtensionView> allVersions, int offset,
      int size, String targetPlatform) {
    // A target-scoped listing reports only the versions that can serve that platform, filtered
    // before paging so offset and totalSize agree with the entries.
    List<OpenVsxExtensionView> ordered = ordered(scoped(allVersions, targetPlatform));
    int from = Math.max(0, Math.min(offset, ordered.size()));
    int to = Math.max(from, Math.min(ordered.size(), from + Math.max(0, size)));
    Map<String, Object> versions = new LinkedHashMap<>();
    for (OpenVsxExtensionView view : ordered.subList(from, to)) {
      versions.put(view.version(), versionUrl(baseUrl, repository, view));
    }
    Map<String, Object> body = new LinkedHashMap<>();
    body.put("offset", from);
    body.put("totalSize", ordered.size());
    body.put("versions", versions);
    return body;
  }

  Map<String, Object> searchJson(
      String baseUrl, String repository, List<OpenVsxExtensionView> latestVersions, int offset,
      int size, boolean includeAllVersions, List<OpenVsxExtensionView> allVersions) {
    List<OpenVsxExtensionView> ordered = latestVersions.stream()
        .sorted(Comparator.comparing(OpenVsxExtensionView::name,
            String.CASE_INSENSITIVE_ORDER))
        .toList();
    int from = Math.max(0, Math.min(offset, ordered.size()));
    int to = Math.max(from, Math.min(ordered.size(), from + Math.max(0, size)));
    List<Map<String, Object>> entries = new ArrayList<>();
    for (OpenVsxExtensionView view : ordered.subList(from, to)) {
      Map<String, Object> entry = new LinkedHashMap<>();
      entry.put("url", extensionUrl(baseUrl, repository, view));
      entry.put("files", files(baseUrl, repository, view));
      entry.put("name", view.name());
      entry.put("namespace", view.namespace());
      entry.put("version", view.version());
      entry.put("timestamp", view.timestamp().toString());
      entry.put("verified", view.verified());
      entry.put("displayName", view.displayName());
      entry.put("description", view.description());
      entry.put("downloadCount", 0);
      entry.put("reviewCount", 0);
      entry.put("averageRating", 0);
      entry.put("deprecated", false);
      if (includeAllVersions) {
        entry.put("allVersionsUrl", baseUrl + "/" + repository + "/api/" + view.namespace() + "/"
            + view.name() + "/version-references");
      }
      entries.add(entry);
    }
    Map<String, Object> body = new LinkedHashMap<>();
    body.put("offset", from);
    body.put("totalSize", ordered.size());
    body.put("extensions", entries);
    return body;
  }

  Map<String, Object> queryJson(
      String baseUrl, String repository, List<OpenVsxExtensionView> views, int offset, int size,
      List<OpenVsxExtensionView> allVersions) {
    int from = Math.max(0, Math.min(offset, views.size()));
    int to = Math.max(from, Math.min(views.size(), from + Math.max(0, size)));
    Map<String, List<OpenVsxExtensionView>> versionsByExtension = new LinkedHashMap<>();
    for (OpenVsxExtensionView version : allVersions) {
      versionsByExtension.computeIfAbsent(extensionKey(version), ignored -> new ArrayList<>())
          .add(version);
    }
    List<Map<String, Object>> extensions = new ArrayList<>();
    for (OpenVsxExtensionView view : views.subList(from, to)) {
      List<OpenVsxExtensionView> scoped = versionsByExtension.getOrDefault(
          extensionKey(view), List.of(view));
      Map<String, Object> json = extensionJson(baseUrl, repository, scoped, view, null);
      if (json != null) extensions.add(json);
    }
    Map<String, Object> body = new LinkedHashMap<>();
    body.put("offset", from);
    body.put("totalSize", views.size());
    body.put("extensions", extensions);
    return body;
  }

  private static String extensionKey(OpenVsxExtensionView view) {
    return view.namespace().toLowerCase(java.util.Locale.ROOT) + "\u0000"
        + view.name().toLowerCase(java.util.Locale.ROOT);
  }

  Map<String, Object> versionReferencesJson(
      String baseUrl, String repository, List<OpenVsxExtensionView> allVersions, int offset,
      int size, String targetPlatform) {
    List<OpenVsxExtensionView> ordered = ordered(scoped(allVersions, targetPlatform));
    int from = Math.max(0, Math.min(offset, ordered.size()));
    int to = Math.max(from, Math.min(ordered.size(), from + Math.max(0, size)));
    List<Map<String, Object>> references = new ArrayList<>();
    for (OpenVsxExtensionView view : ordered.subList(from, to)) {
      references.add(Map.of(
          "version", view.version(),
          "targetPlatform", platform(view),
          "url", versionUrl(baseUrl, repository, view),
          "timestamp", view.timestamp().toString()));
    }
    Map<String, Object> body = new LinkedHashMap<>();
    body.put("offset", from);
    body.put("totalSize", ordered.size());
    body.put("versions", references);
    return body;
  }

  /**
   * VS Code gallery query response. The filters select extensions by their latest version; each
   * selected extension then lists every version, or the latest one per target platform, because
   * the client itself picks the version its platform, engine and release channel can run.
   */
  Map<String, Object> vscodeQueryJson(
      String baseUrl, String repository, List<OpenVsxExtensionView> views, OpenVsxQuery query) {
    Map<String, List<OpenVsxExtensionView>> byExtension = new LinkedHashMap<>();
    for (OpenVsxExtensionView view : views) {
      byExtension.computeIfAbsent(extensionKey(view), ignored -> new ArrayList<>()).add(view);
    }
    List<List<OpenVsxExtensionView>> matching = byExtension.values().stream()
        // The target platform must be satisfiable by ANY version (a latest Linux build must not
        // hide a Windows build); the content filters (text, category, identity) stay pinned to
        // the latest version the client would install.
        .filter(versions -> {
          OpenVsxExtensionView latest = latest(versions, null);
          return latest != null
              && !OpenVsxFilters.apply(versions, query).isEmpty()
              && !OpenVsxFilters.apply(
                  List.of(latest), query.withTargetPlatform(null)).isEmpty();
        })
        .toList();
    int from = Math.max(0, Math.min(query.offset(), matching.size()));
    int to = Math.max(from, Math.min(matching.size(), from + Math.max(0, query.size())));
    List<Map<String, Object>> extensions = new ArrayList<>();
    for (List<OpenVsxExtensionView> versions : matching.subList(from, to)) {
      List<OpenVsxExtensionView> ordered = ordered(versions);
      extensions.add(galleryExtension(baseUrl, repository, versions,
          query.galleryAllVersions() ? ordered : firstPerPlatform(ordered)));
    }
    Map<String, Object> body = new LinkedHashMap<>();
    body.put("results", List.of(Map.of(
        "extensions", extensions,
        "resultMetadata", List.of(Map.of(
            "metadataType", "ResultCount",
            "metadataItems", List.of(Map.of("name", "TotalCount", "count", matching.size())))))));
    return body;
  }

  /**
   * Answer of {@code vscode/gallery/{publisher}/{name}/latest}: one gallery extension with the
   * latest release and the latest pre-release of each target platform.
   */
  Map<String, Object> vscodeLatestJson(
      String baseUrl, String repository, List<OpenVsxExtensionView> views) {
    if (views.isEmpty()) return null;
    List<OpenVsxExtensionView> ordered = ordered(views);
    List<OpenVsxExtensionView> latest = new ArrayList<>(
        firstPerPlatform(ordered.stream().filter(view -> !view.prerelease()).toList()));
    latest.addAll(firstPerPlatform(
        ordered.stream().filter(OpenVsxExtensionView::prerelease).toList()));
    return galleryExtension(baseUrl, repository, views, ordered(latest));
  }

  private static List<OpenVsxExtensionView> firstPerPlatform(List<OpenVsxExtensionView> ordered) {
    Map<String, OpenVsxExtensionView> latest = new LinkedHashMap<>();
    for (OpenVsxExtensionView view : ordered) {
      latest.putIfAbsent(view.universal() ? "" : view.targetPlatform(), view);
    }
    return List.copyOf(latest.values());
  }

  /** The VS Code client requires {@code extensionId}, {@code publisher} and {@code flags}. */
  private Map<String, Object> galleryExtension(
      String baseUrl, String repository, List<OpenVsxExtensionView> all,
      List<OpenVsxExtensionView> versions) {
    OpenVsxExtensionView latest = latest(all, null);
    if (latest == null) latest = versions.getFirst();
    Instant first = all.stream().map(OpenVsxExtensionView::timestamp)
        .min(Comparator.naturalOrder()).orElse(Instant.EPOCH);
    Instant last = all.stream().map(OpenVsxExtensionView::timestamp)
        .max(Comparator.naturalOrder()).orElse(Instant.EPOCH);
    Map<String, Object> packageJson = latest.packageJson();
    Map<String, Object> extension = new LinkedHashMap<>();
    extension.put("extensionId",
        OpenVsxExtensionView.galleryId(latest.namespace(), latest.name()));
    extension.put("extensionName", latest.name());
    extension.put("displayName",
        latest.displayName() == null ? latest.name() : latest.displayName());
    extension.put("shortDescription", latest.description());
    extension.put("publisherName", latest.namespace());
    extension.put("publisher", Map.of(
        "publisherId", OpenVsxExtensionView.publisherId(latest.namespace()),
        "publisherName", latest.namespace(),
        "displayName", latest.namespace()));
    extension.put("versions", versions.stream()
        .map(view -> galleryVersion(baseUrl, repository, view)).toList());
    extension.put("statistics", List.of(Map.of("statisticName", "install", "value", 0)));
    extension.put("tags",
        strings(packageJson.get(packageJson.containsKey("tags") ? "tags" : "keywords")));
    extension.put("releaseDate", first.toString());
    extension.put("publishedDate", first.toString());
    extension.put("lastUpdated", last.toString());
    extension.put("categories", OpenVsxFilters.categories(latest));
    extension.put("flags", Boolean.TRUE.equals(packageJson.get("preview")) ? "preview" : "");
    return extension;
  }

  private Map<String, Object> galleryVersion(
      String baseUrl, String repository, OpenVsxExtensionView view) {
    Map<String, Object> version = new LinkedHashMap<>();
    version.put("version", view.version());
    version.put("targetPlatform", platform(view));
    version.put("lastUpdated", view.timestamp().toString());
    // The client appends "/<asset type>?targetPlatform=<platform>" to these.
    String assetUri = baseUrl + "/" + repository + "/vscode/asset/" + view.namespace()
        + "/" + view.name() + "/" + view.version();
    version.put("assetUri", assetUri);
    version.put("fallbackAssetUri", assetUri);
    Map<String, String> links = files(baseUrl, repository, view);
    List<Map<String, Object>> assets = new ArrayList<>();
    addAsset(assets, "Microsoft.VisualStudio.Services.VSIXPackage", links.get("download"));
    addAsset(assets, "Microsoft.VisualStudio.Code.Manifest", links.get("manifest"));
    if (!view.files().isEmpty()) {
      addAsset(assets, "Microsoft.VisualStudio.Services.Content.Details", links.get("readme"));
      addAsset(assets, "Microsoft.VisualStudio.Services.Content.Changelog",
          links.get("changelog"));
      addAsset(assets, "Microsoft.VisualStudio.Services.Content.License", links.get("license"));
      addAsset(assets, "Microsoft.VisualStudio.Services.Icons.Default", links.get("icon"));
    }
    version.put("files", assets);
    Map<String, Object> packageJson = view.packageJson();
    List<Map<String, Object>> properties = new ArrayList<>();
    addProperty(properties, "Microsoft.VisualStudio.Code.Engine", engine(view));
    addProperty(properties, "Microsoft.VisualStudio.Code.ExtensionDependencies",
        extensionIds(packageJson, "extensionDependencies", "dependencies"));
    addProperty(properties, "Microsoft.VisualStudio.Code.ExtensionPack",
        extensionIds(packageJson, "extensionPack", "bundledExtensions"));
    Object source = packageJson.get("repository") instanceof Map<?, ?> map
        ? map.get("url") : packageJson.get("repository");
    addProperty(properties, "Microsoft.VisualStudio.Services.Links.Source",
        source == null ? null : source.toString());
    if (view.prerelease()) {
      addProperty(properties, "Microsoft.VisualStudio.Code.PreRelease", "true");
    }
    version.put("properties", properties);
    return version;
  }

  private static void addAsset(List<Map<String, Object>> assets, String type, String source) {
    if (source != null) assets.add(Map.of("assetType", type, "source", source));
  }

  private static void addProperty(
      List<Map<String, Object>> properties, String key, String value) {
    if (value != null && !value.isBlank()) properties.add(Map.of("key", key, "value", value));
  }

  /** Extension IDs from package.json, or from the reference lists of registry metadata. */
  private static String extensionIds(
      Map<String, Object> metadata, String packageKey, String registryKey) {
    if (metadata.get(packageKey) instanceof List<?>) {
      return String.join(",", strings(metadata.get(packageKey)));
    }
    List<String> ids = new ArrayList<>();
    if (metadata.get(registryKey) instanceof List<?> references) {
      for (Object reference : references) {
        if (reference instanceof Map<?, ?> map
            && map.get("namespace") != null && map.get("extension") != null) {
          ids.add(map.get("namespace") + "." + map.get("extension"));
        }
      }
    }
    return String.join(",", ids);
  }

  private static List<String> strings(Object value) {
    if (!(value instanceof List<?> list)) return List.of();
    return list.stream().filter(java.util.Objects::nonNull).map(Object::toString).toList();
  }

  static List<OpenVsxExtensionView> ordered(List<OpenVsxExtensionView> views) {
    return views.stream()
        .sorted(Comparator.comparing(OpenVsxExtensionView::version, OpenVsxVersions.DESCENDING)
            .thenComparing(view -> view.universal() ? "" : view.targetPlatform()))
        .toList();
  }

  OpenVsxExtensionView latest(List<OpenVsxExtensionView> views, String targetPlatform) {
    List<OpenVsxExtensionView> candidates;
    if (targetPlatform == null || targetPlatform.isBlank()) {
      candidates = views;
    } else {
      candidates = views.stream()
          .filter(view -> targetPlatform.equals(view.targetPlatform())
              || view.targetPlatform() == null || view.targetPlatform().isBlank()
              || "universal".equals(view.targetPlatform()))
          .toList();
      if (candidates.isEmpty()) return null;
    }
    if (candidates.isEmpty()) return null;
    final List<OpenVsxExtensionView> selectedCandidates = candidates;
    String latest = OpenVsxVersions.latest(
        selectedCandidates.stream().map(OpenVsxExtensionView::version).distinct().toList());
    if (latest == null) return null;
    final String selectedVersion = latest;
    return selectedCandidates.stream()
        .filter(view -> selectedVersion.equals(view.version()))
        .filter(view -> targetPlatform != null && targetPlatform.equals(view.targetPlatform()))
        .findFirst()
        .orElseGet(() -> selectedCandidates.stream()
            .filter(view -> selectedVersion.equals(view.version()))
            .filter(view -> view.targetPlatform() == null || view.targetPlatform().isBlank()
                || "universal".equals(view.targetPlatform()))
            .findFirst()
            .orElseGet(() -> selectedCandidates.stream()
                .filter(view -> selectedVersion.equals(view.version()))
                .findFirst().orElse(null)));
  }

  OpenVsxExtensionView findVersion(
      List<OpenVsxExtensionView> views, String version, String targetPlatform) {
    if (version == null || version.isBlank()) return null;
    // The aliases advertised as versionAlias are valid version segments.
    if (LATEST.equals(version)) return latest(views, targetPlatform);
    if (PRE_RELEASE.equals(version)) {
      List<OpenVsxExtensionView> newest = ordered(
          views.stream().filter(OpenVsxExtensionView::prerelease).toList());
      return newest.isEmpty() ? null
          : findVersion(newest, newest.getFirst().version(), targetPlatform);
    }
    List<OpenVsxExtensionView> matching = views.stream()
        .filter(view -> version.equals(view.version()))
        .toList();
    if (matching.isEmpty()) return null;
    if (targetPlatform == null || targetPlatform.isBlank()) {
      return matching.stream()
          .filter(view -> view.targetPlatform() == null || view.targetPlatform().isBlank()
              || "universal".equals(view.targetPlatform()))
          .findFirst()
          .orElse(matching.getFirst());
    }
    return matching.stream()
        .filter(view -> targetPlatform.equals(view.targetPlatform()))
        .findFirst()
        .orElseGet(() -> matching.stream()
            .filter(view -> view.targetPlatform() == null || view.targetPlatform().isBlank()
                || "universal".equals(view.targetPlatform()))
            .findFirst().orElse(null));
  }

  List<OpenVsxExtensionView> latestPerExtension(List<OpenVsxExtensionView> views) {
    Map<String, List<OpenVsxExtensionView>> byName = new LinkedHashMap<>();
    for (OpenVsxExtensionView view : views) {
      byName.computeIfAbsent(extensionKey(view), ignored -> new ArrayList<>())
          .add(view);
    }
    List<OpenVsxExtensionView> latest = new ArrayList<>();
    for (List<OpenVsxExtensionView> versions : byName.values()) {
      OpenVsxExtensionView selected = latest(versions, null);
      if (selected != null) latest.add(selected);
    }
    return latest;
  }

  static boolean versionAlias(String version) {
    return LATEST.equals(version) || PRE_RELEASE.equals(version);
  }

  private static String engine(OpenVsxExtensionView view) {
    Object engines = view.packageJson().get("engines");
    if (engines instanceof Map<?, ?> map) {
      Object vscode = map.get("vscode");
      if (vscode != null && !vscode.toString().isBlank()) return vscode.toString();
    }
    return null;
  }

  private static String platform(OpenVsxExtensionView view) {
    return view.universal() ? "universal" : view.targetPlatform();
  }

  private static String platformSegment(String targetPlatform) {
    return targetPlatform == null || targetPlatform.isBlank()
        || "universal".equals(targetPlatform) ? "" : targetPlatform + "/";
  }

  static String versionUrl(
      String baseUrl, String repository, OpenVsxExtensionView view) {
    return baseUrl + "/" + repository + "/api/" + view.namespace() + "/" + view.name() + "/"
        + platformSegment(view.targetPlatform()) + view.version();
  }

  private Map<String, String> files(
      String baseUrl, String repository, OpenVsxExtensionView view) {
    String root = versionUrl(baseUrl, repository, view) + "/file/";
    Map<String, String> files = new LinkedHashMap<>();
    files.put("download", root + view.fileName());
    Map<String, String> recorded = view.files();
    if (recorded != null && !recorded.isEmpty()) {
      // Use the exact archive members recorded at publication time and omit missing resources.
      putIfPresent(files, root, "manifest", recorded.get("manifest"));
      putIfPresent(files, root, "icon", recorded.get("icon"));
      putIfPresent(files, root, "readme", recorded.get("readme"));
      putIfPresent(files, root, "license", recorded.get("license"));
      putIfPresent(files, root, "changelog", recorded.get("changelog"));
      if (!files.containsKey("manifest")) files.put("manifest", root + "package.json");
    } else {
      // Legacy projections without recorded archive members keep the historical layout.
      files.put("manifest", root + "package.json");
      Object icon = view.packageJson().get("icon");
      if (icon != null && !icon.toString().isBlank()) {
        files.put("icon", root + "extension/" + icon);
      }
      files.put("readme", root + "extension/README.md");
      files.put("license", root + "extension/LICENSE");
      files.put("changelog", root + "extension/CHANGELOG.md");
    }
    return files;
  }

  private static void putIfPresent(
      Map<String, String> files, String root, String key, String member) {
    if (member != null && !member.isBlank()) files.put(key, root + member);
  }

  /**
   * Versions that can serve the requested target platform: the exact build wins over the
   * universal package of the same version. Without a target, one entry per version is kept (the
   * universal build when one exists). The filter runs before paging and counting.
   */
  static List<OpenVsxExtensionView> scoped(
      List<OpenVsxExtensionView> views, String targetPlatform) {
    if (targetPlatform == null || targetPlatform.isBlank()
        || "universal".equals(targetPlatform)) {
      Map<String, OpenVsxExtensionView> byVersion = new LinkedHashMap<>();
      // ordered() sorts the universal build of a version before its platform builds.
      for (OpenVsxExtensionView view : ordered(views)) {
        byVersion.putIfAbsent(view.version(), view);
      }
      return List.copyOf(byVersion.values());
    }
    Map<String, OpenVsxExtensionView> byVersion = new LinkedHashMap<>();
    for (OpenVsxExtensionView view : ordered(views)) {
      if (targetPlatform.equals(view.targetPlatform())) {
        byVersion.putIfAbsent(view.version(), view);
      }
    }
    for (OpenVsxExtensionView view : ordered(views)) {
      if (view.universal()) {
        byVersion.putIfAbsent(view.version(), view);
      }
    }
    return List.copyOf(ordered(List.copyOf(byVersion.values())));
  }

  private Map<String, String> allVersionsMap(
      String baseUrl, String repository, List<OpenVsxExtensionView> allVersions) {
    Map<String, String> versions = new LinkedHashMap<>();
    for (OpenVsxExtensionView view : ordered(allVersions)) {
      versions.put(view.version(), versionUrl(baseUrl, repository, view));
    }
    return versions;
  }

  private List<String> aliases(List<OpenVsxExtensionView> allVersions) {
    List<String> aliases = new ArrayList<>();
    String latest = OpenVsxVersions.latest(
        allVersions.stream().map(OpenVsxExtensionView::version).distinct().toList());
    if (latest != null) aliases.add(LATEST);
    if (allVersions.stream().anyMatch(OpenVsxExtensionView::prerelease)) {
      aliases.add(PRE_RELEASE);
    }
    return aliases;
  }

  private String extensionUrl(
      String baseUrl, String repository, OpenVsxExtensionView view) {
    return baseUrl + "/" + repository + "/api/" + view.namespace() + "/" + view.name();
  }

  private static String sha256(byte[] bytes) {
    try {
      return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    } catch (NoSuchAlgorithmException error) {
      throw new IllegalStateException(error);
    }
  }

  static String iso(Instant instant) {
    return instant == null ? Instant.EPOCH.toString() : instant.toString();
  }

  static byte[] utf8(String value) {
    return value.getBytes(StandardCharsets.UTF_8);
  }
}
