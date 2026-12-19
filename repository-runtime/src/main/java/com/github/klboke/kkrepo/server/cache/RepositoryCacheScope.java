package com.github.klboke.kkrepo.server.cache;

/** Applies request-specific routing constraints to a shared repository cache generation. */
@FunctionalInterface
public interface RepositoryCacheScope {
  String cacheToken(long repositoryId, String token);
}
