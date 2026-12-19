package com.github.klboke.kkrepo.server.cache;

import java.util.List;
import java.util.Map;

public interface VersionWatermark {
  long bump(String name);

  long current(String name);

  /** An immutable snapshot of the bulk counter and path stripes from a single read. */
  default Map<String, Long> currentAssetVersions(long repositoryId) {
    return Map.copyOf(currentVersions(AssetMetadataVersions.counters(AssetMetadataVersions.repository(repositoryId))));
  }

  /** Protocol caches still fence the whole repository on any asset change. */
  default long currentAssetVersion(long repositoryId) {
    return currentAssetVersions(repositoryId).values().stream().mapToLong(Long::longValue).sum();
  }

  /** Reads the committed database value without consulting a node-local cache. */
  long currentDurable(String name);

  Map<String, Long> currentVersions(List<String> names);
}
