package com.github.klboke.kkrepo.server.securityscan;

import com.github.klboke.kkrepo.persistence.jdbc.api.SecurityScanDao;
import com.github.klboke.kkrepo.server.securityscan.SecurityScanManagementService.CursorPage;
import java.util.List;
import java.util.function.Function;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/** Shared paging, query normalization and error responses for scan management. */
final class SecurityScanRequests {
  private static final int MAX_QUERY_LENGTH = 200;

  private SecurityScanRequests() {}

  static int limit(int requested) {
    return Math.max(1, Math.min(requested <= 0 ? 50 : requested, 200));
  }

  static String normalizedQuery(String query) {
    if (blank(query)) return null;
    String normalized = query.trim();
    if (normalized.length() > MAX_QUERY_LENGTH) {
      throw badRequest("Search query must not exceed " + MAX_QUERY_LENGTH + " characters");
    }
    return normalized;
  }

  static <T> CursorPage<T> cursorPage(
      List<T> candidates, int requestedLimit, Function<T, Long> id) {
    int safeLimit = limit(requestedLimit);
    boolean hasMore = candidates.size() > safeLimit;
    List<T> items = candidates.stream().limit(safeLimit).toList();
    Long nextAfter =
        hasMore && !items.isEmpty() ? id.apply(items.getLast()) : null;
    return new CursorPage<>(items, nextAfter);
  }

  static Long positive(Long value) {
    return value == null ? null : Math.max(1, value);
  }

  static <T> T value(T value, T fallback) {
    return value == null ? fallback : value;
  }

  static boolean blank(String value) {
    return value == null || value.isBlank();
  }

  static String trim(String value) {
    return blank(value) ? null : value.trim();
  }

  static ResponseStatusException badRequest(String message) {
    return new ResponseStatusException(HttpStatus.BAD_REQUEST, message);
  }

  static ResponseStatusException conflict(String message) {
    return new ResponseStatusException(HttpStatus.CONFLICT, message);
  }

  static ResponseStatusException notFound(String message) {
    return new ResponseStatusException(HttpStatus.NOT_FOUND, message);
  }
}
