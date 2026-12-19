package com.github.klboke.kkrepo.server.runtime;

/** Applies the current request's routing rules after resolving the shared, unfiltered snapshot. */
@FunctionalInterface
public interface RepositoryRuntimeProjection {
  RepositoryRuntime project(RepositoryRuntime runtime);
}
