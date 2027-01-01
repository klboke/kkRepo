package com.github.klboke.kkrepo.server.openvsx;

import com.github.klboke.kkrepo.persistence.jdbc.api.model.ComponentRecord;
import com.github.klboke.kkrepo.protocol.openvsx.OpenVsxCoordinates;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

/** Read-side projection of one published extension version. */
record OpenVsxExtensionView(
    String namespace,
    String name,
    String version,
    String targetPlatform,
    boolean prerelease,
    String fileName,
    String displayName,
    String description,
    Map<String, Object> packageJson,
    Instant timestamp,
    String storagePath,
    long size,
    String sha1,
    String sha256,
    Map<String, String> files,
    String publishedBy,
    boolean verified) {

  OpenVsxExtensionView {
    files = files == null ? Map.of() : files;
  }

  OpenVsxExtensionView(
      String namespace,
      String name,
      String version,
      String targetPlatform,
      boolean prerelease,
      String fileName,
      String displayName,
      String description,
      Map<String, Object> packageJson,
      Instant timestamp,
      String storagePath,
      long size,
      String sha1,
      String sha256,
      Map<String, String> files) {
    this(namespace, name, version, targetPlatform, prerelease, fileName, displayName, description,
        packageJson, timestamp, storagePath, size, sha1, sha256, files, null, false);
  }

  OpenVsxExtensionView(
      String namespace,
      String name,
      String version,
      String targetPlatform,
      boolean prerelease,
      String fileName,
      String displayName,
      String description,
      Map<String, Object> packageJson,
      Instant timestamp,
      String storagePath,
      long size,
      String sha1,
      String sha256) {
    this(namespace, name, version, targetPlatform, prerelease, fileName, displayName, description,
        packageJson, timestamp, storagePath, size, sha1, sha256, Map.of());
  }

  @SuppressWarnings("unchecked")
  static OpenVsxExtensionView fromComponent(ComponentRecord component) {
    Map<String, Object> attributes = component.attributes() == null
        ? Map.of() : component.attributes();
    String version = string(attributes.get("openvsxVersion"), component.version());
    String targetPlatform = string(attributes.get("openvsxTargetPlatform"), null);
    Map<String, Object> packageJson = attributes.get("openvsxPackageJson") instanceof Map<?, ?> map
        ? (Map<String, Object>) map
        : Map.of();
    Instant timestamp;
    try {
      timestamp = Instant.parse(string(attributes.get("openvsxTimestamp"), Instant.EPOCH.toString()));
    } catch (RuntimeException ignored) {
      timestamp = component.lastUpdatedAt() == null ? Instant.EPOCH : component.lastUpdatedAt();
    }
    Map<String, String> files = Map.of();
    if (attributes.get("openvsxFiles") instanceof Map<?, ?> recorded) {
      Map<String, String> copy = new LinkedHashMap<>();
      recorded.forEach((key, value) -> {
        if (key != null && value != null) copy.put(key.toString(), value.toString());
      });
      files = Map.copyOf(copy);
    }
    return new OpenVsxExtensionView(
        component.namespace(),
        // The component name is normalized for lookups; clients expect the published spelling.
        string(attributes.get("openvsxExtension"), component.name()),
        version,
        targetPlatform,
        Boolean.TRUE.equals(attributes.get("openvsxPrerelease"))
            || version.contains("-"),
        string(attributes.get("openvsxFileName"), defaultFileName(
            component.namespace(), component.name(), version, targetPlatform)),
        string(attributes.get("openvsxDisplayName"),
            string(packageJson.get("displayName"), null)),
        string(attributes.get("openvsxDescription"),
            string(packageJson.get("description"), null)),
        packageJson,
        timestamp,
        string(attributes.get("openvsxPath"), null),
        longValue(attributes.get("openvsxSize")),
        string(attributes.get("openvsxSha1"), null),
        string(attributes.get("openvsxSha256"), null),
        files,
        string(attributes.get("openvsxPublisher"), null),
        Boolean.TRUE.equals(attributes.get("openvsxVerified")));
  }

  static String defaultFileName(
      String namespace, String name, String version, String targetPlatform) {
    return namespace + "." + name + "-" + version
        + (targetPlatform == null || targetPlatform.isBlank() || "universal".equals(targetPlatform)
            ? "" : "-" + targetPlatform)
        + ".vsix";
  }

  String extensionId() {
    return OpenVsxCoordinates.extensionId(namespace, name);
  }

  /**
   * Gallery UUID of an extension. Derived from the identity so that every replica, repository and
   * group answers with the same value without storing it.
   */
  static String galleryId(String namespace, String name) {
    return uuid("extension:" + namespace + "." + name);
  }

  static String publisherId(String namespace) {
    return uuid("publisher:" + namespace);
  }

  private static String uuid(String identity) {
    return java.util.UUID.nameUUIDFromBytes(("openvsx:" + identity.toLowerCase(java.util.Locale.ROOT))
        .getBytes(java.nio.charset.StandardCharsets.UTF_8)).toString();
  }

  boolean universal() {
    return targetPlatform == null || targetPlatform.isBlank() || "universal".equals(targetPlatform);
  }

  /** Archive member behind a gallery asset type, or an empty string for an unknown type. */
  String assetMember(String assetType) {
    return switch (assetType == null ? "" : assetType) {
      case "Microsoft.VisualStudio.Services.Icons.Default" -> string(files.get("icon"),
          string(packageJson.get("icon"), "extension/icon.png"));
      case "Microsoft.VisualStudio.Services.Content.Details" -> string(
          files.get("readme"), "extension/README.md");
      case "Microsoft.VisualStudio.Services.Content.Changelog" -> string(
          files.get("changelog"), "extension/CHANGELOG.md");
      case "Microsoft.VisualStudio.Code.Manifest" -> string(
          files.get("manifest"), "extension/package.json");
      case "Microsoft.VisualStudio.Services.Content.License" -> string(
          files.get("license"), "extension/LICENSE");
      case "Microsoft.VisualStudio.Services.VsixManifest" -> "extension.vsixmanifest";
      case "Microsoft.VisualStudio.Services.VsixSignature" -> "extension.vsixsignature";
      default -> "";
    };
  }

  String versionKey() {
    return OpenVsxComponentFactory.versionKey(version, targetPlatform);
  }

  Map<String, Object> packageFields() {
    Map<String, Object> fields = new LinkedHashMap<>(packageJson);
    fields.remove("publisher");
    fields.remove("name");
    fields.remove("version");
    if (displayName != null) fields.put("displayName", displayName);
    if (description != null) fields.put("description", description);
    return fields;
  }

  private static String string(Object value, String fallback) {
    return value == null || value.toString().isBlank() ? fallback : value.toString();
  }

  private static long longValue(Object value) {
    if (value instanceof Number number) return number.longValue();
    if (value == null) return 0;
    try {
      return Long.parseLong(value.toString());
    } catch (NumberFormatException ignored) {
      return 0;
    }
  }
}
