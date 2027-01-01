package com.github.klboke.kkrepo.server.security;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.klboke.kkrepo.auth.AccessDecision;
import com.github.klboke.kkrepo.auth.PermissionSubject;
import com.github.klboke.kkrepo.persistence.jdbc.api.SecurityDao;
import com.github.klboke.kkrepo.server.support.dao.SecurityDaoAdapter;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.FilterChain;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.lang.reflect.Proxy;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.core.annotation.Order;
import org.springframework.session.web.http.SessionRepositoryFilter;

class SecurityManagementFilterTest {

  @ParameterizedTest
  @CsvSource({
      "GET, /internal/security/scanning/summary, nexus:security-scanning:read",
      "GET, /internal/security/scanning/findings, nexus:security-scanning:read",
      "GET, /internal/security/scanning/sboms/1, nexus:security-scanning:read",
      "PUT, /internal/security/scanning/repositories/1/config, nexus:security-scanning:update",
      "POST, /internal/security/scanning/assets/1/rescan, nexus:security-scanning:update",
      "POST, /internal/security/scanning/tasks/1/retry, nexus:security-scanning:update",
      "POST, /internal/security/scanning/tasks/1/cancel, nexus:security-scanning:update",
      "POST, /internal/security/scanning/policies, nexus:security-scanning:update",
      "DELETE, /internal/security/scanning/policies/1, nexus:security-scanning:update",
      "POST, /internal/security/scanning/waivers, nexus:security-scanning-waivers:create",
      "POST, /internal/security/scanning/waivers/package, nexus:security-scanning-waivers:create",
      "GET, /internal/security/scanning/waivers/package-context, nexus:security-scanning:read",
      "POST, /internal/security/scanning/waivers/other, nexus:security-scanning:update",
      "DELETE, /internal/security/scanning/waivers/1, nexus:security-scanning-waivers:delete"
  })
  void scanReaderCanReadButCannotInvokeMutationEndpoints(
      String method, String path, String permission) throws Exception {
    var authentication = new StubAuthenticationService(Optional.of(subject("scan-reader")));
    RecordingSecurityService security = new RecordingSecurityService(AccessDecision.deny("read only")) {
      @Override
      public AccessDecision decide(PermissionSubject subject, String requested) {
        super.decide(subject, requested);
        return requested.equals("nexus:security-scanning:read")
            ? AccessDecision.allow() : AccessDecision.deny("read only");
      }
    };
    var response = new ResponseState();
    var chain = new ChainState();
    filter(authentication, security, true).doFilter(request(method, path), response.proxy(), chain);
    assertEquals(permission, security.requestedPermission);
    assertEquals(method.equals("GET") ? 1 : 0, chain.calls);
    if (!method.equals("GET")) assertEquals(403, response.status);
  }

  @ParameterizedTest
  @CsvSource({
      "/service/rest/v1/%73ecurity/users, nexus:users:read",
      "/service/rest/v1/blobstores, nexus:blobstores:read",
      "/service/rest/v1/%62lobstores/file/foo, nexus:blobstores:read",
      "/service/rest/v1/status/check, nexus:metrics:read",
      "/service/rest/beta/status/check/cluster, nexus:metrics:read",
      "/service/rest/v1/routing-rules, nexus:*",
      "/service/rest/v1/%72outing-rules/rule, nexus:*",
      "/service/rest/v1/routing-rules;x/rule, nexus:*",
      "/internal/routing-rules/preview, nexus:*",
      "/service;x/rest;y/v1;z/security;w/users;q, nexus:users:read",
      "/internal/%73ecurity/ldap, nexus:ldap:read",
      "/%69nternal/security/ldap, nexus:ldap:read",
      "/service/rest/internal/ui/%73ecurity/users, nexus:users:read",
      "/service/rest/v1/security/api-keys/current%2F123, nexus:apikey:read",
      "/internal/security/api-keys/current%2F123, nexus:apikey:read"
  })
  void alternativePathsRequireTheMappedPermission(String path, String permission) throws Exception {
    StubAuthenticationService authentication = new StubAuthenticationService(Optional.of(subject("alice")));
    RecordingSecurityService security = new RecordingSecurityService(AccessDecision.deny("not permitted"));
    ResponseState response = new ResponseState();
    ChainState chain = new ChainState();

    filter(authentication, security, true).doFilter(request("GET", path), response.proxy(), chain);

    assertEquals(permission, security.requestedPermission);
    assertEquals(403, response.status);
    assertEquals(0, chain.calls);
  }

  @ParameterizedTest
  @CsvSource({
      "POST, /service/rest/v1/blobstores/file, nexus:blobstores:create",
      "PUT, /service/rest/v1/blobstores;x/s3/foo, nexus:blobstores:update",
      "DELETE, /service/rest/v1/blobstores/foo, nexus:blobstores:delete"
  })
  void nexusStoreMutationsUseExistingCrudPermissions(String method, String path, String permission) throws Exception {
    var security = new RecordingSecurityService(AccessDecision.deny("not permitted"));
    var response = new ResponseState();
    var chain = new ChainState();
    filter(new StubAuthenticationService(Optional.of(subject("reader"))), security, false)
        .doFilter(request(method, path), response.proxy(), chain);
    assertEquals(permission, security.requestedPermission);
    assertEquals(403, response.status);
    assertEquals(0, chain.calls);
  }

  @ParameterizedTest
  @CsvSource({
      "/service/rest/v1/repositories",
      "/service/rest/v1/repositorySettings",
      "/service/rest/v1/%72epositories/raw/hosted/foo",
      "/service/rest/v1/blobstores",
      "/service/rest/beta/status/check/cluster"
  })
  void nexusManagementDoesNotFallThroughToAnonymousAccess(String path) throws Exception {
    var security = new RecordingSecurityService(AccessDecision.allow());
    var response = new ResponseState();
    var chain = new ChainState();
    filter(new StubAuthenticationService(Optional.empty()), security, false)
        .doFilter(request("GET", path), response.proxy(), chain);
    assertEquals(401, response.status);
    assertEquals(0, chain.calls);
  }

  @Test
  void managementFilterRunsAfterSpringSessionRepositoryFilter() {
    Order order = SecurityManagementFilter.class.getAnnotation(Order.class);

    assertEquals(SecurityManagementFilter.FILTER_ORDER, order.value());
    assertTrue(order.value() > SessionRepositoryFilter.DEFAULT_ORDER);
  }

  @Test
  void selectorPreviewAlwaysAuthenticatesEvenWithLegacyUiDisabled() throws Exception {
    for (boolean legacy : java.util.List.of(false, true)) {
      for (String path : java.util.List.of("/service/rest/internal/ui/content-selectors/preview",
          "/internal/security/content-selectors/options")) {
        var authentication = new StubAuthenticationService(Optional.empty());
        var security = new RecordingSecurityService(AccessDecision.allow());
        var response = new ResponseState();
        var chain = new ChainState();
        filter(authentication, security, legacy).doFilter(request("POST", path), response.proxy(), chain);
        assertEquals(401, response.status);
        assertEquals(0, chain.calls);
      }
    }
  }

  @Test
  void currentApiKeysRequireAuthenticationOnly() throws Exception {
    AuthenticatedSubject subject = subject("alice");
    StubAuthenticationService authentication = new StubAuthenticationService(Optional.of(subject));
    RecordingSecurityService security = new RecordingSecurityService(AccessDecision.deny("should not be checked"));
    SecurityManagementFilter filter = filter(authentication, security, false);
    ResponseState response = new ResponseState();
    ChainState chain = new ChainState();
    HttpServletRequest request = request("GET", "/service/rest/v1/security/api-keys/current");

    filter.doFilter(request, response.proxy(), chain);

    assertEquals(1, authentication.calls);
    assertEquals(0, security.decisions);
    assertEquals(1, chain.calls);
    assertSame(subject, request.getAttribute(AuthenticatedSubject.REQUEST_ATTRIBUTE));
    assertEquals(0, response.status);
  }

  @Test
  void internalUiPermissionsRequireAuthenticationOnly() throws Exception {
    AuthenticatedSubject subject = subject("alice");
    StubAuthenticationService authentication = new StubAuthenticationService(Optional.of(subject));
    RecordingSecurityService security = new RecordingSecurityService(AccessDecision.deny("should not be checked"));
    SecurityManagementFilter filter = filter(authentication, security, true);
    ResponseState response = new ResponseState();
    ChainState chain = new ChainState();
    HttpServletRequest request = request("GET", "/service/rest/internal/ui/security/permissions");

    filter.doFilter(request, response.proxy(), chain);

    assertEquals(1, authentication.calls);
    assertEquals(0, security.decisions);
    assertEquals(1, chain.calls);
    assertSame(subject, request.getAttribute(AuthenticatedSubject.REQUEST_ATTRIBUTE));
    assertEquals(0, response.status);
  }

  @Test
  void internalUiPermissionsFallThroughWhenLegacyUiDisabled() throws Exception {
    StubAuthenticationService authentication = new StubAuthenticationService(Optional.empty());
    RecordingSecurityService security = new RecordingSecurityService(AccessDecision.deny("should not be checked"));
    SecurityManagementFilter filter = filter(authentication, security, false);
    ResponseState response = new ResponseState();
    ChainState chain = new ChainState();
    HttpServletRequest request = request("GET", "/service/rest/internal/ui/security/permissions");

    filter.doFilter(request, response.proxy(), chain);

    assertEquals(0, authentication.calls);
    assertEquals(0, security.decisions);
    assertEquals(1, chain.calls);
    assertEquals(0, response.status);
  }

  @Test
  void internalPermissionsRequireAuthenticationOnly() throws Exception {
    AuthenticatedSubject subject = subject("alice");
    StubAuthenticationService authentication = new StubAuthenticationService(Optional.of(subject));
    RecordingSecurityService security = new RecordingSecurityService(AccessDecision.deny("should not be checked"));
    SecurityManagementFilter filter = filter(authentication, security, false);
    ResponseState response = new ResponseState();
    ChainState chain = new ChainState();
    HttpServletRequest request = request("GET", "/internal/security/permissions");

    filter.doFilter(request, response.proxy(), chain);

    assertEquals(1, authentication.calls);
    assertEquals(0, security.decisions);
    assertEquals(1, chain.calls);
    assertSame(subject, request.getAttribute(AuthenticatedSubject.REQUEST_ATTRIBUTE));
    assertEquals(0, response.status);
  }

  @Test
  void internalSessionRequiresAuthenticationOnly() throws Exception {
    AuthenticatedSubject subject = subject("alice");
    StubAuthenticationService authentication = new StubAuthenticationService(Optional.of(subject));
    RecordingSecurityService security = new RecordingSecurityService(AccessDecision.deny("should not be checked"));
    SecurityManagementFilter filter = filter(authentication, security, false);
    ResponseState response = new ResponseState();
    ChainState chain = new ChainState();
    HttpServletRequest request = request("GET", "/internal/security/session");

    filter.doFilter(request, response.proxy(), chain);

    assertEquals(1, authentication.calls);
    assertEquals(0, security.decisions);
    assertEquals(1, chain.calls);
    assertSame(subject, request.getAttribute(AuthenticatedSubject.REQUEST_ATTRIBUTE));
    assertEquals(0, response.status);
  }

  @Test
  void currentUserAccountRestRequiresAuthenticationOnly() throws Exception {
    AuthenticatedSubject subject = subject("alice");
    StubAuthenticationService authentication = new StubAuthenticationService(Optional.of(subject));
    RecordingSecurityService security = new RecordingSecurityService(AccessDecision.deny("should not be checked"));
    SecurityManagementFilter filter = filter(authentication, security, true);
    ResponseState response = new ResponseState();
    ChainState chain = new ChainState();
    HttpServletRequest request = request("PUT", "/service/rest/internal/ui/user");

    filter.doFilter(request, response.proxy(), chain);

    assertEquals(1, authentication.calls);
    assertEquals(0, security.decisions);
    assertEquals(1, chain.calls);
    assertSame(subject, request.getAttribute(AuthenticatedSubject.REQUEST_ATTRIBUTE));
    assertEquals(0, response.status);
  }

  @Test
  void currentUserAccountPasswordRequiresChangePasswordPermission() throws Exception {
    StubAuthenticationService authentication = new StubAuthenticationService(Optional.of(subject("admin")));
    RecordingSecurityService security = new RecordingSecurityService(AccessDecision.deny("missing permission"));
    SecurityManagementFilter filter = filter(authentication, security, true);
    ResponseState response = new ResponseState();
    ChainState chain = new ChainState();

    filter.doFilter(
        request("PUT", "/service/rest/internal/ui/user/admin/password"),
        response.proxy(),
        chain);

    assertEquals(1, authentication.calls);
    assertEquals(1, security.decisions);
    assertEquals("nexus:userschangepw:create", security.requestedPermission);
    assertEquals(0, chain.calls);
    assertEquals(HttpServletResponse.SC_FORBIDDEN, response.status);
  }

  @Test
  void basicBrowserLoginRequiresAuthenticationOnly() throws Exception {
    AuthenticatedSubject subject = subject("alice");
    StubAuthenticationService authentication = new StubAuthenticationService(Optional.of(subject));
    RecordingSecurityService security = new RecordingSecurityService(AccessDecision.deny("should not be checked"));
    SecurityManagementFilter filter = filter(authentication, security, false);
    ResponseState response = new ResponseState();
    ChainState chain = new ChainState();
    HttpServletRequest request = request("GET", "/internal/security/basic/login");

    filter.doFilter(request, response.proxy(), chain);

    assertEquals(1, authentication.calls);
    assertEquals(0, security.decisions);
    assertEquals(1, chain.calls);
    assertSame(subject, request.getAttribute(AuthenticatedSubject.REQUEST_ATTRIBUTE));
    assertEquals(0, response.status);
  }

  @Test
  void raptureSessionCreateBypassesManagementFilterLikeNexusSessionServlet() throws Exception {
    StubAuthenticationService authentication = new StubAuthenticationService(Optional.empty());
    RecordingSecurityService security = new RecordingSecurityService(AccessDecision.deny("should not be checked"));
    SecurityManagementFilter filter = filter(authentication, security, true);
    ResponseState response = new ResponseState();
    ChainState chain = new ChainState();
    HttpServletRequest request = request("POST", "/service/rapture/session");

    filter.doFilter(request, response.proxy(), chain);

    assertEquals(0, authentication.calls);
    assertEquals(0, security.decisions);
    assertEquals(1, chain.calls);
    assertEquals(0, response.status);
  }

  @Test
  void raptureSessionDeleteBypassesAuthenticationLikeNexusLogout() throws Exception {
    StubAuthenticationService authentication = new StubAuthenticationService(Optional.empty());
    RecordingSecurityService security = new RecordingSecurityService(AccessDecision.deny("should not be checked"));
    SecurityManagementFilter filter = filter(authentication, security, true);
    ResponseState response = new ResponseState();
    ChainState chain = new ChainState();

    filter.doFilter(
        request("DELETE", "/service/rapture/session"),
        response.proxy(),
        chain);

    assertEquals(0, authentication.calls);
    assertEquals(0, security.decisions);
    assertEquals(1, chain.calls);
    assertEquals(0, response.status);
  }

  @Test
  void currentApiKeysRejectUnauthenticatedRequestsWithoutBrowserBasicChallenge() throws Exception {
    StubAuthenticationService authentication = new StubAuthenticationService(Optional.empty());
    RecordingSecurityService security = new RecordingSecurityService(AccessDecision.allow());
    SecurityManagementFilter filter = filter(authentication, security, false);
    ResponseState response = new ResponseState();
    ChainState chain = new ChainState();

    filter.doFilter(
        request("POST", "/internal/security/api-keys/current"),
        response.proxy(),
        chain);

    assertEquals(1, authentication.calls);
    assertEquals(0, security.decisions);
    assertEquals(0, chain.calls);
    assertEquals(HttpServletResponse.SC_UNAUTHORIZED, response.status);
    assertEquals(null, response.headers.get("WWW-Authenticate"));
  }

  @Test
  void internalSessionDoesNotTriggerBrowserBasicChallengeWhenUnauthenticated() throws Exception {
    StubAuthenticationService authentication = new StubAuthenticationService(Optional.empty());
    RecordingSecurityService security = new RecordingSecurityService(AccessDecision.allow());
    SecurityManagementFilter filter = filter(authentication, security, false);
    ResponseState response = new ResponseState();
    ChainState chain = new ChainState();

    filter.doFilter(
        request("GET", "/internal/security/session"),
        response.proxy(),
        chain);

    assertEquals(1, authentication.calls);
    assertEquals(0, chain.calls);
    assertEquals(HttpServletResponse.SC_UNAUTHORIZED, response.status);
    assertEquals(null, response.headers.get("WWW-Authenticate"));
  }

  @Test
  void internalUiRequestsDoNotTriggerBrowserBasicChallengeWhenUnauthenticated() throws Exception {
    StubAuthenticationService authentication = new StubAuthenticationService(Optional.empty());
    RecordingSecurityService security = new RecordingSecurityService(AccessDecision.allow());
    SecurityManagementFilter filter = filter(authentication, security, false);
    ResponseState response = new ResponseState();
    ChainState chain = new ChainState();

    filter.doFilter(
        request("GET", "/internal/blob-stores"),
        response.proxy(),
        chain);

    assertEquals(1, authentication.calls);
    assertEquals(0, chain.calls);
    assertEquals(HttpServletResponse.SC_UNAUTHORIZED, response.status);
    assertEquals(null, response.headers.get("WWW-Authenticate"));
  }

  @Test
  void internalUiBrowserNavigationsUseTrustedForwardedOriginWhenUnauthenticated() throws Exception {
    StubAuthenticationService authentication = new StubAuthenticationService(Optional.empty());
    RecordingSecurityService security = new RecordingSecurityService(AccessDecision.allow());
    SecurityManagementFilter filter = filter(authentication, security, false, "10.0.0.1");
    ResponseState response = new ResponseState();
    ChainState chain = new ChainState();

    filter.doFilter(
        request("GET", "/internal/blob-stores", Map.of(
            "Sec-Fetch-Mode", "navigate",
            "X-Forwarded-Proto", "https",
            "X-Forwarded-Host", "mirror.example.com",
            "X-Forwarded-Port", "8443"), Map.of(), "10.0.0.1"),
        response.proxy(),
        chain);

    assertEquals(1, authentication.calls);
    assertEquals(0, chain.calls);
    assertEquals(HttpServletResponse.SC_FOUND, response.status);
    assertEquals("https://mirror.example.com:8443/browse/?login=1#browse/welcome", response.redirect);
    assertEquals(null, response.headers.get("WWW-Authenticate"));
  }

  @Test
  void internalUiBrowserNavigationsAddTheServletContextPathOnce() throws Exception {
    StubAuthenticationService authentication = new StubAuthenticationService(Optional.empty());
    RecordingSecurityService security = new RecordingSecurityService(AccessDecision.allow());
    SecurityManagementFilter filter = filter(authentication, security, false, "10.0.0.1");
    ResponseState response = new ResponseState();
    ChainState chain = new ChainState();

    filter.doFilter(
        request("GET", "/kkrepo/internal/blob-stores", Map.of(
            "Sec-Fetch-Mode", "navigate",
            "X-Forwarded-Proto", "https",
            "X-Forwarded-Host", "mirror.example.com",
            "X-Forwarded-Port", "8443"), Map.of(), "10.0.0.1", "/kkrepo"),
        response.proxy(),
        chain);

    assertEquals(1, authentication.calls);
    assertEquals(0, chain.calls);
    assertEquals(HttpServletResponse.SC_FOUND, response.status);
    assertEquals("https://mirror.example.com:8443/kkrepo/browse/?login=1#browse/welcome",
        response.redirect);
  }

  @Test
  void internalUiBrowserNavigationsKeepTheServletContextPathForUntrustedPeers() throws Exception {
    StubAuthenticationService authentication = new StubAuthenticationService(Optional.empty());
    RecordingSecurityService security = new RecordingSecurityService(AccessDecision.allow());
    SecurityManagementFilter filter = filter(authentication, security, false);
    ResponseState response = new ResponseState();
    ChainState chain = new ChainState();

    filter.doFilter(
        request("GET", "/kkrepo/internal/blob-stores", Map.of(
            "Sec-Fetch-Mode", "navigate"), Map.of(), "192.0.2.10", "/kkrepo"),
        response.proxy(),
        chain);

    assertEquals(HttpServletResponse.SC_FOUND, response.status);
    assertEquals("/kkrepo/browse/?login=1#browse/welcome", response.redirect);
  }

  @Test
  void internalUiBrowserNavigationsRedirectToWelcomeWhenUnauthenticated() throws Exception {
    StubAuthenticationService authentication = new StubAuthenticationService(Optional.empty());
    RecordingSecurityService security = new RecordingSecurityService(AccessDecision.allow());
    SecurityManagementFilter filter = filter(authentication, security, false);
    ResponseState response = new ResponseState();
    ChainState chain = new ChainState();

    filter.doFilter(
        request("GET", "/internal/blob-stores", Map.of("Sec-Fetch-Mode", "navigate")),
        response.proxy(),
        chain);

    assertEquals(1, authentication.calls);
    assertEquals(0, chain.calls);
    assertEquals(HttpServletResponse.SC_FOUND, response.status);
    assertEquals("/browse/?login=1#browse/welcome", response.redirect);
    assertEquals(null, response.headers.get("WWW-Authenticate"));
  }

  @Test
  void serviceRestSecurityStillTriggersBasicChallengeWhenUnauthenticated() throws Exception {
    StubAuthenticationService authentication = new StubAuthenticationService(Optional.empty());
    RecordingSecurityService security = new RecordingSecurityService(AccessDecision.allow());
    SecurityManagementFilter filter = filter(authentication, security, false);
    ResponseState response = new ResponseState();
    ChainState chain = new ChainState();

    filter.doFilter(
        request("GET", "/service/rest/v1/security/roles"),
        response.proxy(),
        chain);

    assertEquals(1, authentication.calls);
    assertEquals(0, chain.calls);
    assertEquals(HttpServletResponse.SC_UNAUTHORIZED, response.status);
    assertEquals("Basic realm=\"kkrepo\"", response.headers.get("WWW-Authenticate"));
  }

  @Test
  void customLoginEndpointsBypassManagementFilter() throws Exception {
    StubAuthenticationService authentication = new StubAuthenticationService(Optional.empty());
    RecordingSecurityService security = new RecordingSecurityService(AccessDecision.deny("should not be checked"));
    SecurityManagementFilter filter = filter(authentication, security, false);

    ResponseState optionsResponse = new ResponseState();
    ChainState optionsChain = new ChainState();
    filter.doFilter(
        request("GET", "/internal/security/login/options"),
        optionsResponse.proxy(),
        optionsChain);

    ResponseState loginResponse = new ResponseState();
    ChainState loginChain = new ChainState();
    filter.doFilter(
        request("POST", "/internal/security/login"),
        loginResponse.proxy(),
        loginChain);

    assertEquals(0, authentication.calls);
    assertEquals(0, security.decisions);
    assertEquals(1, optionsChain.calls);
    assertEquals(1, loginChain.calls);
    assertEquals(0, optionsResponse.status);
    assertEquals(0, loginResponse.status);
  }

  @Test
  void adminBootstrapEndpointsBypassManagementFilter() throws Exception {
    StubAuthenticationService authentication = new StubAuthenticationService(Optional.empty());
    RecordingSecurityService security = new RecordingSecurityService(AccessDecision.deny("should not be checked"));
    SecurityManagementFilter filter = filter(authentication, security, false);

    ResponseState statusResponse = new ResponseState();
    ChainState statusChain = new ChainState();
    filter.doFilter(
        request("GET", "/internal/security/bootstrap"),
        statusResponse.proxy(),
        statusChain);

    ResponseState createResponse = new ResponseState();
    ChainState createChain = new ChainState();
    filter.doFilter(
        request("POST", "/internal/security/bootstrap/admin"),
        createResponse.proxy(),
        createChain);

    assertEquals(0, authentication.calls);
    assertEquals(0, security.decisions);
    assertEquals(1, statusChain.calls);
    assertEquals(1, createChain.calls);
    assertEquals(0, statusResponse.status);
    assertEquals(0, createResponse.status);
  }

  @Test
  void uiContextBypassesManagementFilterSoItCanRepresentAnonymousState() throws Exception {
    StubAuthenticationService authentication = new StubAuthenticationService(Optional.empty());
    RecordingSecurityService security = new RecordingSecurityService(AccessDecision.deny("should not be checked"));
    SecurityManagementFilter filter = filter(authentication, security, false);
    ResponseState response = new ResponseState();
    ChainState chain = new ChainState();

    filter.doFilter(
        request("GET", "/internal/security/context"),
        response.proxy(),
        chain);

    assertEquals(0, authentication.calls);
    assertEquals(0, security.decisions);
    assertEquals(1, chain.calls);
    assertEquals(0, response.status);
  }

  @Test
  void uiSettingsReadBypassesManagementFilterForEarlyLocalization() throws Exception {
    StubAuthenticationService authentication = new StubAuthenticationService(Optional.empty());
    RecordingSecurityService security = new RecordingSecurityService(AccessDecision.deny("should not be checked"));
    SecurityManagementFilter filter = filter(authentication, security, false);
    ResponseState response = new ResponseState();
    ChainState chain = new ChainState();

    filter.doFilter(
        request("GET", "/internal/ui-settings"),
        response.proxy(),
        chain);

    assertEquals(0, authentication.calls);
    assertEquals(0, security.decisions);
    assertEquals(1, chain.calls);
    assertEquals(0, response.status);
  }

  @Test
  void uiSettingsUpdateRequiresSettingsUpdatePermission() throws Exception {
    StubAuthenticationService authentication = new StubAuthenticationService(Optional.of(subject("admin")));
    RecordingSecurityService security = new RecordingSecurityService(AccessDecision.deny("missing permission"));
    SecurityManagementFilter filter = filter(authentication, security, false);
    ResponseState response = new ResponseState();
    ChainState chain = new ChainState();

    filter.doFilter(
        request("PUT", "/internal/ui-settings"),
        response.proxy(),
        chain);

    assertEquals(1, authentication.calls);
    assertEquals(1, security.decisions);
    assertEquals("nexus:settings:update", security.requestedPermission);
    assertEquals(0, chain.calls);
    assertEquals(HttpServletResponse.SC_FORBIDDEN, response.status);
  }

  @Test
  void adminApiKeysStillRequireApiKeyManagementPermission() throws Exception {
    StubAuthenticationService authentication = new StubAuthenticationService(Optional.of(subject("admin")));
    RecordingSecurityService security = new RecordingSecurityService(AccessDecision.deny("missing permission"));
    SecurityManagementFilter filter = filter(authentication, security, false);
    ResponseState response = new ResponseState();
    ChainState chain = new ChainState();

    filter.doFilter(
        request("GET", "/service/rest/v1/security/api-keys"),
        response.proxy(),
        chain);

    assertEquals(1, authentication.calls);
    assertEquals(1, security.decisions);
    assertEquals("nexus:apikey:read", security.requestedPermission);
    assertEquals(0, chain.calls);
    assertEquals(HttpServletResponse.SC_FORBIDDEN, response.status);
  }

  @Test
  void serviceRestAnonymousReadRequiresSettingsReadPermission() throws Exception {
    StubAuthenticationService authentication = new StubAuthenticationService(Optional.of(subject("admin")));
    RecordingSecurityService security = new RecordingSecurityService(AccessDecision.deny("missing permission"));
    SecurityManagementFilter filter = filter(authentication, security, false);
    ResponseState response = new ResponseState();
    ChainState chain = new ChainState();

    filter.doFilter(
        request("GET", "/service/rest/v1/security/anonymous"),
        response.proxy(),
        chain);

    assertEquals(1, authentication.calls);
    assertEquals(1, security.decisions);
    assertEquals("nexus:settings:read", security.requestedPermission);
    assertEquals(0, chain.calls);
    assertEquals(HttpServletResponse.SC_FORBIDDEN, response.status);
  }

  @Test
  void auditLogReadRequiresSettingsReadPermission() throws Exception {
    StubAuthenticationService authentication = new StubAuthenticationService(Optional.of(subject("admin")));
    RecordingSecurityService security = new RecordingSecurityService(AccessDecision.deny("missing permission"));
    SecurityManagementFilter filter = filter(authentication, security, false);
    ResponseState response = new ResponseState();
    ChainState chain = new ChainState();

    filter.doFilter(
        request("GET", "/internal/security/audit-log"),
        response.proxy(),
        chain);

    assertEquals(1, authentication.calls);
    assertEquals(1, security.decisions);
    assertEquals("nexus:settings:read", security.requestedPermission);
    assertEquals(0, chain.calls);
    assertEquals(HttpServletResponse.SC_FORBIDDEN, response.status);
  }

  @Test
  void serviceRestAnonymousUpdateRequiresSettingsUpdatePermission() throws Exception {
    StubAuthenticationService authentication = new StubAuthenticationService(Optional.of(subject("admin")));
    RecordingSecurityService security = new RecordingSecurityService(AccessDecision.deny("missing permission"));
    SecurityManagementFilter filter = filter(authentication, security, false);
    ResponseState response = new ResponseState();
    ChainState chain = new ChainState();

    filter.doFilter(
        request("PUT", "/service/rest/v1/security/anonymous"),
        response.proxy(),
        chain);

    assertEquals(1, authentication.calls);
    assertEquals(1, security.decisions);
    assertEquals("nexus:settings:update", security.requestedPermission);
    assertEquals(0, chain.calls);
    assertEquals(HttpServletResponse.SC_FORBIDDEN, response.status);
  }

  @Test
  void internalUiUploadRequiresAuthenticationOnly() throws Exception {
    StubAuthenticationService authentication = new StubAuthenticationService(Optional.of(subject("admin")));
    RecordingSecurityService security = new RecordingSecurityService(AccessDecision.deny("missing permission"));
    SecurityManagementFilter filter = filter(authentication, security, true);
    ResponseState response = new ResponseState();
    ChainState chain = new ChainState();

    filter.doFilter(
        request("POST", "/service/rest/internal/ui/upload/maven-releases"),
        response.proxy(),
        chain);

    assertEquals(1, authentication.calls);
    assertEquals(0, security.decisions);
    assertEquals(1, chain.calls);
    assertEquals(0, response.status);
  }

  @Test
  void internalUiUploadFallsThroughWhenLegacyUiDisabled() throws Exception {
    StubAuthenticationService authentication = new StubAuthenticationService(Optional.empty());
    RecordingSecurityService security = new RecordingSecurityService(AccessDecision.deny("should not be checked"));
    SecurityManagementFilter filter = filter(authentication, security, false);
    ResponseState response = new ResponseState();
    ChainState chain = new ChainState();

    filter.doFilter(
        request("POST", "/service/rest/internal/ui/upload/maven-releases"),
        response.proxy(),
        chain);

    assertEquals(0, authentication.calls);
    assertEquals(0, security.decisions);
    assertEquals(1, chain.calls);
    assertEquals(0, response.status);
  }

  @Test
  void serviceRestComponentsUploadRequiresAuthenticationOnly() throws Exception {
    StubAuthenticationService authentication = new StubAuthenticationService(Optional.of(subject("admin")));
    RecordingSecurityService security = new RecordingSecurityService(AccessDecision.deny("missing permission"));
    SecurityManagementFilter filter = filter(authentication, security, false);
    ResponseState response = new ResponseState();
    ChainState chain = new ChainState();

    filter.doFilter(
        request("POST", "/service/rest/v1/components"),
        response.proxy(),
        chain);

    assertEquals(1, authentication.calls);
    assertEquals(0, security.decisions);
    assertEquals(1, chain.calls);
    assertEquals(0, response.status);
  }

  @Test
  void credentialFreeComponentUploadIsLeftToRepositoryAuthorization() throws Exception {
    StubAuthenticationService authentication = new StubAuthenticationService(Optional.empty());
    RecordingSecurityService security = new RecordingSecurityService(AccessDecision.deny("should not be checked"));
    SecurityManagementFilter filter = filter(authentication, security, false);
    ResponseState response = new ResponseState();
    ChainState chain = new ChainState();

    filter.doFilter(
        request("POST", "/service/rest/v1/components", Map.of(), Map.of("repository", "raw-hosted")),
        response.proxy(),
        chain);

    assertEquals(0, security.decisions);
    assertEquals(1, chain.calls);
    assertEquals(0, response.status);
  }

  @Test
  void componentUploadWithInvalidCredentialsOrNoRepositoryStillChallenges() throws Exception {
    StubAuthenticationService authentication = new StubAuthenticationService(Optional.empty());
    SecurityManagementFilter filter =
        filter(authentication, new RecordingSecurityService(AccessDecision.allow()), false);
    ResponseState invalidCredentials = new ResponseState();
    ChainState invalidCredentialsChain = new ChainState();
    ResponseState missingRepository = new ResponseState();
    ChainState missingRepositoryChain = new ChainState();

    filter.doFilter(
        request("POST", "/service/rest/v1/components",
            Map.of("Authorization", "Basic aW52YWxpZDppbnZhbGlk"), Map.of("repository", "raw-hosted")),
        invalidCredentials.proxy(),
        invalidCredentialsChain);
    filter.doFilter(
        request("POST", "/service/rest/v1/components"),
        missingRepository.proxy(),
        missingRepositoryChain);

    assertEquals(0, invalidCredentialsChain.calls);
    assertEquals(HttpServletResponse.SC_UNAUTHORIZED, invalidCredentials.status);
    assertEquals(0, missingRepositoryChain.calls);
    assertEquals(HttpServletResponse.SC_UNAUTHORIZED, missingRepository.status);
  }

  @Test
  void internalBlobStoreListRequiresBlobStoreReadPermission() throws Exception {
    StubAuthenticationService authentication = new StubAuthenticationService(Optional.of(subject("admin")));
    RecordingSecurityService security = new RecordingSecurityService(AccessDecision.deny("missing permission"));
    SecurityManagementFilter filter = filter(authentication, security, false);
    ResponseState response = new ResponseState();
    ChainState chain = new ChainState();

    filter.doFilter(
        request("GET", "/internal/blob-stores/statistics/usage"),
        response.proxy(),
        chain);

    assertEquals(1, authentication.calls);
    assertEquals(1, security.decisions);
    assertEquals("nexus:blobstores:read", security.requestedPermission);
    assertEquals(0, chain.calls);
    assertEquals(HttpServletResponse.SC_FORBIDDEN, response.status);
  }

  @Test
  void internalBlobStoreCreateRequiresBlobStoreCreatePermission() throws Exception {
    StubAuthenticationService authentication = new StubAuthenticationService(Optional.of(subject("admin")));
    RecordingSecurityService security = new RecordingSecurityService(AccessDecision.deny("missing permission"));
    SecurityManagementFilter filter = filter(authentication, security, false);
    ResponseState response = new ResponseState();
    ChainState chain = new ChainState();

    filter.doFilter(
        request("POST", "/internal/blob-stores"),
        response.proxy(),
        chain);

    assertEquals(1, authentication.calls);
    assertEquals(1, security.decisions);
    assertEquals("nexus:blobstores:create", security.requestedPermission);
    assertEquals(0, chain.calls);
    assertEquals(HttpServletResponse.SC_FORBIDDEN, response.status);
  }

  @Test
  void internalBlobStoreCheckRequiresBlobStoreUpdatePermission() throws Exception {
    StubAuthenticationService authentication = new StubAuthenticationService(Optional.of(subject("admin")));
    RecordingSecurityService security = new RecordingSecurityService(AccessDecision.deny("missing permission"));
    SecurityManagementFilter filter = filter(authentication, security, false);
    ResponseState response = new ResponseState();
    ChainState chain = new ChainState();

    filter.doFilter(
        request("POST", "/internal/blob-stores/7/check"),
        response.proxy(),
        chain);

    assertEquals(1, authentication.calls);
    assertEquals(1, security.decisions);
    assertEquals("nexus:blobstores:update", security.requestedPermission);
    assertEquals(0, chain.calls);
    assertEquals(HttpServletResponse.SC_FORBIDDEN, response.status);
  }

  @Test
  void internalBlobStoreDeleteRequiresBlobStoreDeletePermission() throws Exception {
    StubAuthenticationService authentication = new StubAuthenticationService(Optional.of(subject("admin")));
    RecordingSecurityService security = new RecordingSecurityService(AccessDecision.deny("missing permission"));
    SecurityManagementFilter filter = filter(authentication, security, false);
    ResponseState response = new ResponseState();
    ChainState chain = new ChainState();

    filter.doFilter(request("DELETE", "/internal/blob-stores/7"), response.proxy(), chain);

    assertEquals("nexus:blobstores:delete", security.requestedPermission);
    assertEquals(0, chain.calls);
    assertEquals(HttpServletResponse.SC_FORBIDDEN, response.status);
  }

  @Test
  void oidcBrowserLoginEndpointsBypassManagementPermissions() throws Exception {
    StubAuthenticationService authentication = new StubAuthenticationService(Optional.empty());
    RecordingSecurityService security = new RecordingSecurityService(AccessDecision.deny("should not be checked"));
    SecurityManagementFilter filter = filter(authentication, security, false);
    ResponseState response = new ResponseState();
    ChainState chain = new ChainState();

    filter.doFilter(
        request("GET", "/internal/security/oidc/login"),
        response.proxy(),
        chain);

    assertEquals(0, authentication.calls);
    assertEquals(0, security.decisions);
    assertEquals(1, chain.calls);
    assertEquals(0, response.status);
  }

  @Test
  void versionUpdateReadBypassesManagementPermissions() throws Exception {
    StubAuthenticationService authentication = new StubAuthenticationService(Optional.empty());
    RecordingSecurityService security = new RecordingSecurityService(AccessDecision.deny("should not be checked"));
    SecurityManagementFilter filter = filter(authentication, security, false);
    ResponseState response = new ResponseState();
    ChainState chain = new ChainState();

    filter.doFilter(
        request("GET", "/internal/version-update"),
        response.proxy(),
        chain);

    assertEquals(0, authentication.calls);
    assertEquals(0, security.decisions);
    assertEquals(1, chain.calls);
    assertEquals(0, response.status);
  }

  @Test
  void versionUpdateWritesRemainFailClosed() throws Exception {
    StubAuthenticationService authentication = new StubAuthenticationService(Optional.empty());
    RecordingSecurityService security = new RecordingSecurityService(AccessDecision.allow());
    SecurityManagementFilter filter = filter(authentication, security, false);
    ResponseState response = new ResponseState();
    ChainState chain = new ChainState();

    filter.doFilter(
        request("POST", "/internal/version-update"),
        response.proxy(),
        chain);

    assertEquals(1, authentication.calls);
    assertEquals(0, security.decisions);
    assertEquals(0, chain.calls);
    assertEquals(HttpServletResponse.SC_UNAUTHORIZED, response.status);
  }

  @Test
  void unknownInternalPathsAreFailClosedToAuthenticatedSubjects() throws Exception {
    StubAuthenticationService authentication = new StubAuthenticationService(Optional.empty());
    RecordingSecurityService security = new RecordingSecurityService(AccessDecision.allow());
    SecurityManagementFilter filter = filter(authentication, security, false);
    ResponseState response = new ResponseState();
    ChainState chain = new ChainState();

    filter.doFilter(
        request("GET", "/internal/status"),
        response.proxy(),
        chain);

    assertEquals(1, authentication.calls);
    assertEquals(0, security.decisions);
    assertEquals(0, chain.calls);
    assertEquals(HttpServletResponse.SC_UNAUTHORIZED, response.status);
  }

  private static SecurityManagementFilter filter(
      SecurityAuthenticationService authentication,
      SecurityManagementService security,
      boolean legacyUiEnabled) {
    return filter(authentication, security, legacyUiEnabled, "");
  }

  private static SecurityManagementFilter filter(
      SecurityAuthenticationService authentication,
      SecurityManagementService security,
      boolean legacyUiEnabled,
      String trustedProxies) {
    return new SecurityManagementFilter(
        authentication,
        security,
        new NexusLegacyUiCompatibility(legacyUiEnabled),
        new ForwardedHeaderPolicy(trustedProxies));
  }

  private static AuthenticatedSubject subject(String userId) {
    return new AuthenticatedSubject(
        "Local",
        userId,
        "local",
        null,
        new PermissionSubject("Local", userId, Set.of(), null));
  }

  private static HttpServletRequest request(String method, String uri) {
    return request(method, uri, Map.of());
  }

  private static HttpServletRequest request(String method, String uri, Map<String, String> headers) {
    return request(method, uri, headers, Map.of());
  }

  private static HttpServletRequest request(
      String method, String uri, Map<String, String> headers, Map<String, String> parameters) {
    return request(method, uri, headers, parameters, null);
  }

  private static HttpServletRequest request(
      String method,
      String uri,
      Map<String, String> headers,
      Map<String, String> parameters,
      String remoteAddr) {
    return request(method, uri, headers, parameters, remoteAddr, "");
  }

  private static HttpServletRequest request(
      String method,
      String uri,
      Map<String, String> headers,
      Map<String, String> parameters,
      String remoteAddr,
      String contextPath) {
    Map<String, Object> attributes = new LinkedHashMap<>();
    return (HttpServletRequest) Proxy.newProxyInstance(
        SecurityManagementFilterTest.class.getClassLoader(),
        new Class<?>[] {HttpServletRequest.class},
        (proxy, invoked, args) -> switch (invoked.getName()) {
          case "getMethod" -> method;
          case "getRequestURI" -> uri;
          case "getContextPath" -> contextPath;
          case "getHeader" -> headers.get(String.valueOf(args[0]));
          case "getRemoteAddr" -> remoteAddr;
          case "getParameter" -> parameters.get(String.valueOf(args[0]));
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
    private final Optional<AuthenticatedSubject> subject;
    private int calls;

    private StubAuthenticationService(Optional<AuthenticatedSubject> subject) {
      super(new SecurityDaoAdapter(null, null), new ObjectMapper(), "X-Nexus-Plus-Token");
      this.subject = subject;
    }

    @Override
    public Optional<AuthenticatedSubject> authenticate(HttpServletRequest request) {
      calls++;
      return subject;
    }
  }

  private static class RecordingSecurityService extends SecurityManagementService {
    private final AccessDecision decision;
    private int decisions;
    private String requestedPermission;

    private RecordingSecurityService(AccessDecision decision) {
      super(new SecurityDaoAdapter(null, null));
      this.decision = decision;
    }

    @Override
    public AccessDecision decide(PermissionSubject subject, String requestedPermission) {
      decisions++;
      this.requestedPermission = requestedPermission;
      return decision;
    }
  }

  private static class ResponseState {
    private int status;
    private String message;
    private String redirect;
    private final Map<String, String> headers = new LinkedHashMap<>();

    private HttpServletResponse proxy() {
      return (HttpServletResponse) Proxy.newProxyInstance(
          SecurityManagementFilterTest.class.getClassLoader(),
          new Class<?>[] {HttpServletResponse.class},
          (proxy, invoked, args) -> {
            if ("sendError".equals(invoked.getName())) {
              status = (Integer) args[0];
              message = args.length > 1 ? String.valueOf(args[1]) : null;
              return null;
            }
            if ("sendRedirect".equals(invoked.getName())) {
              status = HttpServletResponse.SC_FOUND;
              redirect = String.valueOf(args[0]);
              headers.put("Location", redirect);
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
    }
  }
}
