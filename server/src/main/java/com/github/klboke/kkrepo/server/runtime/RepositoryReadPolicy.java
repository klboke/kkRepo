package com.github.klboke.kkrepo.server.runtime;

/** Server checks applied to the resolved source, including when the entry point was a group. */
public interface RepositoryReadPolicy {
  /** Enforce the decision for this exact blob and record usage before opening it. */
  void beforeReadFromRepository(long assetId, long servedBlobId, long sourceRepositoryId);

  /** Can this request receive bytes before a cold proxy download is fully stored? */
  boolean allowsProgressiveRead(long sourceRepositoryId);
}
