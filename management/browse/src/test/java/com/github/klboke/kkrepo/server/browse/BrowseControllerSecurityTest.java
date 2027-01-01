package com.github.klboke.kkrepo.server.browse;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.klboke.kkrepo.auth.AccessDecision;
import com.github.klboke.kkrepo.auth.PermissionSubject;
import com.github.klboke.kkrepo.auth.RepositoryPermission;
import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.persistence.jdbc.api.AssetDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.BrowseNodeDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.ConanRegistryDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.RepositoryDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.SecurityDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.AssetRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.RepositoryRecord;
import com.github.klboke.kkrepo.server.security.AuthenticatedSubject;
import com.github.klboke.kkrepo.server.security.SecurityAuthenticationService;
import com.github.klboke.kkrepo.server.security.SecurityManagementService;
import com.github.klboke.kkrepo.server.support.dao.BrowseNodeDaoAdapter;
import com.github.klboke.kkrepo.server.support.dao.RepositoryDaoAdapter;
import com.github.klboke.kkrepo.server.support.dao.SecurityDaoAdapter;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.http.HttpServletRequest;
import java.lang.reflect.Proxy;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.springframework.web.server.ResponseStatusException;

class BrowseControllerSecurityTest {

  @Test
  void npmTarballSubdirectoriesRemainNavigableWhenTheInternalDashIsHidden() {
    RepositoryRecord repository = repo(1L, "npm-proxy", RepositoryFormat.NPM, RepositoryType.PROXY);
    StubRepositoryDao repositories = new StubRepositoryDao(Map.of(repository.name(), repository));
    StubBrowseNodeDao nodes = new StubBrowseNodeDao();
    String pkg = "@scope/demo";
    nodes.children.put(key(1L, pkg), List.of(child(pkg + "/-", "-", false)));
    nodes.children.put(key(1L, pkg + "/-"), List.of(
        child(pkg + "/-/demo-1.tgz", "demo-1.tgz", true),
        child(pkg + "/-/@scope", "@scope", false)));
    nodes.children.put(key(1L, pkg + "/-/@scope"), List.of(
        child(pkg + "/-/@scope/demo-2.tgz", "demo-2.tgz", true)));
    RecordingSecurityService security = new RecordingSecurityService(permission -> AccessDecision.allow());
    BrowseController controller = controller(repositories, nodes, subject("alice"), null, security);
    var request = request("GET", "/internal/browse/npm-proxy");

    var listing = controller.list("npm-proxy", pkg, request);
    assertEquals(List.of("@scope", "demo-1.tgz"), listing.entries().stream()
        .map(BrowseController.BrowseEntry::name).toList());
    var folder = listing.entries().getFirst();
    assertEquals(pkg + "/-/@scope", folder.path());
    var nested = controller.list("npm-proxy", folder.path(), request).entries().getFirst();
    assertEquals(pkg + "/-/@scope/demo-2.tgz", nested.path());
    assertEquals("/repository/npm-proxy/" + nested.path(), nested.downloadUrl());
  }

  @Test
  void listRequiresRepositoryBrowsePermissionForRequestedPath() {
    RepositoryRecord repository = repo(1L, "maven-public", RepositoryFormat.MAVEN2, RepositoryType.GROUP);
    RepositoryRecord member = repo(2L, "maven-central", RepositoryFormat.MAVEN2, RepositoryType.PROXY);
    StubRepositoryDao repositories = new StubRepositoryDao(Map.of(repository.name(), repository));
    repositories.members.put(repository.id(), List.of(member));
    StubBrowseNodeDao browseNodes = new StubBrowseNodeDao();
    browseNodes.children.put(key(member.id(), "junit/junit"), List.of(child(
        "junit/junit/4.13.2",
        "4.13.2",
        false)));
    RecordingSecurityService security = new RecordingSecurityService(permission ->
        permission.equals("nexus:repository-view:maven2:maven-public:browse")
            ? AccessDecision.allow()
            : AccessDecision.deny("missing permission"));
    BrowseController controller = controller(repositories, browseNodes, subject("alice"), null, security);

    BrowseController.BrowseListing listing = controller.list(
        "maven-public",
        "/junit/junit/",
        request("GET", "/internal/browse/maven-public"));

    assertEquals("junit/junit", listing.path());
    assertEquals(List.of("4.13.2"), listing.entries().stream().map(BrowseController.BrowseEntry::name).toList());
    assertEquals(List.of(key(member.id(), "junit/junit")), browseNodes.calls);
    assertEquals("junit/junit", security.repositoryPermissions.get(0).pathPattern());
    assertEquals(List.of("nexus:repository-view:maven2:maven-public:browse"), security.permissions);
  }

  @Test
  void listCanRestrictAGroupDeepLinkToItsExactSourceRepository() {
    RepositoryRecord group = repo(
        1L, "maven-public", RepositoryFormat.MAVEN2, RepositoryType.GROUP);
    RepositoryRecord first = repo(
        2L, "maven-first", RepositoryFormat.MAVEN2, RepositoryType.HOSTED);
    RepositoryRecord second = repo(
        3L, "maven-second", RepositoryFormat.MAVEN2, RepositoryType.HOSTED);
    StubRepositoryDao repositories = new StubRepositoryDao(Map.of(group.name(), group));
    repositories.members.put(group.id(), List.of(first, second));
    StubBrowseNodeDao browseNodes = new StubBrowseNodeDao();
    browseNodes.children.put(key(first.id(), "com/acme"), List.of(child(
        "com/acme/first", "first", false)));
    browseNodes.children.put(key(second.id(), "com/acme"), List.of(child(
        "com/acme/second", "second", false)));
    RecordingSecurityService security = new RecordingSecurityService(
        permission -> AccessDecision.allow());
    BrowseController controller = controller(
        repositories, browseNodes, subject("alice"), null, security);

    BrowseController.BrowseListing listing = controller.list(
        group.name(),
        "com/acme",
        second.name(),
        request("GET", "/internal/browse/" + group.name()));

    assertEquals(List.of("second"), listing.entries().stream()
        .map(BrowseController.BrowseEntry::name).toList());
    assertEquals(List.of(key(second.id(), "com/acme")), browseNodes.calls);
  }

  @Test
  void listCanRestrictANestedGroupDeepLinkToItsTransitiveSourceRepository() {
    RepositoryRecord outer = repo(
        1L, "helm-public", RepositoryFormat.HELM, RepositoryType.GROUP);
    RepositoryRecord nested = repo(
        2L, "helm-team", RepositoryFormat.HELM, RepositoryType.GROUP);
    RepositoryRecord hosted = repo(
        3L, "helm-hosted", RepositoryFormat.HELM, RepositoryType.HOSTED);
    StubRepositoryDao repositories = new StubRepositoryDao(Map.of(outer.name(), outer));
    repositories.members.put(outer.id(), List.of(nested));
    repositories.members.put(nested.id(), List.of(hosted));
    StubBrowseNodeDao browseNodes = new StubBrowseNodeDao();
    browseNodes.children.put(key(hosted.id(), "charts/demo"), List.of(child(
        "charts/demo/demo-1.0.0.tgz", "demo-1.0.0.tgz", true)));
    RecordingSecurityService security = new RecordingSecurityService(
        permission -> AccessDecision.allow());
    BrowseController controller = controller(
        repositories, browseNodes, subject("alice"), null, security);

    BrowseController.BrowseListing listing = controller.list(
        outer.name(),
        "charts/demo",
        hosted.name(),
        request("GET", "/internal/browse/" + outer.name()));

    assertEquals(List.of("demo-1.0.0.tgz"), listing.entries().stream()
        .map(BrowseController.BrowseEntry::name).toList());
    assertEquals(List.of(key(hosted.id(), "charts/demo")), browseNodes.calls);
  }

  @Test
  void listRejectsADeepLinkSourceOutsideTheGroup() {
    RepositoryRecord group = repo(
        1L, "maven-public", RepositoryFormat.MAVEN2, RepositoryType.GROUP);
    RepositoryRecord member = repo(
        2L, "maven-member", RepositoryFormat.MAVEN2, RepositoryType.HOSTED);
    StubRepositoryDao repositories = new StubRepositoryDao(Map.of(group.name(), group));
    repositories.members.put(group.id(), List.of(member));
    RecordingSecurityService security = new RecordingSecurityService(
        permission -> AccessDecision.allow());
    BrowseController controller = controller(
        repositories, new StubBrowseNodeDao(), subject("alice"), null, security);

    ResponseStatusException failure = assertThrows(
        ResponseStatusException.class,
        () -> controller.list(
            group.name(),
            "com/acme",
            "maven-unrelated",
            request("GET", "/internal/browse/" + group.name())));

    assertEquals(HttpStatus.BAD_REQUEST, failure.getStatusCode());
  }

  @Test
  void listDoesNotReadBrowseNodesWhenBrowsePermissionIsDenied() {
    RepositoryRecord repository = repo(1L, "npm-group", RepositoryFormat.NPM, RepositoryType.GROUP);
    StubRepositoryDao repositories = new StubRepositoryDao(Map.of(repository.name(), repository));
    StubBrowseNodeDao browseNodes = new StubBrowseNodeDao();
    RecordingSecurityService security = new RecordingSecurityService(permission ->
        AccessDecision.deny("missing permission"));
    BrowseController controller = controller(repositories, browseNodes, subject("alice"), null, security);

    ResponseStatusException thrown = assertThrows(ResponseStatusException.class,
        () -> controller.list("npm-group", "", request("GET", "/internal/browse/npm-group")));

    assertEquals(HttpStatus.FORBIDDEN, thrown.getStatusCode());
    assertEquals(List.of(), browseNodes.calls);
    assertEquals(List.of("nexus:repository-view:npm:npm-group:browse"), security.permissions);
  }

  @Test
  void listCanUseAnonymousSubjectWhenAnonymousAccessIsConfigured() {
    RepositoryRecord repository = repo(1L, "pypi-group", RepositoryFormat.PYPI, RepositoryType.GROUP);
    RepositoryRecord member = repo(2L, "pypi-proxy", RepositoryFormat.PYPI, RepositoryType.PROXY);
    StubRepositoryDao repositories = new StubRepositoryDao(Map.of(repository.name(), repository));
    repositories.members.put(repository.id(), List.of(member));
    StubBrowseNodeDao browseNodes = new StubBrowseNodeDao();
    browseNodes.children.put(key(member.id(), "packages"), List.of(child("packages/sample", "sample", false)));
    RecordingSecurityService security = new RecordingSecurityService(permission -> AccessDecision.allow());
    BrowseController controller = controller(repositories, browseNodes, null, subject("anonymous"), security);

    BrowseController.BrowseListing listing = controller.list(
        "pypi-group",
        "",
        request("GET", "/internal/browse/pypi-group"));

    assertEquals("", listing.path());
    assertEquals(List.of("sample"), listing.entries().stream().map(BrowseController.BrowseEntry::name).toList());
    assertEquals(List.of(key(member.id(), "packages")), browseNodes.calls);
    assertEquals(List.of("nexus:repository-view:pypi:pypi-group:browse"), security.permissions);
  }

  @ParameterizedTest
  @ValueSource(strings = {"", "/tools/kkrepo"})
  void cargoRootBrowseIncludesDynamicConfigEntry(String mount) {
    RepositoryRecord repository = repo(1L, "cargo-hosted", RepositoryFormat.CARGO, RepositoryType.HOSTED);
    StubRepositoryDao repositories = new StubRepositoryDao(Map.of(repository.name(), repository));
    StubBrowseNodeDao browseNodes = new StubBrowseNodeDao();
    browseNodes.children.put(key(repository.id(), ""), List.of(child("kk", "kk", false)));
    RecordingSecurityService security = new RecordingSecurityService(permission -> AccessDecision.allow());
    BrowseController controller = controller(repositories, browseNodes, subject("alice"), null, security);

    var request = new MockHttpServletRequest("GET", mount + "/internal/browse/cargo-hosted");
    request.setContextPath(mount);
    RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
    BrowseController.BrowseListing listing;
    try {
      listing = controller.list("cargo-hosted", "", request);
    } finally {
      RequestContextHolder.resetRequestAttributes();
    }

    assertEquals("", listing.path());
    assertEquals(List.of("kk", "config.json"), listing.entries().stream().map(BrowseController.BrowseEntry::name).toList());
    BrowseController.BrowseEntry config = listing.entries().stream()
        .filter(entry -> "config.json".equals(entry.name()))
        .findFirst()
        .orElseThrow();
    assertTrue(config.leaf());
    assertEquals(mount + "/repository/cargo-hosted/config.json", config.downloadUrl());
    assertEquals("application/json", config.contentType());
    assertEquals(List.of(key(repository.id(), "")), browseNodes.calls);
  }

  @Test
  void cargoDynamicConfigIsOnlyAddedAtRoot() {
    RepositoryRecord repository = repo(1L, "cargo-hosted", RepositoryFormat.CARGO, RepositoryType.HOSTED);
    StubRepositoryDao repositories = new StubRepositoryDao(Map.of(repository.name(), repository));
    StubBrowseNodeDao browseNodes = new StubBrowseNodeDao();
    browseNodes.children.put(key(repository.id(), "kk"), List.of(child("kk/re", "re", false)));
    RecordingSecurityService security = new RecordingSecurityService(permission -> AccessDecision.allow());
    BrowseController controller = controller(repositories, browseNodes, subject("alice"), null, security);

    BrowseController.BrowseListing listing = controller.list(
        "cargo-hosted",
        "kk",
        request("GET", "/internal/browse/cargo-hosted"));

    assertEquals("kk", listing.path());
    assertEquals(List.of("re"), listing.entries().stream().map(BrowseController.BrowseEntry::name).toList());
  }

  @Test
  void huggingFaceBrowseDownloadUsesTheCanonicalResolveRoute() {
    RepositoryRecord repository = repo(
        1L, "hf-proxy", RepositoryFormat.HUGGINGFACE, RepositoryType.PROXY);
    String commit = "a".repeat(40);
    String parent = "org/model/" + commit;
    String browsePath = parent + "/model.safetensors";
    String storagePath = "org/model/resolve/" + commit + "/model.safetensors";
    StubRepositoryDao repositories = new StubRepositoryDao(Map.of(repository.name(), repository));
    StubBrowseNodeDao browseNodes = new StubBrowseNodeDao();
    browseNodes.children.put(key(repository.id(), parent), List.of(child(
        browsePath, "model.safetensors", true)));
    RecordingSecurityService security =
        new RecordingSecurityService(permission -> AccessDecision.allow());
    BrowseController controller = controller(
        repositories, browseNodes, subject("alice"), null, security);
    AssetDao assets = mock(AssetDao.class);
    when(assets.findAssetById(1L)).thenReturn(Optional.of(new AssetRecord(
        1L, repository.id(), 2L, 3L, RepositoryFormat.HUGGINGFACE,
        storagePath, null, "model.safetensors", "huggingface-model-file",
        "application/octet-stream", 100L, null, Instant.EPOCH, Map.of())));
    controller.setAssetDao(assets);

    BrowseController.BrowseListing listing = controller.list(
        repository.name(), parent,
        request("GET", "/internal/browse/" + repository.name()));

    assertEquals(parent, listing.path());
    assertEquals(browsePath, listing.entries().getFirst().path());
    assertEquals(
        "/repository/hf-proxy/" + storagePath,
        listing.entries().getFirst().downloadUrl());
  }

  @Test
  void rGroupBrowseUsesTheNexusProjectionAndCanonicalPackageDownloadRoute() {
    RepositoryRecord group = repo(
        1L, "r-group", RepositoryFormat.R, RepositoryType.GROUP);
    RepositoryRecord hosted = repo(
        2L, "r-hosted", RepositoryFormat.R, RepositoryType.HOSTED);
    String parent = "src/contrib/demo/1.2.3";
    String browsePath = parent + "/demo_1.2.3.tar.gz";
    String storagePath = "src/contrib/demo_1.2.3.tar.gz";
    StubRepositoryDao repositories = new StubRepositoryDao(Map.of(group.name(), group));
    repositories.members.put(group.id(), List.of(hosted));
    StubBrowseNodeDao browseNodes = new StubBrowseNodeDao();
    browseNodes.children.put(key(hosted.id(), parent), List.of(child(
        browsePath, "demo_1.2.3.tar.gz", true)));
    RecordingSecurityService security =
        new RecordingSecurityService(permission -> AccessDecision.allow());
    BrowseController controller = controller(
        repositories, browseNodes, subject("alice"), null, security);
    AssetDao assets = mock(AssetDao.class);
    when(assets.findAssetById(1L)).thenReturn(Optional.of(new AssetRecord(
        1L, hosted.id(), 2L, 3L, RepositoryFormat.R,
        storagePath, null, "demo_1.2.3.tar.gz", "r-source-package",
        "application/x-gzip", 100L, null, Instant.EPOCH, Map.of())));
    controller.setAssetDao(assets);

    BrowseController.BrowseListing listing = controller.list(
        group.name(), parent,
        request("GET", "/internal/browse/" + group.name()));

    assertEquals(browsePath, listing.entries().getFirst().path());
    assertEquals(
        "/repository/r-group/" + storagePath,
        listing.entries().getFirst().downloadUrl());
  }

  @Test
  void conanBrowseDownloadsUseTheTypedClientRouteWrittenWithTheAsset() {
    RepositoryRecord repository = repo(
        1L, "conan-hosted", RepositoryFormat.CONAN, RepositoryType.HOSTED);
    StubRepositoryDao repositories = new StubRepositoryDao(Map.of(repository.name(), repository));
    StubBrowseNodeDao browseNodes = new StubBrowseNodeDao();
    browseNodes.children.put(key(repository.id(), ""), List.of(child(
        "_/demo/1.0/_#rrev/conanfile.py", "conanfile.py", true)));
    RecordingSecurityService security = new RecordingSecurityService(permission -> AccessDecision.allow());
    BrowseController controller = controller(
        repositories, browseNodes, subject("alice"), null, security);
    ConanRegistryDao conan = mock(ConanRegistryDao.class);
    controller.setConanRegistryDao(conan);
    ConanRegistryDao.RevisionFile file = new ConanRegistryDao.RevisionFile(
        10L, ConanRegistryDao.OWNER_RECIPE, 20L, "conanfile.py", 1L,
        "a".repeat(32), "b".repeat(40), "c".repeat(64), 42L,
        "text/x-python", 1L, Instant.EPOCH, Instant.EPOCH);
    when(conan.findFileByAssetId(1L)).thenReturn(Optional.of(new ConanRegistryDao.AssetFile(
        file, new ConanRegistryDao.RecipeCoordinate(1L, "demo", "1.0", null, null),
        "rrev", null, null)));

    BrowseController.BrowseListing listing = controller.list(
        "conan-hosted", "", request("GET", "/internal/browse/conan-hosted"));

    assertEquals(
        "/repository/conan-hosted/v2/conans/demo/1.0/_/_/revisions/rrev/files/conanfile.py",
        listing.entries().getFirst().downloadUrl());

    when(conan.findFileByAssetId(1L)).thenReturn(Optional.empty());
    ResponseStatusException failure = assertThrows(ResponseStatusException.class, () ->
        controller.list("conan-hosted", "", request("GET", "/internal/browse/conan-hosted")));
    assertEquals(HttpStatus.CONFLICT, failure.getStatusCode());
  }

  @Test
  void composerBrowseHidesInternalRouteAssetsAndRejectsDirectAccess() {
    RepositoryRecord repository = repo(1L, "composer-proxy", RepositoryFormat.COMPOSER, RepositoryType.PROXY);
    StubRepositoryDao repositories = new StubRepositoryDao(Map.of(repository.name(), repository));
    StubBrowseNodeDao browseNodes = new StubBrowseNodeDao();
    browseNodes.children.put(key(repository.id(), ""), List.of(
        child("_composer", "_composer", false),
        child("dists", "dists", false),
        child("packages.json", "packages.json", true)));
    RecordingSecurityService security = new RecordingSecurityService(permission -> AccessDecision.allow());
    BrowseController controller = controller(repositories, browseNodes, subject("alice"), null, security);

    BrowseController.BrowseListing listing = controller.list(
        "composer-proxy", "", request("GET", "/internal/browse/composer-proxy"));

    assertEquals(List.of("dists", "packages.json"),
        listing.entries().stream().map(BrowseController.BrowseEntry::name).toList());
    ResponseStatusException listingError = assertThrows(ResponseStatusException.class,
        () -> controller.list(
            "composer-proxy", "_composer/routes", request("GET", "/internal/browse/composer-proxy")));
    assertEquals(HttpStatus.NOT_FOUND, listingError.getStatusCode());
    ResponseStatusException detailError = assertThrows(ResponseStatusException.class,
        () -> controller.attributes(
            "composer-proxy", "_composer/routes/token.json", null,
            request("GET", "/internal/browse/composer-proxy/attributes")));
    assertEquals(HttpStatus.NOT_FOUND, detailError.getStatusCode());
  }

  @Test
  void terraformBrowseHidesInternalRouteAssetsAndRejectsDirectAccess() {
    RepositoryRecord repository = repo(
        1L, "terraform-proxy", RepositoryFormat.TERRAFORM, RepositoryType.PROXY);
    StubRepositoryDao repositories = new StubRepositoryDao(Map.of(repository.name(), repository));
    StubBrowseNodeDao browseNodes = new StubBrowseNodeDao();
    browseNodes.children.put(key(repository.id(), ""), List.of(
        child(".terraform", ".terraform", false),
        child("v1", "v1", false)));
    RecordingSecurityService security = new RecordingSecurityService(permission -> AccessDecision.allow());
    BrowseController controller = controller(repositories, browseNodes, subject("alice"), null, security);

    BrowseController.BrowseListing listing = controller.list(
        "terraform-proxy", "", request("GET", "/internal/browse/terraform-proxy"));

    assertEquals(List.of("v1"),
        listing.entries().stream().map(BrowseController.BrowseEntry::name).toList());
    ResponseStatusException listingError = assertThrows(ResponseStatusException.class,
        () -> controller.list(
            "terraform-proxy", ".terraform/routes",
            request("GET", "/internal/browse/terraform-proxy")));
    assertEquals(HttpStatus.NOT_FOUND, listingError.getStatusCode());
    ResponseStatusException detailError = assertThrows(ResponseStatusException.class,
        () -> controller.attributes(
            "terraform-proxy", ".terraform/routes/token.json", null,
            request("GET", "/internal/browse/terraform-proxy/attributes")));
    assertEquals(HttpStatus.NOT_FOUND, detailError.getStatusCode());
    for (String internal : List.of(
        "v1/providers/acme/demo/1.0.1/package",
        "v1/providers/acme/demo/1.0.1/metadata-r1",
        "v1/providers/acme/demo/1.0.1/metadata-proxy")) {
      ResponseStatusException internalListing = assertThrows(ResponseStatusException.class,
          () -> controller.list(
              "terraform-proxy", internal,
              request("GET", "/internal/browse/terraform-proxy")));
      assertEquals(HttpStatus.NOT_FOUND, internalListing.getStatusCode(), internal);
      ResponseStatusException internalDetail = assertThrows(ResponseStatusException.class,
          () -> controller.attributes(
              "terraform-proxy", internal + "/asset", null,
              request("GET", "/internal/browse/terraform-proxy/attributes")));
      assertEquals(HttpStatus.NOT_FOUND, internalDetail.getStatusCode(), internal);
    }
  }

  @Test
  void listRejectsWhenNoAuthenticatedOrAnonymousSubjectExists() {
    RepositoryRecord repository = repo(1L, "maven-public", RepositoryFormat.MAVEN2, RepositoryType.GROUP);
    StubRepositoryDao repositories = new StubRepositoryDao(Map.of(repository.name(), repository));
    RecordingSecurityService security = new RecordingSecurityService(permission -> AccessDecision.allow());
    BrowseController controller = controller(repositories, new StubBrowseNodeDao(), null, null, security);

    ResponseStatusException thrown = assertThrows(ResponseStatusException.class,
        () -> controller.list("maven-public", "", request("GET", "/internal/browse/maven-public")));

    assertEquals(HttpStatus.UNAUTHORIZED, thrown.getStatusCode());
    assertEquals(List.of(), security.permissions);
  }

  private static BrowseController controller(
      StubRepositoryDao repositories,
      StubBrowseNodeDao browseNodes,
      AuthenticatedSubject authenticated,
      AuthenticatedSubject anonymous,
      RecordingSecurityService security) {
    return new BrowseController(
        repositories,
        browseNodes,
        null,
        null,
        new StubAuthenticationService(authenticated, anonymous),
        security);
  }

  private static BrowseNodeDao.BrowseChild child(String path, String displayName, boolean leaf) {
    return new BrowseNodeDao.BrowseChild(
        1L,
        path,
        displayName,
        path.isBlank() ? 0 : path.split("/").length - 1,
        leaf ? 1L : null,
        leaf ? 1L : null,
        leaf ? 100L : null,
        leaf ? "application/octet-stream" : null,
        leaf ? "sha1" : null,
        leaf ? Instant.parse("2026-01-01T00:00:00Z") : null,
        !leaf,
        true);
  }

  private static RepositoryRecord repo(long id, String name, RepositoryFormat format, RepositoryType type) {
    return new RepositoryRecord(
        id,
        name,
        format,
        type,
        format.name().toLowerCase(Locale.ROOT) + "-" + type.name().toLowerCase(Locale.ROOT),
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

  private static AuthenticatedSubject subject(String userId) {
    return new AuthenticatedSubject(
        "Local",
        userId,
        "local",
        null,
        new PermissionSubject("Local", userId, Set.of(), null));
  }

  private static String key(long repositoryId, String path) {
    return repositoryId + "|" + path;
  }

  private static HttpServletRequest request(String method, String uri) {
    Map<String, Object> attributes = new LinkedHashMap<>();
    return (HttpServletRequest) Proxy.newProxyInstance(
        BrowseControllerSecurityTest.class.getClassLoader(),
        new Class<?>[] {HttpServletRequest.class},
        (proxy, invoked, args) -> switch (invoked.getName()) {
          case "getMethod" -> method;
          case "getRequestURI" -> uri;
          case "getContextPath" -> "";
          case "getDispatcherType" -> DispatcherType.REQUEST;
          case "getAttribute" -> attributes.get(String.valueOf(args[0]));
          case "setAttribute" -> {
            attributes.put(String.valueOf(args[0]), args[1]);
            yield null;
          }
          case "removeAttribute" -> {
            attributes.remove(String.valueOf(args[0]));
            yield null;
          }
          case "toString" -> method + " " + uri;
          default -> primitiveDefault(invoked.getReturnType());
        });
  }

  private static Object primitiveDefault(Class<?> type) {
    if (boolean.class.equals(type)) {
      return false;
    }
    if (int.class.equals(type) || long.class.equals(type) || short.class.equals(type) || byte.class.equals(type)) {
      return 0;
    }
    if (char.class.equals(type)) {
      return '\0';
    }
    return null;
  }

  private static class StubRepositoryDao extends RepositoryDaoAdapter {
    private final Map<String, RepositoryRecord> repositories;
    private final Map<Long, List<RepositoryRecord>> members = new LinkedHashMap<>();

    private StubRepositoryDao(Map<String, RepositoryRecord> repositories) {
      super(null, null);
      this.repositories = repositories;
    }

    @Override
    public Optional<RepositoryRecord> findByName(String name) {
      return Optional.ofNullable(repositories.get(name));
    }

    @Override
    public List<RepositoryRecord> listMembers(long groupRepositoryId) {
      return members.getOrDefault(groupRepositoryId, List.of());
    }
  }

  private static class StubBrowseNodeDao extends BrowseNodeDaoAdapter {
    private final Map<String, List<BrowseChild>> children = new LinkedHashMap<>();
    private final List<String> calls = new ArrayList<>();

    private StubBrowseNodeDao() {
      super(null);
    }

    @Override
    public List<BrowseChild> listChildren(long repositoryId, String parentPath) {
      String key = key(repositoryId, parentPath == null ? "" : parentPath);
      calls.add(key);
      return children.getOrDefault(key, List.of());
    }
  }

  private static class StubAuthenticationService extends SecurityAuthenticationService {
    private final AuthenticatedSubject authenticated;
    private final AuthenticatedSubject anonymous;

    private StubAuthenticationService(AuthenticatedSubject authenticated, AuthenticatedSubject anonymous) {
      super(new SecurityDaoAdapter(null, null), new ObjectMapper(), "X-Nexus-Plus-Token");
      this.authenticated = authenticated;
      this.anonymous = anonymous;
    }

    @Override
    public Optional<AuthenticatedSubject> authenticate(HttpServletRequest request) {
      return Optional.ofNullable(authenticated);
    }

    @Override
    public Optional<AuthenticatedSubject> authenticateAnonymous(HttpServletRequest request) {
      return Optional.ofNullable(anonymous);
    }
  }

  private static class RecordingSecurityService extends SecurityManagementService {
    private final Function<String, AccessDecision> decisions;
    private final List<String> permissions = new ArrayList<>();
    private final List<RepositoryPermission> repositoryPermissions = new ArrayList<>();

    private RecordingSecurityService(Function<String, AccessDecision> decisions) {
      super(new SecurityDaoAdapter(null, null));
      this.decisions = decisions;
    }

    @Override
    public AccessDecision decide(PermissionSubject subject, String requestedPermission) {
      permissions.add(requestedPermission);
      return decisions.apply(requestedPermission);
    }

    @Override
    public AccessDecision decide(PermissionSubject subject, RepositoryPermission permission) {
      repositoryPermissions.add(permission);
      String requestedPermission = repositoryPermissionString(permission);
      permissions.add(requestedPermission);
      return decisions.apply(requestedPermission);
    }

    private static String repositoryPermissionString(RepositoryPermission permission) {
      String format;
      if (permission.format() == null) {
        format = "*";
      } else {
        format = permission.format().name().toLowerCase(Locale.ROOT);
      }
      String repository = permission.repository() == null || permission.repository().isBlank()
          ? "*"
          : permission.repository();
      String action = permission.action() == null ? "read" : permission.action().nexusAction();
      return "nexus:repository-view:" + format + ":" + repository + ":" + action;
    }
  }
}
