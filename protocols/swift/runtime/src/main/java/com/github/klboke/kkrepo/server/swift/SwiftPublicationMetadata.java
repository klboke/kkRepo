package com.github.klboke.kkrepo.server.swift;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/** Validates submitted metadata, normalizes repository URLs and reads stored release JSON. */
final class SwiftPublicationMetadata {
  private static final TypeReference<Map<String, Object>> MAP = new TypeReference<>() {};
  private static final int MAX_METADATA_URLS = 100;
  private static final int MAX_METADATA_URL_LENGTH = 4096;
  private static final int MAX_REPOSITORY_URL_LENGTH = 1024;
  private static final Pattern METADATA_EMAIL =
      Pattern.compile("^[^\\s@]+@[^\\s@]+$");
  private static final Set<String> REPOSITORY_URL_SCHEMES =
      Set.of("http", "https", "ssh", "git");

  private final ObjectMapper mapper;

  SwiftPublicationMetadata(ObjectMapper mapper) {
    this.mapper = mapper;
  }

  Map<String, Object> validate(String json) {
    Map<String, Object> metadata;
    try {
      metadata = mapper.readValue(json == null || json.isBlank() ? "{}" : json, MAP);
    } catch (IOException e) {
      throw new SwiftExceptions.UnprocessableEntity("metadata must be a JSON object", e);
    }
    validateOptionalString(metadata, "description");
    if (metadata.containsKey("author")) {
      validateAuthor(metadata.get("author"));
    }
    Object urls = metadata.get("repositoryURLs");
    if (metadata.containsKey("repositoryURLs") && !(urls instanceof List<?>)) {
      throw new SwiftExceptions.UnprocessableEntity("metadata.repositoryURLs must be an array");
    }
    if (urls instanceof List<?> list) {
      if (list.size() > MAX_METADATA_URLS) {
        throw new SwiftExceptions.UnprocessableEntity("metadata contains too many repository URLs");
      }
      for (Object value : list) {
        if (!(value instanceof String text) || text.isBlank()
            || text.length() > MAX_REPOSITORY_URL_LENGTH) {
          throw new SwiftExceptions.UnprocessableEntity("metadata contains an invalid repository URL");
        }
        if (normalizeRepositoryUrl(text).length() > MAX_REPOSITORY_URL_LENGTH) {
          throw new SwiftExceptions.UnprocessableEntity("metadata contains an invalid repository URL");
        }
      }
    }
    validateOptionalUri(metadata, "readmeURL");
    validateOptionalUri(metadata, "licenseURL");
    Object publicationTime = metadata.get("originalPublicationTime");
    if (metadata.containsKey("originalPublicationTime")) {
      if (!(publicationTime instanceof String text)) {
        throw new SwiftExceptions.UnprocessableEntity(
            "metadata.originalPublicationTime must be an ISO-8601 timestamp");
      }
      try {
        OffsetDateTime.parse(text);
      } catch (DateTimeParseException e) {
        throw new SwiftExceptions.UnprocessableEntity(
            "metadata.originalPublicationTime must be an ISO-8601 timestamp", e);
      }
    }
    return java.util.Collections.unmodifiableMap(new LinkedHashMap<>(metadata));
  }

  private static void validateAuthor(Object value) {
    if (!(value instanceof Map<?, ?> author)) {
      throw new SwiftExceptions.UnprocessableEntity("metadata.author must be an object");
    }
    validateRequiredString(author, "name", "metadata.author.name");
    validateOptionalString(author, "description", "metadata.author.description");
    validateOptionalEmail(author, "email", "metadata.author.email");
    validateOptionalUri(author, "url", "metadata.author.url");
    if (author.containsKey("organization")) {
      Object organizationValue = author.get("organization");
      if (!(organizationValue instanceof Map<?, ?> organization)) {
        throw new SwiftExceptions.UnprocessableEntity(
            "metadata.author.organization must be an object");
      }
      validateRequiredString(
          organization, "name", "metadata.author.organization.name");
      validateOptionalString(
          organization, "description", "metadata.author.organization.description");
      validateOptionalEmail(
          organization, "email", "metadata.author.organization.email");
      validateOptionalUri(
          organization, "url", "metadata.author.organization.url");
    }
  }

  private static void validateOptionalString(Map<String, Object> metadata, String field) {
    validateOptionalString(metadata, field, "metadata." + field);
  }

  private static void validateOptionalString(Map<?, ?> object, String field, String qualified) {
    if (object.containsKey(field) && !(object.get(field) instanceof String)) {
      throw new SwiftExceptions.UnprocessableEntity(qualified + " must be a string");
    }
  }

  private static void validateRequiredString(Map<?, ?> object, String field, String qualified) {
    Object value = object.get(field);
    if (!(value instanceof String text) || text.isBlank()) {
      throw new SwiftExceptions.UnprocessableEntity(qualified + " must be a non-empty string");
    }
  }

  private static void validateOptionalEmail(Map<?, ?> object, String field, String qualified) {
    if (!object.containsKey(field)) {
      return;
    }
    Object value = object.get(field);
    if (!(value instanceof String text) || text.length() > 320
        || !METADATA_EMAIL.matcher(text).matches()) {
      throw new SwiftExceptions.UnprocessableEntity(qualified + " must be an email address");
    }
  }

  private static void validateOptionalUri(Map<String, Object> metadata, String field) {
    if (!metadata.containsKey(field)) {
      return;
    }
    validateOptionalUri(metadata, field, "metadata." + field);
  }

  private static void validateOptionalUri(Map<?, ?> object, String field, String qualified) {
    if (!object.containsKey(field)) {
      return;
    }
    Object value = object.get(field);
    if (!(value instanceof String text) || text.isBlank()
        || text.length() > MAX_METADATA_URL_LENGTH) {
      throw new SwiftExceptions.UnprocessableEntity(qualified + " must be a URI");
    }
    try {
      URI uri = new URI(text);
      if (uri.getScheme() == null || uri.getScheme().isBlank() || uri.getUserInfo() != null
          || uri.getFragment() != null || credentialQuery(uri)) {
        throw new URISyntaxException(text, "absolute URI without user info required");
      }
    } catch (URISyntaxException e) {
      throw new SwiftExceptions.UnprocessableEntity(qualified + " must be a safe URI", e);
    }
  }

  static List<SwiftComponentService.RepositoryUrlDraft> repositoryUrls(
      Map<String, Object> metadata) {
    Object value = metadata.get("repositoryURLs");
    if (!(value instanceof List<?> list)) {
      return List.of();
    }
    LinkedHashMap<String, SwiftComponentService.RepositoryUrlDraft> result = new LinkedHashMap<>();
    for (Object raw : list) {
      String display = raw.toString();
      String normalized = normalizeRepositoryUrl(display);
      result.putIfAbsent(normalized, new SwiftComponentService.RepositoryUrlDraft(normalized, display));
    }
    return List.copyOf(result.values());
  }

  static String normalizeRepositoryUrl(String raw) {
    String trimmed = raw == null ? null : raw.trim();
    Optional<SwiftGitHubClient.Coordinates> github = SwiftGitHubClient.coordinatesFromUrl(raw);
    if (github.isPresent()
        && (trimmed == null || !trimmed.regionMatches(true, 0, "ssh://", 0, 6))) {
      return github.get().repositoryUrl().toLowerCase(Locale.ROOT);
    }
    if (raw == null || raw.isBlank() || raw.length() > MAX_METADATA_URL_LENGTH
        || raw.indexOf('\r') >= 0 || raw.indexOf('\n') >= 0) {
      throw new SwiftExceptions.UnprocessableEntity("Invalid repository URL");
    }
    try {
      URI uri = new URI(trimmed).normalize();
      if (uri.getScheme() == null || uri.getScheme().isBlank()
          || uri.getFragment() != null || uri.getQuery() != null) {
        throw new URISyntaxException(raw, "absolute URI without credentials or fragment required");
      }
      String scheme = uri.getScheme().toLowerCase(Locale.ROOT);
      String host = uri.getHost() == null ? null : uri.getHost().toLowerCase(Locale.ROOT);
      if (!REPOSITORY_URL_SCHEMES.contains(scheme) || host == null || host.isBlank()) {
        throw new URISyntaxException(raw, "supported network repository URI required");
      }
      String userInfo = uri.getUserInfo();
      if (userInfo != null
          && (!"ssh".equals(scheme) || userInfo.isBlank() || userInfo.indexOf(':') >= 0)) {
        throw new URISyntaxException(raw, "only SSH username user info is allowed");
      }
      String path = uri.getPath();
      if (path != null && path.endsWith("/")) {
        path = path.substring(0, path.length() - 1);
      }
      URI normalized = new URI(scheme, userInfo, host, uri.getPort(), path, null, null);
      return normalized.toASCIIString();
    } catch (URISyntaxException e) {
      throw new SwiftExceptions.UnprocessableEntity("Invalid repository URL", e);
    }
  }

  private static boolean credentialQuery(URI uri) {
    String query = uri.getRawQuery();
    if (query == null || query.isBlank()) {
      return false;
    }
    String decoded;
    try {
      decoded = URLDecoder.decode(query, StandardCharsets.UTF_8).toLowerCase(Locale.ROOT);
    } catch (IllegalArgumentException e) {
      return true;
    }
    for (String pair : decoded.split("&")) {
      String name = pair.substring(0, pair.indexOf('=') < 0 ? pair.length() : pair.indexOf('='))
          .replace("-", "")
          .replace("_", "");
      if (name.contains("token") || name.contains("secret") || name.contains("password")
          || name.contains("credential") || name.contains("signature")
          || name.contains("apikey") || name.contains("authorization")
          || name.startsWith("xamz")) {
        return true;
      }
    }
    return false;
  }

  Map<String, Object> readStored(String json) {
    try {
      return mapper.readValue(json == null || json.isBlank() ? "{}" : json, MAP);
    } catch (IOException e) {
      throw new IllegalStateException("Stored Swift metadata is invalid", e);
    }
  }

  String writeJson(Object value) {
    try {
      return mapper.writeValueAsString(value);
    } catch (JsonProcessingException e) {
      throw new IllegalStateException("Failed serializing Swift metadata", e);
    }
  }
}
