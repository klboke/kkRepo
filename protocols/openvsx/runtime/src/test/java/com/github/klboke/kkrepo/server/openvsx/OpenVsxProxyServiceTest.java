package com.github.klboke.kkrepo.server.openvsx;

import static com.github.klboke.kkrepo.server.openvsx.OpenVsxTestFixtures.component;
import static com.github.klboke.kkrepo.server.openvsx.OpenVsxTestFixtures.hosted;
import static com.github.klboke.kkrepo.server.openvsx.OpenVsxTestFixtures.path;
import static com.github.klboke.kkrepo.server.openvsx.OpenVsxTestFixtures.proxy;
import static com.github.klboke.kkrepo.server.openvsx.OpenVsxTestFixtures.query;
import static com.github.klboke.kkrepo.server.openvsx.OpenVsxTestFixtures.runtime;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.klboke.kkrepo.cache.SharedCache;
import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.persistence.jdbc.api.ComponentDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.ComponentRecord;
import com.github.klboke.kkrepo.protocol.openvsx.OpenVsxPath;
import com.github.klboke.kkrepo.server.runtime.RepositoryExceptions;
import com.github.klboke.kkrepo.server.runtime.RepositoryResponse;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import com.github.klboke.kkrepo.server.raw.RawProxyService;
import com.github.klboke.kkrepo.server.support.InMemorySharedCache;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class OpenVsxProxyServiceTest {
  private static final String BASE = "https://repo.test";
  private static final String REPOSITORY = "demo";
  private static final String REMOTE = "https://open-vsx.org/";
  private static final String EXTENSION_JSON =
      "{\"namespace\":\"acme\",\"name\":\"demo\",\"version\":\"1.2.3\","
          + "\"timestamp\":\"2026-01-01T00:00:00Z\","
          + "\"files\":{\"download\":\"https://open-vsx.org/api/acme/demo/1.2.3/file/custom.vsix\"},"
          + "\"allVersions\":{\"1.0.0\":{},\"bad/version\":{}}}";

  private final RawProxyService rawProxy = mock(RawProxyService.class);
  private final ComponentDao components = mock(ComponentDao.class);
  private final ObjectMapper objectMapper = new ObjectMapper();
  private final SharedCache sharedCache = new InMemorySharedCache();
  private final OpenVsxMetadata metadata = new OpenVsxMetadata(objectMapper);
  private final OpenVsxProxyService service = new OpenVsxProxyService(
      rawProxy, components, metadata, objectMapper, sharedCache, 1024 * 1024);
  private final RepositoryRuntime proxy = proxy(1L, "upstream", REMOTE);

  @Test
  void rootAndRegistryVersionAreServedForGetAndHead() throws Exception {
    RepositoryResponse root =
        service.get(proxy, path(OpenVsxPath.Kind.ROOT), query(), BASE, REPOSITORY, false);
    assertEquals("text/plain", root.contentType());
    assertTrue(new String(root.body().readAllBytes(), StandardCharsets.UTF_8)
        .contains("Open VSX proxy repository"));

    RepositoryResponse head =
        service.get(proxy, path(OpenVsxPath.Kind.ROOT), query(), BASE, REPOSITORY, true);
    assertFalse(head.hasBody());

    RepositoryResponse registry = service.get(
        proxy, path(OpenVsxPath.Kind.REGISTRY_VERSION), query(), BASE, REPOSITORY, false);
    assertEquals(1024 * 1024,
        ((Number) objectMapper.readValue(registry.body(), Map.class)
            .get("maxExtensionSize")).intValue());
  }

  @Test
  void extensionMetadataIsProjectedIncludingSyntheticVersions() throws Exception {
    metadataResponse(".openvsx/meta/acme/demo", REMOTE + "api/acme/demo", EXTENSION_JSON);
    when(components.findByCoordinateHash(eq(1L), any())).thenReturn(Optional.empty());
    when(components.listByName(1L, "demo"))
        .thenReturn(List.of(component("acme", "demo", "1.2.3")));

    RepositoryResponse response = service.get(
        proxy, path(OpenVsxPath.Kind.EXTENSION, "acme", "demo"), query(), BASE, REPOSITORY,
        false);

    assertEquals(200, response.status());
    assertEquals("1.2.3", objectMapper.readValue(response.body(), Map.class).get("version"));
    ArgumentCaptor<ComponentRecord> projected =
        ArgumentCaptor.forClass(ComponentRecord.class);
    verify(components, times(2)).upsertReturningId(projected.capture());
    Map<String, Object> latest = projected.getAllValues().get(0).attributes();
    assertEquals("custom.vsix", latest.get("openvsxFileName"));
    assertEquals("https://open-vsx.org/api/acme/demo/1.2.3/file/custom.vsix",
        latest.get("openvsxRemoteFile"));
    assertEquals("1.0.0", projected.getAllValues().get(1).attributes().get("openvsxVersion"));
  }

  @Test
  void unchangedProjectionIsNotWrittenAgain() throws Exception {
    String simple = "{\"namespace\":\"acme\",\"name\":\"demo\",\"version\":\"1.2.3\","
        + "\"timestamp\":\"2026-01-01T00:00:00Z\"}";
    metadataResponse(".openvsx/meta/acme/demo", REMOTE + "api/acme/demo", simple);
    when(components.findByCoordinateHash(eq(1L), any())).thenReturn(Optional.empty());
    when(components.listByName(1L, "demo")).thenReturn(List.of());
    service.get(proxy, path(OpenVsxPath.Kind.EXTENSION_VERSIONS, "acme", "demo"), query(), BASE,
        REPOSITORY, false);
    ArgumentCaptor<ComponentRecord> first = ArgumentCaptor.forClass(ComponentRecord.class);
    verify(components).upsertReturningId(first.capture());

    when(components.findByCoordinateHash(eq(1L), any()))
        .thenReturn(Optional.of(first.getValue()));
    service.get(proxy, path(OpenVsxPath.Kind.EXTENSION_VERSIONS, "acme", "demo"), query(), BASE,
        REPOSITORY, false);
    verify(components, times(1)).upsertReturningId(any());
  }

  @Test
  void invalidVersionsAndPlatformsAreNormalizedBeforeProjection() throws Exception {
    metadataResponse(".openvsx/meta/acme/demo", REMOTE + "api/acme/demo",
        "{\"namespace\":\"acme\",\"name\":\"demo\",\"version\":\"bad/version\"}");
    service.get(proxy, path(OpenVsxPath.Kind.EXTENSION_VERSIONS, "acme", "demo"), query(), BASE,
        REPOSITORY, false);
    verify(components, never()).upsertReturningId(any());

    metadataResponse(".openvsx/meta/acme/demo", REMOTE + "api/acme/demo",
        "{\"namespace\":\"acme\",\"name\":\"demo\",\"version\":\"2.0.0\","
            + "\"targetPlatform\":\"not a platform\",\"preRelease\":true}");
    when(components.findByCoordinateHash(eq(1L), any())).thenReturn(Optional.empty());
    service.get(proxy, path(OpenVsxPath.Kind.EXTENSION_VERSIONS, "acme", "demo"), query(), BASE,
        REPOSITORY, false);
    ArgumentCaptor<ComponentRecord> projected =
        ArgumentCaptor.forClass(ComponentRecord.class);
    verify(components).upsertReturningId(projected.capture());
    assertEquals(null, projected.getValue().attributes().get("openvsxTargetPlatform"));
    assertEquals(true, projected.getValue().attributes().get("openvsxPrerelease"));
  }

  @Test
  void namespaceRefreshAllProjectsEachExtensionOnceAndCachesTheSweep() throws Exception {
    when(components.listByRepositoryId(1L))
        .thenReturn(List.of(component("acme", "demo", "1.2.3")));
    when(components.listByName(1L, "demo"))
        .thenReturn(List.of(component("acme", "demo", "1.2.3")));
    when(components.findByCoordinateHash(eq(1L), any())).thenReturn(Optional.empty());
    metadataResponse(".openvsx/meta/acme/demo", REMOTE + "api/acme/demo", EXTENSION_JSON);

    service.get(proxy, path(OpenVsxPath.Kind.NAMESPACE, "acme", null), query(), BASE,
        REPOSITORY, false);
    service.get(proxy, path(OpenVsxPath.Kind.NAMESPACE, "acme", null), query(), BASE,
        REPOSITORY, false);

    verify(rawProxy, times(1)).getMetadataFromUrlHidden(
        eq(proxy), eq(".openvsx/meta/acme/demo"), eq(REMOTE + "api/acme/demo"), eq(false));
  }

  @Test
  void refreshAllSkipsUnusableComponentsAndSurvivesBrokenUpstreams() {
    ComponentRecord raw = new ComponentRecord(9L, 1L, RepositoryFormat.RAW, "acme", "raw",
        "1.0.0", "raw", new byte[] {9}, Map.of(), java.time.Instant.EPOCH);
    ComponentRecord noNamespace = new ComponentRecord(10L, 1L, RepositoryFormat.OPENVSX, null,
        "demo", "1.0.0", "openvsx-extension", new byte[] {10}, Map.of(), java.time.Instant.EPOCH);
    ComponentRecord blankName = new ComponentRecord(11L, 1L, RepositoryFormat.OPENVSX, "acme",
        " ", "1.0.0", "openvsx-extension", new byte[] {11}, Map.of(), java.time.Instant.EPOCH);
    when(components.listByRepositoryId(1L)).thenReturn(List.of(
        component("acme", "demo", "1.2.3"), component("acme", "demo", "1.2.3"), raw,
        noNamespace, blankName, component("acme", "broken", "1.0.0")));
    metadataResponse(".openvsx/meta/acme/demo", REMOTE + "api/acme/demo", EXTENSION_JSON);
    when(rawProxy.getMetadataFromUrlHidden(
        eq(proxy), eq(".openvsx/meta/acme/broken"), eq(REMOTE + "api/acme/broken"), eq(false)))
        .thenThrow(new RepositoryExceptions.NotFoundException("gone"));

    assertFalse(service.allViews(proxy).isEmpty());
    verify(rawProxy, times(1)).getMetadataFromUrlHidden(
        eq(proxy), eq(".openvsx/meta/acme/demo"), eq(REMOTE + "api/acme/demo"), eq(false));
  }

  @Test
  void cacheOutagesDoNotBreakRefreshAll() {
    SharedCache failing = mock(SharedCache.class);
    when(failing.getString(any(), any())).thenThrow(new IllegalStateException("cache down"));
    org.mockito.Mockito.doThrow(new IllegalStateException("cache down"))
        .when(failing).putString(any(), any(), any(), any());
    OpenVsxProxyService resilient = new OpenVsxProxyService(
        rawProxy, components, metadata, objectMapper, failing, 1024);
    when(components.listByRepositoryId(1L)).thenReturn(List.of());

    assertTrue(resilient.allViews(proxy).isEmpty());
  }

  @Test
  void searchQueryAndVscodeQueryFilterTheCachedViews() throws Exception {
    sharedCache.putString("openvsx-refresh-all", "1", "1", Duration.ofSeconds(30));
    when(components.listByRepositoryId(1L)).thenReturn(List.of(
        component("acme", "demo", "1.0.0", null, Map.of("displayName", "Demo")),
        component("acme", "other", "2.0.0", null, Map.of("description", "Nothing here"))));

    RepositoryResponse search = service.get(proxy, path(OpenVsxPath.Kind.SEARCH),
        query("demo", null, null), BASE, REPOSITORY, false);
    assertEquals(1, ((List<?>) objectMapper.readValue(search.body(), Map.class)
        .get("extensions")).size());

    RepositoryResponse queryResponse = service.get(proxy, path(OpenVsxPath.Kind.QUERY),
        query(), BASE, REPOSITORY, false);
    assertEquals(2, ((List<?>) objectMapper.readValue(queryResponse.body(), Map.class)
        .get("extensions")).size());

    RepositoryResponse vscodeQuery = service.get(proxy, path(OpenVsxPath.Kind.VSCODE_QUERY),
        query(), BASE, REPOSITORY, false);
    assertTrue(objectMapper.readValue(vscodeQuery.body(), Map.class).containsKey("results"));
  }

  @Test
  void itemLookupResolvesTheLatestView() throws Exception {
    metadataResponse(".openvsx/meta/acme/demo", REMOTE + "api/acme/demo", EXTENSION_JSON);
    when(components.findByCoordinateHash(eq(1L), any())).thenReturn(Optional.empty());
    when(components.listByName(1L, "demo"))
        .thenReturn(List.of(component("acme", "demo", "1.2.3")));

    RepositoryResponse response =
        service.getItem(proxy, "acme", "demo", query(), BASE, REPOSITORY, false);
    assertEquals("acme.demo", objectMapper.readValue(response.body(), Map.class).get("itemName"));

    when(components.listByName(1L, "demo")).thenReturn(List.of());
    assertThrows(RepositoryExceptions.NotFoundException.class,
        () -> service.getItem(proxy, "acme", "demo", query(), BASE, REPOSITORY, false));
  }

  @Test
  void fileDownloadUsesTheProjectedRemoteFile() {
    RepositoryRuntime runtime = proxy;
    OpenVsxExtensionView view = OpenVsxExtensionView.fromComponent(
        componentWithRemote("https://cdn.example.test/demo.vsix"));
    stubRefreshFor(runtime, view);
    when(components.findByCoordinateHash(eq(1L), any()))
        .thenReturn(Optional.of(componentWithRemote("https://cdn.example.test/demo.vsix")));
    when(rawProxy.getPinnedAssetFromUrlWithComponent(
        eq(runtime), eq(view.storagePath()), eq("https://cdn.example.test/demo.vsix"), any(),
        eq(false))).thenReturn(RepositoryResponse.noBody(200));

    service.get(runtime,
        path(OpenVsxPath.Kind.FILE, "acme", "demo", "1.2.3", null, null, null), query(), BASE,
        REPOSITORY, false);

    verify(rawProxy).getPinnedAssetFromUrlWithComponent(
        eq(runtime), eq(view.storagePath()), eq("https://cdn.example.test/demo.vsix"), any(),
        eq(false));
  }

  @Test
  void fileDownloadFallsBackToTheRegistryUrlWhenNoRemoteFileIsProjected()
      throws Exception {
    OpenVsxExtensionView view = OpenVsxExtensionView.fromComponent(
        component("acme", "demo", "1.0.0"));
    stubRefreshFor(proxy, view);
    when(components.findByCoordinateHash(eq(1L), any()))
        .thenReturn(Optional.of(component("acme", "demo", "1.0.0")));
    metadataResponse(".openvsx/meta/acme/demo/1.0.0", REMOTE + "api/acme/demo/1.0.0",
        "{\"namespace\":\"acme\",\"name\":\"demo\",\"version\":\"1.0.0\"}");

    service.get(proxy,
        path(OpenVsxPath.Kind.FILE, "acme", "demo", "1.0.0", null, null, null), query(), BASE,
        REPOSITORY, false);

    verify(rawProxy).getPinnedAssetFromUrlWithComponent(eq(proxy), any(),
        eq(REMOTE + "api/acme/demo/1.0.0/file/demo-1.0.0.vsix"), any(), eq(false));
  }

  @Test
  void fileMembersGoThroughTheUnindexedCacheWithEncodedSegments() {
    OpenVsxExtensionView view = OpenVsxExtensionView.fromComponent(
        componentWithRemote("https://cdn.example.test/demo.vsix"));
    stubRefreshFor(proxy, view);
    when(components.findByCoordinateHash(eq(1L), any()))
        .thenReturn(Optional.of(componentWithRemote("https://cdn.example.test/demo.vsix")));

    service.get(proxy,
        path(OpenVsxPath.Kind.FILE, "acme", "demo", "1.2.3", null, "extension/my file.txt",
            null), query(), BASE, REPOSITORY, false);

    verify(rawProxy).getPinnedAssetFromUrlUnindexed(eq(proxy),
        eq(".openvsx/files/acme/demo/1.2.3/extension/my file.txt"),
        eq(REMOTE + "api/acme/demo/1.2.3/file/extension/my%20file.txt"), eq(false));
  }

  @Test
  void vscodeAssetMapsTheAssetTypeToTheVsixMember() {
    OpenVsxExtensionView view = OpenVsxExtensionView.fromComponent(
        componentWithRemote("https://cdn.example.test/demo.vsix"));
    stubRefreshFor(proxy, view);
    when(components.findByCoordinateHash(eq(1L), any()))
        .thenReturn(Optional.of(componentWithRemote("https://cdn.example.test/demo.vsix")));

    service.get(proxy,
        path(OpenVsxPath.Kind.VSCODE_ASSET, "acme", "demo", "1.2.3", null, null,
            "Microsoft.VisualStudio.Services.Icons.Default"), query(), BASE, REPOSITORY, false);

    verify(rawProxy).getPinnedAssetFromUrlUnindexed(eq(proxy),
        eq(".openvsx/files/acme/demo/1.2.3/extension/icon.png"), any(), eq(false));
  }

  @Test
  void trailingSlashMembersAreRejected() {
    OpenVsxExtensionView view = OpenVsxExtensionView.fromComponent(
        componentWithRemote("https://cdn.example.test/demo.vsix"));
    stubRefreshFor(proxy, view);

    assertThrows(RepositoryExceptions.NotFoundException.class, () -> service.get(proxy,
        path(OpenVsxPath.Kind.FILE, "acme", "demo", "1.2.3", null, "extension/", null), query(),
        BASE, REPOSITORY, false));
  }

  @Test
  void missingRemoteUrlInvalidMetadataAndMissingBodiesFail() {
    RepositoryRuntime noRemote = proxy(2L, "upstream", null);
    assertThrows(RepositoryExceptions.BadUpstreamException.class, () -> service.get(noRemote,
        path(OpenVsxPath.Kind.EXTENSION, "acme", "demo"), query(), BASE, REPOSITORY, false));

    when(rawProxy.getMetadataFromUrlHidden(
        eq(proxy), any(), any(), eq(false)))
        .thenReturn(RepositoryResponse.ok(
            new ByteArrayInputStream("not-json".getBytes(StandardCharsets.UTF_8)), 8,
            "application/json", null, null));
    assertThrows(RepositoryExceptions.BadUpstreamException.class, () -> service.get(proxy,
        path(OpenVsxPath.Kind.EXTENSION, "acme", "demo"), query(), BASE, REPOSITORY, false));

    when(rawProxy.getMetadataFromUrlHidden(
        eq(proxy), any(), any(), eq(false))).thenReturn(RepositoryResponse.noBody(200));
    assertThrows(RepositoryExceptions.NotFoundException.class, () -> service.get(proxy,
        path(OpenVsxPath.Kind.EXTENSION, "acme", "demo"), query(), BASE, REPOSITORY, false));
  }

  @Test
  void nonProxyAndOfflineRepositoriesAreRejected() {
    RepositoryRuntime hostedRuntime = hosted(2L, "hosted");
    assertThrows(RepositoryExceptions.MethodNotAllowed.class, () -> service.get(
        hostedRuntime, path(OpenVsxPath.Kind.ROOT), query(), BASE, REPOSITORY, false));

    RepositoryRuntime offline =
        runtime(3L, "offline", RepositoryType.PROXY, false, null, REMOTE, List.of());
    assertThrows(RepositoryExceptions.BadUpstreamException.class, () -> service.get(
        offline, path(OpenVsxPath.Kind.ROOT), query(), BASE, REPOSITORY, false));
  }

  @Test
  void vsixPackageAssetIsServedThroughTheArchiveProxy() {
    OpenVsxExtensionView view = OpenVsxExtensionView.fromComponent(
        componentWithRemote("https://cdn.example.test/demo.vsix"));
    stubRefreshFor(proxy, view);
    when(components.findByCoordinateHash(eq(1L), any()))
        .thenReturn(Optional.of(componentWithRemote("https://cdn.example.test/demo.vsix")));
    when(rawProxy.getPinnedAssetFromUrlWithComponent(
        eq(proxy), eq(view.storagePath()), eq("https://cdn.example.test/demo.vsix"), any(),
        eq(false))).thenReturn(RepositoryResponse.noBody(200));

    service.get(proxy,
        path(OpenVsxPath.Kind.VSCODE_ASSET, "acme", "demo", "1.2.3", null, null,
            "Microsoft.VisualStudio.Services.VSIXPackage"), query(), BASE, REPOSITORY, false);

    verify(rawProxy).getPinnedAssetFromUrlWithComponent(
        eq(proxy), eq(view.storagePath()), eq("https://cdn.example.test/demo.vsix"), any(),
        eq(false));
  }

  @Test
  void warmMetadataReadDoesNotRewriteAJdbcNormalizedProjection() throws Exception {
    String simple = "{\"namespace\":\"acme\",\"name\":\"demo\",\"version\":\"1.2.3\","
        + "\"timestamp\":\"2026-01-01T00:00:00Z\"}";
    metadataResponse(".openvsx/meta/acme/demo", REMOTE + "api/acme/demo", simple);
    java.util.Map<String, ComponentRecord> stored = new java.util.LinkedHashMap<>();
    when(components.findByCoordinateHash(eq(1L), any())).thenAnswer(invocation -> {
      Object key = invocation.getArgument(1);
      for (ComponentRecord record : stored.values()) {
        if (java.util.Arrays.equals(record.coordinateHash(), (byte[]) key)) {
          return Optional.of(jdbcCopy(record));
        }
      }
      return Optional.empty();
    });
    when(components.upsertReturningId(any())).thenAnswer(invocation -> {
      ComponentRecord record = invocation.getArgument(0);
      stored.put(record.version(), record);
      return 1L;
    });
    when(components.listByName(1L, "demo")).thenReturn(List.of());

    service.get(proxy,
        path(OpenVsxPath.Kind.EXTENSION_VERSIONS, "acme", "demo"), query(), BASE, REPOSITORY,
        false);
    service.get(proxy,
        path(OpenVsxPath.Kind.EXTENSION_VERSIONS, "acme", "demo"), query(), BASE, REPOSITORY,
        false);

    verify(components, times(1)).upsertReturningId(any());
  }

  @Test
  void explicitHistoricalVersionFetchesAuthoritativeMetadataAndRefreshKeepsIt() throws Exception {
    String latest = "{\"namespace\":\"acme\",\"name\":\"demo\",\"version\":\"1.2.3\","
        + "\"description\":\"latest description\","
        + "\"engines\":{\"vscode\":\"^1.80.0\"},\"timestamp\":\"2026-01-01T00:00:00Z\","
        + "\"files\":{\"download\":\"https://open-vsx.org/api/acme/demo/1.2.3/file/custom.vsix\"},"
        + "\"allVersions\":{\"1.0.0\":{}}}";
    String older = "{\"namespace\":\"acme\",\"name\":\"demo\",\"version\":\"1.0.0\","
        + "\"description\":\"older description\","
        + "\"engines\":{\"vscode\":\"^1.60.0\"},\"timestamp\":\"2025-01-01T00:00:00Z\"}";
    metadataResponse(".openvsx/meta/acme/demo", REMOTE + "api/acme/demo", latest);
    metadataResponse(".openvsx/meta/acme/demo/1.0.0", REMOTE + "api/acme/demo/1.0.0", older);
    java.util.Map<String, ComponentRecord> stored = new java.util.LinkedHashMap<>();
    when(components.findByCoordinateHash(eq(1L), any())).thenAnswer(invocation -> {
      Object key = invocation.getArgument(1);
      for (ComponentRecord record : stored.values()) {
        if (java.util.Arrays.equals(record.coordinateHash(), (byte[]) key)) {
          return Optional.of(jdbcCopy(record));
        }
      }
      return Optional.empty();
    });
    when(components.upsertReturningId(any())).thenAnswer(invocation -> {
      ComponentRecord record = invocation.getArgument(0);
      stored.put(record.version(), record);
      return 1L;
    });
    when(components.listByName(1L, "demo")).thenAnswer(invocation ->
        stored.values().stream().map(OpenVsxProxyServiceTest::withId).toList());

    RepositoryResponse version = service.get(proxy,
        path(OpenVsxPath.Kind.EXTENSION_VERSION, "acme", "demo", "1.0.0", null, null, null),
        query(), BASE, REPOSITORY, false);
    Map<?, ?> json = objectMapper.readValue(version.body(), Map.class);
    assertEquals("older description", json.get("description"));
    assertEquals(Map.of("vscode", "^1.60.0"), json.get("engines"));

    service.get(proxy,
        path(OpenVsxPath.Kind.EXTENSION_VERSIONS, "acme", "demo"), query(), BASE, REPOSITORY,
        false);
    Map<?, ?> engines = (Map<?, ?>) stored.get("1.0.0").attributes()
        .get("openvsxPackageJson");
    assertEquals("older description",
        stored.get("1.0.0").attributes().get("openvsxDescription"));
    assertEquals(Map.of("vscode", "^1.60.0"), engines.get("engines"));
  }

  @Test
  void searchAppliesTheCategoryFilterAgainstCachedProxyViews() throws Exception {
    sharedCache.putString("openvsx-refresh-all", "1", "1", Duration.ofSeconds(30));
    when(components.listByRepositoryId(1L)).thenReturn(List.of(
        component("acme", "demo", "1.0.0", null, Map.of("categories", List.of("Other"))),
        component("acme", "other", "2.0.0", null, Map.of("categories", List.of("Other")))));

    RepositoryResponse response = service.get(proxy, path(OpenVsxPath.Kind.SEARCH),
        query(null, "Programming Languages", null), BASE, REPOSITORY, false);

    assertEquals(0, ((List<?>) objectMapper.readValue(response.body(), Map.class)
        .get("extensions")).size());
  }

  private static ComponentRecord jdbcCopy(ComponentRecord record) {
    Map<String, Object> attributes = new LinkedHashMap<>(record.attributes());
    if (attributes.get("openvsxSize") instanceof Number size) {
      attributes.put("openvsxSize", size.intValue());
    }
    return new ComponentRecord(1L, record.repositoryId(), record.format(), record.namespace(),
        record.name(), record.version(), record.kind(), record.coordinateHash(),
        java.util.Collections.unmodifiableMap(attributes), record.lastUpdatedAt());
  }

  private static ComponentRecord withId(ComponentRecord record) {
    return new ComponentRecord(1L, record.repositoryId(), record.format(), record.namespace(),
        record.name(), record.version(), record.kind(), record.coordinateHash(),
        record.attributes(), record.lastUpdatedAt());
  }

  private void stubRefreshFor(RepositoryRuntime runtime, OpenVsxExtensionView view) {
    when(components.listByName(runtime.id(), view.name())).thenReturn(List.of(
        componentFor(view)));
    metadataResponse(".openvsx/meta/" + view.namespace() + "/" + view.name(),
        REMOTE + "api/" + view.namespace() + "/" + view.name(),
        "{\"namespace\":\"" + view.namespace() + "\",\"name\":\"" + view.name()
            + "\",\"version\":\"" + view.version() + "\"}");
  }

  private void metadataResponse(String cachePath, String remoteUrl, String json) {
    byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
    when(rawProxy.getMetadataFromUrlHidden(
        eq(proxy), eq(cachePath), eq(remoteUrl), eq(false)))
        .thenAnswer(invocation -> RepositoryResponse.ok(
            new ByteArrayInputStream(bytes), bytes.length, "application/json", "etag", null));
  }

  private static ComponentRecord componentWithRemote(String remote) {
    ComponentRecord base = component("acme", "demo", "1.2.3");
    Map<String, Object> attributes = new LinkedHashMap<>(base.attributes());
    attributes.put("openvsxRemoteFile", remote);
    return new ComponentRecord(base.id(), base.repositoryId(), base.format(),
        base.namespace(), base.name(), base.version(), base.kind(), base.coordinateHash(),
        attributes, base.lastUpdatedAt());
  }

  private static ComponentRecord componentFor(OpenVsxExtensionView view) {
    return component(view.namespace(), view.name(), view.version(), view.targetPlatform(),
        view.packageJson());
  }
}
