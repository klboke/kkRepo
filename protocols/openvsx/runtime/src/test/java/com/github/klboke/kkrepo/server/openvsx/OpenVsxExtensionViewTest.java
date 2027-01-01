package com.github.klboke.kkrepo.server.openvsx;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.ComponentRecord;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

class OpenVsxExtensionViewTest {
  @Test
  void defaultsEveryOptionalAttribute() {
    OpenVsxExtensionView view = OpenVsxExtensionView.fromComponent(
        component(null, Instant.parse("2026-02-03T00:00:00Z")));

    assertEquals("acme", view.namespace());
    assertEquals("1.0.0", view.version());
    assertNull(view.targetPlatform());
    assertEquals(Map.of(), view.packageJson());
    assertEquals(Instant.EPOCH, view.timestamp());
    assertEquals("acme.demo-1.0.0.vsix", view.fileName());
    assertNull(view.displayName());
    assertNull(view.description());
    assertNull(view.storagePath());
    assertEquals(0, view.size());
    assertNull(view.sha1());
    assertNull(view.sha256());
    assertEquals("1.0.0", view.versionKey());
    assertEquals("acme.demo", view.extensionId());
  }

  @Test
  void readsEveryProjectedAttribute() {
    Map<String, Object> attributes = new LinkedHashMap<>();
    attributes.put("openvsxVersion", "2.0.0-rc.1");
    attributes.put("openvsxTargetPlatform", "linux-x64");
    attributes.put("openvsxPrerelease", true);
    attributes.put("openvsxFileName", "custom.vsix");
    attributes.put("openvsxPackageJson",
        Map.of("displayName", "Demo", "description", "Desc"));
    attributes.put("openvsxTimestamp", "2026-01-01T00:00:00Z");
    attributes.put("openvsxPath", "acme/demo/2.0.0-rc.1/custom.vsix");
    attributes.put("openvsxSize", 42L);
    attributes.put("openvsxSha1", "s1");
    attributes.put("openvsxSha256", "s256");

    OpenVsxExtensionView view =
        OpenVsxExtensionView.fromComponent(component(attributes, Instant.EPOCH));

    assertEquals("2.0.0-rc.1", view.version());
    assertEquals("linux-x64", view.targetPlatform());
    assertTrue(view.prerelease());
    assertEquals("custom.vsix", view.fileName());
    assertEquals("Demo", view.displayName());
    assertEquals("Desc", view.description());
    assertEquals(Instant.parse("2026-01-01T00:00:00Z"), view.timestamp());
    assertEquals("acme/demo/2.0.0-rc.1/custom.vsix", view.storagePath());
    assertEquals(42, view.size());
    assertEquals("s1", view.sha1());
    assertEquals("s256", view.sha256());
    assertEquals("2.0.0-rc.1@linux-x64", view.versionKey());
  }

  @Test
  void invalidTimestampFallsBackToTheComponentUpdateTime() {
    Map<String, Object> attributes = new LinkedHashMap<>();
    attributes.put("openvsxTimestamp", "not-a-time");
    Instant updated = Instant.parse("2026-03-04T05:06:07Z");

    assertEquals(updated,
        OpenVsxExtensionView.fromComponent(component(attributes, updated)).timestamp());
    assertEquals(Instant.EPOCH,
        OpenVsxExtensionView.fromComponent(component(attributes, null)).timestamp());
  }

  @Test
  void packageJsonThatIsNotAMapIsIgnored() {
    OpenVsxExtensionView view = OpenVsxExtensionView.fromComponent(
        component(Map.of("openvsxPackageJson", "not-a-map"), Instant.EPOCH));

    assertEquals(Map.of(), view.packageJson());
  }

  @Test
  void sizeAcceptsNumbersNumericStringsAndRejectsGarbage() {
    assertEquals(7, sizeOf(7));
    assertEquals(8, sizeOf("8"));
    assertEquals(0, sizeOf("not-a-number"));
    assertEquals(0, sizeOf(null));
  }

  @Test
  void defaultFileNameOnlyAppendsNonUniversalPlatforms() {
    assertEquals("acme.demo-1.0.0.vsix",
        OpenVsxExtensionView.defaultFileName("acme", "demo", "1.0.0", null));
    assertEquals("acme.demo-1.0.0.vsix",
        OpenVsxExtensionView.defaultFileName("acme", "demo", "1.0.0", "universal"));
    assertEquals("acme.demo-1.0.0-linux-x64.vsix",
        OpenVsxExtensionView.defaultFileName("acme", "demo", "1.0.0", "linux-x64"));
  }

  @Test
  void packageFieldsRemovesIdentityFieldsAndAppliesFallbacks() {
    Map<String, Object> attributes = new LinkedHashMap<>();
    attributes.put("openvsxDisplayName", "New name");
    attributes.put("openvsxPackageJson", Map.of(
        "publisher", "acme", "name", "demo", "version", "1.0.0", "displayName", "Old name"));
    OpenVsxExtensionView view =
        OpenVsxExtensionView.fromComponent(component(attributes, Instant.EPOCH));

    Map<String, Object> fields = view.packageFields();

    assertFalse(fields.containsKey("publisher"));
    assertFalse(fields.containsKey("name"));
    assertFalse(fields.containsKey("version"));
    assertEquals("New name", fields.get("displayName"));
  }

  private static int sizeOf(Object size) {
    Map<String, Object> attributes = new LinkedHashMap<>();
    attributes.put("openvsxSize", size);
    return (int) OpenVsxExtensionView.fromComponent(
        component(attributes, Instant.EPOCH)).size();
  }

  private static ComponentRecord component(Map<String, Object> attributes, Instant updated) {
    return new ComponentRecord(1L, 1L, RepositoryFormat.OPENVSX, "acme", "demo", "1.0.0",
        "openvsx-extension", new byte[] {1}, attributes, updated);
  }

  @Test
  void galleryAssetTypesMapToTheRecordedMembersOrTheUsualNames() {
    Map<String, String> usual = Map.of(
        "Microsoft.VisualStudio.Services.Icons.Default", "extension/icon.png",
        "Microsoft.VisualStudio.Services.Content.Details", "extension/README.md",
        "Microsoft.VisualStudio.Services.Content.Changelog", "extension/CHANGELOG.md",
        "Microsoft.VisualStudio.Services.Content.License", "extension/LICENSE",
        "Microsoft.VisualStudio.Code.Manifest", "extension/package.json",
        "Microsoft.VisualStudio.Services.VsixManifest", "extension.vsixmanifest",
        "Microsoft.VisualStudio.Services.VsixSignature", "extension.vsixsignature",
        "Unknown", "");
    OpenVsxExtensionView plain = assets(Map.of(), Map.of());
    usual.forEach((type, member) -> assertEquals(member, plain.assetMember(type)));
    assertEquals("", plain.assetMember(null));
    assertEquals("media/i.svg", assets(Map.of("icon", "media/i.svg"), Map.of())
        .assetMember("Microsoft.VisualStudio.Services.Icons.Default"));
    assertEquals("extension/readme.txt", assets(Map.of(), Map.of("readme", "extension/readme.txt"))
        .assetMember("Microsoft.VisualStudio.Services.Content.Details"));
  }

  private static OpenVsxExtensionView assets(Map<String, Object> packageJson, Map<String, String> files) {
    return new OpenVsxExtensionView("acme", "demo", "1.0.0", null, false, "demo.vsix", null, null,
        packageJson, Instant.EPOCH, "path", 1, "s1", "s2", files);
  }
}
