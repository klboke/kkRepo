package com.github.klboke.kkrepo.server.security;

import com.github.klboke.kkrepo.server.config.RepositoryUrlPrefix;
import com.github.klboke.kkrepo.auth.AccessDecision;
import com.github.klboke.kkrepo.auth.AccessDecisionService;
import com.github.klboke.kkrepo.auth.PermissionAction;
import com.github.klboke.kkrepo.auth.RepositoryPermission;
import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.core.http.UriPathDecoder;
import com.github.klboke.kkrepo.persistence.jdbc.api.AssetDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.RepositoryDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.TerraformRegistryDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.RepositoryRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.StagingSessionRecord;
import com.github.klboke.kkrepo.protocol.ansible.AnsibleGalaxyPath;
import com.github.klboke.kkrepo.protocol.ansible.AnsibleGalaxyPathParser;
import com.github.klboke.kkrepo.protocol.composer.ComposerPathParser;
import com.github.klboke.kkrepo.protocol.conda.CondaPath;
import com.github.klboke.kkrepo.protocol.conda.CondaPathParser;
import com.github.klboke.kkrepo.protocol.pub.PubPath;
import com.github.klboke.kkrepo.protocol.pub.PubPathParser;
import com.github.klboke.kkrepo.protocol.terraform.TerraformPath;
import com.github.klboke.kkrepo.protocol.terraform.TerraformPathParser;
import com.github.klboke.kkrepo.server.runtime.RepositoryRequestAttributes;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntimeRegistry;
import com.github.klboke.kkrepo.staging.StagingSessions;
import com.github.klboke.kkrepo.protocol.npm.NpmTokenPaths;
import com.github.klboke.kkrepo.protocol.pypi.PypiExceptions;
import com.github.klboke.kkrepo.protocol.pypi.PypiRequestPath;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpHeaders;
import org.springframework.session.web.http.SessionRepositoryFilter;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.server.ResponseStatusException;

@Component
@Order(RepositorySecurityFilter.FILTER_ORDER)
public class RepositorySecurityFilter extends OncePerRequestFilter {
  static final int FILTER_ORDER = SessionRepositoryFilter.DEFAULT_ORDER + 20;
  public static final String REPOSITORY_RECORD_ATTRIBUTE =
      RepositoryRequestAttributes.REPOSITORY_RECORD;
  /**
   * Repository named by the external request before any group service dispatches to a member.
   *
   * <p>Protocol services resolve group members in-process, so this request-scoped identity remains
   * stable and lets downstream policy checks evaluate both the concrete source and the entry
   * repository.
   */
  public static final String ENTRY_REPOSITORY_ID_ATTRIBUTE =
      RepositoryRequestAttributes.ENTRY_REPOSITORY_ID;
  public static final String NORMALIZED_REPOSITORY_PATH_ATTRIBUTE =
      RepositoryRequestAttributes.NORMALIZED_REPOSITORY_PATH;
  public static final String TERRAFORM_URL_TOKEN_SEGMENT_ATTRIBUTE =
      RepositoryRequestAttributes.TERRAFORM_URL_TOKEN_SEGMENT;
  private static final AnsibleGalaxyPathParser ANSIBLE_GALAXY_PATH_PARSER =
      new AnsibleGalaxyPathParser();
  private static final PubPathParser PUB_PATH_PARSER = new PubPathParser();
  private static final CondaPathParser CONDA_PATH_PARSER = new CondaPathParser();
  private static final ComposerPathParser COMPOSER_PATH_PARSER = new ComposerPathParser();
  private static final TerraformPathParser TERRAFORM_PATH_PARSER = new TerraformPathParser();
  private final SecurityAuthenticationService authenticationService;
  private final AccessDecisionService accessDecisionService;
  private final RepositoryRuntimeRegistry repositoryRegistry;
  private final AssetDao assetDao;
  private final TerraformRegistryDao terraformRegistryDao;
  private final ForwardedHeaderPolicy forwardedHeaderPolicy;
  private final NexusLegacyUiCompatibility legacyUi;
  private com.github.klboke.kkrepo.persistence.jdbc.api.StagingDao stagingDao;
  private SecurityManagementService securityManagement;
  private ConanBearerAuthentication conanAuth;
  private GitLfsAuthorization gitLfsAccess;
  private OhpmAuthorization ohpmAccess;

  private String basicRealm = "kkrepo";

  /** Clients such as sbt and Ivy select a stored credential by realm, not only by host. */
  @Value("${kkrepo.compatibility.basic-realm:kkrepo}")
  void setBasicRealm(String basicRealm) {
    this.basicRealm = basicRealm;
  }

  @Autowired
  void setOhpmAccess(OhpmAuthorization access) {
    this.ohpmAccess = access;
  }

  @Autowired(required = false)
  void setStagingDao(com.github.klboke.kkrepo.persistence.jdbc.api.StagingDao stagingDao) {
    this.stagingDao = stagingDao;
  }

  @Autowired(required = false)
  void setSecurityManagement(SecurityManagementService securityManagement) {
    this.securityManagement = securityManagement;
  }

  @Autowired
  void setGitLfsAccess(GitLfsAuthorization access) {
    this.gitLfsAccess = access;
  }

  @Autowired(required = false)
  void setConanAuthService(ConanBearerAuthentication conanAuth) {
    this.conanAuth = conanAuth;
  }

  @Autowired
  public RepositorySecurityFilter(
      SecurityAuthenticationService authenticationService,
      AccessDecisionService accessDecisionService,
      RepositoryRuntimeRegistry repositoryRegistry,
      AssetDao assetDao,
      TerraformRegistryDao terraformRegistryDao,
      ForwardedHeaderPolicy forwardedHeaderPolicy,
      NexusLegacyUiCompatibility legacyUi) {
    this.authenticationService = authenticationService;
    this.accessDecisionService = accessDecisionService;
    this.repositoryRegistry = repositoryRegistry;
    this.assetDao = assetDao;
    this.terraformRegistryDao = terraformRegistryDao;
    this.forwardedHeaderPolicy = forwardedHeaderPolicy;
    this.legacyUi = legacyUi;
  }

  /** Backward-compatible constructor used by focused filter unit tests. */
  public RepositorySecurityFilter(
      SecurityAuthenticationService authenticationService,
      AccessDecisionService accessDecisionService,
      RepositoryDao repositoryDao,
      AssetDao assetDao,
      TerraformRegistryDao terraformRegistryDao,
      ForwardedHeaderPolicy forwardedHeaderPolicy,
      NexusLegacyUiCompatibility legacyUi) {
    this(authenticationService, accessDecisionService,
        new RepositoryRuntimeRegistry(repositoryDao, 0), assetDao, terraformRegistryDao,
        forwardedHeaderPolicy, legacyUi);
  }

  @Override
  protected void doFilterInternal(
      HttpServletRequest request,
      HttpServletResponse response,
      FilterChain filterChain) throws ServletException, IOException {
    Optional<RepositoryRequest> securedRequest;
    try {
      securedRequest = resolve(request);
    } catch (IllegalArgumentException e) {
      response.sendError(HttpServletResponse.SC_BAD_REQUEST, "Invalid repository URI path");
      return;
    }
    if (securedRequest.isPresent()
        && request.getHeader(StagingSessions.LEGACY_HEADER) != null
        && securedRequest.get().stagingSessionKey() == null) {
      // The staging selector used to be a header. It is no longer accepted: a proxy that drops
      // it, or an older replica that never knew it, must never turn a staged upload into a live
      // publication.
      response.sendError(HttpServletResponse.SC_BAD_REQUEST,
          "The " + StagingSessions.LEGACY_HEADER
              + " header is no longer accepted; address files through the staging session URL");
      return;
    }
    if (securedRequest.isEmpty()) {
      filterChain.doFilter(request, response);
      return;
    }

    RepositoryRequest target = securedRequest.get();
    Optional<RepositoryRecord> repository = repositoryRegistry.findRecordByName(target.repository());
    if (repository.isEmpty()) {
      response.sendError(HttpServletResponse.SC_NOT_FOUND);
      return;
    }
    // Gate only the requested protocol endpoint, never a member resolved inside a group.
    // Keep the existing authentication and permission decisions (including 401/403) in
    // front of the offline response. Management uploads and browse have their own rules.
    if (!repository.get().online() && !target.componentUploadRoute() && !target.repositoryBrowseRoute()) {
      filterChain = (req, res) -> response.sendError(HttpServletResponse.SC_SERVICE_UNAVAILABLE, "Repository is offline");
    }
    request.setAttribute(REPOSITORY_RECORD_ATTRIBUTE, repository.get());
    request.setAttribute(ENTRY_REPOSITORY_ID_ATTRIBUTE, repository.get().id());
    try {
      String canonicalPath = canonicalRepositoryPath(repository.get().format(), target.path());
      if (canonicalPath != null) {
        target = target.withPath(canonicalPath);
        request.setAttribute(NORMALIZED_REPOSITORY_PATH_ATTRIBUTE, canonicalPath);
      }
    } catch (PypiExceptions.BadRequestException | IllegalArgumentException e) {
      response.sendError(HttpServletResponse.SC_BAD_REQUEST, e.getMessage());
      return;
    }
    if (repository.get().format() == RepositoryFormat.OHPM && target.componentUploadRoute()) {
      if (ohpmAccess == null) {
        response.sendError(503, "OHPM authentication unavailable");
      } else if (ohpmAccess.authorizeManagementUpload(request, response)) {
        filterChain.doFilter(request, response);
      }
      return;
    }
    if (repository.get().format() == RepositoryFormat.OHPM
        && !target.repositoryBrowseRoute() && !target.componentUploadRoute()) {
      if (ohpmAccess == null) {
        response.sendError(503, "OHPM authentication unavailable");
      } else if (ohpmAccess.authorize(request, response, repository.get(), target.path())) {
        filterChain.doFilter(request, response);
      }
      return;
    }
    if (repository.get().format() == RepositoryFormat.GITLFS
        && !target.repositoryBrowseRoute() && !target.componentUploadRoute()) {
      if (gitLfsAccess == null) {
        response.sendError(503, "Git LFS authentication unavailable");
      } else if (gitLfsAccess.authorize(request, response, repository.get(), target.path())) {
        filterChain.doFilter(request, response);
      }
      return;
    }
    String terraformUrlToken = null;
    TerraformPath terraformPath = null;
    if (repository.get().format() == RepositoryFormat.TERRAFORM
        && !target.repositoryBrowseRoute()) {
      try {
        String presentedPath = target.path();
        TerraformPathParser.ParsedRequest parsed = TERRAFORM_PATH_PARSER.parseRequestPath(target.path());
        if (parsed.path().kind() != TerraformPath.Kind.UNKNOWN) {
          terraformPath = parsed.path();
          target = target.withPath(parsed.canonicalPath());
          terraformUrlToken = parsed.credentialSegment();
          request.setAttribute(NORMALIZED_REPOSITORY_PATH_ATTRIBUTE, parsed.canonicalPath());
          if (terraformUrlToken != null) {
            String[] segments = presentedPath.split("/", 4);
            if (segments.length >= 3) {
              request.setAttribute(TERRAFORM_URL_TOKEN_SEGMENT_ATTRIBUTE, segments[2]);
            }
          }
        }
      } catch (IllegalArgumentException e) {
        response.sendError(HttpServletResponse.SC_BAD_REQUEST, "Invalid Terraform repository path");
        return;
      }
    }
    if (target.npmTokenRoute() && repository.get().format() == RepositoryFormat.NPM) {
      filterChain.doFilter(request, response);
      return;
    }
    if (isInvalidPubPublishRoute(repository.get(), target)) {
      filterChain.doFilter(request, response);
      return;
    }
    if (isInvalidSwiftPublishRoute(repository.get(), target)) {
      filterChain.doFilter(request, response);
      return;
    }
    if (isInvalidAnsiblePublishRoute(repository.get(), target)) {
      filterChain.doFilter(request, response);
      return;
    }
    Optional<AuthenticatedSubject> authenticated = terraformUrlToken == null
        ? repository.get().format() == RepositoryFormat.CONAN
            && conanAuth != null
            && conanAuth.hasConanBearer(request)
            ? conanAuth.authenticate(request, repository.get().id())
            : switch (repository.get().format()) {
      case CARGO -> authenticationService.authenticateCargo(request);
      case PUB -> authenticationService.authenticatePub(request);
      case RUBYGEMS -> authenticationService.authenticateRubygems(request);
      case ANSIBLEGALAXY -> authenticationService.authenticateAnsibleGalaxy(request);
      default -> authenticationService.authenticate(request);
    }
        : authenticationService.authenticateTerraformUrlToken(terraformUrlToken);
    boolean authenticatedAnonymously = false;
    if (authenticated.isEmpty()) {
      boolean explicitCredential = terraformUrlToken != null
          || authenticationService.hasPresentedCredentials(request);
      // Nexus model: a credential-free request runs as the anonymous user for every action, so
      // its roles alone decide reads, writes and deletes. Denials below challenge for credentials.
      authenticated = !explicitCredential
              && !isSwiftLogin(repository.get(), target)
              && !isConanCredentialRoute(repository.get(), target)
          ? authenticationService.authenticateAnonymous(request)
          : Optional.empty();
      authenticatedAnonymously = authenticated.isPresent();
      if (authenticated.isEmpty()) {
        challenge(request, response, repository.get(), target);
        return;
      }
    }
    request.setAttribute(AuthenticatedSubject.REQUEST_ATTRIBUTE, authenticated.get());

    if (target.stagingSessionKey() != null) {
      // Session-URL request: apply the session failure table before anything is read or written.
      // 404 unknown or unreadable session, 409 wrong repository/format/state/expiry.
      boolean admin = securityManagement != null && securityManagement.decide(
          authenticated.get().permissionSubject(), StagingSessions.ADMIN_PERMISSION).allowed();
      StagingSessionRecord session;
      try {
        session = StagingSessions.requireForRequest(
            stagingDao,
            target.stagingSessionKey(),
            repository.get(),
            authenticated.get().source(),
            authenticated.get().userId(),
            admin,
            isWriteMethod(request.getMethod()));
      } catch (ResponseStatusException refusal) {
        response.sendError(refusal.getStatusCode().value(), refusal.getReason());
        return;
      }
      request.setAttribute(
          RepositoryRequestAttributes.STAGING_SESSION_KEY, target.stagingSessionKey());
      request.setAttribute(RepositoryRequestAttributes.STAGING_SESSION_RECORD, session);
      if (request.getAttribute(NORMALIZED_REPOSITORY_PATH_ATTRIBUTE) == null) {
        // Handlers resolve the served path through this attribute; the live fallback of a session
        // URL must see exactly the path a normal repository URL would have carried.
        request.setAttribute(NORMALIZED_REPOSITORY_PATH_ATTRIBUTE, target.path());
      }
    }

    if (target.componentUploadRoute()
        && ComponentUploadAccess.authorizesEachDestination(repository.get().format())) {
      // Like Nexus, Raw and Maven uploads are authorized per destination path; ComponentUploadService
      // checks every computed path before writing, since the request itself names no path.
      filterChain.doFilter(request, response);
      return;
    }

    AccessDecision decision = decide(authenticated.get(), repository.get(), target);
    if (!decision.allowed()) {
      if (authenticatedAnonymously) {
        challenge(request, response, repository.get(), target);
        return;
      }
      if (repository.get().format() == RepositoryFormat.SWIFT) {
        swiftProblem(response, HttpServletResponse.SC_FORBIDDEN, "Forbidden", decision.reason());
        return;
      }
      if (repository.get().format() == RepositoryFormat.ANSIBLEGALAXY) {
        galaxyError(response, HttpServletResponse.SC_FORBIDDEN, "forbidden", "Forbidden",
            decision.reason());
        return;
      }
      response.sendError(HttpServletResponse.SC_FORBIDDEN, decision.reason());
      return;
    }
    if (terraformUrlToken == null
        && target.readOnly(repository.get().format())
        && isTerraformDownloadMetadata(terraformPath)) {
      Optional<String> replayable = authenticationService.replayableTerraformUrlToken(
          request, authenticated.get());
      if (replayable.isPresent()) {
        request.setAttribute(
            TERRAFORM_URL_TOKEN_SEGMENT_ATTRIBUTE, encodePathSegment(replayable.get()));
      } else if (!authenticatedAnonymously) {
        challenge(request, response, repository.get(), target);
        return;
      }
    }
    filterChain.doFilter(request, response);
  }

  private static boolean isWriteMethod(String method) {
    return "PUT".equalsIgnoreCase(method) || "POST".equalsIgnoreCase(method)
        || "DELETE".equalsIgnoreCase(method) || "PATCH".equalsIgnoreCase(method);
  }

  private static String canonicalRepositoryPath(RepositoryFormat format, String path) {
    return switch (format) {
      case PYPI -> PypiRequestPath.decode(path);
      case GO, MAVEN2 -> UriPathDecoder.decodePath(path);
      case COMPOSER -> COMPOSER_PATH_PARSER.canonicalize(path);
      default -> null;
    };
  }

  private static boolean isTerraformDownloadMetadata(TerraformPath path) {
    return path != null && (path.kind() == TerraformPath.Kind.MODULE_DOWNLOAD
        || path.kind() == TerraformPath.Kind.PROVIDER_DOWNLOAD);
  }

  private static String encodePathSegment(String value) {
    return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
  }

  private AccessDecision decide(
      AuthenticatedSubject subject,
      RepositoryRecord repository,
      RepositoryRequest target) {
    AccessDecision lastDenied = AccessDecision.deny("missing permission");
    for (PermissionAction action : actionsForDecision(repository, target)) {
      AccessDecision decision = accessDecisionService.decide(
          subject.permissionSubject(),
          new RepositoryPermission(repository.name(), repository.format(), target.path(), action));
      if (decision.allowed()) {
        return decision;
      }
      lastDenied = decision;
    }
    return lastDenied;
  }

  private List<PermissionAction> actionsForDecision(
      RepositoryRecord repository, RepositoryRequest target) {
    if (target.componentUploadRoute()) {
      return List.of(ComponentUploadAccess.action(repository.format()));
    }
    if (repository.format() == RepositoryFormat.ANSIBLEGALAXY
        && isAnsibleImportTaskRoute(target.method(), target.path())) {
      return List.of(PermissionAction.ADD, PermissionAction.READ);
    }
    if (repository.format() != RepositoryFormat.TERRAFORM
        || !"PUT".equalsIgnoreCase(target.method())) {
      if (repository.format() == RepositoryFormat.CONDA
          && "PUT".equalsIgnoreCase(target.method())) {
        CondaPath path = CONDA_PATH_PARSER.parse(target.path());
        if (!path.packageFile()) return List.of(PermissionAction.EDIT);
        boolean exists = assetDao.findAssetByPath(repository.id(), path.canonicalPath()).isPresent();
        return exists ? List.of(PermissionAction.EDIT) : List.of(PermissionAction.ADD);
      }
      if (repository.format() == RepositoryFormat.APT
          && "PUT".equalsIgnoreCase(target.method())) {
        boolean exists = assetDao.findAssetByPath(repository.id(), target.path()).isPresent();
        return exists ? List.of(PermissionAction.EDIT) : List.of(PermissionAction.ADD);
      }
      if (repository.format() == RepositoryFormat.ALPINE
          && "PUT".equalsIgnoreCase(target.method())) {
        boolean exists = assetDao.findAssetByPath(repository.id(), target.path()).isPresent();
        return exists ? List.of(PermissionAction.EDIT) : List.of(PermissionAction.ADD);
      }
      if (repository.format() == RepositoryFormat.R
          && "PUT".equalsIgnoreCase(target.method())) {
        boolean exists = assetDao.findAssetByPath(repository.id(), target.path()).isPresent();
        return exists ? List.of(PermissionAction.EDIT) : List.of(PermissionAction.ADD);
      }
      return target.actions(repository.format());
    }
    TerraformPath path = TERRAFORM_PATH_PARSER.parse(target.path());
    if (path.kind() == TerraformPath.Kind.MODULE_ARCHIVE) {
      String prefix = "v1/modules/" + path.namespace() + "/" + path.name() + "/"
          + path.system() + "/" + path.version() + "/";
      boolean exists = assetDao.listAssetsByPrefix(repository.id(), prefix).stream()
          .filter(asset -> asset.path().startsWith(prefix))
          .anyMatch(asset -> TERRAFORM_PATH_PARSER.parse(asset.path()).kind()
              == TerraformPath.Kind.MODULE_ARCHIVE);
      return exists
          ? List.of(PermissionAction.EDIT)
          : List.of(PermissionAction.ADD);
    }
    if (path.kind() == TerraformPath.Kind.PROVIDER_DOWNLOAD) {
      boolean exists = terraformRegistryDao.listProviderPlatforms(
              repository.id(), path.namespace(), path.name(), path.version()).stream()
          .anyMatch(platform -> platform.os().equals(path.os())
              && platform.arch().equals(path.arch()));
      return exists
          ? List.of(PermissionAction.EDIT)
          : List.of(PermissionAction.ADD);
    }
    return List.of(PermissionAction.EDIT);
  }

  private Optional<RepositoryRequest> resolve(HttpServletRequest request) {
    String method = request.getMethod();
    String uri = SecurityRequestPath.rawPath(request);
    if (uri.startsWith(StagingSessions.SESSION_URL_PREFIX + "/")) {
      return stagingRoute(method, uri);
    }
    if (uri.startsWith(RepositoryUrlPrefix.path(request))) {
      return repositoryRoute(method, uri, RepositoryUrlPrefix.path(request));
    }
    if (uri.startsWith("/service/rest/repository/browse/")) {
      return browseRoute(method, uri);
    }
    String managementPath = SecurityRequestPath.matchingPath(request);
    if ("POST".equalsIgnoreCase(method) && managementPath.equals("/service/rest/v1/components")) {
      String repository = request.getParameter("repository");
      if (repository == null || repository.isBlank()) {
        return Optional.empty();
      }
      return Optional.of(new RepositoryRequest(
          repository.trim(), "", method, List.of(PermissionAction.EDIT), false, true));
    }
    Optional<String> legacyUploadRepository = legacyUi.internalUiUploadRepository(managementPath);
    if (legacyUploadRepository.isPresent()) {
      return Optional.of(new RepositoryRequest(
          legacyUploadRepository.get(),
          "",
          method,
          List.of(PermissionAction.EDIT),
          false,
          true));
    }
    return Optional.empty();
  }

  /** Parses {@code /staging/<session>/repository/<repository>/<path>} into a repository request. */
  private Optional<RepositoryRequest> stagingRoute(String method, String uri) {
    String remaining = uri.substring(StagingSessions.SESSION_URL_PREFIX.length() + 1);
    String[] segments = remaining.split("/", 3);
    if (segments.length < 3 || !"repository".equals(segments[1]) || segments[0].isBlank()) {
      return Optional.empty();
    }
    int slash = segments[2].indexOf('/');
    String repository = slash < 0 ? segments[2] : segments[2].substring(0, slash);
    String path = slash < 0 ? "" : segments[2].substring(slash + 1);
    if (repository.isBlank()) {
      return Optional.empty();
    }
    return Optional.of(new RepositoryRequest(
        decode(repository), path, method, null, false, false, decode(segments[0])));
  }

  private Optional<RepositoryRequest> repositoryRoute(String method, String uri, String prefix) {
    String remaining = uri.substring(prefix.length());
    if (remaining.isBlank()) {
      return Optional.empty();
    }
    int slash = remaining.indexOf('/');
    String repository = slash < 0 ? remaining : remaining.substring(0, slash);
    String path = slash < 0 ? "" : remaining.substring(slash + 1);
    if (repository.isBlank()) {
      return Optional.empty();
    }
    return Optional.of(new RepositoryRequest(
        decode(repository),
        path,
        method,
        null,
        isNpmTokenRoute(method, path),
        false));
  }

  private Optional<RepositoryRequest> browseRoute(String method, String uri) {
    if (!"GET".equalsIgnoreCase(method) && !"HEAD".equalsIgnoreCase(method)) {
      return Optional.empty();
    }
    String remaining = uri.substring("/service/rest/repository/browse/".length());
    if (remaining.isBlank()) {
      return Optional.empty();
    }
    int slash = remaining.indexOf('/');
    String repository = slash < 0 ? remaining : remaining.substring(0, slash);
    String path = slash < 0 ? "" : remaining.substring(slash + 1);
    if (repository.isBlank()) {
      return Optional.empty();
    }
    return Optional.of(new RepositoryRequest(
        decode(repository), path, method, List.of(PermissionAction.BROWSE), false, false));
  }

  private boolean isNpmTokenRoute(String method, String path) {
    String normalizedMethod = method == null ? "" : method.toUpperCase();
    return ("PUT".equals(normalizedMethod) && NpmTokenPaths.isLoginPath(path))
        || ("POST".equals(normalizedMethod) && NpmTokenPaths.isWebLoginPath(path))
        || ("DELETE".equals(normalizedMethod) && NpmTokenPaths.isLogoutPath(path));
  }

  private static List<PermissionAction> actionsForRepository(String method, String path, RepositoryFormat format) {
    if (format == RepositoryFormat.NPM && isNpmAuditRoute(method, path)) {
      return List.of(PermissionAction.READ, PermissionAction.BROWSE);
    }
    if (format == RepositoryFormat.CARGO && isCargoPublishRoute(method, path)) {
      return List.of(PermissionAction.ADD);
    }
    if (format == RepositoryFormat.GO && "PUT".equalsIgnoreCase(method)) {
      return List.of(PermissionAction.ADD, PermissionAction.EDIT);
    }
    if (format == RepositoryFormat.PUB && isPubPublishRoute(method, path)) {
      return List.of(PermissionAction.ADD);
    }
    if (format == RepositoryFormat.TERRAFORM && "PUT".equalsIgnoreCase(method)) {
      return List.of(PermissionAction.ADD, PermissionAction.EDIT);
    }
    if (format == RepositoryFormat.SWIFT && "PUT".equalsIgnoreCase(method)) {
      return List.of(PermissionAction.ADD);
    }
    if (format == RepositoryFormat.ANSIBLEGALAXY
        && ("PUT".equalsIgnoreCase(method) || "POST".equalsIgnoreCase(method))) {
      return List.of(PermissionAction.ADD);
    }
    if (format == RepositoryFormat.CONDA && "PUT".equalsIgnoreCase(method)) {
      return List.of(PermissionAction.ADD, PermissionAction.EDIT);
    }
    if (format == RepositoryFormat.CONAN && "PUT".equalsIgnoreCase(method)) {
      return List.of(PermissionAction.ADD, PermissionAction.EDIT);
    }
    if (format == RepositoryFormat.APT && "PUT".equalsIgnoreCase(method)) {
      return List.of(PermissionAction.ADD, PermissionAction.EDIT);
    }
    if (format == RepositoryFormat.ALPINE && "PUT".equalsIgnoreCase(method)) {
      return List.of(PermissionAction.ADD, PermissionAction.EDIT);
    }
    if (format == RepositoryFormat.R && "PUT".equalsIgnoreCase(method)) {
      return List.of(PermissionAction.ADD, PermissionAction.EDIT);
    }
    if (format == RepositoryFormat.HUGGINGFACE && "POST".equalsIgnoreCase(method)
        && path != null && path.startsWith("api/models/") && path.contains("/paths-info/")) {
      return List.of(PermissionAction.READ);
    }
    if (format == RepositoryFormat.SWIFT && "POST".equalsIgnoreCase(method)
        && "login".equals(path)) {
      return List.of(PermissionAction.READ);
    }
    if (format == RepositoryFormat.CARGO && isCargoYankRoute(method, path)) {
      return List.of(PermissionAction.EDIT);
    }
    return switch (method.toUpperCase()) {
      case "GET", "HEAD", "OPTIONS", "TRACE" -> List.of(PermissionAction.READ);
      case "POST", "PATCH", "MKCOL" -> List.of(PermissionAction.ADD);
      case "PUT" -> List.of(PermissionAction.EDIT);
      case "DELETE" -> List.of(PermissionAction.DELETE);
      default -> List.of(PermissionAction.ADMIN);
    };
  }

  private static boolean isCargoPublishRoute(String method, String path) {
    return "PUT".equalsIgnoreCase(method)
        && "api/v1/crates/new".equals(path);
  }

  private static boolean isPubPublishRoute(String method, String path) {
    PubPath parsed = PUB_PATH_PARSER.parse(path);
    if ("GET".equalsIgnoreCase(method)) {
      return parsed.kind() == PubPath.Kind.PUBLISH_INIT
          || parsed.kind() == PubPath.Kind.PUBLISH_FINALIZE;
    }
    return "POST".equalsIgnoreCase(method)
        && parsed.kind() == PubPath.Kind.PUBLISH_UPLOAD;
  }

  private static boolean isAnsibleImportTaskRoute(String method, String path) {
    return "GET".equalsIgnoreCase(method)
        && ANSIBLE_GALAXY_PATH_PARSER.parse(path).kind()
            == AnsibleGalaxyPath.Kind.IMPORT_TASK;
  }

  private static boolean isInvalidPubPublishRoute(RepositoryRecord repository, RepositoryRequest target) {
    return repository.format() == RepositoryFormat.PUB
        && repository.type() != RepositoryType.HOSTED
        && isPubPublishRoute(target.method(), target.path());
  }

  private static boolean isInvalidSwiftPublishRoute(
      RepositoryRecord repository, RepositoryRequest target) {
    return repository.format() == RepositoryFormat.SWIFT
        && repository.type() != RepositoryType.HOSTED
        && "PUT".equalsIgnoreCase(target.method());
  }

  private static boolean isInvalidAnsiblePublishRoute(
      RepositoryRecord repository, RepositoryRequest target) {
    return repository.format() == RepositoryFormat.ANSIBLEGALAXY
        && repository.type() != RepositoryType.HOSTED
        && ("PUT".equalsIgnoreCase(target.method())
            || "POST".equalsIgnoreCase(target.method()));
  }

  private static boolean isCargoYankRoute(String method, String path) {
    if (!path.startsWith("api/v1/crates/")) {
      return false;
    }
    return ("DELETE".equalsIgnoreCase(method) && path.endsWith("/yank"))
        || ("PUT".equalsIgnoreCase(method) && path.endsWith("/unyank"));
  }

  private static boolean isNpmAuditRoute(String method, String path) {
    return "POST".equalsIgnoreCase(method)
        && isNpmAuditPath(path);
  }

  private static boolean isNpmAuditPath(String path) {
    return "-/npm/v1/security/audits".equals(path)
        || "-/npm/v1/security/audits/quick".equals(path)
        || "-/npm/v1/security/advisories/bulk".equals(path);
  }

  private void challenge(
      HttpServletRequest request,
      HttpServletResponse response,
      RepositoryRecord repository,
      RepositoryRequest target) throws IOException {
    if (repository.format() == RepositoryFormat.CARGO) {
      response.setHeader(
          HttpHeaders.WWW_AUTHENTICATE,
          "Cargo login_url=\"" + quoteHeaderValue(cargoLoginUrl(request, target.repository())) + "\"");
    } else if (repository.format() == RepositoryFormat.PUB) {
      response.setHeader(
          HttpHeaders.WWW_AUTHENTICATE,
          "Bearer realm=\"pub\", message=\"Authentication required\"");
    } else if (repository.format() == RepositoryFormat.ANSIBLEGALAXY) {
      response.setHeader(
          HttpHeaders.WWW_AUTHENTICATE,
          "Bearer realm=\"ansiblegalaxy\", Basic realm=\"kkrepo\"");
    } else if (repository.format() == RepositoryFormat.CONAN) {
      response.setHeader(
          HttpHeaders.WWW_AUTHENTICATE,
          "Bearer realm=\"Conan API\", Basic realm=\"kkrepo\"");
    } else {
      response.setHeader(
          HttpHeaders.WWW_AUTHENTICATE, "Basic realm=\"" + quoteHeaderValue(basicRealm) + "\"");
    }
    if (repository.format() == RepositoryFormat.SWIFT) {
      swiftProblem(
          response,
          HttpServletResponse.SC_UNAUTHORIZED,
          "Unauthorized",
          "Authentication required");
      return;
    }
    if (repository.format() == RepositoryFormat.ANSIBLEGALAXY) {
      galaxyError(
          response,
          HttpServletResponse.SC_UNAUTHORIZED,
          "authentication_required",
          "Unauthorized",
          "Authentication required");
      return;
    }
    response.sendError(HttpServletResponse.SC_UNAUTHORIZED, "Authentication required");
  }

  private static boolean isSwiftLogin(
      RepositoryRecord repository, RepositoryRequest target) {
    return repository.format() == RepositoryFormat.SWIFT
        && "POST".equalsIgnoreCase(target.method())
        && "login".equals(target.path());
  }

  private static boolean isConanCredentialRoute(
      RepositoryRecord repository, RepositoryRequest target) {
    return repository.format() == RepositoryFormat.CONAN
        && ("v2/users/authenticate".equals(target.path())
            || "v2/users/check_credentials".equals(target.path()));
  }

  private static void swiftProblem(
      HttpServletResponse response, int status, String title, String detail) throws IOException {
    response.setStatus(status);
    response.setCharacterEncoding(StandardCharsets.UTF_8.name());
    response.setContentType("application/problem+json");
    response.setHeader("Content-Version", "1");
    response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
    response.getWriter().write("{\"type\":\"about:blank\",\"title\":\""
        + json(title) + "\",\"status\":" + status + ",\"detail\":\""
        + json(detail == null ? title : detail) + "\"}");
  }

  private static void galaxyError(
      HttpServletResponse response, int status, String code, String title, String detail)
      throws IOException {
    response.setStatus(status);
    response.setCharacterEncoding(StandardCharsets.UTF_8.name());
    response.setContentType("application/json");
    response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
    response.getWriter().write("{\"errors\":[{\"status\":\"" + status
        + "\",\"code\":\"" + json(code) + "\",\"title\":\"" + json(title)
        + "\",\"detail\":\"" + json(detail == null ? title : detail) + "\"}]}");
  }

  private static String json(String value) {
    StringBuilder escaped = new StringBuilder();
    for (int i = 0; i < value.length(); i++) {
      char character = value.charAt(i);
      switch (character) {
        case '\\' -> escaped.append("\\\\");
        case '"' -> escaped.append("\\\"");
        case '\n' -> escaped.append("\\n");
        case '\r' -> escaped.append("\\r");
        case '\t' -> escaped.append("\\t");
        default -> {
          if (character < 0x20) {
            escaped.append(String.format("\\u%04x", (int) character));
          } else {
            escaped.append(character);
          }
        }
      }
    }
    return escaped.toString();
  }

  private String cargoLoginUrl(HttpServletRequest request, String repository) {
    String contextPath = request.getContextPath();
    String path = (contextPath == null ? "" : contextPath) + RepositoryUrlPrefix.path(request) + repository + "/me";
    String baseUrl = forwardedHeaderPolicy.serverBaseUrl(request);
    return baseUrl.isBlank() ? path : baseUrl + path;
  }

  private String quoteHeaderValue(String value) {
    return value.replace("\\", "\\\\").replace("\"", "\\\"");
  }

  private static String decode(String value) {
    return UriPathDecoder.decodeSegment(value);
  }

  private record RepositoryRequest(
      String repository,
      String path,
      String method,
      List<PermissionAction> fixedActions,
      boolean npmTokenRoute,
      boolean componentUploadRoute,
      String stagingSessionKey) {
    private RepositoryRequest(
        String repository,
        String path,
        String method,
        List<PermissionAction> fixedActions,
        boolean npmTokenRoute,
        boolean componentUploadRoute) {
      this(repository, path, method, fixedActions, npmTokenRoute, componentUploadRoute, null);
    }

    private List<PermissionAction> actions(RepositoryFormat format) {
      return fixedActions == null ? actionsForRepository(method, path, format) : fixedActions;
    }

    private boolean readOnly(RepositoryFormat format) {
      return actions(format).stream()
          .allMatch(action -> action == PermissionAction.BROWSE || action == PermissionAction.READ);
    }

    private boolean repositoryBrowseRoute() {
      return fixedActions != null
          && fixedActions.size() == 1
          && fixedActions.get(0) == PermissionAction.BROWSE;
    }

    private RepositoryRequest withPath(String normalizedPath) {
      return new RepositoryRequest(
          repository, normalizedPath, method, fixedActions, npmTokenRoute, componentUploadRoute,
          stagingSessionKey);
    }
  }
}
