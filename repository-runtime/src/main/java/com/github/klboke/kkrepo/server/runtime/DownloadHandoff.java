package com.github.klboke.kkrepo.server.runtime;

import jakarta.servlet.http.HttpServletRequest;
import java.io.InputStream;
import org.springframework.http.HttpHeaders;

/** The host may take ownership of an eligible response instead of streaming its body here. */
@FunctionalInterface
public interface DownloadHandoff {
  boolean tryHandoff(HttpServletRequest request, int status, HttpHeaders headers, InputStream body);
}
