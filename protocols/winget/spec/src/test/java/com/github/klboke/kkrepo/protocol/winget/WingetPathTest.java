package com.github.klboke.kkrepo.protocol.winget;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

class WingetPathTest {
  private final WingetPath.WingetPathParser parser = WingetPath.parser();

  @Test
  void parsesRoutesWithOptionalApiPrefixAndSlashes() {
    assertEquals(WingetPath.Kind.UNKNOWN, parser.parse(null).kind());
    assertEquals(WingetPath.Kind.UNKNOWN, parser.parse("").kind());
    assertEquals(WingetPath.Kind.INFORMATION, parser.parse("/api/information/").kind());
    assertEquals(WingetPath.Kind.MANIFEST_SEARCH, parser.parse("api/manifestSearch").kind());
    assertEquals(WingetPath.Kind.PACKAGE_MANIFESTS, parser.parse("packageManifests").kind());
    assertEquals(WingetPath.Kind.PACKAGES, parser.parse("packages").kind());
    assertEquals(WingetPath.Kind.PACKAGES, parser.parse("packages/query").kind());
    assertEquals(WingetPath.Kind.UNKNOWN, parser.parse("unknown").kind());

    WingetPath manifest = parser.parse("api/packageManifests/Contoso.Tool");
    assertEquals(WingetPath.Kind.MANIFEST, manifest.kind());
    assertEquals("Contoso.Tool", manifest.packageIdentifier());
  }

  @Test
  void rejectsMalformedPackageIdentifiers() {
    assertEquals(WingetPath.Kind.UNKNOWN, parser.parse("packageManifests/Contoso/Tool").kind());
    assertEquals(400, assertThrows(WingetException.class,
        () -> parser.parse("packageManifests/%zz")).status());
    assertEquals(400, assertThrows(WingetException.class,
        () -> parser.parse("packageManifests/" + "a".repeat(129))).status());
  }

  @Test
  void normalizedTrimsAndLowercases() {
    assertEquals("", WingetPath.normalized(null));
    assertEquals("contoso.tool", WingetPath.normalized(" Contoso.Tool "));
  }
}
