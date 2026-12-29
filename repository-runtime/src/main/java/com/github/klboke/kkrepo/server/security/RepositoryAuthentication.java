package com.github.klboke.kkrepo.server.security;

import jakarta.servlet.http.HttpServletRequest;
import java.util.Optional;

/** Fresh host authentication for protocol-specific access checks. */
public interface RepositoryAuthentication {
  boolean hasPresentedCredentials(HttpServletRequest request);

  Optional<AuthenticatedSubject> authenticateFresh(HttpServletRequest request);

  Optional<AuthenticatedSubject> authenticateAnonymousFresh(HttpServletRequest request);
}
