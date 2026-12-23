package com.github.klboke.kkrepo.server.docker;

import com.github.klboke.kkrepo.staging.StagingCredentialBinding;

import com.github.klboke.kkrepo.auth.AccessDecisionService;
import com.github.klboke.kkrepo.auth.PermissionAction;
import com.github.klboke.kkrepo.auth.RepositoryPermission;
import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.protocol.docker.DockerConstants;
import com.github.klboke.kkrepo.protocol.docker.DockerPath;
import com.github.klboke.kkrepo.protocol.docker.DockerPathParser;
import com.github.klboke.kkrepo.protocol.docker.DockerProtocolException;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntimeRegistry;
import com.github.klboke.kkrepo.server.security.AuthenticatedSubject;
import com.github.klboke.kkrepo.server.security.ForwardedHeaderPolicy;
import com.github.klboke.kkrepo.server.security.RepositorySessionAuthentication;
import com.github.klboke.kkrepo.server.runtime.RepositoryRequestAttributes;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Optional;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpHeaders;
import org.springframework.session.web.http.SessionRepositoryFilter;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

@Component
@Order(DockerAuthFilter.FILTER_ORDER)
public class DockerAuthFilter extends OncePerRequestFilter {
  static final int FILTER_ORDER = SessionRepositoryFilter.DEFAULT_ORDER + 15;

  private final RepositoryRuntimeRegistry registry;
  private final DockerAuthService authService;
  private final RepositorySessionAuthentication authenticationService;
  private final AccessDecisionService accessDecisionService;
  private final ForwardedHeaderPolicy forwardedHeaderPolicy;
  private final DockerPathParser parser = new DockerPathParser();
  private com.github.klboke.kkrepo.staging.StagingCredentialBinding stagingCredentials;

  @org.springframework.beans.factory.annotation.Autowired(required = false)
  void setStagingCredentialService(
      com.github.klboke.kkrepo.staging.StagingCredentialBinding stagingCredentials) {
    this.stagingCredentials = stagingCredentials;
  }

  public DockerAuthFilter(
      RepositoryRuntimeRegistry registry,
      DockerAuthService authService,
      RepositorySessionAuthentication authenticationService,
      AccessDecisionService accessDecisionService,
      ForwardedHeaderPolicy forwardedHeaderPolicy) {
    this.registry = registry;
    this.authService = authService;
    this.authenticationService = authenticationService;
    this.accessDecisionService = accessDecisionService;
    this.forwardedHeaderPolicy = forwardedHeaderPolicy;
  }

  @Override
  protected void doFilterInternal(
      HttpServletRequest request,
      HttpServletResponse response,
      FilterChain filterChain) throws ServletException, IOException {
    if (!isDockerRoute(request)) {
      filterChain.doFilter(request, response);
      return;
    }
    if (isBaseRoute(request)) {
      authenticateBase(request, response, filterChain);
      return;
    }
    DockerTarget target = target(request);
    if (target == null || target.path().kind() == DockerPath.Kind.BASE) {
      filterChain.doFilter(request, response);
      return;
    }
    Optional<RepositoryRuntime> runtime = registry.resolve(target.repository());
    if (runtime.isEmpty() || runtime.get().format() != RepositoryFormat.DOCKER) {
      filterChain.doFilter(request, response);
      return;
    }
    request.setAttribute(
        RepositoryRequestAttributes.ENTRY_REPOSITORY_ID, runtime.get().id());
    // Cancelling a group upload belongs to the same push scope as starting or resuming it.
    String action = runtime.get().isGroup() && runtime.get().dockerWritableMember() != null
        && target.path().kind() == DockerPath.Kind.UPLOAD_SESSION
        ? "push" : dockerAction(request.getMethod(), target.path());
    Optional<DockerAuthService.BearerAuthentication> bearerAuthentication;
    try {
      bearerAuthentication = bearer(request)
          .flatMap(token -> authService.authenticateBearer(
              token,
              runtime.get().id(),
              target.repository(),
              target.path().imageName(),
              action,
              target.path()));
    } catch (DockerProtocolException e) {
      unauthorized(response, challenge(request, target, action));
      return;
    }
    Optional<AuthenticatedSubject> subject =
        bearerAuthentication.map(DockerAuthService.BearerAuthentication::subject);
    if (subject.isEmpty()) {
      subject = authenticationService.authenticate(request);
    }
    if (subject.isEmpty()
        && ("pull".equals(action) || "catalog".equals(action))
        && !authenticationService.hasPresentedCredentials(request)) {
      subject = authenticationService.authenticateAnonymous();
    }
    if (subject.isEmpty()) {
      authenticationRequired(request, response, challenge(request, target, action));
      return;
    }
    PermissionAction permission = permissionFor(action, request.getMethod(), target.path());
    boolean scannerToken =
        bearerAuthentication
            .map(DockerAuthService.BearerAuthentication::internalScanner)
            .orElse(false);
    if (!scannerToken && permission != null && !accessDecisionService.decide(
        subject.get().permissionSubject(),
        new RepositoryPermission(
            target.repository(), RepositoryFormat.DOCKER, target.path().imageName(), permission)).allowed()) {
      unauthorized(response, challenge(request, target, action));
      return;
    }
    request.setAttribute(AuthenticatedSubject.REQUEST_ATTRIBUTE, subject.get());
    if (stagingCredentials != null) {
      // Docker clients cannot send X-KkRepo-Staging, so a staging token must bind its session on
      // every step of the push flow (upload start, blob upload, manifest PUT).
      stagingCredentials.bind(request, subject.get());
    }
    if (scannerToken) {
      request.setAttribute(RepositoryRequestAttributes.INTERNAL_SCANNER_REQUEST, true);
    }
    filterChain.doFilter(request, response);
  }

  private void authenticateBase(
      HttpServletRequest request,
      HttpServletResponse response,
      FilterChain filterChain) throws ServletException, IOException {
    Optional<AuthenticatedSubject> subject = bearer(request)
        .flatMap(authService::authenticateBearer);
    if (subject.isEmpty()) {
      subject = authenticationService.authenticate(request);
    }
    if (subject.isEmpty()) {
      authenticationRequired(request, response, authService.challenge(tokenRealm(request), service(request)));
      return;
    }
    request.setAttribute(AuthenticatedSubject.REQUEST_ATTRIBUTE, subject.get());
    filterChain.doFilter(request, response);
  }

  private String challenge(HttpServletRequest request, DockerTarget target, String action) {
    if (target.path().kind() == DockerPath.Kind.CATALOG) {
      return authService.registryCatalogChallenge(tokenRealm(request), service(request));
    }
    String repository = target.connectorRoute() ? target.path().imageName() : target.repository();
    String imageName = target.connectorRoute() ? null : target.path().imageName();
    return authService.challenge(tokenRealm(request), service(request), repository, imageName,
        challengeActions(action));
  }

  private static void authenticationRequired(
      HttpServletRequest request, HttpServletResponse response, String challenge) throws IOException {
    // BuildKit uses the RFC 6750 error to discard a cached bearer after authentication fails.
    if (bearer(request).isPresent()) {
      challenge += ",error=\"invalid_token\"";
    }
    unauthorized(response, challenge);
  }

  private static void unauthorized(HttpServletResponse response, String challenge) throws IOException {
    response.setHeader(DockerConstants.API_VERSION_HEADER, DockerConstants.API_VERSION);
    response.setHeader(HttpHeaders.WWW_AUTHENTICATE, challenge);
    // Filter failures do not reach DockerErrorAdvice. Avoid container HTML error dispatches.
    response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
    response.setContentType("application/json");
    response.getWriter().write(
        "{\"errors\":[{\"code\":\"UNAUTHORIZED\",\"message\":\"authentication required\"}]}");
  }

  private DockerTarget target(HttpServletRequest request) {
    String path = stripContextPath(request);
    if (!path.startsWith("/v2/")) {
      return null;
    }
    String raw = path.substring("/v2/".length());
    if (raw.isBlank()) {
      return null;
    }
    String connectorRepository = connectorRepositoryOrNull(request);
    if (connectorRepository != null) {
      try {
        return new DockerTarget(connectorRepository, parser.parse(raw), true);
      } catch (DockerProtocolException e) {
        return null;
      }
    }
    int slash = raw.indexOf('/');
    if (slash <= 0) {
      return null;
    }
    String repository = raw.substring(0, slash);
    try {
      return new DockerTarget(repository, parser.parse(raw.substring(slash + 1)), false);
    } catch (DockerProtocolException e) {
      return null;
    }
  }

  private static String connectorRepositoryOrNull(HttpServletRequest request) {
    Object repository = request.getAttribute(DockerConnectorConfiguration.CONNECTOR_REPOSITORY_ATTRIBUTE);
    if (repository instanceof String value && !value.isBlank()) {
      return value;
    }
    return null;
  }

  private static String dockerAction(String method, DockerPath path) {
    String normalized = method == null ? "" : method.toUpperCase();
    if ("DELETE".equals(normalized)) {
      return "delete";
    }
    if (path.kind() == DockerPath.Kind.CATALOG) {
      return "catalog";
    }
    if (path.kind() == DockerPath.Kind.UPLOAD_START
        || path.kind() == DockerPath.Kind.UPLOAD_SESSION
        || ("PUT".equals(normalized) && path.kind() == DockerPath.Kind.MANIFEST)) {
      return "push";
    }
    return "pull";
  }

  private static PermissionAction permissionFor(String action) {
    return switch (action) {
      case "pull" -> PermissionAction.READ;
      case "catalog" -> PermissionAction.READ;
      case "delete" -> PermissionAction.DELETE;
      default -> null;
    };
  }

  private static PermissionAction permissionFor(String action, String method, DockerPath path) {
    if ("push".equals(action)) {
      return path.kind() == DockerPath.Kind.MANIFEST
          ? PermissionAction.EDIT
          : PermissionAction.ADD;
    }
    return permissionFor(action);
  }

  private static String[] challengeActions(String action) {
    return "push".equals(action) ? new String[] {"pull", "push"} : new String[] {action};
  }

  private static Optional<String> bearer(HttpServletRequest request) {
    String header = request.getHeader(HttpHeaders.AUTHORIZATION);
    if (header == null || !header.regionMatches(true, 0, "Bearer ", 0, "Bearer ".length())) {
      return Optional.empty();
    }
    return Optional.of(header.substring("Bearer ".length()).trim()).filter(token -> !token.isBlank());
  }

  private boolean isDockerRoute(HttpServletRequest request) {
    String path = stripContextPath(request);
    return path.equals("/v2") || path.equals("/v2/") || path.startsWith("/v2/");
  }

  private boolean isBaseRoute(HttpServletRequest request) {
    String path = stripContextPath(request);
    return path.equals("/v2") || path.equals("/v2/");
  }

  private static String stripContextPath(HttpServletRequest request) {
    String uri = request.getRequestURI();
    String contextPath = request.getContextPath();
    if (contextPath != null && !contextPath.isBlank() && uri.startsWith(contextPath)) {
      return uri.substring(contextPath.length());
    }
    return uri;
  }

  private String tokenRealm(HttpServletRequest request) {
    return forwardedHeaderPolicy.serverBaseUrl(request) + "/service/rest/v1/docker/token";
  }

  private String service(HttpServletRequest request) {
    String baseUrl = forwardedHeaderPolicy.serverBaseUrl(request);
    int schemeSeparator = baseUrl.indexOf("://");
    return schemeSeparator < 0 ? baseUrl : baseUrl.substring(schemeSeparator + 3);
  }

  private record DockerTarget(String repository, DockerPath path, boolean connectorRoute) {
  }
}
