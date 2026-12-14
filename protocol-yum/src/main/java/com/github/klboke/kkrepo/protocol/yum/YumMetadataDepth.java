package com.github.klboke.kkrepo.protocol.yum;

import java.util.Map;
import java.util.HexFormat;
import java.nio.charset.StandardCharsets;

/** Nexus-compatible metadata roots; configuration is part of the shared repository catalog. */
public final class YumMetadataDepth {
  private YumMetadataDepth() {
  }

  public static int read(Map<String, Object> attributes) {
    Object value = nested(attributes, "yum", "repodataDepth");
    // Older migrations retained the source configuration without activating its Yum settings.
    if (value == null) value = nested(attributes, "sourceRepository", "yum", "repodataDepth");
    if (value == null) value = nested(attributes, "sourceRepository", "attributes", "yum", "repodataDepth");
    int depth = value == null ? 0 : Integer.parseInt(value.toString());
    if (depth < 0) throw new IllegalArgumentException("Yum repodata depth must be non-negative");
    return depth;
  }

  private static Object nested(Object value, String... keys) {
    for (String key : keys) {
      if (!(value instanceof Map<?, ?> map)) return null;
      value = map.get(key);
    }
    return value;
  }

  /** Returns a trailing-slash root, or null for a package above the configured depth. */
  public static String root(String path, int depth) {
    int end = -1;
    for (int i = 0; i < depth; i++) {
      end = path.indexOf('/', end + 1);
      if (end < 0) return null;
    }
    return path.substring(0, end + 1);
  }

  public static String metadataRoot(String path) {
    if (path.startsWith("repodata/")) return "";
    int marker = path.lastIndexOf("/repodata/");
    return marker < 0 ? null : path.substring(0, marker + 1);
  }

  /** Empty scope retains the existing whole-repository repair contract. */
  public static String rebuildScope(int depth, String path) {
    String root = path.endsWith(".rpm") ? root(path, depth) : metadataRoot(path);
    if (root == null || !root.equals(root(root + "package.rpm", depth))) return "";
    // The existing MySQL marker key uses a case/accent-insensitive collation. Hex preserves path
    // identity without changing that shared table or conflating Fedora/ with fedora/.
    String scope = "d" + depth + ":" + HexFormat.of().formatHex(root.getBytes(StandardCharsets.UTF_8));
    // The shared marker key is VARCHAR(512); unusually long roots use the full repair path.
    return scope.length() <= 512 ? scope : "";
  }

  public static String scopedRoot(int depth, String scope) {
    String prefix = "d" + depth + ":";
    if (scope == null || !scope.startsWith(prefix)) return null;
    String root;
    try {
      root = new String(HexFormat.of().parseHex(scope.substring(prefix.length())), StandardCharsets.UTF_8);
    } catch (IllegalArgumentException e) {
      return null;
    }
    return root.equals(root(root + "package.rpm", depth)) ? root : null;
  }
}
