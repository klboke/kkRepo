package com.github.klboke.kkrepo.server.runtime;

import java.util.List;

/** Checks required for layers shared by multiple manifests or fetched before their manifest. */
public interface OciReadPolicy extends RepositoryReadPolicy {
  boolean shouldInspectDownload(Long sourceRepositoryId);

  void checkPendingOciImage(long sourceRepositoryId, String imageName);

  void checkManifestReferences(List<Long> assetIds, boolean referencesTruncated, long sourceRepositoryId);
}
