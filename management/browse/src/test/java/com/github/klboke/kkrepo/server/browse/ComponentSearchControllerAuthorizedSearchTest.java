package com.github.klboke.kkrepo.server.browse;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.klboke.kkrepo.auth.AccessDecision;
import com.github.klboke.kkrepo.auth.PermissionSubject;
import com.github.klboke.kkrepo.auth.RepositoryPermission;
import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.persistence.jdbc.api.ComponentDao.ComponentSearchCursor;
import com.github.klboke.kkrepo.persistence.jdbc.api.ComponentDao.ComponentSearchRow;
import com.github.klboke.kkrepo.persistence.jdbc.api.ComponentSearchFilter;
import com.github.klboke.kkrepo.persistence.jdbc.api.RRegistryDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.AssetRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.RepositoryRecord;
import com.github.klboke.kkrepo.server.catalog.RepositoryCatalogCache;
import com.github.klboke.kkrepo.server.security.AuthenticatedSubject;
import com.github.klboke.kkrepo.server.security.SecurityAuthenticationService;
import com.github.klboke.kkrepo.server.security.SecurityManagementService;
import com.github.klboke.kkrepo.server.security.SecurityManagementService.RepositoryAccessMode;
import com.github.klboke.kkrepo.server.support.dao.AssetDaoAdapter;
import com.github.klboke.kkrepo.server.support.dao.ComponentDaoAdapter;
import com.github.klboke.kkrepo.server.support.dao.SecurityDaoAdapter;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.http.HttpServletRequest;
import java.lang.reflect.Proxy;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;
import org.junit.jupiter.api.Test;

class ComponentSearchControllerAuthorizedSearchTest {

  @Test
  void dockerTagsAreSearchableThroughAuthorizedGroupWithoutGenericComponents() {
    var components = new StubComponentDao(List.of());
    var security = new RecordingSecurityService(Map.of("docker-public", RepositoryAccessMode.FULL), permission -> true);
    var controller = controller(components, new StubAssetDao(Map.of()), security,
        catalog(List.of(dockerRepository(10L, "docker-hosted", RepositoryType.HOSTED),
            dockerRepository(20L, "docker-public", RepositoryType.GROUP)), Map.of(20L, List.of("docker-hosted"))));
    var docker = mock(com.github.klboke.kkrepo.persistence.jdbc.api.DockerRegistryDao.class);
    controller.setDockerRegistry(docker);
    when(docker.searchTagsByRepositoryIds(org.mockito.ArgumentMatchers.anyList(),
        org.mockito.ArgumentMatchers.eq("app"), org.mockito.ArgumentMatchers.isNull(), org.mockito.ArgumentMatchers.eq(200), org.mockito.ArgumentMatchers.anyMap()))
        .thenReturn(List.of(dockerRow(1L, "team/app")));
    var response = controller.search("app", "docker", 10, request());
    assertEquals(1, response.items().size());
    var item = response.items().getFirst();
    assertEquals("docker-public", item.repository());
    assertEquals("team/app", item.name());
    assertEquals("latest", item.version());
    assertEquals("team/app/manifests/latest", item.browsePath());
    assertEquals("docker-hosted", item.details().get("sourceRepository"));
    assertTrue(components.calls.isEmpty());
  }

  @Test
  void dockerSelectorSearchUsesPullImageIdentityAndPaginatesDeniedResults() {
    var security = new RecordingSecurityService(Map.of("docker-hosted", RepositoryAccessMode.CONTENT_SELECTOR),
        permission -> permission.pathPattern().startsWith("public/"));
    security.candidateFilter = com.github.klboke.kkrepo.persistence.jdbc.api.AssetPathFilter.prefix("public/");
    var controller = controller(new StubComponentDao(List.of()), new StubAssetDao(Map.of()), security,
        catalog(List.of(dockerRepository(10L, "docker-hosted", RepositoryType.HOSTED)), Map.of()));
    var docker = mock(com.github.klboke.kkrepo.persistence.jdbc.api.DockerRegistryDao.class);
    controller.setDockerRegistry(docker);
    List<ComponentSearchRow> denied = java.util.stream.LongStream.range(1, 201)
        .mapToObj(id -> dockerRow(id, "private/app")).toList();
    when(docker.searchTagsByRepositoryIds(org.mockito.ArgumentMatchers.anyList(), org.mockito.ArgumentMatchers.isNull(),
        org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.eq(200), org.mockito.ArgumentMatchers.anyMap()))
        .thenReturn(denied, List.of(dockerRow(201L, "public/app")));
    var response = controller.search(null, "docker", 1, request());
    assertEquals(List.of("public/app"), response.items().stream().map(ComponentSearchController.ComponentSearchItem::name).toList());
    assertFalse(response.truncated());
    org.mockito.Mockito.verify(docker, org.mockito.Mockito.atLeastOnce()).searchTagsByRepositoryIds(
        org.mockito.ArgumentMatchers.anyList(), org.mockito.ArgumentMatchers.isNull(), org.mockito.ArgumentMatchers.any(),
        org.mockito.ArgumentMatchers.eq(200), org.mockito.ArgumentMatchers.eq(Map.of(10L, security.candidateFilter)));
    assertTrue(security.pathPermissions.stream().allMatch(permission -> !permission.pathPattern().startsWith("v2/")));
  }

  @Test
  void dockerSelectorScanIsBoundedAndReportsTruncationWithoutLeakingTags() {
    var security = new RecordingSecurityService(Map.of("docker-hosted", RepositoryAccessMode.CONTENT_SELECTOR),
        permission -> false);
    var controller = controller(new StubComponentDao(List.of()), new StubAssetDao(Map.of()), security,
        catalog(List.of(dockerRepository(10L, "docker-hosted", RepositoryType.HOSTED)), Map.of()));
    var docker = mock(com.github.klboke.kkrepo.persistence.jdbc.api.DockerRegistryDao.class);
    controller.setDockerRegistry(docker);
    List<ComponentSearchRow> denied = java.util.stream.LongStream.range(1, 201)
        .mapToObj(id -> dockerRow(id, "private/app")).toList();
    when(docker.searchTagsByRepositoryIds(org.mockito.ArgumentMatchers.anyList(), org.mockito.ArgumentMatchers.isNull(),
        org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.eq(200), org.mockito.ArgumentMatchers.anyMap())).thenReturn(denied);
    var response = controller.search(null, "docker", 1, request());
    assertTrue(response.items().isEmpty());
    assertTrue(response.truncated());
    org.mockito.Mockito.verify(docker, org.mockito.Mockito.times(5)).searchTagsByRepositoryIds(
        org.mockito.ArgumentMatchers.anyList(), org.mockito.ArgumentMatchers.isNull(),
        org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.eq(200), org.mockito.ArgumentMatchers.anyMap());
  }

  @Test
  void residualDockerSelectorsCanContinueBeyondTheCandidateCap() {
    var security = new RecordingSecurityService(Map.of("docker-hosted", RepositoryAccessMode.CONTENT_SELECTOR),
        permission -> permission.pathPattern().matches("public/.*"));
    var controller = controller(new StubComponentDao(List.of()), new StubAssetDao(Map.of()), security,
        catalog(List.of(dockerRepository(10L, "docker-hosted", RepositoryType.HOSTED)), Map.of()));
    var docker = mock(com.github.klboke.kkrepo.persistence.jdbc.api.DockerRegistryDao.class);
    controller.setDockerRegistry(docker);
    var denied = java.util.stream.LongStream.range(1, 201).mapToObj(id -> dockerRow(id, "private/app")).toList();
    when(docker.searchTagsByRepositoryIds(org.mockito.ArgumentMatchers.anyList(), org.mockito.ArgumentMatchers.isNull(),
        org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.eq(200), org.mockito.ArgumentMatchers.anyMap()))
        .thenReturn(denied, denied, denied, denied, denied, List.of(dockerRow(0L, "public/older")));
    var first = controller.search(null, "docker", 1, request());
    assertTrue(first.items().isEmpty());
    assertTrue(first.dockerCursor() != null);
    var nextRequest = request(Map.of("dockerCursor", first.dockerCursor()));
    var next = controller.search(null, null, 1, nextRequest);
    assertEquals(List.of("public/older"), next.items().stream().map(ComponentSearchController.ComponentSearchItem::name).toList());
    assertEquals(null, next.dockerCursor());
    org.mockito.Mockito.verify(docker, org.mockito.Mockito.atLeastOnce()).searchTagsByRepositoryIds(
        org.mockito.ArgumentMatchers.anyList(), org.mockito.ArgumentMatchers.isNull(),
        org.mockito.ArgumentMatchers.eq(new ComponentSearchCursor(Instant.EPOCH, 200L)),
        org.mockito.ArgumentMatchers.eq(200), org.mockito.ArgumentMatchers.anyMap());
    var invalid = request(Map.of("dockerCursor", "invalid!"));
    org.junit.jupiter.api.Assertions.assertThrows(org.springframework.web.server.ResponseStatusException.class,
        () -> controller.search(null, "docker", 1, invalid));
    org.junit.jupiter.api.Assertions.assertThrows(org.springframework.web.server.ResponseStatusException.class,
        () -> controller.search(null, "maven2", 1, nextRequest));
  }

  private static RepositoryRecord dockerRepository(long id, String name, RepositoryType type) {
    return new RepositoryRecord(id, name, RepositoryFormat.DOCKER, type,
        "docker-" + type.name().toLowerCase(java.util.Locale.ROOT), true, 1L,
        null, null, null, null, "ALLOW", true, Map.of());
  }

  private static ComponentSearchRow dockerRow(long id, String image) {
    return new ComponentSearchRow(id, 10L, "docker-hosted", RepositoryFormat.DOCKER, "", image,
        "latest", "docker-tag", Instant.EPOCH, "v2/" + image + "/manifests/latest");
  }

  @Test
  void selectorOnlySearchAuthorizesRealAssetPathsWithoutLeakingSiblingComponents() {
    StubComponentDao components = new StubComponentDao(List.of(
        row(2L, 10L, "releases", "secret", 2),
        row(1L, 10L, "releases", "public", 1)));
    StubAssetDao assets = new StubAssetDao(Map.of(
        2L, List.of(asset(2L, 10L, "com/acme/private/secret.jar")),
        1L, List.of(asset(1L, 10L, "com/acme/public/app.jar"))));
    RecordingSecurityService security = new RecordingSecurityService(
        Map.of("releases", RepositoryAccessMode.CONTENT_SELECTOR),
        permission -> !permission.pathPattern().contains("/private/"));
    ComponentSearchController controller = controller(
        components, assets, security, catalog(List.of(hosted(10L, "releases")), Map.of()));

    ComponentSearchController.ComponentSearchResponse response = controller.search(
        null, "maven2", 10, request());

    assertEquals(1, response.count());
    assertEquals("public", response.items().getFirst().name());
    assertEquals("com/acme/public/app.jar", response.items().getFirst().browsePath());
    assertEquals(List.of(10L), components.calls.getFirst().repositoryIds());
    assertEquals(1, assets.calls.size());
    assertTrue(security.pathPermissions.stream()
        .anyMatch(permission -> permission.pathPattern().contains("/private/")));
    assertTrue(security.pathPermissions.stream()
        .allMatch(permission -> permission.pathPattern() != null
            && !permission.pathPattern().isBlank()));
  }

  @Test
  void selectorSearchContinuesAfterUnauthorizedFirstPage() {
    List<ComponentSearchRow> rows = new ArrayList<>();
    Map<Long, List<AssetRecord>> assetRows = new LinkedHashMap<>();
    for (long id = 202; id >= 3; id--) {
      rows.add(row(id, 10L, "releases", "private-" + id, id));
      assetRows.put(id, List.of(asset(id, 10L, "private/" + id + ".jar")));
    }
    rows.add(row(2L, 10L, "releases", "public-two", 2));
    rows.add(row(1L, 10L, "releases", "public-one", 1));
    assetRows.put(2L, List.of(asset(2L, 10L, "public/two.jar")));
    assetRows.put(1L, List.of(asset(1L, 10L, "public/one.jar")));
    StubComponentDao components = new StubComponentDao(rows);
    StubAssetDao assets = new StubAssetDao(assetRows);
    RecordingSecurityService security = new RecordingSecurityService(
        Map.of("releases", RepositoryAccessMode.CONTENT_SELECTOR),
        permission -> permission.pathPattern().startsWith("public/"));
    security.candidateFilter = com.github.klboke.kkrepo.persistence.jdbc.api.AssetPathFilter.prefix("public/");
    ComponentSearchController controller = controller(
        components, assets, security, catalog(List.of(hosted(10L, "releases")), Map.of()));

    ComponentSearchController.ComponentSearchResponse response = controller.search(
        null, "maven2", 2, request());

    assertEquals(List.of("public-two", "public-one"), response.items().stream()
        .map(ComponentSearchController.ComponentSearchItem::name)
        .toList());
    assertEquals(2, components.calls.size());
    assertEquals(200, components.calls.getFirst().limit());
    assertEquals(3L, components.calls.getFirst().lastReturnedId());
    assertEquals(3L, components.calls.get(1).after().id());
    assertEquals(2, assets.calls.size());
  }

  @Test
  void fullRepositoryAccessIsPushedIntoSqlAndSkipsAssetAuthorization() {
    StubComponentDao components = new StubComponentDao(List.of(
        row(2L, 20L, "denied", "secret", 2),
        row(1L, 10L, "public", "visible", 1)));
    StubAssetDao assets = new StubAssetDao(Map.of());
    RecordingSecurityService security = new RecordingSecurityService(
        Map.of(
            "public", RepositoryAccessMode.FULL,
            "denied", RepositoryAccessMode.DENIED),
        permission -> false);
    ComponentSearchController controller = controller(
        components,
        assets,
        security,
        catalog(List.of(hosted(10L, "public"), hosted(20L, "denied")), Map.of()));

    ComponentSearchController.ComponentSearchResponse response = controller.search(
        null, "maven2", 10, request());

    assertEquals(List.of("visible"), response.items().stream()
        .map(ComponentSearchController.ComponentSearchItem::name)
        .toList());
    assertEquals(List.of(10L), components.calls.getFirst().repositoryIds());
    assertEquals(List.of(), assets.calls);
    assertEquals(List.of(), security.pathPermissions);
  }

  @Test
  void selectorSearchReportsWhenItsBoundedCandidateScanIsTruncated() {
    List<ComponentSearchRow> rows = new ArrayList<>();
    Map<Long, List<AssetRecord>> assetRows = new LinkedHashMap<>();
    for (long id = 1_001; id >= 1; id--) {
      rows.add(row(id, 10L, "releases", "private-" + id, id));
      assetRows.put(id, List.of(asset(id, 10L, "private/" + id + ".jar")));
    }
    StubComponentDao components = new StubComponentDao(rows);
    StubAssetDao assets = new StubAssetDao(assetRows);
    RecordingSecurityService security = new RecordingSecurityService(
        Map.of("releases", RepositoryAccessMode.CONTENT_SELECTOR),
        permission -> false);
    ComponentSearchController controller = controller(
        components, assets, security, catalog(List.of(hosted(10L, "releases")), Map.of()));

    ComponentSearchController.ComponentSearchResponse response = controller.search(
        null, "maven2", 10, request());

    assertEquals(0, response.count());
    assertTrue(response.truncated());
    assertEquals(5, components.calls.size());
    assertEquals(5, assets.calls.size());
  }

  @Test
  void groupOnlyBrowsePermissionReturnsMemberComponentsThroughGroupName() {
    StubComponentDao components = new StubComponentDao(List.of(
        row(1L, 10L, "member", "visible", 1)));
    StubAssetDao assets = new StubAssetDao(Map.of());
    RecordingSecurityService security = new RecordingSecurityService(
        Map.of(
            "member", RepositoryAccessMode.DENIED,
            "public-group", RepositoryAccessMode.FULL),
        permission -> false);
    ComponentSearchController controller = controller(
        components,
        assets,
        security,
        catalog(
            List.of(hosted(10L, "member"), group(20L, "public-group")),
            Map.of(20L, List.of("member"))));

    ComponentSearchController.ComponentSearchItem item = controller.search(
        null, "maven2", 10, request()).items().getFirst();

    assertEquals("public-group", item.repository());
    assertEquals(List.of(20L, 10L), components.calls.getFirst().repositoryIds());
  }

  @Test
  void searchReturnsEmptyWithoutQueryingWhenNoRepositoryIsAuthorized() {
    StubComponentDao components = new StubComponentDao(List.of(
        row(1L, 10L, "private", "hidden", 1)));
    StubAssetDao assets = new StubAssetDao(Map.of());
    RecordingSecurityService security = new RecordingSecurityService(Map.of(), permission -> false);
    ComponentSearchController controller = controller(
        components, assets, security, catalog(List.of(hosted(10L, "private")), Map.of()));

    ComponentSearchController.ComponentSearchResponse response = controller.search(
        null, "maven2", 10, request());

    assertEquals(0, response.count());
    assertEquals(List.of(), components.calls);
    assertEquals(List.of(), assets.calls);
  }

  @Test
  void selectorSearchStopsCleanlyWhenTheFirstPageIsEmpty() {
    StubComponentDao components = new StubComponentDao(List.of());
    StubAssetDao assets = new StubAssetDao(Map.of());
    RecordingSecurityService security = new RecordingSecurityService(
        Map.of("releases", RepositoryAccessMode.CONTENT_SELECTOR), permission -> false);
    ComponentSearchController controller = controller(
        components, assets, security, catalog(List.of(hosted(10L, "releases")), Map.of()));

    ComponentSearchController.ComponentSearchResponse response = controller.search(
        null, "maven2", 10, request());

    assertEquals(0, response.count());
    assertFalse(response.truncated());
    assertEquals(1, components.calls.size());
    assertEquals(List.of(), assets.calls);
  }

  @Test
  void nestedGroupsIgnoreMissingMembersAndCycles() {
    StubComponentDao components = new StubComponentDao(List.of(
        row(1L, 10L, "member", "visible", 1)));
    StubAssetDao assets = new StubAssetDao(Map.of());
    RecordingSecurityService security = new RecordingSecurityService(
        Map.of(
            "member", RepositoryAccessMode.DENIED,
            "outer", RepositoryAccessMode.FULL,
            "nested", RepositoryAccessMode.DENIED),
        permission -> false);
    ComponentSearchController controller = controller(
        components,
        assets,
        security,
        catalog(
            List.of(
                hosted(10L, "member"),
                group(20L, "outer"),
                group(30L, "nested")),
            Map.of(
                20L, List.of("missing", "nested"),
                30L, List.of("outer", "member"))));

    ComponentSearchController.ComponentSearchItem item = controller.search(
        null, "maven2", 10, request()).items().getFirst();

    assertEquals("outer", item.repository());
    assertEquals(Set.of(10L, 20L, 30L), Set.copyOf(components.calls.getFirst().repositoryIds()));
  }

  @Test
  void rSearchDetailsUseTheDurablePackageProjection() {
    String path = "src/contrib/demo_1.2.3.tar.gz";
    StubComponentDao components = new StubComponentDao(List.of(rRow(path)));
    StubAssetDao assets = new StubAssetDao(Map.of());
    RecordingSecurityService security = new RecordingSecurityService(
        Map.of("cran", RepositoryAccessMode.FULL), permission -> false);
    ComponentSearchController controller = controller(
        components, assets, security, catalog(List.of(rHosted(10L, "cran")), Map.of()));

    assertTrue(controller.search(null, "r", 10, request())
        .items().getFirst().details().isEmpty());

    RRegistryDao r = mock(RRegistryDao.class);
    controller.setRRegistry(r);
    assertTrue(controller.search(null, "r", 10, request())
        .items().getFirst().details().isEmpty());
    when(r.findPackageByPath(10L, path)).thenReturn(Optional.of(rPackage(path)));

    Map<String, Object> details = controller.search(null, "r", 10, request())
        .items().getFirst().details();

    assertEquals("src/contrib", details.get("namespace"));
    assertEquals("demo_1.2.3.tar.gz", details.get("filename"));
    assertEquals("a".repeat(32), details.get("md5"));
    assertEquals("b".repeat(64), details.get("sha256"));
    assertEquals(512L, details.get("size"));
    assertEquals(RRegistryDao.SOURCE_HOSTED, details.get("sourceKind"));
    assertEquals("cran", details.get("sourceRepository"));
    assertEquals("MIT", details.get("License"));
    assertEquals("R (>= 4.3)", details.get("Depends"));
    assertEquals("methods", details.get("Imports"));
    assertEquals("Rcpp", details.get("LinkingTo"));
    assertEquals("testthat", details.get("Suggests"));
    assertEquals("parallel", details.get("Enhances"));
    assertEquals("yes", details.get("NeedsCompilation"));
  }

  @Test
  void legacyResponseConstructorDefaultsTruncationToFalse() {
    ComponentSearchController.ComponentSearchResponse response =
        new ComponentSearchController.ComponentSearchResponse(10, 0, List.of());

    assertFalse(response.truncated());
  }

  @Test
  void coordinatePagesMergeFullAndSelectorRepositoriesWithoutSkippingOrRepeating() {
    List<ComponentSearchRow> rows = new ArrayList<>();
    Map<Long, List<AssetRecord>> assetRows = new LinkedHashMap<>();
    // Two rows share each timestamp, and the hidden ones outnumber one selector scan.
    for (long id = 1; id <= 2_400; id++) {
      boolean full = id % 600 == 0;
      rows.add(row(id, full ? 10L : 20L, full ? "public" : "partial", "component-" + id, id / 2));
      assetRows.put(id, List.of(asset(id, full ? 10L : 20L, (id % 500 == 0 ? "shown/" : "hidden/") + id + ".jar")));
    }
    RecordingSecurityService security = new RecordingSecurityService(
        Map.of("public", RepositoryAccessMode.FULL, "partial", RepositoryAccessMode.CONTENT_SELECTOR),
        permission -> permission.pathPattern().startsWith("shown/"));
    ComponentSearchController controller = controller(new StubComponentDao(rows), new StubAssetDao(assetRows),
        security, catalog(List.of(hosted(10L, "public"), hosted(20L, "partial")), Map.of()));

    List<String> names = new ArrayList<>();
    String token = null;
    int pages = 0;
    do {
      var page = coordinates(controller, "component", null, null, "com.acme", 3, token);
      assertTrue(page.items().size() <= 3);
      names.addAll(page.items().stream().map(ComponentSearchController.ComponentSearchItem::name).toList());
      token = page.continuationToken();
      assertTrue(++pages < 20);
    } while (token != null);

    assertEquals(List.of(2_400, 2_000, 1_800, 1_500, 1_200, 1_000, 600, 500).stream()
        .map(id -> "component-" + id).toList(), names);
  }

  @Test
  void repositoryCoordinateSearchesTheMembersOfAGroupUnderItsPermissions() {
    StubComponentDao components = new StubComponentDao(List.of(
        row(1L, 10L, "member", "grouped", 1), row(2L, 30L, "other", "elsewhere", 2)));
    ComponentSearchController controller = controller(components, new StubAssetDao(Map.of()),
        new RecordingSecurityService(
            Map.of("public-group", RepositoryAccessMode.FULL, "other", RepositoryAccessMode.FULL),
            permission -> false),
        catalog(List.of(hosted(10L, "member"), group(20L, "public-group"), hosted(30L, "other")),
            Map.of(20L, List.of("member"))));

    var grouped = coordinates(controller, null, null, "public-group", null, 10, null);
    assertEquals(List.of("grouped"),
        grouped.items().stream().map(ComponentSearchController.ComponentSearchItem::name).toList());
    assertEquals("public-group", grouped.items().getFirst().repository());
    assertTrue(coordinates(controller, null, null, "member", null, 10, null).items().isEmpty());
    assertTrue(coordinates(controller, null, null, "missing", null, 10, null).items().isEmpty());
  }

  @Test
  void quotedKeywordsMatchWholeWordsWithOrWithoutCoordinates() {
    StubComponentDao components = new StubComponentDao(List.of(row(1L, 10L, "public", "acme-etl", 1)));
    ComponentSearchController controller = controller(components, new StubAssetDao(Map.of()),
        new RecordingSecurityService(Map.of("public", RepositoryAccessMode.FULL), permission -> false),
        catalog(List.of(hosted(10L, "public")), Map.of()));

    controller.search("\"acme-etl\"", null, 10, request());
    coordinates(controller, "\"acme-etl\"", null, "public", null, 10, null);
    controller.search(" acme-etl ", null, 10, request());
    coordinates(controller, " acme-etl ", null, "public", null, 10, null);

    var quoted = new ComponentSearchFilter(
        null, null, null, new ComponentSearchFilter.KeywordCriterion("acme-etl"));
    assertEquals(List.of(quoted, quoted, ComponentSearchFilter.NONE, ComponentSearchFilter.NONE), components.filters);
    assertEquals(java.util.Arrays.asList(null, null, "acme-etl", "acme-etl"), components.keywords);
  }

  @Test
  void coordinateSearchRefusesWhatItCannotHonor() {
    ComponentSearchController controller = controller(
        new StubComponentDao(List.of()), new StubAssetDao(Map.of()),
        new RecordingSecurityService(Map.of("public", RepositoryAccessMode.FULL), permission -> true),
        catalog(List.of(hosted(10L, "public"), dockerRepository(20L, "images", RepositoryType.HOSTED)), Map.of()));

    for (org.junit.jupiter.api.function.Executable refused : List.<org.junit.jupiter.api.function.Executable>of(
        () -> coordinates(controller, null, "docker", null, "a", 10, null),
        () -> coordinates(controller, null, null, "images", null, 10, null),
        () -> coordinates(controller, null, null, null, "a*b", 10, null),
        () -> coordinates(controller, null, null, null, "a?", 10, null),
        () -> coordinates(controller, null, null, "public", null, 10, "invalid!"),
        () -> coordinates(controller, "a", null, null, null, 10, "MXw"))) {
      var failure = org.junit.jupiter.api.Assertions.assertThrows(
          org.springframework.web.server.ResponseStatusException.class, refused);
      assertEquals(400, failure.getStatusCode().value());
    }
  }

  private static ComponentSearchController.ComponentSearchResponse coordinates(
      ComponentSearchController controller, String keyword, String format, String repository, String group,
      int limit, String continuationToken) {
    return controller.search(keyword, format, limit, null, null, null, null, null,
        repository, group, null, null, continuationToken, request());
  }

  private static ComponentSearchController controller(
      StubComponentDao components,
      StubAssetDao assets,
      RecordingSecurityService security,
      RepositoryCatalogCache.RepositoryCatalog repositoryCatalog) {
    RepositoryCatalogCache catalogCache = mock(RepositoryCatalogCache.class);
    when(catalogCache.snapshot()).thenReturn(repositoryCatalog);
    return new ComponentSearchController(
        components,
        assets,
        new StubAuthenticationService(subject()),
        security,
        null,
        catalogCache);
  }

  private static RepositoryCatalogCache.RepositoryCatalog catalog(
      List<RepositoryRecord> repositories,
      Map<Long, List<String>> members) {
    return new RepositoryCatalogCache.RepositoryCatalog(
        Instant.EPOCH, repositories, Map.of(), members);
  }

  private static RepositoryRecord hosted(long id, String name) {
    return repository(id, name, RepositoryType.HOSTED);
  }

  private static RepositoryRecord rHosted(long id, String name) {
    return new RepositoryRecord(
        id, name, RepositoryFormat.R, RepositoryType.HOSTED, "r-hosted", true, 1L,
        null, null, null, null, "ALLOW_ONCE", true, Map.of());
  }

  private static RepositoryRecord group(long id, String name) {
    return repository(id, name, RepositoryType.GROUP);
  }

  private static RepositoryRecord repository(long id, String name, RepositoryType type) {
    return new RepositoryRecord(
        id,
        name,
        RepositoryFormat.MAVEN2,
        type,
        "maven2-" + type.name().toLowerCase(java.util.Locale.ROOT),
        true,
        1L,
        null,
        null,
        null,
        null,
        null,
        true,
        Map.of());
  }

  private static ComponentSearchRow row(
      long id,
      long repositoryId,
      String repositoryName,
      String name,
      long timestampSeconds) {
    return new ComponentSearchRow(
        id,
        repositoryId,
        repositoryName,
        RepositoryFormat.MAVEN2,
        "com.acme",
        name,
        "1.0.0",
        "component",
        Instant.ofEpochSecond(timestampSeconds),
        null);
  }

  private static ComponentSearchRow rRow(String path) {
    return new ComponentSearchRow(
        1L, 10L, "cran", RepositoryFormat.R, "source", "demo", "1.2.3",
        "r-source-package", Instant.EPOCH, path);
  }

  private static RRegistryDao.PackageRecord rPackage(String path) {
    return new RRegistryDao.PackageRecord(
        1L, 10L, "src/contrib", "source", "source", "demo", "1.2.3",
        "r1|0000000001.0000000002.0000000003".getBytes(java.nio.charset.StandardCharsets.US_ASCII),
        "source", "demo_1.2.3.tar.gz", path,
        Map.of(
            "Package", "demo", "Version", "1.2.3", "License", "MIT",
            "Depends", "R (>= 4.3)", "Imports", "methods", "LinkingTo", "Rcpp",
            "Suggests", "testthat", "Enhances", "parallel", "NeedsCompilation", "yes"),
        "a".repeat(32), "b".repeat(64), "b".repeat(64), 512L,
        2L, 1L, RRegistryDao.SOURCE_HOSTED, 7L,
        Instant.EPOCH, Instant.EPOCH, Instant.EPOCH);
  }

  private static AssetRecord asset(long componentId, long repositoryId, String path) {
    return new AssetRecord(
        componentId,
        repositoryId,
        componentId,
        componentId,
        RepositoryFormat.MAVEN2,
        path,
        new byte[] {(byte) componentId},
        path.substring(path.lastIndexOf('/') + 1),
        "asset",
        "application/octet-stream",
        1L,
        null,
        Instant.EPOCH,
        Map.of());
  }

  private static AuthenticatedSubject subject() {
    return new AuthenticatedSubject(
        "Local",
        "alice",
        "local",
        null,
        new PermissionSubject("Local", "alice", Set.of(), null));
  }

  private static HttpServletRequest request() {
    return request(Map.of());
  }

  private static HttpServletRequest request(Map<String, String> parameters) {
    Map<String, Object> attributes = new LinkedHashMap<>();
    return (HttpServletRequest) Proxy.newProxyInstance(
        ComponentSearchControllerAuthorizedSearchTest.class.getClassLoader(),
        new Class<?>[] {HttpServletRequest.class},
        (proxy, invoked, args) -> switch (invoked.getName()) {
          case "getParameter" -> parameters.get(String.valueOf(args[0]));
          case "getMethod" -> "GET";
          case "getRequestURI" -> "/internal/search/components";
          case "getContextPath" -> "";
          case "getDispatcherType" -> DispatcherType.REQUEST;
          case "getAttribute" -> attributes.get(String.valueOf(args[0]));
          case "setAttribute" -> {
            attributes.put(String.valueOf(args[0]), args[1]);
            yield null;
          }
          case "toString" -> "GET /internal/search/components";
          default -> primitiveDefault(invoked.getReturnType());
        });
  }

  private static Object primitiveDefault(Class<?> type) {
    if (boolean.class.equals(type)) return false;
    if (int.class.equals(type) || long.class.equals(type)
        || short.class.equals(type) || byte.class.equals(type)) return 0;
    if (char.class.equals(type)) return '\0';
    return null;
  }

  private static final class StubComponentDao extends ComponentDaoAdapter {
    private final List<ComponentSearchRow> rows;
    private final List<SearchCall> calls = new ArrayList<>();
    private final List<String> keywords = new ArrayList<>();
    private final List<ComponentSearchFilter> filters = new ArrayList<>();

    private Map<Long, Map<String, Object>> attributes = Map.of();

    @Override
    public Map<Long, Map<String, Object>> findAttributesByIds(List<Long> ids) {
      return attributes;
    }

    private StubComponentDao(List<ComponentSearchRow> rows) {
      this.rows = rows.stream()
          .sorted(Comparator
              .comparing(ComponentSearchRow::lastUpdatedAt).reversed()
              .thenComparing(ComponentSearchRow::id, Comparator.reverseOrder()))
          .toList();
    }

    @Override
    public List<ComponentSearchRow> searchPageByRepositoryIds(
        List<Long> repositoryIds,
        RepositoryFormat format,
        String keyword,
        ComponentSearchFilter filter,
        ComponentSearchCursor after,
        int limit,
        Map<Long, com.github.klboke.kkrepo.persistence.jdbc.api.AssetPathFilter> paths) {
      keywords.add(keyword);
      filters.add(filter);
      return searchPageByRepositoryIds(repositoryIds, format, keyword, after, limit);
    }

    @Override
    public List<ComponentSearchRow> searchPageByRepositoryIds(
        List<Long> repositoryIds,
        RepositoryFormat format,
        String keyword,
        ComponentSearchCursor after,
        int limit) {
      List<ComponentSearchRow> page = rows.stream()
          .filter(row -> repositoryIds.contains(row.repositoryId()))
          .filter(row -> format == null || row.format() == format)
          .filter(row -> after == null
              || row.lastUpdatedAt().isBefore(after.lastUpdatedAt())
              || (row.lastUpdatedAt().equals(after.lastUpdatedAt()) && row.id() < after.id()))
          .limit(limit)
          .toList();
      calls.add(new SearchCall(
          List.copyOf(repositoryIds), after, limit,
          page.isEmpty() ? null : page.getLast().id()));
      return page;
    }
  }

  private static final class StubAssetDao extends AssetDaoAdapter {
    private final Map<Long, List<AssetRecord>> assets;
    private final List<List<Long>> calls = new ArrayList<>();

    private StubAssetDao(Map<Long, List<AssetRecord>> assets) {
      this.assets = assets;
    }

    @Override
    public List<AssetRecord> listAssetsByComponents(Collection<Long> componentIds) {
      List<Long> ids = List.copyOf(componentIds);
      calls.add(ids);
      return ids.stream().flatMap(id -> assets.getOrDefault(id, List.of()).stream()).toList();
    }
  }

  private static final class RecordingSecurityService extends SecurityManagementService {
    private final Map<String, RepositoryAccessMode> modes;
    private final Predicate<RepositoryPermission> pathDecision;
    private final List<RepositoryPermission> pathPermissions = new ArrayList<>();

    private RecordingSecurityService(
        Map<String, RepositoryAccessMode> modes,
        Predicate<RepositoryPermission> pathDecision) {
      super(new SecurityDaoAdapter(null, null));
      this.modes = modes;
      this.pathDecision = pathDecision;
    }

    @Override
    public AccessDecision decide(PermissionSubject subject, String permission) {
      return AccessDecision.allow();
    }

    private com.github.klboke.kkrepo.persistence.jdbc.api.AssetPathFilter candidateFilter =
        com.github.klboke.kkrepo.persistence.jdbc.api.AssetPathFilter.ALL;

    @Override
    public com.github.klboke.kkrepo.persistence.jdbc.api.AssetPathFilter selectorCandidateFilter(
        PermissionSubject subject, RepositoryPermission permission) {
      // Keep these tests exercising the bounded residual path when SQL cannot narrow candidates.
      return candidateFilter;
    }

    @Override
    public Map<RepositoryPermission, RepositoryAccessMode> repositoryAccessModes(
        PermissionSubject subject,
        Collection<RepositoryPermission> permissions) {
      Map<RepositoryPermission, RepositoryAccessMode> result = new LinkedHashMap<>();
      permissions.forEach(permission -> result.put(
          permission,
          modes.getOrDefault(permission.repository(), RepositoryAccessMode.DENIED)));
      return result;
    }

    @Override
    public Map<RepositoryPermission, AccessDecision> decideAll(
        PermissionSubject subject,
        Collection<RepositoryPermission> permissions) {
      Map<RepositoryPermission, AccessDecision> result = new LinkedHashMap<>();
      permissions.forEach(permission -> {
        pathPermissions.add(permission);
        result.put(permission, pathDecision.test(permission)
            ? AccessDecision.allow()
            : AccessDecision.deny("denied"));
      });
      return result;
    }
  }

  private static final class StubAuthenticationService extends SecurityAuthenticationService {
    private final AuthenticatedSubject subject;

    private StubAuthenticationService(AuthenticatedSubject subject) {
      super(new SecurityDaoAdapter(null, null), new ObjectMapper(), "X-Nexus-Plus-Token");
      this.subject = subject;
    }

    @Override
    public Optional<AuthenticatedSubject> authenticate(HttpServletRequest request) {
      return Optional.of(subject);
    }
  }

  private record SearchCall(
      List<Long> repositoryIds,
      ComponentSearchCursor after,
      int limit,
      Long lastReturnedId) {
  }

  @Test
  void wingetCoordinatesUseTheIndexKeyAndLinkToTheOriginalVersionDirectory() {
    var repo = new RepositoryRecord(10L, "apps", RepositoryFormat.WINGET, RepositoryType.HOSTED,
        "winget-hosted", true, 1L, null, null, null, null, "ALLOW", true, Map.of());
    var row = new ComponentSearchRow(1L, 10L, "apps", RepositoryFormat.WINGET, null, "vendor.app",
        "1.2", "winget", Instant.EPOCH, "Vendor.App/1.2/manifest.json");
    var components = new StubComponentDao(List.of(row));
    components.attributes = Map.of(1L, Map.of("identifier", "Vendor.App", "publisher", "Vendor",
        "packageName", "App", "projection", "private index fields"));
    var controller = controller(components, new StubAssetDao(Map.of()),
        new RecordingSecurityService(Map.of("apps", RepositoryAccessMode.FULL), permission -> false),
        catalog(List.of(repo), Map.of()));

    var result = controller.search(null, "winget", 10, null, null, null, null, null,
        "apps", null, "VENDOR.App", "1.2", null, request());
    assertEquals("vendor.app", components.filters.getFirst().name().value());
    var item = result.items().getFirst();
    assertEquals("Vendor.App", item.name());
    assertEquals("Vendor.App/1.2", item.browsePath());
    assertEquals(Map.of("identifier", "Vendor.App", "publisher", "Vendor", "packageName", "App"), item.details());
    assertEquals(item, controller.search("vendor", "winget", 10, request()).items().getFirst());
  }
}
