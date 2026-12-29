package com.github.klboke.kkrepo.server.management;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.github.klboke.kkrepo.auth.AccessDecision;
import com.github.klboke.kkrepo.auth.PermissionAction;
import com.github.klboke.kkrepo.auth.PermissionSubject;
import com.github.klboke.kkrepo.auth.RepositoryPermission;
import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.RepositoryRecord;
import com.github.klboke.kkrepo.server.security.AuthenticatedSubject;
import com.github.klboke.kkrepo.server.security.RepositorySecurityFilter;
import com.github.klboke.kkrepo.server.security.SecurityAuthenticationService;
import com.github.klboke.kkrepo.server.security.SecurityManagementFilter;
import com.github.klboke.kkrepo.server.security.SecurityManagementService;
import com.github.klboke.kkrepo.server.security.SecurityManagementService.RepositoryAccessMode;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.server.ResponseStatusException;

class NexusAssetAuthorizerTest {
  @Test
  void anonymousRepositoryPermissionSetsAuditAndRepositoryContext() {
    SecurityAuthenticationService authentication = mock(SecurityAuthenticationService.class);
    SecurityManagementService security = mock(SecurityManagementService.class);
    NexusAssetAuthorizer authorizer = new NexusAssetAuthorizer(authentication, security);
    AuthenticatedSubject anonymous = subject("anonymous");
    RepositoryRecord repository = repository();
    MockHttpServletRequest request = new MockHttpServletRequest();
    when(authentication.authenticate(request)).thenReturn(Optional.empty());
    when(authentication.authenticateAnonymous(any())).thenReturn(Optional.of(anonymous));
    when(security.decide(any(PermissionSubject.class), any(RepositoryPermission.class)))
        .thenReturn(AccessDecision.allow());

    authorizer.requireRepositoryAction(
        request, repository, "file.zip", PermissionAction.READ);

    assertSame(anonymous, request.getAttribute(AuthenticatedSubject.REQUEST_ATTRIBUTE));
    assertEquals("anonymous", authorizer.requireUserId(request));
    assertSame(repository, request.getAttribute(RepositorySecurityFilter.REPOSITORY_RECORD_ATTRIBUTE));
    assertEquals(
        "nexus:repository-view:raw:raw-hosted:read",
        request.getAttribute(SecurityManagementFilter.REQUESTED_PERMISSION_ATTRIBUTE));
    verify(security).decide(
        anonymous.permissionSubject(),
        new RepositoryPermission(
            "raw-hosted", RepositoryFormat.RAW, "file.zip", PermissionAction.READ));
  }

  @Test
  void anonymousSelectorGrantAllowsRepositoryLookupButHidesUnmatchedPaths() {
    SecurityAuthenticationService authentication = mock(SecurityAuthenticationService.class);
    SecurityManagementService security = mock(SecurityManagementService.class);
    NexusAssetAuthorizer authorizer = new NexusAssetAuthorizer(authentication, security);
    RepositoryRecord repository = repository();
    MockHttpServletRequest request = new MockHttpServletRequest();
    AuthenticatedSubject anonymous = subject("scoped-user");
    when(authentication.authenticateAnonymous(any())).thenReturn(Optional.of(anonymous));
    RepositoryPermission browse = new RepositoryPermission("raw-hosted", RepositoryFormat.RAW, "", PermissionAction.BROWSE);
    RepositoryPermission read = new RepositoryPermission("raw-hosted", RepositoryFormat.RAW, "", PermissionAction.READ);
    when(security.repositoryAccessModes(anonymous.permissionSubject(), List.of(browse, read)))
        .thenReturn(Map.of(browse, RepositoryAccessMode.CONTENT_SELECTOR, read, RepositoryAccessMode.DENIED));
    RepositoryPermission hiddenBrowse = new RepositoryPermission(
        "raw-hosted", RepositoryFormat.RAW, "private/file.zip", PermissionAction.BROWSE);
    RepositoryPermission hiddenRead = new RepositoryPermission(
        "raw-hosted", RepositoryFormat.RAW, "private/file.zip", PermissionAction.READ);
    when(security.decideAll(anonymous.permissionSubject(), List.of(hiddenBrowse, hiddenRead)))
        .thenReturn(Map.of(hiddenBrowse, AccessDecision.deny("hidden"), hiddenRead, AccessDecision.deny("hidden")));
    RepositoryPermission visibleBrowse = new RepositoryPermission(
        "raw-hosted", RepositoryFormat.RAW, "team/file.zip", PermissionAction.BROWSE);
    RepositoryPermission visibleRead = new RepositoryPermission(
        "raw-hosted", RepositoryFormat.RAW, "team/file.zip", PermissionAction.READ);
    when(security.decideAll(anonymous.permissionSubject(), List.of(visibleBrowse, visibleRead)))
        .thenReturn(Map.of(visibleBrowse, AccessDecision.allow(), visibleRead, AccessDecision.deny("no read")));

    authorizer.checkAssetRepositoryAccess(request, repository, PermissionAction.DELETE);

    assertTrue(authorizer.assetHiddenFromAnonymous(request, repository, "private/file.zip"));
    assertFalse(authorizer.assetHiddenFromAnonymous(request, repository, "team/file.zip"));
    assertEquals(
        "nexus:repository-view:raw:raw-hosted:delete",
        request.getAttribute(SecurityManagementFilter.REQUESTED_PERMISSION_ATTRIBUTE));
  }

  @Test
  void anonymousCallerWithoutRepositoryVisibilityGetsForbiddenBeforeAssetLookup() {
    SecurityAuthenticationService authentication = mock(SecurityAuthenticationService.class);
    SecurityManagementService security = mock(SecurityManagementService.class);
    NexusAssetAuthorizer authorizer = new NexusAssetAuthorizer(authentication, security);
    MockHttpServletRequest request = new MockHttpServletRequest();
    when(authentication.authenticateAnonymous(any())).thenReturn(Optional.of(subject("anonymous")));

    ResponseStatusException failure = assertThrows(ResponseStatusException.class,
        () -> authorizer.checkAssetRepositoryAccess(request, repository(), PermissionAction.READ));

    assertEquals(HttpStatus.FORBIDDEN, failure.getStatusCode());
  }

  @Test
  void searchRequiresTheNxSearchReadPrivilegeBeforeRepositoryBrowse() {
    SecurityAuthenticationService authentication = mock(SecurityAuthenticationService.class);
    SecurityManagementService security = mock(SecurityManagementService.class);
    NexusAssetAuthorizer authorizer = new NexusAssetAuthorizer(authentication, security);
    AuthenticatedSubject user = subject("reader");
    MockHttpServletRequest request = new MockHttpServletRequest();
    when(authentication.authenticate(request)).thenReturn(Optional.of(user));
    when(security.decide(user.permissionSubject(), "nexus:search:read"))
        .thenReturn(AccessDecision.deny("missing permission nexus:search:read"));

    ResponseStatusException failure = assertThrows(
        ResponseStatusException.class, () -> authorizer.requireSearch(request));

    assertEquals(HttpStatus.FORBIDDEN, failure.getStatusCode());
    assertEquals(
        "nexus:search:read",
        request.getAttribute(SecurityManagementFilter.REQUESTED_PERMISSION_ATTRIBUTE));
    verify(security).decide(user.permissionSubject(), "nexus:search:read");
  }

  @Test
  void browseProbeReturnsFalseForASelectorDeniedCandidatePath() {
    SecurityAuthenticationService authentication = mock(SecurityAuthenticationService.class);
    SecurityManagementService security = mock(SecurityManagementService.class);
    NexusAssetAuthorizer authorizer = new NexusAssetAuthorizer(authentication, security);
    AuthenticatedSubject user = subject("reader");
    RepositoryRecord repository = repository();
    MockHttpServletRequest request = new MockHttpServletRequest();
    when(authentication.authenticate(request)).thenReturn(Optional.of(user));
    RepositoryPermission permission = new RepositoryPermission(
        repository.name(), repository.format(), "private/secret.zip", PermissionAction.BROWSE);
    when(security.decide(user.permissionSubject(), permission))
        .thenReturn(AccessDecision.deny("content selector denied path"));

    assertEquals(false, authorizer.repositoryActionAllowed(
        request, repository, "private/secret.zip", PermissionAction.BROWSE));
    verify(security).decide(user.permissionSubject(), permission);
  }

  @Test
  void repositoryBrowseModesAreKeyedByRepositoryIdAndDefaultToDenied() {
    SecurityAuthenticationService authentication = mock(SecurityAuthenticationService.class);
    SecurityManagementService security = mock(SecurityManagementService.class);
    NexusAssetAuthorizer authorizer = new NexusAssetAuthorizer(authentication, security);
    AuthenticatedSubject anonymous = subject("anonymous");
    MockHttpServletRequest request = new MockHttpServletRequest();
    when(authentication.authenticateAnonymous(any())).thenReturn(Optional.of(anonymous));
    RepositoryRecord raw = repository();
    RepositoryRecord releases = new RepositoryRecord(
        9L, "maven-releases", RepositoryFormat.MAVEN2, RepositoryType.HOSTED,
        "maven2-hosted", true, 1L, null, null, null, null, "ALLOW", true, Map.of());
    RepositoryPermission rawBrowse = new RepositoryPermission(
        "raw-hosted", RepositoryFormat.RAW, "", PermissionAction.BROWSE);
    when(security.repositoryAccessModes(any(PermissionSubject.class), any()))
        .thenReturn(Map.of(rawBrowse, RepositoryAccessMode.CONTENT_SELECTOR));

    assertEquals(
        Map.of(7L, RepositoryAccessMode.CONTENT_SELECTOR, 9L, RepositoryAccessMode.DENIED),
        authorizer.repositoryBrowseModes(request, List.of(raw, releases)));
    verify(security).repositoryAccessModes(anonymous.permissionSubject(), Set.of(
        rawBrowse,
        new RepositoryPermission("maven-releases", RepositoryFormat.MAVEN2, "", PermissionAction.BROWSE)));
  }

  @Test
  void invalidExplicitCredentialsNeverDowngradeToAnonymous() {
    SecurityAuthenticationService authentication = mock(SecurityAuthenticationService.class);
    SecurityManagementService security = mock(SecurityManagementService.class);
    NexusAssetAuthorizer authorizer = new NexusAssetAuthorizer(authentication, security);
    MockHttpServletRequest request = new MockHttpServletRequest();
    request.addHeader("Authorization", "Basic invalid");
    when(authentication.authenticate(request)).thenReturn(Optional.empty());
    when(authentication.hasPresentedCredentials(request)).thenReturn(true);

    ResponseStatusException failure = assertThrows(ResponseStatusException.class,
        () -> authorizer.requireRepositoryAction(
            request, repository(), "file.zip", PermissionAction.READ));

    assertEquals(HttpStatus.UNAUTHORIZED, failure.getStatusCode());
  }

  private static AuthenticatedSubject subject(String userId) {
    return new AuthenticatedSubject(
        "local", userId, "local", null,
        new PermissionSubject("local", userId, Set.of(), null));
  }

  private static RepositoryRecord repository() {
    return new RepositoryRecord(
        7L, "raw-hosted", RepositoryFormat.RAW, RepositoryType.HOSTED,
        "raw-hosted", true, 1L, null, null, null, null, "ALLOW", true, Map.of());
  }
}
