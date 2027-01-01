package com.github.klboke.kkrepo.server.openvsx;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.klboke.kkrepo.server.runtime.RepositoryResponse;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class OpenVsxMetadataProjectionTest {
  private static final String BASE = "https://repo.test";
  private static final String REPO = "demo";

  private final ObjectMapper objectMapper = new ObjectMapper();
  private final OpenVsxMetadata metadata = new OpenVsxMetadata(objectMapper);

  @Test
  void jsonSerializesWithAnEtagAndHonoursHead() throws Exception {
    RepositoryResponse get = metadata.json(Map.of("a", 1), false);
    assertEquals(200, get.status());
    assertEquals("application/json", get.contentType());
    assertNotNull(get.etag());
    assertEquals(Map.of("a", 1), objectMapper.readValue(get.body(), Map.class));

    RepositoryResponse head = metadata.json(Map.of("a", 1), true);
    assertFalse(head.hasBody());
    assertEquals(get.etag(), head.etag());
    assertEquals(get.contentLength(), head.contentLength());
  }

  @Test
  void registryVersionCarriesTheConfiguredLimit() {
    Map<String, Object> json = metadata.registryVersion("1.0", 42L);
    assertEquals("1.0", json.get("version"));
    assertEquals(42L, json.get("maxExtensionSize"));
  }

  @Test
  void namespaceJsonMarksVerificationAndBuildsExtensionUrls() {
    Map<String, Object> json = metadata.namespaceJson(
        "acme", List.of(view("acme", "demo", "1.0.0", null), view("acme", "tool", "2.0.0", null)),
        BASE, REPO);

    assertEquals("acme", json.get("name"));
    // Verification follows the publisher: a plain (hosted-style) namespace carries no evidence.
    assertEquals(false, json.get("verified"));
    Map<?, ?> extensions = (Map<?, ?>) json.get("extensions");
    assertEquals(BASE + "/" + REPO + "/api/acme/demo", extensions.get("demo"));
    assertEquals(BASE + "/" + REPO + "/api/acme/tool", extensions.get("tool"));
    assertEquals(false, metadata.namespaceJson("empty", List.of(), BASE, REPO).get("verified"));
  }

  @Test
  void extensionJsonHandlesMissingSelectionPlatformsAndIcons() {
    assertNull(metadata.extensionJson(BASE, REPO, List.of(), null, null));

    OpenVsxExtensionView platform = view("acme", "demo", "1.0.0", "linux-x64");
    Map<String, Object> json =
        metadata.extensionJson(BASE, REPO, List.of(platform), platform, "linux-x64");
    assertEquals("linux-x64", json.get("targetPlatform"));
    assertEquals("acme", json.get("namespaceDisplayName"));
    assertEquals(BASE + "/" + REPO + "/api/acme/demo/reviews", json.get("reviewsUrl"));
    assertFalse(((Map<?, ?>) json.get("files")).containsKey("icon"));
  }

  @Test
  void versionsJsonClampsPagingAndOrdersNewestFirst() {
    List<OpenVsxExtensionView> views = List.of(view("1.0.0"), view("2.0.0"));

    Map<String, Object> page = metadata.versionsJson(BASE, REPO, views, 0, 1, null);
    assertEquals(0, page.get("offset"));
    assertEquals(2, page.get("totalSize"));
    assertEquals(List.of("2.0.0"),
        List.copyOf(((Map<?, ?>) page.get("versions")).keySet()));

    Map<String, Object> clamped = metadata.versionsJson(BASE, REPO, views, 99, 5, null);
    assertEquals(2, clamped.get("offset"));
    assertEquals(0, ((Map<?, ?>) clamped.get("versions")).size());

    Map<String, Object> negative = metadata.versionsJson(BASE, REPO, views, -5, -1, null);
    assertEquals(0, negative.get("offset"));
    assertEquals(0, ((Map<?, ?>) negative.get("versions")).size());
  }

  @Test
  void searchJsonPagesAndOptionallyAddsVersionReferences() {
    List<OpenVsxExtensionView> latest = List.of(view("1.0.0"), view("2.0.0"));

    Map<String, Object> page =
        metadata.searchJson(BASE, REPO, latest, 0, 10, true, null);
    assertEquals(2, page.get("totalSize"));
    List<?> extensions = (List<?>) page.get("extensions");
    Map<?, ?> first = (Map<?, ?>) extensions.get(0);
    assertEquals("demo", first.get("name"));
    assertNotNull(first.get("allVersionsUrl"));
    // Open VSX derives verification from the publisher; a plain fixture carries no evidence.
    assertFalse((Boolean) first.get("verified"));

    Map<String, Object> plain =
        metadata.searchJson(BASE, REPO, latest, 99, 10, false, null);
    assertEquals(2, plain.get("offset"));
    assertEquals(0, ((List<?>) plain.get("extensions")).size());
  }

  @Test
  void queryJsonBuildsFullExtensionDocuments() {
    OpenVsxExtensionView view = view("1.2.3");
    Map<String, Object> json =
        metadata.queryJson(BASE, REPO, List.of(view), 0, 10, List.of(view), null);

    assertEquals(1, json.get("totalSize"));
    Map<?, ?> extension = (Map<?, ?>) ((List<?>) json.get("extensions")).get(0);
    assertEquals("1.2.3", extension.get("version"));
    assertEquals(BASE + "/" + REPO + "/api/acme/demo/versions", extension.get("allVersionsUrl"));
  }

  @Test
  void versionReferencesJsonNamesThePlatformOfEachBuild() {
    List<OpenVsxExtensionView> views =
        List.of(view("1.0.0"), view("2.0.0", "linux-x64"));

    Map<String, Object> json = metadata.versionReferencesJson(BASE, REPO, views, 0, 10, null);

    assertEquals(2, json.get("totalSize"));
    List<?> references = (List<?>) json.get("versions");
    assertEquals("linux-x64", ((Map<?, ?>) references.get(0)).get("targetPlatform"));
    assertEquals("universal", ((Map<?, ?>) references.get(1)).get("targetPlatform"));
  }

  @Test
  @SuppressWarnings("unchecked")
  void vscodeQueryJsonDefaultsThePlatformAndDisplayName() {
    OpenVsxExtensionView view = view("acme", "demo", "1.0.0", null);
    Map<String, Object> body =
        metadata.vscodeQueryJson(BASE, REPO, List.of(view), OpenVsxTestFixtures.query(null, null, null, 10, 0));

    List<Map<String, Object>> results = (List<Map<String, Object>>) body.get("results");
    Map<String, Object> extension =
        ((List<Map<String, Object>>) results.get(0).get("extensions")).get(0);
    Map<String, Object> version =
        ((List<Map<String, Object>>) extension.get("versions")).get(0);
    assertEquals("universal", version.get("targetPlatform"));
    assertEquals("demo", extension.get("displayName"));

    Map<String, Object> empty = metadata.vscodeQueryJson(
        BASE, REPO, List.of(), OpenVsxTestFixtures.query(null, null, null, 10, 0));
    assertEquals(0, ((List<?>) ((Map<?, ?>) ((List<?>) empty.get("results")).get(0))
        .get("extensions")).size());
  }

  @Test
  void latestHandlesEmptyCandidatesInvalidVersionsAndPlatformFallbacks() {
    assertNull(metadata.latest(List.of(), null));
    assertNull(metadata.latest(List.of(), "linux-x64"));
    assertNull(metadata.latest(List.of(view("bad/version")), null));

    OpenVsxExtensionView universal = view("1.0.0", null);
    OpenVsxExtensionView linux = view("1.0.0", "linux-x64");
    assertEquals("linux-x64",
        metadata.latest(List.of(universal, linux), "linux-x64").targetPlatform());
    assertNull(metadata.latest(List.of(universal), "win32-x64").targetPlatform());
  }

  @Test
  void findVersionHandlesBlanksMissingVersionsAndPlatformSelection() {
    assertNull(metadata.findVersion(List.of(view("1.0.0")), null, null));
    assertNull(metadata.findVersion(List.of(view("1.0.0")), " ", null));
    assertNull(metadata.findVersion(List.of(view("1.0.0")), "9.9.9", null));

    OpenVsxExtensionView universal = view("1.0.0", null);
    OpenVsxExtensionView linux = view("1.0.0", "linux-x64");
    OpenVsxExtensionView darwin = view("1.0.0", "darwin-x64");

    assertEquals("linux-x64",
        metadata.findVersion(List.of(universal, linux, darwin), "1.0.0", "linux-x64")
            .targetPlatform());
    assertEquals("darwin-x64",
        metadata.findVersion(List.of(darwin), "1.0.0", null).targetPlatform());
    assertEquals("linux-x64",
        metadata.findVersion(List.of(linux, darwin), "1.0.0", null).targetPlatform());
    assertNull(metadata.findVersion(List.of(linux, darwin), "1.0.0", "win32-x64"));
    assertEquals("1.0.0",
        metadata.findVersion(List.of(universal, linux), "1.0.0", "darwin-x64").version());
  }

  @Test
  void latestPerExtensionKeepsTheNewestVersionOfEachExtension() {
    List<OpenVsxExtensionView> views = List.of(
        view("acme", "demo", "1.0.0", null),
        view("acme", "demo", "2.0.0", null),
        view("acme", "tool", "0.1.0", null));

    List<OpenVsxExtensionView> latest = metadata.latestPerExtension(views, null);

    assertEquals(2, latest.size());
    assertEquals("2.0.0", latest.get(0).version());
    assertEquals("tool", latest.get(1).name());
  }

  @Test
  void prereleaseVersionsAddThePreReleaseAlias() {
    OpenVsxExtensionView stable = view("1.0.0");
    OpenVsxExtensionView prerelease = view("2.0.0-rc.1");

    Map<String, Object> stableJson =
        metadata.extensionJson(BASE, REPO, List.of(stable), stable, null);
    assertEquals(List.of("latest"), stableJson.get("versionAlias"));

    Map<String, Object> prereleaseJson =
        metadata.extensionJson(BASE, REPO, List.of(prerelease), prerelease, null);
    assertEquals(List.of("latest", "pre-release"), prereleaseJson.get("versionAlias"));
  }

  @Test
  void versionAliasesNameOnlyTheVersionTheyResolveTo() {
    List<OpenVsxExtensionView> views = List.of(view("1.0.0"), view("2.0.0"), view("3.0.0-beta.1"));
    List<Object> aliases = views.stream().map(view ->
        metadata.extensionJson(BASE, REPO, views, view, null).get("versionAlias")).toList();
    assertEquals(List.of(List.of(), List.of("latest"), List.of("pre-release")), aliases);
  }

  private static OpenVsxExtensionView view(String version) {
    return view("acme", "demo", version, null);
  }

  private static OpenVsxExtensionView view(String version, String platform) {
    return view("acme", "demo", version, platform);
  }

  private static OpenVsxExtensionView view(
      String namespace, String name, String version, String platform) {
    return new OpenVsxExtensionView(
        namespace, name, version, platform, version.contains("-"),
        name + "-" + version + ".vsix", null, null, Map.of(), Instant.EPOCH,
        namespace + "/" + name + "/" + version + "/" + name + "-" + version + ".vsix", 1,
        "sha1", "sha256");
  }

  @Test
  void referencesPointAtThisRepositoryAndPlainOnesAreKept() {
    OpenVsxExtensionView view = view("acme", "demo", "1.0.0", null);
    OpenVsxExtensionView referencing = new OpenVsxExtensionView(view.namespace(), view.name(),
        view.version(), null, false, view.fileName(), null, null,
        Map.of("dependencies", List.of("acme.plain",
            Map.of("namespace", "acme", "extension", "base", "url", "https://upstream.test/base"))),
        view.timestamp(), view.storagePath(), 1, null, null, Map.of());

    assertEquals(List.of("acme.plain", Map.of("namespace", "acme", "extension", "base",
            "url", BASE + "/" + REPO + "/api/acme/base")),
        metadata.extensionJson(BASE, REPO, List.of(referencing), referencing, null).get("dependencies"));
  }
}
