package com.github.klboke.kkrepo.server.management;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import com.github.klboke.kkrepo.server.management.NexusAssetManagementService.AssetPage;
import com.github.klboke.kkrepo.server.management.NexusAssetManagementService.InvalidSearchRequestException;
import com.github.klboke.kkrepo.server.management.NexusComponentSearchService.SearchCriteria;
import com.github.klboke.kkrepo.staging.StagingService;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockHttpServletRequest;

class NexusAssetControllerTest {

  @Test
  void searchDelegatesSupportedParametersAndRejectsUnsupportedParameters() {
    NexusAssetManagementService service = mock(NexusAssetManagementService.class);
    NexusComponentSearchService searchService = mock(NexusComponentSearchService.class);
    NexusAssetController controller = new NexusAssetController(service, searchService);
    MockHttpServletRequest request = new MockHttpServletRequest();
    AssetPage expected = new AssetPage(List.of(), null);
    SearchCriteria criteria = new SearchCriteria("raw-hosted", "raw", "/tool", "tool", "1.0*", "tool*");
    when(searchService.searchAssets(criteria, "next", request)).thenReturn(expected);

    AssetPage actual = controller.search(Map.of(
        "repository", "raw-hosted",
        "format", "raw",
        "group", "/tool",
        "name", "tool",
        "version", "1.0*",
        "q", "tool*",
        "continuationToken", "next"), request);

    assertSame(expected, actual);
    verify(searchService).searchAssets(criteria, "next", request);

    InvalidSearchRequestException failure = assertThrows(
        InvalidSearchRequestException.class,
        () -> controller.search(Map.of(
            "repository", "raw-hosted",
            "q", "tool",
            "sort", "name"), request));
    assertEquals("Unsupported asset search parameter: sort", failure.getMessage());
    verifyNoInteractions(service);
  }

  @Test
  void getDeleteAndExceptionHandlersPreserveHttpContracts() {
    NexusAssetManagementService service = mock(NexusAssetManagementService.class);
    NexusAssetController controller =
        new NexusAssetController(service, mock(NexusComponentSearchService.class));
    MockHttpServletRequest request = new MockHttpServletRequest();
    when(service.delete("asset-id", request)).thenReturn(HttpStatus.NO_CONTENT.value());
    AssetPage page = new AssetPage(List.of(), null);
    when(service.list("raw-hosted", "next", request)).thenReturn(page);

    assertSame(page, controller.assets(
        Map.of("repository", "raw-hosted", "continuationToken", "next"), request));
    assertNull(controller.get("asset-id", request));
    assertEquals(HttpStatus.NO_CONTENT, controller.delete("asset-id", request).getStatusCode());
    verify(service).get("asset-id", request);
    verify(service).delete("asset-id", request);

    assertEquals(HttpStatus.UNPROCESSABLE_ENTITY,
        controller.invalidAssetId(null).getStatusCode());
    assertEquals(HttpStatus.BAD_REQUEST, controller.invalidSearch(null).getStatusCode());
    assertEquals(HttpStatus.NOT_FOUND, controller.notFound(null).getStatusCode());
    assertEquals(HttpStatus.METHOD_NOT_ALLOWED,
        controller.unsupportedDelete(null).getStatusCode());
  }

  @Test
  void aStagingSessionSelectsTheStagedViewOnEveryEndpoint() {
    NexusAssetManagementService live = mock(NexusAssetManagementService.class);
    NexusComponentSearchService search = mock(NexusComponentSearchService.class);
    NexusStagingManagementService staging = mock(NexusStagingManagementService.class);
    NexusAssetController controller = new NexusAssetController(live, search, staging);
    MockHttpServletRequest request = new MockHttpServletRequest();
    Map<String, String> staged = Map.of("repository", "raw-hosted", "stagingSession", "s1");
    AssetPage page = new AssetPage(List.of(), null);
    when(staging.searchAssets("raw-hosted", "s1", null, request)).thenReturn(page);
    when(staging.isStagingId("staged-id")).thenReturn(true);
    when(staging.deleteAsset("staged-id", request)).thenReturn(1, 0);

    assertSame(page, controller.search(staged, request));
    assertSame(page, controller.assets(staged, request));
    controller.components(staged, request);
    controller.get("staged-id", request);
    controller.component("staged-id", request);
    assertEquals(HttpStatus.NO_CONTENT, controller.delete("staged-id", request).getStatusCode());
    assertEquals(HttpStatus.NOT_FOUND, controller.delete("staged-id", request).getStatusCode());

    verify(staging).components("raw-hosted", "s1", request);
    verify(staging).getAsset("staged-id", request);
    verify(staging).getComponent("staged-id", request);
    verifyNoInteractions(live, search);
    assertEquals(HttpStatus.UNPROCESSABLE_ENTITY,
        controller.invalidStagingId(new RuntimeException()).getStatusCode());
  }

  @Test
  void everyRouteIsMappedOnceAndAssetListingAnswersOverHttp() throws Exception {
    NexusAssetManagementService live = mock(NexusAssetManagementService.class);
    NexusStagingManagementService staging = mock(NexusStagingManagementService.class);
    // Building the dispatcher registers the mappings, as the application context does at startup.
    var mvc = org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup(
        new NexusAssetController(live, mock(NexusComponentSearchService.class), staging)).build();
    var status = org.springframework.test.web.servlet.result.MockMvcResultMatchers.status();

    mvc.perform(get("/service/rest/v1/assets?repository=raw-hosted")).andExpect(status.isOk());
    mvc.perform(get("/service/rest/v1/assets?repository=raw-hosted&stagingSession=s1"))
        .andExpect(status.isOk());
    mvc.perform(get("/service/rest/v1/assets")).andExpect(status.isBadRequest());

    verify(live).list(eq("raw-hosted"), isNull(), any());
    verify(staging).searchAssets(eq("raw-hosted"), eq("s1"), isNull(), any());
  }

  @Test
  void stagedListingsAuthenticatePresentedCredentialsThroughTheRealService() throws Exception {
    // The mapping test above mocks the staging service, which hid that the staged listings only
    // trusted the pre-authenticated request attribute and rejected valid Basic credentials with
    // 401. This drives the real service: credentials presented but not yet authenticated must be
    // resolved through the existing authentication flow on all three Nexus listing routes.
    StagingService stagingService = mock(StagingService.class);
    com.github.klboke.kkrepo.persistence.jdbc.api.RepositoryDao repositoryDao =
        mock(com.github.klboke.kkrepo.persistence.jdbc.api.RepositoryDao.class);
    com.github.klboke.kkrepo.server.security.ForwardedHeaderPolicy forwarded =
        mock(com.github.klboke.kkrepo.server.security.ForwardedHeaderPolicy.class);
    com.github.klboke.kkrepo.server.security.SecurityAuthenticationService authentication =
        mock(com.github.klboke.kkrepo.server.security.SecurityAuthenticationService.class);
    NexusStagingManagementService real = new NexusStagingManagementService(
        stagingService, repositoryDao, new NexusStagingIdCodec(), forwarded, authentication);
    var mvc = org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup(
        new NexusAssetController(
            mock(NexusAssetManagementService.class),
            mock(NexusComponentSearchService.class),
            real)).build();
    var status = org.springframework.test.web.servlet.result.MockMvcResultMatchers.status();

    com.github.klboke.kkrepo.auth.PermissionSubject ownerSubject =
        new com.github.klboke.kkrepo.auth.PermissionSubject("LOCAL", "alice", java.util.Set.of(), null);
    com.github.klboke.kkrepo.server.security.AuthenticatedSubject owner =
        new com.github.klboke.kkrepo.server.security.AuthenticatedSubject(
            "LOCAL", "alice", "api-key", null, ownerSubject);
    when(authentication.authenticate(any())).thenAnswer(invocation -> {
      // The real authentication service resolves presented credentials only.
      jakarta.servlet.http.HttpServletRequest request = invocation.getArgument(0);
      return request.getHeader("Authorization") == null
          ? java.util.Optional.empty() : java.util.Optional.of(owner);
    });
    Instant now = Instant.now();
    com.github.klboke.kkrepo.persistence.jdbc.api.model.StagingSessionRecord record =
        new com.github.klboke.kkrepo.persistence.jdbc.api.model.StagingSessionRecord(
            7L, "release", "FROZEN", 1, "LOCAL", "alice", now, now,
            now, null, now.plusSeconds(3600), null, Map.of());
    StagingService.StagingSessionView view = new StagingService.StagingSessionView(
        record, List.of(new StagingService.StagingRepositoryView(1L, "raw-hosted", "raw")), 1);
    when(stagingService.getByKey(eq("7"), any())).thenReturn(view);
    when(stagingService.itemsByKey(eq("7"), any())).thenReturn(List.of(
        new StagingService.StagingItemView(
            11L, 1L, "raw", "demo/a.txt", "ADD", "STAGED", "text/plain", 5L,
            "a".repeat(64), "demo/a.txt",
            Map.of("stagingComponent", Map.of("name", "a", "version", "1.0.0", "kind", "raw")),
            now, now)));
    com.github.klboke.kkrepo.persistence.jdbc.api.model.RepositoryRecord repository =
        new com.github.klboke.kkrepo.persistence.jdbc.api.model.RepositoryRecord(
            1L, "raw-hosted", com.github.klboke.kkrepo.core.RepositoryFormat.RAW,
            com.github.klboke.kkrepo.core.RepositoryType.HOSTED, "raw-hosted", true,
            1L, null, null, null, null, "ALLOW", true, Map.of());
    when(repositoryDao.findById(1L)).thenReturn(java.util.Optional.of(repository));
    when(repositoryDao.findByName("raw-hosted")).thenReturn(java.util.Optional.of(repository));
    when(forwarded.serverBaseUrl(any())).thenReturn("https://repo.test");

    for (String route : List.of(
        "/service/rest/v1/assets?repository=raw-hosted&stagingSession=7",
        "/service/rest/v1/search/assets?repository=raw-hosted&stagingSession=7",
        "/service/rest/v1/components?repository=raw-hosted&stagingSession=7")) {
      mvc.perform(get(route).header("Authorization", "Basic dXNlcjpwYXNz"))
          .andExpect(status.isOk());
    }
    // Without credentials the listings still demand authentication.
    mvc.perform(get("/service/rest/v1/assets?repository=raw-hosted&stagingSession=7"))
        .andExpect(status.isUnauthorized());
  }

  @Test
  void liveRequestsNeverReachTheStagedView() {
    NexusAssetManagementService live = mock(NexusAssetManagementService.class);
    NexusComponentSearchService search = mock(NexusComponentSearchService.class);
    MockHttpServletRequest request = new MockHttpServletRequest();
    for (NexusStagingManagementService staging : new NexusStagingManagementService[] {
        null, mock(NexusStagingManagementService.class)}) {
      NexusAssetController controller = new NexusAssetController(live, search, staging);
      controller.assets(Map.of("repository", "raw-hosted", "stagingSession", " "), request);
      controller.components(Map.of("repository", "raw-hosted"), request);
      controller.component("live-id", request);
      assertThrows(InvalidSearchRequestException.class,
          () -> controller.assets(Map.of(), request));
    }
    var twice = org.mockito.Mockito.times(2);
    verify(live, twice).list("raw-hosted", null, request);
    verifyNoInteractions(search);
    verify(live, twice).components("raw-hosted", null, request);
    verify(live, twice).getComponent("live-id", request);

    NexusAssetController withoutStaging = new NexusAssetController(live, search);
    assertEquals(HttpStatus.SERVICE_UNAVAILABLE, assertThrows(
        org.springframework.web.server.ResponseStatusException.class,
        () -> withoutStaging.components(Map.of("stagingSession", "s1"), request)).getStatusCode());
  }
}
