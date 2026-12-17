package com.github.klboke.kkrepo.server.runtime;

import java.io.InputStream;

/** Package content operations shared by repositories that publish uploads with a Location header. */
public interface PackageRepository {
  RepositoryResponse get(RepositoryRuntime runtime, String rawPath, boolean headOnly);

  RepositoryResponse put(
      RepositoryRuntime runtime, String rawPath, InputStream body, String contentType, String actor, String ip);

  RepositoryResponse delete(RepositoryRuntime runtime, String rawPath, String reason, boolean enforcePolicy);
}
