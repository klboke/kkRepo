package com.github.klboke.kkrepo.server.winget;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.klboke.kkrepo.protocol.winget.WingetManifest;
import com.github.klboke.kkrepo.protocol.winget.WingetManifestParser;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Group merge rules: first member wins on the (version, channel) identity, and the merged list is
 * ordered by WinGet version semantics rather than by member order.
 */
class WingetManifestsTest {
  private final ObjectMapper mapper = new ObjectMapper();
  private final WingetManifestParser parser = new WingetManifestParser();

  @Test
  void filteringMatchesVersionAndChannelCaseInsensitively() {
    WingetManifest manifest = manifest("Contoso.Tool", "1.0.0", "1.10.0", "2.0.0");

    assertEquals(1, WingetManifests.filter(manifest, "1.0.0", null).versions().size());
    // Blank selectors mean "no filter" and must not drop every version.
    assertEquals(3, WingetManifests.filter(manifest, "", " ").versions().size());
    assertEquals(3, WingetManifests.filter(manifest, null, "").versions().size());
    assertEquals(1, WingetManifests.filter(manifest, "2.0.0", "").versions().size());
    assertEquals(0, WingetManifests.filter(manifest, "9.9.9", null).versions().size());
  }

  @Test
  void filteringReturnsVersionsInWinGetOrderNotDeclarationOrder() {
    WingetManifest manifest = manifest("Contoso.Tool", "2.0.0", "1.10.0", "1.2.0");

    List<String> versions = WingetManifests.filter(manifest, null, null).versions().stream()
        .map(version -> version.packageVersion())
        .toList();

    assertEquals(List.of("1.2.0", "1.10.0", "2.0.0"), versions);
  }

  @Test
  void mergingKeepsTheFirstMemberForADuplicateVersionAndSortsTheResult() {
    WingetManifest first = manifest("Contoso.Tool", "1.0.0", "3.0.0");
    WingetManifest second = manifest("Contoso.Tool", "1.0.0", "2.0.0");

    WingetManifest merged = WingetManifests.merge("Contoso.Tool", List.of(first, second));

    assertEquals(3, merged.versions().size());
    assertEquals(List.of("1.0.0", "2.0.0", "3.0.0"), merged.versions().stream()
        .map(version -> version.packageVersion())
        .toList());
    assertEquals("Contoso.Tool", merged.packageIdentifier());
    // The surviving 1.0.0 still comes from the first member's manifest.
    assertEquals(first.versions().getFirst().manifest(), merged.versions().getFirst().manifest());
  }

  @Test
  void identitySeparatesVersionsThatDifferOnlyByChannel() {
    WingetManifest withChannel = manifestWithChannel("Contoso.Tool", "1.0.0", "beta");
    WingetManifest withoutChannel = manifest("Contoso.Tool", "1.0.0");

    WingetManifest merged = WingetManifests.merge(
        "Contoso.Tool", List.of(withChannel, withoutChannel, withChannel));

    // Stable and beta are two identities, and the repeated beta entry collapses into one.
    assertEquals(2, merged.versions().size());
  }

  @Test
  void mergingAnEmptyMemberListYieldsAnEmptyManifest() {
    WingetManifest merged = WingetManifests.merge("Contoso.Tool", List.of());

    assertEquals("Contoso.Tool", merged.packageIdentifier());
    assertEquals(List.of(), merged.versions());
  }

  private WingetManifest manifest(String identifier, String... versions) {
    return parse(identifier, versions, null);
  }

  private WingetManifest manifestWithChannel(String identifier, String version, String channel) {
    return parse(identifier, new String[] {version}, channel);
  }

  private WingetManifest parse(String identifier, String[] versions, String channel) {
    String publisher = identifier.substring(0, identifier.indexOf('.'));
    StringBuilder body = new StringBuilder("{\"PackageIdentifier\":\"" + identifier + "\",\"Versions\":[");
    for (int i = 0; i < versions.length; i++) {
      if (i > 0) {
        body.append(',');
      }
      body.append("""
          {"PackageIdentifier":"%s","PackageVersion":"%s","Channel":"%s",
           "DefaultLocale":{"PackageLocale":"en-US","Publisher":"%s","PackageName":"%s Tool","ShortDescription":"Contoso tool for tests"},
           "Installers":[{"InstallerType":"msi","Architecture":"x64","InstallerUrl":"https://contoso.example/setup.msi","InstallerSha256":"9f86d081884c7d659a2feaa0c55ad015a3bf4f1b2b0b822cd15d6c15b0f00a08"}]}
          """.formatted(identifier, versions[i], channel == null ? "" : channel, publisher, publisher));
    }
    body.append("]}");
    try {
      return parser.parse(mapper.readTree(body.toString()));
    } catch (Exception invalid) {
      throw new IllegalStateException(invalid);
    }
  }
}
