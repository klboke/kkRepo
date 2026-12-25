package com.github.klboke.kkrepo.server.security;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.klboke.kkrepo.auth.AccessDecision;
import com.github.klboke.kkrepo.auth.PermissionAction;
import com.github.klboke.kkrepo.auth.PermissionSubject;
import com.github.klboke.kkrepo.auth.RepositoryPermission;
import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.persistence.jdbc.api.RepositoryDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.TerraformRegistryDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.AssetRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.RepositoryRecord;
import com.github.klboke.kkrepo.server.RepositoryProtocolController;
import com.github.klboke.kkrepo.server.RepositoryProtocolControllerTestSupport;
import com.github.klboke.kkrepo.server.goartifact.GoPath;
import com.github.klboke.kkrepo.server.pypi.PypiHostedService;
import com.github.klboke.kkrepo.server.routing.RepositoryProtocolDispatcher;
import com.github.klboke.kkrepo.server.routing.RepositoryProtocolHandler;
import com.github.klboke.kkrepo.server.routing.RepositoryProtocolRequest;
import com.github.klboke.kkrepo.server.routing.RepositoryProtocolRoute;
import com.github.klboke.kkrepo.server.runtime.RepositoryResponse;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntimeRegistry;
import com.github.klboke.kkrepo.server.support.dao.AssetDaoAdapter;
import com.github.klboke.kkrepo.server.support.dao.RepositoryDaoAdapter;
import com.github.klboke.kkrepo.server.support.dao.SecurityDaoAdapter;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.FilterChain;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.lang.reflect.Proxy;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.session.web.http.SessionRepositoryFilter;

class RepositorySecurityFilterTest {

  @ParameterizedTest
  @ValueSource(strings = {"GET", "HEAD", "PUT", "POST", "DELETE"})
  void offlineEntryStopsBeforeProtocolHandling(String method) throws Exception {
    var offline = repository("raw", RepositoryFormat.RAW, RepositoryType.HOSTED, false);
    var filter = filter(new StubAuthenticationService(Optional.of(subject("alice"))),
        new RecordingDecisionService(AccessDecision.allow()), new FakeRepositoryDao(offline), true);
    var request = new org.springframework.mock.web.MockHttpServletRequest(method, "/repository/raw/file.txt");
    var response = new MockHttpServletResponse();
    var chain = new ChainState();
    filter.doFilter(request, response, chain);
    assertEquals(503, response.getStatus());
    assertEquals(0, chain.calls);
  }

  @Test
  void offlineDoesNotReplacePermissionDenialOrBlockTheBrowseApi() throws Exception {
    var offline = repository("raw", RepositoryFormat.RAW, RepositoryType.HOSTED, false);
    var auth = new StubAuthenticationService(Optional.of(subject("alice")));
    var denied = filter(auth, new RecordingDecisionService(AccessDecision.deny("missing read")),
        new FakeRepositoryDao(offline), true);
    var chain = new ChainState();
    var response = new MockHttpServletResponse();
    denied.doFilter(new org.springframework.mock.web.MockHttpServletRequest("GET", "/repository/raw/a"), response, chain);
    assertEquals(403, response.getStatus());
    assertEquals(0, chain.calls);
    var allowed = filter(auth, new RecordingDecisionService(AccessDecision.allow()),
        new FakeRepositoryDao(offline), true);
    allowed.doFilter(new org.springframework.mock.web.MockHttpServletRequest("GET", "/service/rest/repository/browse/raw/"),
        new MockHttpServletResponse(), chain);
    assertEquals(1, chain.calls);
  }

  @Test
  void customPrefixStillRequiresReadPermission() throws Exception {
    var authentication = new StubAuthenticationService(Optional.of(subject("alice")));
    var decisions = new RecordingDecisionService(AccessDecision.deny("missing read"));
    var filter = filter(authentication, decisions,
        new FakeRepositoryDao(repository("raw", RepositoryFormat.RAW, RepositoryType.HOSTED)), true);
    var request = new org.springframework.mock.web.MockHttpServletRequest("GET", "/r/raw/file.txt");
    new com.github.klboke.kkrepo.server.config.RepositoryUrlPrefix("/r")
        .onStartup(request.getServletContext());
    var response = new MockHttpServletResponse();
    var chain = new ChainState();
    filter.doFilter(request, response, chain);
    assertEquals(403, response.getStatus());
    assertEquals(0, chain.calls);
    assertEquals("alice", decisions.subject.userId());
  }

  @ParameterizedTest
  @ValueSource(strings = {"/repository/missing/asset", "/service/rest/repository/browse/missing/"})
  void unresolvedRepositoryStopsBeforeDispatch(String path) throws Exception {
    var decisions = new RecordingDecisionService(AccessDecision.allow());
    var filter = filter(new StubAuthenticationService(Optional.of(subject("alice"))), decisions,
        new FakeRepositoryDao(repository("known")), true);
    var response = new MockHttpServletResponse();
    var chain = new ChainState();
    filter.doFilter(new org.springframework.mock.web.MockHttpServletRequest("GET", path), response, chain);
    assertEquals(404, response.getStatus());
    assertEquals(0, chain.calls);
    assertEquals(0, decisions.decisions);
  }

  @Test
  void repositoryFilterRunsAfterSpringSessionRepositoryFilter() {
    Order order = RepositorySecurityFilter.class.getAnnotation(Order.class);

    assertEquals(RepositorySecurityFilter.FILTER_ORDER, order.value());
    assertTrue(order.value() > SessionRepositoryFilter.DEFAULT_ORDER);
  }

  @Test
  void readOnlyRequestsUseAnonymousSubjectPermissionsInsteadOfBypassingSecurity() throws Exception {
    StubAuthenticationService authentication = new StubAuthenticationService(subject("anonymous"));
    RecordingDecisionService decisions = new RecordingDecisionService(AccessDecision.allow());
    RepositorySecurityFilter filter = filter(
        authentication,
        decisions,
        new FakeRepositoryDao(repository("maven-public")),
        true);
    ResponseState response = new ResponseState();
    ChainState chain = new ChainState();
    HttpServletRequest request =
        request("GET", "/repository/maven-public/junit/junit/4.13.2/junit-4.13.2.pom");

    filter.doFilter(
        request,
        response.proxy(),
        chain);

    assertEquals(1, authentication.anonymousCalls);
    assertEquals(1, chain.calls);
    assertEquals(
        1L,
        request.getAttribute(RepositorySecurityFilter.ENTRY_REPOSITORY_ID_ATTRIBUTE));
    assertEquals("anonymous", decisions.subject.userId());
    assertEquals("maven-public", decisions.permission.repository());
    assertEquals(PermissionAction.READ, decisions.permission.action());
  }

  @Test
  void readOnlyAnonymousRequestsChallengeWhenAnonymousRoleLacksPermission() throws Exception {
    StubAuthenticationService authentication = new StubAuthenticationService(subject("anonymous"));
    RecordingDecisionService decisions = new RecordingDecisionService(AccessDecision.deny("missing permission"));
    RepositorySecurityFilter filter = filter(
        authentication,
        decisions,
        new FakeRepositoryDao(repository("maven-public")),
        true);
    ResponseState response = new ResponseState();
    ChainState chain = new ChainState();

    filter.doFilter(
        request("GET", "/repository/maven-public/junit/junit/4.13.2/junit-4.13.2.pom"),
        response.proxy(),
        chain);

    assertEquals(1, authentication.anonymousCalls);
    assertEquals(0, chain.calls);
    assertEquals(HttpServletResponse.SC_UNAUTHORIZED, response.status);
    assertEquals("Basic realm=\"kkrepo\"", response.headers.get("WWW-Authenticate"));
    assertEquals("Authentication required", response.message);
  }

  @Test
  void repositoryChallengeUsesTheConfiguredRealmForClientsThatMatchOnIt() throws Exception {
    RepositorySecurityFilter filter = filter(
        new StubAuthenticationService(subject("anonymous")),
        new RecordingDecisionService(AccessDecision.deny("missing permission")),
        new FakeRepositoryDao(repository("maven-public")),
        true);
    filter.setBasicRealm("Sonatype Nexus Repository Manager");
    ResponseState response = new ResponseState();

    filter.doFilter(
        request("GET", "/repository/maven-public/junit/junit/4.13.2/junit-4.13.2.pom"),
        response.proxy(),
        new ChainState());

    assertEquals("Basic realm=\"Sonatype Nexus Repository Manager\"",
        response.headers.get("WWW-Authenticate"));
  }

  @Test
  void nugetAnonymousReadWithoutPermissionChallengesForBasicCredentials() throws Exception {
    StubAuthenticationService authentication =
        new StubAuthenticationService(subject("docker-anon"));
    RecordingDecisionService decisions =
        new RecordingDecisionService(AccessDecision.deny("missing read"));
    RepositorySecurityFilter filter = filter(
        authentication,
        decisions,
        new FakeRepositoryDao(repository(
            "nuget-proxy", RepositoryFormat.NUGET, RepositoryType.PROXY)),
        true);
    ResponseState response = new ResponseState();
    ChainState chain = new ChainState();

    filter.doFilter(
        request("GET", "/repository/nuget-proxy/index.json"),
        response.proxy(),
        chain);

    assertEquals(1, authentication.anonymousCalls);
    assertEquals(0, chain.calls);
    assertEquals("docker-anon", decisions.subject.userId());
    assertEquals(HttpServletResponse.SC_UNAUTHORIZED, response.status);
    assertEquals("Basic realm=\"kkrepo\"", response.headers.get("WWW-Authenticate"));
  }

  @Test
  void nugetAuthenticatedReadWithoutPermissionRemainsForbidden() throws Exception {
    StubAuthenticationService authentication =
        new StubAuthenticationService(Optional.of(subject("alice")));
    RecordingDecisionService decisions =
        new RecordingDecisionService(AccessDecision.deny("missing read"));
    RepositorySecurityFilter filter = filter(
        authentication,
        decisions,
        new FakeRepositoryDao(repository(
            "nuget-proxy", RepositoryFormat.NUGET, RepositoryType.PROXY)),
        true);
    ResponseState response = new ResponseState();
    ChainState chain = new ChainState();

    filter.doFilter(
        request("GET", "/repository/nuget-proxy/index.json"),
        response.proxy(),
        chain);

    assertEquals(0, authentication.anonymousCalls);
    assertEquals(0, chain.calls);
    assertEquals("alice", decisions.subject.userId());
    assertEquals(HttpServletResponse.SC_FORBIDDEN, response.status);
    assertNull(response.headers.get("WWW-Authenticate"));
    assertEquals("missing read", response.message);
  }

  @Test
  void invalidExplicitSwiftCredentialDoesNotDowngradeToAnonymousRead() throws Exception {
    StubAuthenticationService authentication =
        new StubAuthenticationService(Optional.empty(), subject("anonymous"));
    authentication.anonymousEnabled = true;
    RepositorySecurityFilter filter = filter(
        authentication,
        new RecordingDecisionService(AccessDecision.allow()),
        new FakeRepositoryDao(repository(
            "swift-public", RepositoryFormat.SWIFT, RepositoryType.HOSTED)),
        true);
    MockHttpServletResponse response = new MockHttpServletResponse();
    ChainState chain = new ChainState();

    filter.doFilter(
        request(
            "GET",
            "/repository/swift-public/apple/swift-log/1.6.3",
            Map.of(),
            Map.of("Authorization", "Bearer GenericToken.revoked"),
            null,
            null,
            null,
            0),
        response,
        chain);

    assertEquals(0, authentication.anonymousCalls);
    assertEquals(0, chain.calls);
    assertEquals(HttpServletResponse.SC_UNAUTHORIZED, response.getStatus());
    assertEquals("1", response.getHeader("Content-Version"));
  }

  @Test
  void cargoConfigUsesAnonymousReadPermissionsWhenAvailable() throws Exception {
    assertCargoReadUsesAnonymousPermissions("/repository/cargo-hosted/config.json");
  }

  @Test
  void cargoSparseIndexUsesAnonymousReadPermissionsWhenAvailable() throws Exception {
    assertCargoReadUsesAnonymousPermissions("/repository/cargo-hosted/kk/re/kkrepo_e2e");
  }

  @Test
  void cargoSearchUsesAnonymousReadPermissionsWhenAvailable() throws Exception {
    assertCargoReadUsesAnonymousPermissions("/repository/cargo-hosted/api/v1/crates");
  }

  @Test
  void cargoConfigRequiresAuthenticationWhenAnonymousReadIsDisabled() throws Exception {
    assertCargoReadRequiresAuthenticationWhenAnonymousAccessDisabled("/repository/cargo-hosted/config.json");
  }

  @Test
  void rubygemsRepositoriesUseRubygemsAuthentication() throws Exception {
    AuthenticatedSubject alice = subject("alice");
    StubAuthenticationService authentication = new StubAuthenticationService(Optional.empty());
    authentication.rubygemsAuthenticated = Optional.of(alice);
    RecordingDecisionService decisions = new RecordingDecisionService(AccessDecision.allow());
    RepositorySecurityFilter filter = filter(
        authentication,
        decisions,
        new FakeRepositoryDao(repository("rubygems-hosted", RepositoryFormat.RUBYGEMS)),
        false);
    ResponseState response = new ResponseState();
    ChainState chain = new ChainState();

    filter.doFilter(
        request("POST", "/repository/rubygems-hosted/api/v1/gems"),
        response.proxy(),
        chain);

    assertEquals(1, authentication.rubygemsCalls);
    assertEquals(1, chain.calls);
    assertSame(alice.permissionSubject(), decisions.subject);
    assertEquals(PermissionAction.ADD, decisions.permission.action());
  }

  @Test
  void pubRepositoriesUseBearerAuthentication() throws Exception {
    AuthenticatedSubject alice = subject("alice");
    StubAuthenticationService authentication = new StubAuthenticationService(Optional.empty());
    authentication.pubAuthenticated = Optional.of(alice);
    RecordingDecisionService decisions = new RecordingDecisionService(AccessDecision.allow());
    RepositorySecurityFilter filter = filter(
        authentication,
        decisions,
        new FakeRepositoryDao(repository("pub-hosted", RepositoryFormat.PUB, RepositoryType.HOSTED)),
        false);
    ResponseState response = new ResponseState();
    ChainState chain = new ChainState();

    filter.doFilter(
        request("GET", "/repository/pub-hosted/api/packages/example_package"),
        response.proxy(),
        chain);

    assertEquals(1, authentication.pubCalls);
    assertEquals(1, chain.calls);
    assertSame(alice.permissionSubject(), decisions.subject);
    assertEquals(PermissionAction.READ, decisions.permission.action());
  }

  @Test
  void pubChallengeUsesBearerRealm() throws Exception {
    StubAuthenticationService authentication = new StubAuthenticationService(Optional.empty());
    RepositorySecurityFilter filter = filter(
        authentication,
        new RecordingDecisionService(AccessDecision.allow()),
        new FakeRepositoryDao(repository("pub-hosted", RepositoryFormat.PUB)),
        false);
    ResponseState response = new ResponseState();
    ChainState chain = new ChainState();

    filter.doFilter(
        request("GET", "/repository/pub-hosted/api/packages/example_package"),
        response.proxy(),
        chain);

    assertEquals(1, authentication.pubCalls);
    assertEquals(0, chain.calls);
    assertEquals(HttpServletResponse.SC_UNAUTHORIZED, response.status);
    assertEquals(
        "Bearer realm=\"pub\", message=\"Authentication required\"",
        response.headers.get("WWW-Authenticate"));
  }

  @Test
  void swiftReadUsesAnonymousReadPermissionWhenEnabled() throws Exception {
    StubAuthenticationService authentication = new StubAuthenticationService(subject("anonymous"));
    RecordingDecisionService decisions = new RecordingDecisionService(AccessDecision.allow());
    RepositorySecurityFilter filter = filter(
        authentication,
        decisions,
        new FakeRepositoryDao(repository(
            "swift-public", RepositoryFormat.SWIFT, RepositoryType.HOSTED)),
        true);
    ChainState chain = new ChainState();

    filter.doFilter(
        request("GET", "/repository/swift-public/Acme/Demo/1.2.3.zip"),
        new MockHttpServletResponse(),
        chain);

    assertEquals(1, authentication.calls);
    assertEquals(1, authentication.anonymousCalls);
    assertEquals(1, chain.calls);
    assertEquals(PermissionAction.READ, decisions.permission.action());
    assertEquals("Acme/Demo/1.2.3.zip", decisions.permission.pathPattern());
  }

  @Test
  void swiftPublishRequiresAddPermission() throws Exception {
    StubAuthenticationService authentication =
        new StubAuthenticationService(Optional.of(subject("alice")));
    RecordingDecisionService decisions = new RecordingDecisionService(AccessDecision.allow());
    RepositorySecurityFilter filter = filter(
        authentication,
        decisions,
        new FakeRepositoryDao(repository(
            "swift-hosted", RepositoryFormat.SWIFT, RepositoryType.HOSTED)),
        false);
    ChainState chain = new ChainState();

    filter.doFilter(
        request("PUT", "/repository/swift-hosted/Acme/Demo/1.2.3"),
        new MockHttpServletResponse(),
        chain);

    assertEquals(1, authentication.calls);
    assertEquals(1, chain.calls);
    assertEquals(PermissionAction.ADD, decisions.permission.action());
    assertEquals("Acme/Demo/1.2.3", decisions.permission.pathPattern());
  }

  @Test
  void swiftReadOnlyRepositoryPublishReachesProtocolServiceFor405WithoutAddPermission() throws Exception {
    StubAuthenticationService authentication =
        new StubAuthenticationService(Optional.empty());
    RecordingDecisionService decisions =
        new RecordingDecisionService(AccessDecision.deny("should not decide"));
    RepositorySecurityFilter filter = filter(
        authentication,
        decisions,
        new FakeRepositoryDao(repository(
            "swift-proxy", RepositoryFormat.SWIFT, RepositoryType.PROXY)),
        false);
    ChainState chain = new ChainState();

    filter.doFilter(
        request("PUT", "/repository/swift-proxy/Acme/Demo/1.2.3"),
        new MockHttpServletResponse(),
        chain);

    assertEquals(0, authentication.calls);
    assertEquals(0, decisions.decisions);
    assertEquals(1, chain.calls);
  }

  @Test
  void ansibleGalaxyReadsAndHostedPublishesUseReadAndAddPermissions() throws Exception {
    StubAuthenticationService authentication =
        new StubAuthenticationService(Optional.of(subject("alice")));
    RecordingDecisionService decisions = new RecordingDecisionService(AccessDecision.allow());
    RepositorySecurityFilter filter = filter(
        authentication,
        decisions,
        new FakeRepositoryDao(repository(
            "ansible-hosted", RepositoryFormat.ANSIBLEGALAXY, RepositoryType.HOSTED)),
        false);

    ChainState readChain = new ChainState();
    filter.doFilter(
        request("GET", "/repository/ansible-hosted/api/v3/collections/acme/tools/"),
        new MockHttpServletResponse(),
        readChain);
    assertEquals(1, readChain.calls);
    assertEquals(PermissionAction.READ, decisions.permission.action());
    assertEquals("api/v3/collections/acme/tools/", decisions.permission.pathPattern());

    ChainState publishChain = new ChainState();
    filter.doFilter(
        request("POST", "/repository/ansible-hosted/api/v3/artifacts/collections/"),
        new MockHttpServletResponse(),
        publishChain);
    assertEquals(1, publishChain.calls);
    assertEquals(PermissionAction.ADD, decisions.permission.action());
    assertEquals("api/v3/artifacts/collections/", decisions.permission.pathPattern());
  }

  @Test
  void ansibleGalaxyImportTaskPollingAcceptsAddOnlyPermission() throws Exception {
    StubAuthenticationService authentication =
        new StubAuthenticationService(Optional.of(subject("ci-publisher")));
    RecordingDecisionService decisions = new RecordingDecisionService(
        AccessDecision.deny("missing read")) {
      @Override
      public AccessDecision decide(PermissionSubject subject, RepositoryPermission permission) {
        super.decide(subject, permission);
        return permission.action() == PermissionAction.ADD
            ? AccessDecision.allow()
            : AccessDecision.deny("missing read");
      }
    };
    RepositorySecurityFilter filter = filter(
        authentication,
        decisions,
        new FakeRepositoryDao(repository(
            "ansible-hosted", RepositoryFormat.ANSIBLEGALAXY, RepositoryType.HOSTED)),
        false);
    ChainState chain = new ChainState();

    filter.doFilter(
        request("GET", "/repository/ansible-hosted/api/v3/imports/collections/"
            + "0dfd1f0d-fa14-4caa-b928-be3ec7c8650e/"),
        new MockHttpServletResponse(),
        chain);

    assertEquals(1, chain.calls);
    assertEquals(1, decisions.decisions);
    assertEquals(PermissionAction.ADD, decisions.permission.action());
  }

  @Test
  void ansibleGalaxyImportTaskPollingFallsBackToReadPermission() throws Exception {
    StubAuthenticationService authentication =
        new StubAuthenticationService(Optional.of(subject("reader")));
    RecordingDecisionService decisions = new RecordingDecisionService(
        AccessDecision.deny("missing add")) {
      @Override
      public AccessDecision decide(PermissionSubject subject, RepositoryPermission permission) {
        super.decide(subject, permission);
        return permission.action() == PermissionAction.READ
            ? AccessDecision.allow()
            : AccessDecision.deny("missing add");
      }
    };
    RepositorySecurityFilter filter = filter(
        authentication,
        decisions,
        new FakeRepositoryDao(repository(
            "ansible-hosted", RepositoryFormat.ANSIBLEGALAXY, RepositoryType.HOSTED)),
        false);
    ChainState chain = new ChainState();

    filter.doFilter(
        request("GET", "/repository/ansible-hosted/api/v3/imports/collections/"
            + "0dfd1f0d-fa14-4caa-b928-be3ec7c8650e/"),
        new MockHttpServletResponse(),
        chain);

    assertEquals(1, chain.calls);
    assertEquals(2, decisions.decisions);
    assertEquals(PermissionAction.READ, decisions.permission.action());
  }

  @Test
  void ansibleGalaxyReadOnlyRepositoryPublishReachesProtocolServiceFor405() throws Exception {
    StubAuthenticationService authentication = new StubAuthenticationService(Optional.empty());
    RecordingDecisionService decisions =
        new RecordingDecisionService(AccessDecision.deny("should not decide"));
    RepositorySecurityFilter filter = filter(
        authentication,
        decisions,
        new FakeRepositoryDao(repository(
            "ansible-group", RepositoryFormat.ANSIBLEGALAXY, RepositoryType.GROUP)),
        false);
    ChainState chain = new ChainState();

    filter.doFilter(
        request("POST", "/repository/ansible-group/api/v3/artifacts/collections/"),
        new MockHttpServletResponse(),
        chain);

    assertEquals(0, authentication.calls);
    assertEquals(0, decisions.decisions);
    assertEquals(1, chain.calls);
  }

  @Test
  void ansibleGalaxyChallengeUsesBearerAndBasicWithV3JsonError() throws Exception {
    StubAuthenticationService authentication = new StubAuthenticationService(Optional.empty());
    RepositorySecurityFilter filter = filter(
        authentication,
        new RecordingDecisionService(AccessDecision.allow()),
        new FakeRepositoryDao(repository(
            "ansible-hosted", RepositoryFormat.ANSIBLEGALAXY, RepositoryType.HOSTED)),
        false);
    MockHttpServletResponse response = new MockHttpServletResponse();
    ChainState chain = new ChainState();

    filter.doFilter(
        request("GET", "/repository/ansible-hosted/api/v3/collections/acme/tools/"),
        response,
        chain);

    assertEquals(0, chain.calls);
    assertEquals(HttpServletResponse.SC_UNAUTHORIZED, response.getStatus());
    assertEquals(
        "Bearer realm=\"ansiblegalaxy\", Basic realm=\"kkrepo\"",
        response.getHeader("WWW-Authenticate"));
    assertTrue(response.getContentType().startsWith("application/json"));
    var error = new ObjectMapper().readTree(response.getContentAsByteArray())
        .path("errors").path(0);
    assertEquals("401", error.path("status").asText());
    assertEquals("authentication_required", error.path("code").asText());
  }

  @Test
  void swiftLoginNeverFallsBackToAnonymousAndReturnsProblemDetails() throws Exception {
    StubAuthenticationService authentication = new StubAuthenticationService(subject("anonymous"));
    RepositorySecurityFilter filter = filter(
        authentication,
        new RecordingDecisionService(AccessDecision.allow()),
        new FakeRepositoryDao(repository(
            "swift-hosted", RepositoryFormat.SWIFT, RepositoryType.HOSTED)),
        true);
    MockHttpServletResponse response = new MockHttpServletResponse();
    ChainState chain = new ChainState();

    filter.doFilter(
        request("POST", "/repository/swift-hosted/login"), response, chain);

    assertEquals(1, authentication.calls);
    assertEquals(0, authentication.anonymousCalls);
    assertEquals(0, chain.calls);
    assertEquals(HttpServletResponse.SC_UNAUTHORIZED, response.getStatus());
    assertEquals("Basic realm=\"kkrepo\"", response.getHeader("WWW-Authenticate"));
    assertEquals("1", response.getHeader("Content-Version"));
    assertEquals("no-store", response.getHeader("Cache-Control"));
    assertTrue(response.getContentType().startsWith("application/problem+json"));
    var problem = new ObjectMapper().readTree(response.getContentAsByteArray());
    assertEquals("Unauthorized", problem.path("title").asText());
    assertEquals(401, problem.path("status").asInt());
    assertEquals("Authentication required", problem.path("detail").asText());
  }

  @Test
  void swiftLoginUsesReadPermissionAfterAuthentication() throws Exception {
    StubAuthenticationService authentication =
        new StubAuthenticationService(Optional.of(subject("alice")));
    RecordingDecisionService decisions = new RecordingDecisionService(AccessDecision.allow());
    RepositorySecurityFilter filter = filter(
        authentication,
        decisions,
        new FakeRepositoryDao(repository(
            "swift-hosted", RepositoryFormat.SWIFT, RepositoryType.HOSTED)),
        false);
    ChainState chain = new ChainState();

    filter.doFilter(
        request("POST", "/repository/swift-hosted/login"),
        new MockHttpServletResponse(),
        chain);

    assertEquals(1, chain.calls);
    assertEquals(PermissionAction.READ, decisions.permission.action());
  }

  @Test
  void swiftAuthorizationDenialReturnsProblemDetailsInsteadOfServletErrorPage() throws Exception {
    RepositorySecurityFilter filter = filter(
        new StubAuthenticationService(Optional.of(subject("alice"))),
        new RecordingDecisionService(AccessDecision.deny("missing Swift read permission")),
        new FakeRepositoryDao(repository(
            "swift-private", RepositoryFormat.SWIFT, RepositoryType.HOSTED)),
        false);
    MockHttpServletResponse response = new MockHttpServletResponse();
    ChainState chain = new ChainState();

    filter.doFilter(
        request("GET", "/repository/swift-private/Acme/Demo"), response, chain);

    assertEquals(0, chain.calls);
    assertEquals(HttpServletResponse.SC_FORBIDDEN, response.getStatus());
    assertEquals("1", response.getHeader("Content-Version"));
    assertTrue(response.getContentType().startsWith("application/problem+json"));
    var problem = new ObjectMapper().readTree(response.getContentAsByteArray());
    assertEquals("Forbidden", problem.path("title").asText());
    assertEquals(403, problem.path("status").asInt());
    assertEquals("missing Swift read permission", problem.path("detail").asText());
  }

  @Test
  void terraformUrlTokenIsAuthenticatedButCanonicalPathIsUsedForAuthorization() throws Exception {
    StubAuthenticationService authentication = new StubAuthenticationService(Optional.empty());
    authentication.terraformAuthenticated = Optional.of(subject("alice"));
    RecordingDecisionService decisions = new RecordingDecisionService(AccessDecision.allow());
    RepositorySecurityFilter filter = filter(
        authentication,
        decisions,
        new FakeRepositoryDao(repository(
            "terraform-private", RepositoryFormat.TERRAFORM, RepositoryType.HOSTED)),
        false);
    ResponseState response = new ResponseState();
    ChainState chain = new ChainState();
    HttpServletRequest request = request(
        "GET",
        "/repository/terraform-private/v1/modules/YWRtaW46QWRtaW4xMjM0/kkrepo/fixture/aws/versions");

    filter.doFilter(request, response.proxy(), chain);

    assertEquals(1, chain.calls);
    assertEquals("YWRtaW46QWRtaW4xMjM0", authentication.terraformToken);
    assertEquals(
        "YWRtaW46QWRtaW4xMjM0",
        request.getAttribute(RepositorySecurityFilter.TERRAFORM_URL_TOKEN_SEGMENT_ATTRIBUTE));
    assertEquals(
        "v1/modules/kkrepo/fixture/aws/versions",
        request.getAttribute(RepositorySecurityFilter.NORMALIZED_REPOSITORY_PATH_ATTRIBUTE));
    assertEquals("v1/modules/kkrepo/fixture/aws/versions", decisions.permission.pathPattern());
  }

  @Test
  void normalTerraformPathIsCanonicalizedWithoutUrlToken() throws Exception {
    String path = "v1/providers/acme/cloud/versions";
    RecordingDecisionService decisions = new RecordingDecisionService(AccessDecision.allow());
    RepositorySecurityFilter filter = filter(
        new StubAuthenticationService(Optional.of(subject("alice"))),
        decisions,
        new FakeRepositoryDao(repository(
            "terraform-private", RepositoryFormat.TERRAFORM, RepositoryType.HOSTED)),
        false);
    HttpServletRequest request = request("GET", "/repository/terraform-private/" + path);
    ChainState chain = new ChainState();

    filter.doFilter(request, new ResponseState().proxy(), chain);

    assertEquals(1, chain.calls);
    assertEquals(
        path,
        request.getAttribute(RepositorySecurityFilter.NORMALIZED_REPOSITORY_PATH_ATTRIBUTE));
    assertNull(request.getAttribute(RepositorySecurityFilter.TERRAFORM_URL_TOKEN_SEGMENT_ATTRIBUTE));
    assertEquals(path, decisions.permission.pathPattern());
  }

  @Test
  void mavenAuthorizationUsesThePercentDecodedPath() throws Exception {
    String canonical = "com/acme/app/1.0+build.7/app-1.0+build.7.pom";
    for (String raw : List.of(canonical, canonical.replace("+", "%2B"))) {
      RecordingDecisionService decisions = new RecordingDecisionService(AccessDecision.allow());
      RepositorySecurityFilter filter = filter(
          new StubAuthenticationService(Optional.of(subject("alice"))),
          decisions,
          new FakeRepositoryDao(repository("maven-releases", RepositoryFormat.MAVEN2, RepositoryType.HOSTED)),
          false);
      HttpServletRequest request = request("GET", "/repository/maven-releases/" + raw);
      ChainState chain = new ChainState();

      filter.doFilter(request, new ResponseState().proxy(), chain);

      assertEquals(1, chain.calls);
      assertEquals(canonical,
          request.getAttribute(RepositorySecurityFilter.NORMALIZED_REPOSITORY_PATH_ATTRIBUTE));
      assertEquals(canonical, decisions.permission.pathPattern());
    }
  }

  @Test
  void goAuthorizationAndDispatcherUseTheSameDecodedPathForEveryRecipe() throws Exception {
    for (RepositoryType type : RepositoryType.values()) {
      for (String method : List.of("GET", "HEAD")) {
        for (String suffix : List.of("/@v/list", "/@latest", "/@v/v1.2.3.info",
            "/@v/v1.2.3.mod", "/@v/v1.2.3.zip", "/@v/v1.2.3-%21r%21c1.info",
            "/@v/v2.0.0+incompatible.mod", "/@v/v2.0.0%2Bincompatible.mod")) {
          String raw = "github.com/%21burnt%21sushi/toml" + suffix;
          String canonical = raw.replace("%21", "!").replace("%2B", "+");
          FakeRepositoryDao repositories = new FakeRepositoryDao(repository(
              "go-private", RepositoryFormat.GO, type)) {
            @Override
            public List<RepositoryRecord> listMembers(long repositoryId) {
              return List.of();
            }
          };
          RecordingDecisionService decisions = new RecordingDecisionService(AccessDecision.allow()) {
            @Override
            public AccessDecision decide(PermissionSubject subject, RepositoryPermission permission) {
              super.decide(subject, permission);
              return canonical.equals(permission.pathPattern())
                  ? AccessDecision.allow() : AccessDecision.deny("non-canonical path");
            }
          };
          RepositorySecurityFilter filter = filter(
              new StubAuthenticationService(Optional.of(subject("alice"))), decisions, repositories, false);
          var handler = mock(
              RepositoryProtocolHandler.class);
          when(handler.routes()).thenReturn(List.of(
              RepositoryProtocolRoute.anyPath(
                  RepositoryFormat.GO, type, HttpMethod.valueOf(method), 0)));
          when(handler.handle(any())).thenAnswer(call -> {
            RepositoryProtocolRequest routed = call.getArgument(0);
            assertEquals(canonical, routed.path());
            assertEquals("github.com/BurntSushi/toml",
                GoPath.parse(routed.path()).module());
            return ResponseEntity.ok().build();
          });
          var dispatcher = new RepositoryProtocolDispatcher(
              new RepositoryRuntimeRegistry(repositories, 0), List.of(handler));
          HttpServletRequest request = request(method, "/repository/go-private/" + raw);
          filter.doFilter(request, new MockHttpServletResponse(), (filtered, response) ->
              assertEquals(200, dispatcher.dispatchRead("go-private", (HttpServletRequest) filtered,
                  HttpMethod.valueOf(method)).getStatusCode().value()));
          assertEquals(canonical, decisions.permission.pathPattern());
          verify(handler).handle(any());
        }
      }
    }
  }

  @Test
  void rejectsMalformedRepositoryNamesBeforeAuthentication() throws Exception {
    for (String prefix : List.of("/repository/", "/service/rest/repository/browse/")) {
      for (String name : List.of("repo%", "repo%FF", "repo%2Fchild")) {
        StubAuthenticationService authentication =
            new StubAuthenticationService(Optional.of(subject("alice")));
        RepositorySecurityFilter filter = filter(authentication,
            new RecordingDecisionService(AccessDecision.allow()),
            new FakeRepositoryDao(repository("repo", RepositoryFormat.GO, RepositoryType.PROXY)), false);
        ResponseState response = new ResponseState();
        ChainState chain = new ChainState();

        filter.doFilter(request("GET", prefix + name + "/content"), response.proxy(), chain);

        assertEquals(400, response.status, prefix + name);
        assertEquals("Invalid repository URI path", response.message);
        assertEquals(0, authentication.calls);
        assertEquals(0, chain.calls);
      }
    }
  }

  @Test
  void goPathsRejectUnsafeEncodingAndNeverDecodeTwice() throws Exception {
    for (String segment : List.of("%2f", "%5c", "%2e%2e", "%00", "%", "%GG", "%C3%28")) {
      StubAuthenticationService authentication =
          new StubAuthenticationService(Optional.of(subject("alice")));
      RepositorySecurityFilter filter = filter(authentication,
          new RecordingDecisionService(AccessDecision.allow()),
          new FakeRepositoryDao(repository("go-private", RepositoryFormat.GO, RepositoryType.PROXY)), false);
      ResponseState response = new ResponseState();
      ChainState chain = new ChainState();
      filter.doFilter(request("GET", "/repository/go-private/github.com/" + segment + "/toml/@v/list"),
          response.proxy(), chain);
      assertEquals(400, response.status, segment);
      assertEquals(0, authentication.calls, segment);
      assertEquals(0, chain.calls, segment);
    }
    RepositorySecurityFilter filter = filter(
        new StubAuthenticationService(Optional.of(subject("alice"))),
        new RecordingDecisionService(AccessDecision.allow()),
        new FakeRepositoryDao(repository("go-private", RepositoryFormat.GO, RepositoryType.PROXY)), false);
    HttpServletRequest request = request("GET",
        "/repository/go-private/github.com/%2521azure/sdk/@v/v1.0.0.info");
    ChainState chain = new ChainState();
    filter.doFilter(request, new MockHttpServletResponse(), chain);
    assertEquals(1, chain.calls);
    String canonical = (String) request.getAttribute(RepositorySecurityFilter.NORMALIZED_REPOSITORY_PATH_ATTRIBUTE);
    assertEquals("github.com/%21azure/sdk/@v/v1.0.0.info", canonical);
    assertThrows(IllegalArgumentException.class,
        () -> GoPath.parse(canonical));
  }

  @Test
  void pypiAuthorizationAndControllerReuseTheSameCanonicalPath() throws Exception {
    String canonicalPath =
        "packages/private/0.0.0+build/demo-0.0.0+build.whl";
    FakeRepositoryDao repositoryDao = new FakeRepositoryDao(repository(
        "pypi-private", RepositoryFormat.PYPI, RepositoryType.HOSTED));
    RecordingDecisionService decisions = new RecordingDecisionService(AccessDecision.allow()) {
      @Override
      public AccessDecision decide(PermissionSubject subject, RepositoryPermission permission) {
        super.decide(subject, permission);
        return canonicalPath.equals(permission.pathPattern())
            ? AccessDecision.allow()
            : AccessDecision.deny("content selector denied non-canonical path");
      }
    };
    RepositorySecurityFilter filter = filter(
        new StubAuthenticationService(Optional.of(subject("alice"))),
        decisions,
        repositoryDao,
        false);
    RecordingPypiHostedService hosted = new RecordingPypiHostedService();
    RepositoryProtocolController controller = pypiController(repositoryDao, hosted);
    HttpServletRequest request = request(
        "GET",
        "/repository/pypi-private/packages/pr%69vate/0.0.0%2Bbuild/"
            + "demo-0.0.0%2Bbuild.whl");

    filter.doFilter(
        request,
        new MockHttpServletResponse(),
        (filteredRequest, ignored) -> controller.get(
            "pypi-private", (HttpServletRequest) filteredRequest));

    assertEquals(canonicalPath, decisions.permission.pathPattern());
    assertEquals(
        canonicalPath,
        request.getAttribute(RepositorySecurityFilter.NORMALIZED_REPOSITORY_PATH_ATTRIBUTE));
    assertEquals(canonicalPath, hosted.requestedPath);
  }

  @Test
  void composerAuthorizationUsesExactlyOnceCanonicalDistPath() throws Exception {
    String canonicalPath =
        "company/private/1.0.0/company-private-1.0.0%2Bbuild.zip";
    RecordingDecisionService decisions = new RecordingDecisionService(AccessDecision.allow()) {
      @Override
      public AccessDecision decide(PermissionSubject subject, RepositoryPermission permission) {
        super.decide(subject, permission);
        return canonicalPath.equals(permission.pathPattern())
            ? AccessDecision.allow()
            : AccessDecision.deny("content selector denied non-canonical path");
      }
    };
    RepositorySecurityFilter filter = filter(
        new StubAuthenticationService(Optional.of(subject("alice"))),
        decisions,
        new FakeRepositoryDao(repository(
            "composer-private", RepositoryFormat.COMPOSER, RepositoryType.HOSTED)),
        false);
    HttpServletRequest request = request(
        "GET",
        "/repository/composer-private/company/pr%69vate/1.0.0/"
            + "company-private-1.0.0%252Bbuild.zip");
    ChainState chain = new ChainState();

    filter.doFilter(request, new MockHttpServletResponse(), chain);

    assertEquals(1, chain.calls);
    assertEquals(canonicalPath, decisions.permission.pathPattern());
    assertEquals(
        canonicalPath,
        request.getAttribute(RepositorySecurityFilter.NORMALIZED_REPOSITORY_PATH_ATTRIBUTE));
  }

  @Test
  void invalidPypiEncodingIsRejectedBeforeAuthenticationAndControllerDispatch() throws Exception {
    StubAuthenticationService authentication =
        new StubAuthenticationService(Optional.of(subject("alice")));
    RepositorySecurityFilter filter = filter(
        authentication,
        new RecordingDecisionService(AccessDecision.allow()),
        new FakeRepositoryDao(repository(
            "pypi-private", RepositoryFormat.PYPI, RepositoryType.HOSTED)),
        false);
    ResponseState response = new ResponseState();
    ChainState chain = new ChainState();

    filter.doFilter(
        request("GET", "/repository/pypi-private/packages/demo%2Fevil.whl"),
        response.proxy(),
        chain);

    assertEquals(0, authentication.calls);
    assertEquals(0, chain.calls);
    assertEquals(HttpServletResponse.SC_BAD_REQUEST, response.status);
    assertEquals("Invalid PyPI path: Invalid URI path segment", response.message);
  }

  @Test
  void malformedTerraformUrlTokenPathIsNotMarkedSafeForFailureLogs() throws Exception {
    String token = "GenericToken.super-secret-value";
    HttpServletRequest request = request(
        "GET", "/repository/terraform-private/v1/modules/" + token + "/bad");
    RepositorySecurityFilter filter = filter(
        new StubAuthenticationService(Optional.of(subject("alice"))),
        new RecordingDecisionService(AccessDecision.allow()),
        new FakeRepositoryDao(repository(
            "terraform-private", RepositoryFormat.TERRAFORM, RepositoryType.HOSTED)),
        false);

    filter.doFilter(request, new ResponseState().proxy(), new ChainState());

    assertNull(request.getAttribute(RepositorySecurityFilter.NORMALIZED_REPOSITORY_PATH_ATTRIBUTE));
    assertNull(request.getAttribute(RepositorySecurityFilter.TERRAFORM_URL_TOKEN_SEGMENT_ATTRIBUTE));
  }

  @Test
  void rejectsUnsafeNonProtocolTerraformPathBeforeControllerDispatch() throws Exception {
    RepositorySecurityFilter filter = filter(
        new StubAuthenticationService(Optional.of(subject("alice"))),
        new RecordingDecisionService(AccessDecision.allow()),
        new FakeRepositoryDao(repository(
            "terraform-private", RepositoryFormat.TERRAFORM, RepositoryType.HOSTED)),
        false);
    ResponseState response = new ResponseState();
    ChainState chain = new ChainState();

    filter.doFilter(
        request("GET", "/repository/terraform-private/bad%2Fpath"), response.proxy(), chain);

    assertEquals(0, chain.calls);
    assertEquals(HttpServletResponse.SC_BAD_REQUEST, response.status);
    assertEquals("Invalid Terraform repository path", response.message);
  }

  @Test
  void embedsReplayableAuthenticationInPrivateTerraformDownloadUrls() throws Exception {
    StubAuthenticationService authentication =
        new StubAuthenticationService(Optional.of(subject("alice")));
    authentication.terraformReplayToken = "dXNlcjpwYXNz/w==";
    RepositorySecurityFilter filter = filter(
        authentication,
        new RecordingDecisionService(AccessDecision.allow()),
        new FakeRepositoryDao(repository(
            "terraform-private", RepositoryFormat.TERRAFORM, RepositoryType.HOSTED)),
        false);
    HttpServletRequest request = request(
        "GET", "/repository/terraform-private/v1/modules/acme/network/aws/1.2.3/download");
    ChainState chain = new ChainState();

    filter.doFilter(request, new ResponseState().proxy(), chain);

    assertEquals(1, chain.calls);
    assertEquals(
        "dXNlcjpwYXNz%2Fw%3D%3D",
        request.getAttribute(RepositorySecurityFilter.TERRAFORM_URL_TOKEN_SEGMENT_ATTRIBUTE));
  }

  @Test
  void rejectsNonReplayableAuthenticationForPrivateTerraformDownloadMetadata() throws Exception {
    RepositorySecurityFilter filter = filter(
        new StubAuthenticationService(Optional.of(subject("alice"))),
        new RecordingDecisionService(AccessDecision.allow()),
        new FakeRepositoryDao(repository(
            "terraform-private", RepositoryFormat.TERRAFORM, RepositoryType.HOSTED)),
        false);
    ResponseState response = new ResponseState();
    ChainState chain = new ChainState();

    filter.doFilter(
        request("GET", "/repository/terraform-private/v1/providers/acme/cloud/1.2.3/download/linux/amd64"),
        response.proxy(), chain);

    assertEquals(0, chain.calls);
    assertEquals(HttpServletResponse.SC_UNAUTHORIZED, response.status);
  }

  @Test
  void rejectsNonReplayableAuthenticationEvenWhenAnonymousMetadataReadIsEnabled() throws Exception {
    StubAuthenticationService authentication =
        new StubAuthenticationService(Optional.of(subject("alice")), subject("anonymous"));
    authentication.anonymousEnabled = true;
    RepositorySecurityFilter filter = filter(
        authentication,
        new RecordingDecisionService(AccessDecision.allow()),
        new FakeRepositoryDao(repository(
            "terraform-public", RepositoryFormat.TERRAFORM, RepositoryType.HOSTED)),
        true);
    ResponseState response = new ResponseState();
    ChainState chain = new ChainState();

    filter.doFilter(
        request("GET", "/repository/terraform-public/v1/modules/acme/network/aws/1.2.3/download"),
        response.proxy(), chain);

    assertEquals(0, chain.calls);
    assertEquals(HttpServletResponse.SC_UNAUTHORIZED, response.status);
    assertEquals(0, authentication.anonymousCalls);
  }

  @Test
  void allowsAnonymousTerraformDownloadMetadataWithoutReplayToken() throws Exception {
    StubAuthenticationService authentication =
        new StubAuthenticationService(Optional.empty(), subject("anonymous"));
    authentication.anonymousEnabled = true;
    RepositorySecurityFilter filter = filter(
        authentication,
        new RecordingDecisionService(AccessDecision.allow()),
        new FakeRepositoryDao(repository(
            "terraform-public", RepositoryFormat.TERRAFORM, RepositoryType.HOSTED)),
        true);
    ChainState chain = new ChainState();

    filter.doFilter(
        request("GET", "/repository/terraform-public/v1/modules/acme/network/aws/1.2.3/download"),
        new ResponseState().proxy(), chain);

    assertEquals(1, chain.calls);
    assertEquals(1, authentication.anonymousCalls);
  }

  @Test
  void cargoSparseIndexRequiresAuthenticationWhenAnonymousReadIsDisabled() throws Exception {
    assertCargoReadRequiresAuthenticationWhenAnonymousAccessDisabled("/repository/cargo-hosted/kk/re/kkrepo_e2e");
  }

  @Test
  void cargoSearchRequiresAuthenticationWhenAnonymousReadIsDisabled() throws Exception {
    assertCargoReadRequiresAuthenticationWhenAnonymousAccessDisabled("/repository/cargo-hosted/api/v1/crates");
  }

  private static void assertCargoReadUsesAnonymousPermissions(String uri) throws Exception {
    StubAuthenticationService authentication = new StubAuthenticationService(subject("anonymous"));
    RecordingDecisionService decisions = new RecordingDecisionService(AccessDecision.allow());
    RepositorySecurityFilter filter = filter(
        authentication,
        decisions,
        new FakeRepositoryDao(cargoRepository("cargo-hosted", true)),
        true);
    ResponseState response = new ResponseState();
    ChainState chain = new ChainState();

    filter.doFilter(request("GET", uri), response.proxy(), chain);

    assertEquals(1, authentication.anonymousCalls);
    assertEquals(1, decisions.decisions);
    assertEquals("anonymous", decisions.subject.userId());
    assertEquals(PermissionAction.READ, decisions.permission.action());
    assertEquals(1, chain.calls);
    assertEquals(0, response.status);
  }

  private static void assertCargoReadRequiresAuthenticationWhenAnonymousAccessDisabled(String uri) throws Exception {
    StubAuthenticationService authentication = new StubAuthenticationService(subject("anonymous"));
    RepositorySecurityFilter filter = filter(
        authentication,
        new RecordingDecisionService(AccessDecision.allow()),
        new FakeRepositoryDao(cargoRepository("cargo-hosted", false)),
        false);
    ResponseState response = new ResponseState();
    ChainState chain = new ChainState();

    filter.doFilter(request("GET", uri), response.proxy(), chain);

    assertEquals(1, authentication.anonymousCalls);
    assertEquals(0, chain.calls);
    assertEquals(HttpServletResponse.SC_UNAUTHORIZED, response.status);
    assertEquals("Authentication required", response.message);
    assertEquals("Cargo login_url=\"/repository/cargo-hosted/me\"", response.headers.get("WWW-Authenticate"));
  }

  @Test
  void cargoChallengeUsesTrustedForwardedHeaders() throws Exception {
    StubAuthenticationService authentication = new StubAuthenticationService(subject("anonymous"));
    RepositorySecurityFilter filter = filter(
        authentication,
        new RecordingDecisionService(AccessDecision.allow()),
        new FakeRepositoryDao(cargoRepository("cargo-hosted", false)),
        new ForwardedHeaderPolicy("10.0.0.1"),
        false);
    ResponseState response = new ResponseState();
    ChainState chain = new ChainState();

    filter.doFilter(
        request(
            "GET",
            "/repository/cargo-hosted/config.json",
            Map.of(),
            Map.of(
                "X-Forwarded-Proto", "https",
                "X-Forwarded-Host", "repo.example.com",
                "X-Forwarded-Port", "443"),
            "10.0.0.1",
            "http",
            "internal.local",
            8081),
        response.proxy(),
        chain);

    assertEquals(0, chain.calls);
    assertEquals(HttpServletResponse.SC_UNAUTHORIZED, response.status);
    assertEquals(
        "Cargo login_url=\"https://repo.example.com/repository/cargo-hosted/me\"",
        response.headers.get("WWW-Authenticate"));
  }

  @Test
  void cargoChallengeIgnoresUntrustedForwardedHeaders() throws Exception {
    StubAuthenticationService authentication = new StubAuthenticationService(subject("anonymous"));
    RepositorySecurityFilter filter = filter(
        authentication,
        new RecordingDecisionService(AccessDecision.allow()),
        new FakeRepositoryDao(cargoRepository("cargo-hosted", false)),
        new ForwardedHeaderPolicy("10.0.0.1"),
        false);
    ResponseState response = new ResponseState();
    ChainState chain = new ChainState();

    filter.doFilter(
        request(
            "GET",
            "/repository/cargo-hosted/config.json",
            Map.of(),
            Map.of(
                "X-Forwarded-Proto", "https",
                "X-Forwarded-Host", "repo.example.com",
                "X-Forwarded-Port", "443"),
            "192.0.2.10",
            "http",
            "internal.local",
            8081),
        response.proxy(),
        chain);

    assertEquals(0, chain.calls);
    assertEquals(HttpServletResponse.SC_UNAUTHORIZED, response.status);
    assertEquals(
        "Cargo login_url=\"http://internal.local:8081/repository/cargo-hosted/me\"",
        response.headers.get("WWW-Authenticate"));
  }

  @Test
  void cargoDownloadsUseAnonymousAccessLikeOtherRepositories() throws Exception {
    StubAuthenticationService authentication = new StubAuthenticationService(subject("anonymous"));
    RepositorySecurityFilter filter = filter(
        authentication,
        new RecordingDecisionService(AccessDecision.allow()),
        new FakeRepositoryDao(cargoRepository("cargo-hosted", true)),
        true);
    ResponseState response = new ResponseState();
    ChainState chain = new ChainState();

    filter.doFilter(
        request("GET", "/repository/cargo-hosted/api/v1/crates/kkrepo_e2e/0.1.0/download"),
        response.proxy(),
        chain);

    assertEquals(1, authentication.anonymousCalls);
    assertEquals(1, chain.calls);
    assertEquals(0, response.status);
  }

  @Test
  void nexusCompatibleCargoDownloadsUseAnonymousAccessLikeOtherRepositories() throws Exception {
    StubAuthenticationService authentication = new StubAuthenticationService(subject("anonymous"));
    RepositorySecurityFilter filter = filter(
        authentication,
        new RecordingDecisionService(AccessDecision.allow()),
        new FakeRepositoryDao(cargoRepository("cargo-hosted", true)),
        true);
    ResponseState response = new ResponseState();
    ChainState chain = new ChainState();

    filter.doFilter(
        request("GET", "/repository/cargo-hosted/crates/kkrepo_e2e/0.1.0/download"),
        response.proxy(),
        chain);

    assertEquals(1, authentication.anonymousCalls);
    assertEquals(1, chain.calls);
    assertEquals(0, response.status);
  }

  @Test
  void anonymousWriteIsAuthorizedByTheAnonymousRolePermissions() throws Exception {
    StubAuthenticationService authentication = new StubAuthenticationService(subject("anonymous"));
    RecordingDecisionService decisions = new RecordingDecisionService(AccessDecision.allow());
    RepositorySecurityFilter filter = filter(
        authentication,
        decisions,
        new FakeRepositoryDao(repository("maven-snapshots")),
        true);
    ResponseState response = new ResponseState();
    ChainState chain = new ChainState();

    filter.doFilter(
        request("PUT", "/repository/maven-snapshots/com/acme/app/1.0/app-1.0.jar"),
        response.proxy(),
        chain);

    assertEquals(1, authentication.anonymousCalls);
    assertEquals(1, chain.calls);
    assertEquals("anonymous", decisions.subject.userId());
    assertEquals(PermissionAction.EDIT, decisions.permission.action());
  }

  @Test
  void anonymousWritePrivilegeOnOneRepositoryLeavesOthersChallenged() throws Exception {
    StubAuthenticationService authentication = new StubAuthenticationService(subject("anonymous"));
    com.github.klboke.kkrepo.auth.AccessDecisionService decisions = (subject, permission) ->
        permission.repository().equals("maven-snapshots")
            ? AccessDecision.allow()
            : AccessDecision.deny("missing permission");
    RepositorySecurityFilter filter = filter(
        authentication,
        decisions,
        new FakeRepositoryDao(repository("maven-snapshots"), repository("maven-releases")),
        true);
    ResponseState allowed = new ResponseState();
    ChainState allowedChain = new ChainState();
    ResponseState denied = new ResponseState();
    ChainState deniedChain = new ChainState();

    filter.doFilter(
        request("PUT", "/repository/maven-snapshots/com/acme/app/1.0/app-1.0.jar"),
        allowed.proxy(),
        allowedChain);
    filter.doFilter(
        request("PUT", "/repository/maven-releases/com/acme/app/1.0/app-1.0.jar"),
        denied.proxy(),
        deniedChain);

    assertEquals(1, allowedChain.calls);
    assertEquals(0, deniedChain.calls);
    assertEquals(HttpServletResponse.SC_UNAUTHORIZED, denied.status);
    assertEquals("Basic realm=\"kkrepo\"", denied.headers.get("WWW-Authenticate"));
  }

  @Test
  void anonymousDeleteRequiresTheDeletePrivilege() throws Exception {
    StubAuthenticationService authentication = new StubAuthenticationService(subject("anonymous"));
    RecordingDecisionService decisions = new RecordingDecisionService(AccessDecision.deny("missing delete"));
    RepositorySecurityFilter filter = filter(
        authentication,
        decisions,
        new FakeRepositoryDao(repository("maven-snapshots")),
        true);
    ResponseState response = new ResponseState();
    ChainState chain = new ChainState();

    filter.doFilter(
        request("DELETE", "/repository/maven-snapshots/com/acme/app/1.0/app-1.0.jar"),
        response.proxy(),
        chain);

    assertEquals(PermissionAction.DELETE, decisions.permission.action());
    assertEquals(0, chain.calls);
    assertEquals(HttpServletResponse.SC_UNAUTHORIZED, response.status);
  }

  @Test
  void anonymousComponentUploadIsAuthorizedByTheAnonymousRolePermissions() throws Exception {
    StubAuthenticationService authentication = new StubAuthenticationService(subject("anonymous"));
    RecordingDecisionService decisions = new RecordingDecisionService(AccessDecision.allow());
    RepositorySecurityFilter filter = filter(
        authentication,
        decisions,
        new FakeRepositoryDao(repository("npm-hosted", RepositoryFormat.NPM)),
        true);
    ResponseState response = new ResponseState();
    ChainState chain = new ChainState();

    filter.doFilter(
        request("POST", "/service/rest/v1/components", Map.of("repository", "npm-hosted")),
        response.proxy(),
        chain);

    assertEquals(1, chain.calls);
    assertEquals("anonymous", decisions.subject.userId());
    assertEquals("npm-hosted", decisions.permission.repository());
    assertEquals(PermissionAction.EDIT, decisions.permission.action());
  }

  @ParameterizedTest
  @EnumSource(value = RepositoryFormat.class, names = {"RAW", "MAVEN2"})
  void componentUploadDefersAuthorizationToEachDestinationPath(RepositoryFormat format) throws Exception {
    StubAuthenticationService authentication = new StubAuthenticationService(subject("anonymous"));
    RecordingDecisionService decisions = new RecordingDecisionService(AccessDecision.deny("empty path"));
    RepositorySecurityFilter filter = filter(
        authentication,
        decisions,
        new FakeRepositoryDao(repository("hosted", format)),
        true);
    ResponseState response = new ResponseState();
    ChainState chain = new ChainState();
    HttpServletRequest request =
        request("POST", "/service/rest/v1/components", Map.of("repository", "hosted"));

    filter.doFilter(request, response.proxy(), chain);

    assertEquals(1, chain.calls);
    assertEquals(0, decisions.decisions);
    assertEquals("anonymous",
        ((AuthenticatedSubject) request.getAttribute(AuthenticatedSubject.REQUEST_ATTRIBUTE)).userId());
  }

  @Test
  void rawComponentUploadStillChallengesWhenAnonymousAccessIsDisabled() throws Exception {
    StubAuthenticationService authentication = new StubAuthenticationService(subject("anonymous"));
    RepositorySecurityFilter filter = filter(
        authentication,
        new RecordingDecisionService(AccessDecision.allow()),
        new FakeRepositoryDao(repository("raw-hosted", RepositoryFormat.RAW)),
        false);
    ResponseState response = new ResponseState();
    ChainState chain = new ChainState();

    filter.doFilter(
        request("POST", "/service/rest/v1/components", Map.of("repository", "raw-hosted")),
        response.proxy(),
        chain);

    assertEquals(0, chain.calls);
    assertEquals(HttpServletResponse.SC_UNAUTHORIZED, response.status);
  }

  @Test
  void writeRequestsChallengeWhenAnonymousAccessIsDisabled() throws Exception {
    StubAuthenticationService authentication = new StubAuthenticationService(subject("anonymous"));
    RecordingDecisionService decisions = new RecordingDecisionService(AccessDecision.allow());
    RepositorySecurityFilter filter = filter(
        authentication,
        decisions,
        new FakeRepositoryDao(repository("maven-snapshots")),
        false);
    ResponseState response = new ResponseState();
    ChainState chain = new ChainState();

    filter.doFilter(
        request("PUT", "/repository/maven-snapshots/com/acme/app/1.0/app-1.0.jar"),
        response.proxy(),
        chain);

    assertEquals(0, chain.calls);
    assertEquals(0, decisions.decisions);
    assertEquals(HttpServletResponse.SC_UNAUTHORIZED, response.status);
    assertEquals("Basic realm=\"kkrepo\"", response.headers.get("WWW-Authenticate"));
  }

  @Test
  void invalidExplicitCredentialsOnWriteNeverFallBackToAnonymous() throws Exception {
    StubAuthenticationService authentication = new StubAuthenticationService(subject("anonymous"));
    RecordingDecisionService decisions = new RecordingDecisionService(AccessDecision.allow());
    RepositorySecurityFilter filter = filter(
        authentication,
        decisions,
        new FakeRepositoryDao(repository("maven-snapshots")),
        true);
    ResponseState response = new ResponseState();
    ChainState chain = new ChainState();

    filter.doFilter(
        request("PUT", "/repository/maven-snapshots/com/acme/app/1.0/app-1.0.jar", Map.of(),
            Map.of("Authorization", "Basic aW52YWxpZDppbnZhbGlk"), null, null, null, 0),
        response.proxy(),
        chain);

    assertEquals(0, authentication.anonymousCalls);
    assertEquals(0, chain.calls);
    assertEquals(HttpServletResponse.SC_UNAUTHORIZED, response.status);
  }

  @Test
  void npmTokenLoginRouteBypassesRepositoryContentPermissionFilter() throws Exception {
    StubAuthenticationService authentication = new StubAuthenticationService(subject("anonymous"));
    RecordingDecisionService decisions = new RecordingDecisionService(AccessDecision.deny("should not be checked"));
    RepositorySecurityFilter filter = filter(
        authentication,
        decisions,
        new FakeRepositoryDao(repository("npm-hosted", RepositoryFormat.NPM)),
        false);
    ResponseState response = new ResponseState();
    ChainState chain = new ChainState();

    filter.doFilter(
        request("PUT", "/repository/npm-hosted/-/user/org.couchdb.user:alice"),
        response.proxy(),
        chain);

    assertEquals(0, authentication.anonymousCalls);
    assertEquals(1, chain.calls);
    assertEquals(0, response.status);
  }

  @Test
  void npmWebLoginProbeBypassesRepositoryContentPermissionFilter() throws Exception {
    StubAuthenticationService authentication = new StubAuthenticationService(subject("anonymous"));
    RecordingDecisionService decisions = new RecordingDecisionService(AccessDecision.deny("should not be checked"));
    RepositorySecurityFilter filter = filter(
        authentication,
        decisions,
        new FakeRepositoryDao(repository("npm-hosted", RepositoryFormat.NPM)),
        false);
    ResponseState response = new ResponseState();
    ChainState chain = new ChainState();

    filter.doFilter(
        request("POST", "/repository/npm-hosted/-/v1/login"),
        response.proxy(),
        chain);

    assertEquals(0, authentication.anonymousCalls);
    assertEquals(1, chain.calls);
    assertEquals(0, response.status);
  }

  @Test
  void browseRestRouteRequiresBrowsePermission() throws Exception {
    StubAuthenticationService authentication = new StubAuthenticationService(Optional.of(subject("alice")));
    RecordingDecisionService decisions = new RecordingDecisionService(AccessDecision.allow());
    RepositorySecurityFilter filter = filter(
        authentication,
        decisions,
        new FakeRepositoryDao(repository("maven-public")),
        false);
    ResponseState response = new ResponseState();
    ChainState chain = new ChainState();

    filter.doFilter(
        request("GET", "/service/rest/repository/browse/maven-public/junit/junit/"),
        response.proxy(),
        chain);

    assertEquals(1, chain.calls);
    assertEquals(PermissionAction.BROWSE, decisions.permission.action());
    assertEquals("junit/junit/", decisions.permission.pathPattern());
  }

  @Test
  void terraformBrowseRestRootSkipsProtocolParsingAndRequiresBrowsePermission() throws Exception {
    StubAuthenticationService authentication =
        new StubAuthenticationService(Optional.of(subject("alice")));
    RecordingDecisionService decisions = new RecordingDecisionService(AccessDecision.allow());
    RepositorySecurityFilter filter = filter(
        authentication,
        decisions,
        new FakeRepositoryDao(repository(
            "terraform-proxy", RepositoryFormat.TERRAFORM, RepositoryType.PROXY)),
        false);
    ResponseState response = new ResponseState();
    ChainState chain = new ChainState();

    filter.doFilter(
        request("GET", "/service/rest/repository/browse/terraform-proxy/"),
        response.proxy(),
        chain);

    assertEquals(1, chain.calls);
    assertEquals(0, response.status);
    assertEquals(PermissionAction.BROWSE, decisions.permission.action());
    assertEquals("", decisions.permission.pathPattern());
  }

  @Test
  void repositoryContentRoutesUseNexusBreadActionMapping() throws Exception {
    assertRepositoryContentAction("GET", PermissionAction.READ);
    assertRepositoryContentAction("HEAD", PermissionAction.READ);
    assertRepositoryContentAction("POST", PermissionAction.ADD);
    assertRepositoryContentAction("PATCH", PermissionAction.ADD);
    assertRepositoryContentAction("PUT", PermissionAction.EDIT);
    assertRepositoryContentAction("DELETE", PermissionAction.DELETE);
  }

  @Test
  void terraformModuleCreatesRequireAddAndOverwritesRequireEdit() throws Exception {
    String path = "v1/modules/acme/network/aws/1.2.3/module.zip";
    assertTerraformModuleAction(path, Set.of(), PermissionAction.ADD);
    assertTerraformModuleAction(path, Set.of(path), PermissionAction.EDIT);
    assertTerraformModuleAction(
        "v1/modules/acme/network/aws/1.2.3/alternate.zip", Set.of(path), PermissionAction.EDIT);
  }

  @Test
  void terraformModuleOverwriteDoesNotFallBackToAddWhenEditIsDenied() throws Exception {
    String path = "v1/modules/acme/network/aws/1.2.3/module.zip";
    StubAuthenticationService authentication =
        new StubAuthenticationService(Optional.of(subject("alice")));
    RecordingDecisionService decisions = new RecordingDecisionService(AccessDecision.deny("missing edit")) {
      @Override
      public AccessDecision decide(PermissionSubject subject, RepositoryPermission permission) {
        super.decide(subject, permission);
        return permission.action() == PermissionAction.ADD
            ? AccessDecision.allow()
            : AccessDecision.deny("missing edit");
      }
    };
    RepositorySecurityFilter filter = new RepositorySecurityFilter(
        authentication,
        decisions,
        new FakeRepositoryDao(repository(
            "terraform-hosted", RepositoryFormat.TERRAFORM, RepositoryType.HOSTED)),
        new FakeAssetDao(Set.of(path)),
        terraformRegistry(Set.of()),
        new ForwardedHeaderPolicy(""),
        new NexusLegacyUiCompatibility(false));
    ResponseState response = new ResponseState();
    ChainState chain = new ChainState();

    filter.doFilter(
        request("PUT", "/repository/terraform-hosted/" + path), response.proxy(), chain);

    assertEquals(0, chain.calls);
    assertEquals(1, decisions.decisions);
    assertEquals(PermissionAction.EDIT, decisions.permission.action());
    assertEquals(HttpServletResponse.SC_FORBIDDEN, response.status);
  }

  @Test
  void terraformProviderCreatesRequireAddAndOverwritesRequireEdit() throws Exception {
    String path = "v1/providers/acme/cloud/1.2.3/download/linux/amd64";
    assertTerraformProviderAction(path, Set.of(), PermissionAction.ADD);
    assertTerraformProviderAction(path, Set.of("linux/amd64"), PermissionAction.EDIT);
    assertTerraformProviderAction(
        "v1/providers/acme/cloud/1.2.3/download/darwin/arm64",
        Set.of("linux/amd64"),
        PermissionAction.ADD);
  }

  @Test
  void terraformProviderOverwriteDoesNotFallBackToAddWhenEditIsDenied() throws Exception {
    String path = "v1/providers/acme/cloud/1.2.3/download/linux/amd64";
    StubAuthenticationService authentication =
        new StubAuthenticationService(Optional.of(subject("alice")));
    RecordingDecisionService decisions = new RecordingDecisionService(AccessDecision.deny("missing edit")) {
      @Override
      public AccessDecision decide(PermissionSubject subject, RepositoryPermission permission) {
        super.decide(subject, permission);
        return permission.action() == PermissionAction.ADD
            ? AccessDecision.allow()
            : AccessDecision.deny("missing edit");
      }
    };
    RepositorySecurityFilter filter = new RepositorySecurityFilter(
        authentication,
        decisions,
        new FakeRepositoryDao(repository(
            "terraform-hosted", RepositoryFormat.TERRAFORM, RepositoryType.HOSTED)),
        new FakeAssetDao(Set.of()),
        terraformRegistry(Set.of("linux/amd64")),
        new ForwardedHeaderPolicy(""),
        new NexusLegacyUiCompatibility(false));
    ResponseState response = new ResponseState();
    ChainState chain = new ChainState();

    filter.doFilter(
        request("PUT", "/repository/terraform-hosted/" + path), response.proxy(), chain);

    assertEquals(0, chain.calls);
    assertEquals(1, decisions.decisions);
    assertEquals(PermissionAction.EDIT, decisions.permission.action());
    assertEquals(HttpServletResponse.SC_FORBIDDEN, response.status);
  }

  @Test
  void cargoPublishRouteRequiresAddPermission() throws Exception {
    assertCargoRouteAction("PUT", "/repository/cargo-hosted/api/v1/crates/new", PermissionAction.ADD);
    assertCargoPublishRouteDoesNotFallBackToEditWhenAddDenied();
  }

  @Test
  void pubPublishRoutesRequireAddPermission() throws Exception {
    assertPubRouteAction("GET", "/repository/pub-hosted/api/packages/versions/new", PermissionAction.ADD);
    assertPubRouteAction("POST", "/repository/pub-hosted/api/packages/versions/upload/session-1", PermissionAction.ADD);
    assertPubRouteAction("GET", "/repository/pub-hosted/api/packages/versions/finalize/session-1", PermissionAction.ADD);
  }

  @Test
  void malformedPubPublishRoutesUseNormalPermissionMapping() throws Exception {
    assertPubRouteAction("GET", "/repository/pub-hosted/api/packages/versions/finalize/", PermissionAction.READ);
  }

  @Test
  void pubProxyAndGroupPublishRoutesReachProtocolLayerWithoutChallenge() throws Exception {
    assertInvalidPubPublishRoutePassesThrough(repository(
        "pub-proxy", RepositoryFormat.PUB, RepositoryType.PROXY));
    assertInvalidPubPublishRoutePassesThrough(repository(
        "pub-group", RepositoryFormat.PUB, RepositoryType.GROUP));
  }

  @Test
  void cargoYankRoutesUseEditPermission() throws Exception {
    assertCargoRouteAction(
        "DELETE",
        "/repository/cargo-hosted/api/v1/crates/my-crate/1.0.0/yank",
        PermissionAction.EDIT);
    assertCargoRouteAction(
        "PUT",
        "/repository/cargo-hosted/api/v1/crates/my-crate/1.0.0/unyank",
        PermissionAction.EDIT);
  }

  @Test
  void cargoPermissionOverridesDoNotApplyToNonCargoRepositories() throws Exception {
    assertRepositoryPathAction(
        repository("raw-hosted", RepositoryFormat.RAW),
        "PUT",
        "/repository/raw-hosted/api/v1/crates/new",
        PermissionAction.EDIT);
    assertRepositoryPathAction(
        repository("raw-hosted", RepositoryFormat.RAW),
        "DELETE",
        "/repository/raw-hosted/api/v1/crates/my-crate/1.0.0/yank",
        PermissionAction.DELETE);
  }

  @Test
  void npmAuditRoutesUseReadPermission() throws Exception {
    assertNpmAuditRouteUsesReadPermission("-/npm/v1/security/audits");
    assertNpmAuditRouteUsesReadPermission("-/npm/v1/security/audits/quick");
    assertNpmAuditRouteUsesReadPermission("-/npm/v1/security/advisories/bulk");
  }

  @Test
  void npmAuditPermissionOverrideDoesNotApplyToNonNpmRepositories() throws Exception {
    assertRepositoryPathAction(
        repository("raw-hosted", RepositoryFormat.RAW),
        "POST",
        "/repository/raw-hosted/-/npm/v1/security/audits",
        PermissionAction.ADD);
  }

  private void assertNpmAuditRouteUsesReadPermission(String path) throws Exception {
    StubAuthenticationService authentication = new StubAuthenticationService(subject("anonymous"));
    RecordingDecisionService decisions = new RecordingDecisionService(AccessDecision.allow());
    RepositorySecurityFilter filter = filter(
        authentication,
        decisions,
        new FakeRepositoryDao(repository("npm-example", RepositoryFormat.NPM)),
        true);
    ResponseState response = new ResponseState();
    ChainState chain = new ChainState();

    filter.doFilter(
        request("POST", "/repository/npm-example/" + path),
        response.proxy(),
        chain);

    assertEquals(1, authentication.anonymousCalls);
    assertEquals(1, chain.calls);
    assertEquals(PermissionAction.READ, decisions.permission.action());
    assertEquals(path, decisions.permission.pathPattern());
  }

  @ParameterizedTest
  @ValueSource(strings = {
      "/service/rest/v1/components", "/service;view=full/rest/v1/components"
  })
  void restComponentUploadRequiresRepositoryEditPermission(String path) throws Exception {
    StubAuthenticationService authentication = new StubAuthenticationService(Optional.of(subject("alice")));
    RecordingDecisionService decisions = new RecordingDecisionService(AccessDecision.allow());
    RepositorySecurityFilter filter = filter(
        authentication,
        decisions,
        new FakeRepositoryDao(repository("npm-hosted", RepositoryFormat.NPM)),
        false,
        true);
    ResponseState response = new ResponseState();
    ChainState chain = new ChainState();

    filter.doFilter(
        request("POST", path, Map.of("repository", "npm-hosted")),
        response.proxy(),
        chain);

    assertEquals(1, chain.calls);
    assertEquals(PermissionAction.EDIT, decisions.permission.action());
    assertEquals("npm-hosted", decisions.permission.repository());
  }

  @Test
  void restSwiftComponentUploadRequiresAddWithoutEditFallback() throws Exception {
    assertComponentUploadRequiresAdd(
        request("POST", "/service/rest/v1/components", Map.of("repository", "swift-hosted")),
        "swift-hosted", RepositoryFormat.SWIFT);
  }

  @Test
  void restAnsibleGalaxyComponentUploadRequiresAddWithoutEditFallback() throws Exception {
    assertComponentUploadRequiresAdd(
        request("POST", "/service/rest/v1/components", Map.of("repository", "ansible-hosted")),
        "ansible-hosted", RepositoryFormat.ANSIBLEGALAXY);
  }

  @Test
  void restCondaComponentUploadRequiresEditBecauseTheTargetPathIsMultipartData() throws Exception {
    StubAuthenticationService authentication =
        new StubAuthenticationService(Optional.of(subject("alice")));
    RecordingDecisionService decisions = new RecordingDecisionService(AccessDecision.allow());
    RepositorySecurityFilter filter = filter(
        authentication,
        decisions,
        new FakeRepositoryDao(repository(
            "conda-hosted", RepositoryFormat.CONDA, RepositoryType.HOSTED)),
        false,
        true);
    ChainState chain = new ChainState();

    filter.doFilter(
        request("POST", "/service/rest/v1/components", Map.of("repository", "conda-hosted")),
        new MockHttpServletResponse(),
        chain);

    assertEquals(1, chain.calls);
    assertEquals(PermissionAction.EDIT, decisions.permission.action());
  }

  @Test
  void nonPostComponentsEndpointIsNotTreatedAsUploadPermission() throws Exception {
    StubAuthenticationService authentication = new StubAuthenticationService(Optional.of(subject("alice")));
    RecordingDecisionService decisions = new RecordingDecisionService(AccessDecision.deny("should not be checked"));
    RepositorySecurityFilter filter = filter(
        authentication,
        decisions,
        new FakeRepositoryDao(repository("maven-releases")),
        false,
        true);
    ResponseState response = new ResponseState();
    ChainState chain = new ChainState();

    filter.doFilter(
        request("GET", "/service/rest/v1/components", Map.of("repository", "maven-releases")),
        response.proxy(),
        chain);

    assertEquals(1, chain.calls);
    assertEquals(0, decisions.decisions);
    assertEquals(0, response.status);
  }

  @Test
  void internalUiComponentUploadRequiresRepositoryEditPermission() throws Exception {
    StubAuthenticationService authentication = new StubAuthenticationService(Optional.of(subject("alice")));
    RecordingDecisionService decisions = new RecordingDecisionService(AccessDecision.allow());
    RepositorySecurityFilter filter = filter(
        authentication,
        decisions,
        new FakeRepositoryDao(repository("npm-hosted", RepositoryFormat.NPM)),
        false,
        true);
    ResponseState response = new ResponseState();
    ChainState chain = new ChainState();

    filter.doFilter(
        request("POST", "/service/rest/internal/ui/upload/npm-hosted"),
        response.proxy(),
        chain);

    assertEquals(1, chain.calls);
    assertEquals(PermissionAction.EDIT, decisions.permission.action());
    assertEquals("npm-hosted", decisions.permission.repository());
  }

  @Test
  void internalUiSwiftComponentUploadRequiresAddWithoutEditFallback() throws Exception {
    assertComponentUploadRequiresAdd(
        request("POST", "/service/rest/internal/ui/upload/swift-hosted"),
        "swift-hosted", RepositoryFormat.SWIFT);
  }

  @Test
  void internalUiAnsibleGalaxyComponentUploadRequiresAddWithoutEditFallback() throws Exception {
    assertComponentUploadRequiresAdd(
        request("POST", "/service/rest/internal/ui/upload/ansible-hosted"),
        "ansible-hosted", RepositoryFormat.ANSIBLEGALAXY);
  }

  @Test
  void internalUiComponentUploadPassesThroughWhenLegacyUiDisabled() throws Exception {
    StubAuthenticationService authentication = new StubAuthenticationService(Optional.empty());
    RecordingDecisionService decisions = new RecordingDecisionService(AccessDecision.deny("should not be checked"));
    RepositorySecurityFilter filter = filter(
        authentication,
        decisions,
        new FakeRepositoryDao(repository("maven-releases")),
        false,
        false);
    ResponseState response = new ResponseState();
    ChainState chain = new ChainState();

    filter.doFilter(
        request("POST", "/service/rest/internal/ui/upload/maven-releases"),
        response.proxy(),
        chain);

    assertEquals(1, chain.calls);
    assertEquals(0, authentication.calls);
    assertEquals(0, decisions.decisions);
    assertEquals(0, response.status);
  }

  private static AuthenticatedSubject subject(String userId) {
    return new AuthenticatedSubject(
        "Local",
        userId,
        "NexusAuthorizingRealm",
        null,
        new PermissionSubject("Local", userId, Set.of("nx-anonymous"), null));
  }

  private static RepositorySecurityFilter filter(
      SecurityAuthenticationService authenticationService,
      com.github.klboke.kkrepo.auth.AccessDecisionService accessDecisionService,
      RepositoryDao repositoryDao,
      boolean anonymousAccessEnabled) {
    return filter(
        authenticationService,
        accessDecisionService,
        repositoryDao,
        new ForwardedHeaderPolicy(""),
        anonymousAccessEnabled);
  }

  private static RepositorySecurityFilter filter(
      SecurityAuthenticationService authenticationService,
      com.github.klboke.kkrepo.auth.AccessDecisionService accessDecisionService,
      RepositoryDao repositoryDao,
      ForwardedHeaderPolicy forwardedHeaderPolicy,
      boolean anonymousAccessEnabled) {
    if (authenticationService instanceof StubAuthenticationService stub) {
      stub.anonymousEnabled = anonymousAccessEnabled;
    }
    return new RepositorySecurityFilter(
        authenticationService,
        accessDecisionService,
        repositoryDao,
        new FakeAssetDao(Set.of()),
        terraformRegistry(Set.of()),
        forwardedHeaderPolicy,
        new NexusLegacyUiCompatibility(false));
  }

  private static RepositorySecurityFilter filter(
      SecurityAuthenticationService authenticationService,
      com.github.klboke.kkrepo.auth.AccessDecisionService accessDecisionService,
      RepositoryDao repositoryDao,
      boolean anonymousAccessEnabled,
      boolean legacyUiEnabled) {
    if (authenticationService instanceof StubAuthenticationService stub) {
      stub.anonymousEnabled = anonymousAccessEnabled;
    }
    return new RepositorySecurityFilter(
        authenticationService,
        accessDecisionService,
        repositoryDao,
        new FakeAssetDao(Set.of()),
        terraformRegistry(Set.of()),
        new ForwardedHeaderPolicy(""),
        new NexusLegacyUiCompatibility(legacyUiEnabled));
  }

  private static RepositoryProtocolController pypiController(
      RepositoryDao repositoryDao,
      PypiHostedService hosted) {
    return RepositoryProtocolControllerTestSupport.controller(
        new RepositoryRuntimeRegistry(repositoryDao, 0), new ForwardedHeaderPolicy(""),
        services -> services.pypiHosted = hosted);
  }

  private static void assertRepositoryContentAction(String method, PermissionAction action) throws Exception {
    assertRepositoryPathAction(
        repository("maven-releases"),
        method,
        "/repository/maven-releases/com/acme/app/1.0/app-1.0.jar",
        action);
  }

  private static void assertTerraformModuleAction(
      String path, Set<String> existingPaths, PermissionAction expected) throws Exception {
    StubAuthenticationService authentication =
        new StubAuthenticationService(Optional.of(subject("alice")));
    RecordingDecisionService decisions = new RecordingDecisionService(AccessDecision.allow());
    RepositorySecurityFilter filter = new RepositorySecurityFilter(
        authentication,
        decisions,
        new FakeRepositoryDao(repository(
            "terraform-hosted", RepositoryFormat.TERRAFORM, RepositoryType.HOSTED)),
        new FakeAssetDao(existingPaths),
        terraformRegistry(Set.of()),
        new ForwardedHeaderPolicy(""),
        new NexusLegacyUiCompatibility(false));
    ResponseState response = new ResponseState();
    ChainState chain = new ChainState();

    filter.doFilter(
        request("PUT", "/repository/terraform-hosted/" + path), response.proxy(), chain);

    assertEquals(1, chain.calls);
    assertEquals(expected, decisions.permission.action());
  }

  private static void assertTerraformProviderAction(
      String path, Set<String> publishedPlatforms, PermissionAction expected) throws Exception {
    StubAuthenticationService authentication =
        new StubAuthenticationService(Optional.of(subject("alice")));
    RecordingDecisionService decisions = new RecordingDecisionService(AccessDecision.allow());
    RepositorySecurityFilter filter = new RepositorySecurityFilter(
        authentication,
        decisions,
        new FakeRepositoryDao(repository(
            "terraform-hosted", RepositoryFormat.TERRAFORM, RepositoryType.HOSTED)),
        new FakeAssetDao(Set.of()),
        terraformRegistry(publishedPlatforms),
        new ForwardedHeaderPolicy(""),
        new NexusLegacyUiCompatibility(false));
    ResponseState response = new ResponseState();
    ChainState chain = new ChainState();

    filter.doFilter(
        request("PUT", "/repository/terraform-hosted/" + path), response.proxy(), chain);

    assertEquals(1, chain.calls);
    assertEquals(expected, decisions.permission.action());
  }

  @Test
  void condaPutRequiresAddForANewPathAndEditForAnExistingPath() throws Exception {
    String path = "team/linux-64/demo-1.0-0.conda";
    assertCondaPutAction(path, Set.of(), PermissionAction.ADD);
    assertCondaPutAction(path, Set.of(path), PermissionAction.EDIT);
  }

  @Test
  void rPutRequiresAddForANewPathAndEditForAnExistingPath() throws Exception {
    String path = "src/contrib/demo_1.0.tar.gz";
    assertRPutAction(path, Set.of(), PermissionAction.ADD);
    assertRPutAction(path, Set.of(path), PermissionAction.EDIT);
  }

  private static void assertCondaPutAction(
      String path, Set<String> existingPaths, PermissionAction expected) throws Exception {
    StubAuthenticationService authentication =
        new StubAuthenticationService(Optional.of(subject("alice")));
    RecordingDecisionService decisions = new RecordingDecisionService(AccessDecision.allow());
    RepositorySecurityFilter filter = new RepositorySecurityFilter(
        authentication,
        decisions,
        new FakeRepositoryDao(repository(
            "conda-hosted", RepositoryFormat.CONDA, RepositoryType.HOSTED)),
        new FakeAssetDao(existingPaths),
        terraformRegistry(Set.of()),
        new ForwardedHeaderPolicy(""),
        new NexusLegacyUiCompatibility(false));
    ChainState chain = new ChainState();

    filter.doFilter(
        request("PUT", "/repository/conda-hosted/" + path),
        new MockHttpServletResponse(),
        chain);

    assertEquals(1, chain.calls);
    assertEquals(expected, decisions.permission.action());
  }

  private static void assertRPutAction(
      String path, Set<String> existingPaths, PermissionAction expected) throws Exception {
    StubAuthenticationService authentication =
        new StubAuthenticationService(Optional.of(subject("alice")));
    RecordingDecisionService decisions = new RecordingDecisionService(AccessDecision.allow());
    RepositorySecurityFilter filter = new RepositorySecurityFilter(
        authentication,
        decisions,
        new FakeRepositoryDao(repository(
            "r-hosted", RepositoryFormat.R, RepositoryType.HOSTED)),
        new FakeAssetDao(existingPaths),
        terraformRegistry(Set.of()),
        new ForwardedHeaderPolicy(""),
        new NexusLegacyUiCompatibility(false));
    ChainState chain = new ChainState();

    filter.doFilter(
        request("PUT", "/repository/r-hosted/" + path),
        new MockHttpServletResponse(),
        chain);

    assertEquals(1, chain.calls);
    assertEquals(expected, decisions.permission.action());
  }

  @Test
  void openVsxGalleryPostRoutesRequireReadButPublishRequiresAdd() throws Exception {
    assertOpenVsxPostAction("vscode/gallery/extensionquery", PermissionAction.READ);
    assertOpenVsxPostAction("vscode/item", PermissionAction.READ);
    assertOpenVsxPostAction("api/-/publish", PermissionAction.ADD);
  }

  private static void assertOpenVsxPostAction(String path, PermissionAction expected)
      throws Exception {
    StubAuthenticationService authentication =
        new StubAuthenticationService(Optional.of(subject("alice")));
    RecordingDecisionService decisions = new RecordingDecisionService(AccessDecision.allow());
    RepositorySecurityFilter filter = new RepositorySecurityFilter(
        authentication,
        decisions,
        new FakeRepositoryDao(repository(
            "openvsx-hosted", RepositoryFormat.OPENVSX, RepositoryType.HOSTED)),
        new FakeAssetDao(Set.of()),
        terraformRegistry(Set.of()),
        new ForwardedHeaderPolicy(""),
        new NexusLegacyUiCompatibility(false));
    ChainState chain = new ChainState();

    filter.doFilter(
        request("POST", "/repository/openvsx-hosted/" + path),
        new MockHttpServletResponse(),
        chain);

    assertEquals(1, chain.calls);
    assertEquals(expected, decisions.permission.action());
  }

  private static RepositoryRecord openVsxGroup(long id, String name) {
    return new RepositoryRecord(
        id, name, RepositoryFormat.OPENVSX, RepositoryType.GROUP,
        "openvsx-group", true, 1L, null, null, null, null, null, true,
        Map.of("group", Map.of("writeRepository", "openvsx-hosted")));
  }

  private static RepositoryRecord openVsxRepository(long id, String name, RepositoryType type) {
    return new RepositoryRecord(
        id, name, RepositoryFormat.OPENVSX, type,
        "openvsx-" + type.name().toLowerCase(), true, 1L,
        null, null, null, null, null, true, Map.of());
  }

  @Test
  void openVsxGroupPublishRequiresAuthenticationBeforeTheMemberIsUsed() throws Exception {
    RepositoryRecord group = openVsxGroup(10L, "openvsx-group");
    RepositoryRecord member = openVsxRepository(11L, "openvsx-hosted", RepositoryType.HOSTED);
    var dao = new FakeGroupRepositoryDao(group, member);
    StubAuthenticationService authentication = new StubAuthenticationService(Optional.empty());
    RepositorySecurityFilter filter = filter(
        authentication,
        new RecordingDecisionService(AccessDecision.allow()),
        dao,
        false);
    filter.setGroupWriteTargetService(
        new com.github.klboke.kkrepo.server.repositories.GroupWriteTargetService(dao));
    ResponseState response = new ResponseState();
    ChainState chain = new ChainState();

    filter.doFilter(
        request("POST", "/repository/openvsx-group/api/-/publish"),
        response.proxy(),
        chain);

    // The publish route through a group is a supported write, so the invalid-route bypass must
    // not skip authentication: an unauthenticated publish is challenged, never forwarded.
    assertEquals(1, authentication.openVsxCalls);
    assertEquals(0, chain.calls);
    assertEquals(HttpServletResponse.SC_UNAUTHORIZED, response.status);
    assertEquals(
        "Bearer realm=\"openvsx\", message=\"Authentication required\"",
        response.headers.get("WWW-Authenticate"));
  }

  @Test
  void openVsxGroupPublishEvaluatesAddPermissionAgainstTheSelectedMember() throws Exception {
    RepositoryRecord group = openVsxGroup(10L, "openvsx-group");
    RepositoryRecord member = openVsxRepository(11L, "openvsx-hosted", RepositoryType.HOSTED);
    var dao = new FakeGroupRepositoryDao(group, member);
    StubAuthenticationService authentication =
        new StubAuthenticationService(Optional.of(subject("alice")));
    authentication.openVsxAuthenticated = Optional.of(subject("alice"));
    RecordingDecisionService decisions =
        new RecordingDecisionService(AccessDecision.deny("lacking add"));
    RepositorySecurityFilter filter = filter(authentication, decisions, dao, false);
    filter.setGroupWriteTargetService(
        new com.github.klboke.kkrepo.server.repositories.GroupWriteTargetService(dao));
    ResponseState response = new ResponseState();
    ChainState chain = new ChainState();

    filter.doFilter(
        request("POST", "/repository/openvsx-group/api/-/publish"),
        response.proxy(),
        chain);

    // A subject without ADD permission on the selected member is rejected before publication.
    assertEquals(0, chain.calls);
    assertEquals(HttpServletResponse.SC_FORBIDDEN, response.status);
    assertEquals(PermissionAction.ADD, decisions.permission.action());
  }

  private static TerraformRegistryDao terraformRegistry(Set<String> publishedPlatforms) {
    return (TerraformRegistryDao) Proxy.newProxyInstance(
        RepositorySecurityFilterTest.class.getClassLoader(),
        new Class<?>[] {TerraformRegistryDao.class},
        (proxy, method, args) -> {
          if ("listProviderPlatforms".equals(method.getName())) {
            long repositoryId = (Long) args[0];
            String namespace = (String) args[1];
            String type = (String) args[2];
            String version = (String) args[3];
            return publishedPlatforms.stream().map(platform -> {
              String[] parts = platform.split("/", 2);
              String filename = "terraform-provider-" + type + "_" + version + "_"
                  + parts[0] + "_" + parts[1] + ".zip";
              return new TerraformRegistryDao.ProviderPlatform(
                  repositoryId, namespace, type, version, parts[0], parts[1], filename,
                  "v1/providers/" + namespace + "/" + type + "/" + version + "/package/"
                      + parts[0] + "/" + filename,
                  "sha256", "5.0", 1L, Instant.EPOCH);
            }).toList();
          }
          throw new UnsupportedOperationException(method.getName());
        });
  }

  private static void assertRepositoryPathAction(
      RepositoryRecord repository,
      String method,
      String uri,
      PermissionAction action) throws Exception {
    StubAuthenticationService authentication = new StubAuthenticationService(Optional.of(subject("alice")));
    RecordingDecisionService decisions = new RecordingDecisionService(AccessDecision.allow());
    RepositorySecurityFilter filter = filter(
        authentication,
        decisions,
        new FakeRepositoryDao(repository),
        false);
    ResponseState response = new ResponseState();
    ChainState chain = new ChainState();

    filter.doFilter(request(method, uri), response.proxy(), chain);

    assertEquals(1, chain.calls);
    assertEquals(action, decisions.permission.action());
  }

  private static void assertCargoRouteAction(String method, String uri, PermissionAction action) throws Exception {
    StubAuthenticationService authentication = new StubAuthenticationService(Optional.of(subject("alice")));
    RecordingDecisionService decisions = new RecordingDecisionService(AccessDecision.allow());
    RepositorySecurityFilter filter = filter(
        authentication,
        decisions,
        new FakeRepositoryDao(cargoRepository("cargo-hosted", false)),
        false);
    ResponseState response = new ResponseState();
    ChainState chain = new ChainState();

    filter.doFilter(request(method, uri), response.proxy(), chain);

    assertEquals(1, chain.calls);
    assertEquals(action, decisions.permission.action());
  }

  private static void assertPubRouteAction(String method, String uri, PermissionAction action) throws Exception {
    StubAuthenticationService authentication = new StubAuthenticationService(Optional.empty());
    authentication.pubAuthenticated = Optional.of(subject("alice"));
    RecordingDecisionService decisions = new RecordingDecisionService(AccessDecision.allow());
    RepositorySecurityFilter filter = filter(
        authentication,
        decisions,
        new FakeRepositoryDao(repository("pub-hosted", RepositoryFormat.PUB, RepositoryType.HOSTED)),
        false);
    ResponseState response = new ResponseState();
    ChainState chain = new ChainState();

    filter.doFilter(request(method, uri), response.proxy(), chain);

    assertEquals(1, chain.calls);
    assertEquals(action, decisions.permission.action());
  }

  private static void assertInvalidPubPublishRoutePassesThrough(RepositoryRecord repository) throws Exception {
    StubAuthenticationService authentication = new StubAuthenticationService(Optional.empty());
    RecordingDecisionService decisions = new RecordingDecisionService(AccessDecision.deny("should not decide"));
    RepositorySecurityFilter filter = filter(
        authentication,
        decisions,
        new FakeRepositoryDao(repository),
        false);
    ResponseState response = new ResponseState();
    ChainState chain = new ChainState();

    filter.doFilter(
        request("GET", "/repository/" + repository.name() + "/api/packages/versions/new"),
        response.proxy(),
        chain);

    assertEquals(0, authentication.pubCalls);
    assertEquals(0, decisions.decisions);
    assertEquals(1, chain.calls);
    assertEquals(0, response.status);
  }

  private static void assertCargoPublishRouteDoesNotFallBackToEditWhenAddDenied() throws Exception {
    StubAuthenticationService authentication = new StubAuthenticationService(Optional.of(subject("alice")));
    RecordingDecisionService decisions = new RecordingDecisionService(AccessDecision.deny("missing add")) {
      @Override
      public AccessDecision decide(PermissionSubject subject, RepositoryPermission permission) {
        super.decide(subject, permission);
        return permission.action() == PermissionAction.EDIT
            ? AccessDecision.allow()
            : AccessDecision.deny("missing add");
      }
    };
    RepositorySecurityFilter filter = filter(
        authentication,
        decisions,
        new FakeRepositoryDao(cargoRepository("cargo-hosted", false)),
        false);
    ResponseState response = new ResponseState();
    ChainState chain = new ChainState();

    filter.doFilter(request("PUT", "/repository/cargo-hosted/api/v1/crates/new"), response.proxy(), chain);

    assertEquals(0, chain.calls);
    assertEquals(1, decisions.decisions);
    assertEquals(PermissionAction.ADD, decisions.permission.action());
    assertEquals(HttpServletResponse.SC_FORBIDDEN, response.status);
  }

  private static void assertComponentUploadRequiresAdd(
      HttpServletRequest request, String repositoryName, RepositoryFormat format) throws Exception {
    StubAuthenticationService authentication =
        new StubAuthenticationService(Optional.of(subject("alice")));
    RecordingDecisionService decisions = new RecordingDecisionService(
        AccessDecision.deny("missing add")) {
      @Override
      public AccessDecision decide(PermissionSubject subject, RepositoryPermission permission) {
        super.decide(subject, permission);
        return permission.action() == PermissionAction.EDIT
            ? AccessDecision.allow()
            : AccessDecision.deny("missing add");
      }
    };
    RepositorySecurityFilter filter = filter(
        authentication,
        decisions,
        new FakeRepositoryDao(repository(
            repositoryName, format, RepositoryType.HOSTED)),
        false,
        true);
    MockHttpServletResponse response = new MockHttpServletResponse();
    ChainState chain = new ChainState();

    filter.doFilter(request, response, chain);

    assertEquals(0, chain.calls);
    assertEquals(1, decisions.decisions);
    assertEquals(PermissionAction.ADD, decisions.permission.action());
    assertEquals(repositoryName, decisions.permission.repository());
    assertEquals(HttpServletResponse.SC_FORBIDDEN, response.getStatus());
  }

  private static RepositoryRecord repository(String name) {
    return repository(name, RepositoryFormat.MAVEN2);
  }

  private static RepositoryRecord repository(String name, RepositoryFormat format) {
    return repository(name, format, RepositoryType.GROUP);
  }

  private static RepositoryRecord repository(String name, RepositoryFormat format, RepositoryType type) {
    return repository(name, format, type, true);
  }

  private static RepositoryRecord repository(String name, RepositoryFormat format, RepositoryType type, boolean online) {
    return new RepositoryRecord(
        1L,
        name,
        format,
        type,
        format.name().toLowerCase() + "-" + type.name().toLowerCase(),
        online,
        1L,
        null,
        null,
        null,
        null,
        null,
        true,
        Map.of());
  }

  private static RepositoryRecord cargoRepository(String name, boolean requireAuthentication) {
    return new RepositoryRecord(
        1L,
        name,
        RepositoryFormat.CARGO,
        RepositoryType.HOSTED,
        "cargo-hosted",
        true,
        1L,
        null,
        null,
        null,
        null,
        null,
        true,
        Map.of("cargo", Map.of("requireAuthentication", requireAuthentication)));
  }

  private static HttpServletRequest request(String method, String uri) {
    return request(method, uri, Map.of());
  }

  private static HttpServletRequest request(String method, String uri, Map<String, String> parameters) {
    return request(method, uri, parameters, Map.of(), null, null, null, 0);
  }

  private static HttpServletRequest request(
      String method,
      String uri,
      Map<String, String> parameters,
      Map<String, String> headers,
      String remoteAddr,
      String scheme,
      String serverName,
      int serverPort) {
    Map<String, Object> attributes = new LinkedHashMap<>();
    return (HttpServletRequest) Proxy.newProxyInstance(
        RepositorySecurityFilterTest.class.getClassLoader(),
        new Class<?>[] {HttpServletRequest.class},
        (proxy, invoked, args) -> switch (invoked.getName()) {
          case "getMethod" -> method;
          case "getRequestURI" -> uri;
          case "getContextPath" -> "";
          case "getParameter" -> parameters.get(String.valueOf(args[0]));
          case "getHeader" -> headers.get(String.valueOf(args[0]));
          case "getRemoteAddr" -> remoteAddr;
          case "getScheme" -> scheme;
          case "getServerName" -> serverName;
          case "getServerPort" -> serverPort;
          case "getDispatcherType" -> DispatcherType.REQUEST;
          case "getAttribute" -> attributes.get(String.valueOf(args[0]));
          case "setAttribute" -> {
            attributes.put(String.valueOf(args[0]), args[1]);
            yield null;
          }
          case "removeAttribute" -> {
            attributes.remove(String.valueOf(args[0]));
            yield null;
          }
          case "toString" -> method + " " + uri;
          default -> primitiveDefault(invoked.getReturnType());
        });
  }

  private static Object primitiveDefault(Class<?> type) {
    if (boolean.class.equals(type)) {
      return false;
    }
    if (int.class.equals(type) || long.class.equals(type) || short.class.equals(type) || byte.class.equals(type)) {
      return 0;
    }
    if (char.class.equals(type)) {
      return '\0';
    }
    return null;
  }

  private static class StubAuthenticationService extends SecurityAuthenticationService {
    private final Optional<AuthenticatedSubject> authenticated;
    private final AuthenticatedSubject anonymous;
    private int calls;
    private int anonymousCalls;
    private Optional<AuthenticatedSubject> rubygemsAuthenticated = Optional.empty();
    private int rubygemsCalls;
    private Optional<AuthenticatedSubject> pubAuthenticated = Optional.empty();
    private int pubCalls;
    private Optional<AuthenticatedSubject> openVsxAuthenticated = Optional.empty();
    private int openVsxCalls;
    private Optional<AuthenticatedSubject> terraformAuthenticated = Optional.empty();
    private String terraformToken;
    private String terraformReplayToken;
    private boolean anonymousEnabled;

    private StubAuthenticationService(AuthenticatedSubject anonymous) {
      this(Optional.empty(), anonymous);
    }

    private StubAuthenticationService(Optional<AuthenticatedSubject> authenticated) {
      this(authenticated, null);
    }

    private StubAuthenticationService(Optional<AuthenticatedSubject> authenticated, AuthenticatedSubject anonymous) {
      super(new SecurityDaoAdapter(null, null), new ObjectMapper(), "X-Nexus-Plus-Token");
      this.authenticated = authenticated;
      this.anonymous = anonymous;
    }

    @Override
    public Optional<AuthenticatedSubject> authenticate(HttpServletRequest request) {
      calls++;
      return authenticated;
    }

    @Override
    public Optional<AuthenticatedSubject> authenticateRubygems(HttpServletRequest request) {
      rubygemsCalls++;
      return rubygemsAuthenticated;
    }

    @Override
    public Optional<AuthenticatedSubject> authenticatePub(HttpServletRequest request) {
      pubCalls++;
      return pubAuthenticated;
    }

    @Override
    public Optional<AuthenticatedSubject> authenticateOpenVsx(HttpServletRequest request) {
      openVsxCalls++;
      // Mirror the real service: Open VSX credentials first, then normal kkrepo credentials.
      return openVsxAuthenticated.isPresent() ? openVsxAuthenticated : authenticate(request);
    }

    @Override
    public Optional<AuthenticatedSubject> authenticateTerraformUrlToken(String token) {
      terraformToken = token;
      return terraformAuthenticated;
    }

    @Override
    public Optional<String> replayableTerraformUrlToken(
        HttpServletRequest request, AuthenticatedSubject authenticated) {
      return Optional.ofNullable(terraformReplayToken);
    }

    @Override
    public Optional<AuthenticatedSubject> authenticateAnonymous(HttpServletRequest request) {
      anonymousCalls++;
      return anonymousEnabled && anonymous != null ? Optional.of(anonymous) : Optional.empty();
    }
  }

  private static class RecordingDecisionService implements com.github.klboke.kkrepo.auth.AccessDecisionService {
    private final AccessDecision decision;
    private int decisions;
    private PermissionSubject subject;
    private RepositoryPermission permission;

    private RecordingDecisionService(AccessDecision decision) {
      this.decision = decision;
    }

    @Override
    public AccessDecision decide(PermissionSubject subject, RepositoryPermission permission) {
      decisions++;
      this.subject = subject;
      this.permission = permission;
      return decision;
    }
  }

  private static class FakeRepositoryDao extends RepositoryDaoAdapter {
    private final List<RepositoryRecord> repositories;

    private FakeRepositoryDao(RepositoryRecord... repositories) {
      super(null, null);
      this.repositories = List.of(repositories);
    }

    @Override
    public Optional<RepositoryRecord> findByName(String name) {
      return repositories.stream().filter(repository -> repository.name().equals(name)).findFirst();
    }
  }

  /** Group plus hosted member pair, so the write-target permission selection can be exercised. */
  private static final class FakeGroupRepositoryDao extends RepositoryDaoAdapter {
    private final RepositoryRecord group;
    private final RepositoryRecord member;

    private FakeGroupRepositoryDao(RepositoryRecord group, RepositoryRecord member) {
      super(null, null);
      this.group = group;
      this.member = member;
    }

    @Override
    public Optional<RepositoryRecord> findById(long id) {
      if (group.id() == id) return Optional.of(group);
      if (member.id() == id) return Optional.of(member);
      return Optional.empty();
    }

    @Override
    public Optional<RepositoryRecord> findByName(String name) {
      if (group.name().equals(name)) return Optional.of(group);
      if (member.name().equals(name)) return Optional.of(member);
      return Optional.empty();
    }

    @Override
    public java.util.List<RepositoryRecord> listMembers(long repositoryId) {
      return repositoryId == group.id() ? java.util.List.of(member) : java.util.List.of();
    }
  }

  private static final class FakeAssetDao extends AssetDaoAdapter {
    private final Set<String> existingPaths;

    private FakeAssetDao(Set<String> existingPaths) {
      this.existingPaths = existingPaths;
    }

    @Override
    public Optional<AssetRecord> findAssetByPath(long repositoryId, String path) {
      if (!existingPaths.contains(path)) return Optional.empty();
      return Optional.of(new AssetRecord(
          1L, repositoryId, null, null, RepositoryFormat.CONDA, path, new byte[32],
          path.substring(path.lastIndexOf('/') + 1), "conda", "application/octet-stream", 1L,
          null, Instant.EPOCH, Map.of()));
    }

    @Override
    public List<AssetRecord> listAssetsByPrefix(long repositoryId, String prefix) {
      return existingPaths.stream()
          .filter(path -> path.startsWith(prefix))
          .map(path -> new AssetRecord(
              1L, repositoryId, null, null, RepositoryFormat.TERRAFORM, path, new byte[32],
              path.substring(path.lastIndexOf('/') + 1), "terraform", "application/zip", 1L,
              null, Instant.EPOCH, Map.of()))
          .toList();
    }
  }

  private static final class RecordingPypiHostedService extends PypiHostedService {
    private String requestedPath;

    private RecordingPypiHostedService() {
      super(null, null, null, null, null, null, null, 0);
    }

    @Override
    public RepositoryResponse getPackage(RepositoryRuntime runtime, String path, boolean headOnly) {
      requestedPath = path;
      return RepositoryResponse.noBody(200);
    }
  }

  private static class ResponseState {
    private int status;
    private String message;
    private final Map<String, String> headers = new LinkedHashMap<>();

    private HttpServletResponse proxy() {
      return (HttpServletResponse) Proxy.newProxyInstance(
          RepositorySecurityFilterTest.class.getClassLoader(),
          new Class<?>[] {HttpServletResponse.class},
          (proxy, invoked, args) -> {
            if ("sendError".equals(invoked.getName())) {
              status = (Integer) args[0];
              message = args.length > 1 ? String.valueOf(args[1]) : null;
              return null;
            }
            if ("setHeader".equals(invoked.getName())) {
              headers.put(String.valueOf(args[0]), String.valueOf(args[1]));
              return null;
            }
            if ("toString".equals(invoked.getName())) {
              return "ResponseState";
            }
            return primitiveDefault(invoked.getReturnType());
          });
    }
  }

  private static class ChainState implements FilterChain {
    private int calls;

    @Override
    public void doFilter(jakarta.servlet.ServletRequest request, jakarta.servlet.ServletResponse response) {
      calls++;
      assertSame(request.getAttribute(AuthenticatedSubject.REQUEST_ATTRIBUTE), request.getAttribute(AuthenticatedSubject.REQUEST_ATTRIBUTE));
    }
  }
}
