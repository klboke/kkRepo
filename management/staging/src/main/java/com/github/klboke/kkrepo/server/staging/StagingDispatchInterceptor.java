package com.github.klboke.kkrepo.server.staging;

import com.github.klboke.kkrepo.server.runtime.RepositoryDispatchInterceptor;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.util.Optional;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;

/**
 * Applies the staging selector to every repository request before the protocol route.
 *
 * <p>Reads without a staged item fall back to live content, staged writes are routed to the
 * staging service, and a contradictory selector is rejected before any live effect. When no
 * staging session is selected the request continues to the format handler unchanged.
 */
@Component
public class StagingDispatchInterceptor implements RepositoryDispatchInterceptor {
  private final StagingHttpSupport http;

  public StagingDispatchInterceptor(StagingHttpSupport http) {
    this.http = http;
  }

  @Override
  public Optional<ResponseEntity<?>> intercept(
      RepositoryRuntime runtime, HttpMethod method, String path, HttpServletRequest request)
      throws IOException {
    return http.dispatch(runtime, path, request);
  }
}
