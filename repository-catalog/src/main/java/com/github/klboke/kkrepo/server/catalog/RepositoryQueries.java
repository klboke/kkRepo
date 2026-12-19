package com.github.klboke.kkrepo.server.catalog;

import java.util.List;

/** Read the same repository views as the management API, without exposing mutation operations. */
public interface RepositoryQueries {
  List<RepositoryView> list();

  RepositoryView get(String name);
}
