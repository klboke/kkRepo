package com.github.klboke.kkrepo.server.openvsx;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** Query parameters accepted by the Open VSX registry and VS Code gallery search routes. */
public record OpenVsxQuery(
    String query,
    String category,
    String targetPlatform,
    int size,
    int offset,
    String sortBy,
    String sortOrder,
    boolean includeAllVersions,
    List<String> namespaceNames,
    List<String> extensionNames,
    String extensionVersion,
    List<String> extensionIds,
    int galleryFlags) {
  private static final int INCLUDE_VERSIONS = 0x1;
  private static final int INCLUDE_VERSION_PROPERTIES = 0x10;
  private static final int INCLUDE_LATEST_VERSION_ONLY = 0x200;

  public OpenVsxQuery(
      String query, String category, String targetPlatform, int size, int offset, String sortBy,
      String sortOrder, boolean includeAllVersions, List<String> namespaceNames,
      List<String> extensionNames, String extensionVersion, List<String> extensionIds) {
    this(query, category, targetPlatform, size, offset, sortBy, sortOrder, includeAllVersions,
        namespaceNames, extensionNames, extensionVersion, extensionIds, 0);
  }

  public OpenVsxQuery {
    namespaceNames = namespaceNames == null ? List.of() : List.copyOf(namespaceNames);
    extensionNames = extensionNames == null ? List.of() : List.copyOf(extensionNames);
    extensionIds = extensionIds == null ? List.of() : List.copyOf(extensionIds);
  }

  public static OpenVsxQuery from(HttpServletRequest request) {
    return new OpenVsxQuery(
        request.getParameter("query"),
        request.getParameter("category"),
        blankToNull(request.getParameter("targetPlatform")),
        intParam(request, "size", 18, 0, 1000),
        intParam(request, "offset", 0, 0, Integer.MAX_VALUE),
        request.getParameter("sortBy"),
        request.getParameter("sortOrder"),
        booleanParam(request, "includeAllVersions"),
        scalar(request.getParameter("namespaceName")),
        scalar(request.getParameter("extensionName")),
        request.getParameter("extensionVersion"),
        scalar(request.getParameter("extensionId")));
  }

  /** Copy of this query with another target platform, other criteria unchanged. */
  public OpenVsxQuery withTargetPlatform(String targetPlatform) {
    return new OpenVsxQuery(query, category, blankToNull(targetPlatform), size, offset, sortBy,
        sortOrder, includeAllVersions, namespaceNames, extensionNames, extensionVersion,
        extensionIds, galleryFlags);
  }

  /**
   * Applies the filter criteria carried in a VS Code gallery {@code extensionquery} POST body.
   * The gallery sends search terms, publisher, extension id/name and paging in the JSON body
   * rather than in the URL, so ignoring it makes read-only discovery return the wrong page.
   *
   * <p>Filter types follow the official default Gallery contract: 4 = ExtensionId, 5 = Category
   * and 7 = ExtensionName. Batched client queries carry several name/ID criteria, so same-typed
   * values accumulate instead of overwriting the previous one; within one field they OR, across
   * fields they AND.
   *
   * <p>VS Code sends filter 7 as a publisher-qualified name ({@code acme.demo}) when looking up an
   * extension without a UUID (see {@code extensionGalleryService.ts}); the name filter therefore
   * matches both the bare extension name and the qualified {@code namespace.name} identifier, so
   * two publishers that both publish {@code demo} can be told apart. Filter 4 carries the UUID
   * returned as {@code extensionId}; the qualified name is accepted there too.
   */
  public OpenVsxQuery withVscodeBody(byte[] body, ObjectMapper objectMapper) {
    if (body == null || body.length == 0) return this;
    try {
      JsonNode root = objectMapper.readTree(body);
      JsonNode filter = root.path("filters").path(0);
      JsonNode criteria = filter.path("criteria");
      String parsedQuery = query;
      String parsedCategory = category;
      List<String> parsedNamespaces = new ArrayList<>(namespaceNames);
      List<String> parsedNames = new ArrayList<>(extensionNames);
      List<String> parsedIds = new ArrayList<>(extensionIds);
      if (criteria.isArray()) {
        for (JsonNode criterion : criteria) {
          String value = text(criterion.path("value"));
          if (value == null) continue;
          switch (criterion.path("filterType").asInt(-1)) {
            case 4 -> addUnique(parsedIds, value);
            case 5 -> parsedCategory = value;
            case 6 -> addUnique(parsedNamespaces, value);
            case 7 -> addUnique(parsedNames, value);
            case 10 -> parsedQuery = value;
            case 11 -> parsedCategory = value;
            default -> {
              // Target/Tag/Featured and unknown filters do not map to kkrepo metadata filters.
            }
          }
        }
      }
      int parsedSize = size;
      int parsedOffset = offset;
      int pageSize = filter.path("pageSize").asInt(0);
      int pageNumber = filter.path("pageNumber").asInt(0);
      if (pageSize > 0) {
        parsedSize = Math.min(1000, pageSize);
        if (pageNumber > 0) {
          long wanted = (long) (pageNumber - 1) * parsedSize;
          parsedOffset = (int) Math.min(Integer.MAX_VALUE, Math.max(0, wanted));
        }
      }
      return new OpenVsxQuery(parsedQuery, parsedCategory, targetPlatform, parsedSize,
          parsedOffset, sortBy, sortOrder, includeAllVersions, parsedNamespaces, parsedNames,
          extensionVersion, parsedIds, root.path("flags").asInt(0));
    } catch (IOException | RuntimeException invalid) {
      throw new IllegalArgumentException("Invalid VS Code gallery query", invalid);
    }
  }

  private static void addUnique(List<String> values, String value) {
    if (!values.stream().anyMatch(value::equalsIgnoreCase)) {
      values.add(value);
    }
  }

  private static String text(JsonNode value) {
    if (value == null || value.isMissingNode() || value.isNull()) return null;
    String text = value.asText();
    return text == null || text.isBlank() ? null : text;
  }

  /** Whether the gallery client asked for every version rather than the latest per platform. */
  boolean galleryAllVersions() {
    return (galleryFlags & INCLUDE_LATEST_VERSION_ONLY) == 0
        && (galleryFlags & (INCLUDE_VERSIONS | INCLUDE_VERSION_PROPERTIES)) != 0;
  }

  boolean matches(String namespace, String name, String version) {
    if (!extensionIds.isEmpty()) {
      String galleryId = OpenVsxExtensionView.galleryId(namespace, name);
      if (extensionIds.stream().noneMatch(id -> id.equalsIgnoreCase(namespace + "." + name)
          || id.equalsIgnoreCase(galleryId))) {
        return false;
      }
    }
    if (!namespaceNames.isEmpty()
        && namespaceNames.stream().noneMatch(candidate -> candidate.equalsIgnoreCase(namespace))) {
      return false;
    }
    if (!extensionNames.isEmpty()
        && extensionNames.stream().noneMatch(candidate ->
            candidate.equalsIgnoreCase(name)
                || candidate.equalsIgnoreCase(namespace + "." + name))) {
      return false;
    }
    return extensionVersion == null || extensionVersion.isBlank()
        || extensionVersion.equals(version);
  }

  boolean hasTextQuery() {
    return query != null && !query.isBlank();
  }

  private static List<String> scalar(String value) {
    return value == null || value.isBlank() ? List.of() : List.of(value);
  }

  private static int intParam(
      HttpServletRequest request, String name, int fallback, int min, int max) {
    String value = request.getParameter(name);
    if (value == null || value.isBlank()) return fallback;
    try {
      int parsed = Integer.parseInt(value);
      return Math.max(min, Math.min(max, parsed));
    } catch (NumberFormatException ignored) {
      return fallback;
    }
  }

  private static boolean booleanParam(HttpServletRequest request, String name) {
    String value = request.getParameter(name);
    return "true".equalsIgnoreCase(value) || "1".equals(value);
  }

  private static String blankToNull(String value) {
    return value == null || value.isBlank() ? null : value;
  }
}
