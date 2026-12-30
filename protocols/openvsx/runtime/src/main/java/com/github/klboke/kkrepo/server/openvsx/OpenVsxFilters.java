package com.github.klboke.kkrepo.server.openvsx;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** Shared search filtering for hosted, proxy and group Open VSX views. */
final class OpenVsxFilters {
  private OpenVsxFilters() {
  }

  static List<OpenVsxExtensionView> apply(
      List<OpenVsxExtensionView> views, OpenVsxQuery query) {
    List<OpenVsxExtensionView> filtered = new ArrayList<>();
    for (OpenVsxExtensionView view : views) {
      if (!query.matches(view.namespace(), view.name(), view.version())) continue;
      if (!matchesTargetPlatform(view, query.targetPlatform())) continue;
      if (query.hasTextQuery() && !matchesText(view, query.query())) continue;
      if (query.category() != null && !query.category().isBlank()
          && !categories(view).contains(query.category())) {
        continue;
      }
      filtered.add(view);
    }
    return filtered;
  }

  /**
   * A target filter keeps only versions that can serve that platform: the exact build or the
   * universal package. An extension without any matching version is not a search result.
   */
  private static boolean matchesTargetPlatform(OpenVsxExtensionView view, String targetPlatform) {
    return targetPlatform == null || targetPlatform.isBlank()
        || view.universal() || targetPlatform.equals(view.targetPlatform());
  }

  private static boolean matchesText(OpenVsxExtensionView view, String query) {
    String needle = query.toLowerCase(Locale.ROOT);
    return view.name().toLowerCase(Locale.ROOT).contains(needle)
        || (view.displayName() != null
            && view.displayName().toLowerCase(Locale.ROOT).contains(needle))
        || (view.description() != null
            && view.description().toLowerCase(Locale.ROOT).contains(needle))
        || view.namespace().toLowerCase(Locale.ROOT).contains(needle);
  }

  static List<String> categories(OpenVsxExtensionView view) {
    Object value = view.packageJson().get("categories");
    if (value instanceof List<?> list) {
      Set<String> categories = new LinkedHashSet<>();
      for (Object entry : list) {
        if (entry != null) categories.add(entry.toString());
      }
      return List.copyOf(categories);
    }
    return List.of();
  }
}
