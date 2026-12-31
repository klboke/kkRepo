package com.github.klboke.kkrepo.protocol.winget;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/** WinGet version precedence: SemVer ordering with a deterministic fallback for odd versions. */
class WingetVersionsTest {

  @Test
  void nullVersionsSortBeforeAnyValue() {
    assertEquals(0, WingetVersions.compare(null, null));
    assertTrue(WingetVersions.compare(null, "1.0.0") < 0);
    assertTrue(WingetVersions.compare("1.0.0", null) > 0);
  }

  @Test
  void comparesTrimmedCoreSegmentsNumerically() {
    assertEquals(0, WingetVersions.compare(" 1.2.3 ", "1.2.3"));
    assertTrue(WingetVersions.compare("1.10.0", "1.9.0") > 0);
    assertEquals(0, WingetVersions.compare("1.2", "1.2.0"));
    assertTrue(WingetVersions.compare("1.0.0.1", "1.0.0") > 0);
    assertTrue(WingetVersions.compare("2.0.0", "10.0.0") < 0);
    assertEquals(0, WingetVersions.compare("1.01", "1.1"));
    assertTrue(WingetVersions.compare("1.0.0-beta", "1.0.0") < 0);
  }

  @Test
  void ignoresBuildMetadataAndOrdersPrereleaseIdentifiers() {
    assertEquals(0, WingetVersions.compare("1.0.0+build.7", "1.0.0+other"));
    assertTrue(WingetVersions.compare("1.0.0-alpha", "1.0.0-alpha.1") < 0);
    assertTrue(WingetVersions.compare("1.0.0-alpha.1", "1.0.0-alpha") > 0);
    // Numeric prerelease identifiers rank below alphanumeric ones.
    assertTrue(WingetVersions.compare("1.0.0-1", "1.0.0-alpha") < 0);
    assertTrue(WingetVersions.compare("1.0.0-alpha", "1.0.0-1") > 0);
    assertEquals(0, WingetVersions.compare("1.0.0-ALPHA", "1.0.0-alpha"));
    assertTrue(WingetVersions.compare("1.0.0-rc.10", "1.0.0-rc.9") > 0);
    // An empty prerelease identifier sorts before a non-empty one.
    assertTrue(WingetVersions.compare("1.0.0-a..b", "1.0.0-a.b") < 0);
  }

  @Test
  void fallsBackToCaseInsensitiveTextForNonNumericSegments() {
    assertTrue(WingetVersions.compare("abc", "abd") < 0);
    assertEquals(0, WingetVersions.compare("ABC", "abc"));
    assertTrue(WingetVersions.compare("1.0", "abc") < 0);
  }

  @Test
  void channelKeyNormalizesNullAndCase() {
    assertEquals("", WingetVersions.channelKey(null));
    assertEquals("beta", WingetVersions.channelKey("  BETA "));
  }
}
