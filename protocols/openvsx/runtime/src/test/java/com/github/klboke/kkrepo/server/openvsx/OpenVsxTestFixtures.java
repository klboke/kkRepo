package com.github.klboke.kkrepo.server.openvsx;

import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.ComponentRecord;
import com.github.klboke.kkrepo.protocol.openvsx.OpenVsxPath;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/** Shared builders for the Open VSX service tests. */
final class OpenVsxTestFixtures {
  private OpenVsxTestFixtures() {
  }

  static RepositoryRuntime hosted(long id, String name) {
    return runtime(id, name, RepositoryType.HOSTED, true, "ALLOW", null, List.of());
  }

  static RepositoryRuntime proxy(long id, String name, String remoteUrl) {
    return runtime(id, name, RepositoryType.PROXY, true, null, remoteUrl, List.of());
  }

  static RepositoryRuntime group(long id, String name, List<RepositoryRuntime> members) {
    return runtime(id, name, RepositoryType.GROUP, true, null, null, members);
  }

  static RepositoryRuntime runtime(
      long id,
      String name,
      RepositoryType type,
      boolean online,
      String writePolicy,
      String remoteUrl,
      List<RepositoryRuntime> members) {
    return new RepositoryRuntime(
        id, name, RepositoryFormat.OPENVSX, type, "openvsx-" + type.name().toLowerCase(Locale.ROOT),
        online, 1L, writePolicy, null, null, true, remoteUrl, 60, 30, true, null, members);
  }

  static ComponentRecord component(
      String namespace, String name, String version, String targetPlatform,
      Map<String, Object> packageJson) {
    Map<String, Object> attributes = new LinkedHashMap<>();
    attributes.put("openvsxVersion", version);
    if (targetPlatform != null) {
      attributes.put("openvsxTargetPlatform", targetPlatform);
    }
    attributes.put("openvsxPrerelease", version.contains("-"));
    attributes.put("openvsxFileName", name + "-" + version + ".vsix");
    attributes.put("openvsxPath",
        namespace + "/" + name + "/" + version + "/" + name + "-" + version + ".vsix");
    attributes.put("openvsxPackageJson", packageJson);
    attributes.put("openvsxTimestamp", "2026-01-01T00:00:00Z");
    attributes.put("openvsxSize", 10L);
    return new ComponentRecord(
        1L, 1L, RepositoryFormat.OPENVSX, namespace, name, versionKey(version, targetPlatform),
        "openvsx-extension", new byte[] {1, 2, 3}, attributes,
        Instant.parse("2026-01-01T00:00:00Z"));
  }

  static ComponentRecord component(String namespace, String name, String version) {
    return component(namespace, name, version, null, Map.of());
  }

  static String versionKey(String version, String targetPlatform) {
    return targetPlatform == null || targetPlatform.isBlank() || "universal".equals(targetPlatform)
        ? version
        : version + "@" + targetPlatform;
  }

  static OpenVsxPath path(OpenVsxPath.Kind kind) {
    return path(kind, null, null, null, null, null, null);
  }

  static OpenVsxPath path(OpenVsxPath.Kind kind, String namespace, String extension) {
    return path(kind, namespace, extension, null, null, null, null);
  }

  static OpenVsxPath path(OpenVsxPath.Kind kind, String namespace, String extension,
      String version, String targetPlatform, String filePath, String assetType) {
    return new OpenVsxPath(kind, "raw", namespace, extension, version, targetPlatform, filePath,
        assetType, false);
  }

  static OpenVsxQuery query() {
    return query(null, null, null, 10, 0);
  }

  static OpenVsxQuery query(String text, String category, String targetPlatform) {
    return query(text, category, targetPlatform, 10, 0);
  }

  static OpenVsxQuery query(
      String text, String category, String targetPlatform, int size, int offset) {
    return new OpenVsxQuery(text, category, targetPlatform, size, offset, null, null, false,
        List.of(), List.of(), null, List.of());
  }

  /** An archive with this many empty entries, named {@code extension/0} and so on. */
  static byte[] crowdedZip(int entries) throws IOException {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    try (ZipOutputStream zip = new ZipOutputStream(out)) {
      zip.setLevel(0);
      for (int i = 0; i < entries; i++) {
        zip.putNextEntry(new ZipEntry("extension/" + i));
        zip.closeEntry();
      }
    }
    return out.toByteArray();
  }

  /** The header of an entry that declares almost 4 GiB, as a decompression bomb would. */
  static byte[] oversizedZip() {
    byte[] name = "extension/package.json".getBytes(StandardCharsets.UTF_8);
    return ByteBuffer.allocate(30 + name.length + 2).order(ByteOrder.LITTLE_ENDIAN)
        .putInt(0x04034b50).putShort((short) 20).putShort((short) 0).putShort((short) 8)
        .putInt(0).putInt(0).putInt(2).putInt(0xFFFFFFF0)
        .putShort((short) name.length).putShort((short) 0).put(name).array();
  }

  static byte[] vsix(String packageJson) throws IOException {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    try (ZipOutputStream zip = new ZipOutputStream(out)) {
      zip.putNextEntry(new ZipEntry("extension/package.json"));
      zip.write(packageJson.getBytes(StandardCharsets.UTF_8));
      zip.closeEntry();
    }
    return out.toByteArray();
  }
}
