package com.github.klboke.kkrepo.server.docker;

import com.github.klboke.kkrepo.staging.StagingSessionLookup;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.github.klboke.kkrepo.auth.AccessDecision;
import com.github.klboke.kkrepo.auth.AccessDecisionService;
import com.github.klboke.kkrepo.auth.PermissionAction;
import com.github.klboke.kkrepo.auth.PermissionSubject;
import com.github.klboke.kkrepo.auth.RepositoryPermission;
import com.github.klboke.kkrepo.persistence.jdbc.api.DockerAuthTokenDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.DockerAuthTokenDao.ScannerResourceKind;
import com.github.klboke.kkrepo.persistence.jdbc.api.DockerAuthTokenDao.ScannerTokenResource;
import com.github.klboke.kkrepo.persistence.jdbc.api.DockerAuthTokenDao.TokenKind;
import com.github.klboke.kkrepo.persistence.jdbc.api.DockerRegistryDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.docker.DockerManifestRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.docker.DockerManifestReferenceRecord;
import com.github.klboke.kkrepo.protocol.docker.DockerDigest;
import com.github.klboke.kkrepo.protocol.docker.DockerPath;
import com.github.klboke.kkrepo.protocol.docker.DockerProtocolException;
import com.github.klboke.kkrepo.server.security.AuthenticatedSubject;
import com.github.klboke.kkrepo.server.security.RepositorySessionAuthentication;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;
import org.springframework.mock.web.MockHttpServletRequest;

class DockerAuthServiceTest {
  @ParameterizedTest
  @CsvSource({"900, 900", "1, 60"})
  void tokenLifetimeStartsAtTheReportedIssueTime(long configuredTtl, long expectedTtl) {
    DockerAuthTokenDao tokens = mock(DockerAuthTokenDao.class);
    var authentication = mock(RepositorySessionAuthentication.class);
    var request = new MockHttpServletRequest("GET", "/service/rest/v1/docker/token");
    var subject = new AuthenticatedSubject("Local", "alice", "local", null,
        new PermissionSubject("Local", "alice", Set.of(), null));
    when(authentication.authenticate(request)).thenReturn(Optional.of(subject));
    var service = new DockerAuthService(tokens, mock(DockerRegistryDao.class), authentication,
        mock(AccessDecisionService.class), configuredTtl);

    Instant before = Instant.now();
    var token = service.grant(request, "registry", List.of());
    Instant after = Instant.now();

    Instant issuedAt = Instant.parse(token.issued_at());
    assertFalse(issuedAt.isBefore(before));
    assertFalse(issuedAt.isAfter(after));
    assertEquals(expectedTtl, token.expires_in());
    verify(tokens).insert(any(), any(), any(), any(), any(), any(), eq(TokenKind.USER), any(),
        eq(issuedAt.plusSeconds(token.expires_in())));
  }

  @Test
  void resetOfTheIssuingKeyRevokesItsBearerTokens() {
    DockerAuthTokenDao tokenDao = mock(DockerAuthTokenDao.class);
    new DockerAuthService(tokenDao, mock(DockerRegistryDao.class),
        mock(RepositorySessionAuthentication.class), mock(AccessDecisionService.class), 900)
        .revokeTokensOf(new com.github.klboke.kkrepo.server.security.ApiKeyRotatedEvent(30L));
    verify(tokenDao).deleteByApiKeyId(30L);
  }

  @Test
  void pushScopeCanBeGrantedFromEditPermissionForManifestAndTagUpdates() {
    DockerAuthTokenDao tokenDao = mock(DockerAuthTokenDao.class);
    RepositorySessionAuthentication authentication = mock(RepositorySessionAuthentication.class);
    AccessDecisionService access = mock(AccessDecisionService.class);
    PermissionSubject permissionSubject = new PermissionSubject("Local", "alice", Set.of("docker-edit"), null);
    AuthenticatedSubject subject = new AuthenticatedSubject(
        "Local", "alice", "local", null, permissionSubject);
    MockHttpServletRequest request = new MockHttpServletRequest("GET", "/service/rest/v1/docker/token");
    when(authentication.authenticate(request)).thenReturn(Optional.of(subject));
    when(access.decide(eq(permissionSubject), any(RepositoryPermission.class))).thenAnswer(invocation -> {
      RepositoryPermission permission = invocation.getArgument(1);
      return permission.action() == PermissionAction.EDIT
          ? AccessDecision.allow()
          : AccessDecision.deny("missing " + permission.action());
    });
    DockerAuthService service =
        new DockerAuthService(tokenDao, mock(DockerRegistryDao.class), authentication, access, 900);

    service.grant(request, "127.0.0.1:18090",
        List.of("repository:docker-hosted/team/app:pull,push"));

    @SuppressWarnings("unchecked")
    ArgumentCaptor<List<Map<String, Object>>> scopes =
        ArgumentCaptor.forClass((Class<List<Map<String, Object>>>) (Class<?>) List.class);
    verify(tokenDao).insert(
        any(),
        eq("Local"),
        eq("alice"),
        eq("local"),
        eq(null),
        eq(null),
        eq(TokenKind.USER),
        scopes.capture(),
        any(Instant.class));
    assertEquals(List.of(Map.of(
        "repository", "docker-hosted",
        "imageName", "team/app",
        "actions", List.of("push"))), scopes.getValue());
  }

  @Test
  void registryCatalogScopeDefersRepositoryAuthorizationToTheRequest() {
    DockerAuthTokenDao tokenDao = mock(DockerAuthTokenDao.class);
    RepositorySessionAuthentication authentication = mock(RepositorySessionAuthentication.class);
    AccessDecisionService access = mock(AccessDecisionService.class);
    PermissionSubject permissionSubject = new PermissionSubject("Local", "alice", Set.of("single-repo-reader"), null);
    AuthenticatedSubject subject = new AuthenticatedSubject(
        "Local", "alice", "local", null, permissionSubject);
    MockHttpServletRequest request = new MockHttpServletRequest("GET", "/service/rest/v1/docker/token");
    when(authentication.authenticate(request)).thenReturn(Optional.of(subject));
    DockerAuthService service =
        new DockerAuthService(tokenDao, mock(DockerRegistryDao.class), authentication, access, 900);

    service.grant(request, "127.0.0.1:18090", List.of("registry:catalog:*"));

    @SuppressWarnings("unchecked")
    ArgumentCaptor<List<Map<String, Object>>> scopes =
        ArgumentCaptor.forClass((Class<List<Map<String, Object>>>) (Class<?>) List.class);
    verify(tokenDao).insert(
        any(),
        eq("Local"),
        eq("alice"),
        eq("local"),
        eq(null),
        eq(null),
        eq(TokenKind.USER),
        scopes.capture(),
        any(Instant.class));
    org.mockito.Mockito.verifyNoInteractions(access);
    assertEquals(List.of(Map.of(
        "repository", "",
        "imageName", "",
        "actions", List.of("catalog"))), scopes.getValue());
  }

  @Test
  void explicitInvalidTokenCredentialsCannotDowngradeToAnonymous() {
    DockerAuthTokenDao tokenDao = mock(DockerAuthTokenDao.class);
    RepositorySessionAuthentication authentication = mock(RepositorySessionAuthentication.class);
    MockHttpServletRequest request = new MockHttpServletRequest("GET", "/service/rest/v1/docker/token");
    when(authentication.hasPresentedCredentials(request)).thenReturn(true);
    DockerAuthService service = new DockerAuthService(tokenDao, mock(DockerRegistryDao.class),
        authentication, mock(AccessDecisionService.class), 900);

    assertThrows(DockerProtocolException.class,
        () -> service.grant(request, "registry", List.of("registry:catalog:*")));
    verify(authentication, org.mockito.Mockito.never()).authenticateAnonymous(any());
    org.mockito.Mockito.verifyNoInteractions(tokenDao);
  }

  @Test
  void anonymousCatalogScopeCanBeGrantedWithoutGlobalRepositoryRead() {
    DockerAuthTokenDao tokenDao = mock(DockerAuthTokenDao.class);
    RepositorySessionAuthentication authentication = mock(RepositorySessionAuthentication.class);
    AccessDecisionService access = mock(AccessDecisionService.class);
    var subject = new AuthenticatedSubject("Local", "anonymous", "local", null,
        new PermissionSubject("Local", "anonymous", Set.of("single-repo-reader"), null));
    when(authentication.authenticateAnonymous(any())).thenReturn(Optional.of(subject));
    DockerAuthService service = new DockerAuthService(tokenDao, mock(DockerRegistryDao.class), authentication, access, 900);

    service.grant(new MockHttpServletRequest("GET", "/service/rest/v1/docker/token"),
        "registry", List.of("registry:catalog:*"));

    verify(tokenDao).insert(any(), eq(DockerAuthService.ANONYMOUS_SUBJECT_SOURCE), eq("anonymous"), eq("local"), eq(null), eq(null), eq(TokenKind.USER),
        eq(List.of(Map.of("repository", "", "imageName", "", "actions", List.of("catalog")))), any());
    org.mockito.Mockito.verifyNoInteractions(access);
  }

  @Test
  void anonymousTokenRestoresOnlyTheCurrentAnonymousIdentity() {
    DockerAuthTokenDao tokenDao = mock(DockerAuthTokenDao.class);
    RepositorySessionAuthentication authentication = mock(RepositorySessionAuthentication.class);
    var subject = new AuthenticatedSubject("Local", "anonymous", "local", null,
        new PermissionSubject("Local", "anonymous", Set.of("single-repo-reader"), null));
    when(tokenDao.findValid(anyString(), any())).thenReturn(Optional.of(new DockerAuthTokenDao.TokenRecord(
        "hash", DockerAuthService.ANONYMOUS_SUBJECT_SOURCE, "anonymous", "local", null, null, TokenKind.USER,
        Map.of("scopes", List.of(Map.of("repository", "proxy", "imageName", "team/app", "actions", List.of("pull")))),
        Instant.now().plusSeconds(60))));
    DockerAuthService service = new DockerAuthService(tokenDao, mock(DockerRegistryDao.class),
        authentication, mock(AccessDecisionService.class), 900);
    var allowed = new MockHttpServletRequest();
    var denied = new MockHttpServletRequest();
    when(authentication.authenticateAnonymousFresh(allowed)).thenReturn(Optional.of(subject));
    assertEquals(Optional.of(subject), service.authenticateBearer(allowed, "anonymous-token"));

    assertTrue(service.authenticateBearer(denied, "anonymous-token").isEmpty());
    var manifest = manifestPath("sha256:" + "a".repeat(64));
    assertEquals(subject, service.authenticateBearer(
        allowed, "anonymous-token", 1L, "proxy", "team/app", "pull", manifest).orElseThrow().subject());
    assertTrue(service.authenticateBearer(
        denied, "anonymous-token", 1L, "proxy", "team/app", "pull", manifest).isEmpty());

    when(authentication.authenticateAnonymousFresh(allowed)).thenReturn(Optional.empty());
    assertTrue(service.authenticateBearer(allowed, "anonymous-token").isEmpty());
    when(authentication.authenticateAnonymousFresh(allowed)).thenReturn(Optional.of(new AuthenticatedSubject(
        "Local", "replacement", "local", null, subject.permissionSubject())));
    assertTrue(service.authenticateBearer(allowed, "anonymous-token").isEmpty());
    when(authentication.authenticateAnonymousFresh(allowed)).thenReturn(Optional.of(new AuthenticatedSubject(
        "Local", "anonymous", "other-realm", null, subject.permissionSubject())));
    assertTrue(service.authenticateBearer(allowed, "anonymous-token").isEmpty());
    verify(authentication, org.mockito.Mockito.never()).authenticateStoredSubject(any(), any(), any(), any(), any());
  }

  @Test
  void connectorPortScopeIsGrantedAgainstMappedRepository() {
    DockerAuthTokenDao tokenDao = mock(DockerAuthTokenDao.class);
    RepositorySessionAuthentication authentication = mock(RepositorySessionAuthentication.class);
    AccessDecisionService access = mock(AccessDecisionService.class);
    PermissionSubject permissionSubject = new PermissionSubject("Local", "alice", Set.of("docker-write"), null);
    AuthenticatedSubject subject = new AuthenticatedSubject(
        "Local", "alice", "local", null, permissionSubject);
    MockHttpServletRequest request = new MockHttpServletRequest("GET", "/service/rest/v1/docker/token");
    request.setAttribute(DockerConnectorConfiguration.CONNECTOR_REPOSITORY_ATTRIBUTE, "docker-hosted");
    when(authentication.authenticate(request)).thenReturn(Optional.of(subject));
    when(access.decide(eq(permissionSubject), any(RepositoryPermission.class))).thenReturn(AccessDecision.allow());
    DockerAuthService service =
        new DockerAuthService(tokenDao, mock(DockerRegistryDao.class), authentication, access, 900);

    service.grant(request, "127.0.0.1:18180",
        List.of("repository:codex/alpine:pull,push"));

    @SuppressWarnings("unchecked")
    ArgumentCaptor<List<Map<String, Object>>> scopes =
        ArgumentCaptor.forClass((Class<List<Map<String, Object>>>) (Class<?>) List.class);
    verify(tokenDao).insert(
        any(),
        eq("Local"),
        eq("alice"),
        eq("local"),
        eq(null),
        eq(null),
        eq(TokenKind.USER),
        scopes.capture(),
        any(Instant.class));
    assertEquals(List.of(Map.of(
        "repository", "docker-hosted",
        "imageName", "codex/alpine",
        "actions", List.of("pull", "push"))), scopes.getValue());
  }

  @Test
  void scannerTokenIsShortLivedAndRestrictedToOneExactImage() {
    DockerAuthTokenDao tokenDao = mock(DockerAuthTokenDao.class);
    DockerRegistryDao docker = mock(DockerRegistryDao.class);
    DockerAuthService service = new DockerAuthService(
        tokenDao,
        docker,
        mock(RepositorySessionAuthentication.class),
        mock(AccessDecisionService.class),
        900);
    String rootDigest = "sha256:" + "a".repeat(64);
    String childDigest = "sha256:" + "b".repeat(64);
    String layerDigest = "sha256:" + "c".repeat(64);
    DockerManifestRecord root = manifest(11L, rootDigest);
    DockerManifestRecord child = manifest(12L, childDigest);
    when(docker.findManifestByDigest(7L, "team/app", rootDigest))
        .thenReturn(Optional.of(root));
    when(docker.findManifestByDigest(7L, "team/app", childDigest))
        .thenReturn(Optional.of(child));
    when(docker.listReferences(11L))
        .thenReturn(List.of(reference(11L, childDigest, "MANIFEST")));
    when(docker.listReferences(12L))
        .thenReturn(List.of(reference(12L, layerDigest, "LAYER")));
    when(tokenDao.scannerResourceAllowed(
        anyString(), eq(ScannerResourceKind.MANIFEST), anyString()))
        .thenAnswer(invocation -> Set.of(rootDigest, childDigest)
            .contains(invocation.getArgument(2)));
    when(tokenDao.scannerResourceAllowed(
        anyString(), eq(ScannerResourceKind.BLOB), anyString()))
        .thenAnswer(invocation -> layerDigest.equals(invocation.getArgument(2)));

    String token =
        service.grantScannerPull(7L, "docker-hosted", "team/app", rootDigest, 120);

    @SuppressWarnings("unchecked")
    ArgumentCaptor<List<Map<String, Object>>> scopes =
        ArgumentCaptor.forClass((Class<List<Map<String, Object>>>) (Class<?>) List.class);
    ArgumentCaptor<String> hash = ArgumentCaptor.forClass(String.class);
    ArgumentCaptor<Instant> expiry = ArgumentCaptor.forClass(Instant.class);
    verify(tokenDao).insert(
        hash.capture(),
        eq(DockerAuthService.SCANNER_SUBJECT_SOURCE),
        eq("scanner"),
        eq(null),
        eq(null),
        eq(null),
        eq(TokenKind.SECURITY_SCANNER),
        scopes.capture(),
        expiry.capture());
    assertEquals(List.of(Map.of(
        "repository", "docker-hosted",
        "imageName", "team/app",
        "actions", List.of("pull"),
        "repositoryId", 7L,
        "rootManifestDigest", rootDigest)), scopes.getValue());
    assertTrue(expiry.getValue().isAfter(Instant.now().plusSeconds(100)));
    @SuppressWarnings("unchecked")
    ArgumentCaptor<List<ScannerTokenResource>> resources =
        ArgumentCaptor.forClass((Class<List<ScannerTokenResource>>) (Class<?>) List.class);
    verify(tokenDao).insertScannerResources(eq(hash.getValue()), resources.capture());
    assertEquals(
        Set.of(
            new ScannerTokenResource(ScannerResourceKind.MANIFEST, rootDigest),
            new ScannerTokenResource(ScannerResourceKind.MANIFEST, childDigest),
            new ScannerTokenResource(ScannerResourceKind.BLOB, layerDigest)),
        Set.copyOf(resources.getValue()));

    DockerAuthTokenDao.TokenRecord stored = new DockerAuthTokenDao.TokenRecord(
        hash.getValue(),
        DockerAuthService.SCANNER_SUBJECT_SOURCE,
        "scanner",
        null,
        null,
        null,
        TokenKind.SECURITY_SCANNER,
        Map.of("scopes", scopes.getValue()),
        expiry.getValue());
    when(tokenDao.findValid(any(String.class), any(Instant.class)))
        .thenReturn(Optional.of(stored));
    DockerAuthService.BearerAuthentication scannerAuthentication =
        service.authenticateBearer(
                new MockHttpServletRequest(),
                token,
                7L,
                "docker-hosted",
                "team/app",
                "pull",
                manifestPath(rootDigest))
            .orElseThrow();
    assertEquals(
        DockerAuthService.SCANNER_SUBJECT_SOURCE,
        scannerAuthentication.subject().source());
    assertTrue(scannerAuthentication.internalScanner());
    assertTrue(service.authenticateBearer(
            new MockHttpServletRequest(),
            token,
            7L,
            "docker-hosted",
            "team/app",
            "pull",
            manifestPath(childDigest))
        .isPresent());
    assertTrue(service.authenticateBearer(
            new MockHttpServletRequest(),
            token,
            7L,
            "docker-hosted",
            "team/app",
            "pull",
            blobPath(layerDigest))
        .isPresent());
    assertThrows(
        DockerProtocolException.class,
        () -> service.authenticateBearer(
            new MockHttpServletRequest(),
            token,
            7L,
            "docker-hosted",
            "team/application",
            "pull",
            manifestPath(rootDigest)));
    assertThrows(
        DockerProtocolException.class,
        () -> service.authenticateBearer(
            new MockHttpServletRequest(),
            token,
            7L,
            "docker-hosted",
            "team/app",
            "push",
            manifestPath(rootDigest)));
    assertThrows(
        DockerProtocolException.class,
        () -> service.authenticateBearer(
            new MockHttpServletRequest(),
            token,
            7L,
            "docker-hosted",
            "team/app",
            "pull",
            new DockerPath(DockerPath.Kind.MANIFEST, "team/app", "latest", null, null)));
    assertThrows(
        DockerProtocolException.class,
        () -> service.authenticateBearer(
            new MockHttpServletRequest(),
            token,
            7L,
            "docker-hosted",
            "team/app",
            "pull",
            blobPath("sha256:" + "d".repeat(64))));
    assertEquals(60, DockerAuthService.scannerPullTokenTtlSeconds(0));
    assertEquals(
        DockerAuthService.MAX_SCANNER_PULL_TOKEN_TTL_SECONDS,
        DockerAuthService.scannerPullTokenTtlSeconds(Long.MAX_VALUE));
    verify(docker, times(1)).listReferences(11L);
    verify(docker, times(1)).listReferences(12L);
  }

  @Test
  void userTokenFromScannerNamedRealmDoesNotBecomeInternalScanner() {
    DockerAuthTokenDao tokenDao = mock(DockerAuthTokenDao.class);
    RepositorySessionAuthentication authentication = mock(RepositorySessionAuthentication.class);
    DockerAuthService service = new DockerAuthService(
        tokenDao,
        mock(DockerRegistryDao.class),
        authentication,
        mock(AccessDecisionService.class),
        900);
    PermissionSubject permissions =
        new PermissionSubject(DockerAuthService.SCANNER_SUBJECT_SOURCE, "alice", Set.of(), null);
    AuthenticatedSubject ordinary = new AuthenticatedSubject(
        DockerAuthService.SCANNER_SUBJECT_SOURCE,
        "alice",
        "realm-1",
        null,
        permissions);
    DockerAuthTokenDao.TokenRecord stored = new DockerAuthTokenDao.TokenRecord(
        "a".repeat(64),
        DockerAuthService.SCANNER_SUBJECT_SOURCE,
        "alice",
        "realm-1",
        null,
        null,
        TokenKind.USER,
        Map.of("scopes", List.of(Map.of(
            "repository", "docker-hosted",
            "imageName", "team/app",
            "actions", List.of("pull")))),
        Instant.now().plusSeconds(120));
    when(tokenDao.findValid(any(String.class), any(Instant.class)))
        .thenReturn(Optional.of(stored));
    when(authentication.authenticateStoredSubject(
        DockerAuthService.SCANNER_SUBJECT_SOURCE, "alice", "realm-1", null, null))
        .thenReturn(Optional.of(ordinary));

    DockerAuthService.BearerAuthentication restored =
        service.authenticateBearer(
                new MockHttpServletRequest(),
                "token",
                7L,
                "docker-hosted",
                "team/app",
                "pull",
                manifestPath("sha256:" + "a".repeat(64)))
            .orElseThrow();

    assertEquals(DockerAuthService.SCANNER_SUBJECT_SOURCE, restored.subject().source());
    assertFalse(restored.internalScanner());
  }

  private static DockerManifestRecord manifest(long id, String digest) {
    return new DockerManifestRecord(
        id,
        7L,
        "team/app",
        new byte[32],
        "sha256",
        digest,
        new byte[32],
        "application/vnd.oci.image.manifest.v1+json",
        null,
        null,
        null,
        id + 100,
        10,
        "tester",
        "127.0.0.1",
        null,
        Map.of(),
        Instant.now(),
        Instant.now());
  }

  private static DockerManifestReferenceRecord reference(
      long manifestId, String digest, String kind) {
    return new DockerManifestReferenceRecord(
        null,
        manifestId,
        7L,
        "team/app",
        digest,
        new byte[32],
        kind,
        null,
        10L,
        Map.of(),
        Map.of());
  }

  @Test
  void grantFreezesTheStagingSessionInTheBearer() {
    DockerAuthTokenDao tokenDao = mock(DockerAuthTokenDao.class);
    RepositorySessionAuthentication authentication =
        mock(RepositorySessionAuthentication.class);
    com.github.klboke.kkrepo.staging.StagingSessionLookup stagingLookup =
        mock(com.github.klboke.kkrepo.staging.StagingSessionLookup.class);
    AccessDecisionService access = mock(AccessDecisionService.class);
    PermissionSubject permissions =
        new PermissionSubject("Local", "alice", Set.of("docker-edit"), null);
    AuthenticatedSubject staging = new AuthenticatedSubject(
        "Local", "alice", "local", 9L, permissions, Boolean.TRUE, "7", null);
    MockHttpServletRequest request =
        new MockHttpServletRequest("GET", "/service/rest/v1/docker/token");
    when(authentication.authenticate(request)).thenReturn(Optional.of(staging));
    when(stagingLookup.stagingSessionOf(staging)).thenReturn(Optional.of("7"));
    when(access.decide(eq(permissions), any(RepositoryPermission.class)))
        .thenReturn(AccessDecision.allow());
    DockerAuthService service = new DockerAuthService(
        tokenDao, mock(DockerRegistryDao.class), authentication, access, 900);
    service.setStagingSessionLookup(stagingLookup);

    service.grant(request, "127.0.0.1:18090",
        List.of("repository:docker-hosted/team/app:pull,push"));

    verify(tokenDao).insert(
        any(),
        eq("Local"),
        eq("alice"),
        eq("local"),
        eq(9L),
        eq((String) null),
        eq(TokenKind.USER),
        any(),
        eq("7"),
        any(Instant.class));
  }

  @Test
  void aBearerRestrictedToAStagingSessionNeverBecomesLiveAfterTheKeyIsGone() {
    DockerAuthTokenDao tokenDao = mock(DockerAuthTokenDao.class);
    RepositorySessionAuthentication authentication =
        mock(RepositorySessionAuthentication.class);
    com.github.klboke.kkrepo.staging.StagingSessionLookup stagingLookup =
        mock(com.github.klboke.kkrepo.staging.StagingSessionLookup.class);
    DockerAuthService service = new DockerAuthService(
        tokenDao, mock(DockerRegistryDao.class), authentication,
        mock(AccessDecisionService.class), 900);
    service.setStagingSessionLookup(stagingLookup);
    PermissionSubject permissions = new PermissionSubject("Local", "alice", Set.of("push"), null);
    // The API key row was deleted by cancel/rotation on another replica: the restored subject no
    // longer knows its credential class.
    AuthenticatedSubject restored = new AuthenticatedSubject(
        "Local", "alice", "local", 9L, permissions);
    DockerAuthTokenDao.TokenRecord stored = new DockerAuthTokenDao.TokenRecord(
        "a".repeat(64),
        "Local",
        "alice",
        "local",
        9L,
        null,
        TokenKind.USER,
        Map.of("scopes", List.of(Map.of(
            "repository", "docker-hosted",
            "imageName", "team/app",
            "actions", List.of("push")))),
        Instant.now().plusSeconds(600),
        "7");
    when(tokenDao.findValid(any(String.class), any(Instant.class)))
        .thenReturn(Optional.of(stored));
    when(authentication.authenticateStoredSubject("Local", "alice", "local", 9L, null))
        .thenReturn(Optional.of(restored));
    when(stagingLookup.stagingSessionOf(restored)).thenReturn(Optional.empty());

    DockerAuthService.BearerAuthentication authenticationResult = service.authenticateBearer(
        new MockHttpServletRequest(), "token", 5L, "docker-hosted", "team/app", "push", null).orElseThrow();

    // The restriction stored in the bearer survives the API key: the manifest PUT still resolves
    // to session 7 instead of the live repository.
    assertTrue(authenticationResult.subject().isStagingToken());
    assertEquals("7", authenticationResult.subject().stagingSession());
  }

  @Test
  void aBearerWithoutAStagingRestrictionStaysAnOrdinaryCredential() {
    DockerAuthTokenDao tokenDao = mock(DockerAuthTokenDao.class);
    RepositorySessionAuthentication authentication =
        mock(RepositorySessionAuthentication.class);
    com.github.klboke.kkrepo.staging.StagingSessionLookup stagingLookup =
        mock(com.github.klboke.kkrepo.staging.StagingSessionLookup.class);
    DockerAuthService service = new DockerAuthService(
        tokenDao, mock(DockerRegistryDao.class), authentication,
        mock(AccessDecisionService.class), 900);
    service.setStagingSessionLookup(stagingLookup);
    AuthenticatedSubject restored = new AuthenticatedSubject(
        "Local", "alice", "local", 9L,
        new PermissionSubject("Local", "alice", Set.of("push"), null));
    DockerAuthTokenDao.TokenRecord stored = new DockerAuthTokenDao.TokenRecord(
        "b".repeat(64),
        "Local",
        "alice",
        "local",
        9L,
        TokenKind.USER,
        Map.of("scopes", List.of(Map.of(
            "repository", "docker-hosted",
            "imageName", "team/app",
            "actions", List.of("push")))),
        Instant.now().plusSeconds(600));
    when(tokenDao.findValid(any(String.class), any(Instant.class)))
        .thenReturn(Optional.of(stored));
    when(authentication.authenticateStoredSubject("Local", "alice", "local", 9L, null))
        .thenReturn(Optional.of(restored));
    when(stagingLookup.stagingSessionOf(restored)).thenReturn(Optional.empty());

    DockerAuthService.BearerAuthentication authenticationResult = service.authenticateBearer(
        new MockHttpServletRequest(), "token", 5L, "docker-hosted", "team/app", "push", null).orElseThrow();

    assertFalse(authenticationResult.subject().isStagingToken());
    assertTrue(authenticationResult.subject().hasStagingClassification());
  }

  private static DockerPath manifestPath(String digest) {
    return new DockerPath(
        DockerPath.Kind.MANIFEST,
        "team/app",
        digest,
        DockerDigest.parse(digest),
        null);
  }

  private static DockerPath blobPath(String digest) {
    return new DockerPath(
        DockerPath.Kind.BLOB,
        "team/app",
        null,
        DockerDigest.parse(digest),
        null);
  }
}
