package com.github.klboke.kkrepo.server.repositories;

import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import java.util.Map;

/**
 * Optional staging-session scoping for the Nexus-compatible repository listing endpoints.
 *
 * <p>Defined in the repository-management module so the Nexus REST controller can delegate when
 * {@code stagingSession} is present without depending on the staging implementation module.
 */
public interface NexusStagingRepositoryView {
  /** Lists the repositories participating in the staging session as Nexus-shaped rows. */
  List<Map<String, Object>> repositories(String stagingSession, HttpServletRequest request);

  /** Returns the named repository from the staging session or throws a 404 response. */
  Map<String, Object> repository(String stagingSession, String name, HttpServletRequest request);
}
