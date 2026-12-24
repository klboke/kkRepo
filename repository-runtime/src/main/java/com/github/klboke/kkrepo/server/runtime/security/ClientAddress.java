package com.github.klboke.kkrepo.server.runtime.security;

import jakarta.servlet.http.HttpServletRequest;

/** Request-scoped provenance; never replaces the transport peer used for proxy trust. */
public record ClientAddress(String address, boolean verified) {
  public static final String ATTRIBUTE = "com.github.klboke.kkrepo.server.security.ClientAddress.resolved";

  /** Access checks must never substitute a trusted proxy's address for an unknown client. */
  public static String forAccess(HttpServletRequest request) {
    Object resolved = request.getAttribute(ATTRIBUTE);
    return resolved instanceof ClientAddress client && client.verified() ? client.address() : null;
  }

  public static String from(HttpServletRequest request) {
    Object resolved = request.getAttribute(ATTRIBUTE);
    if (resolved instanceof ClientAddress client) return client.address();
    return resolved instanceof String address ? address : request.getRemoteAddr();
  }
}
