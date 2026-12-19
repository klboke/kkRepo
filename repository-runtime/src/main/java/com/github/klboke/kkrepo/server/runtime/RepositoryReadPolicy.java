package com.github.klboke.kkrepo.server.runtime;

import com.github.klboke.kkrepo.core.RepositoryFormat;

/** Server checks applied to the resolved source, including when the entry point was a group. */
public interface RepositoryReadPolicy {
  /** Enforce the decision for this exact blob and record usage before opening it. */
  void beforeReadFromRepository(long assetId, long servedBlobId, long sourceRepositoryId);

  /** Enforce a cached group read against the member that supplied the actual bytes. */
  void beforeGroupCacheRead(GroupCacheRead read);

  /** Preserve both the entry group and the concrete source, including the served blob generation. */
  record GroupCacheRead(
      long sourceAssetId,
      long sourceBlobId,
      long sourceRepositoryId,
      RepositoryFormat format,
      String path,
      String kind,
      String contentType,
      long contentLength,
      long entryRepositoryId) {}

  /** Can this request receive bytes before a cold proxy download is fully stored? */
  boolean allowsProgressiveRead(long sourceRepositoryId);
}
