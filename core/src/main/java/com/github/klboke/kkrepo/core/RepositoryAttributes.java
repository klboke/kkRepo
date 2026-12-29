package com.github.klboke.kkrepo.core;

import java.util.Locale;
import java.util.Map;

/** Typed access to stored catalog attributes shared by runtime snapshots and repository settings. */
public final class RepositoryAttributes {
  private RepositoryAttributes() {}

  public static String dockerWritableMember(Map<String, Object> attributes) {
    Object value = nested(attributes, "group", "writableMember");
    return value instanceof String name && !name.isBlank() ? name : null;
  }

  /** Repositories without a stored policy historically accepted non-RPM paths. */
  public static String yumDeployPolicy(Map<String, Object> attributes) {
    return normalizeYumDeployPolicy(nested(attributes, "yum", "deployPolicy"));
  }

  public static String normalizeYumDeployPolicy(Object value) {
    if (value == null) return "PERMISSIVE";
    String policy = value.toString().trim().toUpperCase(Locale.ROOT);
    if (!policy.equals("STRICT") && !policy.equals("PERMISSIVE")) {
      throw new IllegalArgumentException("yum.deployPolicy must be STRICT or PERMISSIVE");
    }
    return policy;
  }

  public static int yumRepodataDepth(Map<String, Object> attributes) {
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

  public record ConanOverrides(Integer manifestMaxEntries, Integer manifestMaxBytes) {}

  public static ConanOverrides conanOverrides(Map<String, Object> attributes) {
    if (attributes == null || !(attributes.get("conan") instanceof Map<?, ?> values)) {
      return new ConanOverrides(null, null);
    }
    return new ConanOverrides(integer(values.get("manifestMaxEntries")),
        integer(values.get("manifestMaxBytes")));
  }

  private static Integer integer(Object value) {
    return value == null ? null : Integer.valueOf(value.toString());
  }
}
