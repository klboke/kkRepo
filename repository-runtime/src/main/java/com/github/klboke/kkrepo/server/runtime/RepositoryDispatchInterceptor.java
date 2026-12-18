package com.github.klboke.kkrepo.server.runtime;

import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.util.Optional;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;

/**
 * Cross-cutting hook applied by {@link RepositoryProtocolDispatcher} before the protocol route.
 *
 * <p>A runtime module can implement this to handle a request outside the format handler (staging
 * selectors, for example) or to redirect writes sent to a group to the repository that actually
 * receives them. Interceptors are optional beans, so a runtime without any keeps the plain
 * dispatch.
 */
public interface RepositoryDispatchInterceptor {
  /** Returns the runtime that must serve the request, unchanged by default. */
  default RepositoryRuntime prepareRuntime(
      RepositoryRuntime runtime, HttpMethod method, String path, HttpServletRequest request) {
    return runtime;
  }

  /** Handles the request when this interceptor owns it; empty falls through to the route. */
  default Optional<ResponseEntity<?>> intercept(
      RepositoryRuntime runtime, HttpMethod method, String path, HttpServletRequest request)
      throws IOException {
    return Optional.empty();
  }
}
