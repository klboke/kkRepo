package com.github.klboke.kkrepo.server.security;

import static org.junit.jupiter.api.Assertions.assertEquals;
import com.github.klboke.kkrepo.staging.StagingSelector;
import com.github.klboke.kkrepo.staging.StagingCredentialBinding;
import com.github.klboke.kkrepo.staging.StagingService;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.github.klboke.kkrepo.auth.PermissionSubject;
import com.github.klboke.kkrepo.persistence.jdbc.api.SecurityDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.ApiKeyRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.StagingSessionRecord;
import com.github.klboke.kkrepo.server.security.SecurityPayloads.ApiKeyView;
import com.github.klboke.kkrepo.server.security.SecurityPayloads.CreatedApiKeyView;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.server.ResponseStatusException;

class StagingCredentialServiceTest {
  private final SecurityDao securityDao = mock(SecurityDao.class);
  private final SecurityManagementService security = mock(SecurityManagementService.class);
  private final StagingCredentialService service =
      new StagingCredentialService(securityDao, security);

  @Test
  void issuesAUserOwnedSessionScopedToken() {
    when(security.createApiKeyForOwnerUncached(eq("LOCAL"), eq("alice"), any()))
        .thenReturn(new CreatedApiKeyView(apiKeyView(), "StagingToken.7.raw"));

    StagingCredentialService.IssuedCredential issued = service.issue(
        session(), new PermissionSubject("LOCAL", "alice", java.util.Set.of(), null));

    // The client authenticates with the bare secret; the domain prefix is transport-only.
    assertEquals("raw", issued.token());
    assertEquals(9L, issued.apiKeyId());
    var command = org.mockito.ArgumentCaptor.forClass(
        com.github.klboke.kkrepo.server.security.SecurityPayloads.ApiKeyCommand.class);
    verify(security).createApiKeyForOwnerUncached(eq("LOCAL"), eq("alice"), command.capture());
    assertEquals(
        StagingCredentialService.sessionDomain(7L), command.getValue().domain());
    assertTrue(command.getValue().scopes().contains("staging:session:7"));
  }

  @Test
  void twoSessionsUnderOneAccountGetIndependentCredentials() {
    StagingSessionRecord first = session();
    StagingSessionRecord second = new StagingSessionRecord(
        8L, "release-2", "OPEN", 1, "LOCAL", "alice", Instant.EPOCH, Instant.EPOCH,
        null, null, Instant.now().plusSeconds(3600), null, Map.of());
    when(security.createApiKeyForOwnerUncached(any(), any(), any()))
        .thenReturn(new CreatedApiKeyView(apiKeyView(), "StagingToken.7.raw"));

    StagingCredentialService.IssuedCredential firstCredential = service.issue(
        first, new PermissionSubject("LOCAL", "alice", java.util.Set.of(), null));
    service.issue(second, new PermissionSubject("LOCAL", "alice", java.util.Set.of(), null));

    var commands = org.mockito.ArgumentCaptor.forClass(
        com.github.klboke.kkrepo.server.security.SecurityPayloads.ApiKeyCommand.class);
    verify(security, org.mockito.Mockito.times(2))
        .createApiKeyForOwnerUncached(any(), any(), commands.capture());
    // Each session owns its credential row (domain, owner), so creation never collides and
    // closing one session never invalidates the other.
    assertEquals(StagingCredentialService.sessionDomain(7L), commands.getAllValues().get(0).domain());
    assertEquals(StagingCredentialService.sessionDomain(8L), commands.getAllValues().get(1).domain());
    assertEquals(firstCredential.token(), service.issue(
        first, new PermissionSubject("LOCAL", "alice", java.util.Set.of(), null)).token());

    // Closing the first session revokes only the first credential.
    StagingSessionRecord closingFirst = new StagingSessionRecord(
        7L, "release-1", "FROZEN", 2, "LOCAL", "alice", Instant.EPOCH, Instant.EPOCH,
        null, null, Instant.now().plusSeconds(3600), null, Map.of("stagingTokenId", 9));
    when(securityDao.findApiKey(9L)).thenReturn(Optional.of(apiKey()));
    service.revoke(closingFirst);
    verify(security).deleteApiKey(9L);
    verify(security, never()).deleteApiKey(eq(10L));
  }

  @Test
  void bindsTheLinkedSessionEvenWhenAnExplicitSelectorIsPresent() {
    when(securityDao.findApiKey(9L)).thenReturn(Optional.of(apiKey()));
    MockHttpServletRequest request =
        new MockHttpServletRequest("PUT", "/repository/raw-hosted/a");
    request.addHeader(StagingService.HEADER, "release-1");
    request.addParameter(StagingSelector.QUERY_PARAMETER, "release-1");

    service.bind(request, subject(9L));

    // The credential wins: an explicit selector cannot re-point a staging token at another
    // session, and StagingSelector rejects the mismatch before any publication.
    assertEquals("7", request.getAttribute(StagingCredentialBinding.SESSION_ATTRIBUTE));
  }

  @Test
  void bindsAFailClosedMarkerWhenTheTokenHasNoValidSessionScope() {
    ApiKeyRecord broken = new ApiKeyRecord(
        9L, StagingCredentialService.DOMAIN, "LOCAL", "alice", "broken", "ACTIVE",
        "hash", "StagingToke", Map.of("values", List.of("staging:name:release-1")),
        "encrypted", LocalDateTime.now(), LocalDateTime.now(), null, null);
    when(securityDao.findApiKey(9L)).thenReturn(Optional.of(broken));
    MockHttpServletRequest request =
        new MockHttpServletRequest("PUT", "/repository/raw-hosted/a");

    service.bind(request, subject(9L));

    assertEquals(
        StagingCredentialService.INVALID_SESSION,
        request.getAttribute(StagingCredentialBinding.SESSION_ATTRIBUTE));
  }

  @Test
  void ignoresOrdinaryApiKeys() {
    ApiKeyRecord generic = new ApiKeyRecord(
        9L, "GenericToken", "LOCAL", "alice", "generic", "ACTIVE",
        "hash", "GenericT", Map.of("values", List.of("staging:session:7")),
        "encrypted", LocalDateTime.now(), LocalDateTime.now(), null, null);
    when(securityDao.findApiKey(9L)).thenReturn(Optional.of(generic));
    MockHttpServletRequest request =
        new MockHttpServletRequest("PUT", "/repository/raw-hosted/a");

    service.bind(request, subject(9L));

    assertEquals(null, request.getAttribute(StagingCredentialBinding.SESSION_ATTRIBUTE));
  }

  @Test
  void bindUsesTheClassificationCarriedByTheSubjectWithoutReadingTheKeyRow() {
    MockHttpServletRequest request =
        new MockHttpServletRequest("PUT", "/repository/raw-hosted/a");

    service.bind(request, classifiedSubject(Boolean.TRUE, "7"));

    assertEquals("7", request.getAttribute(StagingCredentialBinding.SESSION_ATTRIBUTE));
    verify(securityDao, never()).findApiKey(anyLong());
  }

  @Test
  void bindFailsClosedWhenACachedSubjectReferencesADeletedKey() {
    when(securityDao.findApiKey(9L)).thenReturn(Optional.empty());
    MockHttpServletRequest request =
        new MockHttpServletRequest("PUT", "/repository/raw-hosted/a");

    // A legacy cache entry (no classification) whose shared row was deleted by a cancel on
    // another replica must never fall through to the live publication path.
    service.bind(request, subject(9L));

    assertEquals(
        StagingCredentialService.INVALID_SESSION,
        request.getAttribute(StagingCredentialBinding.SESSION_ATTRIBUTE));
  }

  @Test
  void bindIgnoresAnOrdinaryClassifiedSubjectWithoutReadingTheKeyRow() {
    MockHttpServletRequest request =
        new MockHttpServletRequest("PUT", "/repository/raw-hosted/a");

    service.bind(request, classifiedSubject(Boolean.FALSE, null));

    assertEquals(null, request.getAttribute(StagingCredentialBinding.SESSION_ATTRIBUTE));
    verify(securityDao, never()).findApiKey(anyLong());
  }

  @Test
  void revokesTheStoredTokenOnCloseOrRollback() {
    StagingSessionRecord session = new StagingSessionRecord(
        7L, "release-1", "OPEN", 2, "LOCAL", "alice", Instant.EPOCH, Instant.EPOCH,
        null, null, Instant.now().plusSeconds(3600), null, Map.of("stagingTokenId", 9));
    when(securityDao.findApiKey(9L)).thenReturn(Optional.of(apiKey()));

    service.revoke(session);

    verify(security).deleteApiKey(9L);
  }

  @Test
  void refusesToRevokeAKeySelectedThroughUserEditableAttributes() {
    StagingSessionRecord session = new StagingSessionRecord(
        7L, "release-1", "OPEN", 2, "LOCAL", "alice", Instant.EPOCH, Instant.EPOCH,
        null, null, Instant.now().plusSeconds(3600), null, Map.of("stagingTokenId", 999));
    // Key 999 exists and even belongs to another session of another owner: the PATCHable
    // attribute must never turn into an arbitrary API-key revocation.
    when(securityDao.findApiKey(999L)).thenReturn(Optional.of(new ApiKeyRecord(
        999L, StagingCredentialService.DOMAIN, "LOCAL", "bob", "other session", "ACTIVE",
        "hash", "StagingToke", Map.of("values", List.of("staging:session:8")),
        "encrypted", LocalDateTime.now(), LocalDateTime.now(), null, null)));

    service.revoke(session);

    verify(security, never()).deleteApiKey(anyLong());
  }

  @Test
  void refusesToRevokeAnOrdinaryApiKeyNamedByTheAttribute() {
    StagingSessionRecord session = new StagingSessionRecord(
        7L, "release-1", "OPEN", 2, "LOCAL", "alice", Instant.EPOCH, Instant.EPOCH,
        null, null, Instant.now().plusSeconds(3600), null, Map.of("stagingTokenId", 9));
    ApiKeyRecord generic = new ApiKeyRecord(
        9L, "GenericToken", "LOCAL", "alice", "generic", "ACTIVE",
        "hash", "GenericT", Map.of("values", List.of("staging:session:7")),
        "encrypted", LocalDateTime.now(), LocalDateTime.now(), null, null);
    when(securityDao.findApiKey(9L)).thenReturn(Optional.of(generic));

    service.revoke(session);

    verify(security, never()).deleteApiKey(anyLong());
  }

  @Test
  void selectorRejectsCrossSessionSelection() {
    when(securityDao.findApiKey(9L)).thenReturn(Optional.of(apiKey()));
    MockHttpServletRequest request =
        new MockHttpServletRequest("PUT", "/repository/raw-hosted/a");
    service.bind(request, subject(9L));
    request.addHeader(StagingService.HEADER, "8");

    ResponseStatusException error = assertThrows(
        ResponseStatusException.class, () -> StagingSelector.resolve(request));

    assertEquals(HttpStatus.FORBIDDEN, error.getStatusCode());
  }

  @Test
  void selectorRejectsContradictoryHeaderAndQuery() {
    MockHttpServletRequest request =
        new MockHttpServletRequest("PUT", "/repository/raw-hosted/a");
    request.addHeader(StagingService.HEADER, "7");
    request.addParameter(StagingSelector.QUERY_PARAMETER, "8");

    ResponseStatusException error = assertThrows(
        ResponseStatusException.class, () -> StagingSelector.resolve(request));

    assertEquals(HttpStatus.BAD_REQUEST, error.getStatusCode());
  }

  @Test
  void selectorUsesTheCredentialBindingWhenNoExplicitSelectorIsPresent() {
    MockHttpServletRequest request =
        new MockHttpServletRequest("PUT", "/repository/raw-hosted/a");
    request.setAttribute(StagingCredentialBinding.SESSION_ATTRIBUTE, "7");

    assertEquals("7", StagingSelector.resolve(request));
  }

  private static AuthenticatedSubject subject(long apiKeyId) {
    return new AuthenticatedSubject(
        "LOCAL", "alice", "api-key", apiKeyId,
        new PermissionSubject("LOCAL", "alice", java.util.Set.of(), null));
  }

  private static AuthenticatedSubject classifiedSubject(Boolean staging, String session) {
    return new AuthenticatedSubject(
        "LOCAL", "alice", "api-key", 9L,
        new PermissionSubject("LOCAL", "alice", java.util.Set.of(), null),
        staging, session, null);
  }

  private static ApiKeyRecord apiKey() {
    return new ApiKeyRecord(
        9L,
        StagingCredentialService.sessionDomain(7L),
        "LOCAL",
        "alice",
        "Staging session release-1",
        "ACTIVE",
        "hash",
        "StagingToke",
        Map.of("values", List.of("staging:session:7", "staging:name:release-1")),
        "encrypted",
        LocalDateTime.now(),
        LocalDateTime.now(),
        LocalDateTime.now().plusDays(1),
        null);
  }

  private static ApiKeyView apiKeyView() {
    return new ApiKeyView(
        9L,
        StagingCredentialService.sessionDomain(7L),
        "LOCAL",
        "alice",
        "Staging session release-1",
        "ACTIVE",
        "StagingToke",
        List.of("staging:session:7"),
        LocalDateTime.now(),
        LocalDateTime.now(),
        LocalDateTime.now().plusDays(1),
        null);
  }

  private static StagingSessionRecord session() {
    return new StagingSessionRecord(
        7L, "release-1", "OPEN", 1, "LOCAL", "alice", Instant.EPOCH, Instant.EPOCH,
        null, null, Instant.now().plusSeconds(3600), null, Map.of());
  }

  @Test
  void onlyAConcreteUserGetsACredentialAndAnUnboundedSessionNeverExpiresIt() {
    for (PermissionSubject anonymous : new PermissionSubject[] {
        null, new PermissionSubject(null, "alice", java.util.Set.of(), null),
        new PermissionSubject("LOCAL", null, java.util.Set.of(), null)}) {
      assertEquals(401, org.junit.jupiter.api.Assertions.assertThrows(
          org.springframework.web.server.ResponseStatusException.class,
          () -> service.issue(session(), anonymous)).getStatusCode().value());
    }
    when(security.createApiKeyForOwnerUncached(any(), any(), any()))
        .thenReturn(new CreatedApiKeyView(apiKeyView(), "StagingToken.raw"));
    PermissionSubject alice = new PermissionSubject("LOCAL", "alice", java.util.Set.of(), null);
    // Instant.MAX does not fit a LocalDateTime column.
    for (Instant expiry : new Instant[] {null, Instant.MAX}) {
      service.issue(session(expiry, null), alice);
    }
    var commands = org.mockito.ArgumentCaptor.forClass(
        com.github.klboke.kkrepo.server.security.SecurityPayloads.ApiKeyCommand.class);
    verify(security, org.mockito.Mockito.times(2))
        .createApiKeyForOwnerUncached(any(), any(), commands.capture());
    commands.getAllValues().forEach(command -> assertEquals(null, command.expiresAt()));
  }

  @Test
  void revocationIgnoresUnusableIdsAndAConcurrentRevocation() {
    for (Object id : new Object[] {"9", 0, -1}) {
      service.revoke(session(Instant.now(), Map.of("stagingTokenId", id)));
    }
    service.revoke(session(Instant.now(), null));
    verify(securityDao, never()).findApiKey(anyLong());

    when(securityDao.findApiKey(9L)).thenReturn(Optional.of(apiKey()));
    org.mockito.Mockito.doThrow(new IllegalStateException("already deleted"))
        .when(security).deleteApiKey(9L);
    service.revoke(session(Instant.now(), Map.of("stagingTokenId", 9)));
    verify(security).deleteApiKey(9L);
  }

  @Test
  void anIssuedTokenIsRecordedNextToTheExistingAttributes() {
    var issued = new StagingCredentialService.IssuedCredential("raw", 9L);
    Map<String, Object> attributes =
        service.withToken(session(null, Map.of("release", "r1")), issued);
    assertEquals("r1", attributes.get("release"));
    assertEquals(9L, attributes.get("stagingTokenId"));
    assertTrue(!attributes.containsValue("raw"), "the secret must never be stored");
    assertEquals(9L, service.withToken(session(null, null), issued).get("stagingTokenId"));
  }

  @Test
  void malformedScopesNeverSelectASession() {
    assertEquals(Optional.of(7L), StagingScopes.sessionId(apiKey()));
    assertEquals(Optional.empty(), StagingScopes.sessionId(null));
    assertEquals(Optional.empty(), StagingScopes.sessionId(scoped(null)));
    assertEquals(Optional.empty(), StagingScopes.sessionId(scoped(Map.of("values", "7"))));
    for (String scope : List.of("staging:session:x", "staging:session:0", "staging:name:7")) {
      assertEquals(Optional.empty(), StagingScopes.sessionId(scoped(Map.of(
          "values", java.util.Arrays.asList(null, scope)))), scope);
    }
  }

  private static ApiKeyRecord scoped(Map<String, Object> scopes) {
    return new ApiKeyRecord(
        9L, StagingCredentialService.DOMAIN, "LOCAL", "alice", "staging", "ACTIVE",
        "hash", "StagingToke", scopes, "encrypted",
        LocalDateTime.now(), LocalDateTime.now(), null, null);
  }

  private static StagingSessionRecord session(Instant expiresAt, Map<String, Object> attributes) {
    return new StagingSessionRecord(
        7L, "release-1", "OPEN", 1, "LOCAL", "alice", Instant.EPOCH, Instant.EPOCH,
        null, null, expiresAt, null, attributes);
  }
}
