package com.github.klboke.kkrepo.server.openvsx;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.ComponentRecord;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class OpenVsxComponentFactoryTest {
  private final OpenVsxComponentFactory factory = new OpenVsxComponentFactory();
  private final RepositoryRuntime runtime = runtime();

  @Test
  void platformNeutralComponentDoesNotStoreNullAttributes() {
    OpenVsxVsixInspector.Inspected inspected = inspected(
        null, "acme.demo-1.0.0.vsix");

    ComponentRecord component = factory.component(
        runtime, inspected, "acme/demo/1.0.0/acme.demo-1.0.0.vsix",
        "sha1", "sha256", 10, Instant.EPOCH);

    assertFalse(component.attributes().containsKey("openvsxTargetPlatform"));
    assertEquals("1.0.0", component.version());
  }

  @Test
  void platformVariantsUseDistinctStoragePaths() {
    OpenVsxVsixInspector.Inspected linux = inspected(
        "linux-x64", "acme.demo-1.0.0-linux-x64.vsix");
    OpenVsxVsixInspector.Inspected darwin = inspected(
        "darwin-x64", "acme.demo-1.0.0-darwin-x64.vsix");

    assertNotEquals(OpenVsxComponentFactory.storagePath(linux),
        OpenVsxComponentFactory.storagePath(darwin));
    assertTrue(OpenVsxComponentFactory.storagePath(linux)
        .endsWith("/acme.demo-1.0.0-linux-x64.vsix"));
  }

  @Test
  void recordsTheActualArchiveMembersAndManifestPlatform(@TempDir Path tempDir) throws Exception {
    Map<String, byte[]> entries = new LinkedHashMap<>();
    entries.put("extension/package.json", """
        {"publisher":"acme","name":"demo","version":"1.2.3","icon":"images/icon.png",
         "engines":{"vscode":"^1.80.0"}}
        """.getBytes(StandardCharsets.UTF_8));
    entries.put("extension/readme.md", "readme".getBytes(StandardCharsets.UTF_8));
    entries.put("extension/LICENSE.txt", "license".getBytes(StandardCharsets.UTF_8));
    entries.put("extension/changelog.md", "changes".getBytes(StandardCharsets.UTF_8));
    entries.put("extension/images/icon.png", new byte[] {1, 2, 3});
    entries.put("extension.vsixmanifest", """
        <?xml version="1.0" encoding="utf-8"?>
        <PackageManifest Version="2.0.0"
            xmlns="http://schemas.microsoft.com/developer/vsx-schema/2011">
          <Metadata>
            <Identity Language="en-US" Id="demo" Version="1.2.3" Publisher="acme"
                TargetPlatform="linux-x64" />
          </Metadata>
        </PackageManifest>
        """.getBytes(StandardCharsets.UTF_8));
    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
      for (Map.Entry<String, byte[]> entry : entries.entrySet()) {
        zip.putNextEntry(new ZipEntry(entry.getKey()));
        zip.write(entry.getValue());
        zip.closeEntry();
      }
    }
    Path archive = tempDir.resolve("demo.vsix");
    Files.write(archive, bytes.toByteArray());
    OpenVsxVsixInspector.Inspected inspected =
        new OpenVsxVsixInspector(new ObjectMapper()).inspect(archive, null);

    ComponentRecord component = factory.component(
        runtime, inspected, "acme/demo/1.2.3/acme.demo-1.2.3-linux-x64.vsix",
        "sha1", "sha256", 10, Instant.EPOCH);

    assertEquals("linux-x64", component.attributes().get("openvsxTargetPlatform"));
    assertEquals("linux-x64", inspected.targetPlatform());
    assertEquals(Map.of(
        "manifest", "extension/package.json",
        "readme", "extension/readme.md",
        "license", "extension/LICENSE.txt",
        "changelog", "extension/changelog.md",
        "icon", "extension/images/icon.png"), component.attributes().get("openvsxFiles"));
  }

  private static OpenVsxVsixInspector.Inspected inspected(String platform, String fileName) {
    return new OpenVsxVsixInspector.Inspected(
        "acme", "demo", "1.0.0", platform, false, fileName, "Demo", "desc", Map.of());
  }

  private static RepositoryRuntime runtime() {
    return new RepositoryRuntime(
        1L, "openvsx-hosted", RepositoryFormat.OPENVSX, RepositoryType.HOSTED,
        "openvsx-hosted", true, 1L, "ALLOW", null, null, true, null, null, null, null, null,
        List.of());
  }
}
