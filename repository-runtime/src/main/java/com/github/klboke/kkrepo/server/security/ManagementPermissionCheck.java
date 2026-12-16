package com.github.klboke.kkrepo.server.security;

import com.github.klboke.kkrepo.auth.AccessDecision;
import com.github.klboke.kkrepo.auth.PermissionSubject;

/** Evaluate an administration permission using the host's normal authorization policy. */
@FunctionalInterface
public interface ManagementPermissionCheck {
  AccessDecision decide(PermissionSubject subject, String requestedPermission);
}
