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
  void substringAndStartsWithSearchesAreCaseInsensitive() throws Exception {
    // The default CLI query for `winget search contoso` uses Substring and must not miss
    // a mixed-case package.
    WingetIndex tool = index("Contoso.Tool", "1.0.0", "Tool", "Contoso", List.of("cli"));

    assertTrue(WingetSearch.matches(tool,
        request("{\"Query\":{\"KeyWord\":\"contoso\",\"MatchType\":\"Substring\"}}")));
    assertTrue(WingetSearch.matches(tool,
        request("{\"Query\":{\"KeyWord\":\"CONTOSO\",\"MatchType\":\"Substring\"}}")));
    assertTrue(WingetSearch.matches(tool,
        request("{\"Query\":{\"KeyWord\":\"cont\",\"MatchType\":\"StartsWith\"}}")));
    assertTrue(WingetSearch.matches(tool,
        request("{\"Query\":{\"KeyWord\":\"TOOL\",\"MatchType\":\"StartsWith\"}}")));
    // Exact stays case-sensitive.
    assertFalse(WingetSearch.matches(tool,
        request("{\"Query\":{\"KeyWord\":\"contoso.tool\",\"MatchType\":\"Exact\"}}")));
  }

  @Test
  void queryAndInclusionsAreUnionedBeforeFilters() throws Exception {
    // The exact query matches Alpha.One and the inclusion matches Beta.Two; the combined request
    // must return both, then filters narrow the union.
    List<WingetIndex> indexes = List.of(
        index("Alpha.One", "1.0.0", "One", "Alpha", List.of("cli")),
        index("Beta.Two", "1.0.0", "Two", "Beta", List.of("gui")));

    String combined = """
        {"Query":{"KeyWord":"Alpha.One","MatchType":"Exact"},
         "Inclusions":[{"PackageMatchField":"PackageIdentifier",
           "RequestMatch":{"KeyWord":"Beta.Two","MatchType":"Exact"}}]}
        """;
    WingetSearch.Page page = WingetSearch.searchPage(indexes, request(combined), 10);
    assertEquals(2, page.packages().size());
    assertTrue(WingetSearch.matches(indexes.get(0), request(combined)));
    assertTrue(WingetSearch.matches(indexes.get(1), request(combined)));

    // A filter that only Alpha.One satisfies removes Beta.Two from the union.
    String filtered = """
        {"Query":{"KeyWord":"Alpha.One","MatchType":"Exact"},
         "Inclusions":[{"PackageMatchField":"PackageIdentifier",
           "RequestMatch":{"KeyWord":"Beta.Two","MatchType":"Exact"}}],
         "Filters":[{"PackageMatchField":"Publisher",
           "RequestMatch":{"KeyWord":"Alpha","MatchType":"Exact"}}]}
        """;
    WingetSearch.Page narrowed = WingetSearch.searchPage(indexes, request(filtered), 10);
    assertEquals(List.of("Alpha.One"), narrowed.packages().stream()
        .map(WingetPackage::packageIdentifier).toList());
  }

  @Test
  void versionsSpelledWithAnotherCasingFormOnePackage() throws Exception {
    WingetSearch.Page page = WingetSearch.searchPage(List.of(
        index("contoso.tool", "2.0.0", "Tool", "Contoso", List.of()),
        index("Contoso.Tool", "1.0.0", "Tool", "Contoso", List.of())), request("{}"), 10);

    assertEquals(1, page.packages().size());
    assertEquals(1, page.consumedIdentifiers());
    assertEquals(List.of("1.0.0", "2.0.0"), page.packages().getFirst().versions().stream()
        .map(WingetVersionSummary::packageVersion).toList());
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

  @Test
  void prefilterTermGroupsUnionTheQueryAndTheInclusions() throws Exception {
    assertEquals(List.of(List.of("contoso", "tool")),
        WingetSearch.prefilterTermGroups(
            request("{\"Query\":{\"KeyWord\":\"  Contoso   Tool \"}}")));

    String combined = """
        {"Query":{"KeyWord":"alpha one"},
         "Inclusions":[{"PackageMatchField":"PackageIdentifier",
           "RequestMatch":{"KeyWord":"Beta Two","MatchType":"Exact"}},
          {"PackageMatchField":"Tag","RequestMatch":{"KeyWord":"  cli  ","MatchType":"Substring"}}]}
        """;
    assertEquals(List.of(
            List.of("alpha", "one"), List.of("beta", "two"), List.of("cli")),
        WingetSearch.prefilterTermGroups(request(combined)));

    // A blank-keyword matcher is a wildcard: the union matches everything, so no narrowing.
    // (parse() rejects blank keywords; wildcard matchers only arise from direct construction.)
    WingetSearchRequest wildcard = new WingetSearchRequest(
        new WingetSearchRequest.SearchMatch("alpha", WingetSearchRequest.MatchType.SUBSTRING),
        List.of(new WingetSearchRequest.PackageMatchFilter(
            WingetSearchRequest.PackageMatchField.TAG,
            new WingetSearchRequest.SearchMatch("   ", WingetSearchRequest.MatchType.SUBSTRING))),
        List.of(), null, false);
    assertEquals(List.of(), WingetSearch.prefilterTermGroups(wildcard));
    assertEquals(List.of(), WingetSearch.prefilterTermGroups(request("{}")));
    assertEquals(List.of(), WingetSearch.prefilterTermGroups(null));
  }

  @Test
  void wildcardTermsNarrowSqlWithASafeLiteralPrefixOnly() throws Exception {
    // The glob must not travel to SQL as a literal: every value the Java wildcard matcher accepts
    // contains the literal text before the first '*'/'?', so that prefix is the safe fragment.
    assertEquals(List.of(List.of("contoso.")),
        WingetSearch.prefilterTermGroups(request(
            "{\"Query\":{\"KeyWord\":\"Contoso.*\",\"MatchType\":\"Wildcard\"}}")));
    assertEquals(List.of(List.of("contoso.smok")),
        WingetSearch.prefilterTermGroups(request(
            "{\"Query\":{\"KeyWord\":\"Contoso.Smok?\",\"MatchType\":\"Wildcard\"}}")));

    // A leading glob narrows nothing: the whole prefilter is dropped so matching rows still
    // reach the in-memory matcher.
    String leadingGlob = "{\"Query\":{\"KeyWord\":\"*oso.*\",\"MatchType\":\"Wildcard\"}}";
    assertEquals(List.of(), WingetSearch.prefilterTermGroups(request(leadingGlob)));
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
           "DefaultLocale":{"PackageLocale":"en-US","Publisher":"%s","PackageName":"%s","Moniker":"%s","ShortDescription":"Contoso tool for tests"},
           "Tags":%s,
           "Installers":[{"InstallerType":"msi","Architecture":"x64","InstallerUrl":"https://contoso.example/setup.msi","InstallerSha256":"9f86d081884c7d659a2feaa0c55ad015a3bf4f1b2b0b822cd15d6c15b0f00a08"}]}]}
        """.formatted(identifier, identifier, version, publisher, name,
        name.toLowerCase(), tags.stream().map(tag -> "\"" + tag + "\"").toList())));
    return manifest.versions().getFirst().index();
  }
}
