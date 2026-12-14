package com.github.klboke.kkrepo.server.runtime;

/** Servlet attributes shared by the host filters and runtime. Keep the existing wire names. */
public final class RepositoryRequestAttributes {
  public static final String NORMALIZED_REPOSITORY_PATH =
      "com.github.klboke.kkrepo.server.security.RepositorySecurityFilter.NORMALIZED_REPOSITORY_PATH";
  public static final String INTERNAL_SCANNER_REQUEST =
      "com.github.klboke.kkrepo.server.securityscan.ArtifactDownloadPolicy.INTERNAL_SCANNER_REQUEST";

  private RepositoryRequestAttributes() {}
}
