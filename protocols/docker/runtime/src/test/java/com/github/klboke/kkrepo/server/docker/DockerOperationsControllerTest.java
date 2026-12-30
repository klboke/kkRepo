package com.github.klboke.kkrepo.server.docker;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.github.klboke.kkrepo.auth.AccessDecision;
import com.github.klboke.kkrepo.auth.PermissionSubject;
import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.persistence.jdbc.api.RepositoryDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.RepositoryRecord;
import com.github.klboke.kkrepo.server.cache.AssetMetadataCache;
import com.github.klboke.kkrepo.server.cache.NexusCacheType;
import com.github.klboke.kkrepo.server.cache.NexusLikeCacheController;
import com.github.klboke.kkrepo.server.runtime.proxy.ProxyNegativeCache;
import com.github.klboke.kkrepo.server.security.AuthenticatedSubject;
import com.github.klboke.kkrepo.server.security.RepositorySessionAuthentication;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

class DockerOperationsControllerTest {
  @Test
  void forwardsAuthenticatedOperatorAndImportMode() {
    var imports = mock(DockerImageImportService.class);
    var controller = new DockerOperationsController(mock(DockerTlsBundles.class), mock(DockerConnectorRuntime.class),
        new DockerTransferLimiter(0, 0), repositoryDao(List.of()), mock(NexusLikeCacheController.class),
        mock(AssetMetadataCache.class), mock(ProxyNegativeCache.class),
        mock(RepositorySessionAuthentication.class), (subject, permission) -> AccessDecision.allow(), imports);
    var operator = adminSubject();
    var request = requestWithSubject(operator);
    var selection = new DockerImageImportService.Selection(
        "upstream", "local", "team/image", "stable", "", "sha256:" + "a".repeat(64));
    controller.previewImport(selection, request);
    controller.applyImport(selection, request);
    verify(imports).run(selection, operator, request.getRemoteAddr(), false);
    verify(imports).run(selection, operator, request.getRemoteAddr(), true);
  }

  @Test
  void previewAndApplyBothRequireDockerAdministration() {
    var imports = mock(DockerImageImportService.class);
    var controller = new DockerOperationsController(mock(DockerTlsBundles.class), mock(DockerConnectorRuntime.class),
        new DockerTransferLimiter(0, 0), repositoryDao(List.of()), mock(NexusLikeCacheController.class),
        mock(AssetMetadataCache.class), mock(ProxyNegativeCache.class),
        mock(RepositorySessionAuthentication.class), (subject, permission) ->
            permission.endsWith(":read") ? AccessDecision.allow() : AccessDecision.deny("read only"), imports);
    var request = requestWithSubject(adminSubject());
    org.junit.jupiter.api.Assertions.assertThrows(org.springframework.web.server.ResponseStatusException.class,
        () -> controller.previewImport(null, request));
    org.junit.jupiter.api.Assertions.assertThrows(org.springframework.web.server.ResponseStatusException.class,
        () -> controller.applyImport(null, request));
    org.mockito.Mockito.verifyNoInteractions(imports);
  }

  @Test
  @SuppressWarnings("unchecked")
  void connectorsReturnsRuntimeAndTransferSnapshot() {
    DockerConnectorManager connectorManager = mock(DockerConnectorManager.class);
    DockerConnectorRuntime connectorRuntime = mock(DockerConnectorRuntime.class);
    DockerTransferLimiter transferLimiter = new DockerTransferLimiter(2, 3);
    Instant refreshedAt = Instant.parse("2026-06-22T10:00:00Z");
    when(connectorRuntime.snapshot()).thenReturn(new DockerConnectorManager.Snapshot(
        true,
        Map.of(5001, "docker-hosted"),
        List.of(new DockerConnectorManager.ConnectorStatus(
            1L,
            "docker-hosted",
            "HOSTED",
            true,
            5001,
            "http://127.0.0.1:5001",
            true,
            "active")),
        new DockerConnectorManager.ConnectorTuning(2000, 100, 60000, 2, 3),
        refreshedAt,
        7L));
    when(connectorRuntime.lastError()).thenReturn("");
    when(connectorRuntime.nodeId()).thenReturn("node-a");
    DockerOperationsController controller = controller(
        connectorManager,
        connectorRuntime,
        transferLimiter,
        repositoryDao(List.of()),
        mock(NexusLikeCacheController.class),
        mock(AssetMetadataCache.class),
        mock(ProxyNegativeCache.class));

    Map<String, Object> payload = controller.connectors(requestWithSubject(adminSubject()));

    Map<String, Object> connector = (Map<String, Object>) payload.get("connector");
    assertEquals(true, connector.get("enabled"));
    assertEquals(7L, connector.get("sequence"));
    assertEquals(transferLimiter.snapshot(), payload.get("transfer"));
  }

  @Test
  void clearCacheInvalidatesDockerRepositoriesOnly() {
    NexusLikeCacheController cacheController = mock(NexusLikeCacheController.class);
    AssetMetadataCache assetMetadataCache = mock(AssetMetadataCache.class);
    ProxyNegativeCache proxyNegativeCache = mock(ProxyNegativeCache.class);
    DockerOperationsController controller = controller(
        mock(DockerConnectorManager.class),
        mock(DockerConnectorRuntime.class),
        new DockerTransferLimiter(0, 0),
        repositoryDao(List.of(
            repository(1L, "docker-hosted", RepositoryFormat.DOCKER),
            repository(2L, "maven-hosted", RepositoryFormat.MAVEN2))),
        cacheController,
        assetMetadataCache,
        proxyNegativeCache);

    Map<String, Object> payload = controller.clearCache(requestWithSubject(adminSubject()));

    assertEquals(1, payload.get("repositories"));
    assertEquals(true, payload.get("cleared"));
    verify(cacheController).invalidate(1L, NexusCacheType.CONTENT);
    verify(cacheController).invalidate(1L, NexusCacheType.METADATA);
    verify(assetMetadataCache).evictRepository(1L);
    verify(proxyNegativeCache).invalidateRepository(1L);
  }

  @Test
  void tlsMetadataRequiresDockerAdminAndNeverContainsPrivateKeys() {
    var bundles = mock(DockerTlsBundles.class);
    when(bundles.defaultBundle()).thenReturn("registry");
    when(bundles.statuses()).thenReturn(List.of(new DockerTlsBundles.BundleStatus(
        "registry", true, "CN=registry", List.of("registry.example"), "2027-01-01T00:00:00Z", "abc", null)));
    var controller = new DockerOperationsController(bundles, mock(DockerConnectorRuntime.class),
        new DockerTransferLimiter(0, 0), repositoryDao(List.of()), mock(NexusLikeCacheController.class),
        mock(AssetMetadataCache.class), mock(ProxyNegativeCache.class),
        mock(RepositorySessionAuthentication.class), (subject, permission) -> AccessDecision.allow(),
        mock(DockerImageImportService.class));
    var response = controller.tlsBundles(requestWithSubject(adminSubject()));
    assertEquals("registry", response.get("defaultBundle"));
    assertEquals(bundles.statuses(), response.get("bundles"));
    org.junit.jupiter.api.Assertions.assertThrows(org.springframework.web.server.ResponseStatusException.class,
        () -> controller.tlsBundles(new MockHttpServletRequest()));
  }

  private static DockerOperationsController controller(
      DockerConnectorManager connectorManager,
      DockerConnectorRuntime connectorRuntime,
      DockerTransferLimiter transferLimiter,
      RepositoryDao repositoryDao,
      NexusLikeCacheController cacheController,
      AssetMetadataCache assetMetadataCache,
      ProxyNegativeCache proxyNegativeCache) {
    return new DockerOperationsController(
        mock(DockerTlsBundles.class),
        connectorRuntime,
        transferLimiter,
        repositoryDao,
        cacheController,
        assetMetadataCache,
        proxyNegativeCache,
        mock(RepositorySessionAuthentication.class),
        (subject, permission) -> AccessDecision.allow(),
        mock(DockerImageImportService.class));
  }

  private static RepositoryDao repositoryDao(List<RepositoryRecord> repositories) {
    RepositoryDao dao = mock(RepositoryDao.class);
    when(dao.list()).thenReturn(repositories);
    return dao;
  }

  private static RepositoryRecord repository(long id, String name, RepositoryFormat format) {
    return new RepositoryRecord(
        id,
        name,
        format,
        RepositoryType.HOSTED,
        format.name().toLowerCase() + "-hosted",
        true,
        1L,
        null,
        null,
        null,
        null,
        null,
        true,
        Map.<String, Object>of());
  }

  private static MockHttpServletRequest requestWithSubject(AuthenticatedSubject subject) {
    MockHttpServletRequest request = new MockHttpServletRequest();
    request.setAttribute(AuthenticatedSubject.REQUEST_ATTRIBUTE, subject);
    return request;
  }

  private static AuthenticatedSubject adminSubject() {
    return new AuthenticatedSubject(
        "Local",
        "admin",
        "local",
        null,
        new PermissionSubject("Local", "admin", Set.of("nx-admin"), null));
  }
}
