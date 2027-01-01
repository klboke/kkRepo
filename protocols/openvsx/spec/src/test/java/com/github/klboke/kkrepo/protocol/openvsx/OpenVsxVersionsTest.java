package com.github.klboke.kkrepo.protocol.openvsx;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

class OpenVsxVersionsTest {
  @Test
  void ordersNumericSegmentsAndPrereleases() {
    assertTrue(OpenVsxVersions.compare("1.10.0", "1.9.9") > 0);
    assertTrue(OpenVsxVersions.compare("2.0.0", "10.0.0") < 0);
    assertTrue(OpenVsxVersions.compare("1.0.0-beta.2", "1.0.0-beta.10") < 0);
    assertTrue(OpenVsxVersions.compare("1.0.0-beta", "1.0.0") < 0);
    assertEquals(0, OpenVsxVersions.compare("1.0.0+build.1", "1.0.0+build.2"));
  }

  @Test
  void selectsLatestStableFirst() {
    assertEquals("1.2.0", OpenVsxVersions.latest(List.of("1.0.0", "1.2.0", "2.0.0-rc.1")));
    assertTrue(OpenVsxVersions.isPrerelease("2.0.0-rc.1"));
    assertFalse(OpenVsxVersions.isPrerelease("2.0.0"));
  }

  @Test
  void rejectsEmptySegmentsAndComparesThemSafely() {
    assertFalse(OpenVsxCoordinates.validVersion("1..2"));
    assertFalse(OpenVsxCoordinates.validVersion("1.0.0-"));
    assertFalse(OpenVsxCoordinates.validVersion("-1.0.0"));
    assertFalse(OpenVsxCoordinates.validVersion("1.0.0-a..b"));
    assertEquals(0, OpenVsxVersions.compare("1..2", "1..2"));
    assertTrue(OpenVsxVersions.compare("1..2", "1.0.0") < 0);
  }

  @Test
  void prereleasesFollowSemVerPrecedence() {
    List<String> ascending = List.of("1.0.0-1", "1.0.0-alpha", "1.0.0-alpha.1", "1.0.0-beta", "1.0.0");
    for (int i = 1; i < ascending.size(); i++) {
      assertTrue(OpenVsxVersions.compare(ascending.get(i - 1), ascending.get(i)) < 0, ascending.get(i));
      assertTrue(OpenVsxVersions.compare(ascending.get(i), ascending.get(i - 1)) > 0, ascending.get(i));
    }
    // Without a release, the newest pre-release is the latest version.
    assertEquals("2.0.0-rc.1", OpenVsxVersions.latest(List.of("1.0.0-rc.1", "2.0.0-rc.1", "bad version")));
    assertEquals(null, OpenVsxVersions.latest(List.of()));
  }

  @Test
  void onlyKnownTargetPlatformsAreValid() {
    for (String platform : List.of("linux-x64", "web", "universal", "")) {
      assertTrue(OpenVsxCoordinates.validTargetPlatform(platform), platform);
    }
    assertFalse(OpenVsxCoordinates.validTargetPlatform("linux-riscv64"));
    assertTrue(OpenVsxCoordinates.validTargetPlatform(null));
  }
}
