package com.github.klboke.kkrepo.server.security;

import java.util.Optional;

/** Revalidates a persisted bearer identity against the current account and issuing key. */
@FunctionalInterface
public interface StoredSubjectAuthenticator {
  Optional<AuthenticatedSubject> authenticateStoredSubject(
      String source, String userId, String realmId, Long apiKeyId, String apiKeyGeneration);
}
