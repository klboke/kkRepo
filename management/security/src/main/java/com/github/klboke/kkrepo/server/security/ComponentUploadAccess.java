package com.github.klboke.kkrepo.server.security;

import com.github.klboke.kkrepo.auth.AccessDecisionService;
import com.github.klboke.kkrepo.auth.PermissionAction;
import com.github.klboke.kkrepo.auth.RepositoryPermission;
import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import java.util.List;
import java.util.Optional;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

@Component
public class ComponentUploadAccess {
  private final AccessDecisionService decisions;

  public ComponentUploadAccess(AccessDecisionService decisions) {
    this.decisions = decisions;
  }

  static PermissionAction action(RepositoryFormat format) {
    return switch (format) {
      case SWIFT, ANSIBLEGALAXY, APT, ALPINE, R, WINGET -> PermissionAction.ADD;
      default -> PermissionAction.EDIT;
    };
  }

  /**
   * Formats whose Components API uploads are authorized per destination path once the upload is
   * parsed (firstDeniedPath), like Nexus Raw and Maven upload handlers, instead of per repository.
   */
  public static boolean authorizesEachDestination(RepositoryFormat format) {
    return format == RepositoryFormat.RAW || format == RepositoryFormat.MAVEN2 || format == RepositoryFormat.WINGET;
  }

  public void require(AuthenticatedSubject subject, RepositoryRuntime repository) {
    if (subject == null || subject.permissionSubject() == null) {
      throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Authentication required");
    }
    // OHPM checks ADD and, for an existing package, EDIT against the parsed package identity.
    if (repository.format() == RepositoryFormat.OHPM || authorizesEachDestination(repository.format())) {
      return;
    }
    var permission = new RepositoryPermission(repository.name(), repository.format(), "", action(repository.format()));
    var decision = decisions.decideAllFresh(subject.permissionSubject(), List.of(permission)).get(permission);
    if (decision == null || !decision.allowed()) {
      throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Repository upload permission required");
    }
  }

  /** Returns the first destination path the subject may not EDIT, so callers can reject before writing. */
  public Optional<String> firstDeniedPath(
      AuthenticatedSubject subject, RepositoryRuntime repository, List<String> paths) {
    List<RepositoryPermission> permissions = paths.stream()
        .map(path -> new RepositoryPermission(
            repository.name(), repository.format(), path, PermissionAction.EDIT))
        .toList();
    var results = decisions.decideAllFresh(subject.permissionSubject(), permissions);
    return permissions.stream()
        .filter(permission -> {
          var decision = results.get(permission);
          return decision == null || !decision.allowed();
        })
        .map(RepositoryPermission::pathPattern)
        .findFirst();
  }
}
