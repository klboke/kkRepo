package com.github.klboke.kkrepo.protocol.winget;

import static com.github.klboke.kkrepo.protocol.winget.WingetProtocol.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/** Compile the Microsoft search tree once per request. The physical scan may overselect, never underselect. */
public final class WingetSearch {
  private static final Set<String> FIELDS = Set.of("PackageIdentifier", "PackageName", "Publisher", "Moniker",
      "Tag", "Command", "PackageFamilyName", "ProductCode", "UpgradeCode", "HasInstallerType");
  private static final Set<String> MODES = Set.of("Exact", "CaseInsensitive", "StartsWith", "Substring");
  private static final List<String> LINKS = List.of("PackageFamilyNames", "ProductCodes", "UpgradeCodes",
      "AppsAndFeaturesEntryVersions");

  private final List<Match> any = new ArrayList<>();
  private final List<Match> all = new ArrayList<>();
  private final int maximum;

  public WingetSearch(ObjectNode body) {
    only(body, "Query", "Inclusions", "Filters", "MaximumResults", "FetchAllManifests");
    if (body.has("MaximumResults")) {
      var value = body.get("MaximumResults");
      require(value.isIntegralNumber() && value.canConvertToInt() && value.intValue() >= 0, "MaximumResults");
    }
    maximum = body.path("MaximumResults").asInt();
    if (body.has("FetchAllManifests")) require(body.get("FetchAllManifests").isBoolean(), "FetchAllManifests");
    if (body.has("Query")) any.add(match(null, body.get("Query")));
    parseMatches(body, "Inclusions", any);
    parseMatches(body, "Filters", all);
    require(body.path("FetchAllManifests").asBoolean() || !any.isEmpty() || !all.isEmpty(), "search");
  }

  public int maximum() { return maximum; }

  public String exactId() {
    for (var match : all) if (match.exactId() != null) return match.exactId();
    return any.size() == 1 ? any.getFirst().exactId() : null;
  }

  public record Word(String text, String qualified) {}
  public record Candidates(String namePrefix, List<Word> words, boolean matchAny) {}

  /** Filters share an installer. Query/Inclusions may match a different version of that package. */
  public Candidates candidates() {
    var matches = all.isEmpty() ? any : all;
    if (matches.isEmpty()) return null;
    boolean disjunction = all.isEmpty() && matches.size() > 1;
    var prefix = disjunction ? null : matches.stream().filter(Match::idPrefix)
        .max(Comparator.comparingInt(m -> m.word.length())).orElse(null);
    // Canonicalize the cache key and test longer terms first for conjunctions.
    var words = matches.stream().filter(m -> m != prefix).map(Match::candidate).distinct()
        .sorted(Comparator.<Word>comparingInt(w -> w.text.length()).reversed().thenComparing(Word::text)
            .thenComparing(Word::qualified, Comparator.nullsFirst(Comparator.naturalOrder())))
        .toList();
    return new Candidates(prefix == null ? null : prefix.word, words, disjunction);
  }

  /** Delimiter characters in values can only add candidates. The final predicate checks the JSON. */
  public static String fieldKeywords(Map<String, Set<String>> terms) {
    return terms.entrySet().stream()
        .flatMap(entry -> entry.getValue().stream().map(value -> entry.getKey() + "=" + value))
        .sorted().collect(Collectors.joining("|", "|", "|"));
  }

  public static Map<String, Set<String>> terms(ObjectNode index) {
    if (index == null) return Map.of();
    var terms = new LinkedHashMap<String, Set<String>>();
    collect(index, terms);
    for (var version : index.get("Fields")) {
      collect(version, terms);
      for (var installer : version.get("Installers")) collect(installer, terms);
    }
    if (terms.values().stream().mapToInt(Set::size).sum() > 4096) throw new Failure(413, "Too many search terms");
    for (var values : terms.values()) {
      if (values.stream().anyMatch(v -> v.length() > 320)) throw new Failure(413, "Search term too long");
    }
    return terms;
  }

  private static void collect(JsonNode node, Map<String, Set<String>> terms) {
    for (String field : FIELDS) {
      if (!node.hasNonNull(field)) continue;
      var values = terms.computeIfAbsent(field, ignored -> new HashSet<>());
      JsonNode value = node.get(field);
      if (value.isArray()) value.forEach(v -> values.add(key(v.asText())));
      else values.add(key(value.asText()));
    }
  }

  private static void parseMatches(JsonNode body, String name, List<Match> matches) {
    if (!body.has(name)) return;
    require(body.get(name).isArray() && body.get(name).size() <= 64, name);
    for (JsonNode item : body.get(name)) {
      only(item, "PackageMatchField", "RequestMatch");
      String field = text(item, "PackageMatchField", 64);
      require(FIELDS.contains(field), "PackageMatchField");
      matches.add(match(field, item.path("RequestMatch")));
    }
  }

  private static Match match(String field, JsonNode node) {
    only(node, "KeyWord", "MatchType");
    String mode = text(node, "MatchType", 32);
    require(MODES.contains(mode), "MatchType");
    String word = text(node, "KeyWord", 255);
    return new Match(field, mode, mode.equals("Exact") ? word : key(word));
  }

  private record Match(String field, String mode, String word) {
    Word candidate() {
      var text = key(word);
      if (field == null || mode.equals("Substring")) return new Word(text, null);
      return new Word(text, "|" + field + "=" + text + (mode.equals("StartsWith") ? "" : "|"));
    }

    boolean idPrefix() {
      return "PackageIdentifier".equals(field) && "StartsWith".equals(mode);
    }

    String exactId() {
      return "PackageIdentifier".equals(field) && (mode.equals("Exact") || mode.equals("CaseInsensitive"))
          ? key(word) : null;
    }

    boolean matches(JsonNode root, JsonNode version, JsonNode installer) {
      if (field != null) return test(root.get(field)) || test(version.get(field)) || test(installer.get(field));
      for (String name : FIELDS) {
        if (!name.equals("HasInstallerType")
            && (test(root.get(name)) || test(version.get(name)) || test(installer.get(name)))) return true;
      }
      return false;
    }

    boolean test(JsonNode value) {
      if (value == null) return false;
      if (value.isArray()) {
        for (var item : value) if (test(item)) return true;
        return false;
      }
      if (!value.isTextual()) return false;
      return switch (mode) {
        case "Exact" -> value.asText().equals(word);
        case "CaseInsensitive" -> key(value.asText()).equals(word);
        case "StartsWith" -> key(value.asText()).startsWith(word);
        default -> key(value.asText()).contains(word);
      };
    }
  }

  public boolean matches(ObjectNode index) {
    boolean included = any.isEmpty();
    boolean filtered = all.isEmpty();
    for (var version : index.path("Fields")) {
      for (var installer : version.path("Installers")) {
        if (!included) included = any.stream().anyMatch(m -> m.matches(index, version, installer));
        if (!filtered) filtered = all.stream().allMatch(m -> m.matches(index, version, installer));
        if (included && filtered) return true;
      }
    }
    return false;
  }

  /** Store only search predicates and response metadata. Do not read installer URLs for searches. */
  public static ObjectNode project(ObjectNode document) {
    String id = document.get("PackageIdentifier").asText();
    ObjectNode index = object().put("PackageIdentifier", id);
    ObjectNode summary = index.putObject("Summary").put("PackageIdentifier", id);
    ArrayNode versions = summary.putArray("Versions");
    ArrayNode fields = index.putArray("Fields");
    for (JsonNode version : document.get("Versions")) {
      if (version.path("Installers").isEmpty()) continue;
      JsonNode locale = version.path("DefaultLocale");
      if (versions.isEmpty()) {
        summary.set("PackageName", locale.get("PackageName"));
        summary.set("Publisher", locale.get("Publisher"));
      }
      var links = versions.addObject().put("PackageVersion", version.get("PackageVersion").asText());
      var item = fields.addObject();
      for (String name : List.of("PackageName", "Publisher", "Moniker")) {
        if (locale.hasNonNull(name)) item.set(name, locale.get(name));
      }
      if (locale.hasNonNull("Tags")) item.set("Tag", locale.get("Tags"));
      var installers = item.putArray("Installers");
      for (JsonNode installer : version.get("Installers")) {
        var i = installers.addObject();
        if (installer.hasNonNull("Commands")) i.set("Command", installer.get("Commands"));
        add(i, "HasInstallerType", installer.get("InstallerType"));
        add(i, "HasInstallerType", installer.get("NestedInstallerType"));
        add(i, "PackageFamilyName", installer.get("PackageFamilyName"));
        add(i, "ProductCode", installer.get("ProductCode"));
        for (JsonNode app : installer.path("AppsAndFeaturesEntries")) {
          add(i, "ProductCode", app.get("ProductCode"));
          add(i, "UpgradeCode", app.get("UpgradeCode"));
          add(links, "AppsAndFeaturesEntryVersions", app.get("DisplayVersion"));
        }
        for (String field : List.of("PackageFamilyName", "ProductCode", "UpgradeCode")) {
          for (JsonNode code : i.path(field)) add(links, field + "s", code);
        }
      }
    }
    if (versions.isEmpty()) return null;
    if (bytes(index).length > 512 * 1024) throw new Failure(413, "Search projection too large");
    return index;
  }

  private static void add(ObjectNode parent, String name, JsonNode value) {
    if (value == null || value.isNull()) return;
    require(value.isTextual() && value.asText().length() <= 256, name);
    if (value.asText().isBlank()) return;
    var values = parent.withArray(name);
    for (var existing : values) if (existing.equals(value)) return;
    require(values.size() < 1024, name);
    values.add(value);
  }

  public static ObjectNode summary(JsonNode node) {
    ObjectNode result = object().put("PackageIdentifier", WingetManifest.identifier(text(node, "PackageIdentifier", 128)))
        .put("PackageName", text(node, "PackageName", 256)).put("Publisher", text(node, "Publisher", 256));
    var versions = result.putArray("Versions");
    var seen = new HashSet<String>();
    for (JsonNode item : WingetManifest.list(node, "Versions")) {
      WingetManifest.channel(item);
      String version = WingetManifest.version(text(item, "PackageVersion", 128));
      require(seen.add(key(version)), "duplicate version");
      var v = versions.addObject().put("PackageVersion", version);
      for (String field : LINKS) {
        for (var link : WingetManifest.list(item, field)) add(v, field, link);
      }
    }
    require(!versions.isEmpty(), "Versions");
    return result;
  }
}
