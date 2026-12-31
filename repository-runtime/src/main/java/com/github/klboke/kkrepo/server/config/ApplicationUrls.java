package com.github.klboke.kkrepo.server.config;

import com.github.klboke.kkrepo.server.security.ForwardedHeaderPolicy;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

/**
 * Publishes application routes with the servlet mount exactly once. Callers supply paths
 * relative to the application root, never external URLs or already published links.
 * No origin or mount is shared between requests. Protocol code owns segment encoding.
 */
public final class ApplicationUrls {
  private ApplicationUrls() {
  }

  public static String path(HttpServletRequest request, String route) {
    String mount = request == null ? null : request.getContextPath();
    return mount == null || mount.isEmpty() ? route : mount + route;
  }

  public static String absolute(HttpServletRequest request, ForwardedHeaderPolicy headers, String route) {
    return headers.serverBaseUrl(request) + path(request, route);
  }

  /** Repository base without a trailing slash. The configured route is independent of the mount. */
  public static String repositoryPath(HttpServletRequest request, String name) {
    return path(request, RepositoryUrlPrefix.path(request) + name);
  }

  /** For DTOs and listings projected in MVC. Outside a request use the default repository route. */
  public static String repositoryPath(String name) {
    return repositoryPath(RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attrs
        ? attrs.getRequest() : null, name);
  }

  public static String repositoryUrl(HttpServletRequest request, ForwardedHeaderPolicy headers, String name) {
    return headers.serverBaseUrl(request) + repositoryPath(request, name);
  }
}
