package com.github.klboke.kkrepo.server.conda;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.protocol.conda.CondaPathParser;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;

class CondaBrowsePathsTest {

  @Test
  void mapsLogicalBrowseHierarchyBackToPublicPackagePath() {
    String logical = "team/release/linux-64/demo/1.2.3/"
        + "demo-1.2.3-py312_0.conda";

    assertEquals(
        "team/release/linux-64/demo-1.2.3-py312_0.conda",
        CondaBrowsePaths.toStoragePath(logical));
    assertEquals(
        "team/release",
        CondaBrowsePaths.packagePath(logical).orElseThrow().channel());
  }

  @Test
  void keepsLegacyBuildDirectoryLinksResolvableDuringRollout() {
    String logical = "team/release/linux-64/demo/1.2.3/py312_0/"
        + "demo-1.2.3-py312_0.conda";

    assertEquals(
        "team/release/linux-64/demo-1.2.3-py312_0.conda",
        CondaBrowsePaths.toStoragePath(logical));
  }

  @Test
  void componentBrowsePathMatchesNexusNameVersionHierarchy() {
    assertEquals(
        "team/release/linux-64/demo/1.2.3/demo-1.2.3-py312_0.conda",
        new CondaComponentFactory().browsePath(
            "team/release", "linux-64", "demo", "1.2.3",
            "demo-1.2.3-py312_0.conda"));
  }

  @Test
  void projectsHyphenatedPackageNameDirectlyFromCanonicalStoragePath() {
    RepositoryRuntime proxy = new RepositoryRuntime(
        1, "conda-proxy", RepositoryFormat.CONDA, RepositoryType.PROXY, "conda-proxy",
        true, 1L, "ALLOW_ONCE", null, null, true, "https://repo.example/", 60, 60,
        true, null, List.of());
    String filename = "basesystem-amzn2-aarch64-10.0-5.tar.bz2";
    CondaComponentFactory.ProjectedPackage projected = new CondaComponentFactory()
        .projectPackagePath(
            proxy, new CondaPathParser().parse("noarch/" + filename), Instant.EPOCH)
        .orElseThrow();

    assertEquals("basesystem-amzn2-aarch64", projected.component().name());
    assertEquals("10.0", projected.component().version());
    assertEquals("noarch/basesystem-amzn2-aarch64/10.0/" + filename,
        projected.browsePath());
  }

  @Test
  void rejectsUnprojectableCoordinatesAndBoundsDerivedBuildNumbers() {
    CondaComponentFactory components = new CondaComponentFactory();
    CondaPathParser parser = new CondaPathParser();
    RepositoryRuntime proxy = new RepositoryRuntime(
        2, "conda-proxy", RepositoryFormat.CONDA, RepositoryType.PROXY, "conda-proxy",
        true, 1L, "ALLOW_ONCE", null, null, true, "https://repo.example/", 60, 60,
        true, null, List.of());

    assertTrue(components.projectPackagePath(
        proxy, parser.parse("noarch/repodata.json"), Instant.EPOCH).isEmpty());
    assertTrue(components.projectPackagePath(
        proxy, parser.parse("noarch/bad--name-1.0-0.conda"), Instant.EPOCH).isEmpty());
    assertTrue(components.projectPackagePath(
        proxy, parser.parse("noarch/demo-!-0.conda"), Instant.EPOCH).isEmpty());

    CondaComponentFactory.ProjectedPackage nonNumeric = components.projectPackagePath(
        proxy, parser.parse("noarch/demo-1.0-py_x.conda"), Instant.EPOCH).orElseThrow();
    assertEquals(0L, nonNumeric.component().attributes().get("buildNumber"));
    CondaComponentFactory.ProjectedPackage overflow = components.projectPackagePath(
        proxy,
        parser.parse("noarch/demo-1.0-py_999999999999999999999999999999.conda"),
        Instant.EPOCH).orElseThrow();
    assertEquals(0L, overflow.component().attributes().get("buildNumber"));

    RepositoryRuntime group = new RepositoryRuntime(
        3, "conda-group", RepositoryFormat.CONDA, RepositoryType.GROUP, "conda-group",
        true, 1L, "ALLOW_ONCE", null, null, true, null, 60, 60,
        true, null, List.of());
    assertThrows(IllegalArgumentException.class, () -> components.projectPackagePath(
        group, parser.parse("noarch/demo-1.0-0.conda"), Instant.EPOCH));
    assertFalse(components.projectPackagePath(
        proxy, parser.parse("noarch/demo-1.0-0.txt"), Instant.EPOCH).isPresent());
  }

  @Test
  void preservesDirectPathsAndRejectsNonPackages() {
    String direct = "label/Release Candidate/linux-64/demo-1.0-0.tar.bz2";

    assertEquals(direct, CondaBrowsePaths.toStoragePath(direct));
    assertTrue(CondaBrowsePaths.packagePath("main/linux-64/repodata.json").isEmpty());
  }
}
