package com.github.klboke.kkrepo.server.management;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.server.ResponseStatusException;

class NexusStagingRepositoryViewAdapterTest {
  private final NexusStagingManagementService staging = mock(NexusStagingManagementService.class);
  private final NexusStagingRepositoryViewAdapter adapter =
      new NexusStagingRepositoryViewAdapter(staging);
  private final MockHttpServletRequest request = new MockHttpServletRequest();

  @Test
  void listsOnlyTheRepositoriesOfTheStagingSessionAsNexusRows() {
    when(staging.repositories("7", request)).thenReturn(List.of(
        new NexusStagingManagementService.RepositoryView(
            "raw-hosted", "raw", "hosted", "https://repo.test/repository/raw-hosted", true,
            Map.of("stagingSession", "release-1"))));

    List<Map<String, Object>> rows = adapter.repositories("7", request);

    assertEquals(1, rows.size());
    assertEquals("raw-hosted", rows.getFirst().get("name"));
    assertEquals("raw", rows.getFirst().get("format"));
    assertEquals("hosted", rows.getFirst().get("type"));
    assertEquals("https://repo.test/repository/raw-hosted", rows.getFirst().get("url"));
    assertEquals(true, rows.getFirst().get("online"));
    assertEquals("release-1", ((Map<?, ?>) rows.getFirst().get("attributes"))
        .get("stagingSession"));
  }

  @Test
  void getsOneRepositoryFromTheStagingSessionOrNotFound() {
    when(staging.repositories("7", request)).thenReturn(List.of(
        new NexusStagingManagementService.RepositoryView(
            "raw-hosted", "raw", "hosted", "https://repo.test/repository/raw-hosted", true,
            Map.of("stagingSessionId", "7"))));

    Map<String, Object> row = adapter.repository("7", "raw-hosted", request);
    assertEquals("raw-hosted", row.get("name"));
    assertEquals("7", ((Map<?, ?>) row.get("attributes")).get("stagingSessionId"));

    ResponseStatusException error = assertThrows(ResponseStatusException.class,
        () -> adapter.repository("7", "outside", request));
    assertTrue(error.getStatusCode().isSameCodeAs(HttpStatus.NOT_FOUND));
  }
}
