package com.github.klboke.kkrepo.server.runtime;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/** Apply the host routing rules to an already canonical repository path. */
@FunctionalInterface
public interface RepositoryPathPolicy {
  RepositoryRuntime prepareCanonical(RepositoryRuntime runtime, String path, HttpServletRequest request);

  /** Project an internal read during a write without replacing the outer request's routing context. */
  default RepositoryRuntime forInternalRead(RepositoryRuntime runtime, String canonicalPath) {
    throw new Blocked();
  }

  final class Blocked extends ResponseStatusException {
    public Blocked() { super(HttpStatus.FORBIDDEN, "Routing rules block the requested item from this repository"); }
  }
}
