package com.github.klboke.kkrepo.server.runtime;

import jakarta.servlet.http.HttpServletRequest;

/** Apply the host routing rules to an already canonical repository path. */
@FunctionalInterface
public interface RepositoryPathPolicy {
  RepositoryRuntime prepareCanonical(RepositoryRuntime runtime, String path, HttpServletRequest request);
}
