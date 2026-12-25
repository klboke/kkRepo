package com.github.klboke.kkrepo.server.runtime;

import com.github.klboke.kkrepo.persistence.jdbc.api.model.RepositoryRecord;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

/**
 * The repository name to print in URLs sent back to the client.
 *
 * <p>Clients scope credentials and lock files to the registry URL they were configured with. A
 * request made through a former name must therefore receive links under that same name.
 * Authorization, storage and caches always use the current name.
 */
public final class RepositoryPublicName {
  private RepositoryPublicName() {}

  /** @param name current name of any repository, only replaced for the one this request entered */
  public static String of(HttpServletRequest request, String name) {
    if (request != null
        && request.getAttribute(RepositoryRequestAttributes.REPOSITORY_ALIAS) instanceof String alias
        && request.getAttribute(RepositoryRequestAttributes.REPOSITORY_RECORD) instanceof RepositoryRecord entry
        && entry.name().equals(name)) {
      return alias;
    }
    return name;
  }

  /** For URL projections that do not receive the servlet request. */
  public static String current(String name) {
    return of(RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attributes
        ? attributes.getRequest() : null, name);
  }

  /**
   * Replace the entry record by a fresher read of the same repository. If it was renamed since the
   * security filter resolved the URL, the name in the URL has become an alias.
   */
  public static void refresh(HttpServletRequest request, RepositoryRecord resolved, RepositoryRecord current) {
    if (!current.name().equals(resolved.name())
        && request.getAttribute(RepositoryRequestAttributes.REPOSITORY_ALIAS) == null) {
      request.setAttribute(RepositoryRequestAttributes.REPOSITORY_ALIAS, resolved.name());
    }
    request.setAttribute(RepositoryRequestAttributes.REPOSITORY_RECORD, current);
  }
}
