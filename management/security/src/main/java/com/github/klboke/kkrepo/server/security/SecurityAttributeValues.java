package com.github.klboke.kkrepo.server.security;

import com.github.klboke.kkrepo.server.runtime.security.SecurityValidationException;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Shared value conversions for persisted security attributes and management commands. */
final class SecurityAttributeValues {
  private SecurityAttributeValues() {}

  static Object firstPresent(Map<String, Object> properties, String... keys) {
    if (properties == null) {
      return null;
    }
    for (String key : keys) {
      Object value = properties.get(key);
      if (value != null) {
        return value;
      }
    }
    return null;
  }

  static String firstNonBlank(String... values) {
    if (values == null) {
      return null;
    }
    for (String value : values) {
      String normalized = blankToNull(value);
      if (normalized != null) {
        return normalized;
      }
    }
    return null;
  }

  static <T> T firstNonNull(T first, T second) {
    return first == null ? second : first;
  }

  static String asString(Object value) {
    if (value instanceof Collection<?> values) {
      return String.join(",", values.stream().map(String::valueOf).toList());
    }
    return value == null ? null : String.valueOf(value);
  }

  static Integer asInteger(Object value) {
    if (value instanceof Number number) {
      return number.intValue();
    }
    String text = blankToNull(asString(value));
    if (text == null) {
      return null;
    }
    try {
      return Integer.parseInt(text);
    } catch (NumberFormatException ignored) {
      return null;
    }
  }

  static Boolean asBoolean(Object value) {
    if (value instanceof Boolean bool) {
      return bool;
    }
    if (value instanceof Number number) {
      return number.intValue() != 0;
    }
    String text = blankToNull(asString(value));
    if (text == null) {
      return null;
    }
    return Boolean.parseBoolean(text);
  }

  static void putText(Map<String, Object> values, String key, String value) {
    String normalized = blankToNull(value);
    if (normalized == null) {
      values.remove(key);
      return;
    }
    values.put(key, normalized);
  }

  static void putInteger(Map<String, Object> values, String key, Integer value) {
    if (value == null) {
      values.remove(key);
      return;
    }
    values.put(key, value);
  }

  static void putObject(Map<String, Object> values, String key, Object value) {
    if (value != null) {
      values.put(key, value);
    }
  }

  static Map<String, Object> copyMap(Map<String, Object> map) {
    return map == null ? Map.of() : new LinkedHashMap<>(map);
  }

  static List<String> normalizeList(List<String> values) {
    if (values == null) {
      return List.of();
    }
    return values.stream()
        .map(SecurityAttributeValues::blankToNull)
        .filter(value -> value != null)
        .distinct()
        .toList();
  }

  static List<String> stringList(Object value) {
    if (value instanceof Collection<?> collection) {
      return collection.stream()
          .map(String::valueOf)
          .filter(item -> !item.isBlank())
          .toList();
    }
    if (value instanceof String text && !text.isBlank()) {
      return java.util.Arrays.stream(text.split(",")).map(String::trim).filter(item -> !item.isBlank()).toList();
    }
    return List.of();
  }

  static String requireText(String value, String field) {
    String normalized = blankToNull(value);
    if (normalized == null) {
      throw new SecurityValidationException(field + " is required");
    }
    return normalized;
  }

  static String blankToNull(String value) {
    return value == null || value.isBlank() ? null : value.trim();
  }

  static String defaultString(String value, String fallback) {
    String normalized = blankToNull(value);
    return normalized == null ? fallback : normalized;
  }
}
