package com.github.klboke.kkrepo.server.repositories;

import com.github.klboke.kkrepo.server.runtime.proxy.OutboundProxyConfig;
import java.util.ArrayList;
import java.util.List;

/** Reads scalar and list values from persisted repository settings. */
final class RepositorySettingValues {
  private RepositorySettingValues() {}

  static List<String> stringList(Object raw) {
    if (!(raw instanceof Iterable<?> values)) return null;
    ArrayList<String> result = new ArrayList<>();
    for (Object value : values) {
      if (value != null) result.add(value.toString());
    }
    return List.copyOf(result);
  }

  static String stringOrNull(Object value) {
    return value == null ? null : value.toString();
  }

  static String stringValue(Object value, String fallback) {
    return value == null ? fallback : value.toString();
  }

  static String blankToNull(String value) {
    return value == null || value.isBlank() ? null : value.trim();
  }

  static Integer intValue(Object value) {
    if (value == null) return null;
    if (value instanceof Number n) return n.intValue();
    try {
      return Integer.parseInt(value.toString());
    } catch (NumberFormatException e) {
      return null;
    }
  }

  static Boolean boolValue(Object value) {
    if (value == null) return null;
    if (value instanceof Boolean b) return b;
    return Boolean.parseBoolean(value.toString());
  }
}
