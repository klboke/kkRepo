package com.github.klboke.kkrepo.server.config;

import jakarta.servlet.ServletContext;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

/**
 * Publishes application routes with the servlet mount exactly once. Callers supply paths
 * relative to the application root, never external URLs or already published links.
 * No origin or mount is shared between requests. Protocol code owns segment encoding.
 */
public final class ApplicationUrls {
  /** Resolves the public origin (scheme and authority) using the deployment's proxy policy. */
  @FunctionalInterface
  public interface Origin {
    String serverBaseUrl(HttpServletRequest request);
  }

  private ApplicationUrls() {
  }

  public static String path(HttpServletRequest request, String route) {
    return mounted(request == null ? null : request.getContextPath(), route);
  }

  private static String mounted(String mount, String route) {
    return mount == null || mount.isEmpty() ? route : mount + route;
  }

  public static String absolute(HttpServletRequest request, Origin origin, String route) {
    return origin.serverBaseUrl(request) + path(request, route);
  }

  /** Repository base without a trailing slash. The configured route is independent of the mount. */
  public static String repositoryPath(HttpServletRequest request, String name) {
    return path(request, RepositoryUrlPrefix.path(request) + name);
  }

  /** For DTOs and listings projected in MVC. */
  public static String repositoryPath(String name) {
    return repositoryPath(name, null);
  }

  /** Catalog projections also run outside MVC. Use the owning application's configuration then. */
  public static String repositoryPath(String name, ServletContext application) {
    if (RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attrs) {
      return repositoryPath(attrs.getRequest(), name);
    }
    return mounted(application == null ? null : application.getContextPath(),
        RepositoryUrlPrefix.pathIn(application) + name);
  }

  public static String repositoryUrl(HttpServletRequest request, Origin origin, String name) {
    return origin.serverBaseUrl(request) + repositoryPath(request, name);
  }
}
