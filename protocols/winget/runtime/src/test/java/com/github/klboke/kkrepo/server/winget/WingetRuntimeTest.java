package com.github.klboke.kkrepo.server.winget;

import static com.github.klboke.kkrepo.protocol.winget.WingetProtocol.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.github.klboke.kkrepo.auth.AccessDecision;
import com.github.klboke.kkrepo.auth.AccessDecisionService;
import com.github.klboke.kkrepo.auth.PermissionSubject;
import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.persistence.jdbc.api.CacheVersionDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.ProxyFetchLeaseDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.RepositoryDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.SecurityAuditDao;
import com.github.klboke.kkrepo.cache.SharedCache;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.RepositoryRecord;
import com.github.klboke.kkrepo.protocol.winget.WingetInstaller;
import com.github.klboke.kkrepo.protocol.winget.WingetResource;
import com.github.klboke.kkrepo.protocol.winget.WingetSearch;
import com.github.klboke.kkrepo.server.routing.RepositoryProtocolRequest;
import com.github.klboke.kkrepo.server.routing.RepositoryRouteSupport;
import com.github.klboke.kkrepo.server.runtime.RepositoryResponse;
import com.github.klboke.kkrepo.server.routing.winget.WingetProtocolHandler;
import com.github.klboke.kkrepo.server.runtime.RepositoryPathPolicy;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntimeRegistry;
import com.github.klboke.kkrepo.server.runtime.metrics.KkRepoMetrics;
import com.github.klboke.kkrepo.server.runtime.proxy.HttpRemoteFetcher;
import com.github.klboke.kkrepo.server.runtime.proxy.ProxyNegativeCache;
import com.github.klboke.kkrepo.server.security.AuthenticatedSubject;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

class WingetRuntimeTest {
  private final WingetAuthentication auth = new WingetAuthentication("", "", "");
  private final WingetAssets dao = mock(WingetAssets.class);
  private final HttpRemoteFetcher http = mock(HttpRemoteFetcher.class);
  private final WingetProxyService proxy = new WingetProxyService(
      http, dao, mock(SharedCache.class), new ProxyNegativeCache(mock(SharedCache.class), true, 5), mock(KkRepoMetrics.class), fills());
  private final RepositoryRuntime hosted = repo(1, RepositoryType.HOSTED);
  private final RepositoryRuntime remote = repo(2, RepositoryType.PROXY);
  private final AuthenticatedSubject alice = new AuthenticatedSubject("default", "alice", "default", null,
      new PermissionSubject("default", "alice", Set.of(), null));

  static WingetFetch fills() {
    var leases = mock(ProxyFetchLeaseDao.class);
    when(leases.tryAcquireLease(anyLong(), anyString(), anyString(), any())).thenAnswer(i ->
        Optional.of(new ProxyFetchLeaseDao.FetchLease(i.getArgument(0), i.getArgument(1), i.getArgument(2),
            1, i.getArgument(3), java.time.Instant.now())));
    when(leases.renewLease(anyLong(), anyString(), anyString(), anyLong(), any())).thenReturn(true);
    return new WingetFetch(leases);
  }

  static RepositoryRuntime repo(long id, RepositoryType type, RepositoryRuntime... members) {
    return new RepositoryRuntime(id, "repo" + id, RepositoryFormat.WINGET, type, "winget-" + type,
        true, 1L, "ALLOW", null, null, false, "https://upstream.example/api", 60, 60, List.of(members));
  }

  static ObjectNode manifest(String name) {
    var data = object().put("PackageIdentifier", name);
    var version = data.putArray("Versions").addObject().put("PackageVersion", "1.0");
    version.putObject("DefaultLocale").put("PackageLocale", "en-US").put("PackageName", "Example")
        .put("Publisher", "Tools").put("License", "MIT").put("ShortDescription", "Fixture");
    version.putArray("Installers").addObject().put("InstallerUrl", "https://upstream.example/dist/tool.msi")
        .put("InstallerSha256", "0".repeat(64)).put("Architecture", "x64").put("InstallerType", "msi");
    return data;
  }

  private static HttpRemoteFetcher.Result response(int status, String content, String control) {
    return new HttpRemoteFetcher.Result(status,
        Map.of("Content-Type", "application/json; charset=utf-8", "Cache-Control", control, "ETag", "\"v1\""),
        new ByteArrayInputStream(content.getBytes(StandardCharsets.UTF_8)));
  }

  @Test
  void onlyTheConfiguredGroupPathAndItsExactDigestCanCarryAnInstallerQuery() {
    String path = "Vendor.App/1.0/tool.msi";
    String hash = "a".repeat(64);
    String base = remote.proxyRemoteUrl() + "/" + path;
    String query = "?sha256=" + hash;
    for (String value : List.of(hash, "A".repeat(64))) {
      String url = base + "?sha256=" + value;
      var installer = new WingetInstaller("1.0", path, hash, url, object());
      assertEquals(url, WingetProxyService.installerRequest(remote, installer).url());
    }
    for (String url : List.of(base + "?build=1", base + "?sha256=" + "b".repeat(64),
        base + query + "&extra=1", base + query + "&sha256=" + hash, base + query + "#part",
        base.replace("upstream.example", "publisher.example") + query,
        base.replace("/api/", "/another/") + query, base.replace("1.0", "2.0") + query)) {
      var installer = new WingetInstaller("1.0", path, hash, url, object());
      assertNull(WingetProxyService.installerRequest(remote, installer), url);
    }
  }

  @Test
  void onlyAnExplicitHttpsRawMirrorMayRewriteAnInstaller() {
    var repositories = mock(RepositoryDao.class);
    var raw = new RepositoryRecord(4L, "files", RepositoryFormat.RAW, RepositoryType.PROXY, "raw-proxy",
        true, 1L, null, "https://upstream.example/dist", null, null, null, false, Map.of());
    when(repositories.findByName("files")).thenReturn(Optional.of(raw));
    assertThrows(IllegalArgumentException.class,
        () -> new WingetInstallerMirrors(repositories, "apps=files", "http://repo.example", auth));
    var mirrors = new WingetInstallerMirrors(repositories, "apps=files", "https://repo.example/context/", auth);
    var data = manifest("Vendor.App");
    var i = (ObjectNode) data.at("/Versions/0/Installers/0");
    String original = i.get("InstallerUrl").asText();
    mirrors.rewrite("other", data);
    assertEquals(original, i.get("InstallerUrl").asText());
    mirrors.rewrite("apps", data);
    assertEquals("https://repo.example/context/repository/files/tool.msi", i.get("InstallerUrl").asText());
    assertEquals("0".repeat(64), i.get("InstallerSha256").asText());
    for (String suffix : List.of("?signature=value", "/../other", "#fragment", "%2Fother")) {
      i.put("InstallerUrl", original + suffix);
      mirrors.rewrite("apps", data);
      assertEquals(original + suffix, i.get("InstallerUrl").asText());
    }
    i.put("InstallerUrl", original).putObject("Authentication").put("AuthenticationType", "microsoftEntraId");
    mirrors.rewrite("apps", data);
    assertEquals(original, i.get("InstallerUrl").asText());
  }

  @Test
  void privateSourceAdvertisesEntraForItselfAndItsBoundRawMirrorOnly() {
    var privateSource = new WingetAuthentication("apps", "api://fixture", "packages.read");
    var info = information("fixture");
    privateSource.describe("public", info);
    assertEquals("none", info.at("/Authentication/AuthenticationType").asText());
    privateSource.describe("apps", info);
    var authInfo = info.path("Authentication");
    assertEquals("microsoftEntraId", authInfo.path("AuthenticationType").asText());
    assertEquals("packages.read", authInfo.at("/MicrosoftEntraIdAuthenticationInfo/Scope").asText());
    var repositories = mock(RepositoryDao.class);
    when(repositories.findByName("files")).thenReturn(Optional.of(new RepositoryRecord(4L, "files",
        RepositoryFormat.RAW, RepositoryType.PROXY, "raw-proxy", true, 1L, null, "https://upstream.example/dist",
        null, null, null, false, Map.of())));
    var mirror = new WingetInstallerMirrors(repositories, "apps=files", "https://repo.example", privateSource);
    var doc = manifest("Vendor.App");
    mirror.rewrite("apps", doc);
    assertEquals(authInfo, doc.at("/Versions/0/Installers/0/Authentication"));
    var external = manifest("Vendor.App");
    ((ObjectNode) external.at("/Versions/0/Installers/0")).put("InstallerUrl", "https://publisher.example/app.exe");
    mirror.rewrite("apps", external);
    assertTrue(external.at("/Versions/0/Installers/0/Authentication").isMissingNode());
  }

  @Test
  void discoveryRejectsUnimplementedCapabilitiesWithoutCachingThem() throws Exception {
    for (var info : List.of(information("a").put("SourceAgreements", "agreement"),
        information("b").put("ServerSupportedVersions", "1.0.0"),
        information("c").<ObjectNode>set("Authentication", object().put("AuthenticationType", "microsoftEntraId")),
        information("d").<ObjectNode>set("RequiredPackageMatchFields", array().add("Market")),
        information("e").<ObjectNode>set("UnsupportedQueryParameters", array().add("Version")))) {
      when(http.fetchRest(any(), eq(VERSION), isNull())).thenReturn(response(200, envelope(info).toString(), "max-age=60"));
      assertEquals(502, assertThrows(Failure.class, () -> proxy.discover(remote, "1")).status);
    }
    verify(dao, never()).publish(any(), any(), any(), any(), any(), any(), any(), any());
  }

  @Test
  void proxyRevalidatesOnlyMatchingRepresentationsAndHonorsNoStore() throws Exception {
    var valid = manifest("Vendor.App");
    when(dao.cached(eq(2L), any(), any(), any(), anyString())).thenReturn(
        new WingetAssets.Cached(valid, "v1", 90, Long.MAX_VALUE),
        new WingetAssets.Cached(valid, "v1", 90, 0), new WingetAssets.Cached(valid, "v1", 90, 0), null);
    when(http.fetchRest(any(), eq(VERSION), isNull())).thenReturn(response(304, "", "max-age=45"),
        response(200, envelope(valid).toString(), "private, no-store"), response(304, "", "max-age=45"));
    assertEquals(valid, proxy.manifest(remote, "4", "Vendor.App", null, null));
    verifyNoInteractions(http);
    assertEquals(valid, proxy.manifest(remote, "4", "Vendor.App", null, null));
    verify(http).fetchRest(argThat(req -> "v1".equals(req.etag())), eq(VERSION), isNull());
    verify(dao).publish(any(), eq(remote), eq("4"), eq("Vendor.App"), any(), any(), anyString(), argThat(row -> row.ttlSeconds() == 45));
    assertEquals(valid, proxy.manifest(remote, "4", "Vendor.App", "1.0", null));
    verify(dao).publish(any(), eq(remote), eq("4"), eq("Vendor.App"), any(), any(), anyString(), argThat(row -> row.ttlSeconds() == 0));
    assertEquals(502, assertThrows(Failure.class, () -> proxy.manifest(remote, "4", "Vendor.App", "1.0", null)).status);
  }

  @Test
  void marketFirstPrimesOneFullRequestButDoesNotDependOnItsSuccess() throws Exception {
    var us = manifest("Vendor.App");
    ((ObjectNode) us.at("/Versions/0/Installers/0")).putObject("Markets").putArray("AllowedMarkets").add("US");
    var body = envelope(us).toString();
    when(http.fetchRest(any(), eq(VERSION), isNull())).thenReturn(
        response(200, body, "max-age=60"), response(502, "", "no-store"),
        response(200, body, "no-store"), response(200, body, "max-age=60"));
    var files = WingetInstaller.files(us);
    when(dao.availableInstallers(remote, files)).thenReturn(List.of()).thenReturn(files);
    for (int i = 0; i < 3; i++) assertEquals(us, proxy.manifest(remote, "1", "Vendor.App", "1.0", "US"));
    verify(http, times(3)).fetchRest(argThat(r -> r.url().endsWith("Vendor.App?Version=1.0&Market=US")),
        eq(VERSION), isNull());
    verify(http).fetchRest(argThat(r -> r.url().endsWith("Vendor.App?Version=1.0")), eq(VERSION), isNull());
    verify(dao, times(2)).availableInstallers(remote, files);
  }

  @Test
  void marketFillRequiresEveryEligibleVersionEvenWithAnOlderUnexpiredFullBatch() throws Exception {
    var first = manifest("Vendor.App");
    ((ObjectNode) first.at("/Versions/0/Installers/0")).putObject("Markets").putArray("AllowedMarkets").add("US");
    var both = first.deepCopy();
    both.withArray("Versions").add(((ObjectNode) first.at("/Versions/0")).deepCopy().put("PackageVersion", "2.0"));
    var market = both.deepCopy();
    var signed = ((ObjectNode) first.at("/Versions/0")).deepCopy().put("PackageVersion", "3.0");
    ((ObjectNode) signed.at("/Installers/0")).put("InstallerUrl", "https://upstream.example/dist/tool.msi?build=3");
    market.withArray("Versions").add(signed);
    var eligible = WingetInstaller.files(both);
    when(dao.availableInstallers(remote, eligible)).thenReturn(eligible.subList(0, 1)).thenReturn(eligible);
    when(dao.cached(eq(2L), eq("Vendor.App"), isNull(), isNull(), anyString()))
        .thenReturn(new WingetAssets.Cached(first, "old", 60, Long.MAX_VALUE));
    var response = envelope(market).toString();
    when(http.fetchRest(any(), eq(VERSION), isNull())).thenReturn(
        response(200, response, "max-age=60"), response(200, envelope(both).toString(), "max-age=60"),
        response(200, response, "max-age=60"));
    assertEquals(market, proxy.manifest(remote, "1", "Vendor.App", null, "US"));
    verify(dao).publish(any(), eq(remote), eq("1"), eq("Vendor.App"), isNull(), isNull(), anyString(),
        argThat(row -> both.equals(row.data())));
    // Once both eligible versions are present, the signed third version must not trigger a fetch.
    assertEquals(market, proxy.manifest(remote, "1", "Vendor.App", null, "US"));
    verify(http).fetchRest(argThat(r -> r.url().endsWith("/Vendor.App") && "old".equals(r.etag())), eq(VERSION), isNull());
    verify(dao, times(2)).availableInstallers(remote, eligible);
  }

  @Test
  void repeatUpstreamTokenAndLateFailureCannotPublishPartialSearchResults() throws Exception {
    var item = WingetSearch.project(manifest("Vendor.App")).get("Summary");
    String page = envelope(array().add(item)).put("ContinuationToken", "same").toString();
    when(http.fetchRest(any(), eq(VERSION), nullable(String.class))).thenReturn(response(200, page, ""),
        response(200, page, ""), response(200, page, ""), response(503, "sensitive detail", ""));
    for (int i = 0; i < 2; i++) {
      Failure error = assertThrows(Failure.class,
          () -> proxy.search(remote, bytes(object().put("FetchAllManifests", true)), new WingetProxyService.Budget()));
      assertEquals(502, error.status);
      assertFalse(error.getMessage().contains("sensitive"));
    }
  }

  @Test
  void groupMergesVersionsByMemberOrderAndStopsAfterExactHit() {
    var registry = mock(RepositoryRuntimeRegistry.class);
    var local = mock(WingetHostedService.class);
    var group = repo(3, RepositoryType.GROUP, hosted, remote);
    var upstream = mock(WingetProxyService.class);
    when(registry.resolveFreshById(3)).thenReturn(Optional.of(group));
    when(registry.resolveFreshById(2)).thenReturn(Optional.of(remote));
    when(dao.generation(remote)).thenReturn("4");
    var service = new WingetService(registry, dao, local, upstream, null, null, null,
        mock(WingetInstallerMirrors.class), auth);
    when(local.manifest(eq(1L), eq("Vendor.App"), nullable(String.class), isNull()))
        .thenAnswer(ignored -> manifest("Vendor.App"));
    var upstreamManifest = manifest("Vendor.App");
    ((ObjectNode) upstreamManifest.at("/Versions/0/DefaultLocale")).put("Publisher", "Other");
    upstreamManifest.withArray("Versions").addObject().put("PackageVersion", "2.0");
    when(upstream.manifest(remote, "4", "Vendor.App", null, null)).thenReturn(upstreamManifest);
    assertNotNull(service.manifest(group, alice, "Vendor.App", "1.0", null));
    verifyNoInteractions(upstream);
    ObjectNode result = service.manifest(group, alice, "Vendor.App", null, null);
    assertEquals(2, result.at("/Data/Versions").size());
    assertEquals("Tools", result.at("/Data/Versions/0/DefaultLocale/Publisher").textValue());
  }

  @Test
  void groupInstallerDigestSelectsTheRightMemberEvenWhenThePathsMatch() {
    var second = repo(2, RepositoryType.HOSTED);
    var group = repo(3, RepositoryType.GROUP, hosted, second);
    var registry = mock(RepositoryRuntimeRegistry.class);
    when(registry.resolveFreshById(group.id())).thenReturn(Optional.of(group));
    var local = mock(WingetHostedService.class);
    var later = manifest("Vendor.App");
    String digest = "a".repeat(64);
    ((ObjectNode) later.at("/Versions/0/Installers/0")).put("InstallerSha256", digest);
    when(local.manifest(1, "Vendor.App", "1.0", null)).thenReturn(manifest("Vendor.App"));
    when(local.manifest(2, "Vendor.App", "1.0", null)).thenReturn(later);
    var service = new WingetService(registry, dao, local, null, (s, p) -> AccessDecision.allow(),
        null, null, null, auth);
    String path = "Vendor.App/1.0/tool.msi";
    for (boolean head : List.of(false, true)) {
      var response = RepositoryResponse.noBody(200);
      when(dao.downloadInstaller(eq(second), any(), eq(head))).thenReturn(response);
      assertSame(response, service.file(group, alice, path, head, digest));
    }
    assertEquals(404, assertThrows(Failure.class, () ->
        service.file(group, alice, path, false, "b".repeat(64))).status);
    assertEquals(400, assertThrows(Failure.class, () -> service.file(group, alice, path, false, "bad")).status);
    verify(dao, never()).downloadInstaller(eq(hosted), any(), anyBoolean());
  }

  @Test
  void ineligibleProxyInstallerDoesNotMaskALaterHostedBrowseFile() {
    var group = repo(3, RepositoryType.GROUP, remote, hosted);
    var registry = mock(RepositoryRuntimeRegistry.class);
    when(registry.resolveFreshById(group.id())).thenReturn(Optional.of(group));
    var local = mock(WingetHostedService.class);
    var first = manifest("Vendor.App");
    ((ObjectNode) first.at("/Versions/0/Installers/0"))
        .put("InstallerUrl", "https://upstream.example/dist/tool.msi?build=1");
    when(dao.currentVersion(remote, "Vendor.App", "1.0")).thenReturn(first);
    when(local.manifest(1, "Vendor.App", "1.0", null)).thenReturn(manifest("Vendor.App"));
    var service = new WingetService(registry, dao, local, proxy, (s, p) -> AccessDecision.allow(),
        mock(RepositoryPathPolicy.class), null, null, auth);
    for (boolean head : List.of(false, true)) {
      var response = RepositoryResponse.noBody(200);
      when(dao.downloadInstaller(eq(hosted), any(), eq(head))).thenReturn(response);
      assertSame(response, service.file(group, alice, "Vendor.App/1.0/tool.msi", head));
    }
    verifyNoInteractions(http);
  }

  @Test
  void disablingMetadataCachingNeverUsesAnOldInstallerBinding() {
    var disabled = spy(remote);
    when(disabled.metadataMaxAgeMinutesOrDefault()).thenReturn(0);
    var registry = mock(RepositoryRuntimeRegistry.class);
    when(registry.resolveFreshById(remote.id())).thenReturn(Optional.of(disabled));
    var upstream = mock(WingetProxyService.class);
    var changed = manifest("Vendor.App");
    when(dao.generation(disabled)).thenReturn("new");
    when(upstream.manifest(disabled, "new", "Vendor.App", null, null)).thenReturn(changed);
    when(upstream.manifest(disabled, "new", "Vendor.App", null, "US")).thenReturn(changed);
    var service = new WingetService(registry, dao, null, upstream, (s, p) -> AccessDecision.allow(),
        mock(RepositoryPathPolicy.class), null, mock(WingetInstallerMirrors.class), auth);
    var result = service.manifest(remote, alice, "Vendor.App", null, null, "https://repo.example/repository/repo2");
    assertEquals("https://upstream.example/dist/tool.msi", result.at("/Data/Versions/0/Installers/0/InstallerUrl").asText());
    assertEquals(result, service.manifest(remote, alice, "Vendor.App", null, "US", "https://repo.example/repository/repo2"));
    assertEquals(404, assertThrows(Failure.class, () ->
        service.file(remote, alice, "Vendor.App/1.0/tool.msi", false)).status);
    verify(dao, never()).availableInstallers(any(), any());
    verify(dao, never()).marketInstallers(any(), any());
    verify(dao, never()).currentVersion(any(), anyString(), anyString());
  }

  @Test
  void groupDownloadsUseTheFirstMemberWithTheRequestedInstallerPath() {
    var second = repo(2, RepositoryType.HOSTED);
    var group = repo(3, RepositoryType.GROUP, hosted, second);
    var registry = mock(RepositoryRuntimeRegistry.class);
    when(registry.resolveFreshById(group.id())).thenReturn(Optional.of(group));
    var local = mock(WingetHostedService.class);
    var later = manifest("Vendor.App");
    ((ObjectNode) later.at("/Versions/0/Installers/0")).put("InstallerUrl", "https://example.org/later.msi");
    when(local.manifest(1, "Vendor.App", "1.0", null)).thenReturn(manifest("Vendor.App"));
    when(local.manifest(2, "Vendor.App", "1.0", null)).thenReturn(later);
    var service = new WingetService(registry, dao, local, null, (s, p) -> AccessDecision.allow(),
        null, null, null, auth);
    String path = "Vendor.App/1.0/later.msi";
    for (boolean head : List.of(false, true)) {
      var response = RepositoryResponse.noBody(200);
      when(dao.downloadInstaller(eq(second), any(), eq(head))).thenReturn(response);
      assertSame(response, service.file(group, alice, path, head));
    }
    verify(dao, never()).downloadInstaller(eq(hosted), any(), anyBoolean());
    assertEquals(404, assertThrows(Failure.class, () ->
        service.file(group, alice, "Vendor.App/1.0/missing.msi", false)).status);
    when(dao.downloadInstaller(eq(second), any(), eq(false))).thenThrow(new Failure(503, "Unavailable"));
    assertEquals(503, assertThrows(Failure.class, () -> service.file(group, alice, path, false)).status);
  }

  @Test
  void searchAuthorizesActualPathsBeforeApplyingResultCount() {
    var registry = mock(RepositoryRuntimeRegistry.class);
    when(registry.resolveFreshById(1)).thenReturn(Optional.of(hosted));
    when(dao.sourceIdentifier(hosted)).thenReturn("my-source");
    when(dao.scan(1, "", null, false, 128, null)).thenReturn(List.of(
        new WingetAssets.Row("vendor.a", WingetSearch.project(manifest("Vendor.A"))),
        new WingetAssets.Row("vendor.b", WingetSearch.project(manifest("Vendor.B")))));
    AccessDecisionService decisions = (subject, permission) ->
        permission.pathPattern().equals("packageManifests/Vendor.B")
            ? AccessDecision.allow() : AccessDecision.deny("selector");
    var service = new WingetService(registry, dao, null, null, decisions, mock(RepositoryPathPolicy.class),
        mock(CacheVersionDao.class), mock(WingetInstallerMirrors.class), auth);
    ObjectNode body = object().put("FetchAllManifests", true).put("MaximumResults", 1);
    var page = service.page(hosted, alice, body, null);
    assertEquals("Vendor.B", page.at("/Data/0/PackageIdentifier").textValue());
    assertFalse(page.has("ContinuationToken"));
    assertEquals(400, assertThrows(Failure.class, () -> service.page(hosted, alice, body, "bad")).status);
  }

  @Test
  void handlerSeparatesContractHeaderVersionFilterAndManagementMethods() throws Exception {
    var service = mock(WingetService.class);
    var handler = new WingetProtocolHandler(service, mock(WingetHostedService.class),
        mock(RepositoryRouteSupport.class));
    var request = new MockHttpServletRequest();
    request.setAttribute(AuthenticatedSubject.REQUEST_ATTRIBUTE, alice);
    request.addHeader("Version", VERSION);
    request.setParameter("Version", "1.0");
    request.setParameter("Market", "US");
    when(service.manifest(hosted, alice, "Vendor.App", "1.0", "US", null)).thenReturn(envelope(manifest("Vendor.App")));
    var context = new RepositoryProtocolRequest(hosted, "repo1", "packageManifests/Vendor.App", HttpMethod.GET,
        request, null, null);
    var response = handler.handle(context);
    assertEquals(200, response.getStatusCode().value());
    assertInstanceOf(StreamingResponseBody.class, response.getBody());
    request.setParameter("Channel", "beta");
    assertEquals(400, handler.handle(context).getStatusCode().value());
    var readOnly = handler.handle(new RepositoryProtocolRequest(remote, "repo2", "packageManifests/Vendor.App",
        HttpMethod.DELETE, request, null, null));
    assertEquals(405, readOnly.getStatusCode().value());
    assertEquals(Set.of(HttpMethod.GET), readOnly.getHeaders().getAllow());
  }

  @Test
  void handlerCommitsCompleteManifestsAndAuditsOnlySuccessfulMutations() throws Exception {
    var transactions = mock(PlatformTransactionManager.class);
    when(transactions.getTransaction(any())).thenAnswer(i -> new SimpleTransactionStatus());
    var repositories = mock(RepositoryDao.class);
    var audit = mock(SecurityAuditDao.class);
    var registry = mock(RepositoryRuntimeRegistry.class);
    when(registry.resolveFreshById(1)).thenReturn(Optional.of(hosted));
    when(dao.sourceIdentifier(hosted)).thenReturn("apps");
    AccessDecisionService allow = (subject, permission) -> AccessDecision.allow();
    var writer = new WingetHostedService(repositories, dao, allow, transactions, audit, auth);
    var service = new WingetService(registry, dao, writer, null, allow, null,
        mock(CacheVersionDao.class), mock(WingetInstallerMirrors.class), auth);
    var handler = new WingetProtocolHandler(service, writer,
        mock(RepositoryRouteSupport.class));
    assertFalse(handler.routes().isEmpty());
    when(repositories.lockByName("repo1")).thenReturn(Optional.of(record("ALLOW")));
    String path = "packageManifests/Vendor.App";
    var submitted = manifest("Vendor.App");
    var created = handler.handle(call("packageManifests", HttpMethod.POST, submitted));
    assertEquals(201, created.getStatusCode().value());
    var result = (ObjectNode) parse((byte[]) created.getBody()).get("Data");
    assertTrue(result.at("/Versions/0/Installers/0/InstallerIdentifier").isTextual());
    verify(dao).replace(eq(hosted), eq("Vendor.App"), isNull(), eq(result), eq("alice"), any());
    when(dao.document(eq(1L), eq("Vendor.App"), isNull(), anyBoolean())).thenReturn(result);
    when(dao.document(1, "vendor.app", null, true)).thenReturn(result);
    assertEquals(409, handler.handle(call("packageManifests", HttpMethod.POST, submitted)).getStatusCode().value());
    var out = new java.io.ByteArrayOutputStream();
    var get = handler.handle(call(path, HttpMethod.GET, null));
    ((StreamingResponseBody) get.getBody()).writeTo(out);
    assertEquals(result, parse(out.toByteArray()).get("Data"));
    for (String p : List.of("packages", "packages/Vendor.App", "packages/Vendor.App/versions",
        "packages/Vendor.App/versions/1.0/installers")) {
      assertEquals(200, handler.handle(call(p, HttpMethod.GET, null)).getStatusCode().value());
    }
    assertEquals(404, handler.handle(call("packages/vendor.app", HttpMethod.GET, null)).getStatusCode().value());
    assertEquals(201, handler.handle(call(path, HttpMethod.PUT, submitted)).getStatusCode().value());
    when(repositories.lockByName("repo1")).thenReturn(Optional.of(record("ALLOW_ONCE")));
    assertEquals(403, handler.handle(call(path, HttpMethod.PUT, submitted)).getStatusCode().value());
    assertEquals(204, handler.handle(call(path, HttpMethod.DELETE, null)).getStatusCode().value());
    verify(dao).replace(eq(hosted), eq("Vendor.App"), eq(result), isNull(), eq("alice"), any());
    verify(audit, times(3)).insert(any());
    verify(audit).insert(argThat(log -> log.method().equals("DELETE") && log.permission().equals("DELETE")
        && log.actorUserId().equals("alice") && log.status() == 204));
    verify(transactions, times(3)).commit(any());
    verify(transactions, times(2)).rollback(any());
    when(dao.document(1, "Vendor.App", null, true)).thenReturn(null);
    assertEquals(204, handler.handle(call(path, HttpMethod.GET, null)).getStatusCode().value());
  }

  private static RepositoryRecord record(String policy) {
    return new RepositoryRecord(1L, "repo1", RepositoryFormat.WINGET, RepositoryType.HOSTED,
        "winget-hosted", true, 1L, null, null, null, null, policy, false, Map.of());
  }

  private RepositoryProtocolRequest call(String path, HttpMethod method, ObjectNode body) {
    var request = new MockHttpServletRequest();
    request.setAttribute(AuthenticatedSubject.REQUEST_ATTRIBUTE, alice);
    if (body != null) {
      request.setContentType("application/json; charset=utf-8");
      request.setContent(bytes(body));
    }
    return new RepositoryProtocolRequest(hosted, hosted.name(), path, method, request, null, null);
  }

  @Test
  void writerAuthorizesTheNewChildAndRechecksRepositoryState() {
    var repositories = mock(RepositoryDao.class);
    var transactions = mock(PlatformTransactionManager.class);
    when(transactions.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
    var audit = mock(SecurityAuditDao.class);
    var attempted = new java.util.ArrayList<String>();
    AccessDecisionService deny = (subject, permission) -> {
      attempted.add(permission.pathPattern());
      return AccessDecision.deny("not granted");
    };
    var service = new WingetHostedService(repositories, dao, deny, transactions, audit, auth);
    String root = "packages/Vendor.App/versions";
    String resources = root + "/1.0/";
    var model = manifest("Vendor.App");
    var version = ((ObjectNode) model.at("/Versions/0")).deepCopy().without("Installers");
    var inputs = Map.of("packages", object().put("PackageIdentifier", "Vendor.App"),
        root, (ObjectNode) version, resources + "locales", object().put("PackageLocale", "en-GB"),
        resources + "installers", (ObjectNode) model.at("/Versions/0/Installers/0"));
    when(repositories.lockByName("repo1")).thenReturn(Optional.of(record("ALLOW")));
    inputs.forEach((path, data) -> assertEquals(403, assertThrows(Failure.class,
        () -> service.write(hosted, WingetResource.parse(path), path, data, alice, "127.0.0.1")).status));
    assertTrue(attempted.containsAll(List.of("packages/Vendor.App", root + "/1.0", resources + "locales/en-GB",
        resources + "installers/" + model.at("/Versions/0/Installers/0/InstallerIdentifier").textValue())));
    when(repositories.lockByName("repo1")).thenReturn(Optional.empty());
    assertEquals(404, assertThrows(Failure.class, () -> service.write(hosted, WingetResource.parse("packageManifests"),
        "packageManifests", model, alice, "127.0.0.1")).status);
    verifyNoInteractions(dao, audit);
  }

  @Test
  void publicInformationAndBoundedSearchRequestsHaveSeparateContracts() throws Exception {
    var registry = mock(RepositoryRuntimeRegistry.class);
    when(registry.resolveFreshById(1)).thenReturn(Optional.of(hosted));
    when(dao.sourceIdentifier(hosted)).thenReturn("stable");
    var service = new WingetService(registry, dao, null, null, null, null, mock(CacheVersionDao.class), null, auth);
    var handler = new WingetProtocolHandler(service, null,
        mock(RepositoryRouteSupport.class));
    var info = call("information", HttpMethod.GET, null);
    info.servletRequest().removeAttribute(AuthenticatedSubject.REQUEST_ATTRIBUTE);
    var out = new java.io.ByteArrayOutputStream();
    ((StreamingResponseBody) handler.handle(info).getBody()).writeTo(out);
    assertEquals("stable", parse(out.toByteArray()).at("/Data/SourceIdentifier").asText());
    var search = call("manifestSearch", HttpMethod.POST, object().put("FetchAllManifests", true));
    assertEquals(204, handler.handle(search).getStatusCode().value());
    var request = (MockHttpServletRequest) search.servletRequest();
    request.setContentType("text/plain");
    assertEquals(415, handler.handle(search).getStatusCode().value());
    request.setContentType("application/json");
    request.setContent(new byte[SEARCH_BYTES + 1]);
    assertEquals(413, handler.handle(search).getStatusCode().value());
    request.removeAttribute(AuthenticatedSubject.REQUEST_ATTRIBUTE);
    assertEquals(401, handler.handle(search).getStatusCode().value());
    assertEquals(405, handler.handle(call("manifestSearch", HttpMethod.GET, null)).getStatusCode().value());
    assertEquals(405, handler.handle(call("information", HttpMethod.POST, null)).getStatusCode().value());
  }

  @Test
  void onlyFreshExplicitlyShareablePagesCanBackAContinuation() throws Exception {
    var registry = mock(RepositoryRuntimeRegistry.class);
    when(registry.resolveFreshById(2)).thenReturn(Optional.of(remote));
    when(dao.generation(remote)).thenReturn("1");
    var routing = mock(RepositoryPathPolicy.class);
    when(routing.forInternalRead(remote, "manifestSearch")).thenReturn(remote);
    var service = new WingetService(registry, dao, null, proxy, (s, p) -> AccessDecision.allow(), routing,
        mock(CacheVersionDao.class), null, auth);
    var data = array();
    for (int i = 0; i < 102; i++) {
      data.add(WingetSearch.project(manifest("Vendor.P%03d".formatted(i))).get("Summary"));
    }
    var control = new java.util.concurrent.atomic.AtomicReference<>("max-age=60");
    when(http.fetchRest(any(), eq(VERSION), nullable(String.class))).thenAnswer(i -> {
      HttpRemoteFetcher.Request req = i.getArgument(0);
      if (req.url().endsWith("information")) return response(200, envelope(information("fixture")).toString(), "");
      if (i.getArgument(2) == null) {
        return response(200, envelope(array()).put("ContinuationToken", "next").toString(), "max-age=60");
      }
      return response(200, envelope(data).toString(), control.get());
    });
    var query = object().put("FetchAllManifests", true);
    String token = service.page(remote, alice, query, null).path("ContinuationToken").asText();
    var last = service.page(remote, alice, query, token);
    assertEquals(2, last.path("Data").size());
    ((ObjectNode) last.at("/Data/0")).put("Publisher", "mutated");
    assertEquals("Tools", service.page(remote, alice, query, token).at("/Data/0/Publisher").asText());
    verify(http).fetchRest(any(), eq(VERSION), eq("next"));
    verify(routing, times(2)).forInternalRead(remote, "packageManifests/Vendor.P101");
    var removed = data.remove(101);
    service.page(remote, alice, query, null);
    assertEquals(409, assertThrows(Failure.class, () -> service.page(remote, alice, query, token)).status);
    // An older local view cannot reject a valid cursor issued on another replica.
    data.add(removed);
    assertEquals(2, service.page(remote, alice, query, token).path("Data").size());
    for (var directive : List.of("private, max-age=60", "no-store", "max-age=0", "")) {
      control.set(directive);
      String current = service.page(remote, alice, query, null).path("ContinuationToken").asText();
      assertEquals(2, service.page(remote, alice, query, current).path("Data").size());
    }
    verify(http, times(12)).fetchRest(any(), eq(VERSION), eq("next"));
  }

  @Test
  void confirmedMissDuringLeaseAcquisitionStopsTheLoader() {
    var negative = mock(ProxyNegativeCache.class);
    var service = new WingetProxyService(http, dao, mock(SharedCache.class), negative, mock(KkRepoMetrics.class), fills());
    when(negative.isNotFoundCached(eq(remote), anyString())).thenReturn(false, true);
    assertNull(service.manifest(remote, "4", "Absent.Test", null, null));
    verify(negative, times(2)).isNotFoundCached(eq(remote), anyString());
    verify(dao, times(1)).cached(eq(2L), eq("Absent.Test"), isNull(), isNull(), anyString());
    verifyNoInteractions(http);
  }

  @Test
  void waitersReadCommittedResultsAndOnlyTheLeaseOwnerFetches() {
    var leases = mock(ProxyFetchLeaseDao.class);
    var fill = new WingetFetch(leases);
    assertEquals("committed", fill.fill(2, "same", () -> "committed", lease -> fail("duplicate fetch")));
    verify(leases).tryAcquireLease(eq(2L), eq("same"), anyString(), any());
    verify(leases, never()).releaseLease(anyLong(), anyString(), anyString(), anyLong());
    assertEquals("won race", fills().fill(2, "same", () -> "won race", lease -> fail("duplicate fetch")));
  }

  @Test
  void aFailedLoaderReleasesItsLeaseAndDoesNotShareTransientData() {
    var leases = mock(ProxyFetchLeaseDao.class);
    when(leases.tryAcquireLease(anyLong(), anyString(), anyString(), any())).thenAnswer(i ->
        Optional.of(new ProxyFetchLeaseDao.FetchLease(i.getArgument(0), i.getArgument(1), i.getArgument(2),
            1, i.getArgument(3), java.time.Instant.now())));
    var fill = new WingetFetch(leases);
    assertThrows(Failure.class, () -> fill.fill(2, "same", () -> null, lease -> {
      Thread.currentThread().interrupt();
      try {
        var error = assertThrows(Failure.class, () ->
            fill.fill(2, "same", () -> null, inner -> fail("waiter fetched")));
        assertEquals(503, error.status);
        assertTrue(Thread.currentThread().isInterrupted());
      } finally {
        Thread.interrupted();
      }
      throw new Failure(502, "upstream failed");
    }));
    assertEquals("next", fill.fill(2, "same", () -> null, lease -> "next"));
    verify(leases, times(2)).releaseLease(eq(2L), eq("same"), anyString(), eq(1L));
  }

  @Test
  void groupChecksRemoteViewRevisionsAndSelectorsOnResume() {
    var registry = mock(RepositoryRuntimeRegistry.class);
    var group = repo(3, RepositoryType.GROUP, hosted, remote);
    when(registry.resolveFreshById(3)).thenReturn(Optional.of(group));
    when(registry.resolveFreshById(2)).thenReturn(Optional.of(remote));
    var upstream = mock(WingetProxyService.class);
    var routing = mock(RepositoryPathPolicy.class);
    when(routing.forInternalRead(group, "manifestSearch")).thenReturn(group);
    when(routing.forInternalRead(remote, "packageManifests/Vendor.P001")).thenThrow(new RepositoryPathPolicy.Blocked());
    AccessDecisionService allow = (subject, permission) -> AccessDecision.allow();
    var versions = mock(CacheVersionDao.class);
    var service = new WingetService(registry, dao, null, upstream, allow, routing, versions, null, auth);
    var items = object();
    for (int i = 0; i < 103; i++) {
      var id = "Vendor.P%03d".formatted(i);
      items.set(key(id), WingetSearch.project(manifest(id)).get("Summary"));
    }
    var local = manifest("Vendor.P000");
    ((ObjectNode) local.at("/Versions/0")).put("PackageVersion", "2.0");
    when(dao.scan(1, "", null, false, 128, null)).thenReturn(List.of(
        new WingetAssets.Row("vendor.p000", WingetSearch.project(local))));
    when(upstream.search(eq(remote), any(), any())).thenReturn(items);
    var body = object().put("FetchAllManifests", true).put("MaximumResults", 101);
    var page = service.page(group, alice, body, null);
    assertEquals(100, page.get("Data").size());
    assertEquals(2, page.at("/Data/0/Versions").size());
    assertEquals("Vendor.P002", page.at("/Data/1/PackageIdentifier").asText());
    String token = page.get("ContinuationToken").asText();
    var last = service.page(group, alice, body, token);
    assertEquals(1, last.get("Data").size());
    assertEquals("Vendor.P101", last.at("/Data/0/PackageIdentifier").asText());
    assertFalse(last.has("ContinuationToken"));
    assertEquals(last, service.page(group, alice, body, token));
    verify(upstream, times(3)).search(eq(remote), argThat(raw -> !parse(raw).has("MaximumResults")), any());
    items.remove("vendor.p101");
    assertEquals(409, assertThrows(Failure.class, () -> service.page(group, alice, body, token)).status);
    when(versions.current("authz:global")).thenReturn(2L);
    assertEquals(409, assertThrows(Failure.class, () -> service.page(group, alice, body, token)).status);
    assertEquals(400, assertThrows(Failure.class,
        () -> service.page(group, alice, body, java.util.UUID.randomUUID().toString())).status);
  }

  @Test
  void proxyRespectsExpiryAndRejectsMismatchedRepresentations() throws Exception {
    var sample = envelope(manifest("Vendor.App"));
    var expired = new HttpRemoteFetcher.Result(200,
        Map.of("Content-Type", "application/json", "Expires", "Thu, 01 Jan 1970 00:00:00 GMT"),
        new ByteArrayInputStream(bytes(sample)));
    var invalid = new HttpRemoteFetcher.Result(200,
        Map.of("Content-Type", "application/json", "Expires", "invalid"),
        new ByteArrayInputStream(bytes(sample)));
    when(http.fetchRest(any(), eq(VERSION), isNull())).thenReturn(expired, invalid,
        response(200, sample.toString(), "max-age=invalid"), response(204, "", "max-age=30"),
        response(200, sample.toString(), "max-age=60"));
    for (int i = 0; i < 3; i++) assertNotNull(proxy.manifest(remote, "1", "Vendor.App", null, null));
    verify(dao, times(3)).publish(any(), eq(remote), eq("1"), eq("Vendor.App"), any(), any(), anyString(),
        argThat(row -> row.ttlSeconds() == 0));
    assertNull(proxy.manifest(remote, "1", "Absent.App", null, null));
    verify(dao).publish(any(), eq(remote), eq("1"), eq("Absent.App"), any(), any(), anyString(), argThat(row -> row.data() == null));
    assertEquals(502, assertThrows(Failure.class,
        () -> proxy.manifest(remote, "1", "Another.App", null, null)).status);
    verify(dao, never()).publish(any(), any(), any(), eq("Another.App"), any(), any(), any(), any());
  }

  @Test
  void proxyValidatesCanonicalReadPermissionAndMergesOverlappingUpstreamPages() throws Exception {
    var registry = mock(RepositoryRuntimeRegistry.class);
    when(registry.resolveFreshById(2)).thenReturn(Optional.of(remote));
    when(dao.generation(remote)).thenReturn("1");
    var upstream = mock(WingetProxyService.class);
    when(upstream.manifest(remote, "1", "vendor.app", null, null)).thenReturn(manifest("Vendor.App"));
    AccessDecisionService selective = (subject, permission) ->
        permission.pathPattern().equals("packageManifests/Vendor.App")
            ? AccessDecision.deny("not granted") : AccessDecision.allow();
    var service = new WingetService(registry, dao, null, upstream, selective, null, null, null, auth);
    assertEquals(403, assertThrows(Failure.class,
        () -> service.manifest(remote, alice, "vendor.app", null, null)).status);
    var one = WingetSearch.project(manifest("Vendor.App")).get("Summary");
    var two = one.deepCopy();
    ((ObjectNode) two.at("/Versions/0")).put("PackageVersion", "2.0");
    when(http.fetchRest(any(), eq(VERSION), nullable(String.class))).thenReturn(
        response(200, envelope(array().add(one)).put("ContinuationToken", "opaque").toString(), ""),
        response(200, envelope(array().add(two)).toString(), ""));
    var results = proxy.search(remote, bytes(object().put("FetchAllManifests", true)), new WingetProxyService.Budget());
    assertEquals(2, results.at("/vendor.app/Versions").size());
    verify(http).fetchRest(any(), eq(VERSION), eq("opaque"));
  }

  @Test
  void directProxyLimitsVisibleResultsAfterRoutingAndReadChecks() {
    var registry = mock(RepositoryRuntimeRegistry.class);
    when(registry.resolveFreshById(2)).thenReturn(Optional.of(remote));
    when(dao.generation(remote)).thenReturn("1");
    var routing = mock(RepositoryPathPolicy.class);
    when(routing.forInternalRead(remote, "manifestSearch")).thenReturn(remote);
    when(routing.forInternalRead(remote, "packageManifests/Vendor.A")).thenThrow(new RepositoryPathPolicy.Blocked());
    AccessDecisionService decisions = (subject, permission) ->
        permission.pathPattern().equals("packageManifests/Vendor.B")
            ? AccessDecision.deny("not granted") : AccessDecision.allow();
    var upstream = mock(WingetProxyService.class);
    when(upstream.search(eq(remote), any(), any())).thenAnswer(i -> {
      var query = parse(i.getArgument(1));
      var results = object();
      for (var name : List.of("Vendor.A", "Vendor.B", "Vendor.C", "Vendor.D")) {
        results.set(key(name), WingetSearch.project(manifest(name)).get("Summary"));
        if (query.path("MaximumResults").asInt() == results.size()) break;
      }
      return results;
    });
    var service = new WingetService(registry, dao, null, upstream, decisions, routing,
        mock(CacheVersionDao.class), null, auth);
    var body = object().put("FetchAllManifests", true).put("MaximumResults", 1);
    var page = service.page(remote, alice, body, null);
    assertNotNull(page);
    assertEquals(1, page.get("Data").size());
    assertEquals("Vendor.C", page.at("/Data/0/PackageIdentifier").textValue());
    assertFalse(page.has("ContinuationToken"));
    assertEquals(1, body.get("MaximumResults").intValue());
    verify(upstream).search(eq(remote), argThat(raw -> !parse(raw).has("MaximumResults")), any());
  }

  @Test
  void getAndHeadStreamTheVersionFileThroughTheNormalRouteSupport() throws Exception {
    var service = mock(WingetService.class);
    String path = "Vendor.App/1.0/tool.msi";
    byte[] content = { 1, 2, 3 };
    when(service.file(eq(hosted), eq(alice), eq(path), anyBoolean(), isNull())).thenAnswer(call ->
        RepositoryResponse.bytes(200, content, "application/octet-stream", null, null, call.getArgument(3)));
    var handler = new WingetProtocolHandler(service, null, new RepositoryRouteSupport(null, null));
    var head = handler.handle(call(path, HttpMethod.HEAD, null));
    assertEquals(content.length, head.getHeaders().getContentLength());
    assertNull(head.getBody());
    var out = new java.io.ByteArrayOutputStream();
    var get = handler.handle(call(path, HttpMethod.GET, null));
    ((StreamingResponseBody) get.getBody()).writeTo(out);
    assertArrayEquals(content, out.toByteArray());
    assertEquals(405, handler.handle(call(path, HttpMethod.PUT, null)).getStatusCode().value());
    verify(service).file(hosted, alice, path, true, null);
    verify(service).file(hosted, alice, path, false, null);
  }

  @Test
  void proxyDiscoversTheContractAndOnlyOverridesCacheHeadersForShareableResponses() throws Exception {
    var source = spy(remote);
    doReturn(false).when(source).respectUpstreamCacheControl();
    var cache = mock(SharedCache.class);
    var service = new WingetProxyService(http, dao, cache, new ProxyNegativeCache(cache, true, 5),
        mock(KkRepoMetrics.class), fills());
    var info = information("fixture");
    info.putArray("UnsupportedQueryParameters").add("Channel");
    String data = envelope(manifest("Vendor.App")).toString();
    when(http.fetchRest(any(), eq(VERSION), isNull())).thenReturn(
        response(200, envelope(info).toString(), "max-age=60"),
        response(200, data, "no-store"),
        response(200, data, "private, max-age=60"));
    service.discover(remote, "1");
    verify(cache).putString(eq("winget-information"), anyString(), eq("ok"), eq(java.time.Duration.ofSeconds(60)));
    for (int i = 0; i < 2; i++) {
      assertNotNull(service.manifest(source, "1", "Vendor.App", null, null));
    }
    var writes = org.mockito.ArgumentCaptor.forClass(WingetAssets.Cached.class);
    verify(dao, times(2)).publish(any(), eq(source), eq("1"), eq("Vendor.App"), isNull(), isNull(), anyString(),
        writes.capture());
    assertEquals(List.of(3600L, 0L), writes.getAllValues().stream().map(WingetAssets.Cached::ttlSeconds).toList());
  }
}
