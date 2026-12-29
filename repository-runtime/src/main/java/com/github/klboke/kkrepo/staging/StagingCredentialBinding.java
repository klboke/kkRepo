package com.github.klboke.kkrepo.staging;

import com.github.klboke.kkrepo.server.security.AuthenticatedSubject;
import jakarta.servlet.http.HttpServletRequest;

/**
 * Binds the staging session carried by an authenticated credential to the request.
 *
 * <p>Implemented by the security runtime, injected by protocol authentication filters, so a
 * protocol module never depends on the security management module.
 */
public interface StagingCredentialBinding {
  /** Request attribute holding the staging session bound to the authenticated credential. */
  String SESSION_ATTRIBUTE = StagingCredentialBinding.class.getName() + ".session";

  void bind(HttpServletRequest request, AuthenticatedSubject subject);
}
