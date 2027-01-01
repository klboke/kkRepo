package com.github.klboke.kkrepo.server.security;

import com.github.klboke.kkrepo.persistence.jdbc.api.model.RepositoryRecord;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;

/** The protocol owns the response when authorization does not continue the filter chain. */
public interface GitLfsAuthorization {
  boolean authorize(HttpServletRequest request, HttpServletResponse response,
      RepositoryRecord repository, String path) throws IOException;

  /**
   * Request to pass down the filter chain after {@link #authorize} succeeded, for example one whose
   * consumed body is replayed. The default keeps the original request.
   */
  default HttpServletRequest authorizedRequest(HttpServletRequest request) {
    return request;
  }
}
