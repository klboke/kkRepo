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
import static org.mockito.ArgumentMatchers.anyLong;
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

  // Unstubbed upstream documents do not exist; stubbing calls pass null arguments.
  private final RawProxyService rawProxy = mock(RawProxyService.class, invocation -> {
    if (invocation.getMethod().getName().equals("getMetadataFromUrlHidden")
        && invocation.getArgument(1) != null) {
      throw new RepositoryExceptions.NotFoundException(invocation.getArgument(1));
    }
    return null;
  });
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
  void invalidVersionsAndUnknownPlatformsAreNotProjected() throws Exception {
    metadataResponse(".openvsx/meta/acme/demo", REMOTE + "api/acme/demo",
        "{\"namespace\":\"acme\",\"name\":\"demo\",\"version\":\"bad/version\"}");
    service.get(proxy, path(OpenVsxPath.Kind.EXTENSION_VERSIONS, "acme", "demo"), query(), BASE,
        REPOSITORY, false);
    verify(components, never()).upsertReturningId(any());

    metadataResponse(".openvsx/meta/acme/demo", REMOTE + "api/acme/demo",
        "{\"namespace\":\"acme\",\"name\":\"demo\",\"version\":\"2.0.0\","
            + "\"targetPlatform\":\"linux-riscv64\"}");
    service.get(proxy, path(OpenVsxPath.Kind.EXTENSION_VERSIONS, "acme", "demo"), query(), BASE,
        REPOSITORY, false);
    verify(components, never()).upsertReturningId(any());

    metadataResponse(".openvsx/meta/acme/demo", REMOTE + "api/acme/demo",
        "{\"namespace\":\"acme\",\"name\":\"demo\",\"version\":\"2.0.0\",\"preRelease\":true}");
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
    java.util.Map<String, ComponentRecord> stored = persistedComponents();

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
    java.util.Map<String, ComponentRecord> stored = persistedComponents();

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

  private static ComponentRecord jdbcCopy(ComponentRecord record, long id) {
    Map<String, Object> attributes = new LinkedHashMap<>(record.attributes());
    if (attributes.get("openvsxSize") instanceof Number size) {
      attributes.put("openvsxSize", size.intValue());
    }
    return new ComponentRecord(id, record.repositoryId(), record.format(), record.namespace(),
        record.name(), record.version(), record.kind(), record.coordinateHash(),
        java.util.Collections.unmodifiableMap(attributes), record.lastUpdatedAt());
  }

  /** Mirrors JdbcComponentDao: an upsert never replaces the attributes of an existing row. */
  private Map<String, ComponentRecord> persistedComponents() {
    Map<String, ComponentRecord> stored = new LinkedHashMap<>();
    when(components.findByCoordinateHash(eq(1L), any())).thenAnswer(invocation ->
        stored.values().stream()
            .filter(record -> java.util.Arrays.equals(
                record.coordinateHash(), (byte[]) invocation.getArgument(1)))
            .findFirst());
    when(components.upsertReturningId(any())).thenAnswer(invocation -> {
      ComponentRecord record = invocation.getArgument(0);
      stored.putIfAbsent(record.version(), jdbcCopy(record, stored.size() + 1L));
      return stored.get(record.version()).id();
    });
    when(components.updateAttributes(anyLong(), any(), any())).thenAnswer(invocation -> {
      long id = invocation.getArgument(0);
      stored.replaceAll((version, record) -> record.id() != id ? record
          : jdbcCopy(new ComponentRecord(id, record.repositoryId(), record.format(),
              record.namespace(), record.name(), record.version(), record.kind(),
              record.coordinateHash(), invocation.getArgument(1), record.lastUpdatedAt()), id));
      return 1;
    });
    when(components.listByName(eq(1L), any())).thenAnswer(
        invocation -> List.copyOf(stored.values()));
    return stored;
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

  private static final String VERSION_QUERY = REMOTE
      + "api/v2/-/query?namespaceName=acme&extensionName=demo&includeAllVersions=true&size=100";

  private static String version(String version, String platform, boolean prerelease) {
    String root = REMOTE + "api/acme/demo/" + (platform.equals("universal") ? "" : platform + "/")
        + version + "/file/";
    return "{\"namespace\":\"acme\",\"name\":\"demo\",\"version\":\"" + version
        + "\",\"targetPlatform\":\"" + platform + "\",\"preRelease\":" + prerelease
        + ",\"description\":\"" + version + " on " + platform
        + "\",\"timestamp\":\"2026-01-01T00:00:00Z\",\"engines\":{\"vscode\":\"^1.80.0\"},"
        + "\"files\":{\"download\":\"" + root + "acme.demo-" + version + "@" + platform
        + ".vsix\",\"readme\":\"" + root + "readme.md\"}}";
  }

  @Test
  void versionAliasesOfTheUpstreamAreNotVersions() throws Exception {
    persistedComponents();
    metadataResponse(".openvsx/meta/acme/demo", REMOTE + "api/acme/demo",
        "{\"namespace\":\"acme\",\"name\":\"demo\",\"version\":\"1.2.3\",\"allVersions\":{"
            + "\"latest\":\"u\",\"pre-release\":\"u\",\"1.2.3\":\"u\",\"1.0.0\":\"u\"}}");

    Map<?, ?> json = objectMapper.readValue(service.get(proxy,
        path(OpenVsxPath.Kind.EXTENSION, "acme", "demo"), query(), BASE, REPOSITORY, false)
        .body(), Map.class);

    assertEquals("1.2.3", json.get("version"));
    assertEquals(java.util.Set.of("1.2.3", "1.0.0"), ((Map<?, ?>) json.get("allVersions")).keySet());
  }

  @Test
  void everyUpstreamPlatformIsProjectedWithItsOwnFiles() throws Exception {
    Map<String, ComponentRecord> stored = persistedComponents();
    metadataResponse(".openvsx/meta/acme/demo", REMOTE + "api/acme/demo",
        version("1.1.0", "win32-x64", false));
    metadataResponse(".openvsx/meta/acme/demo/-/versions", VERSION_QUERY,
        "{\"totalSize\":3,\"extensions\":[" + version("1.1.0", "win32-x64", false) + ","
            + version("1.1.0", "linux-x64", false) + "," + version("1.0.0", "universal", false)
            + "]}");

    Map<?, ?> json = objectMapper.readValue(service.get(proxy,
        path(OpenVsxPath.Kind.PLATFORM_VERSION, "acme", "demo", "1.1.0", "linux-x64", null, null),
        query(), BASE, REPOSITORY, false).body(), Map.class);
    assertEquals("1.1.0 on linux-x64", json.get("description"));
    assertEquals(java.util.Set.of("1.1.0@win32-x64", "1.1.0@linux-x64", "1.0.0"),
        stored.keySet());

    service.get(proxy, path(OpenVsxPath.Kind.VSCODE_ASSET, "acme", "demo", "1.1.0", null, null,
        "Microsoft.VisualStudio.Services.Content.Details"), query(null, null, "linux-x64"), BASE,
        REPOSITORY, false);
    verify(rawProxy).getPinnedAssetFromUrlUnindexed(eq(proxy),
        eq(".openvsx/files/acme/demo/linux-x64/1.1.0/readme.md"),
        eq(REMOTE + "api/acme/demo/linux-x64/1.1.0/file/readme.md"), eq(false));
  }

  @Test
  void aVersionOutsideTheListIsLookedUpUpstream() throws Exception {
    persistedComponents();
    metadataResponse(".openvsx/meta/acme/demo", REMOTE + "api/acme/demo",
        version("1.1.0", "universal", false));
    metadataResponse(".openvsx/meta/acme/demo/linux-x64/0.9.0",
        REMOTE + "api/acme/demo/linux-x64/0.9.0", version("0.9.0", "linux-x64", false));

    Map<?, ?> json = objectMapper.readValue(service.get(proxy,
        path(OpenVsxPath.Kind.PLATFORM_VERSION, "acme", "demo", "0.9.0", "linux-x64", null, null),
        query(), BASE, REPOSITORY, false).body(), Map.class);
    assertEquals("0.9.0 on linux-x64", json.get("description"));
    assertThrows(RepositoryExceptions.NotFoundException.class, () -> service.get(proxy,
        path(OpenVsxPath.Kind.EXTENSION_VERSION, "acme", "demo", "0.8.0", null, null, null),
        query(), BASE, REPOSITORY, false));
    // The universal package answers for a platform the upstream does not list.
    json = objectMapper.readValue(service.get(proxy,
        path(OpenVsxPath.Kind.PLATFORM_VERSION, "acme", "demo", "1.1.0", "linux-x64", null, null),
        query(), BASE, REPOSITORY, false).body(), Map.class);
    assertEquals("1.1.0 on universal", json.get("description"));
  }

  @Test
  void theLatestReleaseSurvivesAPageFullOfPreReleases() throws Exception {
    Map<String, ComponentRecord> stored = persistedComponents();
    metadataResponse(".openvsx/meta/acme/demo", REMOTE + "api/acme/demo",
        version("2.1.0", "universal", true));
    metadataResponse(".openvsx/meta/acme/demo/-/versions", VERSION_QUERY,
        "{\"totalSize\":900,\"extensions\":[" + version("2.1.0", "universal", true) + "]}");
    metadataResponse(".openvsx/meta/acme/demo/-/latest",
        REMOTE + "vscode/gallery/acme/demo/latest",
        "{\"versions\":[{\"version\":\"2.1.0\",\"targetPlatform\":\"universal\",\"properties\":["
            + "{\"key\":\"Microsoft.VisualStudio.Code.PreRelease\",\"value\":\"true\"}]},"
            + "{\"version\":\"2.0.0\",\"targetPlatform\":\"universal\"}]}");

    service.get(proxy, path(OpenVsxPath.Kind.EXTENSION, "acme", "demo"), query(), BASE,
        REPOSITORY, false);

    assertEquals(java.util.Set.of("2.1.0", "2.0.0"), stored.keySet());
    assertEquals(false, stored.get("2.0.0").attributes().get("openvsxPrerelease"));
  }

  @Test
  void requestsInAnyCaseShareTheUpstreamSpellingAndHideItsUrls() throws Exception {
    Map<String, ComponentRecord> stored = persistedComponents();
    String upstream = "{\"namespace\":\"Acme\",\"name\":\"CamelCase\",\"version\":\"1.0.0\","
        + "\"downloads\":{\"universal\":\"" + REMOTE + "api/x.vsix\"},"
        + "\"dependencies\":[{\"namespace\":\"acme\",\"extension\":\"base\",\"url\":\"" + REMOTE
        + "api/acme/base\"}]}";
    metadataResponse(".openvsx/meta/acme/camelcase", REMOTE + "api/acme/camelcase", upstream);

    String body = new String(service.get(proxy,
        path(OpenVsxPath.Kind.EXTENSION, "acme", "camelcase"), query(), BASE, REPOSITORY, false)
        .body().readAllBytes(), StandardCharsets.UTF_8);

    Map<?, ?> json = objectMapper.readValue(body, Map.class);
    assertEquals("Acme", json.get("namespace"));
    assertEquals("CamelCase", json.get("name"));
    assertEquals("camelcase", stored.get("1.0.0").name());
    assertFalse(body.contains(REMOTE), body);
  }

  @Test
  void unverifiedUpstreamKeepsItsPublisherAndVerificationStatus() throws Exception {
    Map<String, ComponentRecord> stored = persistedComponents();
    String unverified = "{\"namespace\":\"third\",\"name\":\"example\",\"version\":\"1.0.0\","
        + "\"timestamp\":\"2026-01-01T00:00:00Z\","
        + "\"publishedBy\":{\"loginName\":\"dev\",\"fullName\":\"Dev\"},\"verified\":false}";
    metadataResponse(".openvsx/meta/third/example", REMOTE + "api/third/example", unverified);
    String verified = "{\"namespace\":\"acme\",\"name\":\"checked\",\"version\":\"2.0.0\","
        + "\"timestamp\":\"2026-01-01T00:00:00Z\","
        + "\"publishedBy\":{\"loginName\":\"maintainer\"},\"verified\":true}";
    metadataResponse(".openvsx/meta/acme/checked", REMOTE + "api/acme/checked", verified);

    String thirdBody = new String(service.get(proxy,
        path(OpenVsxPath.Kind.EXTENSION, "third", "example"), query(), BASE, REPOSITORY, false)
        .body().readAllBytes(), StandardCharsets.UTF_8);
    Map<?, ?> third = objectMapper.readValue(thirdBody, Map.class);
    // The proxy must not turn an unverified upstream publisher into a verified namespace owner.
    assertEquals("third", third.get("namespace"));
    assertEquals("dev", ((Map<?, ?>) third.get("publishedBy")).get("loginName"));
    assertEquals(false, third.get("verified"));
    assertEquals("dev", stored.get("1.0.0").attributes().get("openvsxPublisher"));
    assertEquals(false, stored.get("1.0.0").attributes().get("openvsxVerified"));

    String acmeBody = new String(service.get(proxy,
        path(OpenVsxPath.Kind.EXTENSION, "acme", "checked"), query(), BASE, REPOSITORY, false)
        .body().readAllBytes(), StandardCharsets.UTF_8);
    Map<?, ?> acme = objectMapper.readValue(acmeBody, Map.class);
    assertEquals("maintainer", ((Map<?, ?>) acme.get("publishedBy")).get("loginName"));
    assertEquals(true, acme.get("verified"));
    assertEquals(true, stored.get("2.0.0").attributes().get("openvsxVerified"));
  }

  @Test
  void resolveVersionViewsFetchesTheHistoricalVersionFromUpstream() throws Exception {
    Map<String, ComponentRecord> stored = persistedComponents();
    metadataResponse(".openvsx/meta/acme/demo", REMOTE + "api/acme/demo", EXTENSION_JSON);
    String historical = "{\"namespace\":\"acme\",\"name\":\"demo\",\"version\":\"1.0.0\","
        + "\"timestamp\":\"2026-01-01T00:00:00Z\",\"description\":\"First release\","
        + "\"engines\":{\"vscode\":\"^1.70.0\"}}";
    metadataResponse(".openvsx/meta/acme/demo/1.0.0", REMOTE + "api/acme/demo/1.0.0", historical);

    List<OpenVsxExtensionView> views =
        service.resolveVersionViews(proxy, "acme", "demo", "1.0.0", null);

    OpenVsxExtensionView resolved = views.stream()
        .filter(view -> view.version().equals("1.0.0")).findFirst().orElseThrow();
    // The historical version carries its own upstream metadata, not 1.2.3's projection.
    assertEquals("First release", resolved.description());
    assertEquals("^1.70.0",
        ((Map<?, ?>) resolved.packageJson().get("engines")).get("vscode"));
    assertEquals(Boolean.TRUE, stored.get("1.0.0").attributes().get("openvsxAuthoritative"));
  }

  @Test
  void galleryLatestAndReviewsAreServed() throws Exception {
    metadataResponse(".openvsx/meta/acme/demo", REMOTE + "api/acme/demo",
        version("1.0.0", "universal", false));
    persistedComponents();

    Map<?, ?> latest = objectMapper.readValue(service.get(proxy,
        path(OpenVsxPath.Kind.VSCODE_LATEST, "acme", "demo"), query(), BASE, REPOSITORY, false)
        .body(), Map.class);
    assertEquals("demo", latest.get("extensionName"));
    assertEquals(0, objectMapper.readValue(service.get(proxy,
        path(OpenVsxPath.Kind.REVIEWS, "acme", "demo"), query(), BASE, REPOSITORY, false)
        .body(), Map.class).get("totalSize"));

    when(components.listByName(eq(1L), any())).thenReturn(List.of());
    for (OpenVsxPath.Kind kind : List.of(OpenVsxPath.Kind.VSCODE_LATEST, OpenVsxPath.Kind.UNKNOWN)) {
      assertThrows(RepositoryExceptions.NotFoundException.class, () -> service.get(proxy,
          path(kind, "acme", "demo"), query(), BASE, REPOSITORY, false));
    }
  }

  @Test
  void packageAndUnpkgRoutesUseThePlatformOfTheQuery() throws Exception {
    metadataResponse(".openvsx/meta/acme/demo", REMOTE + "api/acme/demo",
        version("1.0.0", "win32-x64", false));
    metadataResponse(".openvsx/meta/acme/demo/-/versions", VERSION_QUERY,
        "{\"totalSize\":2,\"extensions\":[" + version("1.0.0", "win32-x64", false) + ","
            + version("1.0.0", "linux-x64", false) + "]}");
    persistedComponents();
    String linux = REMOTE + "api/acme/demo/linux-x64/1.0.0/file/";

    service.get(proxy, path(OpenVsxPath.Kind.VSCODE_VSPACKAGE, "acme", "demo", "1.0.0", null, null, null),
        query(null, null, "linux-x64"), BASE, REPOSITORY, false);
    verify(rawProxy).getPinnedAssetFromUrlWithComponent(eq(proxy), any(),
        eq(linux + "acme.demo-1.0.0@linux-x64.vsix"), any(), eq(false));
    service.get(proxy, path(OpenVsxPath.Kind.VSCODE_UNPKG, "acme", "demo", "1.0.0", null,
        "extension/main.js", null), query(null, null, "linux-x64"), BASE, REPOSITORY, false);
    verify(rawProxy).getPinnedAssetFromUrlUnindexed(eq(proxy), any(),
        eq(linux + "extension/main.js"), eq(false));
  }

  @Test
  void anOutageKeepsKnownUniversalPackagesButNeverGuesses() throws Exception {
    persistedComponents();
    metadataResponse(".openvsx/meta/acme/demo", REMOTE + "api/acme/demo",
        version("1.0.0", "universal", false));
    for (String path : List.of("linux-x64/1.0.0", "linux-x64/0.9.0")) {
      when(rawProxy.getMetadataFromUrlHidden(eq(proxy), eq(".openvsx/meta/acme/demo/" + path),
          eq(REMOTE + "api/acme/demo/" + path), eq(false)))
          .thenAnswer(invocation -> {
            throw new RepositoryExceptions.BadUpstreamException("down");
          });
    }

    Map<?, ?> known = objectMapper.readValue(service.get(proxy,
        path(OpenVsxPath.Kind.PLATFORM_VERSION, "acme", "demo", "1.0.0", "linux-x64", null, null),
        query(), BASE, REPOSITORY, false).body(), Map.class);
    assertEquals("1.0.0 on universal", known.get("description"));
    assertThrows(RepositoryExceptions.BadUpstreamException.class, () -> service.get(proxy,
        path(OpenVsxPath.Kind.PLATFORM_VERSION, "acme", "demo", "0.9.0", "linux-x64", null, null),
        query(), BASE, REPOSITORY, false));
  }

  @Test
  void oversizedUpstreamMetadataIsRefused() {
    metadataResponse(".openvsx/meta/acme/demo", REMOTE + "api/acme/demo",
        " ".repeat(16 * 1024 * 1024 + 1));
    assertEquals("Open VSX metadata is too large",
        assertThrows(RepositoryExceptions.BadUpstreamException.class, () -> service.get(proxy,
            path(OpenVsxPath.Kind.EXTENSION, "acme", "demo"), query(), BASE, REPOSITORY, false))
            .getMessage());
  }

  @Test
  void anUnsafeUpstreamFileNameIsReplaced() {
    Map<String, ComponentRecord> stored = persistedComponents();
    metadataResponse(".openvsx/meta/acme/demo", REMOTE + "api/acme/demo",
        "{\"namespace\":\"acme\",\"name\":\"demo\",\"version\":\"1.0.0\",\"files\":{\"download\":\""
            + REMOTE + "api/acme/demo/1.0.0/file/..\"}}");
    service.get(proxy, path(OpenVsxPath.Kind.EXTENSION, "acme", "demo"), query(), BASE,
        REPOSITORY, false);
    assertEquals("acme.demo-1.0.0.vsix", stored.get("1.0.0").attributes().get("openvsxFileName"));
  }
}
