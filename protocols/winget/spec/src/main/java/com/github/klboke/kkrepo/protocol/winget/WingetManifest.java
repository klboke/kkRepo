package com.github.klboke.kkrepo.protocol.winget;

import static com.github.klboke.kkrepo.protocol.winget.WingetProtocol.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.net.URI;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

/** A package is a single atomic document. Only complete versions enter client-facing views. */
public final class WingetManifest {
  private static final Pattern ID = Pattern.compile(
      "[^.\\s\\\\/:*?\"<>|\\p{Cntrl}]{1,32}(\\.[^.\\s\\\\/:*?\"<>|\\p{Cntrl}]{1,32}){1,7}");
  private static final Pattern VERSION_TEXT = Pattern.compile("[^\\\\/:*?\"<>|\\p{Cntrl}]{1,128}");
  private static final Pattern LOCALE = Pattern.compile("([a-zA-Z]{2}|[iIxX]-[a-zA-Z]{1,8})(-[a-zA-Z0-9]{1,8})*");
  private static final Set<String> TYPES = Set.of("msix", "msi", "appx", "exe", "inno", "nullsoft",
      "wix", "burn", "portable", "zip", "pwa", "msstore");
  private static final Set<String> ARCH = Set.of("x86", "x64", "arm", "arm64", "neutral");

  private WingetManifest() {}

  public static String identifier(String id) {
    require(id != null && id.length() <= 128 && ID.matcher(id).matches(), "PackageIdentifier");
    return id;
  }

  public static String version(String value) {
    require(value != null && !value.isBlank() && !value.equals(".") && !value.equals("..")
        && VERSION_TEXT.matcher(value).matches(), "PackageVersion");
    return value;
  }

  public static String market(String value) {
    require(value != null && value.matches("[A-Z]{2}"), "Market");
    return value;
  }

  public static String validate(ObjectNode manifest, boolean partial, boolean assignIds) {
    String id = identifier(text(manifest, "PackageIdentifier", 128));
    JsonNode versions = manifest.path("Versions");
    require(versions.isArray() && (partial || !versions.isEmpty()), "Versions");
    var seen = new HashSet<String>();
    for (JsonNode v : versions) {
      require(seen.add(key(version(text(v, "PackageVersion", 128)))), "duplicate version");
      channel(v);
      var locales = new HashSet<String>();
      JsonNode primary = v.path("DefaultLocale");
      locales.add(locale(primary));
      text(primary, "Publisher", 256);
      text(primary, "PackageName", 256);
      text(primary, "License", 512);
      text(primary, "ShortDescription", 2048);
      for (JsonNode l : list(v, "Locales")) {
        require(locales.add(locale(l)) && !l.has("Moniker"), "Locales");
      }
      var installers = new HashSet<String>();
      JsonNode entries = list(v, "Installers");
      require(partial || !entries.isEmpty(), "Installers");
      for (JsonNode entry : entries) {
        installer(entry);
        if (assignIds && !entry.hasNonNull("InstallerIdentifier")) {
          ((ObjectNode) entry).put("InstallerIdentifier", UUID.randomUUID().toString());
        }
        if (entry.hasNonNull("InstallerIdentifier")) {
          String value = text(entry, "InstallerIdentifier", 128);
          require(VERSION_TEXT.matcher(value).matches() && installers.add(key(value)), "InstallerIdentifier");
        }
      }
    }
    if (bytes(manifest).length > MAX_BYTES - 64) throw new Failure(413, "Manifest too large");
    return id;
  }

  static void channel(JsonNode version) {
    require(!version.hasNonNull("Channel") || (version.get("Channel").isTextual()
        && version.get("Channel").asText().isEmpty()), "Channel");
  }

  static JsonNode list(JsonNode parent, String field) {
    JsonNode array = parent.path(field);
    if (array.isMissingNode() || array.isNull()) return array();
    require(array.isArray() && array.size() <= 1024, field);
    return array;
  }

  private static String locale(JsonNode locale) {
    String name = text(locale, "PackageLocale", 20);
    require(LOCALE.matcher(name).matches(), "PackageLocale");
    strings(locale, "Tags");
    for (String field : Set.of("Publisher", "PackageName", "Moniker")) {
      if (locale.hasNonNull(field)) text(locale, field, 256);
    }
    return key(name);
  }

  private static void strings(JsonNode object, String name) {
    for (var value : list(object, name)) {
      require(value.isTextual() && !value.asText().isBlank() && value.asText().length() <= 256, name);
    }
  }

  private static void installer(JsonNode entry) {
    require(ARCH.contains(text(entry, "Architecture", 16)), "Architecture");
    String type = text(entry, "InstallerType", 16);
    require(TYPES.contains(type), "InstallerType");
    if ("msstore".equals(type)) {
      require(text(entry, "MSStoreProductIdentifier", 12).matches("[a-zA-Z0-9]{12}"), "MSStoreProductIdentifier");
    } else {
      require(text(entry, "InstallerSha256", 64).matches("[a-fA-F0-9]{64}"), "InstallerSha256");
      try {
        URI url = URI.create(text(entry, "InstallerUrl", 2048));
        require(url.getHost() != null && url.getUserInfo() == null
            && ("https".equalsIgnoreCase(url.getScheme()) || "http".equalsIgnoreCase(url.getScheme())),
            "InstallerUrl");
      } catch (IllegalArgumentException e) {
        throw new Failure(400, "Invalid InstallerUrl");
      }
    }
    strings(entry, "Commands");
    for (var app : list(entry, "AppsAndFeaturesEntries")) require(app.isObject(), "AppsAndFeaturesEntries");
    if (entry.hasNonNull("Markets")) {
      JsonNode markets = entry.get("Markets");
      only(markets, "AllowedMarkets", "ExcludedMarkets");
      require(markets.hasNonNull("AllowedMarkets") != markets.hasNonNull("ExcludedMarkets"), "Markets");
      for (var code : list(markets, markets.hasNonNull("AllowedMarkets") ? "AllowedMarkets" : "ExcludedMarkets")) {
        market(code.asText());
      }
    }
  }

  private static boolean available(JsonNode installer, String market) {
    if (market == null) return true;
    JsonNode markets = installer.path("Markets");
    if (!markets.isObject()) return false;
    boolean allowed = markets.hasNonNull("AllowedMarkets");
    for (var code : markets.path(allowed ? "AllowedMarkets" : "ExcludedMarkets")) {
      if (code.asText().equals(market)) return allowed;
    }
    return !allowed;
  }

  public static ObjectNode select(ObjectNode manifest, String version, String market) {
    ObjectNode result = object().put("PackageIdentifier", manifest.path("PackageIdentifier").asText());
    ArrayNode versions = result.putArray("Versions");
    for (JsonNode v : manifest.path("Versions")) {
      if (version != null && !version.equalsIgnoreCase(v.path("PackageVersion").asText())) continue;
      ArrayNode selected = array();
      for (JsonNode installer : v.path("Installers")) {
        if (available(installer, market)) selected.add(installer);
      }
      if (!selected.isEmpty()) {
        ObjectNode copy = object().setAll((ObjectNode) v);
        copy.set("Installers", selected);
        versions.add(copy);
      }
    }
    return versions.isEmpty() ? null : result;
  }

  /** The first member owns each complete version, including its hashes, URLs and locales. */
  public static ObjectNode merge(ObjectNode first, ObjectNode next) {
    var seen = new HashSet<String>();
    ArrayNode versions = first.withArray("Versions");
    versions.forEach(v -> seen.add(key(v.get("PackageVersion").asText())));
    for (var v : next.path("Versions")) {
      if (seen.add(key(v.get("PackageVersion").asText()))) versions.add(v);
    }
    if (versions.size() > 1024) throw new Failure(503, "Too many versions");
    return first;
  }
}
