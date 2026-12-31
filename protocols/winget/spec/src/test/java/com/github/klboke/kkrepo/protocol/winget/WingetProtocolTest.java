package com.github.klboke.kkrepo.protocol.winget;

import static com.github.klboke.kkrepo.protocol.winget.WingetProtocol.*;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.github.klboke.kkrepo.protocol.winget.WingetSearch.Word;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

class WingetProtocolTest {
  private static ObjectNode input() {
    return parse("""
        {"PackageIdentifier":"Contoso.Tool","Versions":[{"PackageVersion":"1.0-beta",
         "DefaultLocale":{"PackageLocale":"en-US","Publisher":"Contoso","PackageName":"Tool",
           "License":"MIT","Tags":["cli"],"ShortDescription":"Test tool"},
         "Installers":[{"Architecture":"x64","InstallerType":"msi","InstallerUrl":"https://example.org/t.msi",
          "InstallerSha256":"%s","Markets":{"AllowedMarkets":["US"]},"ProductCode":"ABC","Commands":["run"],
          "AppsAndFeaturesEntries":[{"DisplayVersion":"2.0","UpgradeCode":"U","ProductCode":"DEF"}]},
          {"Architecture":"arm64","InstallerType":"msstore","MSStoreProductIdentifier":"123456789abc",
           "Markets":{"ExcludedMarkets":["US"]}}]}]}
        """.formatted("A".repeat(64)).getBytes(StandardCharsets.UTF_8));
  }

  @Test
  void installersUseVersionDirectoriesAndDisambiguateArchitectures() {
    var doc = input();
    assertEquals("Contoso.Tool/1.0-beta/t.msi", WingetInstaller.files(doc).getFirst().path());
    var installers = (ArrayNode) doc.at("/Versions/0/Installers");
    ((ObjectNode) installers.get(1)).put("InstallerUrl", "https://example.org/store.msi");
    assertEquals(1, WingetInstaller.files(doc).size());
    var second = ((ObjectNode) installers.get(0)).deepCopy().put("InstallerSha256", "b".repeat(64))
        .put("Architecture", "arm64").put("InstallerUrl", "https://example.org/arm64/t.msi");
    installers.add(second);
    var files = WingetInstaller.files(doc);
    assertEquals(2, files.size());
    assertNotEquals(files.get(0).path(), files.get(1).path());
    assertTrue(files.stream().allMatch(f -> f.path().endsWith(f.sha256() + "-t.msi")));
    second.putObject("Authentication").put("AuthenticationType", "microsoftEntraId");
    assertEquals(1, WingetInstaller.files(doc).size());
    assertTrue(WingetInstaller.filename("7z2606-x64.msi"));
    assertFalse(WingetInstaller.filename("../a.exe"));
    assertFalse(WingetInstaller.filename("manifest.json"));
  }

  @Test
  void disambiguationKeepsLongInstallerNamesDownloadable() {
    for (int length : List.of(116, 117, 130, 181)) {
      var doc = input();
      String stem = "x".repeat(length);
      var installers = (ArrayNode) doc.at("/Versions/0/Installers");
      var first = ((ObjectNode) installers.get(0)).put("InstallerUrl", "https://example.org/" + stem + ".msi");
      assertTrue(WingetInstaller.files(doc).getFirst().path().endsWith("/" + stem + ".msi"));
      installers.add(first.deepCopy().put("Architecture", "arm64").put("InstallerSha256", "b".repeat(64))
          .put("InstallerUrl", "https://example.org/arm64/" + stem + ".msi"));
      var files = WingetInstaller.files(doc);
      assertEquals(2, files.size());
      for (var file : files) {
        String name = file.path().substring(file.path().lastIndexOf('/') + 1);
        assertTrue(WingetInstaller.filename(name), name);
        assertTrue(name.startsWith(file.sha256() + "-") && name.endsWith(".msi"));
      }
      assertNotEquals(files.getFirst().path(), files.getLast().path());
    }
    assertFalse(WingetInstaller.filename("x".repeat(182) + ".msi"));
  }

  @Test
  void discoveryAndJsonLimits() {
    ObjectNode info = information("unique");
    assertEquals("none", info.at("/Authentication/AuthenticationType").textValue());
    assertEquals("1.10.0", info.at("/ServerSupportedVersions/0").textValue());
    assertEquals("Channel", info.at("/UnsupportedQueryParameters/0").textValue());
    for (String bad : List.of("{", "[]", "null", "{} {}", "{\"x\":1,\"x\":2}",
        "{\"x\":\"\\u0000\"}", "{\"a\":" + "[".repeat(33) + "]".repeat(33) + "}")) {
      assertEquals(400, assertThrows(Failure.class, () -> parse(bad.getBytes(StandardCharsets.UTF_8))).status);
    }
    assertEquals(413, assertThrows(Failure.class, () -> parse(new byte[MAX_BYTES + 1])).status);
  }

  @Test
  void checksAllVersionsAndPreservesInstallerMetadata() {
    var document = input();
    WingetManifest.validate(document, false, true);
    var us = WingetManifest.select(document, "1.0-beta", "US");
    assertEquals("msi", us.at("/Versions/0/Installers/0/InstallerType").textValue());
    assertEquals(1, us.at("/Versions/0/Installers").size());
    assertEquals(36, us.at("/Versions/0/Installers/0/InstallerIdentifier").textValue().length());
    assertEquals("msstore", WingetManifest.select(document, null, "FR")
        .at("/Versions/0/Installers/0/InstallerType").textValue());
    assertNull(WingetManifest.select(document, "1.0-BETA", null));
    assertEquals(2, WingetManifest.select(document, null, null).at("/Versions/0/Installers").size());
    ((ObjectNode) document.at("/Versions/0/Installers/0")).remove("Markets");
    assertNull(WingetManifest.select(document, null, "US"));
    var duplicate = document.withArray("Versions").get(0).deepCopy();
    document.withArray("Versions").add(duplicate);
    assertThrows(Failure.class, () -> WingetManifest.validate(document, false, true));
  }

  @Test
  void invalidIdentitiesChannelsAndInstallerCombinations() {
    for (String id : List.of("con.app", "NUL.7", "no-dot", "a..b", "a/b.c", "x ".repeat(90))) {
      assertThrows(Failure.class, () -> WingetManifest.identifier(id));
    }
    for (String v : List.of("..", "prn", "a|b", "", "x".repeat(129))) {
      assertThrows(Failure.class, () -> WingetManifest.version(v));
    }
    for (String field : List.of("Architecture", "InstallerType", "InstallerSha256", "InstallerUrl", "Scope")) {
      var doc = input();
      ((ObjectNode) doc.at("/Versions/0/Installers/0")).put(field, "invalid");
      assertThrows(Failure.class, () -> WingetManifest.validate(doc, false, true), field);
    }
    var doc = input();
    ((ObjectNode) doc.at("/Versions/0/Installers/1/Markets")).putArray("AllowedMarkets").add("GB");
    assertThrows(Failure.class, () -> WingetManifest.validate(doc, false, false));
    var channel = input();
    ((ObjectNode) channel.at("/Versions/0")).put("Channel", "beta");
    assertThrows(Failure.class, () -> WingetManifest.validate(channel, false, false));
    var store = input();
    ((ObjectNode) store.at("/Versions/0/Installers/1")).remove("MSStoreProductIdentifier");
    assertThrows(Failure.class, () -> WingetManifest.validate(store, false, false));
  }

  private static ObjectNode condition(String field, String mode, String word) {
    return object().put("PackageMatchField", field)
        .set("RequestMatch", object().put("KeyWord", word).put("MatchType", mode));
  }

  @Test
  void queryAndInclusionsFormADisjunctionAndAllFiltersShareAnInstaller() {
    var projection = WingetSearch.project(input());
    var body = object().put("MaximumResults", 1);
    body.putObject("Query").put("KeyWord", "absent").put("MatchType", "Substring");
    body.putArray("Inclusions").add(condition("PackageIdentifier", "CaseInsensitive", "contoso.tool"));
    var or = new WingetSearch(body);
    assertEquals(new WingetSearch.Candidates(null, List.of(
        new Word("contoso.tool", "|PackageIdentifier=contoso.tool|"), new Word("absent", null)), true), or.candidates());
    assertNull(or.exactId());
    assertTrue(or.matches(projection));
    var filters = body.putArray("Filters");
    filters.add(condition("Command", "Exact", "run"));
    filters.add(condition("HasInstallerType", "StartsWith", "msst"));
    assertFalse(new WingetSearch(body).matches(projection));
    filters.set(1, condition("ProductCode", "Exact", "DEF"));
    assertTrue(new WingetSearch(body).matches(projection));
    filters.add(condition("Tag", "Exact", "CLI"));
    assertFalse(new WingetSearch(body).matches(projection));
    var index = WingetSearch.terms(projection);
    assertEquals(Set.of("abc", "def"), index.get("ProductCode"));
    var fields = WingetSearch.fieldKeywords(index);
    assertTrue(fields.contains("|ProductCode=def|"));
    assertTrue(fields.contains("|HasInstallerType=ms"));
    assertFalse(fields.contains("|Tag=def|"));
    var summary = WingetSearch.summary(projection.get("Summary"));
    assertEquals("U", summary.at("/Versions/0/UpgradeCodes/0").asText());
    assertEquals("2.0", summary.at("/Versions/0/AppsAndFeaturesEntryVersions/0").asText());
    assertFalse(summary.toString().contains("InstallerUrl"));
    assertEquals(summary, WingetManifest.merge(summary, summary.deepCopy()));
  }

  @Test
  void candidateTermsIgnoreFilterOrderAndKeepTheUnionSeparate() {
    var body = object().put("FetchAllManifests", true);
    assertNull(new WingetSearch(body).candidates());
    var publisher = condition("Publisher", "Exact", "Contoso");
    var tag = condition("Tag", "Exact", "missing-tag");
    body.putObject("Query").put("KeyWord", "another-version").put("MatchType", "Substring");
    body.putArray("Filters").add(publisher).add(tag);
    var expected = new WingetSearch.Candidates(null, List.of(
        new Word("missing-tag", "|Tag=missing-tag|"), new Word("contoso", "|Publisher=contoso|")), false);
    assertEquals(expected, new WingetSearch(body).candidates());
    body.putArray("Filters").add(tag).add(publisher).add(tag);
    assertEquals(expected, new WingetSearch(body).candidates());
    body.remove("Filters");
    body.putArray("Inclusions").add(condition("PackageIdentifier", "StartsWith", "Other."));
    assertEquals(new WingetSearch.Candidates(null, List.of(
        new Word("another-version", null), new Word("other.", "|PackageIdentifier=other.")), true),
        new WingetSearch(body).candidates());
  }

  @Test
  void mandatoryTermsAreLiteralAndUnsupportedModesFail() {
    var body = object();
    ArrayNode filters = body.putArray("Filters");
    filters.add(condition("PackageIdentifier", "Exact", "Contoso.Tool"));
    assertEquals("contoso.tool", new WingetSearch(body).exactId());
    filters.set(0, condition("PackageName", "Substring", "a%!_"));
    assertEquals(List.of(new Word("a%!_", null)), new WingetSearch(body).candidates().words());
    filters.add(condition("PackageIdentifier", "StartsWith", "Contoso."));
    assertEquals(new WingetSearch.Candidates("contoso.", List.of(new Word("a%!_", null)), false),
        new WingetSearch(body).candidates());
    for (String mode : List.of("Fuzzy", "FuzzySubstring", "Wildcard")) {
      filters.set(0, condition("Command", mode, "run"));
      assertThrows(Failure.class, () -> new WingetSearch(body));
    }
    assertThrows(Failure.class, () -> new WingetSearch(object().put("MaximumResults", -1)));
    assertThrows(Failure.class, () -> new WingetSearch(object().put("FetchAllManifests", "true")));
  }

  @Test
  void granularVisibilityTracksTheLastInstallerAndWholePutDropsOmittedVersions() {
    String root = "packages/Contoso.Tool";
    var pkg = WingetResource.parse("packages");
    var input = object().put("PackageIdentifier", "Contoso.Tool");
    assertEquals("Contoso.Tool", pkg.target(input));
    var doc = pkg.mutate(null, input);
    assertEquals(409, assertThrows(Failure.class, () -> pkg.mutate(doc, input)).status);
    var versions = WingetResource.parse(root + "/versions");
    var version = (ObjectNode) input().at("/Versions/0");
    var installer = (ObjectNode) version.remove("Installers").get(0);
    versions.target(version);
    versions.mutate(doc, version);
    assertNull(WingetSearch.project(doc));
    String path = root + "/versions/1.0-beta";
    var installs = WingetResource.parse(path + "/installers");
    installs.target(installer);
    installs.mutate(doc, installer);
    assertNotNull(WingetSearch.project(doc));
    assertFalse(versions.read(doc).get(0).has("Installers"));
    var item = WingetResource.parse(path + "/installers/" + installer.get("InstallerIdentifier").asText());
    assertEquals(installer, item.read(doc));
    item.mutate(doc, null);
    assertNull(WingetManifest.select(doc, null, null));
    var full = WingetResource.parse("packageManifests/Contoso.Tool");
    assertEquals("GET", full.allowed(false));
    assertThrows(Failure.class, () -> full.target(input().put("PackageIdentifier", "Other.Tool")));
    ObjectNode next = input();
    ((ObjectNode) next.at("/Versions/0")).put("PackageVersion", "2.0");
    assertEquals("2.0", full.mutate(doc, next).at("/Versions/0/PackageVersion").asText());
    assertNull(full.mutate(doc, null));
    assertEquals(404, assertThrows(Failure.class, () -> WingetResource.parse("api/packages")).status);
  }

  @Test
  void replacingVersionMetadataKeepsTheInstallerAndOtherLocales() {
    var doc = input();
    String path = "packages/Contoso.Tool/versions/1.0-beta";
    var collection = WingetResource.parse(path + "/locales");
    var locale = object().put("PackageLocale", "de-DE").put("PackageName", "Werkzeug");
    collection.target(locale);
    collection.mutate(doc, locale);
    var resource = WingetResource.parse(path + "/locales/de-DE");
    var translated = locale.deepCopy().put("PackageName", "Neu");
    resource.target(translated);
    resource.mutate(doc, translated);
    var version = WingetResource.parse(path);
    var metadata = (ObjectNode) version.read(doc);
    ((ObjectNode) metadata.get("DefaultLocale")).put("Publisher", "New publisher");
    version.target(metadata);
    version.mutate(doc, metadata);
    assertEquals(2, doc.at("/Versions/0/Installers").size());
    assertEquals(translated, resource.read(doc));
    assertEquals("New publisher", doc.at("/Versions/0/DefaultLocale/Publisher").asText());
    assertThrows(Failure.class, () -> WingetResource.parse(path + "/unknown"));
    assertThrows(Failure.class, () -> WingetResource.parse(path + "/installers/unknown").read(doc));
    assertThrows(Failure.class, () -> WingetResource.parse("packages/X.Y").read(null));
  }

  @Test
  void rejectsInvalidInstallerDetailsAndKeepsLiteralSearchPatterns() {
    var manifest = input();
    var installer = (ObjectNode) manifest.at("/Versions/0/Installers/0");
    installer.put("SignatureSha256", "a".repeat(64)).put("InstallerLocale", "en-US");
    WingetManifest.validate(manifest, false, true);
    installer.put("InstallerLocale", "unknown-language");
    assertThrows(Failure.class, () -> WingetManifest.validate(manifest, false, false));
    installer.put("InstallerLocale", "en-US").put("InstallerUrl", "https://example.org/bad uri");
    assertThrows(Failure.class, () -> WingetManifest.validate(manifest, false, false));
    assertThrows(IllegalStateException.class, () -> stored("{"));
    assertEquals(input(), stored(input().toString()));
    var body = object();
    var filters = body.putArray("Filters");
    filters.add(condition("PackageName", "StartsWith", "Tool_"));
    assertEquals(List.of(new Word("tool_", "|PackageName=tool_")), new WingetSearch(body).candidates().words());
    filters.set(0, condition("PackageName", "CaseInsensitive", "Tool_"));
    assertEquals(List.of(new Word("tool_", "|PackageName=tool_|")), new WingetSearch(body).candidates().words());
  }
}
