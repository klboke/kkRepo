package com.github.klboke.kkrepo.protocol.yum;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

class YumPathsTest {
  @Test
  void classifiesRpmExtensionsWithoutMatchingChecksums() {
    for (String path : List.of("a.rpm", "Packages/demo.src.rpm", "demo.RPM", "demo.srpm", "demo.drpm")) {
      assertTrue(YumPaths.isRpm(path), path);
    }
    for (String path : List.of("a", "rpm", "demo.rpm.asc", "demo.rpm.sha256", "maven-metadata.xml")) {
      assertFalse(YumPaths.isRpm(path), path);
    }
  }

  @Test
  void onlyAcceptsCompsInRepodataDirectories() {
    assertTrue(YumPaths.isComps("repodata/comps.xml"));
    assertTrue(YumPaths.isComps("release/repodata/comps.xml.gz"));
    for (String path : List.of("comps.xml", "other/comps.xml", "notrepodata/comps.xml",
        "repodata/repomd.xml", "repodata/comps.xml.asc", "repodata/notcomps.xml")) {
      assertFalse(YumPaths.isComps(path), path);
    }
  }
}
