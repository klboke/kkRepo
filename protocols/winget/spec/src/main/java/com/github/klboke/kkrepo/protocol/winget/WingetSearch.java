package com.github.klboke.kkrepo.protocol.winget;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** Evaluates WinGet manifest search requests against rebuilt package indexes. */
public final class WingetSearch {
  private WingetSearch() {}

  /**
   * Returns matching packages, at most {@code limit}, preserving the incoming package order.
   *
   * <p>Inclusions are OR-ed, Filters are AND-ed, and {@code Query} is matched against the same
   * fields the reference REST source indexes.
   */
  public record Page(List<WingetPackage> packages, int consumedIdentifiers) {
    public Page {
      packages = packages == null ? List.of() : List.copyOf(packages);
    }
  }

  public static List<WingetPackage> search(
      List<WingetIndex> indexes, WingetSearchRequest request, int limit) {
    return searchPage(indexes, request, limit).packages();
  }

  /**
   * Returns matching packages and how many package identifiers were consumed before the page was
   * full. Callers paginating over a SQL identifier batch must advance their cursor by {@code
   * consumedIdentifiers}, not by the whole batch.
   */
  public static Page searchPage(
      List<WingetIndex> indexes, WingetSearchRequest request, int limit) {
    if (indexes == null || indexes.isEmpty() || limit <= 0) {
      return new Page(List.of(), 0);
    }
    Map<String, List<WingetIndex>> grouped = new LinkedHashMap<>();
    for (WingetIndex index : indexes) {
      // Versions published with a different identifier casing belong to the same package.
      grouped.computeIfAbsent(index.packageIdentifier().toLowerCase(Locale.ROOT),
          ignored -> new ArrayList<>()).add(index);
    }
    List<WingetPackage> results = new ArrayList<>();
    int consumed = 0;
    for (List<WingetIndex> versions : grouped.values()) {
      consumed++;
      List<WingetIndex> matched = new ArrayList<>();
      for (WingetIndex version : versions) {
        if (matches(version, request)) {
          matched.add(version);
        }
      }
      if (matched.isEmpty()) {
        continue;
      }
      matched.sort(Comparator.comparing(WingetIndex::packageVersion, WingetVersions::compare)
          .thenComparing(WingetIndex::channel));
      List<WingetVersionSummary> summaries = new ArrayList<>(matched.size());
      Set<String> seen = new LinkedHashSet<>();
      for (WingetIndex version : matched) {
        String identity = version.packageVersion() + '\u0000' + WingetVersions.channelKey(version.channel());
        if (seen.add(identity)) {
          summaries.add(version.summary());
        }
      }
      WingetIndex first = matched.getFirst();
      results.add(new WingetPackage(first.packageIdentifier(), first.packageName(),
          first.publisher(), summaries));
      if (results.size() >= limit) {
        break;
      }
    }
    return new Page(results, consumed);
  }

  /**
   * Collects the coarse SQL terms for a request's free-text query.
   *
   * @deprecated use {@link #prefilterTermGroups(WingetSearchRequest)}, which unions the query with
   *     the inclusions the same way the in-memory predicate does.
   */
  @Deprecated
  public static List<String> prefilterTerms(WingetSearchRequest request) {
    if (request == null || request.query() == null || request.query().keyWord() == null) {
      return List.of();
    }
    return terms(request.query().keyWord());
  }

  /**
   * Collects the coarse SQL candidate terms as OR-ed groups: the first group carries the query
   * terms, and each inclusion filter adds one more group. A candidate qualifies for the SQL
   * prefilter when it matches every term of at least one group, mirroring the union of
   * {@code Query} and {@code Inclusions} the in-memory predicate applies.
   *
   * <p>Each term is reduced to a literal fragment the SQL LIKE prefilter can hold without false
   * negatives: any value the in-memory matcher accepts contains the fragment. A wildcard term
   * contributes the literal text before its first {@code *}/{@code ?}; when a branch of the
   * union cannot be narrowed safely (a leading glob, a blank keyword), the whole prefilter is
   * dropped so matching rows still reach the Java matcher.
   */
  public static List<List<String>> prefilterTermGroups(WingetSearchRequest request) {
    if (request == null) {
      return List.of();
    }
    List<List<String>> groups = new ArrayList<>();
    if (request.query() != null) {
      addTermGroup(groups, request.query());
    }
    for (WingetSearchRequest.PackageMatchFilter filter : request.inclusions()) {
      if (filter.requestMatch() != null) {
        addTermGroup(groups, filter.requestMatch());
      }
    }
    return groups;
  }

  private static void addTermGroup(List<List<String>> groups, WingetSearchRequest.SearchMatch match) {
    String keyword = match.keyWord();
    if (keyword == null || keyword.isBlank()) {
      // A wildcard matcher (blank keyword) matches everything, so the union degenerates to the
      // whole catalog and the SQL prefilter must not narrow it.
      groups.clear();
      return;
    }
    List<String> terms = new ArrayList<>();
    for (String term : keyword.trim().split("\\s+")) {
      if (term.isEmpty()) {
        continue;
      }
      String fragment = literalFragment(term, match.matchType());
      if (fragment == null) {
        // This term (and therefore this union branch) cannot be narrowed safely.
        groups.clear();
        return;
      }
      terms.add(fragment);
      if (terms.size() >= 8) {
        break;
      }
    }
    if (!terms.isEmpty()) {
      groups.add(terms);
    }
  }

  /**
   * The safe literal fragment of one keyword for a {@code LIKE '%fragment%'} prefilter, or null
   * when the keyword gives none. A glob matcher anchors on the whole value, so every value it
   * accepts still contains the literal text before the first {@code *}/{@code ?}; the other
   * match types (exact, starts-with, substring, fuzzy) all imply containment of the keyword.
   */
  private static String literalFragment(String term, WingetSearchRequest.MatchType matchType) {
    String lower = term.toLowerCase(Locale.ROOT);
    if (matchType != WingetSearchRequest.MatchType.WILDCARD) {
      return lower;
    }
    int cut = -1;
    for (int index = 0; index < lower.length(); index++) {
      char character = lower.charAt(index);
      if (character == '*' || character == '?') {
        cut = index;
        break;
      }
    }
    String prefix = cut < 0 ? lower : lower.substring(0, cut);
    return prefix.isEmpty() ? null : prefix;
  }

  private static List<String> terms(String keyword) {
    List<String> terms = new ArrayList<>();
    for (String term : keyword.trim().split("\\s+")) {
      if (!term.isEmpty()) {
        terms.add(term.toLowerCase(Locale.ROOT));
      }
      if (terms.size() >= 8) {
        break;
      }
    }
    return terms;
  }

  public static boolean matches(WingetIndex index, WingetSearchRequest request) {
    // Query and Inclusions are a union (either one may match), then Filters are AND-ed on top.
    boolean base;
    if (request.inclusions().isEmpty()) {
      base = request.query() == null || matchesQuery(index, request.query());
    } else {
      base = (request.query() != null && matchesQuery(index, request.query()))
          || request.inclusions().stream().anyMatch(filter -> matchesFilter(index, filter));
    }
    if (!base) {
      return false;
    }
    return request.filters().stream().allMatch(filter -> matchesFilter(index, filter));
  }

  private static boolean matchesQuery(WingetIndex index, WingetSearchRequest.SearchMatch query) {
    List<String> values = new ArrayList<>();
    values.add(index.packageIdentifier());
    values.add(index.packageName());
    values.add(index.publisher());
    values.add(index.moniker());
    values.addAll(index.tags());
    values.addAll(index.commands());
    values.addAll(index.packageFamilyNames());
    values.addAll(index.productCodes());
    values.addAll(index.upgradeCodes());
    return matchesAny(values, query);
  }

  private static boolean matchesFilter(
      WingetIndex index, WingetSearchRequest.PackageMatchFilter filter) {
    List<String> values = switch (filter.packageMatchField()) {
      case PACKAGE_IDENTIFIER -> List.of(index.packageIdentifier());
      case PACKAGE_NAME -> List.of(index.packageName());
      case PUBLISHER -> List.of(index.publisher());
      case MONIKER -> List.of(index.moniker());
      case TAG -> index.tags();
      case COMMAND -> index.commands();
      case PACKAGE_FAMILY_NAME -> index.packageFamilyNames();
      case PRODUCT_CODE -> index.productCodes();
      case UPGRADE_CODE -> index.upgradeCodes();
      case NORMALIZED_PACKAGE_NAME_AND_PUBLISHER -> List.of(index.normalizedPackageNameAndPublisher());
      case MARKET -> index.markets();
      case HAS_INSTALLER_TYPE -> index.installerTypes();
    };
    return matchesAny(values, filter.requestMatch());
  }

  /** Case-insensitive glob with '*' and '?'; every other character matches literally. */
  private static boolean wildcardMatches(String value, String keyword) {
    StringBuilder pattern = new StringBuilder();
    for (char character : keyword.toLowerCase(Locale.ROOT).toCharArray()) {
      switch (character) {
        case '*' -> pattern.append(".*");
        case '?' -> pattern.append('.');
        default -> {
          if ("\\[](){}.+^$|".indexOf(character) >= 0) {
            pattern.append('\\');
          }
          pattern.append(character);
        }
      }
    }
    // String.matches anchors on the whole value.
    return value.toLowerCase(Locale.ROOT).matches(pattern.toString());
  }

  private static boolean matchesAny(List<String> values, WingetSearchRequest.SearchMatch match) {
    String keyword = match.keyWord();
    if (keyword == null || keyword.isBlank()) {
      return true;
    }
    for (String value : values) {
      if (value == null) {
        continue;
      }
      switch (match.matchType()) {
        case EXACT -> {
          if (value.equals(keyword)) return true;
        }
        case CASE_INSENSITIVE -> {
          if (value.equalsIgnoreCase(keyword)) return true;
        }
        case STARTS_WITH -> {
          // Case-insensitive like the reference client: `winget search cont` finds Contoso.Tool.
          if (value.toLowerCase(Locale.ROOT).startsWith(keyword.toLowerCase(Locale.ROOT))) {
            return true;
          }
        }
        case SUBSTRING -> {
          // The default CLI query type must not miss mixed-case packages.
          if (value.toLowerCase(Locale.ROOT).contains(keyword.toLowerCase(Locale.ROOT))) {
            return true;
          }
        }
        case SUBSTRING_IGNORE_CASE -> {
          if (value.toLowerCase(Locale.ROOT).contains(keyword.toLowerCase(Locale.ROOT))) {
            return true;
          }
        }
        case WILDCARD -> {
          // The 1.10 REST schema's glob: '*' and '?' on top of a case-insensitive match.
          if (wildcardMatches(value, keyword)) {
            return true;
          }
        }
        case FUZZY, FUZZY_SUBSTRING -> {
          // Documented limitation: evaluated as a case-insensitive substring match because the
          // server does not implement edit-distance scoring; the schema types stay accepted so a
          // proxy forwards them to upstreams that support them.
          if (value.toLowerCase(Locale.ROOT).contains(keyword.toLowerCase(Locale.ROOT))) {
            return true;
          }
        }
      }
    }
    return false;
  }
}
