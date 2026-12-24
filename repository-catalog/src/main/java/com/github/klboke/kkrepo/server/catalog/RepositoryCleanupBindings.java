package com.github.klboke.kkrepo.server.catalog;

import com.github.klboke.kkrepo.core.RepositoryFormat;
import java.util.List;

/** Apply named existing policies through the cleanup owner's revision and schedule checks. */
public interface RepositoryCleanupBindings {
  void replacePolicies(long repositoryId, RepositoryFormat format, List<String> policyNames);
}
