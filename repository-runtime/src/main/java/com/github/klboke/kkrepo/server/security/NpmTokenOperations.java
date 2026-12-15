package com.github.klboke.kkrepo.server.security;

import com.github.klboke.kkrepo.server.runtime.RepositoryResponse;
import jakarta.servlet.http.HttpServletRequest;
import java.io.InputStream;

/** Host-backed login and logout operations used by the npm handler. */
public interface NpmTokenOperations {
  RepositoryResponse login(InputStream body);

  RepositoryResponse logout(HttpServletRequest request);
}
