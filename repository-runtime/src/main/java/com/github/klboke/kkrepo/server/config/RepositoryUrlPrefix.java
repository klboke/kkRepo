package com.github.klboke.kkrepo.server.config;

import jakarta.servlet.ServletContext;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Set;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.web.servlet.ServletContextInitializer;
import org.springframework.stereotype.Component;

/** Immutable deployment configuration shared by routing, security and public URL generation. */
@Component
public final class RepositoryUrlPrefix implements ServletContextInitializer {
  private static final String ATTRIBUTE = RepositoryUrlPrefix.class.getName();
  private static final String DEFAULT = "/repository";
  private static final Set<String> RESERVED = Set.of(
      "internal", "service", "admin", "browse", "v2", "actuator", "error", ".well-known");
  private final String prefix;

  public RepositoryUrlPrefix(
      @Value("${kkrepo.compatibility.repository-url-prefix:/repository}") String prefix) {
    if (prefix == null || !prefix.matches("/[A-Za-z0-9_-]+(?:/[A-Za-z0-9_-]+)*")
        || RESERVED.contains(prefix.substring(1).split("/", 2)[0])) {
      throw new IllegalArgumentException("kkrepo.compatibility.repository-url-prefix must be an "
          + "absolute path without a trailing slash, outside reserved management/protocol routes");
    }
    this.prefix = prefix;
  }

  @Override
  public void onStartup(ServletContext context) {
    context.setAttribute(ATTRIBUTE, prefix);
  }

  /** Includes the separator preceding the repository name; safe before MVC request context setup. */
  public static String path(HttpServletRequest request) {
    return pathIn(request == null ? null : request.getServletContext());
  }

  static String pathIn(ServletContext context) {
    Object configured = context == null ? null : context.getAttribute(ATTRIBUTE);
    return (configured instanceof String value ? value : DEFAULT) + "/";
  }
}
