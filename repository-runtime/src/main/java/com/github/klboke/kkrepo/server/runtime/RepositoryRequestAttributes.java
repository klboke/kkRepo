package com.github.klboke.kkrepo.server.runtime;

/** Servlet attributes shared by the host filters and runtime. Keep the existing wire names. */
public final class RepositoryRequestAttributes {
  public static final String ENTRY_REPOSITORY_ID =
      "com.github.klboke.kkrepo.server.security.RepositorySecurityFilter.ENTRY_REPOSITORY_ID";
  public static final String REPOSITORY_RECORD =
      "com.github.klboke.kkrepo.server.security.RepositorySecurityFilter.REPOSITORY_RECORD";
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

  /**
   * Session key segment of a session-URL request ({@code /staging/<session>/repository/...}).
   * A repository request without this attribute is a live request; the legacy
   * {@code X-KkRepo-Staging} header is refused, so a dropped header can never turn a staged
   * upload into a live publication.
   */
  public static final String STAGING_SESSION_KEY =
      "com.github.klboke.kkrepo.server.security.RepositorySecurityFilter.STAGING_SESSION_KEY";
  /** Resolved staging session record of a session-URL request, resolved once per request. */
  public static final String STAGING_SESSION_RECORD =
      "com.github.klboke.kkrepo.server.security.RepositorySecurityFilter.STAGING_SESSION_RECORD";

  /** {@code ContentView} of a session-URL request. */
  public static final String CONTENT_VIEW =
      "com.github.klboke.kkrepo.staging.ContentView";

  private RepositoryRequestAttributes() {}
}
