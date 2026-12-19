package com.github.klboke.kkrepo.server.runtime;

import jakarta.servlet.http.HttpServletRequest;

/** Apply the host's format-aware routing rules before selecting a handler. */
@FunctionalInterface
public interface RepositoryDispatchPolicy {
  RepositoryRuntime prepareForDispatch(RepositoryRuntime runtime, String path, HttpServletRequest request);
}
