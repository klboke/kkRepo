package com.github.klboke.kkrepo.server.runtime;

/** Whether routing rules affect this group's member selection for the current request. */
@FunctionalInterface
public interface RepositoryGroupPolicy {
  boolean isGroupFiltered(long repositoryId);
}
