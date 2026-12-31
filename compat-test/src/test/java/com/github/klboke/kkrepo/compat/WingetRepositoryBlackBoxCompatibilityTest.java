package com.github.klboke.kkrepo.compat;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Run against either Microsoft REST Source 1.10.1 or kkRepo with the same anonymous fixture. */
class WingetRepositoryBlackBoxCompatibilityTest {
  private static final ObjectMapper JSON = new ObjectMapper();
  private final HttpClient client = HttpClient.newHttpClient();

  @Test
  void microsoftReference() throws Exception {
    verify(System.getenv("WINGET_REFERENCE_SOURCE"));
  }

  @Test
  void candidate() throws Exception {
    verify(System.getenv("WINGET_CANDIDATE_SOURCE"));
  }

  private void verify(String base) throws Exception {
    assumeTrue(base != null && !base.isBlank(), "Set a source URL preloaded with Contoso.Tool 1.2.3");
    JsonNode info = request(base, "/information", null, null, 200).path("Data");
    assertFalse(info.path("SourceIdentifier").asText().isBlank());
    assertTrue(info.path("ServerSupportedVersions").toString().contains("\"1.10.0\""));
    assertEquals("none", info.path("Authentication").path("AuthenticationType").asText("none"));
    String query = """
        {"Query":{"KeyWord":"Contoso","MatchType":"StartsWith"}}
        """;
    var tokens = new HashSet<String>();
    var ids = new HashSet<String>();
    String cursor = null;
    do {
      JsonNode page = request(base, "/manifestSearch", query, cursor, 200);
      for (var item : page.required("Data")) {
        assertTrue(ids.add(item.required("PackageIdentifier").asText()));
        assertFalse(item.required("Versions").isEmpty());
      }
      cursor = page.path("ContinuationToken").asText(null);
      assertTrue(tokens.size() < 100 && tokens.add(cursor));
    } while (cursor != null && !cursor.isBlank());
    assertTrue(ids.contains("Contoso.Tool"));
    String market = "/packageManifests/Contoso.Tool?Version=1.2.3&Market=US";
    var result = request(base, market, null, null, 200);
    var versions = result.required("Data").required("Versions");
    assertEquals(1, versions.size());
    assertEquals("1.2.3", versions.get(0).required("PackageVersion").asText());
    assertFalse(versions.get(0).required("Installers").isEmpty());
    var body = JSON.createObjectNode();
    var filters = body.putArray("Filters");
    filters.addObject().put("PackageMatchField", "PackageIdentifier").putObject("RequestMatch")
        .put("KeyWord", "Contoso.").put("MatchType", "StartsWith");
    filters.addObject().put("PackageMatchField", "PackageName").putObject("RequestMatch")
        .put("KeyWord", versions.get(0).at("/DefaultLocale/PackageName").asText()).put("MatchType", "Exact");
    for (int i = 0; i < 2; i++) {
      var matches = request(base, "/manifestSearch", body.toString(), null, 200).required("Data");
      assertTrue(matches.valueStream().anyMatch(item -> item.path("PackageIdentifier").asText().equals("Contoso.Tool")));
      filters.add(filters.remove(0));
    }
    var complete = request(base, "/packageManifests/Contoso.Tool?Version=1.2.3", null, null, 200)
        .at("/Data/Versions/0/Installers");
    // Exercise both a market-first lookup and a repeat after reading the complete version.
    for (var response : List.of(result, request(base, market, null, null, 200))) {
      var selected = response.at("/Data/Versions/0/Installers");
      assertFalse(selected.isEmpty());
      for (var installer : selected) {
        assertTrue(complete.valueStream().anyMatch(full ->
            full.path("InstallerSha256").equals(installer.path("InstallerSha256"))
                && full.path("InstallerUrl").equals(installer.path("InstallerUrl"))),
            "Market selection changed the installer download");
      }
    }
    request(base, "/packageManifests/Contoso.Tool?Version=0.0.0-missing", null, null, 204);
  }

  private JsonNode request(String base, String path, String body, String token, int status) throws Exception {
    var builder = HttpRequest.newBuilder(URI.create(base + path)).timeout(Duration.ofSeconds(30));
    if (!path.equals("/information")) builder.header("Version", "1.10.0");
    if (token != null) builder.header("ContinuationToken", token);
    if (body != null) builder.header("Content-Type", "application/json")
        .POST(HttpRequest.BodyPublishers.ofString(body));
    var response = client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    assertEquals(status, response.statusCode(), path);
    if (status == 204) assertTrue(response.body().isEmpty());
    else assertTrue(response.headers().firstValue("Content-Type").orElseThrow().startsWith("application/json"));
    return JSON.readTree(response.body());
  }
}
