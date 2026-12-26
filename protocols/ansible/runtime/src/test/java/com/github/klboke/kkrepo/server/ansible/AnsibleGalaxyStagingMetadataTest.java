package com.github.klboke.kkrepo.server.ansible;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.persistence.jdbc.api.AnsibleGalaxyRegistryDao;
import com.github.klboke.kkrepo.server.runtime.RepositoryResponse;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntimeRegistry;
import com.github.klboke.kkrepo.server.runtime.proxy.HttpRemoteFetcher;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class AnsibleGalaxyStagingMetadataTest {
  private static final String BASE = "https://repo.example/repository/ansible-hosted/";
  private static final String SHA_A = "a".repeat(64);

  private ObjectMapper mapper;
  private AnsibleGalaxyRegistryDao registry;
  private AnsibleGalaxyService service;
  private RepositoryRuntime hosted;

  @BeforeEach
  void setUp() {
    mapper = new ObjectMapper();
    registry = mock(AnsibleGalaxyRegistryDao.class);
    service = new AnsibleGalaxyService(
        mapper, registry, mock(AnsibleGalaxyAssetSupport.class),
        mock(AnsibleCollectionArchiveInspector.class), mock(HttpRemoteFetcher.class),
        mock(RepositoryRuntimeRegistry.class), new AnsibleImportTaskLeaseManager(registry));
    hosted = new RepositoryRuntime(
        1L, "ansible-hosted", RepositoryFormat.ANSIBLEGALAXY, RepositoryType.HOSTED,
        "ansiblegalaxy-hosted", true, 1L, "ALLOW_ONCE", null, null, true,
        null, 60, 60, List.of());
  }

  @Test
  void stagedVersionListMergesLiveAndStagedVersions() throws Exception {
    when(registry.listVersionNames(1L, "acme", "tools")).thenReturn(List.of("1.0.0"));

    Map<String, Object> page = json(service.stagedVersionList(
        hosted, "acme", "tools", BASE, List.of("2.0.0"), 10, 0, false));

    assertEquals(2, map(page.get("meta")).get("count"));
    List<?> data = (List<?>) page.get("data");
    assertEquals("2.0.0", map(data.getFirst()).get("version"));
    assertEquals("", map(page.get("links")).get("next"));
  }

  @Test
  void stagedVersionListServesCollectionsThatExistOnlyInStaging() {
    when(registry.listVersionNames(1L, "acme", "tools"))
        .thenThrow(new AnsibleGalaxyExceptions.NotFound("Collection not found"));

    RepositoryResponse response = service.stagedVersionList(
        hosted, "acme", "tools", BASE, List.of("1.0.0"), 10, 0, true);

    assertEquals(200, response.status());
    assertNull(response.body());
  }

  @Test
  void stagedVersionListRejectsEmptyCollections() {
    when(registry.listVersionNames(1L, "acme", "tools"))
        .thenThrow(new AnsibleGalaxyExceptions.NotFound("Collection not found"));

    assertThrows(AnsibleGalaxyExceptions.NotFound.class, () -> service.stagedVersionList(
        hosted, "acme", "tools", BASE, List.of(), 10, 0, false));
  }

  @Test
  void stagedVersionListPaginatesAndClampsTheOffset() throws Exception {
    when(registry.listVersionNames(1L, "acme", "tools"))
        .thenReturn(List.of("1.0.0", "2.0.0"));

    Map<String, Object> page = json(service.stagedVersionList(
        hosted, "acme", "tools", BASE, List.of("3.0.0"), 1, 1, false));
    List<?> data = (List<?>) page.get("data");

    assertEquals(1, data.size());
    assertEquals("2.0.0", map(data.getFirst()).get("version"));
    assertEquals(
        "/repository/ansible-hosted/api/v3/collections/acme/tools/versions/?limit=1&offset=2",
        map(page.get("links")).get("next"));

    Map<String, Object> beyond = json(service.stagedVersionList(
        hosted, "acme", "tools", BASE, List.of(), 1, 5, false));
    assertEquals(List.of(), beyond.get("data"));
  }

  @Test
  void stagedVersionDetailUsesCapturedMetadata() throws Exception {
    Instant published = Instant.parse("2026-07-21T08:00:00Z");

    RepositoryResponse response = service.stagedVersionDetail(
        hosted, "acme", "tools", "1.2.3", BASE, "acme-tools-1.2.3.tar.gz", SHA_A, 42L,
        Map.of("description", "Staged"), Map.of("acme.base", ">=1.0.0"), ">=2.15",
        published, false);
    Map<String, Object> detail = json(response);

    assertEquals(published, response.lastModified());
    assertEquals("1.2.3", detail.get("version"));
    assertEquals(">=2.15", detail.get("requires_ansible"));
    assertEquals(">=1.0.0",
        map(map(detail.get("metadata")).get("dependencies")).get("acme.base"));
    assertEquals(42L, ((Number) map(detail.get("artifact")).get("size")).longValue());
    assertEquals(List.of(), detail.get("signatures"));
  }

  @Test
  void stagedVersionDetailDefaultsMissingMetadata() throws Exception {
    RepositoryResponse response = service.stagedVersionDetail(
        hosted, "acme", "tools", "1.2.3", BASE, "acme-tools-1.2.3.tar.gz", SHA_A, 42L,
        null, null, null, null, false);
    Map<String, Object> detail = json(response);

    assertNotNull(response.lastModified());
    assertEquals(Map.of(), map(detail.get("metadata")).get("dependencies"));
    assertFalse(detail.containsKey("requires_ansible"));
  }

  private Map<String, Object> json(RepositoryResponse response) throws Exception {
    try (var body = response.body()) {
      return mapper.readValue(body, new TypeReference<>() { });
    }
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Object> map(Object value) {
    return (Map<String, Object>) value;
  }
}
