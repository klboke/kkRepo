package com.github.klboke.kkrepo.server.security;

import jakarta.servlet.http.HttpServletRequest;
import java.util.Optional;

/** Host authentication for protocols that accept sessions or restore persisted bearer identities. */
public interface RepositorySessionAuthentication extends RepositoryAuthentication, StoredSubjectAuthenticator {
  Optional<AuthenticatedSubject> authenticate(HttpServletRequest request);

  Optional<AuthenticatedSubject> authenticateAnonymous(HttpServletRequest request);
}
