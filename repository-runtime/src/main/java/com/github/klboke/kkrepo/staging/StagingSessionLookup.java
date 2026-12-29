package com.github.klboke.kkrepo.staging;

import com.github.klboke.kkrepo.server.security.AuthenticatedSubject;
import java.util.Optional;

/**
 * Reads the staging session frozen into an authenticated subject.
 *
 * <p>Implemented by the security runtime so protocol modules can persist or restore the staging
 * restriction of a bearer without depending on security management.
 */
public interface StagingSessionLookup {
  /** Returns the staging session of the subject, or empty when it is an ordinary credential. */
  Optional<String> stagingSessionOf(AuthenticatedSubject subject);
}
