package com.github.klboke.kkrepo.protocol.winget;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Search semantics of the reference REST source: the query matches the indexed fields, inclusions
 * are OR-ed, filters are AND-ed, and pagination advances by consumed identifiers rather than by the
 * whole candidate batch.
 */
class WingetSearchTest {
  private final ObjectMapper mapper = new ObjectMapper();
  private final WingetManifestParser parser = new WingetManifestParser();

  @Test
  void searchPageGroupsVersionsAndReportsConsumedIdentifiers() throws Exception {
    List<WingetIndex> indexes = List.of(
        index("Contoso.Tool", "2.0.0", "Tool", "Contoso", List.of("cli")),
        index("Contoso.Tool", "1.0.0", "Tool", "Contoso", List.of("cli")),
        index("Fabrikam.Other", "1.0.0", "Other", "Fabrikam", List.of("db")),
        index("Northwind.Third", "1.0.0", "Third", "Northwind", List.of("db")));

    WingetSearch.Page page = WingetSearch.searchPage(indexes, request("{}"), 1);

    assertEquals(1, page.packages().size());
    assertEquals("Contoso.Tool", page.packages().getFirst().packageIdentifier());
    // Versions are ordered with WinGet semantics even when the scan order differs.
    assertEquals(List.of("1.0.0", "2.0.0"), page.packages().getFirst().versions().stream()
        .map(WingetVersionSummary::packageVersion)
        .toList());
    // The cursor stops at the identifier that filled the page, not at the end of the batch.
    assertEquals(1, page.consumedIdentifiers());
  }

  @Test
  void emptyBatchesAndNonPositiveLimitsReturnNoPage() throws Exception {
    assertEquals(0, WingetSearch.searchPage(List.of(), request("{}"), 10).packages().size());
    assertEquals(0, WingetSearch.searchPage(null, request("{}"), 10).packages().size());
    assertEquals(0, WingetSearch.searchPage(
        List.of(index("Contoso.Tool", "1.0.0", "Tool", "Contoso", List.of())), request("{}"), 0)
        .packages().size());
    assertEquals(List.of(), new WingetSearch.Page(null, 0).packages());
  }

  @Test
  void identifiersWithoutAnyMatchingVersionAreSkipped() throws Exception {
    List<WingetIndex> indexes = List.of(
        index("Contoso.Tool", "1.0.0", "Tool", "Contoso", List.of()),
        index("Fabrikam.Other", "1.0.0", "Other", "Fabrikam", List.of()));
    WingetSearch.Page page = WingetSearch.searchPage(
        indexes, request("{\"Query\":{\"KeyWord\":\"Fabrikam\",\"MatchType\":\"Substring\"}}"), 10);

    assertEquals(1, page.packages().size());
    assertEquals("Fabrikam.Other", page.packages().getFirst().packageIdentifier());
  }

  @Test
  void queryMatchesEveryIndexedFieldWithTheRequestedMatchType() throws Exception {
    WingetIndex tool = index("Contoso.Tool", "1.0.0", "Tool", "Contoso", List.of("cli", "database"));

    assertTrue(WingetSearch.matches(tool, request("{\"Query\":{\"KeyWord\":\"contoso\",\"MatchType\":\"SubstringIgnoreCase\"}}")));
    assertTrue(WingetSearch.matches(tool, request("{\"Query\":{\"KeyWord\":\"Contoso.Tool\",\"MatchType\":\"Exact\"}}")));
    assertTrue(WingetSearch.matches(tool, request("{\"Query\":{\"KeyWord\":\"contoso.tool\",\"MatchType\":\"CaseInsensitive\"}}")));
    assertTrue(WingetSearch.matches(tool, request("{\"Query\":{\"KeyWord\":\"Contoso\",\"MatchType\":\"StartsWith\"}}")));
    assertTrue(WingetSearch.matches(tool, request("{\"Query\":{\"KeyWord\":\"data\",\"MatchType\":\"Substring\"}}")));
    assertFalse(WingetSearch.matches(tool, request("{\"Query\":{\"KeyWord\":\"contoso\",\"MatchType\":\"Exact\"}}")));
    // A blank keyword matches everything, like the reference implementation.
    assertTrue(WingetSearch.matches(tool, new WingetSearchRequest(
        new WingetSearchRequest.SearchMatch(" ", WingetSearchRequest.MatchType.EXACT),
        null, null, 10, false)));
  }

  @Test
  void inclusionsAreOredAndFiltersAreAnded() throws Exception {
    WingetIndex tool = index("Contoso.Tool", "1.0.0", "Tool", "Contoso", List.of("cli"));

    String body = """
        {"Inclusions":[
           {"PackageMatchField":"PackageIdentifier","RequestMatch":{"KeyWord":"Fabrikam.Other","MatchType":"Exact"}},
           {"PackageMatchField":"Publisher","RequestMatch":{"KeyWord":"Contoso","MatchType":"Exact"}}],
         "Filters":[
           {"PackageMatchField":"Tag","RequestMatch":{"KeyWord":"cli","MatchType":"Exact"}}]}
        """;
    assertTrue(WingetSearch.matches(tool, request(body)));

    // The same inclusion set with a filter that the candidate does not satisfy must not match.
    String mismatchedFilter = """
        {"Inclusions":[
           {"PackageMatchField":"Publisher","RequestMatch":{"KeyWord":"Contoso","MatchType":"Exact"}}],
         "Filters":[
           {"PackageMatchField":"Tag","RequestMatch":{"KeyWord":"db","MatchType":"Exact"}}]}
        """;
    assertFalse(WingetSearch.matches(tool, request(mismatchedFilter)));

    // A non-empty inclusion set that matches nothing rejects the candidate.
    assertFalse(WingetSearch.matches(tool, request("""
        {"Inclusions":[
           {"PackageMatchField":"Publisher","RequestMatch":{"KeyWord":"Fabrikam","MatchType":"Exact"}}]}
        """)));
  }

  @Test
  void packageMatchFieldsResolveAgainstTheirOwnColumn() throws Exception {
    WingetIndex tool = index("Contoso.Tool", "1.0.0", "Tool", "Contoso", List.of("cli"));

    assertTrue(WingetSearch.matches(tool, filter("PackageName", "Tool")));
    assertTrue(WingetSearch.matches(tool, filter("Publisher", "Contoso")));
    assertTrue(WingetSearch.matches(tool, filter("PackageIdentifier", "Contoso.Tool")));
    assertTrue(WingetSearch.matches(tool, filter("Tag", "cli")));
    assertTrue(WingetSearch.matches(tool, filter("Moniker", "tool")));
    assertTrue(WingetSearch.matches(tool, filter("HasInstallerType", "msi")));
    // Columns the sample candidate leaves empty cannot satisfy a filter.
    assertFalse(WingetSearch.matches(tool, filter("Command", "contoso.exe")));
    assertFalse(WingetSearch.matches(tool, filter("Market", "US")));
    assertFalse(WingetSearch.matches(tool, filter("ProductCode", "{PRODUCT-CODE}")));
    assertFalse(WingetSearch.matches(tool, filter("UpgradeCode", "{UPGRADE-CODE}")));
    assertFalse(WingetSearch.matches(
        tool, filter("NormalizedPackageNameAndPublisher", "contoso tool")));
  }

  @Test
  void prefilterTermsSplitsLowercasesAndCapsTheTermList() throws Exception {
    assertEquals(List.of("contoso", "tool"),
        WingetSearch.prefilterTerms(request("{\"Query\":{\"KeyWord\":\"  Contoso   Tool \"}}")));
    assertEquals(List.of(), WingetSearch.prefilterTerms(request("{}")));
    assertEquals(List.of(), WingetSearch.prefilterTerms(null));
    assertEquals(8, WingetSearch.prefilterTerms(
        request("{\"Query\":{\"KeyWord\":\"a b c d e f g h i j\"}}")).size());
  }

  private WingetSearchRequest request(String json) throws Exception {
    return WingetSearchRequest.parse(mapper.readTree(json));
  }

  private WingetSearchRequest filter(String field, String keyword) throws Exception {
    return request("""
        {"Filters":[{"PackageMatchField":"%s","RequestMatch":{"KeyWord":"%s","MatchType":"Exact"}}]}
        """.formatted(field, keyword));
  }

  private WingetIndex index(
      String identifier, String version, String name, String publisher, List<String> tags)
      throws Exception {
    WingetManifest manifest = parser.parse(mapper.readTree("""
        {"PackageIdentifier":"%s","Versions":[
          {"PackageIdentifier":"%s","PackageVersion":"%s",
           "DefaultLocale":{"PackageLocale":"en-US","Publisher":"%s","PackageName":"%s","Moniker":"%s"},
           "Tags":%s,
           "Installers":[{"InstallerType":"msi"}]}]}
        """.formatted(identifier, identifier, version, publisher, name,
        name.toLowerCase(), tags.stream().map(tag -> "\"" + tag + "\"").toList())));
    return manifest.versions().getFirst().index();
  }
}
