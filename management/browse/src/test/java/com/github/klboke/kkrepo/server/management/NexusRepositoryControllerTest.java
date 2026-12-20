package com.github.klboke.kkrepo.server.management;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.server.catalog.RepositoryNotFoundException;
import com.github.klboke.kkrepo.server.catalog.RepositoryView;
import com.github.klboke.kkrepo.server.management.NexusAssetManagementService.AssetNotFoundException;
import com.github.klboke.kkrepo.server.repositories.RepositoryService;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

class NexusRepositoryControllerTest {
  private final RepositoryService repositories = mock(RepositoryService.class);
  private final NexusStagingManagementService staging = mock(NexusStagingManagementService.class);
  private final NexusAssetAuthorizer authorizer = mock(NexusAssetAuthorizer.class);
  private final NexusRepositoryController controller =
      new NexusRepositoryController(repositories, staging, authorizer);
  private final MockHttpServletRequest request = new MockHttpServletRequest();

  @Test
  void listsTheCatalogWhenNoStagingSessionIsGiven() {
    when(repositories.list()).thenReturn(List.of(
        repositoryView("raw-hosted", RepositoryFormat.RAW, RepositoryType.HOSTED, true),
        repositoryView("legacy", null, null, false)));

    List<NexusRepositoryController.RepositoryXo> result = controller.list(null, request);

    assertEquals(2, result.size());
    assertEquals("raw-hosted", result.get(0).name());
    assertEquals("raw", result.get(0).format());
    assertEquals("hosted", result.get(0).type());
    assertEquals("https://repo.test/repository/raw-hosted", result.get(0).url());
    assertTrue(result.get(0).online());
    assertTrue(result.get(0).attributes().isEmpty());
    assertNull(result.get(1).format());
    assertNull(result.get(1).type());
    verify(authorizer).requireSearch(request);
    verifyNoInteractions(staging);
  }

  @Test
  void aBlankStagingSessionStillListsTheCatalog() {
    when(repositories.list()).thenReturn(List.of());

    assertTrue(controller.list("  ", request).isEmpty());

    verify(authorizer).requireSearch(request);
    verifyNoInteractions(staging);
  }

  @Test
  void listsOnlyTheRepositoriesOfTheStagingSession() {
    when(staging.repositories("7", request)).thenReturn(List.of(
        new NexusStagingManagementService.RepositoryView(
            "raw-hosted", "raw", "hosted", "https://repo.test/repository/raw-hosted", true,
            Map.of("stagingSession", "release-1"))));

    List<NexusRepositoryController.RepositoryXo> result = controller.list("7", request);

    assertEquals(1, result.size());
    assertEquals("raw-hosted", result.getFirst().name());
    assertEquals("raw", result.getFirst().format());
    assertEquals("hosted", result.getFirst().type());
    assertEquals("https://repo.test/repository/raw-hosted", result.getFirst().url());
    assertTrue(result.getFirst().online());
    assertEquals("release-1", result.getFirst().attributes().get("stagingSession"));
    verifyNoInteractions(authorizer);
    verifyNoInteractions(repositories);
  }

  @Test
  void getsOneRepositoryFromTheCatalog() {
    when(repositories.get("raw-hosted")).thenReturn(
        repositoryView("raw-hosted", RepositoryFormat.RAW, RepositoryType.PROXY, true));

    NexusRepositoryController.RepositoryXo result = controller.get("raw-hosted", null, request);

    assertEquals("raw-hosted", result.name());
    assertEquals("raw", result.format());
    assertEquals("proxy", result.type());
    verify(authorizer).requireSearch(request);
    verifyNoInteractions(staging);
  }

  @Test
  void aBlankStagingSessionOnGetUsesTheCatalog() {
    when(repositories.get("raw-hosted")).thenReturn(
        repositoryView("raw-hosted", RepositoryFormat.RAW, RepositoryType.GROUP, true));

    assertEquals("group", controller.get("raw-hosted", " ", request).type());

    verify(authorizer).requireSearch(request);
    verifyNoInteractions(staging);
  }

  @Test
  void anUnknownRepositoryInTheCatalogIsNotFound() {
    when(repositories.get("missing")).thenThrow(new RepositoryNotFoundException("missing"));

    assertThrows(RepositoryNotFoundException.class,
        () -> controller.get("missing", null, request));

    verify(authorizer).requireSearch(request);
  }

  @Test
  void getsOneRepositoryFromTheStagingSession() {
    when(staging.repositories("7", request)).thenReturn(List.of(
        new NexusStagingManagementService.RepositoryView(
            "npm-proxy", "npm", "proxy", "https://repo.test/repository/npm-proxy", false,
            Map.of("stagingSessionId", "7")),
        new NexusStagingManagementService.RepositoryView(
            "raw-hosted", "raw", "hosted", "https://repo.test/repository/raw-hosted", true,
            Map.of("stagingSessionId", "7"))));

    NexusRepositoryController.RepositoryXo result = controller.get("raw-hosted", "7", request);

    assertEquals("raw-hosted", result.name());
    assertTrue(result.online());
    assertEquals("7", result.attributes().get("stagingSessionId"));
    verifyNoInteractions(authorizer);
  }

  @Test
  void aRepositoryOutsideTheStagingSessionIsNotFound() {
    when(staging.repositories("7", request)).thenReturn(List.of(
        new NexusStagingManagementService.RepositoryView(
            "npm-proxy", "npm", "proxy", "https://repo.test/repository/npm-proxy", true,
            Map.of())));

    assertThrows(AssetNotFoundException.class, () -> controller.get("raw-hosted", "7", request));

    verifyNoInteractions(authorizer);
  }

  private static RepositoryView repositoryView(
      String name, RepositoryFormat format, RepositoryType type, boolean online) {
    return new RepositoryView(
        1L, name, format == null ? "legacy" : format.id(), format, type, online,
        "default", true, "https://repo.test/repository/" + name,
        null, null, null, null, null, null);
  }
}
