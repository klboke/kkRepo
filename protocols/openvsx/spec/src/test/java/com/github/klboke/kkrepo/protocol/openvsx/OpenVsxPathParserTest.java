package com.github.klboke.kkrepo.protocol.openvsx;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

class OpenVsxPathParserTest {
  private final OpenVsxPathParser parser = new OpenVsxPathParser();

  @Test
  void parsesRegistryMetadataRoutes() {
    assertEquals(OpenVsxPath.Kind.ROOT, parser.parse("").kind());
    assertEquals(OpenVsxPath.Kind.REGISTRY_VERSION, parser.parse("api/version").kind());
    assertEquals(OpenVsxPath.Kind.SEARCH, parser.parse("api/-/search").kind());
    assertEquals(OpenVsxPath.Kind.QUERY, parser.parse("api/-/query").kind());
    assertEquals(OpenVsxPath.Kind.QUERY, parser.parse("api/v2/-/query").kind());
    assertEquals(OpenVsxPath.Kind.PUBLISH, parser.parse("api/-/publish").kind());

    OpenVsxPath latest = parser.parse("api/redhat/java");
    assertEquals(OpenVsxPath.Kind.EXTENSION, latest.kind());
    assertEquals("redhat", latest.namespace());
    assertEquals("java", latest.extension());

    assertEquals(OpenVsxPath.Kind.EXTENSION_VERSIONS,
        parser.parse("api/redhat/java/versions").kind());
    assertEquals(OpenVsxPath.Kind.VERSION_REFERENCES,
        parser.parse("api/redhat/java/version-references").kind());
    assertEquals(OpenVsxPath.Kind.EXTENSION_VERSION,
        parser.parse("api/redhat/java/1.2.3").kind());
    assertEquals(OpenVsxPath.Kind.REVIEWS, parser.parse("api/redhat/java/reviews").kind());

    OpenVsxPath file = parser.parse("api/redhat/java/1.2.3/file/extension/package.json");
    assertEquals(OpenVsxPath.Kind.FILE, file.kind());
    assertEquals("extension/package.json", file.filePath());

    assertEquals(OpenVsxPath.Kind.PLATFORM_EXTENSION,
        parser.parse("api/redhat/java/linux-x64").kind());
    assertEquals(OpenVsxPath.Kind.PLATFORM_VERSIONS,
        parser.parse("api/redhat/java/linux-x64/versions").kind());
    assertEquals(OpenVsxPath.Kind.PLATFORM_VERSION,
        parser.parse("api/redhat/java/linux-x64/1.2.3").kind());
    assertEquals(OpenVsxPath.Kind.PLATFORM_FILE,
        parser.parse("api/redhat/java/linux-x64/1.2.3/file/x").kind());
  }

  @Test
  void parsesVscodeGalleryCompatibilityRoutes() {
    assertEquals(OpenVsxPath.Kind.VSCODE_QUERY,
        parser.parse("vscode/gallery/extensionquery").kind());
    OpenVsxPath latest = parser.parse("vscode/gallery/redhat/java/latest");
    assertEquals(OpenVsxPath.Kind.VSCODE_LATEST, latest.kind());
    assertEquals("redhat", latest.namespace());
    assertEquals("java", latest.extension());
    OpenVsxPath vsix = parser.parse(
        "vscode/gallery/publishers/redhat/vsextensions/java/1.0.0/vspackage");
    assertEquals(OpenVsxPath.Kind.VSCODE_VSPACKAGE, vsix.kind());
    assertEquals(OpenVsxPath.Kind.VSCODE_ASSET,
        parser.parse("vscode/asset/redhat/java/1.0.0/Microsoft.VisualStudio.Services.Icons.Default")
            .kind());
    assertEquals(OpenVsxPath.Kind.VSCODE_UNPKG,
        parser.parse("vscode/unpkg/redhat/java/1.0.0/extension/package.json").kind());
    assertEquals(OpenVsxPath.Kind.VSCODE_ITEM, parser.parse("vscode/item").kind());
  }

  @Test
  void rejectsTraversalAndNeverDecodesAgain() {
    assertEquals(OpenVsxPath.Kind.UNKNOWN, parser.parse("vscode/%69tem").kind());
    assertEquals("extension/100%.txt",
        parser.parse("api/redhat/java/1.0.0/file/extension/100%.txt").filePath());
    assertThrows(IllegalArgumentException.class, () -> parser.parse("api/redhat\\java"));
    assertThrows(IllegalArgumentException.class, () -> parser.parse("api/../java"));
    assertThrows(IllegalArgumentException.class, () -> parser.parse("api/redhat//java"));
    assertEquals(OpenVsxPath.Kind.NAMESPACE, parser.parse("api/redhat").kind());
    assertEquals(OpenVsxPath.Kind.UNKNOWN, parser.parse("api/-/unknown").kind());
  }

  @Test
  void anInvalidIdentityOrAnUnknownShapeIsNotARoute() {
    for (String path : List.of("api", "other", "api/bad name/java", "api/bad name",
        "api/redhat/java/bad version", "api/redhat/java/linux-x64/bad version",
        "api/redhat/java/1.0.0/other", "api/redhat/java/linux-x64/1.0.0/other",
        "vscode/gallery/bad name/java/latest",
        "vscode/gallery/publishers/redhat/vsextensions/java/bad version/vspackage",
        "vscode/asset/redhat/java/bad version/Icon", "vscode/unpkg/redhat/java/bad version",
        "vscode/other")) {
      assertEquals(OpenVsxPath.Kind.UNKNOWN, parser.parse(path).kind(), path);
    }
    assertThrows(IllegalArgumentException.class, () -> parser.parse("api/redhat/java\u0000"));
  }

  @Test
  void onlyDownloadRoutesAreFilesAndOnlyPublishPublishes() {
    for (String path : List.of("api/redhat/java/1.2.3/file/x", "api/redhat/java/web/1.2.3/file/x",
        "vscode/gallery/publishers/redhat/vsextensions/java/1.0.0/vspackage",
        "vscode/asset/redhat/java/1.0.0/Icon/extension/a/b.png", "vscode/unpkg/redhat/java/1.0.0")) {
      assertTrue(parser.parse(path).file(), path);
      assertFalse(parser.parse(path).publish(), path);
    }
    assertEquals("extension/a/b.png",
        parser.parse("vscode/asset/redhat/java/1.0.0/Icon/extension/a/b.png").filePath());
    assertEquals("", parser.parse("vscode/unpkg/redhat/java/1.0.0").filePath());
    OpenVsxPath references = parser.parse("api/redhat/java/linux-x64/version-references");
    assertEquals(OpenVsxPath.Kind.PLATFORM_VERSION_REFERENCES, references.kind());
    assertEquals("linux-x64", references.targetPlatform());
    assertFalse(references.file());
    assertTrue(parser.parse("api/-/publish").publish());
  }
}
