package com.github.klboke.kkrepo.server.management;

import com.github.klboke.kkrepo.staging.StagingCredentialBinding;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.github.klboke.kkrepo.auth.PermissionSubject;
import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.persistence.jdbc.api.RepositoryDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.RepositoryRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.StagingSessionRecord;
import com.github.klboke.kkrepo.server.security.AuthenticatedSubject;
import com.github.klboke.kkrepo.server.security.ForwardedHeaderPolicy;
import com.github.klboke.kkrepo.server.security.SecurityAuthenticationService;
import com.github.klboke.kkrepo.staging.StagingService;
import com.github.klboke.kkrepo.staging.StagingService.StagingItemView;
import com.github.klboke.kkrepo.staging.StagingService.StagingRepositoryView;
import com.github.klboke.kkrepo.staging.StagingService.StagingSessionView;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

class NexusStagingManagementServiceTest {
  private final StagingService staging = mock(StagingService.class);
  private final RepositoryDao repositories = mock(RepositoryDao.class);
  private final ForwardedHeaderPolicy forwarded = mock(ForwardedHeaderPolicy.class);
  private final SecurityAuthenticationService authentication =
      mock(SecurityAuthenticationService.class);
  private final NexusStagingManagementService service = new NexusStagingManagementService(
      staging, repositories, new NexusStagingIdCodec(), forwarded, authentication);

  @Test
  void exposesStagedAssetsUsingNexusShapes() {
    PermissionSubject actor = new PermissionSubject("LOCAL", "alice", Set.of(), null);
    MockHttpServletRequest request = request(actor);
    StagingItemView item = item(11, "releases/demo.txt", "demo.txt", "1.0.0");
    when(staging.getByKey(eq("session-1"), any())).thenReturn(session());
    when(staging.itemsByKey(eq("7"), any())).thenReturn(List.of(item));
    when(repositories.findById(1L)).thenReturn(Optional.of(repository()));
    when(repositories.findByName("raw-hosted")).thenReturn(Optional.of(repository()));

    var page = service.searchAssets("raw-hosted", "session-1", null, request);

    assertEquals(1, page.items().size());
    assertEquals("releases/demo.txt", page.items().getFirst().path());
    assertTrue(page.items().getFirst().downloadUrl().contains("stagingSession=7"));
    assertEquals(new NexusStagingIdCodec().encodeAsset(7, 11),
        page.items().getFirst().id());
  }

  @Test
  void exposesStagedComponentsGroupedByProjection() {
    PermissionSubject actor = new PermissionSubject("LOCAL", "alice", Set.of(), null);
    MockHttpServletRequest request = request(actor);
    when(staging.getByKey(eq("7"), any())).thenReturn(session());
    when(staging.itemsByKey(eq("7"), any())).thenReturn(List.of(
        item(1, "demo/a.txt", "demo", "1.0.0"),
        item(2, "demo/b.txt", "demo", "1.0.0")));
    when(repositories.findById(1L)).thenReturn(Optional.of(repository()));
    when(repositories.findByName("raw-hosted")).thenReturn(Optional.of(repository()));

    var page = service.components("raw-hosted", "7", request);

    assertEquals(1, page.items().size());
    assertEquals("demo", page.items().getFirst().name());
    assertEquals(2, page.items().getFirst().assets().size());
  }

  @Test
  void listsOnlyRepositoriesInTheSession() {
    PermissionSubject actor = new PermissionSubject("LOCAL", "alice", Set.of(), null);
    MockHttpServletRequest request = request(actor);
    when(staging.getByKey(eq("7"), any())).thenReturn(session());
    when(repositories.findById(1L)).thenReturn(Optional.of(repository()));
    when(forwarded.serverBaseUrl(request)).thenReturn("https://repo.test");

    var repositories = service.repositories("7", request);

    assertEquals(1, repositories.size());
    assertEquals("raw-hosted", repositories.getFirst().name());
    assertEquals("https://repo.test/repository/raw-hosted",
        repositories.getFirst().url());
  }

  @Test
  void aRequestWithoutAnySessionSelectorIsRejected() {
    MockHttpServletRequest request = request(actor());

    org.springframework.web.server.ResponseStatusException error =
        org.junit.jupiter.api.Assertions.assertThrows(
            org.springframework.web.server.ResponseStatusException.class,
            () -> service.searchAssets(null, null, null, request));
    assertEquals(org.springframework.http.HttpStatus.BAD_REQUEST, error.getStatusCode());
  }

  @Test
  void lazilyAuthenticatedCredentialsReachTheStagedListing() {
    // The maintenance listings authenticate lazily: the security filter never set the subject
    // attribute, but the request carries valid Basic credentials. The listing must authenticate
    // through the existing flow instead of failing with 401.
    MockHttpServletRequest request = new MockHttpServletRequest("GET", "/service/rest/v1/assets");
    request.addHeader("Authorization", "Basic dXNlcjpwYXNz");
    AuthenticatedSubject owner = new AuthenticatedSubject(
        "LOCAL", "alice", "api-key", null, actor());
    when(authentication.authenticate(request)).thenReturn(Optional.of(owner));
    when(staging.getByKey(eq("7"), any())).thenReturn(session());
    when(staging.itemsByKey(eq("7"), any())).thenReturn(List.of(
        item(1, "a.txt", "a", "1.0")));
    when(repositories.findById(1L)).thenReturn(Optional.of(repository()));

    var page = service.searchAssets(null, "7", null, request);

    assertEquals(1, page.items().size());
    assertEquals(owner, request.getAttribute(AuthenticatedSubject.REQUEST_ATTRIBUTE));
  }

  @Test
  void presentedButUnresolvableCredentialsDoNotFallBackToAnonymous() {
    MockHttpServletRequest request = new MockHttpServletRequest("GET", "/service/rest/v1/assets");
    request.addHeader("Authorization", "Basic dXNlcjpwYXNz");
    when(authentication.authenticate(request)).thenReturn(Optional.empty());
    when(staging.getByKey(eq("7"), any())).thenReturn(session());

    org.springframework.web.server.ResponseStatusException error =
        org.junit.jupiter.api.Assertions.assertThrows(
            org.springframework.web.server.ResponseStatusException.class,
            () -> service.searchAssets(null, "7", null, request));
    assertEquals(org.springframework.http.HttpStatus.UNAUTHORIZED, error.getStatusCode());
  }

  @Test
  void theSessionCanComeFromTheHeaderOrTheBoundCredential() {
    MockHttpServletRequest header = request(actor());
    header.addHeader(StagingService.HEADER, "7");
    when(staging.getByKey(eq("7"), any())).thenReturn(session());
    when(staging.itemsByKey(eq("7"), any())).thenReturn(List.of());
    when(repositories.findById(1L)).thenReturn(Optional.of(repository()));

    assertTrue(service.searchAssets(null, null, null, header).items().isEmpty());

    MockHttpServletRequest bound = request(actor());
    bound.setAttribute(
        com.github.klboke.kkrepo.staging.StagingCredentialBinding.SESSION_ATTRIBUTE, "7");
    assertTrue(service.searchAssets(null, null, null, bound).items().isEmpty());
  }

  @Test
  void anUnknownRepositoryFilterIsNotFound() {
    MockHttpServletRequest request = request(actor());
    when(staging.getByKey(eq("7"), any())).thenReturn(session());
    when(repositories.findByName("missing")).thenReturn(Optional.empty());

    org.springframework.web.server.ResponseStatusException error =
        org.junit.jupiter.api.Assertions.assertThrows(
            org.springframework.web.server.ResponseStatusException.class,
            () -> service.searchAssets("missing", "7", null, request));
    assertEquals(org.springframework.http.HttpStatus.NOT_FOUND, error.getStatusCode());
  }

  @Test
  void aContinuationTokenFromAnotherSessionIsRejected() {
    MockHttpServletRequest request = request(actor());
    when(staging.getByKey(eq("7"), any())).thenReturn(session());
    String foreign = new NexusAssetIdCodec().encodeContinuation(8L, 3L);

    org.springframework.web.server.ResponseStatusException error =
        org.junit.jupiter.api.Assertions.assertThrows(
            org.springframework.web.server.ResponseStatusException.class,
            () -> service.searchAssets(null, "7", foreign, request));
    assertEquals(org.springframework.http.HttpStatus.BAD_REQUEST, error.getStatusCode());
  }

  @Test
  void aContinuationTokenResumesAfterTheGivenItem() {
    MockHttpServletRequest request = request(actor());
    when(staging.getByKey(eq("7"), any())).thenReturn(session());
    when(staging.itemsByKey(eq("7"), any())).thenReturn(List.of(
        item(1, "a.txt", "a", "1.0"), item(2, "b.txt", "b", "1.0")));
    when(repositories.findById(1L)).thenReturn(Optional.of(repository()));
    String token = new NexusAssetIdCodec().encodeContinuation(7L, 1L);

    var page = service.searchAssets(null, "7", token, request);

    assertEquals(1, page.items().size());
    assertEquals("b.txt", page.items().getFirst().path());
    assertEquals(null, page.continuationToken());
  }

  @Test
  void aStagedAssetIsServedWithItsChecksumsAndUploader() {
    MockHttpServletRequest request = request(actor());
    when(staging.getByKey(eq("7"), any())).thenReturn(session());
    when(staging.itemByKey(eq("7"), eq(11L), any())).thenReturn(Optional.of(item(
        11, "releases/demo.txt", "demo", "1.0.0",
        Map.of("stagingComponent", Map.of("name", "demo", "version", "1.0.0"),
            "md5", "b".repeat(32), "sha1", "c".repeat(40), "stagedBy", "alice",
            "stagingSession", "7"))));
    when(repositories.findById(1L)).thenReturn(Optional.of(repository()));
    when(forwarded.serverBaseUrl(request)).thenReturn("https://repo.test");

    var asset = service.getAsset(new NexusStagingIdCodec().encodeAsset(7, 11), request);

    assertEquals("releases/demo.txt", asset.path());
    assertEquals("text/plain", asset.contentType());
    assertEquals("alice", asset.uploader());
    assertEquals("b".repeat(32), asset.checksum().get("md5"));
    assertEquals("a".repeat(64), asset.checksum().get("sha256"));
    // Staging bookkeeping is not exposed as format attributes.
    Map<?, ?> rawAttributes = (Map<?, ?>) asset.formatAttributes().get("raw");
    assertTrue(rawAttributes != null && !rawAttributes.containsKey("stagingSession"),
        String.valueOf(asset.formatAttributes()));
    assertEquals("https://repo.test/repository/raw-hosted/releases/demo.txt?stagingSession=7",
        asset.downloadUrl());
  }

  @Test
  void aMissingStagedAssetOrComponentIsNotFound() {
    MockHttpServletRequest request = request(actor());
    when(staging.getByKey(eq("7"), any())).thenReturn(session());
    when(staging.itemByKey(eq("7"), eq(99L), any())).thenReturn(Optional.empty());

    org.springframework.web.server.ResponseStatusException asset =
        org.junit.jupiter.api.Assertions.assertThrows(
            org.springframework.web.server.ResponseStatusException.class,
            () -> service.getAsset(new NexusStagingIdCodec().encodeAsset(7, 99), request));
    assertEquals(org.springframework.http.HttpStatus.NOT_FOUND, asset.getStatusCode());

    when(staging.itemsByKey(eq("7"), any())).thenReturn(List.of(item(1, "a.txt", "a", "1.0")));
    org.springframework.web.server.ResponseStatusException component =
        org.junit.jupiter.api.Assertions.assertThrows(
            org.springframework.web.server.ResponseStatusException.class,
            () -> service.getComponent(
                new NexusStagingIdCodec().encodeComponent(7, 1, "ns", "missing", "1.0", "raw"),
                request));
    assertEquals(org.springframework.http.HttpStatus.NOT_FOUND, component.getStatusCode());
  }

  @Test
  void deletingAStagedAssetDelegatesToTheSessionItem() {
    MockHttpServletRequest request = request(actor());
    when(staging.deleteItemByKey(eq("7"), eq(11L), any(), anyString())).thenReturn(1);

    assertEquals(1, service.deleteAsset(
        new NexusStagingIdCodec().encodeAsset(7, 11), request));
  }

  @Test
  void stagingIdsAreRecognisedByTheirPrefix() {
    assertTrue(service.isStagingId(new NexusStagingIdCodec().encodeAsset(7, 11)));
    assertTrue(!service.isStagingId("MQ=="));
  }

  @Test
  void componentsWithoutAProjectionFallBackToTheirPath() {
    MockHttpServletRequest request = request(actor());
    when(staging.getByKey(eq("7"), any())).thenReturn(session());
    when(staging.itemsByKey(eq("7"), any())).thenReturn(List.of(
        new StagingItemView(3L, 1L, "raw", "loose/file.txt", "ADD", "STAGED", "text/plain",
            5L, "a".repeat(64), "loose/file.txt", Map.of(), Instant.EPOCH, Instant.EPOCH)));
    when(repositories.findById(1L)).thenReturn(Optional.of(repository()));

    var page = service.components(null, "7", request);

    assertEquals(1, page.items().size());
    assertEquals("loose/file.txt", page.items().getFirst().name());
    assertEquals(null, page.items().getFirst().version());
  }

  private static PermissionSubject actor() {
    return new PermissionSubject("LOCAL", "alice", Set.of(), null);
  }

  private StagingItemView item(
      long id, String path, String name, String version, Map<String, Object> attributes) {
    return new StagingItemView(
        id, 1L, "raw", path, "ADD", "STAGED", "text/plain", 5L,
        "a".repeat(64), path, attributes, Instant.EPOCH, Instant.EPOCH);
  }

  private StagingSessionView session() {
    StagingSessionRecord record = new StagingSessionRecord(
        7L, "release-1", "OPEN", 1, "LOCAL", "alice", Instant.EPOCH, Instant.EPOCH,
        null, null, Instant.MAX, null, Map.of());
    return new StagingSessionView(
        record, List.of(new StagingRepositoryView(1L, "raw-hosted", "raw")), 2);
  }

  private StagingItemView item(long id, String path, String name, String version) {
    return new StagingItemView(
        id, 1L, "raw", path, "ADD", "STAGED", "text/plain", 5L,
        "a".repeat(64), path,
        Map.of(
            "stagingComponent",
            Map.of("name", name, "version", version, "kind", "raw")),
        Instant.EPOCH, Instant.EPOCH);
  }

  private RepositoryRecord repository() {
    return new RepositoryRecord(
        1L, "raw-hosted", RepositoryFormat.RAW, RepositoryType.HOSTED, "raw-hosted", true,
        1L, null, null, null, null, "ALLOW", true, Map.of());
  }

  private MockHttpServletRequest request(PermissionSubject actor) {
    MockHttpServletRequest request = new MockHttpServletRequest("GET", "/service/rest/v1/assets");
    request.setAttribute(
        AuthenticatedSubject.REQUEST_ATTRIBUTE,
        new AuthenticatedSubject("LOCAL", "alice", "realm", null, actor));
    return request;
  }
}
