package com.github.klboke.kkrepo.server.management;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.klboke.kkrepo.auth.PermissionAction;
import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.persistence.jdbc.api.AssetDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.BlobStoreDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.ComponentDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.RepositoryDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.AssetBlobRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.AssetRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.ComponentRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.RepositoryRecord;
import com.github.klboke.kkrepo.server.management.NexusAssetIdCodec.InvalidAssetIdException;
import com.github.klboke.kkrepo.server.management.NexusAssetIdCodec.InvalidContinuationTokenException;
import com.github.klboke.kkrepo.server.management.NexusAssetManagementService.InvalidSearchRequestException;
import com.github.klboke.kkrepo.server.management.NexusComponentSearchService.ComponentPage;
import com.github.klboke.kkrepo.server.management.NexusComponentSearchService.ComponentView;
import com.github.klboke.kkrepo.server.management.NexusComponentSearchService.SearchCriteria;
import com.github.klboke.kkrepo.server.raw.RawHostedService;
import com.github.klboke.kkrepo.server.repositories.RepositoryCatalogCache;
import com.github.klboke.kkrepo.server.repositories.RepositoryCatalogCache.RepositoryCatalog;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntimeRegistry;
import com.github.klboke.kkrepo.server.security.ForwardedHeaderPolicy;
import com.github.klboke.kkrepo.server.security.SecurityManagementService.RepositoryAccessMode;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

class NexusComponentSearchServiceTest {
  private final List<RepositoryRecord> repositories = new ArrayList<>();
  private final Map<Long, List<String>> members = new HashMap<>();
  private final List<ComponentRecord> components = new ArrayList<>();
  private final List<AssetRecord> assets = new ArrayList<>();
  private final Map<Long, RepositoryAccessMode> modes = new HashMap<>();
  private Predicate<String> selectorAllows = path -> true;
  private long nextComponentId = 1;
  private long nextAssetId = 1;

  private ComponentDao componentDao;
  private AssetDao assetDao;
  private RepositoryCatalogCache catalog;
  private NexusAssetAuthorizer authorizer;
  private final NexusAssetIdCodec codec = new NexusAssetIdCodec();
  private NexusComponentSearchService service;
  private MockHttpServletRequest request;

  @BeforeEach
  void setUp() {
    componentDao = mock(ComponentDao.class);
    assetDao = mock(AssetDao.class);
    catalog = mock(RepositoryCatalogCache.class);
    authorizer = mock(NexusAssetAuthorizer.class);
    request = new MockHttpServletRequest("GET", "/service/rest/v1/search");
    ForwardedHeaderPolicy forwarded = mock(ForwardedHeaderPolicy.class);
    when(forwarded.serverBaseUrl(request)).thenReturn("https://packages.example.test");
    NexusAssetManagementService assetService = new NexusAssetManagementService(
        mock(RepositoryDao.class), assetDao, componentDao, mock(BlobStoreDao.class),
        mock(RepositoryRuntimeRegistry.class), mock(RawHostedService.class), authorizer, codec,
        forwarded);
    service = new NexusComponentSearchService(
        catalog, componentDao, assetDao, authorizer, codec, assetService);

    when(catalog.snapshot()).thenAnswer(invocation -> new RepositoryCatalog(
        Instant.EPOCH, List.copyOf(repositories), Map.of(), Map.copyOf(members)));
    when(authorizer.repositoryBrowseModes(eq(request), any())).thenAnswer(invocation -> {
      Map<Long, RepositoryAccessMode> result = new LinkedHashMap<>();
      for (RepositoryRecord repository : invocation.<Collection<RepositoryRecord>>getArgument(1)) {
        result.put(repository.id(), modes.getOrDefault(repository.id(), RepositoryAccessMode.FULL));
      }
      return result;
    });
    when(authorizer.repositoryActionAllowed(
        eq(request), any(RepositoryRecord.class), anyString(), eq(PermissionAction.BROWSE)))
        .thenAnswer(invocation -> selectorAllows.test(invocation.getArgument(2)));
    when(componentDao.listSearchPage(
        anyLong(), any(), any(), any(), any(), anyLong(), anyInt()))
        .thenAnswer(invocation -> {
          long repositoryId = invocation.getArgument(0);
          RepositoryFormat format = invocation.getArgument(1);
          String group = invocation.getArgument(2);
          String name = invocation.getArgument(3);
          String version = invocation.getArgument(4);
          long after = invocation.getArgument(5);
          int limit = invocation.getArgument(6);
          return components.stream()
              .filter(component -> component.repositoryId() == repositoryId
                  && component.format() == format
                  && component.id() > after
                  && (group == null || group.equals(component.namespace()))
                  && (name == null || name.equals(component.name()))
                  && (version == null || version.equals(component.version())))
              .sorted(Comparator.comparingLong(ComponentRecord::id))
              .limit(limit)
              .toList();
        });
    when(assetDao.listAssetsByComponents(any())).thenAnswer(invocation -> {
      Set<Long> ids = new HashSet<>(invocation.<Collection<Long>>getArgument(0));
      return assets.stream().filter(asset -> ids.contains(asset.componentId())).toList();
    });
    when(assetDao.findBlobsByIds(any())).thenAnswer(invocation -> {
      Map<Long, AssetBlobRecord> blobs = new LinkedHashMap<>();
      for (Long id : invocation.<Collection<Long>>getArgument(0)) {
        blobs.put(id, new AssetBlobRecord(
            id, 1L, "blob-" + id, null, "objects/" + id, null, "sha1-" + id, "sha256-" + id,
            "md5-" + id, 4L, "application/java-archive", "uploader", "127.0.0.1",
            Instant.EPOCH, Instant.EPOCH, Map.of()));
      }
      return blobs;
    });
  }

  @Test
  void fullFormatCrawlReturnsEveryVisibleComponentExactlyOnceAcrossRepositories() {
    RepositoryRecord releases = repository(3, "maven-releases", RepositoryFormat.MAVEN2, RepositoryType.HOSTED);
    RepositoryRecord snapshots = repository(4, "maven-snapshots", RepositoryFormat.MAVEN2, RepositoryType.HOSTED);
    RepositoryRecord group = repository(5, "maven-public", RepositoryFormat.MAVEN2, RepositoryType.GROUP);
    RepositoryRecord npm = repository(6, "npm-hosted", RepositoryFormat.NPM, RepositoryType.HOSTED);
    RepositoryRecord central = repository(8, "maven-central", RepositoryFormat.MAVEN2, RepositoryType.PROXY);
    RepositoryRecord offline = new RepositoryRecord(
        9L, "maven-offline", RepositoryFormat.MAVEN2, RepositoryType.HOSTED, "maven2-hosted",
        false, 1L, null, null, null, null, "ALLOW", true, Map.of());
    RepositoryRecord denied = repository(10, "maven-private", RepositoryFormat.MAVEN2, RepositoryType.HOSTED);
    repositories.addAll(List.of(denied, central, offline, npm, group, snapshots, releases));
    members.put(5L, List.of("maven-releases", "maven-central"));
    modes.put(10L, RepositoryAccessMode.DENIED);
    List<Long> expected = new ArrayList<>();
    for (int index = 0; index < 60; index++) {
      expected.add(componentWithAssets(releases, "com.acme", "lib" + index, "1.0"));
    }
    componentWithAssets(npm, null, "left-pad", "1.0.0");
    for (int index = 0; index < 45; index++) {
      expected.add(componentWithAssets(central, "org.example", "dep" + index, "2.0"));
    }
    componentWithAssets(offline, "com.acme", "offline", "1.0");
    componentWithAssets(denied, "com.acme", "secret", "1.0");

    List<ComponentView> crawled = new ArrayList<>();
    List<Integer> pageSizes = new ArrayList<>();
    String token = null;
    do {
      ComponentPage page = service.search(criteria(null, "maven2", null, null, null), token, request);
      pageSizes.add(page.items().size());
      crawled.addAll(page.items());
      token = page.continuationToken();
    } while (token != null && pageSizes.size() < 10);

    assertNull(token);
    assertEquals(List.of(50, 50, 5), pageSizes);
    assertEquals(expected, crawled.stream().map(this::componentId).toList());
    assertTrue(crawled.stream().allMatch(item -> item.format().equals("maven2")));
    assertEquals(Set.of("maven-releases", "maven-central"),
        crawled.stream().map(ComponentView::repository).collect(java.util.stream.Collectors.toSet()));
    ComponentView first = crawled.getFirst();
    assertEquals("com.acme", first.group());
    assertEquals("lib0", first.name());
    assertEquals("1.0", first.version());
    assertEquals(List.of("com/acme/lib0/1.0/lib0-1.0.jar", "com/acme/lib0/1.0/lib0-1.0.pom"),
        first.assets().stream().map(NexusAssetManagementService.AssetSummaryView::path).toList());
    assertEquals(
        "https://packages.example.test/repository/maven-releases/com/acme/lib0/1.0/lib0-1.0.jar",
        first.assets().getFirst().downloadUrl());
    verify(authorizer, never()).repositoryActionAllowed(any(), any(), anyString(), any());
  }

  @Test
  void coordinateFiltersAreExactAndBlankValuesAreIgnored() {
    RepositoryRecord releases = repository(3, "maven-releases", RepositoryFormat.MAVEN2, RepositoryType.HOSTED);
    RepositoryRecord central = repository(8, "maven-central", RepositoryFormat.MAVEN2, RepositoryType.PROXY);
    repositories.addAll(List.of(releases, central));
    long first = componentWithAssets(releases, "com.acme", "tool", "1.0");
    long second = componentWithAssets(releases, "com.acme", "tool", "2.0");
    componentWithAssets(releases, "com.acme", "other", "1.0");
    long third = componentWithAssets(central, "org.example", "tool", "1.0");

    assertEquals(List.of(first, second, third), ids(service.search(
        criteria(" ", "maven2", "", "tool", null), null, request)));
    assertEquals(List.of(first, third), ids(service.search(
        criteria(null, "maven2", null, "tool", "1.0"), null, request)));
    assertEquals(List.of(first), ids(service.search(
        criteria(null, "maven2", "com.acme", "tool", "1.0"), null, request)));
    verify(componentDao).listSearchPage(3L, RepositoryFormat.MAVEN2, null, "tool", null, 0L, 51);
  }

  @Test
  void groupRepositorySearchesItsLeafMembersAndReportsMemberNames() {
    RepositoryRecord releases = repository(3, "maven-releases", RepositoryFormat.MAVEN2, RepositoryType.HOSTED);
    RepositoryRecord group = repository(5, "maven-public", RepositoryFormat.MAVEN2, RepositoryType.GROUP);
    RepositoryRecord nested = repository(7, "maven-nested", RepositoryFormat.MAVEN2, RepositoryType.GROUP);
    RepositoryRecord central = repository(8, "maven-central", RepositoryFormat.MAVEN2, RepositoryType.PROXY);
    RepositoryRecord outside = repository(9, "maven-outside", RepositoryFormat.MAVEN2, RepositoryType.HOSTED);
    repositories.addAll(List.of(releases, group, nested, central, outside));
    members.put(5L, List.of("maven-nested", "maven-releases", "missing"));
    members.put(7L, List.of("maven-central", "maven-public"));
    long fromCentral = componentWithAssets(central, "org.example", "dep", "1.0");
    long fromReleases = componentWithAssets(releases, "com.acme", "tool", "1.0");
    componentWithAssets(outside, "com.acme", "tool", "1.0");

    ComponentPage page = service.search(criteria("maven-public", null, null, null, null), null, request);

    assertEquals(List.of(fromReleases, fromCentral), ids(page));
    assertEquals(List.of("maven-releases", "maven-central"),
        page.items().stream().map(ComponentView::repository).toList());
    assertNull(page.continuationToken());
  }

  @Test
  void unknownRepositoryOrFormatReturnsAnEmptyPageWithoutReadingComponents() {
    repositories.add(repository(3, "maven-releases", RepositoryFormat.MAVEN2, RepositoryType.HOSTED));

    for (SearchCriteria criteria : List.of(
        criteria("missing", null, null, null, null),
        criteria(null, "Maven2", null, null, null),
        criteria(null, "unknown", null, null, null),
        criteria("maven-releases", "npm", null, null, null))) {
      ComponentPage page = service.search(criteria, null, request);
      assertEquals(List.of(), page.items());
      assertNull(page.continuationToken());
    }
    verifyNoInteractions(componentDao);
  }

  @Test
  void contentSelectorsHideComponentsWithoutABrowsableAssetAndListOnlyBrowsableAssets() {
    RepositoryRecord releases = repository(3, "maven-releases", RepositoryFormat.MAVEN2, RepositoryType.HOSTED);
    repositories.add(releases);
    modes.put(3L, RepositoryAccessMode.CONTENT_SELECTOR);
    componentWithAssets(releases, "com.secret", "hidden", "1.0");
    long partial = component(releases, "com.acme", "partial", "1.0");
    asset(releases, partial, "com/acme/partial/1.0/partial-1.0.jar");
    asset(releases, partial, "com/secret/partial-1.0.pom");
    component(releases, "com.acme", "no-assets", "1.0");
    selectorAllows = path -> !path.startsWith("com/secret/");

    ComponentPage page = service.search(criteria(null, null, null, null, null), null, request);

    assertEquals(List.of(partial), ids(page));
    assertEquals(List.of("com/acme/partial/1.0/partial-1.0.jar"),
        page.items().getFirst().assets().stream()
            .map(NexusAssetManagementService.AssetSummaryView::path).toList());
  }

  @Test
  void scanBudgetReturnsAResumableTokenWhenPermissionsHideMostComponents() {
    RepositoryRecord releases = repository(3, "maven-releases", RepositoryFormat.MAVEN2, RepositoryType.HOSTED);
    RepositoryRecord central = repository(8, "maven-central", RepositoryFormat.MAVEN2, RepositoryType.PROXY);
    repositories.addAll(List.of(releases, central));
    modes.put(3L, RepositoryAccessMode.CONTENT_SELECTOR);
    selectorAllows = path -> !path.startsWith("com/secret/");
    for (int index = 0; index < NexusComponentSearchService.MAX_SCANNED_COMPONENTS + 10; index++) {
      componentWithAssets(releases, "com.secret", "hidden" + index, "1.0");
    }
    long visible = componentWithAssets(central, "org.example", "dep", "1.0");

    ComponentPage first = service.search(criteria(null, "maven2", null, null, null), null, request);

    assertEquals(List.of(), first.items());
    assertNotNull(first.continuationToken());
    assertEquals(3L, codec.decodeComponentContinuation(first.continuationToken()).repositoryId());
    ComponentPage second = service.search(
        criteria(null, "maven2", null, null, null), first.continuationToken(), request);
    assertEquals(List.of(visible), ids(second));
    assertNull(second.continuationToken());
  }

  @Test
  void continuationResumesAtTheNextRepositoryWhenItsRepositoryIsGone() {
    RepositoryRecord releases = repository(3, "maven-releases", RepositoryFormat.MAVEN2, RepositoryType.HOSTED);
    RepositoryRecord central = repository(8, "maven-central", RepositoryFormat.MAVEN2, RepositoryType.PROXY);
    repositories.addAll(List.of(releases, central));
    componentWithAssets(releases, "com.acme", "tool", "1.0");
    long next = componentWithAssets(central, "org.example", "dep", "1.0");

    ComponentPage page = service.search(
        criteria(null, null, null, null, null), codec.encodeComponentContinuation(4L, 999L), request);

    assertEquals(List.of(next), ids(page));
  }

  @Test
  void invalidTokensAndWildcardsAreRejectedAfterTheSearchPermission() {
    repositories.add(repository(3, "maven-releases", RepositoryFormat.MAVEN2, RepositoryType.HOSTED));

    assertThrows(InvalidContinuationTokenException.class, () -> service.search(
        criteria(null, null, null, null, null), "not-a-token", request));
    assertThrows(InvalidContinuationTokenException.class, () -> service.search(
        criteria(null, null, null, null, null), codec.encodeContinuation(3L, 10L), request));
    assertThrows(InvalidSearchRequestException.class, () -> service.search(
        criteria(null, "maven2", null, "tool*", null), null, request));
    verifyNoInteractions(componentDao);

    doThrow(new ResponseStatusException(HttpStatus.FORBIDDEN)).when(authorizer).requireSearch(request);
    assertThrows(ResponseStatusException.class, () -> service.search(
        criteria(null, null, null, null, null), "not-a-token", request));
    verifyNoInteractions(componentDao);
  }

  @Test
  void searchAuthenticatesOutsideAnyTransaction() throws Exception {
    // A Basic login may write security_user (profile sync, password re-hash): a read-only
    // transaction around requireSearch would make PostgreSQL reject it (SQLSTATE 25006).
    assertNull(NexusComponentSearchService.class.getAnnotation(Transactional.class));
    assertNull(NexusComponentSearchService.class
        .getMethod("search", SearchCriteria.class, String.class, HttpServletRequest.class)
        .getAnnotation(Transactional.class));
  }

  @Test
  void componentIdsAreOpaqueAndNeverDecodeAsAssetIds() {
    RepositoryRecord releases = repository(3, "maven-releases", RepositoryFormat.MAVEN2, RepositoryType.HOSTED);
    repositories.add(releases);
    componentWithAssets(releases, "com.acme", "tool", "1.0");

    ComponentView item = service.search(criteria(null, null, null, null, null), null, request)
        .items().getFirst();

    assertEquals(codec.encodeComponentId("maven-releases", 1L), item.id());
    assertThrows(InvalidAssetIdException.class, () -> codec.decodeAssetId(item.id()));
  }

  @Test
  void pageSerializesTheNexusComponentShapeIncludingNullFields() throws Exception {
    RepositoryRecord npm = repository(6, "npm-hosted", RepositoryFormat.NPM, RepositoryType.HOSTED);
    repositories.add(npm);
    long id = component(npm, null, "left-pad", "1.3.0");
    asset(npm, id, "left-pad/-/left-pad-1.3.0.tgz");
    ObjectMapper mapper = new ObjectMapper().setSerializationInclusion(JsonInclude.Include.NON_NULL);

    String json = mapper.writeValueAsString(
        service.search(criteria(null, "npm", null, null, null), null, request));

    assertTrue(json.startsWith("{\"items\":[{\"id\":\""), json);
    assertTrue(json.contains("\",\"repository\":\"npm-hosted\",\"format\":\"npm\",\"group\":null,"
        + "\"name\":\"left-pad\",\"version\":\"1.3.0\",\"assets\":[{\"downloadUrl\":"), json);
    assertTrue(json.endsWith("}]}],\"continuationToken\":null}"), json);
  }

  private long componentWithAssets(
      RepositoryRecord repository, String group, String name, String version) {
    long id = component(repository, group, name, version);
    String base = (group == null ? "" : group.replace('.', '/') + "/") + name + "/" + version + "/"
        + name + "-" + version;
    asset(repository, id, base + ".jar");
    asset(repository, id, base + ".pom");
    return id;
  }

  private long component(RepositoryRecord repository, String group, String name, String version) {
    long id = nextComponentId++;
    components.add(new ComponentRecord(
        id, repository.id(), repository.format(), group, name, version, null, null, Map.of(),
        Instant.EPOCH));
    return id;
  }

  private void asset(RepositoryRecord repository, long componentId, String path) {
    long id = nextAssetId++;
    assets.add(new AssetRecord(
        id, repository.id(), componentId, id + 1000, repository.format(), path, null,
        path.substring(path.lastIndexOf('/') + 1), "ARTIFACT", "application/java-archive", 4L,
        null, Instant.EPOCH, Map.of()));
  }

  private long componentId(ComponentView item) {
    return components.stream()
        .filter(component -> codec.encodeComponentId(item.repository(), component.id()).equals(item.id()))
        .mapToLong(ComponentRecord::id)
        .findFirst()
        .orElseThrow();
  }

  private List<Long> ids(ComponentPage page) {
    return page.items().stream().map(this::componentId).toList();
  }

  private static SearchCriteria criteria(
      String repository, String format, String group, String name, String version) {
    return new SearchCriteria(repository, format, group, name, version);
  }

  private static RepositoryRecord repository(
      long id, String name, RepositoryFormat format, RepositoryType type) {
    return new RepositoryRecord(
        id, name, format, type, format.id() + "-" + type.name().toLowerCase(),
        true, 1L, null, null, null, null, "ALLOW", true, Map.of());
  }
}
