package com.github.klboke.kkrepo.server.catalog;

public class RepositoryNotFoundException extends RuntimeException {
  public RepositoryNotFoundException(String name) {
    super("Repository not found: " + name);
  }
}
