package com.github.klboke.kkrepo.server.docker;

import com.github.klboke.kkrepo.staging.StagingCredentialBinding;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.github.klboke.kkrepo.auth.AccessDecision;
import com.github.klboke.kkrepo.auth.AccessDecisionService;
import com.github.klboke.kkrepo.auth.PermissionAction;
import com.github.klboke.kkrepo.auth.PermissionSubject;
import com.github.klboke.kkrepo.auth.RepositoryPermission;
import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.persistence.jdbc.api.DockerAuthTokenDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.DockerRegistryDao;
import com.github.klboke.kkrepo.protocol.docker.DockerConstants;
import com.github.klboke.kkrepo.protocol.docker.DockerErrorCode;
import com.github.klboke.kkrepo.protocol.docker.DockerProtocolException;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntimeRegistry;
import com.github.klboke.kkrepo.server.security.AuthenticatedSubject;
import com.github.klboke.kkrepo.server.security.ForwardedHeaderPolicy;
import com.github.klboke.kkrepo.server.security.RepositorySessionAuthentication;
import com.github.klboke.kkrepo.server.runtime.RepositoryRequestAttributes;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpHeaders;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

class DockerAuthFilterTest {
  private AuthenticatedSubject subject;
  private PermissionSubject permissionSubject;
  private DockerAuthService authService;
  private RepositoryRuntimeRegistry registry;
  private AccessDecisionService accessDecisionService;
  private ForwardedHeaderPolicy forwardedHeaderPolicy;

  @BeforeEach
  void setUp() {
    permissionSubject =
        new PermissionSubject("Local", "admin", Set.of("nx-admin", "nx-anonymous"), "docker-token");
    subject = new AuthenticatedSubject(
        "Local",
        "admin",
        "local",
        null,
        permissionSubject);
    authService = mock(DockerAuthService.class);
    registry = mock(RepositoryRuntimeRegistry.class);
    accessDecisionService = mock(AccessDecisionService.class);
    forwardedHeaderPolicy = new ForwardedHeaderPolicy("");
  }

  @Test
  void baseProbeChallengesWithBearerRealmAndNoRepositoryScope() throws Exception {
    when(authService.challenge(
        "http://127.0.0.1:18090/service/rest/v1/docker/token",
        "127.0.0.1:18090"))
        .thenReturn("Bearer realm=\"http://127.0.0.1:18090/service/rest/v1/docker/token\","
            + "service=\"127.0.0.1:18090\"");
    RepositorySessionAuthentication authenticationService = mock(RepositorySessionAuthentication.class);
    DockerAuthFilter filter = new DockerAuthFilter(
        registry,
        authService,
        authenticationService,
        accessDecisionService,
        forwardedHeaderPolicy);
    MockHttpServletRequest request = new MockHttpServletRequest("GET", "/v2/");
    request.setScheme("http");
    request.setServerName("127.0.0.1");
    request.setServerPort(18090);
    MockHttpServletResponse response = new MockHttpServletResponse();

    filter.doFilter(request, response, new MockFilterChain());

    assertUnauthorizedJson(response);
    assertEquals(DockerConstants.API_VERSION, response.getHeader(DockerConstants.API_VERSION_HEADER));
    assertEquals(
        "Bearer realm=\"http://127.0.0.1:18090/service/rest/v1/docker/token\","
            + "service=\"127.0.0.1:18090\"",
        response.getHeader(HttpHeaders.WWW_AUTHENTICATE));
    verify(authenticationService).authenticate(request);
  }

  @ParameterizedTest
  @CsvSource({
      "10.0.0.1, 10.0.0.1",
      "10.0.0.0/16, 10.0.12.34",
      "10.0.0.0/16, 10.0.200.99",
      "2001:db8::/32, 2001:db8:1234::1"
  })
  void trustedForwardedHeadersDefinePublicBearerChallenge(String trustedProxies, String remote) throws Exception {
    when(authService.challenge(
        "https://registry.example.com/service/rest/v1/docker/token",
        "registry.example.com"))
        .thenCallRealMethod();
    RepositorySessionAuthentication authenticationService = mock(RepositorySessionAuthentication.class);
    DockerAuthFilter filter = new DockerAuthFilter(
        registry,
        authService,
        authenticationService,
        accessDecisionService,
        new ForwardedHeaderPolicy(trustedProxies));
    MockHttpServletRequest request = new MockHttpServletRequest("GET", "/v2/");
    request.setScheme("http");
    request.setServerName("kkrepo.internal");
    request.setServerPort(8080);
    request.setRemoteAddr(remote);
    request.addHeader("X-Forwarded-Proto", "https");
    request.addHeader("X-Forwarded-Host", "registry.example.com");
    request.addHeader("X-Forwarded-Port", "443");
    MockHttpServletResponse response = new MockHttpServletResponse();

    filter.doFilter(request, response, new MockFilterChain());

    assertEquals(401, response.getStatus());
    assertEquals(
        "Bearer realm=\"https://registry.example.com/service/rest/v1/docker/token\","
            + "service=\"registry.example.com\"",
        response.getHeader(HttpHeaders.WWW_AUTHENTICATE));
  }

  @ParameterizedTest
  @CsvSource({
      "80, false, , registry.example.com",
      "8082, false, , registry.example.com",
      "80, true, , registry.example.com",
      "8082, true, , registry.example.com",
      "8443, false, registry.example.com:8443, registry.example.com:8443"
  })
  void httpsConnectorChallengeDoesNotRequireForwardedPort(
      int backendPort, boolean forwardedHost, String originalHost, String expectedAuthority)
      throws Exception {
    when(authService.challenge(
        "https://" + expectedAuthority + "/service/rest/v1/docker/token", expectedAuthority))
        .thenCallRealMethod();
    var filter = new DockerAuthFilter(registry, authService,
        mock(RepositorySessionAuthentication.class), accessDecisionService,
        new ForwardedHeaderPolicy("10.0.0.1"));
    var request = new MockHttpServletRequest("GET", "/v2/");
    request.setAttribute(DockerConnectorConfiguration.CONNECTOR_REPOSITORY_ATTRIBUTE, "docker-hosted");
    request.setScheme("http");
    request.setServerName("registry.example.com");
    request.setServerPort(backendPort);
    request.setRemoteAddr("10.0.0.1");
    if (originalHost != null) request.addHeader("Host", originalHost);
    request.addHeader("X-Forwarded-Proto", "https");
    if (forwardedHost) request.addHeader("X-Forwarded-Host", "registry.example.com");
    var response = new MockHttpServletResponse();

    filter.doFilter(request, response, new MockFilterChain());

    assertEquals(401, response.getStatus());
    assertEquals("Bearer realm=\"https://" + expectedAuthority + "/service/rest/v1/docker/token\","
        + "service=\"" + expectedAuthority + "\"", response.getHeader(HttpHeaders.WWW_AUTHENTICATE));
    assertEquals(DockerConstants.API_VERSION, response.getHeader(DockerConstants.API_VERSION_HEADER));
  }

  @ParameterizedTest
  @CsvSource({"10.0.0.1", "10.0.0.0/16", "2001:db8::/32"})
  void untrustedForwardedHeadersCannotOverrideBearerChallenge(String trustedProxies) throws Exception {
    when(authService.challenge(
        "http://kkrepo.internal:8080/service/rest/v1/docker/token",
        "kkrepo.internal:8080"))
        .thenReturn("internal-challenge");
    RepositorySessionAuthentication authenticationService = mock(RepositorySessionAuthentication.class);
    DockerAuthFilter filter = new DockerAuthFilter(
        registry,
        authService,
        authenticationService,
        accessDecisionService,
        new ForwardedHeaderPolicy(trustedProxies));
    MockHttpServletRequest request = new MockHttpServletRequest("GET", "/v2/");
    request.setScheme("http");
    request.setServerName("kkrepo.internal");
    request.setServerPort(8080);
    request.setRemoteAddr("203.0.113.10");
    request.addHeader("X-Forwarded-For", "10.0.12.34");
    request.addHeader("X-Forwarded-Proto", "https");
    request.addHeader("X-Forwarded-Host", "attacker.example.com");
    request.addHeader("X-Forwarded-Port", "443");
    MockHttpServletResponse response = new MockHttpServletResponse();

    filter.doFilter(request, response, new MockFilterChain());

    assertEquals(401, response.getStatus());
    assertEquals("internal-challenge", response.getHeader(HttpHeaders.WWW_AUTHENTICATE));
  }

  @Test
  void baseProbeAcceptsValidBearerTokenWithoutRepositoryScope() throws Exception {
    when(authService.authenticateBearer(any(), eq("base-token"))).thenReturn(Optional.of(subject));
    DockerAuthFilter filter = new DockerAuthFilter(
        registry,
        authService,
        mock(RepositorySessionAuthentication.class),
        accessDecisionService,
        forwardedHeaderPolicy);
    MockHttpServletRequest request = new MockHttpServletRequest("GET", "/v2/");
    request.addHeader(HttpHeaders.AUTHORIZATION, "Bearer base-token");
    MockHttpServletResponse response = new MockHttpServletResponse();

    filter.doFilter(request, response, new MockFilterChain());

    assertEquals(200, response.getStatus());
    assertEquals(subject, request.getAttribute(AuthenticatedSubject.REQUEST_ATTRIBUTE));
    verify(accessDecisionService, never()).decide(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any());
  }

  @ParameterizedTest
  @CsvSource({
      "GET, /v2/, ''",
      "GET, /v2/_catalog, registry:catalog:*",
      "HEAD, /v2/library/alpine/manifests/latest, repository:library/alpine:pull"
  })
  void rejectedBearerSignalsRefreshAndPreservesConnectorScope(
      String method, String path, String scope) throws Exception {
    when(registry.resolve("mirror")).thenReturn(Optional.of(dockerProxy("mirror")));
    var authentication = mock(RepositorySessionAuthentication.class);
    var service = new DockerAuthService(mock(DockerAuthTokenDao.class), mock(DockerRegistryDao.class),
        authentication, accessDecisionService, 900);
    var filter = new DockerAuthFilter(registry, service, authentication, accessDecisionService, forwardedHeaderPolicy);
    var request = new MockHttpServletRequest(method, path);
    request.setServerName("registry.example.com");
    request.setServerPort(5001);
    request.setAttribute(DockerConnectorConfiguration.CONNECTOR_REPOSITORY_ATTRIBUTE, "mirror");
    request.addHeader(HttpHeaders.AUTHORIZATION, "Bearer expired");
    when(authentication.hasPresentedCredentials(request)).thenReturn(true);
    var response = new MockHttpServletResponse();

    filter.doFilter(request, response, new MockFilterChain());

    assertUnauthorizedJson(response);
    assertEquals(DockerConstants.API_VERSION, response.getHeader(DockerConstants.API_VERSION_HEADER));
    assertEquals("Bearer realm=\"http://registry.example.com:5001/service/rest/v1/docker/token\","
        + "service=\"registry.example.com:5001\""
        + (scope.isEmpty() ? "" : ",scope=\"" + scope + "\"")
        + ",error=\"invalid_token\"", response.getHeader(HttpHeaders.WWW_AUTHENTICATE));
    verify(authentication, never()).authenticateAnonymous(any());
  }

  @Test
  void bearerTokenScopeFailureReturnsDockerChallengeInsteadOfEscapingAsServerError() throws Exception {
    RepositoryRuntime runtime = dockerProxy("docker-live-proxy");
    when(registry.resolve("docker-live-proxy")).thenReturn(Optional.of(runtime));
    when(authService.authenticateBearer(
        any(), anyString(), anyLong(), anyString(), anyString(), anyString(), any()))
        .thenThrow(new DockerProtocolException(DockerErrorCode.DENIED, "token scope does not allow pull", 403));
    when(authService.challenge(
        "http://127.0.0.1:18090/service/rest/v1/docker/token",
        "127.0.0.1:18090",
        "docker-live-proxy",
        "library/alpine",
        "pull"))
        .thenReturn("Bearer realm=\"http://127.0.0.1:18090/service/rest/v1/docker/token\","
            + "service=\"127.0.0.1:18090\",scope=\"repository:docker-live-proxy/library/alpine:pull\"");
    RepositorySessionAuthentication authenticationService = mock(RepositorySessionAuthentication.class);
    DockerAuthFilter filter = new DockerAuthFilter(
        registry, authService, authenticationService, accessDecisionService, forwardedHeaderPolicy);
    MockHttpServletRequest request =
        new MockHttpServletRequest("GET", "/v2/docker-live-proxy/library/alpine/manifests/latest");
    request.setScheme("http");
    request.setServerName("127.0.0.1");
    request.setServerPort(18090);
    request.addHeader(HttpHeaders.AUTHORIZATION, "Bearer wrong-scope");
    MockHttpServletResponse response = new MockHttpServletResponse();

    filter.doFilter(request, response, new MockFilterChain());

    assertUnauthorizedJson(response);
    assertEquals(DockerConstants.API_VERSION, response.getHeader(DockerConstants.API_VERSION_HEADER));
    assertEquals(
        "Bearer realm=\"http://127.0.0.1:18090/service/rest/v1/docker/token\","
            + "service=\"127.0.0.1:18090\",scope=\"repository:docker-live-proxy/library/alpine:pull\"",
        response.getHeader(HttpHeaders.WWW_AUTHENTICATE));
    verify(authenticationService, never()).authenticate(request);
  }

  @Test
  void connectorRouteChallengeUsesMappedRepositoryInTokenScope() throws Exception {
    RepositoryRuntime runtime = dockerProxy("docker-hosted");
    when(registry.resolve("docker-hosted")).thenReturn(Optional.of(runtime));
    when(authService.challenge(
        "http://127.0.0.1:18180/service/rest/v1/docker/token",
        "127.0.0.1:18180",
        "codex/alpine",
        null,
        "pull"))
        .thenReturn("Bearer realm=\"http://127.0.0.1:18180/service/rest/v1/docker/token\","
            + "service=\"127.0.0.1:18180\",scope=\"repository:codex/alpine:pull\"");
    DockerAuthFilter filter = new DockerAuthFilter(
        registry, authService, mock(RepositorySessionAuthentication.class), accessDecisionService,
        forwardedHeaderPolicy);
    MockHttpServletRequest request =
        new MockHttpServletRequest("GET", "/v2/codex/alpine/manifests/latest");
    request.setScheme("http");
    request.setServerName("127.0.0.1");
    request.setServerPort(18180);
    request.setAttribute(DockerConnectorConfiguration.CONNECTOR_REPOSITORY_ATTRIBUTE, "docker-hosted");
    MockHttpServletResponse response = new MockHttpServletResponse();

    filter.doFilter(request, response, new MockFilterChain());

    assertEquals(401, response.getStatus());
    assertEquals(
        "Bearer realm=\"http://127.0.0.1:18180/service/rest/v1/docker/token\","
            + "service=\"127.0.0.1:18180\",scope=\"repository:codex/alpine:pull\"",
        response.getHeader(HttpHeaders.WWW_AUTHENTICATE));
  }

  @Test
  void validBearerTokenContinuesToPermissionCheckAndFilterChain() throws Exception {
    RepositoryRuntime runtime = dockerProxy("docker-live-proxy");
    when(registry.resolve("docker-live-proxy")).thenReturn(Optional.of(runtime));
    when(authService.authenticateBearer(
        any(), eq("valid-token"),
        eq(runtime.id()),
        eq("docker-live-proxy"),
        eq("library/alpine"),
        eq("pull"),
        any()))
        .thenReturn(userBearer(subject));
    when(accessDecisionService.decide(org.mockito.ArgumentMatchers.eq(subject.permissionSubject()), org.mockito.ArgumentMatchers.any()))
        .thenReturn(AccessDecision.allow());
    DockerAuthFilter filter = new DockerAuthFilter(
        registry, authService, mock(RepositorySessionAuthentication.class), accessDecisionService,
        forwardedHeaderPolicy);
    MockHttpServletRequest request =
        new MockHttpServletRequest("GET", "/v2/docker-live-proxy/library/alpine/manifests/latest");
    request.addHeader(HttpHeaders.AUTHORIZATION, "Bearer valid-token");
    MockHttpServletResponse response = new MockHttpServletResponse();
    MockFilterChain chain = new MockFilterChain();

    filter.doFilter(request, response, chain);

    assertEquals(subject, request.getAttribute(AuthenticatedSubject.REQUEST_ATTRIBUTE));
    assertEquals(200, response.getStatus());
  }

  @Test
  void scannerNamedUserSourceStillRequiresRepositoryPermission() throws Exception {
    RepositoryRuntime runtime = dockerProxy("docker-live-proxy");
    when(registry.resolve("docker-live-proxy")).thenReturn(Optional.of(runtime));
    PermissionSubject realmPermissions = new PermissionSubject(
        DockerAuthService.SCANNER_SUBJECT_SOURCE, "alice", Set.of(), "ordinary-token");
    AuthenticatedSubject realmUser = new AuthenticatedSubject(
        DockerAuthService.SCANNER_SUBJECT_SOURCE,
        "alice",
        "realm-1",
        null,
        realmPermissions);
    when(authService.authenticateBearer(
        any(), eq("ordinary-token"),
        eq(runtime.id()),
        eq("docker-live-proxy"),
        eq("library/alpine"),
        eq("pull"),
        any()))
        .thenReturn(userBearer(realmUser));
    when(accessDecisionService.decide(
        org.mockito.ArgumentMatchers.eq(realmPermissions),
        org.mockito.ArgumentMatchers.any()))
        .thenReturn(AccessDecision.deny("missing read"));
    DockerAuthFilter filter = new DockerAuthFilter(
        registry, authService, mock(RepositorySessionAuthentication.class), accessDecisionService,
        forwardedHeaderPolicy);
    MockHttpServletRequest request =
        new MockHttpServletRequest("GET", "/v2/docker-live-proxy/library/alpine/manifests/latest");
    request.addHeader(HttpHeaders.AUTHORIZATION, "Bearer ordinary-token");
    MockHttpServletResponse response = new MockHttpServletResponse();

    filter.doFilter(request, response, new MockFilterChain());

    assertEquals(401, response.getStatus());
    verify(accessDecisionService).decide(
        org.mockito.ArgumentMatchers.eq(realmPermissions),
        org.mockito.ArgumentMatchers.any());
  }

  @Test
  void internalScannerGrantCarriesTheTrustedPolicyBypassMarker() throws Exception {
    RepositoryRuntime runtime = dockerProxy("docker-live-proxy");
    when(registry.resolve("docker-live-proxy")).thenReturn(Optional.of(runtime));
    when(authService.authenticateBearer(
        any(), eq("scanner-token"),
        eq(runtime.id()),
        eq("docker-live-proxy"),
        eq("library/alpine"),
        eq("pull"),
        any()))
        .thenReturn(Optional.of(
            new DockerAuthService.BearerAuthentication(subject, true)));
    DockerAuthFilter filter = new DockerAuthFilter(
        registry, authService, mock(RepositorySessionAuthentication.class), accessDecisionService,
        forwardedHeaderPolicy);
    MockHttpServletRequest request =
        new MockHttpServletRequest("GET", "/v2/docker-live-proxy/library/alpine/manifests/latest");
    request.addHeader(HttpHeaders.AUTHORIZATION, "Bearer scanner-token");
    MockHttpServletResponse response = new MockHttpServletResponse();

    filter.doFilter(request, response, new MockFilterChain());

    assertEquals(200, response.getStatus());
    assertEquals(runtime.id(), request.getAttribute(RepositoryRequestAttributes.ENTRY_REPOSITORY_ID));
    assertEquals(true, request.getAttribute(RepositoryRequestAttributes.INTERNAL_SCANNER_REQUEST));
    verify(
        accessDecisionService,
        never()).decide(
            org.mockito.ArgumentMatchers.any(),
            org.mockito.ArgumentMatchers.any());
  }

  @Test
  void bearerSubjectRolesAreUsedForRepositoryPermissionCheck() throws Exception {
    RepositoryRuntime runtime = dockerProxy("docker-live-proxy");
    when(registry.resolve("docker-live-proxy")).thenReturn(Optional.of(runtime));
    when(authService.authenticateBearer(
        any(), eq("valid-token"),
        eq(runtime.id()),
        eq("docker-live-proxy"),
        eq("library/alpine"),
        eq("push"),
        any()))
        .thenReturn(userBearer(subject));
    when(accessDecisionService.decide(
        org.mockito.ArgumentMatchers.eq(permissionSubject),
        org.mockito.ArgumentMatchers.any()))
        .thenReturn(AccessDecision.allow());
    DockerAuthFilter filter = new DockerAuthFilter(
        registry, authService, mock(RepositorySessionAuthentication.class), accessDecisionService,
        forwardedHeaderPolicy);
    MockHttpServletRequest request =
        new MockHttpServletRequest("POST", "/v2/docker-live-proxy/library/alpine/blobs/uploads/");
    request.addHeader(HttpHeaders.AUTHORIZATION, "Bearer valid-token");
    MockHttpServletResponse response = new MockHttpServletResponse();
    MockFilterChain chain = new MockFilterChain();

    filter.doFilter(request, response, chain);

    assertEquals(subject, request.getAttribute(AuthenticatedSubject.REQUEST_ATTRIBUTE));
    assertEquals(200, response.getStatus());
    verify(accessDecisionService).decide(
        org.mockito.ArgumentMatchers.eq(permissionSubject),
        org.mockito.ArgumentMatchers.any());
  }

  @Test
  void blobUploadStartRequiresAddPermission() throws Exception {
    RepositoryRuntime runtime = dockerProxy("docker-live-proxy");
    when(registry.resolve("docker-live-proxy")).thenReturn(Optional.of(runtime));
    when(authService.authenticateBearer(
        any(), eq("valid-token"),
        eq(runtime.id()),
        eq("docker-live-proxy"),
        eq("library/alpine"),
        eq("push"),
        any()))
        .thenReturn(userBearer(subject));
    when(accessDecisionService.decide(org.mockito.ArgumentMatchers.eq(permissionSubject), org.mockito.ArgumentMatchers.any()))
        .thenReturn(AccessDecision.allow());
    DockerAuthFilter filter = new DockerAuthFilter(
        registry, authService, mock(RepositorySessionAuthentication.class), accessDecisionService,
        forwardedHeaderPolicy);
    MockHttpServletRequest request =
        new MockHttpServletRequest("POST", "/v2/docker-live-proxy/library/alpine/blobs/uploads/");
    request.addHeader(HttpHeaders.AUTHORIZATION, "Bearer valid-token");
    MockHttpServletResponse response = new MockHttpServletResponse();

    filter.doFilter(request, response, new MockFilterChain());

    RepositoryPermission permission = capturedPermission();
    assertEquals(PermissionAction.ADD, permission.action());
    assertEquals("library/alpine", permission.pathPattern());
  }

  @Test
  void manifestPutRequiresEditPermission() throws Exception {
    RepositoryRuntime runtime = dockerProxy("docker-live-proxy");
    when(registry.resolve("docker-live-proxy")).thenReturn(Optional.of(runtime));
    when(authService.authenticateBearer(
        any(), eq("valid-token"),
        eq(runtime.id()),
        eq("docker-live-proxy"),
        eq("library/alpine"),
        eq("push"),
        any()))
        .thenReturn(userBearer(subject));
    when(accessDecisionService.decide(org.mockito.ArgumentMatchers.eq(permissionSubject), org.mockito.ArgumentMatchers.any()))
        .thenReturn(AccessDecision.allow());
    DockerAuthFilter filter = new DockerAuthFilter(
        registry, authService, mock(RepositorySessionAuthentication.class), accessDecisionService,
        forwardedHeaderPolicy);
    MockHttpServletRequest request =
        new MockHttpServletRequest("PUT", "/v2/docker-live-proxy/library/alpine/manifests/latest");
    request.addHeader(HttpHeaders.AUTHORIZATION, "Bearer valid-token");
    MockHttpServletResponse response = new MockHttpServletResponse();

    filter.doFilter(request, response, new MockFilterChain());

    RepositoryPermission permission = capturedPermission();
    assertEquals(PermissionAction.EDIT, permission.action());
    assertEquals("library/alpine", permission.pathPattern());
  }

  @Test
  void catalogRequiresRepositoryReadPermission() throws Exception {
    RepositoryRuntime runtime = dockerProxy("docker-live-proxy");
    when(registry.resolve("docker-live-proxy")).thenReturn(Optional.of(runtime));
    when(authService.authenticateBearer(
        any(), eq("valid-token"),
        eq(runtime.id()),
        eq("docker-live-proxy"),
        eq(null),
        eq("catalog"),
        any()))
        .thenReturn(userBearer(subject));
    when(accessDecisionService.decide(org.mockito.ArgumentMatchers.eq(permissionSubject), org.mockito.ArgumentMatchers.any()))
        .thenReturn(AccessDecision.allow());
    DockerAuthFilter filter = new DockerAuthFilter(
        registry, authService, mock(RepositorySessionAuthentication.class), accessDecisionService,
        forwardedHeaderPolicy);
    MockHttpServletRequest request =
        new MockHttpServletRequest("GET", "/v2/docker-live-proxy/_catalog");
    request.addHeader(HttpHeaders.AUTHORIZATION, "Bearer valid-token");
    MockHttpServletResponse response = new MockHttpServletResponse();

    filter.doFilter(request, response, new MockFilterChain());

    RepositoryPermission permission = capturedPermission();
    assertEquals(PermissionAction.READ, permission.action());
    assertEquals(null, permission.pathPattern());
  }

  @ParameterizedTest
  @CsvSource({"false, basic", "true, basic", "false, anonymous", "true, anonymous",
      "false, bearer", "true, bearer"})
  void catalogReadIsCheckedAgainstTheTargetRepository(boolean connector, String credential) throws Exception {
    RepositoryRuntime runtime = dockerProxy("docker-live-proxy");
    when(registry.resolve("docker-live-proxy")).thenReturn(Optional.of(runtime));
    RepositorySessionAuthentication authentication = mock(RepositorySessionAuthentication.class);
    when(accessDecisionService.decide(eq(permissionSubject), any())).thenAnswer(invocation -> {
      RepositoryPermission permission = invocation.getArgument(1);
      return permission.repository().equals("docker-live-proxy") && permission.action() == PermissionAction.READ
          ? AccessDecision.allow() : AccessDecision.deny("missing read");
    });
    MockHttpServletRequest request = new MockHttpServletRequest("GET",
        connector ? "/v2/_catalog" : "/v2/docker-live-proxy/_catalog");
    if (connector) {
      request.setAttribute(DockerConnectorConfiguration.CONNECTOR_REPOSITORY_ATTRIBUTE, "docker-live-proxy");
    }
    if (credential.equals("anonymous")) {
      when(authentication.authenticateAnonymous(any())).thenReturn(Optional.of(subject));
    } else if (credential.equals("basic")) {
      request.addHeader(HttpHeaders.AUTHORIZATION, "Basic credentials");
      when(authentication.authenticate(request)).thenReturn(Optional.of(subject));
    } else {
      request.addHeader(HttpHeaders.AUTHORIZATION, "Bearer catalog-token");
      when(authService.authenticateBearer(any(), eq("catalog-token"), eq(runtime.id()),
          eq("docker-live-proxy"), eq(null), eq("catalog"), any())).thenReturn(userBearer(subject));
    }
    DockerAuthFilter filter = new DockerAuthFilter(
        registry, authService, authentication, accessDecisionService, forwardedHeaderPolicy);
    MockHttpServletResponse response = new MockHttpServletResponse();
    MockFilterChain chain = new MockFilterChain();

    filter.doFilter(request, response, chain);

    assertEquals(200, response.getStatus());
    assertEquals(request, chain.getRequest());
    assertEquals(new RepositoryPermission("docker-live-proxy", RepositoryFormat.DOCKER, null,
        PermissionAction.READ), capturedPermission());
    assertEquals(subject, request.getAttribute(AuthenticatedSubject.REQUEST_ATTRIBUTE));
  }

  @ParameterizedTest
  @CsvSource({"Basic invalid, false", "Bearer invalid, true"})
  void invalidCatalogCredentialsCannotFallBackToAnonymous(String credential, boolean invalidToken) throws Exception {
    when(registry.resolve("docker-live-proxy")).thenReturn(Optional.of(dockerProxy("docker-live-proxy")));
    when(authService.registryCatalogChallenge(anyString(), anyString())).thenReturn("catalog-challenge");
    RepositorySessionAuthentication authentication = mock(RepositorySessionAuthentication.class);
    MockHttpServletRequest request = new MockHttpServletRequest("GET", "/v2/docker-live-proxy/_catalog");
    request.addHeader(HttpHeaders.AUTHORIZATION, credential);
    when(authentication.hasPresentedCredentials(request)).thenReturn(true);
    DockerAuthFilter filter = new DockerAuthFilter(
        registry, authService, authentication, accessDecisionService, forwardedHeaderPolicy);
    MockHttpServletResponse response = new MockHttpServletResponse();
    MockFilterChain chain = new MockFilterChain();

    filter.doFilter(request, response, chain);

    assertEquals(401, response.getStatus());
    assertEquals(null, chain.getRequest());
    verify(authentication, never()).authenticateAnonymous(any());
    assertUnauthorizedJson(response);
    assertEquals("catalog-challenge" + (invalidToken ? ",error=\"invalid_token\"" : ""),
        response.getHeader(HttpHeaders.WWW_AUTHENTICATE));
  }

  @Test
  void catalogBearerStillRequiresCurrentReadPermission() throws Exception {
    RepositoryRuntime runtime = dockerProxy("docker-live-proxy");
    when(registry.resolve("docker-live-proxy")).thenReturn(Optional.of(runtime));
    when(authService.authenticateBearer(any(), eq("catalog-token"), eq(runtime.id()), eq("docker-live-proxy"),
        eq(null), eq("catalog"), any())).thenReturn(userBearer(subject));
    when(accessDecisionService.decide(eq(permissionSubject), any())).thenReturn(AccessDecision.deny("no read"));
    when(authService.registryCatalogChallenge(anyString(), anyString())).thenReturn("catalog-challenge");
    MockHttpServletRequest request = new MockHttpServletRequest("GET", "/v2/docker-live-proxy/_catalog");
    request.addHeader(HttpHeaders.AUTHORIZATION, "Bearer catalog-token");
    MockHttpServletResponse response = new MockHttpServletResponse();
    MockFilterChain chain = new MockFilterChain();
    new DockerAuthFilter(registry, authService, mock(RepositorySessionAuthentication.class),
        accessDecisionService, forwardedHeaderPolicy).doFilter(request, response, chain);

    assertEquals(null, chain.getRequest());
    assertUnauthorizedJson(response);
    assertEquals("catalog-challenge", response.getHeader(HttpHeaders.WWW_AUTHENTICATE));
  }

  @Test
  void aStagingBearerRestoredAfterRevocationBindsItsSessionOnAManifestPush() throws Exception {
    RepositoryRuntime runtime = dockerProxy("docker-live-proxy");
    when(registry.resolve("docker-live-proxy")).thenReturn(Optional.of(runtime));
    AuthenticatedSubject stagingBearer = new AuthenticatedSubject(
        "Local", "alice", "local", 9L, permissionSubject, Boolean.TRUE, "7", null);
    when(authService.authenticateBearer(
        any(),
        eq("staging-bearer"),
        eq(runtime.id()),
        eq("docker-live-proxy"),
        eq("library/alpine"),
        eq("push"),
        any()))
        .thenReturn(Optional.of(
            new DockerAuthService.BearerAuthentication(stagingBearer, false)));
    when(accessDecisionService.decide(any(), any())).thenReturn(AccessDecision.allow());
    com.github.klboke.kkrepo.persistence.jdbc.api.SecurityDao securityDao =
        mock(com.github.klboke.kkrepo.persistence.jdbc.api.SecurityDao.class);
    DockerAuthFilter filter = new DockerAuthFilter(
        registry, authService, mock(RepositorySessionAuthentication.class), accessDecisionService,
        forwardedHeaderPolicy);
    filter.setStagingCredentialService(
        new com.github.klboke.kkrepo.staging.StagingCredentialBinding() {
          @Override
          public void bind(
              jakarta.servlet.http.HttpServletRequest request,
              com.github.klboke.kkrepo.server.security.AuthenticatedSubject subject) {
            request.setAttribute(SESSION_ATTRIBUTE, "7");
          }
        });
    MockHttpServletRequest request = new MockHttpServletRequest(
        "PUT", "/v2/docker-live-proxy/library/alpine/manifests/latest");
    request.addHeader(HttpHeaders.AUTHORIZATION, "Bearer staging-bearer");
    MockHttpServletResponse response = new MockHttpServletResponse();
    MockFilterChain chain = new MockFilterChain();

    filter.doFilter(request, response, chain);

    // Even though the staging API key no longer exists, the bearer keeps the session binding, so
    // the manifest PUT is routed to staging instead of the live repository.
    assertEquals(
        "7",
        request.getAttribute(
            com.github.klboke.kkrepo.staging.StagingCredentialBinding.SESSION_ATTRIBUTE));
    org.mockito.Mockito.verifyNoInteractions(securityDao);
    assertEquals(200, response.getStatus());
  }

  private static void assertUnauthorizedJson(MockHttpServletResponse response) throws Exception {
    assertEquals(401, response.getStatus());
    assertEquals("application/json", response.getContentType());
    assertEquals(null, response.getErrorMessage());
    var error = new com.fasterxml.jackson.databind.ObjectMapper().readTree(response.getContentAsByteArray());
    assertEquals("UNAUTHORIZED", error.path("errors").get(0).path("code").asText());
  }

  @Test
  void catalogChallengeUsesRegistryScope() throws Exception {
    RepositoryRuntime runtime = dockerProxy("docker-live-proxy");
    when(registry.resolve("docker-live-proxy")).thenReturn(Optional.of(runtime));
    when(authService.registryCatalogChallenge(
        "http://127.0.0.1:18090/service/rest/v1/docker/token",
        "127.0.0.1:18090"))
        .thenReturn("Bearer realm=\"http://127.0.0.1:18090/service/rest/v1/docker/token\","
            + "service=\"127.0.0.1:18090\",scope=\"registry:catalog:*\"");
    DockerAuthFilter filter = new DockerAuthFilter(
        registry, authService, mock(RepositorySessionAuthentication.class), accessDecisionService,
        forwardedHeaderPolicy);
    MockHttpServletRequest request =
        new MockHttpServletRequest("GET", "/v2/docker-live-proxy/_catalog");
    request.setScheme("http");
    request.setServerName("127.0.0.1");
    request.setServerPort(18090);
    MockHttpServletResponse response = new MockHttpServletResponse();

    filter.doFilter(request, response, new MockFilterChain());

    assertUnauthorizedJson(response);
    assertEquals(DockerConstants.API_VERSION, response.getHeader(DockerConstants.API_VERSION_HEADER));
    assertEquals(
        "Bearer realm=\"http://127.0.0.1:18090/service/rest/v1/docker/token\","
            + "service=\"127.0.0.1:18090\",scope=\"registry:catalog:*\"",
        response.getHeader(HttpHeaders.WWW_AUTHENTICATE));
  }

  @Test
  void dockerTokenScopeRequiresExactImageNameMatch() {
    Map<String, Object> stored = Map.of(
        "scopes",
        List.of(new DockerAuthService.Scope(
            "docker-hosted",
            "team/app",
            List.of("pull")).toMap()));

    assertEquals(true, DockerAuthService.scopeAllows(stored, "docker-hosted", "team/app", "pull"));
    assertEquals(false, DockerAuthService.scopeAllows(stored, "docker-hosted", "team/application", "pull"));
    assertEquals(false, DockerAuthService.scopeAllows(stored, "docker-hosted", "team/app/sub", "pull"));
  }

  @Test
  void dockerTokenScopeAllowsRegistryCatalogScope() {
    Map<String, Object> stored = Map.of(
        "scopes",
        List.of(new DockerAuthService.Scope(
            "",
            "",
            List.of("catalog")).toMap()));

    assertEquals(true, DockerAuthService.scopeAllows(stored, "docker-hosted", null, "catalog"));
    assertEquals(true, DockerAuthService.scopeAllows(stored, "docker-proxy", null, "catalog"));
    assertEquals(false, DockerAuthService.scopeAllows(stored, "docker-hosted", "team/app", "pull"));
  }


  private RepositoryPermission capturedPermission() {
    ArgumentCaptor<RepositoryPermission> captor = ArgumentCaptor.forClass(RepositoryPermission.class);
    verify(accessDecisionService).decide(org.mockito.ArgumentMatchers.eq(permissionSubject), captor.capture());
    return captor.getValue();
  }

  private static Optional<DockerAuthService.BearerAuthentication> userBearer(
      AuthenticatedSubject subject) {
    return Optional.of(new DockerAuthService.BearerAuthentication(subject, false));
  }

  private static RepositoryRuntime dockerProxy(String name) {
    return new RepositoryRuntime(
        65L,
        name,
        RepositoryFormat.DOCKER,
        RepositoryType.PROXY,
        "docker-proxy",
        true,
        1L,
        "ALLOW",
        null,
        null,
        true,
        "https://registry-1.docker.io/",
        1440,
        1440,
        true,
        null,
        List.of());
  }
}
