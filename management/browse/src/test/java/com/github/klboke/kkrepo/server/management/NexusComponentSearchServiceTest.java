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
import static org.mockito.ArgumentMatchers.argThat;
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
import com.github.klboke.kkrepo.persistence.jdbc.api.AnsibleGalaxyRegistryDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.AssetDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.BlobStoreDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.ComponentDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.ComponentDao.SearchPage;
import com.github.klboke.kkrepo.persistence.jdbc.api.ComponentSearchFilter;
import com.github.klboke.kkrepo.persistence.jdbc.api.RepositoryDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.TerraformRegistryDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.AssetBlobRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.AssetRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.ComponentRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.RepositoryRecord;
import com.github.klboke.kkrepo.server.management.NexusAssetIdCodec.InvalidAssetIdException;
import com.github.klboke.kkrepo.server.management.NexusAssetIdCodec.InvalidContinuationTokenException;
import com.github.klboke.kkrepo.server.management.NexusAssetManagementService.AssetPage;
import com.github.klboke.kkrepo.server.management.NexusAssetManagementService.InvalidSearchRequestException;
import com.github.klboke.kkrepo.server.management.NexusAssetManagementService.SearchAssetView;
import com.github.klboke.kkrepo.server.management.NexusComponentSearchService.ComponentPage;
import com.github.klboke.kkrepo.server.management.NexusComponentSearchService.ComponentView;
import com.github.klboke.kkrepo.server.management.NexusComponentSearchService.SearchCriteria;
import com.github.klboke.kkrepo.server.raw.RawHostedService;
import com.github.klboke.kkrepo.server.catalog.RepositoryCatalogCache;
import com.github.klboke.kkrepo.server.catalog.RepositoryCatalogCache.RepositoryCatalog;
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
  private int assetRowsLoaded;
  private int blobRowsLoaded;
  private int documentsExamined;

  private final AnsibleGalaxyRegistryDao galaxy = mock(AnsibleGalaxyRegistryDao.class);
  private final TerraformRegistryDao terraform = mock(TerraformRegistryDao.class);
  private ComponentDao componentDao;
  private AssetDao assetDao;
  private RepositoryDao repositoryDao;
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
    repositoryDao = mock(RepositoryDao.class);
    NexusComponentSearchBackend backend = new NexusComponentSearchBackend(componentDao, assetDao);
    NexusAssetManagementService assetService = new NexusAssetManagementService(
        repositoryDao, assetDao, componentDao, mock(BlobStoreDao.class),
        mock(RepositoryRuntimeRegistry.class), mock(RawHostedService.class), authorizer, codec,
        forwarded, backend);
    service = new NexusComponentSearchService(catalog, backend, authorizer, codec, assetService,
        new NexusSearchPublications(galaxy, terraform));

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
    // Like MySQL, decides keywords made of short words on the documents, up to the given budget.
    when(componentDao.listSearchPage(anyLong(), any(), any(), anyLong(), anyInt(), anyInt()))
        .thenAnswer(invocation -> {
          long repositoryId = invocation.getArgument(0);
          RepositoryFormat format = invocation.getArgument(1);
          ComponentSearchFilter filter = invocation.getArgument(2);
          long after = invocation.getArgument(3);
          int limit = invocation.getArgument(4);
          int maxExamined = invocation.getArgument(5);
          assertTrue(maxExamined > 0);
          List<ComponentRecord> documents = components.stream()
              .filter(component -> component.repositoryId() == repositoryId
                  && component.format() == format
                  && component.id() > after)
              .sorted(Comparator.comparingLong(ComponentRecord::id))
              .toList();
          if (filter.keyword() == null
              || filter.keyword().words().stream().anyMatch(word -> word.text().length() > 2)) {
            return SearchPage.narrowed(documents.stream().filter(filter::matches).limit(limit).toList(), limit, 0);
          }
          List<ComponentRecord> found = new ArrayList<>();
          int examined = 0;
          while (examined < Math.min(maxExamined, documents.size()) && found.size() < limit) {
            ComponentRecord document = documents.get(examined++);
            if (filter.matches(document)) {
              found.add(document);
            }
          }
          documentsExamined += examined;
          return new SearchPage(found, found.size() == limit || examined == maxExamined
              ? documents.get(examined - 1).id() : null, examined);
        });
    when(assetDao.listAssetsByComponents(any())).thenAnswer(invocation -> {
      Set<Long> ids = new HashSet<>(invocation.<Collection<Long>>getArgument(0));
      return assets.stream().filter(asset -> ids.contains(asset.componentId())).toList();
    });
    when(assetDao.listAssetPageByComponents(any(), anyLong(), anyInt())).thenAnswer(invocation -> {
      List<Long> ids = invocation.<Collection<Long>>getArgument(0).stream().sorted().toList();
      long after = invocation.getArgument(1);
      List<AssetRecord> page = assets.stream()
          .filter(asset -> ids.contains(asset.componentId()))
          .filter(asset -> !ids.getFirst().equals(asset.componentId()) || asset.id() > after)
          .sorted(Comparator.comparing(AssetRecord::componentId).thenComparing(AssetRecord::id))
          .limit(invocation.<Integer>getArgument(2))
          .toList();
      assetRowsLoaded += page.size();
      return page;
    });
    when(assetDao.findBlobsByIds(any())).thenAnswer(invocation -> {
      blobRowsLoaded += invocation.<Collection<Long>>getArgument(0).size();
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
  void onlyTheReadyCollectionArchiveIsSearchableAndItsPublicPathMustBeBrowsable() {
    var repo = repository(3, "collections", RepositoryFormat.ANSIBLEGALAXY, RepositoryType.HOSTED);
    repositories.add(repo);
    long id = component(repo, "demo", "tools", "1.0.0");
    String filename = "demo-tools-1.0.0.tar.gz";
    String base = "api/v3/plugin/ansible/content/published/collections/artifacts/";
    long archive = nextAssetId;
    asset(repo, id, base + filename);
    asset(repo, id, base + "demo-tools-0.9.0.tar.gz");
    asset(repo, id, ".ansible/staging/job/" + filename);
    long unready = component(repo, "demo", "pending", "1.0.0");
    asset(repo, unready, base + "demo-pending-1.0.0.tar.gz");
    when(galaxy.publishedArtifacts(List.of(id, unready))).thenReturn(Map.of(
        id, new AnsibleGalaxyRegistryDao.ArtifactRef(1, repo.id(), archive, "demo", "tools",
            "1.0.0", filename, "sha256", 1)));

    var filter = criteria(null, "ansiblegalaxy", null, null, null);
    assertSearchPaths(filter, List.of(base + filename));
    modes.put(repo.id(), RepositoryAccessMode.CONTENT_SELECTOR);
    selectorAllows = path -> false;
    assertSearchPaths(filter, List.of());
    verifyNoInteractions(terraform);
  }

  @Test
  void providerUsesCurrentPlatformDownloadsAndSharedMetadataOnlyOnce() {
    var repo = repository(3, "providers", RepositoryFormat.TERRAFORM, RepositoryType.HOSTED);
    repositories.add(repo);
    long id = nextComponentId++;
    components.add(new ComponentRecord(id, repo.id(), repo.format(), "demo", "fixture", "1.0.0",
        "terraform-provider", null, Map.of(), Instant.EPOCH));
    String base = "v1/providers/demo/fixture/1.0.0/";
    String amd = base + "package/linux/amd64.zip";
    String arm = base + "package/linux/arm64.zip";
    String sums = base + "metadata-r2/fixture_SHA256SUMS";
    long amdId = nextAssetId;
    asset(repo, id, amd);
    long armId = nextAssetId;
    asset(repo, id, arm);
    asset(repo, id, base + "metadata-r1/fixture_SHA256SUMS");
    asset(repo, id, base + "package/linux/staging.zip");
    asset(repo, id, ".terraform/route");
    asset(repo, id, sums);
    asset(repo, id, sums + ".sig");
    when(terraform.publishedPlatforms(List.of(id))).thenReturn(List.of(
        new TerraformRegistryDao.PublishedPlatform(id, repo.id(), amdId, amd, "linux", "amd64",
            "amd64.zip", sums, sums + ".sig"),
        new TerraformRegistryDao.PublishedPlatform(id, repo.id(), armId, arm, "linux", "arm64",
            "arm64.zip", sums, sums + ".sig")));

    String first = base + "download/linux/amd64/";
    String second = base + "download/linux/arm64/";
    var filter = criteria(null, "terraform", null, "fixture", null);
    assertSearchPaths(filter, List.of(first + "amd64.zip", second + "arm64.zip",
        first + "SHA256SUMS", first + "SHA256SUMS.sig"));
    modes.put(repo.id(), RepositoryAccessMode.CONTENT_SELECTOR);
    selectorAllows = path -> path.startsWith(second);
    assertSearchPaths(filter, List.of(second + "arm64.zip", second + "SHA256SUMS", second + "SHA256SUMS.sig"));
    when(terraform.publishedPlatforms(List.of(id))).thenReturn(List.of());
    assertSearchPaths(filter, List.of());
    verifyNoInteractions(galaxy);
  }

  private void assertSearchPaths(SearchCriteria filter, List<String> expected) {
    var components = service.search(filter, null, request).items();
    assertEquals(expected.isEmpty() ? 0 : 1, components.size());
    var files = components.stream().flatMap(component -> component.assets().stream()).toList();
    assertEquals(expected, files.stream().map(SearchAssetView::path).toList());
    assertEquals(files, service.searchAssets(filter, null, request).items());
    for (SearchAssetView file : files) {
      assertTrue(file.downloadUrl().endsWith("/" + file.path()), file.downloadUrl());
    }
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
        first.assets().stream().map(SearchAssetView::path).toList());
    assertEquals(
        "https://packages.example.test/repository/maven-releases/com/acme/lib0/1.0/lib0-1.0.jar",
        first.assets().getFirst().downloadUrl());
    verify(authorizer, never()).repositoryActionAllowed(any(), any(), anyString(), any());
  }

  /** 51 snapshot components of 1,300 assets each: the 51st only decides that a page follows. */
  @Test
  void largeComponentsAreReadForTheirOwnPageOnlyAndReturnedExactlyOnce() {
    RepositoryRecord snapshots = repository(4, "maven-snapshots", RepositoryFormat.MAVEN2, RepositoryType.HOSTED);
    repositories.add(snapshots);
    List<Long> expected = new ArrayList<>();
    for (int index = 0; index <= NexusComponentSearchService.PAGE_SIZE; index++) {
      long id = component(snapshots, "com.acme", "bulk" + index, "1.0-SNAPSHOT");
      for (int asset = 0; asset < 1_300; asset++) {
        asset(snapshots, id, "com/acme/bulk" + index + "/1.0-SNAPSHOT/bulk" + index + "-" + asset + ".jar");
      }
      expected.add(id);
    }
    SearchCriteria bulk = criteria("maven-snapshots", null, null, "bulk*", null);

    ComponentPage first = service.search(bulk, null, request);

    assertEquals(expected.subList(0, 50), ids(first));
    assertEquals(50 * 1_300, first.items().stream().mapToInt(item -> item.assets().size()).sum());
    assertNotNull(first.continuationToken());
    verify(assetDao).listAssetsByComponents(expected.subList(0, 50));
    long firstLookaheadBlob = assets.get(50 * 1_300).assetBlobId();
    verify(assetDao).findBlobsByIds(argThat(
        ids -> ids.size() == 50 * 1_300 && ids.stream().allMatch(id -> id < firstLookaheadBlob)));

    ComponentPage second = service.search(bulk, first.continuationToken(), request);

    assertEquals(expected.subList(50, 51), ids(second));
    assertEquals(1_300, second.items().getFirst().assets().size());
    assertNull(second.continuationToken());
  }

  @Test
  void blobMetadataIsReadForVisibleAssetsOnly() {
    RepositoryRecord releases = repository(3, "maven-releases", RepositoryFormat.MAVEN2, RepositoryType.HOSTED);
    repositories.add(releases);
    modes.put(3L, RepositoryAccessMode.CONTENT_SELECTOR);
    selectorAllows = path -> path.endsWith(".pom");
    componentWithAssets(releases, "com.acme", "tool", "1.0");
    long visibleBlob = assets.getLast().assetBlobId();

    assertEquals("sha1-" + visibleBlob, service.search(query("tool"), null, request)
        .items().getFirst().assets().getFirst().checksum().get("sha1"));
    assertEquals(1, service.searchAssets(query("tool"), null, request).items().size());
    verify(assetDao, org.mockito.Mockito.times(2)).findBlobsByIds(List.of(visibleBlob));
    verify(assetDao, org.mockito.Mockito.times(2)).findBlobsByIds(any());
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
    verify(componentDao).listSearchPage(
        3L, RepositoryFormat.MAVEN2, ComponentSearchFilter.exact(null, "tool", null), 0L, 51,
        NexusComponentSearchService.MAX_EXAMINED_DOCUMENTS);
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
  void aFormerNameSearchesTheRenamedRepository() {
    RepositoryRecord releases = repository(3, "maven-releases", RepositoryFormat.MAVEN2, RepositoryType.HOSTED);
    repositories.add(releases);
    long tool = componentWithAssets(releases, "com.acme", "tool", "1.0");
    assertEquals(List.of(), service.search(criteria("former", null, null, null, null), null, request).items());
    service.setRepositories(repositoryDao);
    when(repositoryDao.findByAlias("former")).thenReturn(java.util.Optional.of(releases));
    ComponentPage page = service.search(criteria("former", null, null, null, null), null, request);
    assertEquals(List.of(tool), ids(page));
    assertEquals("maven-releases", page.items().getFirst().repository());
    assertEquals(List.of(), service.search(criteria("unknown", null, null, null, null), null, request).items());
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
            .map(SearchAssetView::path).toList());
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

  /** A short word that no index narrows, whose matches are behind more documents than one budget. */
  @Test
  void unindexedKeywordPagesResumeAfterTheLastExaminedDocument() {
    int budget = NexusComponentSearchService.MAX_EXAMINED_DOCUMENTS;
    RepositoryRecord releases = repository(3, "maven-releases", RepositoryFormat.MAVEN2, RepositoryType.HOSTED);
    RepositoryRecord central = repository(8, "maven-central", RepositoryFormat.MAVEN2, RepositoryType.PROXY);
    repositories.addAll(List.of(releases, central));
    List<Long> expected = new ArrayList<>(List.of(componentWithAssets(releases, "com.acme", "go", "1.0")));
    for (int index = 1; index < budget; index++) {
      component(releases, "com.acme", "lib" + index, "1.0");
    }
    expected.add(componentWithAssets(releases, "com.acme", "go", "2.0"));
    for (int index = 0; index < budget; index++) {
      component(central, "com.acme", "dep" + index, "1.0");
    }
    for (int index = 0; index < 120; index++) {
      expected.add(componentWithAssets(central, "com.acme", "go", "3." + index));
    }

    ComponentPage first = service.search(query("go"), null, request);

    assertEquals(expected.subList(0, 1), ids(first));
    var token = codec.decodeComponentContinuation(first.continuationToken());
    assertEquals(3L, token.repositoryId());
    assertEquals(components.get(budget - 1).id(), token.lastComponentId());
    AssetPage firstAssets = service.searchAssets(query("go"), null, request);
    assertEquals(List.of("com/acme/go/1.0/go-1.0.jar", "com/acme/go/1.0/go-1.0.pom"), paths(firstAssets));
    assertEquals(components.get(budget).id(),
        codec.decodeAssetSearchContinuation(firstAssets.continuationToken()).componentId());

    // Page two ends in the second repository: its budget also counts the rest of the first one.
    assertEquals(List.of(1, 1, 50, 50, 20), crawlWithinDocumentBudget(query("go"), expected));
  }

  @Test
  void fullPageResumesAfterTheDocumentsReadBehindItsLastComponent() {
    RepositoryRecord releases = repository(3, "maven-releases", RepositoryFormat.MAVEN2, RepositoryType.HOSTED);
    repositories.add(releases);
    for (int index = 0; index < NexusComponentSearchService.MAX_EXAMINED_DOCUMENTS + 1; index++) {
      if (index < NexusComponentSearchService.PAGE_SIZE) {
        componentWithAssets(releases, "com.acme", "go", "1." + index);
      } else {
        component(releases, "com.acme", "lib" + index, "1.0");
      }
    }

    ComponentPage first = service.search(query("go"), null, request);

    assertEquals(NexusComponentSearchService.PAGE_SIZE, first.items().size());
    assertEquals(List.of(), service.search(query("go"), first.continuationToken(), request).items());
    assertEquals(components.size(), documentsExamined);
  }

  @Test
  void unindexedKeywordWithoutAMatchReadsEveryDocumentOnceAndEnds() {
    int repositoryCount = 120;
    int documents = 1_000;
    for (int index = 1; index <= repositoryCount; index++) {
      RepositoryRecord repository =
          repository(index, "maven-" + index, RepositoryFormat.MAVEN2, RepositoryType.HOSTED);
      repositories.add(repository);
      for (int document = 0; document < documents; document++) {
        component(repository, "com.acme", "lib" + document, "1.0");
      }
    }

    assertEquals(List.of(0, 0, 0), crawlWithinDocumentBudget(query("zz"), List.of()));
    // Both endpoints walked every document once.
    assertEquals(2 * repositoryCount * documents, documentsExamined);
    // The version is decided after the documents are read, so it does not make a request cheaper.
    assertEquals(List.of(0, 0, 0), crawlWithinDocumentBudget(
        new SearchCriteria(null, null, null, null, "9.9", "1.0"), List.of()));
  }

  @Test
  void unindexedKeywordHiddenByPermissionsStaysWithinOneDocumentBudget() {
    RepositoryRecord releases = repository(3, "maven-releases", RepositoryFormat.MAVEN2, RepositoryType.HOSTED);
    repositories.add(releases);
    modes.put(3L, RepositoryAccessMode.CONTENT_SELECTOR);
    selectorAllows = path -> path.startsWith("com/acme/");
    // Each batch of 50 hidden components costs thousands of documents.
    for (int index = 0; index < NexusComponentSearchService.MAX_EXAMINED_DOCUMENTS + 10_000; index++) {
      if (index % 100 == 0) {
        componentWithAssets(releases, "com.secret", "go", "1." + index);
      } else {
        component(releases, "com.secret", "lib" + index, "1.0");
      }
    }
    long visible = componentWithAssets(releases, "com.acme", "go", "1.0");

    assertEquals(List.of(0, 1), crawlWithinDocumentBudget(query("go"), List.of(visible)));
  }

  /** Crawls both endpoints to the end, compares them with the expected components and returns the page sizes. */
  private List<Integer> crawlWithinDocumentBudget(SearchCriteria criteria, List<Long> expected) {
    List<String> walked = new ArrayList<>();
    List<Integer> sizes = new ArrayList<>();
    String token = null;
    do {
      int before = documentsExamined;
      ComponentPage page = service.search(criteria, token, request);
      assertTrue(documentsExamined - before <= NexusComponentSearchService.MAX_EXAMINED_DOCUMENTS);
      page.items().stream().map(ComponentView::id).forEach(walked::add);
      sizes.add(page.items().size());
      token = page.continuationToken();
    } while (token != null && sizes.size() < 20);
    assertNull(token);
    Map<Long, String> names = new HashMap<>();
    repositories.forEach(repository -> names.put(repository.id(), repository.name()));
    assertEquals(components.stream()
        .filter(component -> expected.contains(component.id()))
        .map(component -> codec.encodeComponentId(names.get(component.repositoryId()), component.id()))
        .toList(), walked);

    List<String> paths = new ArrayList<>();
    int pages = 0;
    do {
      int before = documentsExamined;
      AssetPage page = service.searchAssets(criteria, token, request);
      assertTrue(documentsExamined - before <= NexusComponentSearchService.MAX_EXAMINED_DOCUMENTS);
      paths.addAll(paths(page));
      token = page.continuationToken();
    } while (token != null && ++pages < 20);
    assertNull(token);
    assertEquals(
        assets.stream().filter(asset -> expected.contains(asset.componentId())).map(AssetRecord::path).toList(),
        paths);
    return sizes;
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
  void invalidTokensAndUnsupportedWildcardsAreRejectedAfterTheSearchPermission() {
    repositories.add(repository(3, "maven-releases", RepositoryFormat.MAVEN2, RepositoryType.HOSTED));

    assertThrows(InvalidContinuationTokenException.class, () -> service.search(
        criteria(null, null, null, null, null), "not-a-token", request));
    assertThrows(InvalidContinuationTokenException.class, () -> service.search(
        criteria(null, null, null, null, null), codec.encodeContinuation(3L, 10L), request));
    for (SearchCriteria unsupported : List.of(
        criteria(null, "maven2", null, "to*ol", null),
        criteria(null, "maven2", null, "tool?", null),
        criteria(null, "maven2", "*acme", null, null),
        query("acme widget"),
        query("acme?"),
        query("*acme"),
        query("ac*me"),
        query("acme**"),
        query("com.acme:tool:1.0:jar"))) {
      assertThrows(InvalidSearchRequestException.class, () -> service.search(unsupported, null, request),
          unsupported.toString());
    }
    verifyNoInteractions(componentDao);

    doThrow(new ResponseStatusException(HttpStatus.FORBIDDEN)).when(authorizer).requireSearch(request);
    assertThrows(ResponseStatusException.class, () -> service.search(
        criteria(null, null, null, null, null), "not-a-token", request));
    verifyNoInteractions(componentDao);
  }

  @Test
  void keywordWordsMatchWordsOfNamesGroupsAndRawPathsWhateverTheSeparator() {
    RepositoryRecord releases = repository(3, "maven-releases", RepositoryFormat.MAVEN2, RepositoryType.HOSTED);
    RepositoryRecord files = repository(4, "raw-files", RepositoryFormat.RAW, RepositoryType.HOSTED);
    repositories.addAll(List.of(releases, files));
    long exact = componentWithAssets(releases, "com.acme", "acme-widget-lib", "1.0");
    long mixedCase = componentWithAssets(releases, "com.acme", "Acme-WIDGET-Lib", "2.0");
    long plugin = componentWithAssets(releases, "com.acme", "acme-widget-lib-plugin", "1.0");
    long byGroup = componentWithAssets(releases, "Acme-Widget-Lib", "other", "1.0");
    componentWithAssets(releases, "org.example", "unrelated", "1.0");
    long rawFile = rawComponent(files, "acme-widget-lib/1.2.3/acme-widget-lib-1.2.3.zip");
    long rawDocs = rawComponent(files, "docs/acme-widget-lib/readme.txt");
    long rawRelease = rawComponent(files, "com/acme/release/widget/0.5.0/widget-0.5.0-linux-x86_64.tar.gz");
    List<Long> all = List.of(exact, mixedCase, plugin, byGroup, rawFile, rawDocs);

    // Nexus matches the words of the keyword, so the separator and the case do not matter and a
    // longer name holding the same words is a match too: clients filter the superset.
    assertEquals(all, ids(service.search(query("acme-widget-lib"), null, request)));
    assertEquals(all, ids(service.search(query("ACME_WIDGET_LIB"), null, request)));
    assertEquals(all, ids(service.search(query("Acme.Widget.Lib*"), null, request)));
    assertEquals(List.of(plugin), ids(service.search(query("plugin"), null, request)));
    assertEquals(List.of(), ids(service.search(query("plug"), null, request)));
    assertEquals(List.of(plugin), ids(service.search(query("plug*"), null, request)));
    assertEquals(List.of(rawFile, rawDocs, rawRelease), ids(service.search(
        new SearchCriteria(null, "raw", null, null, null, "widget*"), null, request)));
    assertEquals(List.of(rawDocs), ids(service.search(query("readme"), null, request)));
    assertEquals(List.of(exact, mixedCase, plugin), ids(service.search(
        new SearchCriteria(null, null, "com.acme", null, null, "acme*"), null, request)));
    assertEquals(List.of(), ids(service.search(query("---"), null, request)));
    assertEquals(List.of(exact), ids(service.search(query("com.acme:acme-widget-lib:1.0"), null, request)));
    assertEquals(List.of(exact, plugin), ids(service.search(
        new SearchCriteria(null, null, "com.*", "acme-*", "1.0", null), null, request)));
    assertEquals(List.of(), ids(service.search(
        new SearchCriteria(null, null, null, "other", null, "com.acme:acme-widget-lib"), null, request)));
    assertEquals(8, ids(service.search(query("*"), null, request)).size());
  }

  /**
   * A documentation viewer reads at most ten pages of {@code q=<product>} over every repository and
   * format: the matches must come first even behind many unrelated components.
   */
  @Test
  void sparseKeywordOverAllRepositoriesReturnsItsMatchesOnTheFirstPage() {
    RepositoryRecord snapshots = repository(2, "maven-snapshots", RepositoryFormat.MAVEN2, RepositoryType.HOSTED);
    RepositoryRecord releases = repository(3, "maven-releases", RepositoryFormat.MAVEN2, RepositoryType.HOSTED);
    RepositoryRecord files = repository(4, "raw-files", RepositoryFormat.RAW, RepositoryType.HOSTED);
    RepositoryRecord npm = repository(5, "npm-hosted", RepositoryFormat.NPM, RepositoryType.HOSTED);
    repositories.addAll(List.of(snapshots, releases, files, npm));
    for (int index = 0; index < 600; index++) {
      componentWithAssets(index % 2 == 0 ? snapshots : releases, "com.acme", "lib" + index, "1.0");
      rawComponent(files, "other/" + index + "/file.zip");
    }
    long snapshot = componentWithAssets(snapshots, "com.acme", "acme-widget-lib", "3.0-SNAPSHOT");
    List<Long> released = new ArrayList<>();
    for (String version : List.of("1.0", "1.1", "2.0")) {
      released.add(componentWithAssets(releases, "com.acme", "acme-widget-lib", version));
    }
    long mixedCase = componentWithAssets(releases, "com.acme", "Acme-Widget-Lib", "2.1");
    long plugin = componentWithAssets(releases, "com.acme", "acme-widget-lib-plugin", "1.0");
    long rawFile = rawComponent(files, "acme-widget-lib/1.2.3/acme-widget-lib-1.2.3.zip");
    componentWithAssets(npm, null, "unrelated", "1.0.0");

    ComponentPage page = service.search(query("acme-widget-lib"), null, request);

    List<Long> expected = new ArrayList<>(List.of(snapshot));
    expected.addAll(released);
    expected.addAll(List.of(mixedCase, plugin, rawFile));
    assertEquals(expected, ids(page));
    assertNull(page.continuationToken());
    ComponentView raw = page.items().getLast();
    assertEquals("raw-files", raw.repository());
    assertEquals("raw", raw.format());
    assertEquals("acme-widget-lib/1.2.3/acme-widget-lib-1.2.3.zip", raw.name());
  }

  @Test
  void assetsUseTheNexusSearchAssetShape() throws Exception {
    RepositoryRecord releases = repository(3, "maven-releases", RepositoryFormat.MAVEN2, RepositoryType.HOSTED);
    repositories.add(releases);
    componentWithAssets(releases, "com.acme", "tool", "1.0");
    ObjectMapper mapper = new ObjectMapper().findAndRegisterModules()
        .disable(com.fasterxml.jackson.databind.SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);

    var tree = mapper.readTree(mapper.writeValueAsString(service.search(query("tool"), null, request)));

    var asset = tree.path("items").get(0).path("assets").get(0);
    List<String> keys = new ArrayList<>();
    asset.fieldNames().forEachRemaining(keys::add);
    assertEquals(List.of("downloadUrl", "path", "id", "repository", "format", "checksum", "contentType",
        "lastModified", "lastDownloaded", "uploader", "uploaderIp", "fileSize", "blobCreated", "maven2"), keys);
    assertEquals(4, asset.path("fileSize").asLong());
    assertEquals("application/java-archive", asset.path("contentType").asText());
    assertEquals("1970-01-01T00:00:00Z", asset.path("lastModified").asText());
    assertTrue(asset.path("lastDownloaded").isNull());
    assertEquals("uploader", asset.path("uploader").asText());
    assertEquals("127.0.0.1", asset.path("uploaderIp").asText());
    assertEquals("sha1-1001", asset.path("checksum").path("sha1").asText());
    assertEquals("tool", asset.path("maven2").path("artifactId").asText());
    assertEquals("jar", asset.path("maven2").path("extension").asText());
  }

  /** The asset lookups of a documentation viewer, each over many unrelated components first. */
  @Test
  void filteredAssetSearchServesTheViewerCallsOnTheirFirstPage() {
    RepositoryRecord snapshots = repository(2, "maven-snapshots", RepositoryFormat.MAVEN2, RepositoryType.HOSTED);
    RepositoryRecord releases = repository(3, "maven-releases", RepositoryFormat.MAVEN2, RepositoryType.HOSTED);
    RepositoryRecord files = repository(4, "raw-files", RepositoryFormat.RAW, RepositoryType.HOSTED);
    RepositoryRecord pypi = repository(5, "pypi-hosted", RepositoryFormat.PYPI, RepositoryType.HOSTED);
    repositories.addAll(List.of(snapshots, releases, files, pypi));
    for (int index = 0; index < 600; index++) {
      componentWithAssets(index % 2 == 0 ? snapshots : releases, "com.acme", "lib" + index, "2.0");
      rawComponent(files, "other/2.0/" + index + ".zip");
    }
    long snapshot = componentWithAssets(snapshots, "com.acme", "acme-widget-lib", "2.0-SNAPSHOT");
    long first = componentWithAssets(releases, "com.acme", "acme-widget-lib", "1.0");
    long second = componentWithAssets(releases, "com.acme", "acme-widget-lib", "2.0");
    long plugin = componentWithAssets(releases, "com.acme", "acme-widget-lib-plugin", "2.0.1");
    long later = componentWithAssets(releases, "com.acme", "acme-widget-lib", "20.0");
    rawComponent(files, "com/acme/release/widget/0.5.0/widget-0.5.0-linux-x86_64.tar.gz");
    rawComponent(files, "com/acme/release/widget/maven-metadata.xml");
    rawComponent(files, "docs/other/readme.txt");
    long sdist = component(pypi, null, "acme-widget-lib", "3.0.0");
    asset(pypi, sdist, "packages/acme-widget-lib/3.0.0/acme_widget_lib-3.0.0.tar.gz");

    // The product name with underscores finds the hyphen-named package next to the Maven artifacts.
    assertEquals(List.of(snapshot, first, second, plugin, later, sdist),
        ids(service.search(query("acme_widget_lib"), null, request)));

    AssetPage releaseAssets = service.searchAssets(
        new SearchCriteria("maven-releases", null, null, null, "2.0", "acme-widget-lib"), null, request);
    assertEquals(List.of(
            "com/acme/acme-widget-lib/2.0/acme-widget-lib-2.0.jar",
            "com/acme/acme-widget-lib/2.0/acme-widget-lib-2.0.pom"),
        paths(releaseAssets));
    assertNull(releaseAssets.continuationToken());
    SearchAssetView jar = releaseAssets.items().getFirst();
    assertEquals("https://packages.example.test/repository/maven-releases/com/acme/acme-widget-lib/2.0/"
        + "acme-widget-lib-2.0.jar", jar.downloadUrl());
    assertEquals(4L, jar.fileSize());
    assertEquals("maven2", jar.format());

    AssetPage versionPrefix = service.searchAssets(
        new SearchCriteria(null, null, null, null, "2.0*", "acme-widget-lib*"), null, request);
    assertEquals(List.of(
            "com/acme/acme-widget-lib/2.0-SNAPSHOT/acme-widget-lib-2.0-SNAPSHOT.jar",
            "com/acme/acme-widget-lib/2.0-SNAPSHOT/acme-widget-lib-2.0-SNAPSHOT.pom",
            "com/acme/acme-widget-lib/2.0/acme-widget-lib-2.0.jar",
            "com/acme/acme-widget-lib/2.0/acme-widget-lib-2.0.pom",
            "com/acme/acme-widget-lib-plugin/2.0.1/acme-widget-lib-plugin-2.0.1.jar",
            "com/acme/acme-widget-lib-plugin/2.0.1/acme-widget-lib-plugin-2.0.1.pom"),
        paths(versionPrefix));
    assertNull(versionPrefix.continuationToken());

    // A raw component's name is its path, so a word of the path finds it.
    AssetPage rawFiles = service.searchAssets(
        new SearchCriteria(null, "raw", null, null, null, "widget*"), null, request);
    assertEquals(List.of(
            "com/acme/release/widget/0.5.0/widget-0.5.0-linux-x86_64.tar.gz",
            "com/acme/release/widget/maven-metadata.xml"),
        paths(rawFiles));
    assertTrue(rawFiles.items().stream().allMatch(item -> item.repository().equals("raw-files")));
    assertNull(rawFiles.continuationToken());

    assertEquals(List.of("packages/acme-widget-lib/3.0.0/acme_widget_lib-3.0.0.tar.gz"), paths(
        service.searchAssets(new SearchCriteria(null, "pypi", null, null, null, "acme_widget_lib"), null, request)));
  }

  @Test
  void filteredAssetSearchResumesInsideAComponentWithoutRepeatingAssets() {
    RepositoryRecord releases = repository(3, "maven-releases", RepositoryFormat.MAVEN2, RepositoryType.HOSTED);
    RepositoryRecord central = repository(8, "maven-central", RepositoryFormat.MAVEN2, RepositoryType.PROXY);
    repositories.addAll(List.of(releases, central));
    List<String> inserted = new ArrayList<>();
    for (RepositoryRecord repository : List.of(central, releases)) {
      for (int index = 0; index < 10; index++) {
        long id = component(repository, "com.acme", "tool", repository.name() + "-" + index);
        for (String extension : List.of("jar", "pom", "module")) {
          String path = "com/acme/tool/" + index + "/tool-" + repository.name() + "." + extension;
          asset(repository, id, path);
          inserted.add(path);
        }
      }
    }
    // Repositories are read in id order, releases (3) before maven-central (8); the first page
    // ends on the second asset of a component.
    List<String> expected = new ArrayList<>(inserted.subList(30, 60));
    expected.addAll(inserted.subList(0, 30));

    List<String> walked = new ArrayList<>();
    List<Integer> sizes = new ArrayList<>();
    String token = null;
    do {
      AssetPage page = service.searchAssets(
          new SearchCriteria(null, "maven2", "com.acme", "tool", null, null), token, request);
      walked.addAll(paths(page));
      sizes.add(page.items().size());
      token = page.continuationToken();
    } while (token != null && sizes.size() < 5);

    assertEquals(List.of(50, 10), sizes);
    assertEquals(expected, walked);
    assertThrows(InvalidContinuationTokenException.class, () -> service.searchAssets(
        new SearchCriteria(null, "maven2", null, "tool", null, null),
        codec.encodeComponentContinuation(3L, 1L), request));
  }

  /** Each page reads its own rows only, also while a crawl stays inside one large component. */
  @Test
  void filteredAssetCrawlOfALargeComponentLoadsEveryRowOnce() {
    RepositoryRecord snapshots = repository(4, "maven-snapshots", RepositoryFormat.MAVEN2, RepositoryType.HOSTED);
    RepositoryRecord central = repository(8, "maven-central", RepositoryFormat.MAVEN2, RepositoryType.PROXY);
    repositories.addAll(List.of(snapshots, central));
    // Component ids of the second repository are lower than those of the first one.
    long proxied = component(central, "com.acme", "tool", "0.9");
    long large = component(snapshots, "com.acme", "tool", "1.0-SNAPSHOT");
    long small = component(snapshots, "com.acme", "tool", "1.1-SNAPSHOT");
    Map<Long, List<String>> paths = new HashMap<>();
    for (int index = 0; index < 5_000; index++) {
      String path = "com/acme/tool/1.0-SNAPSHOT/tool-" + index + ".jar";
      asset(snapshots, large, path);
      paths.computeIfAbsent(large, ignored -> new ArrayList<>()).add(path);
      if (index % 100 == 0) {
        for (long id : List.of(small, proxied)) {
          String other = "com/acme/tool/" + id + "/tool-" + index + ".jar";
          asset(id == small ? snapshots : central, id, other);
          paths.computeIfAbsent(id, ignored -> new ArrayList<>()).add(other);
        }
      }
    }
    List<String> expected = new ArrayList<>(paths.get(large));
    expected.addAll(paths.get(small));
    expected.addAll(paths.get(proxied));

    List<String> walked = new ArrayList<>();
    int pages = 0;
    String token = null;
    do {
      AssetPage page = service.searchAssets(criteria(null, "maven2", null, "tool", null), token, request);
      walked.addAll(paths(page));
      token = page.continuationToken();
      pages++;
    } while (token != null && pages < 200);

    assertEquals(expected, walked);
    assertEquals(102, pages);
    assertEquals(5_100, blobRowsLoaded);
    // One more row per page tells whether another page follows.
    assertTrue(assetRowsLoaded <= 5_100 + pages, "asset rows loaded: " + assetRowsLoaded);
    verify(assetDao, never()).listAssetsByComponents(any());
  }

  @Test
  void hiddenAssetsOfALargeComponentEndThePageWithAResumableToken() {
    RepositoryRecord releases = repository(3, "maven-releases", RepositoryFormat.MAVEN2, RepositoryType.HOSTED);
    repositories.add(releases);
    modes.put(3L, RepositoryAccessMode.CONTENT_SELECTOR);
    selectorAllows = path -> path.endsWith(".pom");
    long id = component(releases, "com.acme", "tool", "1.0");
    asset(releases, id, "com/acme/tool/1.0/first.pom");
    // The last read of a page may exceed the budget by one batch.
    for (int index = 0; index < NexusComponentSearchService.MAX_SCANNED_ASSET_ROWS + 100; index++) {
      asset(releases, id, "com/acme/tool/1.0/tool-" + index + ".jar");
    }
    asset(releases, id, "com/acme/tool/1.0/last.pom");

    AssetPage first = service.searchAssets(query("tool"), null, request);

    assertEquals(List.of("com/acme/tool/1.0/first.pom"), paths(first));
    assertTrue(assetRowsLoaded <= NexusComponentSearchService.MAX_SCANNED_ASSET_ROWS + 51);
    AssetPage second = service.searchAssets(query("tool"), first.continuationToken(), request);
    assertEquals(List.of("com/acme/tool/1.0/last.pom"), paths(second));
    assertNull(second.continuationToken());
    assertEquals(2, blobRowsLoaded);
  }

  @Test
  void assetScanBudgetResumesAfterComponentsWithoutVisibleAssets() {
    RepositoryRecord releases = repository(3, "maven-releases", RepositoryFormat.MAVEN2, RepositoryType.HOSTED);
    repositories.add(releases);
    for (int index = 0; index < NexusComponentSearchService.MAX_SCANNED_ASSET_ROWS + 10; index++) {
      component(releases, "com.acme", "empty" + index, "1.0");
    }
    componentWithAssets(releases, "com.acme", "tool", "1.0");

    AssetPage first = service.searchAssets(criteria(null, "maven2", null, null, null), null, request);

    assertEquals(List.of(), first.items());
    AssetPage second = service.searchAssets(
        criteria(null, "maven2", null, null, null), first.continuationToken(), request);
    assertEquals(List.of("com/acme/tool/1.0/tool-1.0.jar", "com/acme/tool/1.0/tool-1.0.pom"), paths(second));
    assertNull(second.continuationToken());
  }

  @Test
  void repositoryAndExactNameKeepTheOriginalAssetListing() {
    RepositoryRecord releases = repository(3, "maven-releases", RepositoryFormat.MAVEN2, RepositoryType.HOSTED);
    RepositoryRecord group = repository(5, "maven-public", RepositoryFormat.MAVEN2, RepositoryType.GROUP);
    repositories.addAll(List.of(releases, group));
    members.put(5L, List.of("maven-releases"));
    componentWithAssets(releases, "com.acme", "tool", "1.0");
    when(repositoryDao.findByName("maven-releases")).thenReturn(java.util.Optional.of(releases));
    when(assetDao.listAssetWithBlobPageByComponentName(3L, "tool", 0, 51)).thenReturn(List.of());

    assertEquals(List.of(), service.searchAssets(
        new SearchCriteria("maven-releases", null, null, "tool", null, null), null, request).items());
    verify(assetDao).listAssetWithBlobPageByComponentName(3L, "tool", 0, 51);
    verifyNoInteractions(componentDao);

    // A group was rejected by the original listing; it now searches its members.
    assertEquals(List.of("com/acme/tool/1.0/tool-1.0.jar", "com/acme/tool/1.0/tool-1.0.pom"),
        paths(service.searchAssets(new SearchCriteria("maven-public", null, null, "tool", null, null),
            null, request)));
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
    ObjectMapper mapper = new ObjectMapper().findAndRegisterModules()
        .setSerializationInclusion(JsonInclude.Include.NON_NULL);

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

  private long rawComponent(RepositoryRecord repository, String path) {
    int slash = path.lastIndexOf('/');
    long id = component(repository, slash < 0 ? "/" : "/" + path.substring(0, slash), path, null);
    asset(repository, id, path);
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

  private static List<String> paths(AssetPage page) {
    return page.items().stream().map(SearchAssetView::path).toList();
  }

  private List<Long> ids(ComponentPage page) {
    return page.items().stream().map(this::componentId).toList();
  }

  private static SearchCriteria criteria(
      String repository, String format, String group, String name, String version) {
    return new SearchCriteria(repository, format, group, name, version, null);
  }

  private static SearchCriteria query(String q) {
    return new SearchCriteria(null, null, null, null, null, q);
  }

  private static RepositoryRecord repository(
      long id, String name, RepositoryFormat format, RepositoryType type) {
    return new RepositoryRecord(
        id, name, format, type, format.id() + "-" + type.name().toLowerCase(),
        true, 1L, null, null, null, null, "ALLOW", true, Map.of());
  }
}
