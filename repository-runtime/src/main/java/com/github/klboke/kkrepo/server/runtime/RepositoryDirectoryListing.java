package com.github.klboke.kkrepo.server.runtime;

import java.util.Optional;

/** Repository directory HTML rendered by the host browse service. */
@FunctionalInterface
public interface RepositoryDirectoryListing {
  Optional<String> render(String repository, String path);
}
