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
import com.github.klboke.kkrepo.persistence.jdbc.api.RepositoryDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.WingetDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.RepositoryRecord;
import com.github.klboke.kkrepo.protocol.winget.WingetSearch;
import com.github.klboke.kkrepo.server.routing.RepositoryProtocolRequest;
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
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

class WingetRuntimeTest {
  private final WingetDao dao = mock(WingetDao.class);
  private final HttpRemoteFetcher http = mock(HttpRemoteFetcher.class);
  private final WingetProxyService proxy = new WingetProxyService(
      http, dao, new ProxyNegativeCache(null, true, 5), mock(KkRepoMetrics.class));
  private final RepositoryRuntime hosted = repo(1, RepositoryType.HOSTED);
  private final RepositoryRuntime remote = repo(2, RepositoryType.PROXY);
  private final AuthenticatedSubject alice = new AuthenticatedSubject("default", "alice", "default", null,
      new PermissionSubject("default", "alice", Set.of(), null));

  private static RepositoryRuntime repo(long id, RepositoryType type, RepositoryRuntime... members) {
    return new RepositoryRuntime(id, "repo" + id, RepositoryFormat.WINGET, type, "winget-" + type,
        true, 1L, "ALLOW", null, null, false, "https://upstream.example/api", 60, 60, List.of(members));
  }

  private static ObjectNode manifest(String name) {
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
  void onlyAnExplicitHttpsRawMirrorMayRewriteAnInstaller() {
    var repositories = mock(RepositoryDao.class);
    var raw = new RepositoryRecord(4L, "files", RepositoryFormat.RAW, RepositoryType.PROXY, "raw-proxy",
        true, 1L, null, "https://upstream.example/dist", null, null, null, false, Map.of());
    when(repositories.findByName("files")).thenReturn(Optional.of(raw));
    assertThrows(IllegalArgumentException.class,
        () -> new WingetInstallerMirrors(repositories, "apps=files", "http://repo.example"));
    var mirrors = new WingetInstallerMirrors(repositories, "apps=files", "https://repo.example/context/");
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
  void discoveryRejectsUnimplementedCapabilitiesWithoutCachingThem() throws Exception {
    for (var info : List.of(information("a").put("SourceAgreements", "agreement"),
        information("b").put("ServerSupportedVersions", "1.0.0"),
        information("c").<ObjectNode>set("Authentication", object().put("AuthenticationType", "microsoftEntraId")),
        information("d").<ObjectNode>set("RequiredPackageMatchFields", array().add("Market")),
        information("e").<ObjectNode>set("UnsupportedQueryParameters", array().add("Version")))) {
      when(http.fetchRest(any(), eq(VERSION), isNull())).thenReturn(response(200, envelope(info).toString(), "max-age=60"));
      assertEquals(502, assertThrows(Failure.class, () -> proxy.discover(remote, 1)).status);
    }
    verify(dao, never()).cache(anyLong(), anyLong(), any(), any(), any());
  }

  @Test
  void proxyRevalidatesOnlyMatchingRepresentationsAndHonorsNoStore() throws Exception {
    var valid = manifest("Vendor.App");
    when(dao.cached(eq(2L), anyString())).thenReturn(
        Optional.of(new WingetDao.Cached(valid.toString(), "v1", 90, Long.MAX_VALUE)),
        Optional.of(new WingetDao.Cached(valid.toString(), "v1", 90, 0)), Optional.empty());
    when(http.fetchRest(any(), eq(VERSION), isNull())).thenReturn(response(304, "", "max-age=45"),
        response(200, envelope(valid).toString(), "private, no-store"), response(304, "", "max-age=45"));
    assertEquals(valid, proxy.manifest(remote, 4, "Vendor.App", null, null));
    verifyNoInteractions(http);
    assertEquals(valid, proxy.manifest(remote, 4, "Vendor.App", null, null));
    verify(http).fetchRest(argThat(req -> "v1".equals(req.etag())), eq(VERSION), isNull());
    verify(dao).cache(eq(2L), eq(4L), anyString(), eq("vendor.app"), argThat(row -> row.ttlSeconds() == 45));
    assertEquals(valid, proxy.manifest(remote, 4, "Vendor.App", "1.0", null));
    verify(dao).cache(eq(2L), eq(4L), anyString(), eq("vendor.app"), argThat(row -> row.ttlSeconds() == 0));
    assertEquals(502, assertThrows(Failure.class, () -> proxy.manifest(remote, 4, "Vendor.App", "1.0", null)).status);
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
    when(dao.source(2)).thenReturn(new WingetDao.Source("fixture", 4));
    var service = new WingetService(registry, dao, local, upstream, null, null, null,
        mock(WingetInstallerMirrors.class));
    when(local.manifest(eq(1L), eq("Vendor.App"), nullable(String.class), isNull()))
        .thenAnswer(ignored -> manifest("Vendor.App"));
    var upstreamManifest = manifest("Vendor.App");
    ((ObjectNode) upstreamManifest.at("/Versions/0/DefaultLocale")).put("Publisher", "Other");
    upstreamManifest.withArray("Versions").addObject().put("PackageVersion", "2.0");
    when(upstream.manifest(remote, 4, "Vendor.App", null, null)).thenReturn(upstreamManifest);
    assertNotNull(service.manifest(group, alice, "Vendor.App", "1.0", null));
    verifyNoInteractions(upstream);
    ObjectNode result = service.manifest(group, alice, "Vendor.App", null, null);
    assertEquals(2, result.at("/Data/Versions").size());
    assertEquals("Tools", result.at("/Data/Versions/0/DefaultLocale/Publisher").textValue());
  }

  @Test
  void searchAuthorizesActualPathsBeforeApplyingResultCount() {
    var registry = mock(RepositoryRuntimeRegistry.class);
    when(registry.resolveFreshById(1)).thenReturn(Optional.of(hosted));
    when(dao.source(1)).thenReturn(new WingetDao.Source("my-source", 5));
    when(dao.scan(1, "", null, null, false, 128)).thenReturn(List.of(
        new WingetDao.Row("vendor.a", WingetSearch.project(manifest("Vendor.A")).toString()),
        new WingetDao.Row("vendor.b", WingetSearch.project(manifest("Vendor.B")).toString())));
    AccessDecisionService decisions = (subject, permission) ->
        permission.pathPattern().equals("packageManifests/Vendor.B")
            ? AccessDecision.allow() : AccessDecision.deny("selector");
    var service = new WingetService(registry, dao, null, null, decisions, mock(RepositoryPathPolicy.class),
        mock(CacheVersionDao.class), mock(WingetInstallerMirrors.class));
    ObjectNode body = object().put("FetchAllManifests", true).put("MaximumResults", 1);
    var page = service.page(hosted, alice, body, null);
    assertEquals("Vendor.B", page.at("/Data/0/PackageIdentifier").textValue());
    assertFalse(page.has("ContinuationToken"));
    assertEquals(400, assertThrows(Failure.class, () -> service.page(hosted, alice, body, "bad")).status);
  }

  @Test
  void handlerSeparatesContractHeaderVersionFilterAndManagementMethods() throws Exception {
    var service = mock(WingetService.class);
    var handler = new WingetProtocolHandler(service, mock(WingetHostedService.class));
    var request = new MockHttpServletRequest();
    request.setAttribute(AuthenticatedSubject.REQUEST_ATTRIBUTE, alice);
    request.addHeader("Version", VERSION);
    request.setParameter("Version", "1.0");
    request.setParameter("Market", "US");
    when(service.manifest(hosted, alice, "Vendor.App", "1.0", "US")).thenReturn(envelope(manifest("Vendor.App")));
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
}
