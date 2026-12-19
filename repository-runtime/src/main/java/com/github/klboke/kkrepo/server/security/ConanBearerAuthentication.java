package com.github.klboke.kkrepo.server.security;

import jakarta.servlet.http.HttpServletRequest;
import java.util.Optional;

/** The repository filter delegates Conan bearer recognition and validation to its runtime. */
public interface ConanBearerAuthentication {
  boolean hasConanBearer(HttpServletRequest request);

  Optional<AuthenticatedSubject> authenticate(HttpServletRequest request, long repositoryId);
}
