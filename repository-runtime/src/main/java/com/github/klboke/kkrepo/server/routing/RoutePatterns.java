package com.github.klboke.kkrepo.server.routing;

/**
 * Overlap between route path patterns: {@code **}, a trailing prefix {@code a/**} (which also
 * matches {@code a}) or an exact path. The most specific pattern wins at dispatch, so an overlapping
 * route of another owner would silently take its requests.
 */
final class RoutePatterns {
  private RoutePatterns() {}

  /** Whether at least one request path matches both patterns. */
  static boolean overlap(String left, String right) {
    return covers(left, base(right)) || covers(right, base(left));
  }

  /** Shortest path the pattern matches; two prefixes overlap only when one contains the other. */
  private static String base(String pattern) {
    return pattern.endsWith("/**") ? pattern.substring(0, pattern.length() - 3) : pattern;
  }

  private static boolean covers(String pattern, String path) {
    if (RepositoryProtocolRoute.ANY_PATH.equals(pattern)) return true;
    String base = base(pattern);
    return path.equals(base) || (pattern.endsWith("/**") && path.startsWith(base + "/"));
  }
}
