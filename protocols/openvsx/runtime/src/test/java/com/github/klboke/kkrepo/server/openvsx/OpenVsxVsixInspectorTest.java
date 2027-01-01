package com.github.klboke.kkrepo.server.openvsx;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.klboke.kkrepo.server.runtime.RepositoryExceptions;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class OpenVsxVsixInspectorTest {
  @TempDir
  Path tempDir;

  @Test
  void readsCanonicalPackageJson() throws Exception {
    Path vsix = tempDir.resolve("demo.vsix");
    Files.write(vsix, vsix("""
        {"publisher":"acme","name":"demo","version":"1.2.3","displayName":"Demo",
         "description":"Demo extension","categories":["Programming Languages"]}
        """));

    OpenVsxVsixInspector.Inspected inspected =
        new OpenVsxVsixInspector(new ObjectMapper()).inspect(vsix);

    assertEquals("acme", inspected.namespace());
    assertEquals("demo", inspected.name());
    assertEquals("1.2.3", inspected.version());
    assertEquals("Demo", inspected.displayName());
    assertFalse(inspected.prerelease());
    assertEquals("acme.demo-1.2.3.vsix", inspected.fileName());
  }

  @Test
  void platformSpecificPackagesGetDistinctNames() throws Exception {
    Path vsix = tempDir.resolve("demo-linux.vsix");
    Files.write(vsix, vsix("""
        {"publisher":"acme","name":"demo","version":"1.2.3","targetPlatform":"linux-x64"}
        """));

    OpenVsxVsixInspector.Inspected inspected =
        new OpenVsxVsixInspector(new ObjectMapper()).inspect(vsix);

    assertEquals("linux-x64", inspected.targetPlatform());
    assertEquals("acme.demo-1.2.3-linux-x64.vsix", inspected.fileName());
  }

  @Test
  void readsTargetPlatformFromTheVsixManifestIdentity() throws Exception {
    Map<String, byte[]> entries = new java.util.LinkedHashMap<>();
    entries.put("extension/package.json", """
        {"publisher":"acme","name":"platform","version":"1.0.0"}
        """.getBytes(StandardCharsets.UTF_8));
    entries.put("extension.vsixmanifest", """
        <?xml version="1.0" encoding="utf-8"?>
        <PackageManifest Version="2.0.0"
            xmlns="http://schemas.microsoft.com/developer/vsx-schema/2011">
          <Metadata>
            <Identity Language="en-US" Id="platform" Version="1.0.0" Publisher="acme"
                TargetPlatform="win32-x64" />
          </Metadata>
        </PackageManifest>
        """.getBytes(StandardCharsets.UTF_8));
    Path archive = tempDir.resolve("platform.vsix");
    Files.write(archive, zip(entries));

    OpenVsxVsixInspector.Inspected inspected =
        new OpenVsxVsixInspector(new ObjectMapper()).inspect(archive);

    assertEquals("win32-x64", inspected.targetPlatform());
    assertEquals("acme.platform-1.0.0-win32-x64.vsix", inspected.fileName());
  }

  @Test
  void acceptsLegitimateNamesContainingDotDot() throws Exception {
    Path archive = tempDir.resolve("dots-archive.vsix");
    Map<String, byte[]> entries = new java.util.LinkedHashMap<>();
    entries.put("extension/package.json", """
        {"publisher":"acme","name":"demo","version":"1.2.3"}
        """.getBytes(StandardCharsets.UTF_8));
    // A file name containing ".." is legal as long as it is not a traversal segment.
    entries.put("extension/foo..bar.js", "content".getBytes(StandardCharsets.UTF_8));
    Files.write(archive, zip(entries));

    OpenVsxVsixInspector.Inspected inspected =
        new OpenVsxVsixInspector(new ObjectMapper()).inspect(archive);
    assertEquals("demo", inspected.name());
  }

  @Test
  void rejectsUnsignedOrInvalidArchive() throws Exception {
    Path vsix = tempDir.resolve("bad.vsix");
    Files.write(vsix, vsix("""
        {"publisher":"acme","name":"demo","version":"not a version"}
        """));
    assertThrows(RepositoryExceptions.BadRequestException.class,
        () -> new OpenVsxVsixInspector(new ObjectMapper()).inspect(vsix));

    Path empty = tempDir.resolve("empty.vsix");
    Files.write(empty, vsixWithoutPackageJson());
    assertThrows(RepositoryExceptions.BadRequestException.class,
        () -> new OpenVsxVsixInspector(new ObjectMapper()).inspect(empty));
  }

  @Test
  void anUnknownTargetPlatformIsNotPublishedAsUniversal() throws Exception {
    assertRefused("Unsupported target platform: linux-riscv64", Map.of("extension/package.json",
        "{\"publisher\":\"acme\",\"name\":\"demo\",\"version\":\"1.0.0\",\"targetPlatform\":\"linux-riscv64\"}"
            .getBytes(StandardCharsets.UTF_8)));
  }

  @Test
  void hostileOrIncompleteArchivesAreRefusedWithTheirReason() throws Exception {
    byte[] manifest = "{\"publisher\":\"acme\",\"name\":\"demo\",\"version\":\"1.0.0\"}"
        .getBytes(StandardCharsets.UTF_8);
    for (String name : new String[] {"/etc/passwd", "\\share", "extension/../../x", "extension/./x",
        "extension/a\nb"}) {
      assertRefused("Unsafe VSIX entry", Map.of("extension/package.json", manifest, name, manifest));
    }
    assertRefused("VSIX package.json must declare a valid publisher and name", Map.of(
        "extension/package.json", "{\"name\":\"demo\",\"version\":\"1.0.0\"}".getBytes(StandardCharsets.UTF_8)));
    assertRefused("VSIX package.json is too large",
        Map.of("extension/package.json", new byte[4 * 1024 * 1024 + 1]));
    assertRefused("Invalid VSIX archive",
        Map.of("extension/package.json", "not json".getBytes(StandardCharsets.UTF_8)));
  }

  @Test
  void archivesBeyondTheLimitsAreRefused() throws Exception {
    assertRefused("VSIX payload is too large to inspect", OpenVsxTestFixtures.oversizedZip());
    assertRefused("VSIX contains too many entries", OpenVsxTestFixtures.crowdedZip(100_001));
  }

  private void assertRefused(String message, Map<String, byte[]> entries) throws Exception {
    assertRefused(message, zip(entries));
  }

  private void assertRefused(String message, byte[] content) throws Exception {
    Path archive = tempDir.resolve("refused.vsix");
    Files.write(archive, content);
    assertEquals(message, assertThrows(RepositoryExceptions.BadRequestException.class,
        () -> new OpenVsxVsixInspector(new ObjectMapper()).inspect(archive)).getMessage());
  }

  @Test
  void resourcesKeepTheirNamesInTheArchive() throws Exception {
    Map<String, byte[]> entries = new java.util.LinkedHashMap<>();
    entries.put("package.json", """
        {"publisher":"acme","name":"demo","version":"1.0.0","icon":"./Images/Icon.png"}
        """.getBytes(StandardCharsets.UTF_8));
    // A manifest that cannot be parsed only loses the information it would add.
    entries.put("extension.vsixmanifest", "<broken".getBytes(StandardCharsets.UTF_8));
    entries.put("extension/images/icon.png", new byte[1]);
    entries.put("extension/ReadMe.md", new byte[1]);
    entries.put("extension/LICENSE.txt", new byte[1]);
    entries.put("extension/Changelog.md", new byte[1]);
    Path archive = tempDir.resolve("resources.vsix");
    Files.write(archive, zip(entries));

    OpenVsxVsixInspector.Inspected inspected =
        new OpenVsxVsixInspector(new ObjectMapper()).inspect(archive);

    assertEquals(null, inspected.targetPlatform());
    assertEquals(Map.of("manifest", "package.json", "icon", "extension/images/icon.png",
        "readme", "extension/ReadMe.md", "license", "extension/LICENSE.txt",
        "changelog", "extension/Changelog.md"), inspected.files());
  }

  private static byte[] vsix(String packageJson) throws Exception {
    return zip("extension/package.json", packageJson.getBytes(StandardCharsets.UTF_8));
  }

  private static byte[] vsixWithoutPackageJson() throws Exception {
    return zip("extension/README.md", "hello".getBytes(StandardCharsets.UTF_8));
  }

  private static byte[] zip(String name, byte[] content) throws Exception {
    return zip(Map.of(name, content));
  }

  private static byte[] zip(Map<String, byte[]> entries) throws Exception {
    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
      for (Map.Entry<String, byte[]> entry : entries.entrySet()) {
        zip.putNextEntry(new ZipEntry(entry.getKey()));
        zip.write(entry.getValue());
        zip.closeEntry();
      }
    }
    return bytes.toByteArray();
  }

  @Test
  void preReleaseComesFromTheManifestAndNotFromThePreviewLabel() throws Exception {
    String packageJson = """
        {"publisher":"acme","name":"demo","version":"1.1.0","preview":%s}
        """;
    String manifest = """
        <?xml version="1.0" encoding="utf-8"?>
        <PackageManifest Version="2.0.0"
            xmlns="http://schemas.microsoft.com/developer/vsx-schema/2011">
          <Metadata><Properties>
            <Property Id="Microsoft.VisualStudio.Code.Engine" Value="^1.80.0" />
            <Property Id="Microsoft.VisualStudio.Code.PreRelease" Value="%s" />
          </Properties></Metadata>
        </PackageManifest>
        """;
    for (boolean prerelease : new boolean[] {true, false}) {
      Path archive = tempDir.resolve("prerelease-" + prerelease + ".vsix");
      Files.write(archive, zip(Map.of(
          "extension/package.json",
          packageJson.formatted(!prerelease).getBytes(StandardCharsets.UTF_8),
          "extension.vsixmanifest",
          manifest.formatted(prerelease).getBytes(StandardCharsets.UTF_8))));

      assertEquals(prerelease,
          new OpenVsxVsixInspector(new ObjectMapper()).inspect(archive).prerelease());
    }
  }
}
