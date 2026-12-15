package com.github.klboke.kkrepo.server.security;

import static com.github.klboke.kkrepo.server.security.SecurityAttributeValues.defaultString;

import java.util.Locale;

/** Matches Nexus permission segments and wildcard actions. */
final class PermissionPattern {
  private PermissionPattern() {}

  static boolean wildcardMatches(String granted, String requested) {
    String[] grantedParts = granted.split(":");
    String[] requestedParts = requested.split(":");
    int max = Math.max(grantedParts.length, requestedParts.length);
    for (int i = 0; i < max; i++) {
      String grantedPart = i < grantedParts.length ? grantedParts[i] : "*";
      String requestedPart = i < requestedParts.length ? requestedParts[i] : "*";
      boolean matches;
      if (isFormatSegment(grantedParts, requestedParts, i)) {
        matches = formatPartMatches(grantedPart, requestedPart);
      } else if (isActionSegment(grantedParts, requestedParts, i)) {
        matches = actionPartMatches(grantedPart, requestedPart);
      } else {
        matches = partMatches(grantedPart, requestedPart);
      }
      if (!matches) {
        return false;
      }
    }
    return true;
  }

  private static boolean isFormatSegment(String[] grantedParts, String[] requestedParts, int index) {
    String grantedDomain = grantedParts.length > 1 ? grantedParts[1] : "";
    String requestedDomain = requestedParts.length > 1 ? requestedParts[1] : "";
    String domain = grantedDomain.equals(requestedDomain) ? grantedDomain : requestedDomain;
    return switch (domain) {
      case "repository-view", "repository-admin" -> index == 2;
      case "repository-content-selector" -> index == 3;
      default -> false;
    };
  }

  static boolean isActionSegment(String[] grantedParts, String[] requestedParts, int index) {
    String grantedDomain = grantedParts.length > 1 ? grantedParts[1] : "";
    String requestedDomain = requestedParts.length > 1 ? requestedParts[1] : "";
    String domain = grantedDomain.equals(requestedDomain) ? grantedDomain : requestedDomain;
    return switch (domain) {
      case "repository-view", "repository-admin" -> index == 4;
      case "repository-content-selector" -> index == 5;
      default -> index == 2 && "nexus".equals(grantedParts.length > 0 ? grantedParts[0] : "")
          && "nexus".equals(requestedParts.length > 0 ? requestedParts[0] : "");
    };
  }

  static boolean partMatches(String grantedPart, String requestedPart) {
    String requested = defaultString(requestedPart, "*").toLowerCase(Locale.ROOT);
    for (String option : defaultString(grantedPart, "*").split(",")) {
      String normalized = option.trim().toLowerCase(Locale.ROOT);
      if ("*".equals(normalized) || normalized.equals(requested)) {
        return true;
      }
    }
    return false;
  }

  static boolean formatPartMatches(String grantedPart, String requestedPart) {
    String requested = ContentSelectorExpressionEvaluator.nexusFormat(defaultString(requestedPart, "*"));
    for (String option : defaultString(grantedPart, "*").split(",")) {
      String normalized = ContentSelectorExpressionEvaluator.nexusFormat(option);
      if ("*".equals(normalized) || normalized.equals(requested)) {
        return true;
      }
    }
    return false;
  }

  private static boolean actionPartMatches(String grantedPart, String requestedPart) {
    String requested = normalizeActionPart(requestedPart);
    boolean requestedWildcard = "*".equals(defaultString(requestedPart, "*").trim());
    for (String option : defaultString(grantedPart, "*").split(",")) {
      String normalized = normalizeActionPart(option);
      if (requestedWildcard) {
        if ("*".equals(option.trim())) {
          return true;
        }
        continue;
      }
      if ("*".equals(normalized) || normalized.equals(requested)) {
        return true;
      }
    }
    return false;
  }

  private static String normalizeActionPart(String action) {
    String normalized = defaultString(action, "*").trim().toLowerCase(Locale.ROOT);
    return switch (normalized) {
      case "all" -> "*";
      case "create" -> "add";
      case "update" -> "edit";
      default -> normalized;
    };
  }

  private static boolean globMatches(String pattern, String value) {
    StringBuilder regex = new StringBuilder();
    for (char c : defaultString(pattern, "*").toCharArray()) {
      if (c == '*') {
        regex.append(".*");
      } else if (".[]{}()+-^$?|\\".indexOf(c) >= 0) {
        regex.append('\\').append(c);
      } else {
        regex.append(c);
      }
    }
    return defaultString(value, "").matches(regex.toString());
  }

  private static String stripLeadingSlashes(String value) {
    String result = defaultString(value, "");
    while (result.startsWith("/")) {
      result = result.substring(1);
    }
    return result;
  }
}
