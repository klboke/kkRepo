package com.github.klboke.kkrepo.protocol.winget;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.util.Locale;
import java.util.Set;

/** Microsoft.Rest 1.10.0 wire format. Do not bind user-controlled fields to Java classes. */
public final class WingetProtocol {
  public static final String VERSION = "1.10.0";
  public static final int MAX_BYTES = 4 * 1024 * 1024;
  public static final int SEARCH_BYTES = 65536;
  private static final ObjectMapper JSON = new ObjectMapper(JsonFactory.builder()
      .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
      .streamReadConstraints(StreamReadConstraints.builder().maxNestingDepth(32)
          .maxNumberLength(64).maxStringLength(256 * 1024).build()).build())
      .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

  private WingetProtocol() {}

  public static final class Failure extends RuntimeException {
    public final int status;
    public Failure(int status, String message) {
      super(message);
      this.status = status;
    }
  }

  public static void require(boolean valid, String field) {
    if (!valid) throw new Failure(400, "Invalid " + field);
  }

  public static ObjectNode object() { return JSON.createObjectNode(); }
  public static ArrayNode array() { return JSON.createArrayNode(); }
  public static String key(String value) { return value.toLowerCase(Locale.ROOT); }

  public static ObjectNode parse(byte[] bytes) {
    if (bytes.length > MAX_BYTES) throw new Failure(413, "Document too large");
    try {
      JsonNode node = JSON.readTree(bytes);
      require(node != null && node.isObject(), "JSON object");
      checkSize(node);
      return (ObjectNode) node;
    } catch (IOException e) {
      throw new Failure(400, "Invalid JSON");
    }
  }

  private static void checkSize(JsonNode node) {
    if (node.isTextual()) require(node.asText().indexOf('\0') < 0, "null character");
    if (node.size() > 1024) throw new Failure(413, "Too many entries");
    if (node.isContainerNode()) node.forEach(WingetProtocol::checkSize);
  }

  public static ObjectNode stored(String json) {
    try {
      return (ObjectNode) JSON.readTree(json);
    } catch (IOException e) {
      throw new IllegalStateException("Invalid stored WinGet document", e);
    }
  }

  public static byte[] bytes(JsonNode node) {
    try {
      return JSON.writeValueAsBytes(node);
    } catch (IOException e) {
      throw new IllegalStateException(e);
    }
  }

  public static String text(JsonNode node, String field, int limit) {
    JsonNode value = node.path(field);
    require(value.isTextual() && !value.asText().isBlank() && value.asText().length() <= limit
        && value.asText().indexOf('\0') < 0, field);
    return value.asText();
  }

  public static void only(JsonNode node, String... allowed) {
    require(node.isObject(), "object");
    var fields = Set.of(allowed);
    node.fieldNames().forEachRemaining(field -> require(fields.contains(field), "field"));
  }

  public static ObjectNode information(String id) {
    ObjectNode data = object().put("SourceIdentifier", id);
    data.putArray("ServerSupportedVersions").add(VERSION);
    data.putObject("Authentication").put("AuthenticationType", "none");
    data.putArray("UnsupportedQueryParameters").add("Channel");
    data.putArray("UnsupportedPackageMatchFields").add("Market").add("NormalizedPackageNameAndPublisher");
    return data;
  }

  public static ObjectNode envelope(JsonNode data) {
    return object().set("Data", data);
  }
}
