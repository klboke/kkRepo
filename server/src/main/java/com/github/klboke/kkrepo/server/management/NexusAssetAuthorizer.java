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
import jakarta.servlet.http.HttpServletRequest;
import java.util.Locale;
import java.util.Optional;
import org.springframework.http.HttpHeaders;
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

  public void requireSearch(HttpServletRequest request) {
    AuthenticatedSubject subject = requireSubject(request);
    String permission = "nexus:search:read";
    request.setAttribute(SecurityManagementFilter.REQUESTED_PERMISSION_ATTRIBUTE, permission);
    requireAllowed(request, securityService.decide(subject.permissionSubject(), permission));
  }

  public void requireRepositoryAction(
      HttpServletRequest request,
      RepositoryRecord repository,
      String path,
      PermissionAction action) {
    requireAllowed(request, repositoryActionDecision(request, repository, path, action));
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
    String permission = "nexus:repository-view:"
        + nexusFormat(repository.format()) + ":" + repository.name() + ":" + action.nexusAction();
    setRequestContext(request, repository, permission);
    AccessDecision decision = securityService.decide(
        subject.permissionSubject(),
        new RepositoryPermission(repository.name(), repository.format(), path == null ? "" : path, action));
    return decision;
  }

  private AuthenticatedSubject requireSubject(HttpServletRequest request) {
    Optional<AuthenticatedSubject> subject = currentSubject(request)
        .or(() -> authenticationService.authenticate(request));
    if (subject.isEmpty() && !authenticationService.hasPresentedCredentials(request)) {
      subject = authenticationService.authenticateAnonymous();
      subject.ifPresent(ignored -> request.setAttribute(ANONYMOUS_ATTRIBUTE, Boolean.TRUE));
    }
    if (subject.isEmpty()) {
      throw new AuthenticationRequiredException();
    }
    request.setAttribute(AuthenticatedSubject.REQUEST_ATTRIBUTE, subject.get());
    return subject.get();
  }

  private static Optional<AuthenticatedSubject> currentSubject(HttpServletRequest request) {
    Object value = request.getAttribute(AuthenticatedSubject.REQUEST_ATTRIBUTE);
    return value instanceof AuthenticatedSubject subject ? Optional.of(subject) : Optional.empty();
  }

  private static void setRequestContext(
      HttpServletRequest request, RepositoryRecord repository, String permission) {
    request.setAttribute(RepositorySecurityFilter.REPOSITORY_RECORD_ATTRIBUTE, repository);
    request.setAttribute(SecurityManagementFilter.REQUESTED_PERMISSION_ATTRIBUTE, permission);
  }

  private static void requireAllowed(HttpServletRequest request, AccessDecision decision) {
    if (decision.allowed()) {
      return;
    }
    // Like repository content routes, an anonymous denial challenges so clients retry with credentials.
    if (Boolean.TRUE.equals(request.getAttribute(ANONYMOUS_ATTRIBUTE))) {
      throw new AuthenticationRequiredException();
    }
    throw new ResponseStatusException(HttpStatus.FORBIDDEN, decision.reason());
  }

  private static String nexusFormat(RepositoryFormat format) {
    return format == null ? "*" : format.name().toLowerCase(Locale.ROOT);
  }

  static final class AuthenticationRequiredException extends ResponseStatusException {
    AuthenticationRequiredException() {
      super(HttpStatus.UNAUTHORIZED, "Authentication required");
    }

    @Override
    public HttpHeaders getHeaders() {
      HttpHeaders headers = new HttpHeaders();
      headers.set(HttpHeaders.WWW_AUTHENTICATE, "Basic realm=\"kkrepo\"");
      return headers;
    }
  }
}
