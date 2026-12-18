package com.github.klboke.kkrepo.server.winget;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.protocol.winget.WingetException;
import com.github.klboke.kkrepo.protocol.winget.WingetManifest;
import com.github.klboke.kkrepo.protocol.winget.WingetManifestParser;
import com.github.klboke.kkrepo.protocol.winget.WingetSearchRequest;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import com.github.klboke.kkrepo.server.runtime.proxy.HttpRemoteFetcher;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Failure paths of the WinGet proxy: stale cache fallback, upstream errors and page limits. */
class WingetProxyServiceFailureTest {
  private static final String UPSTREAM = "https://upstream.example/api";

  private final ObjectMapper mapper = new ObjectMapper();
  private final WingetManifestParser parser = new WingetManifestParser();
  private final FakeWingetDao dao = new FakeWingetDao();
  private final WingetHostedService hosted = new WingetHostedService(dao, mapper);
  private final HttpRemoteFetcher fetcher = mock(HttpRemoteFetcher.class);
  private final WingetProxyService proxy = new WingetProxyService(dao, hosted, fetcher, mapper);
  private final List<String> upstreamUrls = new ArrayList<>();

  @Test
  void servesTheStaleCacheWhenUpstreamManifestFails() throws Exception {
    hosted.cache(runtime(0), manifest("Contoso.Tool", "1.0.0"));
    when(fetcher.fetch(any())).thenThrow(new IOException("upstream down"));

    WingetManifest stale = proxy.manifest(runtime(0), "Contoso.Tool", null, null);

    assertEquals(List.of("1.0.0"), versions(stale));
  }

  @Test
  void mapsManifestUpstreamFailuresToTheStableErrors() throws Exception {
    when(fetcher.fetch(any())).thenReturn(result(404, "{}"));
    assertEquals(404, assertThrows(WingetException.class,
        () -> proxy.manifest(runtime(60), "Contoso.Tool", null, null)).status());

    when(fetcher.fetch(any())).thenReturn(result(500, "{}"));
    assertEquals(502, assertThrows(WingetException.class,
        () -> proxy.manifest(runtime(60), "Contoso.Tool", null, null)).status());

    when(fetcher.fetch(any())).thenThrow(new IOException("down"));
    assertEquals(502, assertThrows(WingetException.class,
        () -> proxy.manifest(runtime(60), "Contoso.Tool", null, null)).status());
  }

  @Test
  void rejectsAManifestForAnotherIdentifier() throws Exception {
    when(fetcher.fetch(any())).thenReturn(result(200,
        "{\"Data\":" + manifestJson("Fabrikam.Other", "1.0.0") + "}"));

    WingetException error = assertThrows(WingetException.class,
        () -> proxy.manifest(runtime(60), "Contoso.Tool", null, null));

    assertEquals(502, error.status());
  }

  @Test
  void filteredLookupsForwardTheQueryAndDoNotReplaceTheCache() throws Exception {
    when(fetcher.fetch(any())).thenAnswer(invocation -> {
      upstreamUrls.add(invocation.getArgument(0, HttpRemoteFetcher.Request.class).url());
      return result(200, "{\"Data\":" + manifestJson("Contoso.Tool", "1.0.0", "2.0.0") + "}");
    });

    WingetManifest byVersion = proxy.manifest(runtime(60), "Contoso.Tool", "2.0.0", null);
    assertEquals(List.of("2.0.0"), versions(byVersion));
    assertTrue(upstreamUrls.getFirst().contains("Version=2.0.0"));

    WingetManifest byChannel = proxy.manifest(runtime(60), "Contoso.Tool", null, "beta");
    assertTrue(versions(byChannel).isEmpty());
    assertTrue(upstreamUrls.getLast().contains("Channel=beta"));
    assertTrue(dao.rows.isEmpty());
  }

  @Test
  void searchReturnsAnEmptyPageWhenUpstreamHasNoPackage() throws Exception {
    when(fetcher.fetch(any())).thenReturn(result(404, "{}"));

    WingetSearchPage page = proxy.search(runtime(60), request(10), new byte[0], 10);

    assertTrue(page.packages().isEmpty());
  }

  @Test
  void searchPropagatesUpstreamErrorsWithoutFetchedPages() throws Exception {
    when(fetcher.fetch(any())).thenReturn(result(503, "{}"));

    assertEquals(502, assertThrows(WingetException.class,
        () -> proxy.search(runtime(60), request(10), new byte[0], 10)).status());
  }

  @Test
  void searchTruncatesThePageToTheClientLimit() throws Exception {
    when(fetcher.fetch(any())).thenReturn(result(200, """
        {"Data":[
          {"PackageIdentifier":"A.One","PackageName":"One","Publisher":"A","Versions":[{"PackageVersion":"1.0.0"}]},
          {"PackageIdentifier":"B.Two","PackageName":"Two","Publisher":"B","Versions":[{"PackageVersion":"1.0.0"}]},
          {"PackageIdentifier":"C.Three","PackageName":"Three","Publisher":"C","Versions":[{"PackageVersion":"1.0.0"}]}]}
        """));

    WingetSearchPage truncated = proxy.search(runtime(60), request(10), new byte[0], 2);

    assertEquals(2, truncated.packages().size());
  }

  @Test
  void searchKeepsTheFetchedPagesWhenALaterPageFails() throws Exception {
    String pageOne = """
        {"Data":[{"PackageIdentifier":"Contoso.Tool","PackageName":"Contoso Tool",
          "Publisher":"Contoso","Versions":[{"PackageVersion":"1.0.0"}]}],
         "ContinuationToken":"next"}
        """;
    when(fetcher.fetch(any())).thenAnswer(invocation -> {
      HttpRemoteFetcher.Request outbound = invocation.getArgument(0, HttpRemoteFetcher.Request.class);
      if (outbound.extraHeaders().isEmpty()) return result(200, pageOne);
      throw new IOException("page two down");
    });

    WingetSearchPage page = proxy.search(runtime(60), request(10), new byte[0], 10);

    assertEquals(1, page.packages().size());
    assertEquals("Contoso.Tool", page.packages().getFirst().packageIdentifier());
  }

  @Test
  void normalizesTheConfiguredRemoteUrl() throws Exception {
    when(fetcher.fetch(any())).thenAnswer(invocation -> {
      upstreamUrls.add(invocation.getArgument(0, HttpRemoteFetcher.Request.class).url());
      return result(404, "{}");
    });

    assertThrows(WingetException.class,
        () -> proxy.manifest(runtime(60, UPSTREAM + "/"), "Contoso.Tool", null, null));

    assertEquals("https://upstream.example/api/packageManifests/Contoso.Tool",
        upstreamUrls.getFirst());
  }

  private static RepositoryRuntime runtime(int contentMaxAgeMinutes) {
    return runtime(contentMaxAgeMinutes, UPSTREAM);
  }

  private static RepositoryRuntime runtime(int contentMaxAgeMinutes, String remoteUrl) {
    return new RepositoryRuntime(
        2L, "winget-proxy", RepositoryFormat.WINGET, RepositoryType.PROXY, "winget-proxy",
        true, 1L, null, null, null, true, remoteUrl, contentMaxAgeMinutes, 30, true, null,
        List.of());
  }

  private WingetSearchRequest request(int maximumResults) throws Exception {
    return WingetSearchRequest.parse(
        mapper.readTree("{\"MaximumResults\":" + maximumResults + "}"));
  }

  private static HttpRemoteFetcher.Result result(int status, String body) {
    return new HttpRemoteFetcher.Result(
        status, Map.of(), new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8)));
  }

  private static List<String> versions(WingetManifest manifest) {
    return manifest.versions().stream().map(version -> version.packageVersion()).sorted().toList();
  }

  private WingetManifest manifest(String identifier, String... versions) throws Exception {
    return parser.parse(mapper.readTree(manifestJson(identifier, versions)));
  }

  private static String manifestJson(String identifier, String... versions) {
    String publisher = identifier.substring(0, identifier.indexOf('.'));
    StringBuilder body = new StringBuilder(
        "{\"PackageIdentifier\":\"" + identifier + "\",\"Versions\":[");
    for (int i = 0; i < versions.length; i++) {
      if (i > 0) body.append(',');
      body.append("""
          {"PackageIdentifier":"%s","PackageVersion":"%s",
           "DefaultLocale":{"PackageLocale":"en-US","Publisher":"%s","PackageName":"%s Tool"},
           "Installers":[{"InstallerType":"msi"}]}
          """.formatted(identifier, versions[i], publisher, publisher));
    }
    return body.append("]}").toString();
  }
}
