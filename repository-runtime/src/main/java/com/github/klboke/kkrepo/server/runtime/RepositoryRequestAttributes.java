package com.github.klboke.kkrepo.server.runtime;

/** Servlet attributes shared by the host filters and runtime. Keep the existing wire names. */
public final class RepositoryRequestAttributes {
  public static final String ENTRY_REPOSITORY_ID =
      "com.github.klboke.kkrepo.server.security.RepositorySecurityFilter.ENTRY_REPOSITORY_ID";
  public static final String REPOSITORY_RECORD =
      "com.github.klboke.kkrepo.server.security.RepositorySecurityFilter.REPOSITORY_RECORD";
  /** Former repository name used by this request. Absent when the request used the current name. */
  public static final String REPOSITORY_ALIAS =
      "com.github.klboke.kkrepo.server.security.RepositorySecurityFilter.REPOSITORY_ALIAS";
  public static final String OPERATION_DETAILS =
      "com.github.klboke.kkrepo.server.security.ManagementAuditFilter.OPERATION_DETAILS";
  public static final String NORMALIZED_REPOSITORY_PATH =
      "com.github.klboke.kkrepo.server.security.RepositorySecurityFilter.NORMALIZED_REPOSITORY_PATH";
  public static final String TERRAFORM_URL_TOKEN_SEGMENT =
      "com.github.klboke.kkrepo.server.security.RepositorySecurityFilter.TERRAFORM_URL_TOKEN_SEGMENT";
  public static final String INTERNAL_SCANNER_REQUEST =
      "com.github.klboke.kkrepo.server.securityscan.ArtifactDownloadPolicy.INTERNAL_SCANNER_REQUEST";
  /** Set when a client sends this request in normal use and the repository always refuses it. */
  public static final String EXPECTED_REFUSAL =
      "com.github.klboke.kkrepo.server.runtime.RepositoryRequestAttributes.EXPECTED_REFUSAL";

  private RepositoryRequestAttributes() {}
}
