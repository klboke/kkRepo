package com.github.klboke.kkrepo.protocol.winget;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Validation of the combined manifest schema published through {@code packageManifests}. */
class WingetManifestParserTest {
  private final ObjectMapper mapper = new ObjectMapper();
  private final WingetManifestParser parser = new WingetManifestParser();

  @Test
  void rejectsBodiesThatAreNotAJsonObject() {
    assertEquals(400, assertThrows(WingetException.class,
        () -> parser.parse((byte[]) null, mapper)).status());
    assertEquals(400, assertThrows(WingetException.class,
        () -> parser.parse(new byte[0], mapper)).status());
    assertEquals(400, assertThrows(WingetException.class,
        () -> parser.parse("{not json".getBytes(java.nio.charset.StandardCharsets.UTF_8), mapper))
        .status());
    assertEquals(400, assertThrows(WingetException.class,
        () -> parser.parse(mapper.readTree("[]"))).status());
    assertEquals(400, assertThrows(WingetException.class,
        () -> parser.parse((com.fasterxml.jackson.databind.JsonNode) null)).status());
  }

  @ParameterizedTest
  @ValueSource(strings = {
      "{\"Versions\":[]}",
      "{\"PackageIdentifier\":\"Contoso.Tool\"}",
      "{\"PackageIdentifier\":\"Contoso.Tool\",\"Versions\":{}}",
      "{\"PackageIdentifier\":\"Contoso/Tool\",\"Versions\":[]}",
      "{\"PackageIdentifier\":\"Contoso Tool\",\"Versions\":[]}",
      "{\"PackageIdentifier\":\"\",\"Versions\":[]}"})
  void rejectsInvalidIdentifiersAndVersionLists(String body) throws Exception {
    assertEquals(400, assertThrows(WingetException.class,
        () -> parser.parse(mapper.readTree(body))).status());
  }

  @Test
  void rejectsIdentifiersAndVersionsBeyondTheirLimits() throws Exception {
    String longIdentifier = "Contoso." + "a".repeat(130);
    assertEquals(400, assertThrows(WingetException.class,
        () -> parser.parse(manifestJson(longIdentifier, "1.0.0"))).status());

    String longVersion = "1.".repeat(70) + "0";
    assertEquals(400, assertThrows(WingetException.class,
        () -> parser.parse(manifestJson("Contoso.Tool", longVersion))).status());

    assertEquals(400, assertThrows(WingetException.class,
        () -> parser.parse(manifestJson("Contoso.Tool", "1.0 beta"))).status());
    assertEquals(400, assertThrows(WingetException.class,
        () -> parser.parse(manifestJson("Contoso.Tool", "1.\\u00010"))).status());
  }

  @Test
  void rejectsDuplicateVersionAndChannelIdentities() throws Exception {
    String body = """
        {"PackageIdentifier":"Contoso.Tool","Versions":[
          {"PackageIdentifier":"Contoso.Tool","PackageVersion":"1.0.0","Channel":"beta",
           "DefaultLocale":{"PackageLocale":"en-US","Publisher":"Contoso","PackageName":"Tool",
             "ShortDescription":"Contoso tool"},
           "Installers":[{"InstallerType":"msi","Architecture":"x64","InstallerUrl":"https://contoso.example/setup.msi",
             "InstallerSha256":"9f86d081884c7d659a2feaa0c55ad015a3bf4f1b2b0b822cd15d6c15b0f00a08"}]},
          {"PackageIdentifier":"Contoso.Tool","PackageVersion":"1.0.0","Channel":"Beta",
           "DefaultLocale":{"PackageLocale":"en-US","Publisher":"Contoso","PackageName":"Tool",
             "ShortDescription":"Contoso tool"},
           "Installers":[{"InstallerType":"msi","Architecture":"x64","InstallerUrl":"https://contoso.example/setup.msi",
             "InstallerSha256":"9f86d081884c7d659a2feaa0c55ad015a3bf4f1b2b0b822cd15d6c15b0f00a08"}]}]}
        """;

    WingetException error = assertThrows(WingetException.class,
        () -> parser.parse(mapper.readTree(body)));
    assertEquals(400, error.status());
    assertTrue(error.getMessage().contains("Duplicate version"));
  }

  @Test
  void rejectsVersionEntriesThatAreNotObjectsOrDisagreeWithTheManifest() throws Exception {
    assertEquals(400, assertThrows(WingetException.class,
        () -> parser.parse(mapper.readTree("""
            {"PackageIdentifier":"Contoso.Tool","Versions":["1.0.0"]}
            """))).status());

    WingetException mismatch = assertThrows(WingetException.class,
        () -> parser.parse(manifestJsonWithIdentifier("Contoso.Tool", "Fabrikam.Other", "1.0.0")));
    assertEquals(400, mismatch.status());
    assertTrue(mismatch.getMessage().contains("does not match"));
  }

  @Test
  void fillsTheVersionIdentifierWhenTheEntryOmitsIt() throws Exception {
    WingetManifest manifest = parser.parse(mapper.readTree("""
        {"PackageIdentifier":"Contoso.Tool","Versions":[
          {"PackageVersion":"1.0.0",
           "DefaultLocale":{"PackageLocale":"en-US","Publisher":"Contoso","PackageName":"Tool",
             "ShortDescription":"Contoso tool"},
           "Installers":[{"InstallerType":"msi","Architecture":"x64","InstallerUrl":"https://contoso.example/setup.msi",
             "InstallerSha256":"9f86d081884c7d659a2feaa0c55ad015a3bf4f1b2b0b822cd15d6c15b0f00a08"}]}]}
        """));

    assertEquals("Contoso.Tool", manifest.versions().getFirst().manifest().path("PackageIdentifier").asText());
  }

  @Test
  void rejectsInvalidChannelsAndLocales() throws Exception {
    assertEquals(400, assertThrows(WingetException.class,
        () -> parser.parse(manifestJsonWith("Channel", "beta/edge"))).status());
    assertEquals(400, assertThrows(WingetException.class,
        () -> parser.parse(manifestJsonWith("Channel", "x".repeat(129)))).status());

    assertEquals(400, assertThrows(WingetException.class,
        () -> parser.parse(compact("""
            {"PackageVersion":"1.0.0"}
            """))).status());
    assertEquals(400, assertThrows(WingetException.class,
        () -> parser.parse(compact("""
            {"PackageVersion":"1.0.0",
             "DefaultLocale":{"PackageLocale":"en-US","PackageName":"Tool"}}
            """))).status());
    assertEquals(400, assertThrows(WingetException.class,
        () -> parser.parse(compact("""
            {"PackageVersion":"1.0.0",
             "DefaultLocale":{"PackageLocale":"%s","Publisher":"Contoso","PackageName":"Tool"}}
            """.formatted("x".repeat(65))))).status());
    assertEquals(400, assertThrows(WingetException.class,
        () -> parser.parse(manifestJsonWithPackageName("n".repeat(513)))).status());
    assertEquals(400, assertThrows(WingetException.class,
        () -> parser.parse(manifestJsonWithPublisher("p".repeat(513)))).status());
    assertEquals(400, assertThrows(WingetException.class,
        () -> parser.parse(manifestJsonWithMoniker("m".repeat(129)))).status());
  }

  @Test
  void indexesInstallersEntriesAndDeduplicatesCaseInsensitively() throws Exception {
    WingetManifest manifest = parser.parse(mapper.readTree("""
        {"PackageIdentifier":"Contoso.Tool","Versions":[
          {"PackageIdentifier":"Contoso.Tool","PackageVersion":"1.0.0",
           "Tags":["cli","CLI","","  "],
           "Markets":["US"],
           "DefaultLocale":{"PackageLocale":"en-US","Publisher":"Contoso","PackageName":"Tool",
             "Moniker":"contoso","Tags":["cli","dev"],"Commands":["Contoso.exe","contoso.exe"],
             "ShortDescription":"Contoso tool"},
           "Installers":[
             {"InstallerType":"msi","Architecture":"x64",
              "InstallerUrl":"https://contoso.example/setup.msi",
              "InstallerSha256":"9f86d081884c7d659a2feaa0c55ad015a3bf4f1b2b0b822cd15d6c15b0f00a08",
              "PackageFamilyName":"Contoso.Tool_8wekyb3d8bbwe",
              "ProductCode":"{PRODUCT-CODE}",
              "AppsAndFeaturesEntries":[{"UpgradeCode":"{UPGRADE}","DisplayVersion":"1.0.0"}]}],
           "AppsAndFeaturesEntries":[{"ProductCode":"{OTHER-CODE}"}]}]}
        """));

    WingetIndex index = manifest.versions().getFirst().index();
    assertEquals("Contoso.Tool", index.packageIdentifier());
    assertEquals("1.0.0", index.packageVersion());
    assertEquals("", index.channel());
    assertEquals("contoso", index.moniker());
    assertEquals(java.util.List.of("cli", "dev"), index.tags());
    assertEquals(java.util.List.of("Contoso.exe"), index.commands());
    assertEquals(java.util.List.of("{PRODUCT-CODE}", "{OTHER-CODE}"), index.productCodes());
    assertEquals(java.util.List.of("{UPGRADE}"), index.upgradeCodes());
    assertEquals(java.util.List.of("1.0.0"), index.appsAndFeaturesEntryVersions());
    assertEquals(java.util.List.of("msi"), index.installerTypes());
    assertEquals(java.util.List.of("Contoso.Tool_8wekyb3d8bbwe"), index.packageFamilyNames());
    assertEquals(java.util.List.of("US"), index.markets());
    assertTrue(index.searchText().toLowerCase().contains("contoso"));
  }

  @Test
  void readIndexRejectsUnreadablePersistedSummaries() {
    assertThrows(IllegalStateException.class,
        () -> WingetManifestParser.readIndex(mapper.readTree("\"not-an-index\""), mapper));
  }

  @Test
  void rejectsVersionsWithoutUsableInstallers() throws Exception {
    String noInstallers = """
        {"PackageIdentifier":"Contoso.Tool","Versions":[
          {"PackageVersion":"1.0.0",
           "DefaultLocale":{"PackageLocale":"en-US","Publisher":"Contoso","PackageName":"Tool"}}]}
        """;
    String emptyInstallers = noInstallers.replace(
        "\"PackageName\":\"Tool\"}}", "\"PackageName\":\"Tool\",\"Installers\":[]}}");

    assertEquals(400, assertThrows(WingetException.class,
        () -> parser.parse(mapper.readTree(noInstallers))).status());
    assertEquals(400, assertThrows(WingetException.class,
        () -> parser.parse(mapper.readTree(emptyInstallers))).status());
  }

  @Test
  void rejectsInstallerEntriesMissingRequiredFields() throws Exception {
    for (String bad : new String[] {
        "{\"Architecture\":\"x64\",\"InstallerUrl\":\"https://contoso.example/setup.msi\"}",
        "{\"InstallerType\":\"msi\",\"InstallerUrl\":\"https://contoso.example/setup.msi\"}",
        "{\"InstallerType\":\"msi\",\"Architecture\":\"x64\"}",
        "{\"InstallerType\":\"nosuchtype\",\"Architecture\":\"x64\",\"InstallerUrl\":\"https://contoso.example/setup.msi\"}",
        "{\"InstallerType\":\"portable\",\"Architecture\":\"x64\",\"InstallerUrl\":\"https://contoso.example/tool.exe\"}",
        // The review case: an MSI without the artifact hash is not installable by the client.
        "{\"InstallerType\":\"msi\",\"Architecture\":\"x64\",\"InstallerUrl\":\"https://contoso.example/setup.msi\"}"}) {
      String body = """
          {"PackageIdentifier":"Contoso.Tool","Versions":[
            {"PackageVersion":"1.0.0",
             "DefaultLocale":{"PackageLocale":"en-US","Publisher":"Contoso","PackageName":"Tool",
               "ShortDescription":"Contoso tool"},
             "Installers":[%s]}]}
          """.formatted(bad);
      assertEquals(400, assertThrows(WingetException.class,
          () -> parser.parse(mapper.readTree(body))).status(), bad);
    }
  }

  @Test
  void rejectsADefaultLocaleWithoutShortDescription() throws Exception {
    String body = """
        {"PackageIdentifier":"Contoso.Tool","Versions":[
          {"PackageVersion":"1.0.0",
           "DefaultLocale":{"PackageLocale":"en-US","Publisher":"Contoso","PackageName":"Tool"},
           "Installers":[{"InstallerType":"msi","Architecture":"x64","InstallerUrl":"https://contoso.example/setup.msi",
             "InstallerSha256":"9f86d081884c7d659a2feaa0c55ad015a3bf4f1b2b0b822cd15d6c15b0f00a08"}]}]}
        """;
    WingetException error = assertThrows(WingetException.class,
        () -> parser.parse(mapper.readTree(body)));
    assertEquals(400, error.status());
    assertTrue(error.getMessage().contains("ShortDescription"));
  }

  @Test
  void collectsCommandsAcrossInstallerEntries() throws Exception {
    WingetManifest manifest = parser.parse(mapper.readTree("""
        {"PackageIdentifier":"Contoso.Tool","Versions":[
          {"PackageVersion":"1.0.0",
           "DefaultLocale":{"PackageLocale":"en-US","Publisher":"Contoso","PackageName":"Tool",
             "ShortDescription":"Contoso tool"},
           "Installers":[
             {"InstallerType":"msi","Architecture":"x64","InstallerUrl":"https://contoso.example/setup.msi",
              "InstallerSha256":"9f86d081884c7d659a2feaa0c55ad015a3bf4f1b2b0b822cd15d6c15b0f00a08",
              "Commands":["cliword","cliword"]},
             {"InstallerType":"exe","Architecture":"arm64","InstallerUrl":"https://contoso.example/tool.exe",
              "InstallerSha256":"9f86d081884c7d659a2feaa0c55ad015a3bf4f1b2b0b822cd15d6c15b0f00a08",
              "Commands":["cliexe"]}]}]}
        """));

    WingetIndex index = manifest.versions().getFirst().index();
    assertEquals(java.util.List.of("cliword", "cliexe"), index.commands());
    assertTrue(index.searchText().contains("cliword"));
    assertTrue(index.searchText().contains("cliexe"));
  }

  private com.fasterxml.jackson.databind.JsonNode compact(String versionBody) throws Exception {
    return mapper.readTree("{\"PackageIdentifier\":\"Contoso.Tool\",\"Versions\":["
        + versionBody + "]}");
  }

  private com.fasterxml.jackson.databind.JsonNode manifestJson(String identifier, String version)
      throws Exception {
    return manifestJsonWithIdentifier(identifier, identifier, version);
  }

  private com.fasterxml.jackson.databind.JsonNode manifestJsonWith(String field, String value)
      throws Exception {
    return compact("""
        {"PackageVersion":"1.0.0","%s":"%s",
         "DefaultLocale":{"PackageLocale":"en-US","Publisher":"Contoso","PackageName":"Tool"}}
        """.formatted(field, value));
  }

  private com.fasterxml.jackson.databind.JsonNode manifestJsonWithPackageName(String name)
      throws Exception {
    return compact("""
        {"PackageVersion":"1.0.0",
         "DefaultLocale":{"PackageLocale":"en-US","Publisher":"Contoso","PackageName":"%s"}}
        """.formatted(name));
  }

  private com.fasterxml.jackson.databind.JsonNode manifestJsonWithPublisher(String publisher)
      throws Exception {
    return compact("""
        {"PackageVersion":"1.0.0",
         "DefaultLocale":{"PackageLocale":"en-US","Publisher":"%s","PackageName":"Tool"}}
        """.formatted(publisher));
  }

  private com.fasterxml.jackson.databind.JsonNode manifestJsonWithMoniker(String moniker)
      throws Exception {
    return compact("""
        {"PackageVersion":"1.0.0",
         "DefaultLocale":{"PackageLocale":"en-US","Publisher":"Contoso","PackageName":"Tool",
           "Moniker":"%s"}}
        """.formatted(moniker));
  }

  private com.fasterxml.jackson.databind.JsonNode manifestJsonWithIdentifier(
      String manifestIdentifier, String versionIdentifier, String version) throws Exception {
    return mapper.readTree("""
        {"PackageIdentifier":"%s","Versions":[
          {"PackageIdentifier":"%s","PackageVersion":"%s",
           "DefaultLocale":{"PackageLocale":"en-US","Publisher":"Contoso","PackageName":"Tool"}}]}
        """.formatted(manifestIdentifier, versionIdentifier, version));
  }
}
