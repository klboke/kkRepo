package com.github.klboke.kkrepo.server.goartifact;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.klboke.kkrepo.server.runtime.RepositoryResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;

final class GoResponses {
  private GoResponses() {
  }

  static RepositoryResponse text(String body, Instant lastModified, boolean headOnly) {
    byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
    return RepositoryResponse.bytes(200, bytes, "text/plain", null, lastModified, headOnly);
  }

  static RepositoryResponse info(
      ObjectMapper objectMapper,
      String version,
      Instant time,
      Instant lastModified,
      boolean headOnly) {
    return bytes(infoBytes(objectMapper, version, time), "text/plain", lastModified, headOnly);
  }

  static byte[] infoBytes(ObjectMapper objectMapper, String version, Instant time) {
    Map<String, Object> info = new LinkedHashMap<>();
    info.put("Version", version);
    // GOPROXY requires an RFC 3339 JSON string regardless of ObjectMapper timestamp settings.
    info.put("Time", time.toString());
    try {
      return objectMapper.writeValueAsBytes(info);
    } catch (JsonProcessingException error) {
      throw new IllegalStateException("Unable to serialize Go module version info", error);
    }
  }

  static RepositoryResponse bytes(
      byte[] body,
      String contentType,
      Instant lastModified,
      boolean headOnly) {
    String etag = sha256(body);
    return RepositoryResponse.bytes(200, body, contentType, etag, lastModified, headOnly);
  }

  private static String sha256(byte[] bytes) {
    try {
      return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    } catch (NoSuchAlgorithmException error) {
      throw new IllegalStateException("SHA-256 digest is unavailable", error);
    }
  }
}
