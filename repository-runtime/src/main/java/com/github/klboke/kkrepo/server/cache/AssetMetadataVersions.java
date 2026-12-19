package com.github.klboke.kkrepo.server.cache;

import java.util.ArrayList;
import java.util.List;

/** Durable names shared by all replicas. The original row also fences bulk invalidations. */
final class AssetMetadataVersions {
  private static final String PREFIX = "asset-metadata:repo:";
  private static final int STRIPES = 16;

  private AssetMetadataVersions() {}

  static String repository(long repositoryId) {
    return PREFIX + repositoryId;
  }

  static String stripe(String repository, String path) {
    int hash = path.hashCode();
    return repository + "/" + Math.floorMod(hash ^ (hash >>> 16), STRIPES);
  }

  static List<String> counters(String repository) {
    var names = new ArrayList<String>(STRIPES + 1);
    names.add(repository);
    for (int i = 0; i < STRIPES; i++) names.add(repository + "/" + i);
    return names;
  }

  static String aggregateCacheKey(String counter) {
    if (!counter.startsWith(PREFIX)) return null;
    int slash = counter.indexOf('/');
    return (slash < 0 ? counter : counter.substring(0, slash)) + "/sum";
  }
}
