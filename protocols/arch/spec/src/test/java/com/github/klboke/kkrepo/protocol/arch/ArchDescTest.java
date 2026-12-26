package com.github.klboke.kkrepo.protocol.arch;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

class ArchDescTest {
  @Test
  void rendersAndParsesCanonicalDesc() {
    ArchDesc desc = new ArchDesc(
        "demo-1.0.0-1-x86_64.pkg.tar.zst", "demo", "demo", "1.0.0-1", "Demo package",
        1234L, 5678L, "0123456789abcdef0123456789abcdef", "a".repeat(64), null,
        "https://example.test/demo", List.of("MIT"), "x86_64", 1700000000L, "Demo Packager",
        List.of("glibc"), List.of(), List.of("cmake"), List.of(), List.of(), List.of(),
        List.of(), List.of("tools"));
    String rendered = desc.render();
    assertTrue(rendered.contains("%FILENAME%\ndemo-1.0.0-1-x86_64.pkg.tar.zst\n"));
    assertTrue(rendered.contains("%DEPENDS%\nglibc\n"));
    assertEquals(desc, ArchDesc.parse(rendered));
  }

  @Test
  void keepsAnUpstreamRecordWhoseSizesAreNotNumbers() {
    ArchDesc desc = ArchDesc.parse(
        "%NAME%\ndemo\n\n%VERSION%\n1:2.0-1\n\n%CSIZE%\nunknown\n\n%ISIZE%\n 42 \n\n");

    assertNull(desc.compressedSize());
    assertEquals(42L, desc.installedSize());
    // repo-add names the record directory <pkgname>-<epoch:pkgver-pkgrel>.
    assertEquals("demo-1:2.0-1", desc.directory());
    assertFalse(desc.render().contains("%CSIZE%"));
  }

  @Test
  void ordersVersionsLikeVercmp() {
    // The first two sequences are the ones documented in vercmp(8).
    assertAscending("1.0a", "1.0b", "1.0beta", "1.0p", "1.0pre", "1.0rc", "1.0", "1.0.a", "1.0.1");
    assertAscending("1", "1.0", "1.1", "1.1.1", "1.2", "2.0", "3.0.0");
    assertAscending("1:3.6-1", "2:1.0-1", "10:0.1-1");
    // A rebuild bumps pkgrel to a decimal that stays below the next release.
    assertAscending("1.0-1", "1.0-1.1", "1.0-1.2", "1.0-2", "1.0-10");
    assertEquals(0, ArchVersions.compare("1.01-1", "1.1-1"));
  }

  @Test
  void ordersComponentVersionsThatCarryTheirArchitecture() {
    // Cleanup keeps the newest versions in this order: a release must outrank its candidate.
    assertAscending("1.0rc-1@x86_64", "1.0-1@x86_64", "1.0-1.1@x86_64", "1.0-2@x86_64",
        "1.0.1-1@x86_64", "1:0.9-1@x86_64");
  }

  private static void assertAscending(String... versions) {
    for (int older = 0; older < versions.length; older++) {
      for (int newer = older + 1; newer < versions.length; newer++) {
        String pair = versions[older] + " < " + versions[newer];
        assertTrue(ArchVersions.compare(versions[older], versions[newer]) < 0, pair);
        assertTrue(ArchVersions.compare(versions[newer], versions[older]) > 0, pair);
      }
    }
  }

  @Test
  void ordersEpochAndPkgrel() {
    assertTrue(ArchVersions.compare("1:1.0-1", "2.0-1") > 0);
    assertTrue(ArchVersions.compare("1.0-2", "1.0-10") < 0);
    assertTrue(ArchVersions.compare("2.0", "1.9.9") > 0);
  }

  @Test
  void finalReleaseRanksAheadOfAlphabeticPrereleaseSuffix() {
    // pacman vercmp: an exhausted segment followed by an alphabetic suffix in the other version
    // makes that other version the pre-release (older), so clients discover the final release.
    assertTrue(ArchVersions.compare("1.0-1", "1.0rc-1") > 0);
    assertTrue(ArchVersions.compare("1.0rc-1", "1.0-1") < 0);
    assertTrue(ArchVersions.compare("1.0", "1.0a") > 0);
    // A numeric continuation is still newer, not a pre-release.
    assertTrue(ArchVersions.compare("1.0-1", "1.0.1-1") < 0);
  }

  @Test
  void comparatorIsAntisymmetricForEmptyTokens() {
    String[] values = {"1.0", "1", "1..2", "1-2", "1+2", "1_2", ".1", "1."};
    for (String left : values) {
      for (String right : values) {
        int forward = Integer.signum(ArchVersions.compare(left, right));
        int reverse = Integer.signum(ArchVersions.compare(right, left));
        assertEquals(-forward, reverse, left + " vs " + right);
      }
    }
  }
}
