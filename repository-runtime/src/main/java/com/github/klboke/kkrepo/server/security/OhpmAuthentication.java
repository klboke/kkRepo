package com.github.klboke.kkrepo.server.security;

import jakarta.servlet.http.HttpServletRequest;
import java.util.Optional;

/** OHPM also supports its own signed-login credentials. */
public interface OhpmAuthentication extends RepositoryAuthentication {
  Optional<AuthenticatedSubject> authenticateOhpmFresh(HttpServletRequest request);
}
