package com.github.klboke.kkrepo.server.management;

import com.github.klboke.kkrepo.auth.AccessDecision;
import com.github.klboke.kkrepo.auth.PermissionAction;
import com.github.klboke.kkrepo.auth.RepositoryPermission;
import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.RepositoryRecord;
import com.github.klboke.kkrepo.server.security.AuthenticatedSubject;
import com.github.klboke.kkrepo.server.security.RepositorySecurityFilter;
import com.github.klboke.kkrepo.server.security.SecurityAuthenticationService;
import com.github.klboke.kkrepo.server.security.SecurityManagementFilter;
import com.github.klboke.kkrepo.server.security.SecurityManagementService;
import com.github.klboke.kkrepo.server.security.SecurityManagementService.RepositoryAccessMode;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

@Component
public class NexusAssetAuthorizer {
  private static final String ANONYMOUS_ATTRIBUTE = NexusAssetAuthorizer.class.getName() + ".anonymous";

  private final SecurityAuthenticationService authenticationService;
  private final SecurityManagementService securityService;

  public NexusAssetAuthorizer(
      SecurityAuthenticationService authenticationService,
      SecurityManagementService securityService) {
    this.authenticationService = authenticationService;
    this.securityService = securityService;
  }

  public String requireUserId(HttpServletRequest request) {
    return requireSubject(request).userId();
  }

  public void requireSearch(HttpServletRequest request) {
    AuthenticatedSubject subject = requireSubject(request);
    String permission = "nexus:search:read";
    request.setAttribute(SecurityManagementFilter.REQUESTED_PERMISSION_ATTRIBUTE, permission);
    requireAllowed(securityService.decide(subject.permissionSubject(), permission));
  }

  /**
   * Classifies the caller's BROWSE grant on each repository without evaluating content selectors
   * against a fake path. {@code FULL} grants every path; {@code CONTENT_SELECTOR} still requires
   * {@link #repositoryActionAllowed} per path.
   */
  public Map<Long, RepositoryAccessMode> repositoryBrowseModes(
      HttpServletRequest request, Collection<RepositoryRecord> repositories) {
    AuthenticatedSubject subject = requireSubject(request);
    Map<RepositoryPermission, Long> ids = new LinkedHashMap<>();
    for (RepositoryRecord repository : repositories) {
      ids.put(repositoryPermission(repository, "", PermissionAction.BROWSE), repository.id());
    }
    Map<RepositoryPermission, RepositoryAccessMode> modes =
        securityService.repositoryAccessModes(subject.permissionSubject(), ids.keySet());
    Map<Long, RepositoryAccessMode> result = new LinkedHashMap<>();
    ids.forEach((permission, id) ->
        result.put(id, modes.getOrDefault(permission, RepositoryAccessMode.DENIED)));
    return result;
  }

  public void checkAssetRepositoryAccess(
      HttpServletRequest request, RepositoryRecord repository, PermissionAction action) {
    Optional<AuthenticatedSubject> subject = resolveSubject(request);
    if (subject.isPresent() && isAnonymous(request)) {
      setRepositoryActionContext(request, repository, action);
      boolean visible = securityService.repositoryAccessModes(
              subject.get().permissionSubject(), visibilityPermissions(repository, ""))
          .values().stream().anyMatch(mode -> mode != RepositoryAccessMode.DENIED);
      if (!visible) {
        throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Repository access denied");
      }
    }
  }

  public boolean assetHiddenFromAnonymous(
      HttpServletRequest request, RepositoryRecord repository, String path) {
    if (!isAnonymous(request)) {
      return false;
    }
    AuthenticatedSubject subject = requireSubject(request);
    return securityService.decideAll(
            subject.permissionSubject(), visibilityPermissions(repository, path))
        .values().stream().noneMatch(AccessDecision::allowed);
  }

  public void requireRepositoryAction(
      HttpServletRequest request,
      RepositoryRecord repository,
      String path,
      PermissionAction action) {
    requireAllowed(repositoryActionDecision(request, repository, path, action));
  }

  public boolean repositoryActionAllowed(
      HttpServletRequest request,
      RepositoryRecord repository,
      String path,
      PermissionAction action) {
    return repositoryActionDecision(request, repository, path, action).allowed();
  }

  private AccessDecision repositoryActionDecision(
      HttpServletRequest request, RepositoryRecord repository, String path, PermissionAction action) {
    AuthenticatedSubject subject = requireSubject(request);
    setRepositoryActionContext(request, repository, action);
    return securityService.decide(
        subject.permissionSubject(), repositoryPermission(repository, path, action));
  }

  private AuthenticatedSubject requireSubject(HttpServletRequest request) {
    return resolveSubject(request).orElseThrow(
        () -> new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Authentication required"));
  }

  private Optional<AuthenticatedSubject> resolveSubject(HttpServletRequest request) {
    Object current = request.getAttribute(AuthenticatedSubject.REQUEST_ATTRIBUTE);
    if (current instanceof AuthenticatedSubject subject) {
      return Optional.of(subject);
    }
    Optional<AuthenticatedSubject> subject = authenticationService.authenticate(request);
    if (subject.isEmpty() && !authenticationService.hasPresentedCredentials(request)) {
      subject = authenticationService.authenticateAnonymous(request);
      if (subject.isPresent()) {
        request.setAttribute(ANONYMOUS_ATTRIBUTE, Boolean.TRUE);
      }
    }
    subject.ifPresent(value -> request.setAttribute(AuthenticatedSubject.REQUEST_ATTRIBUTE, value));
    return subject;
  }

  private static boolean isAnonymous(HttpServletRequest request) {
    return Boolean.TRUE.equals(request.getAttribute(ANONYMOUS_ATTRIBUTE));
  }

  private static List<RepositoryPermission> visibilityPermissions(
      RepositoryRecord repository, String path) {
    return List.of(
        repositoryPermission(repository, path, PermissionAction.BROWSE),
        repositoryPermission(repository, path, PermissionAction.READ));
  }

  private static RepositoryPermission repositoryPermission(
      RepositoryRecord repository, String path, PermissionAction action) {
    return new RepositoryPermission(repository.name(), repository.format(), path == null ? "" : path, action);
  }

  private static void setRepositoryActionContext(
      HttpServletRequest request, RepositoryRecord repository, PermissionAction action) {
    String permission = "nexus:repository-view:"
        + nexusFormat(repository.format()) + ":" + repository.name() + ":" + action.nexusAction();
    request.setAttribute(RepositorySecurityFilter.REPOSITORY_RECORD_ATTRIBUTE, repository);
    request.setAttribute(SecurityManagementFilter.REQUESTED_PERMISSION_ATTRIBUTE, permission);
  }

  private static void requireAllowed(AccessDecision decision) {
    if (!decision.allowed()) {
      throw new ResponseStatusException(HttpStatus.FORBIDDEN, decision.reason());
    }
  }

  private static String nexusFormat(RepositoryFormat format) {
    return format == null ? "*" : format.name().toLowerCase(Locale.ROOT);
  }
}
