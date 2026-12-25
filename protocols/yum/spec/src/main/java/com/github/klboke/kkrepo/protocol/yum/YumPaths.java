package com.github.klboke.kkrepo.protocol.yum;

/** Classifies normalized hosted upload paths before the request body is staged. */
public final class YumPaths {
  private YumPaths() {}

  public static boolean isRpm(String path) {
    // Nexus accepts RPM suffixes such as .src.rpm, .srpm and .drpm, ignoring case.
    return path.endsWith(".rpm")
        || (path.regionMatches(true, path.length() - 3, "rpm", 0, 3) && path.indexOf('.') >= 0);
  }

  public static boolean isComps(String path) {
    return (path.endsWith("/comps.xml") || path.endsWith("/comps.xml.gz"))
        && YumMetadataDepth.metadataRoot(path) != null;
  }
}
