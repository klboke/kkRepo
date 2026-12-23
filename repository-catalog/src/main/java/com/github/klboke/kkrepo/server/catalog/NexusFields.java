package com.github.klboke.kkrepo.server.catalog;

import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/** Strict access to the nested, format-specific JSON objects in Nexus write requests. */
public record NexusFields(Map<?, ?> fields) {
  public boolean has(String key) {
    return fields.get(key) != null;
  }

  public NexusFields section(String key) {
    if (!has(key)) return new NexusFields(Map.of());
    if (fields.get(key) instanceof Map<?, ?> nested) return new NexusFields(nested);
    throw invalid(key);
  }

  public String required(String key) {
    String value = text(key);
    if (value == null || value.isBlank()) throw invalid(key);
    return value;
  }

  public String text(String key) {
    if (!has(key)) return null;
    if (fields.get(key) instanceof String s) return s;
    throw invalid(key);
  }

  public String text(String key, String fallback) {
    return has(key) ? text(key) : fallback;
  }

  public boolean flag(String key, boolean fallback) {
    if (!has(key)) return fallback;
    if (fields.get(key) instanceof Boolean value) return value;
    throw invalid(key);
  }

  public long number(String key) {
    Object value = fields.get(key);
    if (value instanceof Long n) return n;
    if (value instanceof Integer n) return n;
    throw invalid(key);
  }

  public int integer(String key, int fallback, int minimum) {
    if (!has(key)) return fallback;
    long value = number(key);
    if (value < minimum || value > Integer.MAX_VALUE) throw invalid(key);
    return (int) value;
  }

  public List<String> strings(String key) {
    if (fields.get(key) instanceof List<?> values && values.stream().allMatch(String.class::isInstance)) {
      return values.stream().map(String.class::cast).toList();
    }
    throw invalid(key);
  }

  public static ResponseStatusException invalid(String field) {
    return new ResponseStatusException(HttpStatus.BAD_REQUEST, "Missing or unsupported value for " + field);
  }
}
