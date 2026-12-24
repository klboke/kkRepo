package com.github.klboke.kkrepo.server.runtime;

/** Current repository content generation, including the request's routing scope. */
@FunctionalInterface
public interface RepositoryContentToken {
  String currentContentToken(long repositoryId);
}
