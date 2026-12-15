package com.github.klboke.kkrepo.server.security;

import com.github.klboke.kkrepo.persistence.jdbc.api.model.RepositoryRecord;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;

/** The protocol owns the response when authorization does not continue the filter chain. */
public interface OhpmAuthorization {
  boolean authorize(HttpServletRequest request, HttpServletResponse response,
      RepositoryRecord repository, String path) throws IOException;

  boolean authorizeManagementUpload(HttpServletRequest request, HttpServletResponse response)
      throws IOException;
}
