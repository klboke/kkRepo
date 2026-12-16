package com.github.klboke.kkrepo.server.security;

import com.github.klboke.kkrepo.auth.AccessDecision;
import com.github.klboke.kkrepo.auth.PermissionSubject;

/** Evaluate a management permission against the current durable grants. */
@FunctionalInterface
public interface FreshPermissionCheck {
  AccessDecision decideFresh(PermissionSubject subject, String requestedPermission);
}
