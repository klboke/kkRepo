package com.github.klboke.kkrepo.server.openvsx;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class OpenVsxMetadataTest {
  private final OpenVsxMetadata metadata = new OpenVsxMetadata(new ObjectMapper());

  @Test
  void historicalVersionLinksStayOnTheRequestedPlatform() {
    List<OpenVsxExtensionView> views = List.of(
        view("1.0.0", "linux-x64"), view("1.0.0", "win32-x64"),
        view("2.0.0", "linux-x64"), view("2.0.0", "win32-x64"));

    Map<String, Object> json = metadata.extensionJson(
        "https://repo.test", "openvsx-hosted", views, view("1.0.0", "linux-x64"), "linux-x64");
    Map<?, ?> allVersions = (Map<?, ?>) json.get("allVersions");
    // Both historical versions point at the Linux archive, never at the Windows build.
    assertEquals(2, allVersions.size());
    assertEquals("https://repo.test/openvsx-hosted/api/acme/demo/linux-x64/1.0.0",
        allVersions.get("1.0.0"));
    assertEquals("https://repo.test/openvsx-hosted/api/acme/demo/linux-x64/2.0.0",
        allVersions.get("2.0.0"));

    Map<String, Object> versions = metadata.versionsJson(
        "https://repo.test", "openvsx-hosted", views, 0, 10, "linux-x64");
    assertEquals(2, versions.get("totalSize"));
    ((Map<?, ?>) versions.get("versions")).values().forEach(url ->
        assertTrue(String.valueOf(url).contains("linux-x64"), String.valueOf(url)));

    // Without a Darwin build the extension is not a darwin search result.
    assertTrue(OpenVsxFilters.apply(
        views, OpenVsxTestFixtures.query(null, null, "darwin-arm64")).isEmpty());
    // With a matching target only the two Linux builds remain.
    assertEquals(2, OpenVsxFilters.apply(
        views, OpenVsxTestFixtures.query(null, null, "linux-x64")).size());
  }

  @Test
  void aUniversalPackageServesThePlatformsWithoutTheirOwnBuild() {
    List<OpenVsxExtensionView> views = List.of(
        view("1.0.0", null), view("1.0.0", "win32-x64"), view("2.0.0", "linux-x64"));
    String api = "https://repo.test/openvsx/api/acme/demo/";

    assertEquals(Map.of("2.0.0", api + "linux-x64/2.0.0", "1.0.0", api + "1.0.0"),
        versions(views, "linux-x64"));
    assertEquals(Map.of("1.0.0", api + "win32-x64/1.0.0"), versions(views, "win32-x64"));
    assertEquals(Map.of("1.0.0", api + "1.0.0"), versions(views, "universal"));
    assertEquals(3, metadata.versionReferencesJson(
        "https://repo.test", "openvsx", views, 0, 10, null).get("totalSize"));
    // Without a requested platform, the other versions stay on the platform of the shown build.
    assertEquals(Map.of("2.0.0", api + "linux-x64/2.0.0", "1.0.0", api + "win32-x64/1.0.0"),
        metadata.extensionJson("https://repo.test", "openvsx", views, views.get(1), null)
            .get("allVersions"));
  }

  @Test
  void platformSearchShowsTheExactBuildAndLinksToItsVersions() {
    List<OpenVsxExtensionView> views = List.of(view("1.0.0", null), view("1.0.0", "linux-x64"));
    Map<?, ?> entry = (Map<?, ?>) ((List<?>) metadata.searchJson("https://repo.test", "openvsx",
        metadata.latestPerExtension(views, "linux-x64"), 0, 10, true, "linux-x64")
        .get("extensions")).getFirst();
    String api = "https://repo.test/openvsx/api/acme/demo/linux-x64/";
    assertEquals(api + "1.0.0/file/acme.demo-1.0.0.vsix", ((Map<?, ?>) entry.get("files")).get("download"));
    assertEquals(api + "version-references", entry.get("allVersionsUrl"));
  }

  private Object versions(List<OpenVsxExtensionView> views, String platform) {
    return metadata.versionsJson("https://repo.test", "openvsx", views, 0, 10, platform).get("versions");
  }

  @Test
  void metadataPreservesTheUpstreamPublisherAndVerificationStatus() {
    OpenVsxExtensionView unverified = new OpenVsxExtensionView(
        "third", "example", "1.0.0", null, false, "third.example-1.0.0.vsix", null, null,
        Map.of(), Instant.EPOCH, "third/example/1.0.0/third.example-1.0.0.vsix", 1, "s1", "s2",
        Map.of(), "dev", false);

    Map<String, Object> json = metadata.extensionJson(
        "https://repo.test", "openvsx-proxy", List.of(unverified), unverified, null);
    assertEquals("dev", ((Map<?, ?>) json.get("publishedBy")).get("loginName"));
    assertEquals(false, json.get("verified"));
    assertEquals(false, metadata.namespaceJson(
        "third", List.of(unverified), "https://repo.test", "openvsx-proxy").get("verified"));

    Map<String, Object> search = metadata.searchJson(
        "https://repo.test", "openvsx-proxy", List.of(unverified), 0, 10, false, null);
    assertEquals(false, ((Map<?, ?>) ((List<?>) search.get("extensions")).get(0)).get("verified"));

    OpenVsxExtensionView verified = new OpenVsxExtensionView(
        "third", "example", "2.0.0", null, false, "third.example-2.0.0.vsix", null, null,
        Map.of(), Instant.EPOCH, "third/example/2.0.0/third.example-2.0.0.vsix", 1, "s1", "s2",
        Map.of(), "dev", true);
    assertEquals(true, metadata.extensionJson(
        "https://repo.test", "openvsx-proxy", List.of(verified), verified, null).get("verified"));
    assertEquals(true, metadata.namespaceJson(
        "third", List.of(verified), "https://repo.test", "openvsx-proxy").get("verified"));
  }

  @Test
  void buildsExtensionMetadataWithRepositoryUrls() {
    OpenVsxExtensionView view = new OpenVsxExtensionView(
        "acme", "demo", "1.2.3", null, false, "acme.demo-1.2.3.vsix",
        "Demo", "Demo extension",
        Map.of("displayName", "Demo", "description", "Demo extension", "icon", "icon.png"),
        Instant.parse("2026-01-01T00:00:00Z"), "acme/demo/1.2.3/acme.demo-1.2.3.vsix", 10,
        "sha1", "sha256");

    Map<String, Object> json = metadata.extensionJson(
        "https://repo.test", "openvsx-hosted", List.of(view), view, null);

    assertEquals("acme", json.get("namespace"));
    assertEquals("demo", json.get("name"));
    assertEquals("1.2.3", json.get("version"));
    assertEquals("universal", json.get("targetPlatform"));
    assertEquals("https://repo.test/openvsx-hosted/api/acme/demo/1.2.3/file/acme.demo-1.2.3.vsix",
        ((Map<?, ?>) json.get("files")).get("download"));
    assertTrue(((Map<?, ?>) json.get("allVersions")).containsKey("1.2.3"));
    assertEquals("https://repo.test/openvsx-hosted/api/acme/demo/versions",
        json.get("allVersionsUrl"));
  }

  @Test
  void buildsItemProjection() {
    OpenVsxExtensionView view = view("1.2.3", null);
    Map<String, Object> json = metadata.itemJson("https://repo.test", "openvsx-hosted", view);

    assertEquals("acme.demo", json.get("itemName"));
    assertEquals("acme", json.get("publisher"));
    assertEquals("1.2.3", json.get("version"));
  }

  @Test
  void selectsLatestStableAndPlatformFallback() {
    OpenVsxExtensionView universal = view("1.0.0", null);
    OpenVsxExtensionView prerelease = view("2.0.0-rc.1", null);
    OpenVsxExtensionView platform = view("1.0.0", "linux-x64");

    assertEquals("1.0.0", metadata.latest(List.of(universal, prerelease), null).version());
    assertEquals("linux-x64",
        metadata.latest(List.of(universal, platform), "linux-x64").targetPlatform());
    assertEquals("1.0.0", metadata.latest(List.of(universal), "win32-x64").version());
    assertNull(metadata.latest(List.of(platform), "win32-x64"));
  }

  @Test
  void findVersionPrefersTheExactPlatformAndDoesNotFallBackToAnotherPlatform() {
    OpenVsxExtensionView universal = view("1.0.0", null);
    OpenVsxExtensionView linux = view("1.0.0", "linux-x64");
    OpenVsxExtensionView darwin = view("1.0.0", "darwin-x64");

    assertEquals("linux-x64", metadata.findVersion(
        List.of(universal, linux, darwin), "1.0.0", "linux-x64").targetPlatform());
    assertEquals("linux-x64", metadata.findVersion(
        List.of(linux, darwin), "1.0.0", "linux-x64").targetPlatform());
    assertNull(metadata.findVersion(List.of(linux, darwin), "1.0.0", "win32-x64"));
    assertEquals("1.0.0", metadata.findVersion(
        List.of(universal, linux), "1.0.0", "darwin-x64").version());
  }

  @Test
  @SuppressWarnings("unchecked")
  void galleryProjectionExposesEngineAndManifestAssets() {
    OpenVsxExtensionView view = new OpenVsxExtensionView(
        "acme", "demo", "1.1.0", "linux-x64", false,
        "acme.demo-1.1.0-linux-x64.vsix", "Demo", "desc",
        Map.of("engines", Map.of("vscode", "^1.80.0")), Instant.EPOCH,
        "acme/demo/1.1.0/acme.demo-1.1.0-linux-x64.vsix", 10, "s1", "s2");

    Map<String, Object> body = metadata.vscodeQueryJson(
        "https://repo.test", "openvsx-hosted", List.of(view), OpenVsxTestFixtures.query(null, null, null, 18, 0));

    Map<String, Object> extension = ((List<Map<String, Object>>) ((List<Map<String, Object>>) body.get("results"))
        .get(0).get("extensions")).get(0);
    Map<String, Object> version = ((List<Map<String, Object>>) extension.get("versions")).get(0);
    assertEquals("linux-x64", version.get("targetPlatform"));
    List<Map<String, Object>> properties = (List<Map<String, Object>>) version.get("properties");
    assertTrue(properties.stream().anyMatch(property ->
        "Microsoft.VisualStudio.Code.Engine".equals(property.get("key"))
            && "^1.80.0".equals(property.get("value"))));
    List<Map<String, Object>> files = (List<Map<String, Object>>) version.get("files");
    assertTrue(files.stream().anyMatch(file ->
        "Microsoft.VisualStudio.Code.Manifest".equals(file.get("assetType"))));
    assertTrue(files.stream().anyMatch(file ->
        "Microsoft.VisualStudio.Services.VSIXPackage".equals(file.get("assetType"))));
    // VS Code builds downloads from fallbackAssetUri + "/" + assetType.
    assertEquals("https://repo.test/openvsx-hosted/vscode/asset/acme/demo/1.1.0/"
            + "Microsoft.VisualStudio.Services.VSIXPackage",
        version.get("fallbackAssetUri") + "/Microsoft.VisualStudio.Services.VSIXPackage");
  }

  @Test
  void platformVersionLinksCarryThePlatform() {
    OpenVsxExtensionView platform = new OpenVsxExtensionView(
        "acme", "demo", "1.2.3", "linux-x64", false,
        "acme.demo-1.2.3-linux-x64.vsix", "Demo", "desc", Map.of(), Instant.EPOCH,
        "acme/demo/1.2.3/acme.demo-1.2.3-linux-x64.vsix", 10, "s1", "s2");

    Map<String, Object> json = metadata.extensionJson(
        "https://repo.test", "openvsx-hosted", List.of(platform), platform, "linux-x64");

    Map<?, ?> files = (Map<?, ?>) json.get("files");
    assertEquals("https://repo.test/openvsx-hosted/api/acme/demo/linux-x64/1.2.3/file/"
            + "acme.demo-1.2.3-linux-x64.vsix",
        files.get("download"));
    Map<?, ?> allVersions = (Map<?, ?>) json.get("allVersions");
    assertEquals("https://repo.test/openvsx-hosted/api/acme/demo/linux-x64/1.2.3",
        allVersions.get("1.2.3"));
  }

  @Test
  @SuppressWarnings("unchecked")
  void recordedArchiveMembersBackTheFileLinksAndOmitMissingResources() {
    Map<String, Object> attributes = new java.util.LinkedHashMap<>();
    attributes.put("openvsxVersion", "1.2.3");
    attributes.put("openvsxFileName", "acme.demo-1.2.3.vsix");
    attributes.put("openvsxPath", "acme/demo/1.2.3/acme.demo-1.2.3.vsix");
    attributes.put("openvsxPackageJson", Map.of("icon", "images/icon.png"));
    attributes.put("openvsxTimestamp", "2026-01-01T00:00:00Z");
    attributes.put("openvsxSize", 10L);
    attributes.put("openvsxFiles", Map.of(
        "manifest", "extension/package.json",
        "readme", "extension/readme.md",
        "license", "extension/LICENSE.txt",
        "changelog", "extension/changelog.md",
        "icon", "extension/images/icon.png"));
    OpenVsxExtensionView view = OpenVsxExtensionView.fromComponent(
        new com.github.klboke.kkrepo.persistence.jdbc.api.model.ComponentRecord(
            1L, 1L, com.github.klboke.kkrepo.core.RepositoryFormat.OPENVSX, "acme", "demo",
            "1.2.3", "openvsx-extension", new byte[] {1}, attributes, Instant.EPOCH));

    Map<String, Object> json = metadata.extensionJson(
        "https://repo.test", "openvsx-hosted", List.of(view), view, null);
    Map<String, String> files = (Map<String, String>) json.get("files");
    assertEquals("https://repo.test/openvsx-hosted/api/acme/demo/1.2.3/file/extension/package.json",
        files.get("manifest"));
    assertEquals("https://repo.test/openvsx-hosted/api/acme/demo/1.2.3/file/extension/readme.md",
        files.get("readme"));
    assertEquals("https://repo.test/openvsx-hosted/api/acme/demo/1.2.3/file/extension/LICENSE.txt",
        files.get("license"));
    assertEquals("https://repo.test/openvsx-hosted/api/acme/demo/1.2.3/file/extension/changelog.md",
        files.get("changelog"));
    assertEquals(
        "https://repo.test/openvsx-hosted/api/acme/demo/1.2.3/file/extension/images/icon.png",
        files.get("icon"));

    Map<String, Object> minimal = new java.util.LinkedHashMap<>(attributes);
    minimal.put("openvsxFiles", Map.of("manifest", "extension/package.json"));
    OpenVsxExtensionView withoutOptional = OpenVsxExtensionView.fromComponent(
        new com.github.klboke.kkrepo.persistence.jdbc.api.model.ComponentRecord(
            1L, 1L, com.github.klboke.kkrepo.core.RepositoryFormat.OPENVSX, "acme", "demo",
            "1.2.3", "openvsx-extension", new byte[] {1}, minimal, Instant.EPOCH));
    Map<String, String> minimalFiles = (Map<String, String>) (Map<?, ?>) metadata.extensionJson(
        "https://repo.test", "openvsx-hosted", List.of(withoutOptional), withoutOptional, null)
        .get("files");
    assertTrue(minimalFiles.containsKey("download"));
    assertEquals(
        "https://repo.test/openvsx-hosted/api/acme/demo/1.2.3/file/extension/package.json",
        minimalFiles.get("manifest"));
    assertTrue(!minimalFiles.containsKey("readme"));
    assertTrue(!minimalFiles.containsKey("license"));
    assertTrue(!minimalFiles.containsKey("changelog"));
    assertTrue(!minimalFiles.containsKey("icon"));
  }

  @Test
  @SuppressWarnings("unchecked")
  void queryJsonScopesAllVersionsToTheRenderedExtension() {
    OpenVsxExtensionView acme = new OpenVsxExtensionView(
        "acme", "demo", "1.0.0", null, false, "acme.demo-1.0.0.vsix", "Demo", "desc",
        Map.of(), Instant.EPOCH, "acme/demo/1.0.0/acme.demo-1.0.0.vsix", 10, "s1", "s2");
    OpenVsxExtensionView bravo = new OpenVsxExtensionView(
        "bravo", "demo", "2.0.0", null, false, "bravo.demo-2.0.0.vsix", "Demo", "desc",
        Map.of(), Instant.EPOCH, "bravo/demo/2.0.0/bravo.demo-2.0.0.vsix", 10, "s1", "s2");

    Map<String, Object> json = metadata.queryJson(
        "https://repo.test", "openvsx-hosted", List.of(acme, bravo), 0, 10,
        List.of(acme, bravo), null);

    List<Map<String, Object>> extensions = (List<Map<String, Object>>) json.get("extensions");
    assertEquals(java.util.Set.of("1.0.0"),
        ((Map<String, Object>) extensions.get(0).get("allVersions")).keySet());
    assertEquals(java.util.Set.of("2.0.0"),
        ((Map<String, Object>) extensions.get(1).get("allVersions")).keySet());
    assertEquals(List.of("latest"), extensions.get(0).get("versionAlias"));
    assertEquals(List.of("latest"), extensions.get(1).get("versionAlias"));
  }

  private static OpenVsxExtensionView view(String version, String platform) {
    return new OpenVsxExtensionView(
        "acme", "demo", version, platform, version.contains("-"),
        "acme.demo-" + version + ".vsix", "Demo", "desc", Map.of(), Instant.EPOCH,
        "acme/demo/" + version + "/acme.demo-" + version + ".vsix", 1, "s1", "s256");
  }

  @Test
  @SuppressWarnings("unchecked")
  void galleryQueryResponseCarriesThePublisherIdentityAndStableExtensionId() {
    Map<String, Object> body = metadata.vscodeQueryJson(
        "https://repo.test", "openvsx-hosted", List.of(view("1.2.3", null)),
        OpenVsxTestFixtures.query(null, null, null, 18, 0));

    List<Map<String, Object>> results = (List<Map<String, Object>>) body.get("results");
    List<Map<String, Object>> extensions =
        (List<Map<String, Object>>) results.get(0).get("extensions");
    Map<String, Object> extension = extensions.get(0);
    // The VS Code client dereferences rawGalleryExtension.publisher.publisherName and builds the
    // stable extension ID as publisher.publisherName + "." + extensionName.
    Map<String, Object> publisher = (Map<String, Object>) extension.get("publisher");
    assertEquals("acme", publisher.get("publisherName"));
    // The client calls flags.indexOf(...) and uses extensionId as the UUID of later queries.
    assertEquals("", extension.get("flags"));
    String extensionId = (String) extension.get("extensionId");
    assertEquals(extensionId, java.util.UUID.fromString(extensionId).toString());
    assertEquals(extensionId, OpenVsxExtensionView.galleryId("Acme", "Demo"));
    assertEquals("acme", extension.get("publisherName"));
    assertEquals("demo", extension.get("extensionName"));
  }

  @Test
  @SuppressWarnings("unchecked")
  void registryFilesMappingNamesExactZipMembersAndTheJsonManifest() {
    OpenVsxExtensionView view = new OpenVsxExtensionView(
        "acme", "demo", "1.2.3", null, false, "acme.demo-1.2.3.vsix",
        "Demo", "Demo extension",
        Map.of("icon", "images/icon.png"),
        Instant.parse("2026-01-01T00:00:00Z"), "acme/demo/1.2.3/acme.demo-1.2.3.vsix", 10,
        "sha1", "sha256");

    Map<String, Object> json = metadata.extensionJson(
        "https://repo.test", "openvsx-hosted", List.of(view), view, null);
    Map<String, String> files = (Map<String, String>) json.get("files");

    // Open VSX files.manifest is the JSON package manifest; the resource links must name the
    // exact extension/-prefixed ZIP members hosted extraction requires.
    assertEquals("https://repo.test/openvsx-hosted/api/acme/demo/1.2.3/file/package.json",
        files.get("manifest"));
    assertEquals("https://repo.test/openvsx-hosted/api/acme/demo/1.2.3/file/extension/README.md",
        files.get("readme"));
    assertEquals(
        "https://repo.test/openvsx-hosted/api/acme/demo/1.2.3/file/extension/images/icon.png",
        files.get("icon"));
    assertEquals("https://repo.test/openvsx-hosted/api/acme/demo/1.2.3/file/extension/LICENSE",
        files.get("license"));
    assertEquals("https://repo.test/openvsx-hosted/api/acme/demo/1.2.3/file/extension/CHANGELOG.md",
        files.get("changelog"));
  }

  @Test
  void galleryListsTheLatestVersionOfEveryPlatformOrAllVersionsOnRequest() {
    List<OpenVsxExtensionView> views = List.of(
        view("1.0.0", null), view("1.0.0", "win32-x64"), view("1.1.0", "win32-x64"),
        view("1.1.0", "linux-x64"));

    assertEquals(List.of("1.1.0@linux-x64", "1.1.0@win32-x64", "1.0.0@universal"),
        galleryVersions(views, 0x200 | 0x10));
    assertEquals(
        List.of("1.1.0@linux-x64", "1.1.0@win32-x64", "1.0.0@universal", "1.0.0@win32-x64"),
        galleryVersions(views, 0x1));
  }

  @Test
  void galleryFiltersApplyToTheLatestVersionOnly() {
    OpenVsxExtensionView old = OpenVsxExtensionView.fromComponent(OpenVsxTestFixtures.component(
        "acme", "demo", "1.0.0", null, Map.of("categories", List.of("Themes"))));
    OpenVsxExtensionView latest = OpenVsxExtensionView.fromComponent(
        OpenVsxTestFixtures.component(
            "acme", "demo", "2.0.0", null, Map.of("categories", List.of("Other"))));

    assertEquals(0, gallery(List.of(old, latest),
        OpenVsxTestFixtures.query(null, "Themes", null)).size());
    assertEquals(1, gallery(List.of(old, latest),
        OpenVsxTestFixtures.query(null, "Other", null)).size());
  }

  @Test
  @SuppressWarnings("unchecked")
  void galleryVersionCarriesDependenciesReleaseChannelAndPlatformAssets() {
    OpenVsxExtensionView hosted = new OpenVsxExtensionView(
        "acme", "demo", "1.1.0", "linux-x64", true, "acme.demo-1.1.0-linux-x64.vsix", "Demo",
        "desc", Map.of("preview", true, "keywords", List.of("bee"),
            "repository", Map.of("url", "https://example.test/demo.git"),
            "dependencies", Map.of("lodash", "^4"),
            "extensionDependencies", List.of("acme.base", "acme.other")),
        Instant.EPOCH, "path", 10, "s1", "s2",
        Map.of("manifest", "extension/package.json", "readme", "extension/readme.md"));

    Map<String, Object> extension =
        gallery(List.of(hosted), OpenVsxTestFixtures.query()).getFirst();
    assertEquals("preview", extension.get("flags"));
    assertEquals(List.of("bee"), extension.get("tags"));
    Map<String, Object> version =
        ((List<Map<String, Object>>) extension.get("versions")).getFirst();
    assertEquals("acme.base,acme.other",
        property(version, "Microsoft.VisualStudio.Code.ExtensionDependencies"));
    assertEquals("true", property(version, "Microsoft.VisualStudio.Code.PreRelease"));
    assertEquals("https://example.test/demo.git",
        property(version, "Microsoft.VisualStudio.Services.Links.Source"));
    assertTrue(((List<Map<String, Object>>) version.get("files")).contains(Map.of(
        "assetType", "Microsoft.VisualStudio.Services.Content.Details",
        "source", "https://repo.test/openvsx-hosted/api/acme/demo/linux-x64/1.1.0/file/"
            + "extension/readme.md")));

    OpenVsxExtensionView proxied = new OpenVsxExtensionView(
        "acme", "demo", "1.1.0", null, false, "demo.vsix", "Demo", "desc",
        Map.of("bundledExtensions", List.of(
            Map.of("namespace", "acme", "extension", "base", "url", "https://up.test/acme/base"))),
        Instant.EPOCH, "path", 10, "s1", "s2");
    version = ((List<Map<String, Object>>) gallery(List.of(proxied), OpenVsxTestFixtures.query())
        .getFirst().get("versions")).getFirst();
    assertEquals("acme.base", property(version, "Microsoft.VisualStudio.Code.ExtensionPack"));
    Map<String, Object> json = metadata.extensionJson(
        "https://repo.test", "openvsx-proxy", List.of(proxied), proxied, null);
    assertEquals("https://repo.test/openvsx-proxy/api/acme/base",
        ((List<Map<String, Object>>) json.get("bundledExtensions")).getFirst().get("url"));
  }

  @Test
  @SuppressWarnings("unchecked")
  void galleryLatestOffersTheReleaseAndThePreRelease() {
    OpenVsxExtensionView release = view("1.0.0", null);
    OpenVsxExtensionView prerelease = new OpenVsxExtensionView(
        "acme", "demo", "1.1.0", null, true, "demo.vsix", "Demo", "desc", Map.of(), Instant.EPOCH,
        "path", 1, "s1", "s256");

    Map<String, Object> json = metadata.vscodeLatestJson(
        "https://repo.test", "openvsx-hosted", List.of(view("0.9.0", null), release, prerelease));

    assertEquals(List.of("1.1.0", "1.0.0"),
        ((List<Map<String, Object>>) json.get("versions")).stream()
            .map(version -> version.get("version")).toList());
    assertNull(metadata.vscodeLatestJson("https://repo.test", "openvsx-hosted", List.of()));
  }

  @Test
  void advertisedVersionAliasesResolve() {
    OpenVsxExtensionView release = view("1.0.0", null);
    OpenVsxExtensionView prerelease = view("2.0.0-rc.1", null);

    assertEquals("1.0.0",
        metadata.findVersion(List.of(release, prerelease), "latest", null).version());
    assertEquals("2.0.0-rc.1",
        metadata.findVersion(List.of(release, prerelease), "pre-release", null).version());
    assertNull(metadata.findVersion(List.of(release), "pre-release", null));
  }

  private List<String> galleryVersions(List<OpenVsxExtensionView> views, int flags) {
    OpenVsxQuery query = OpenVsxTestFixtures.query().withVscodeBody(
        ("{\"filters\":[{\"criteria\":[]}],\"flags\":" + flags + "}")
            .getBytes(java.nio.charset.StandardCharsets.UTF_8), new ObjectMapper());
    return ((List<?>) gallery(views, query).getFirst().get("versions")).stream()
        .map(Map.class::cast)
        .map(version -> version.get("version") + "@" + version.get("targetPlatform"))
        .toList();
  }

  @SuppressWarnings("unchecked")
  private List<Map<String, Object>> gallery(
      List<OpenVsxExtensionView> views, OpenVsxQuery query) {
    Map<String, Object> body =
        metadata.vscodeQueryJson("https://repo.test", "openvsx-hosted", views, query);
    return (List<Map<String, Object>>) ((List<Map<String, Object>>) body.get("results"))
        .getFirst().get("extensions");
  }

  @SuppressWarnings("unchecked")
  private static Object property(Map<String, Object> version, String key) {
    return ((List<Map<String, Object>>) version.get("properties")).stream()
        .filter(property -> key.equals(property.get("key")))
        .map(property -> property.get("value")).findFirst().orElse(null);
  }
}
