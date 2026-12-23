package com.github.klboke.kkrepo.protocol.winget;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import org.junit.jupiter.api.Test;

class WingetSearchRequestTest {
  private final ObjectMapper mapper = new ObjectMapper();

  @Test
  void parseAppliesDefaultsAndCaps() throws Exception {
    WingetSearchRequest defaults = parse("{}");
    assertNull(defaults.query());
    assertEquals(List.of(), defaults.inclusions());
    assertEquals(List.of(), defaults.filters());
    // Omitted MaximumResults is unbounded: the default is only a response page size.
    assertNull(defaults.maximumResults());
    assertEquals(WingetSearchRequest.DEFAULT_MAXIMUM_RESULTS, defaults.maximumResultsOrDefault());
    assertFalse(defaults.fetchAllManifests());

    WingetSearchRequest direct = new WingetSearchRequest(null, null, null, 5, false);
    assertEquals(List.of(), direct.inclusions());
    assertEquals(List.of(), direct.filters());

    assertEquals(1, parse("{\"MaximumResults\":0}").maximumResults());
    assertEquals(WingetSearchRequest.MAXIMUM_RESULTS_LIMIT,
        parse("{\"MaximumResults\":100000}").maximumResults());
    assertNull(parse("{\"MaximumResults\":null}").maximumResults());
    assertEquals(WingetSearchRequest.DEFAULT_MAXIMUM_RESULTS,
        parse("{\"MaximumResults\":null}").maximumResultsOrDefault());
    assertTrue(parse("{\"FetchAllManifests\":true}").fetchAllManifests());
  }

  @Test
  void parseRejectsMalformedRequests() {
    assertBadRequest("[]");
    assertBadRequest("null");
    assertBadRequest("{\"Query\":\"text\"}");
    assertBadRequest("{\"Query\":{\"MatchType\":\"Exact\"}}");
    assertBadRequest("{\"Query\":{\"KeyWord\":\"   \"}}");
    assertBadRequest("{\"Query\":{\"KeyWord\":\"a\",\"MatchType\":\"regex\"}}");
    assertBadRequest("{\"Inclusions\":{}}");
    assertBadRequest("{\"Filters\":[\"x\"]}");
    assertBadRequest("{\"Filters\":[{\"PackageMatchField\":\"PackageName\"}]}");
    assertBadRequest("{\"Filters\":[{\"RequestMatch\":{\"KeyWord\":\"a\"}}]}");
    assertBadRequest(
        "{\"Filters\":[{\"PackageMatchField\":\"Unknown\",\"RequestMatch\":{\"KeyWord\":\"a\"}}]}");
    assertBadRequest("{\"MaximumResults\":\"ten\"}");
  }

  @Test
  void matchTypesAcceptReferenceSpellingsAndDefaultWhenMissing() {
    assertEquals(WingetSearchRequest.MatchType.CASE_INSENSITIVE,
        WingetSearchRequest.MatchType.parse(null));
    assertEquals(WingetSearchRequest.MatchType.CASE_INSENSITIVE,
        WingetSearchRequest.MatchType.parse(" "));
    assertEquals(WingetSearchRequest.MatchType.SUBSTRING_IGNORE_CASE,
        WingetSearchRequest.MatchType.parse("substring-ignore-case"));
    assertEquals(WingetSearchRequest.MatchType.STARTS_WITH,
        WingetSearchRequest.MatchType.parse("StartsWith"));
    assertEquals(WingetSearchRequest.MatchType.EXACT,
        WingetSearchRequest.MatchType.parse("EXACT"));
  }

  @Test
  void everyPackageMatchFieldIsAccepted() throws Exception {
    for (String field : List.of("PackageIdentifier", "PackageName", "Publisher", "Moniker", "Tag",
        "Command", "PackageFamilyName", "ProductCode", "UpgradeCode",
        "NormalizedPackageNameAndPublisher", "Market", "HasInstallerType")) {
      WingetSearchRequest request = parse("""
          {"Filters":[{"PackageMatchField":"%s","RequestMatch":{"KeyWord":"x"}}]}
          """.formatted(field));
      assertEquals(1, request.filters().size());
    }
    assertThrows(WingetException.class,
        () -> WingetSearchRequest.PackageMatchField.parse(null));
  }

  private void assertBadRequest(String json) {
    WingetException error = assertThrows(WingetException.class, () -> parse(json));
    assertEquals(400, error.status());
  }

  private WingetSearchRequest parse(String json) {
    try {
      return WingetSearchRequest.parse(mapper.readTree(json));
    } catch (java.io.IOException invalid) {
      throw new IllegalStateException(invalid);
    }
  }
}
