package com.github.klboke.kkrepo.server.ansible;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Reads and projects bounded Galaxy v3 discovery, page and collection documents. */
final class AnsibleGalaxyDocuments {
  static final String VERSIONS_SENTINEL = "@versions";
  private static final long MAX_METADATA_BYTES = 16L * 1024 * 1024;
  private static final int MAX_VERSION_METADATA_JSON_BYTES = 64 * 1024;
  private static final int MAX_DEPENDENCIES_JSON_BYTES = 192 * 1024;
  private static final int MAX_PROXY_PROTOCOL_METADATA_JSON_BYTES = 256 * 1024;
  private static final ObjectMapper PROJECTION_MAPPER = new ObjectMapper();

  private AnsibleGalaxyDocuments() {}

  static void validateUpstreamDetail(
      String namespace, String name, String version, Map<String, Object> detail) {
    Map<String, Object> namespaceObject = map(detail.get("namespace"));
    Map<String, Object> collectionObject = map(detail.get("collection"));
    Map<String, Object> artifact = map(detail.get("artifact"));
    if (!namespace.equals(text(namespaceObject.get("name")))
        || !name.equals(text(collectionObject.get("name")))
        || !version.equals(text(detail.get("version")))
        || !validSha(text(artifact.get("sha256")))) {
      throw new AnsibleGalaxyExceptions.BadUpstream(
          "Upstream collection version metadata has an invalid identity or SHA-256");
    }
  }

  static boolean validSha(String value) {
    return value != null && value.matches("[0-9a-fA-F]{64}");
  }

  /**
   * Reduces upstream documents to the bounded fields needed for protocol decisions. Complete
   * version documents can include multi-megabyte content/file indexes. Those remain upstream (or
   * in the cached collection artifact blob) and are never copied into a database JSON column.
   */
  static Map<String, Object> projectProxyDocument(
      String stateKey, Map<String, Object> document) {
    if (stateKey != null && stateKey.startsWith("@v3-")) {
      String v3 = boundedUpstreamText(
          map(document.get("available_versions")).get("v3"), 2048, "v3 discovery URL");
      return boundedProxyProjection(
          v3 == null ? Map.of() : Map.of("available_versions", Map.of("v3", v3)),
          MAX_PROXY_PROTOCOL_METADATA_JSON_BYTES, "discovery metadata");
    }
    if (VERSIONS_SENTINEL.equals(stateKey)
        || (stateKey != null && stateKey.startsWith("@versions-"))) {
      List<Map<String, Object>> items = resultItems(document);
      if (items.size() > 1000) {
        throw new AnsibleGalaxyExceptions.BadUpstream(
            "Upstream Galaxy version page exceeds the safe item limit");
      }
      List<Map<String, Object>> versions = new ArrayList<>(items.size());
      for (Map<String, Object> item : items) {
        String version = boundedUpstreamText(item.get("version"), 128, "version");
        versions.add(Map.of("version", version == null ? "" : version));
      }
      Map<String, Object> projected = new LinkedHashMap<>();
      projected.put("data", List.copyOf(versions));
      String next = nextLink(document);
      if (next != null) projected.put("links", Map.of("next", next));
      return boundedProxyProjection(
          projected, MAX_PROXY_PROTOCOL_METADATA_JSON_BYTES, "version page metadata");
    }

    Map<String, Object> projected = new LinkedHashMap<>();
    String namespace = boundedUpstreamText(
        map(document.get("namespace")).get("name"), 64, "namespace");
    String collection = boundedUpstreamText(
        map(document.get("collection")).get("name"), 64, "collection");
    String version = boundedUpstreamText(document.get("version"), 128, "version");
    if (namespace != null) projected.put("namespace", Map.of("name", namespace));
    if (collection != null) projected.put("collection", Map.of("name", collection));
    if (version != null) projected.put("version", version);
    copyBoundedUpstreamText(document, projected, "href", 4096);
    copyBoundedUpstreamText(document, projected, "download_url", 4096);
    copyBoundedUpstreamText(document, projected, "requires_ansible", 255);
    copyBoundedUpstreamText(document, projected, "created_at", 64);
    copyBoundedUpstreamText(document, projected, "updated_at", 64);
    Map<String, Object> artifact = map(document.get("artifact"));
    Map<String, Object> projectedArtifact = new LinkedHashMap<>();
    copyBoundedUpstreamText(artifact, projectedArtifact, "filename", 255);
    copyBoundedUpstreamText(artifact, projectedArtifact, "sha256", 64);
    Long artifactSize = nonNegativeLong(artifact.get("size"));
    if (artifactSize != null) projectedArtifact.put("size", artifactSize);
    if (!projectedArtifact.isEmpty()) projected.put("artifact", immutableMap(projectedArtifact));
    Map<String, Object> metadata = projectProxyMetadata(document.get("metadata"));
    if (!metadata.isEmpty()) projected.put("metadata", metadata);
    return boundedProxyProjection(
        projected, MAX_PROXY_PROTOCOL_METADATA_JSON_BYTES, "version metadata");
  }

  private static Map<String, Object> projectProxyMetadata(Object rawMetadata) {
    if (rawMetadata == null) return Map.of();
    if (!(rawMetadata instanceof Map<?, ?> raw)) {
      throw new AnsibleGalaxyExceptions.BadUpstream(
          "Upstream Galaxy metadata has an invalid type");
    }
    Map<String, Object> source = map(raw);
    Map<String, Object> projected = new LinkedHashMap<>();
    copyBoundedStringOrList(source, projected, "authors", 64, 512);
    copyBoundedStringOrList(source, projected, "license", 64, 128);
    copyBoundedStringOrList(source, projected, "tags", 256, 128);
    String description = boundedUpstreamText(source.get("description"), 16 * 1024,
        "description", true);
    if (description != null) projected.put("description", description);
    copyBoundedUpstreamText(source, projected, "repository", 4096);
    copyBoundedUpstreamText(source, projected, "documentation", 4096);
    copyBoundedUpstreamText(source, projected, "homepage", 4096);
    copyBoundedUpstreamText(source, projected, "issues", 4096);
    boundedProxyProjection(
        projected, MAX_VERSION_METADATA_JSON_BYTES, "collection metadata");
    Map<String, Object> dependencies = projectProxyDependencies(source.get("dependencies"));
    if (source.containsKey("dependencies")) projected.put("dependencies", dependencies);
    return immutableMap(projected);
  }

  private static Map<String, Object> projectProxyDependencies(Object rawDependencies) {
    if (rawDependencies == null) return Map.of();
    if (!(rawDependencies instanceof Map<?, ?> raw)) {
      throw new AnsibleGalaxyExceptions.BadUpstream(
          "Upstream Galaxy dependencies have an invalid type");
    }
    if (raw.size() > 2048) {
      throw new AnsibleGalaxyExceptions.BadUpstream(
          "Upstream Galaxy dependencies exceed the safe item limit");
    }
    Map<String, Object> dependencies = new LinkedHashMap<>();
    for (Map.Entry<?, ?> entry : raw.entrySet()) {
      String coordinate = boundedUpstreamText(
          String.valueOf(entry.getKey()), 255, "dependency coordinate");
      String constraint = boundedUpstreamText(
          entry.getValue(), 1024, "dependency constraint");
      dependencies.put(coordinate, constraint);
    }
    return boundedProxyProjection(
        dependencies, MAX_DEPENDENCIES_JSON_BYTES, "dependency metadata");
  }

  private static void copyBoundedStringOrList(
      Map<String, Object> source,
      Map<String, Object> target,
      String key,
      int maxItems,
      int maxLength) {
    Object raw = source.get(key);
    if (raw == null) return;
    if (raw instanceof String) {
      target.put(key, boundedUpstreamText(raw, maxLength, key));
      return;
    }
    if (!(raw instanceof List<?> values) || values.size() > maxItems) {
      throw new AnsibleGalaxyExceptions.BadUpstream(
          "Upstream Galaxy " + key + " exceeds the safe item limit");
    }
    List<String> projected = new ArrayList<>(values.size());
    for (Object value : values) {
      projected.add(boundedUpstreamText(value, maxLength, key));
    }
    target.put(key, List.copyOf(projected));
  }

  private static Map<String, Object> boundedProxyProjection(
      Map<String, Object> projection, int maxBytes, String label) {
    Map<String, Object> immutable = immutableMap(projection);
    try {
      if (PROJECTION_MAPPER.writeValueAsBytes(immutable).length > maxBytes) {
        throw new AnsibleGalaxyExceptions.BadUpstream(
            "Upstream Galaxy " + label + " exceeds the safe storage limit");
      }
    } catch (IOException e) {
      throw new AnsibleGalaxyExceptions.BadUpstream(
          "Upstream Galaxy " + label + " cannot be projected", e);
    }
    return immutable;
  }

  static Long nonNegativeLong(Object raw) {
    if (raw == null) return null;
    if (!(raw instanceof Number number)) {
      throw new AnsibleGalaxyExceptions.BadUpstream(
          "Upstream Galaxy artifact size has an invalid type");
    }
    long value = number.longValue();
    if (value < 0 || number.doubleValue() != (double) value) {
      throw new AnsibleGalaxyExceptions.BadUpstream(
          "Upstream Galaxy artifact size is invalid");
    }
    return value;
  }

  private static void copyBoundedUpstreamText(
      Map<String, Object> source, Map<String, Object> target, String key, int maxLength) {
    String value = boundedUpstreamText(source.get(key), maxLength, key);
    if (value != null) target.put(key, value);
  }

  static String boundedUpstreamText(Object raw, int maxLength, String label) {
    return boundedUpstreamText(raw, maxLength, label, false);
  }

  private static String boundedUpstreamText(
      Object raw, int maxLength, String label, boolean allowTextWhitespace) {
    if (raw == null) return null;
    if (!(raw instanceof String value)) {
      throw new AnsibleGalaxyExceptions.BadUpstream(
          "Upstream Galaxy " + label + " has an invalid type");
    }
    if (value.length() > maxLength
        || value.chars().anyMatch(ch -> (ch <= 0x1f || ch == 0x7f)
            && !(allowTextWhitespace && (ch == '\n' || ch == '\r' || ch == '\t')))) {
      throw new AnsibleGalaxyExceptions.BadUpstream(
          "Upstream Galaxy " + label + " exceeds the safe limit");
    }
    return value;
  }

  static void copyMetadataValue(
      Map<String, Object> source, Map<String, Object> target, String key) {
    Object value = source.get(key);
    if (value == null) return;
    if ((key.equals("authors") || key.equals("license")) && value instanceof Collection<?> list) {
      target.put(key, list.stream().map(String::valueOf).reduce((a, b) -> a + ", " + b).orElse(""));
    } else {
      target.put(key, value);
    }
  }

  static Map<String, Object> readProjectedJsonBounded(
      ObjectMapper objectMapper, InputStream input, String stateKey)
      throws IOException {
    try (JsonParser parser = objectMapper.getFactory().createParser(
        new MetadataBoundedInputStream(input, MAX_METADATA_BYTES))) {
      if (parser.nextToken() != JsonToken.START_OBJECT) {
        throw new AnsibleGalaxyExceptions.BadUpstream(
            "Upstream Galaxy metadata is not a JSON object");
      }
      Map<String, Object> selected;
      if (stateKey != null && stateKey.startsWith("@v3-")) {
        selected = readDiscoveryDocument(parser);
      } else if (VERSIONS_SENTINEL.equals(stateKey)
          || stateKey != null && stateKey.startsWith("@versions-")) {
        selected = readVersionPageDocument(parser);
      } else {
        selected = readVersionDetailDocument(parser);
      }
      if (parser.nextToken() != null) {
        throw new AnsibleGalaxyExceptions.BadUpstream(
            "Upstream Galaxy metadata contains trailing JSON content");
      }
      return projectProxyDocument(stateKey, selected);
    } catch (AnsibleGalaxyExceptions.BadUpstream e) {
      throw e;
    } catch (RuntimeException | IOException e) {
      throw new AnsibleGalaxyExceptions.BadUpstream(
          "Upstream Galaxy metadata is not a valid JSON object", e);
    }
  }

  private static Map<String, Object> readDiscoveryDocument(JsonParser parser)
      throws IOException {
    Map<String, Object> document = new LinkedHashMap<>();
    while (parser.nextToken() != JsonToken.END_OBJECT) {
      requireFieldName(parser);
      String field = parser.currentName();
      JsonToken value = parser.nextToken();
      if ("available_versions".equals(field)) {
        document.put(field, readSelectedObject(parser, value, Set.of("v3")));
      } else {
        parser.skipChildren();
      }
    }
    return document;
  }

  private static Map<String, Object> readVersionPageDocument(JsonParser parser)
      throws IOException {
    Map<String, Object> document = new LinkedHashMap<>();
    while (parser.nextToken() != JsonToken.END_OBJECT) {
      requireFieldName(parser);
      String field = parser.currentName();
      JsonToken value = parser.nextToken();
      if ("data".equals(field) || "results".equals(field)) {
        document.put(field, readVersionItems(parser, value));
      } else if ("links".equals(field)) {
        document.put(field, readSelectedObject(parser, value, Set.of("next")));
      } else if ("next".equals(field)) {
        document.put(field, readScalar(parser, value));
      } else {
        parser.skipChildren();
      }
    }
    return document;
  }

  private static Object readVersionItems(
      JsonParser parser, JsonToken token) throws IOException {
    if (token != JsonToken.START_ARRAY) {
      parser.skipChildren();
      return Map.of("invalid", true);
    }
    List<Map<String, Object>> versions = new ArrayList<>();
    while (parser.nextToken() != JsonToken.END_ARRAY) {
      if (versions.size() >= 1001) {
        throw new AnsibleGalaxyExceptions.BadUpstream(
            "Upstream Galaxy version page exceeds the safe item limit");
      }
      if (parser.currentToken() != JsonToken.START_OBJECT) {
        parser.skipChildren();
        versions.add(Map.of("invalid", true));
        continue;
      }
      versions.add(readSelectedObjectBody(parser, Set.of("version")));
    }
    return List.copyOf(versions);
  }

  private static Map<String, Object> readVersionDetailDocument(JsonParser parser)
      throws IOException {
    Map<String, Object> document = new LinkedHashMap<>();
    Set<String> scalarFields = Set.of(
        "version", "href", "download_url", "requires_ansible", "created_at", "updated_at");
    while (parser.nextToken() != JsonToken.END_OBJECT) {
      requireFieldName(parser);
      String field = parser.currentName();
      JsonToken value = parser.nextToken();
      if (scalarFields.contains(field)) {
        document.put(field, readScalar(parser, value));
      } else if ("namespace".equals(field) || "collection".equals(field)) {
        document.put(field, readSelectedObject(parser, value, Set.of("name")));
      } else if ("artifact".equals(field)) {
        document.put(field, readSelectedObject(
            parser, value, Set.of("filename", "sha256", "size")));
      } else if ("metadata".equals(field)) {
        document.put(field, readMetadataObject(parser, value));
      } else {
        parser.skipChildren();
      }
    }
    return document;
  }

  private static Object readMetadataObject(JsonParser parser, JsonToken token)
      throws IOException {
    if (token != JsonToken.START_OBJECT) {
      return readScalar(parser, token);
    }
    Set<String> textFields = Set.of(
        "description", "repository", "documentation", "homepage", "issues");
    Map<String, Object> metadata = new LinkedHashMap<>();
    while (parser.nextToken() != JsonToken.END_OBJECT) {
      requireFieldName(parser);
      String field = parser.currentName();
      JsonToken value = parser.nextToken();
      if (textFields.contains(field)) {
        metadata.put(field, readScalar(parser, value));
      } else if ("authors".equals(field) || "license".equals(field)
          || "tags".equals(field)) {
        metadata.put(field, readStringOrArray(parser, value));
      } else if ("dependencies".equals(field)) {
        metadata.put(field, readDependencies(parser, value));
      } else {
        parser.skipChildren();
      }
    }
    return metadata;
  }

  private static Object readStringOrArray(JsonParser parser, JsonToken token)
      throws IOException {
    if (token != JsonToken.START_ARRAY) return readScalar(parser, token);
    List<Object> values = new ArrayList<>();
    while (parser.nextToken() != JsonToken.END_ARRAY) {
      if (values.size() >= 257) {
        throw new AnsibleGalaxyExceptions.BadUpstream(
            "Upstream Galaxy metadata exceeds the safe item limit");
      }
      values.add(readScalar(parser, parser.currentToken()));
    }
    return List.copyOf(values);
  }

  private static Object readDependencies(JsonParser parser, JsonToken token)
      throws IOException {
    if (token != JsonToken.START_OBJECT) return readScalar(parser, token);
    Map<String, Object> dependencies = new LinkedHashMap<>();
    while (parser.nextToken() != JsonToken.END_OBJECT) {
      requireFieldName(parser);
      if (dependencies.size() >= 2049) {
        throw new AnsibleGalaxyExceptions.BadUpstream(
            "Upstream Galaxy dependencies exceed the safe item limit");
      }
      String coordinate = parser.currentName();
      dependencies.put(coordinate, readScalar(parser, parser.nextToken()));
    }
    return dependencies;
  }

  private static Map<String, Object> readSelectedObject(
      JsonParser parser, JsonToken token, Set<String> selectedFields) throws IOException {
    if (token != JsonToken.START_OBJECT) {
      parser.skipChildren();
      return Map.of("invalid", true);
    }
    return readSelectedObjectBody(parser, selectedFields);
  }

  private static Map<String, Object> readSelectedObjectBody(
      JsonParser parser, Set<String> selectedFields) throws IOException {
    Map<String, Object> selected = new LinkedHashMap<>();
    while (parser.nextToken() != JsonToken.END_OBJECT) {
      requireFieldName(parser);
      String field = parser.currentName();
      JsonToken value = parser.nextToken();
      if (selectedFields.contains(field)) {
        selected.put(field, readScalar(parser, value));
      } else {
        parser.skipChildren();
      }
    }
    return selected;
  }

  private static Object readScalar(JsonParser parser, JsonToken token) throws IOException {
    if (token == JsonToken.VALUE_STRING) return parser.getText();
    if (token == JsonToken.VALUE_NUMBER_INT || token == JsonToken.VALUE_NUMBER_FLOAT) {
      return parser.getNumberValue();
    }
    if (token == JsonToken.VALUE_TRUE) return true;
    if (token == JsonToken.VALUE_FALSE) return false;
    if (token == JsonToken.VALUE_NULL) return null;
    parser.skipChildren();
    return Map.of("invalid", true);
  }

  private static void requireFieldName(JsonParser parser) {
    if (parser.currentToken() != JsonToken.FIELD_NAME) {
      throw new AnsibleGalaxyExceptions.BadUpstream(
          "Upstream Galaxy metadata contains an invalid object");
    }
  }

  private static final class MetadataBoundedInputStream extends FilterInputStream {
    private final long maximumBytes;
    private long bytesRead;

    private MetadataBoundedInputStream(InputStream input, long maximumBytes) {
      super(input);
      this.maximumBytes = maximumBytes;
    }

    @Override
    public int read() throws IOException {
      int value = super.read();
      if (value >= 0) record(1);
      return value;
    }

    @Override
    public int read(byte[] buffer, int offset, int length) throws IOException {
      int read = super.read(buffer, offset, length);
      if (read > 0) record(read);
      return read;
    }

    private void record(int count) {
      bytesRead += count;
      if (bytesRead > maximumBytes) {
        throw new AnsibleGalaxyExceptions.BadUpstream(
            "Upstream Galaxy metadata exceeds the safe limit");
      }
    }
  }

  static List<Map<String, Object>> resultItems(Map<String, Object> document) {
    Object raw = document.containsKey("data") ? document.get("data") : document.get("results");
    if (!(raw instanceof List<?> values)) {
      throw new AnsibleGalaxyExceptions.BadUpstream(
          "Upstream Galaxy version list has no data/results array");
    }
    List<Map<String, Object>> results = new ArrayList<>();
    for (Object value : values) {
      if (!(value instanceof Map<?, ?> map)) {
        throw new AnsibleGalaxyExceptions.BadUpstream(
            "Upstream Galaxy version list contains an invalid item");
      }
      results.add(map(map));
    }
    return List.copyOf(results);
  }

  static String nextLink(Map<String, Object> document) {
    Object value = map(document.get("links")).get("next");
    if (value == null) value = document.get("next");
    String next = text(value);
    if (next == null || next.isBlank()) return null;
    if (next.length() > 4096 || next.chars().anyMatch(ch -> ch <= 0x1f || ch == 0x7f)) {
      throw new AnsibleGalaxyExceptions.BadUpstream(
          "Upstream Galaxy pagination returned an invalid next link");
    }
    return next;
  }

  static String text(Object value) {
    return value instanceof String string ? string : value == null ? null : String.valueOf(value);
  }

  static Map<String, Object> map(Object value) {
    if (!(value instanceof Map<?, ?> raw)) return Map.of();
    return map(raw);
  }

  static Map<String, Object> map(Map<?, ?> raw) {
    Map<String, Object> result = new LinkedHashMap<>();
    raw.forEach((key, value) -> result.put(String.valueOf(key), value));
    return result;
  }

  static Map<String, Object> immutableMap(Map<String, Object> map) {
    return java.util.Collections.unmodifiableMap(new LinkedHashMap<>(map));
  }
}
