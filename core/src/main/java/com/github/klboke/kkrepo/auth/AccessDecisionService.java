package com.github.klboke.kkrepo.auth;

import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Map;

public interface AccessDecisionService {
  AccessDecision decide(PermissionSubject subject, RepositoryPermission permission);

  /**
   * Preflight a protocol scope before the client supplies a concrete resource path. A positive
   * result may be conditional on a content selector. Always call decide for the actual request.
   */
  default boolean mayRequestScope(PermissionSubject subject, RepositoryPermission permission) {
    return decide(subject, permission).allowed();
  }

  /** Evaluate a bounded set of paths against current durable grants, bypassing authorization caches. */
  default Map<RepositoryPermission, AccessDecision> decideAllFresh(
      PermissionSubject subject, Collection<RepositoryPermission> permissions) {
    Map<RepositoryPermission, AccessDecision> result = new LinkedHashMap<>();
    for (var permission : permissions) result.put(permission, decide(subject, permission));
    return Map.copyOf(result);
  }
}
