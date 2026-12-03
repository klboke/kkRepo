package com.github.klboke.kkrepo.server.cache;

import java.util.List;
import java.util.Map;

public interface VersionWatermark {
  long bump(String name);

  long current(String name);

  /** Sum of the legacy repository counter and the bounded path stripes. */
  default long currentAssetVersion(long repositoryId) {
    return AssetMetadataVersions.counters(AssetMetadataVersions.repository(repositoryId))
        .stream().mapToLong(this::current).sum();
  }

  /** Reads the committed database value without consulting a node-local cache. */
  long currentDurable(String name);

  Map<String, Long> currentVersions(List<String> names);
}
