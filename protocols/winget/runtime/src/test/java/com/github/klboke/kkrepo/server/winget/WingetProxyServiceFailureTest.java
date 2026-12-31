package com.github.klboke.kkrepo.server.winget;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.persistence.jdbc.api.WingetDao;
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
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.dao.DuplicateKeyException;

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

    WingetSearchPage page = proxy.search(runtime(60), request(10), new byte[0], WingetSearchCursor.START, 10);

    assertTrue(page.packages().isEmpty());
  }

  @Test
  void searchPropagatesUpstreamErrorsWithoutFetchedPages() throws Exception {
    when(fetcher.fetch(any())).thenReturn(result(503, "{}"));

    assertEquals(502, assertThrows(WingetException.class,
        () -> proxy.search(runtime(60), request(10), new byte[0], WingetSearchCursor.START, 10)).status());
  }

  @Test
  void searchTruncatesThePageToTheClientLimit() throws Exception {
    when(fetcher.fetch(any())).thenReturn(result(200, """
        {"Data":[
          {"PackageIdentifier":"A.One","PackageName":"One","Publisher":"A","Versions":[{"PackageVersion":"1.0.0"}]},
          {"PackageIdentifier":"B.Two","PackageName":"Two","Publisher":"B","Versions":[{"PackageVersion":"1.0.0"}]},
          {"PackageIdentifier":"C.Three","PackageName":"Three","Publisher":"C","Versions":[{"PackageVersion":"1.0.0"}]}]}
        """));

    WingetSearchPage truncated = proxy.search(runtime(60), request(10), new byte[0], WingetSearchCursor.START, 2);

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

    WingetSearchPage page = proxy.search(runtime(60), request(10), new byte[0], WingetSearchCursor.START, 10);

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

  @Test
  void aCacheWriteLostToAnotherReplicaStillServesTheUpstreamManifest() throws Exception {
    // Two replicas caching the same package race on the unique key. Only the store fails.
    WingetDao racing = mock(WingetDao.class);
    doThrow(new DuplicateKeyException("race")).when(racing).insert(any());
    WingetProxyService replica = new WingetProxyService(
        racing, new WingetHostedService(racing, mapper), fetcher, mapper);
    when(fetcher.fetch(any())).thenReturn(result(200,
        "{\"Data\":" + manifestJson("Contoso.Tool", "1.0.0") + "}"));

    assertEquals(List.of("1.0.0"),
        versions(replica.manifest(runtime(60), "Contoso.Tool", null, null)));
    verify(racing).insert(any());
  }

  @Test
  void anInvalidUpstreamManifestIsAnUpstreamErrorAndIsNotCached() throws Exception {
    for (String body : List.of("{\"Data\":[]}", "{\"Data\":{\"PackageIdentifier\":\"Contoso.Tool\"}}",
        "not json")) {
      when(fetcher.fetch(any())).thenReturn(result(200, body));
      assertEquals(502, assertThrows(WingetException.class,
          () -> proxy.manifest(runtime(60), "Contoso.Tool", null, null)).status(), body);
    }
    assertTrue(dao.rows.isEmpty());
  }

  @Test
  void anOversizedUpstreamResponseIsAnUpstreamErrorNotAClientOne() throws Exception {
    when(fetcher.fetch(any())).thenAnswer(invocation -> new HttpRemoteFetcher.Result(
        200, Map.of(), new java.io.InputStream() {
          @Override
          public int read() {
            return ' ';
          }

          @Override
          public int read(byte[] buffer, int offset, int length) {
            return length;
          }
        }));

    assertEquals(502, assertThrows(WingetException.class,
        () -> proxy.manifest(runtime(60), "Contoso.Tool", null, null)).status());
    assertEquals(502, assertThrows(WingetException.class,
        () -> proxy.search(runtime(60), request(10), new byte[0], WingetSearchCursor.START, 10)).status());
  }

  @Test
  void upstreamNoContentMeansTheManifestDoesNotExist() throws Exception {
    when(fetcher.fetch(any())).thenReturn(result(204, ""));

    assertEquals(404, assertThrows(WingetException.class,
        () -> proxy.manifest(runtime(60), "Contoso.Tool", null, null)).status());
  }

  @Test
  void aMissingRemoteUrlIsReportedAsUnavailable() {
    for (String url : Arrays.asList(null, " ")) {
      assertEquals(503, assertThrows(WingetException.class,
          () -> proxy.manifest(runtime(60, url), "Contoso.Tool", null, null)).status());
      assertEquals(503, assertThrows(WingetException.class,
          () -> proxy.search(runtime(60, url), request(10), new byte[0], WingetSearchCursor.START, 10)).status());
    }
  }

  @Test
  void anUnreadableSearchResponseFallsBackToTheWholeCachedCatalog() throws Exception {
    // More packages than one stored page, so the fallback has to follow the stored cursor.
    for (int i = 0; i < 1005; i++) {
      hosted.cache(runtime(60), manifest("Contoso.Tool" + i, "1.0.0"));
    }
    when(fetcher.fetch(any())).thenReturn(result(200, "{\"Data\":{}}"));

    WingetSearchPage page = proxy.search(runtime(60),
        WingetSearchRequest.parse(mapper.readTree("{}")), new byte[0], WingetSearchCursor.START, null);

    assertEquals(1005, page.packages().stream()
        .map(pkg -> pkg.packageIdentifier()).distinct().count());
    assertEquals(1005, page.packages().size());
    assertNull(page.next());
  }

  @ParameterizedTest
  @ValueSource(ints = {204, 404})
  void aTokenAnsweredWithNoMoreResultsKeepsTheEarlierPages(int status) throws Exception {
    when(fetcher.fetch(any())).thenAnswer(invocation ->
        invocation.getArgument(0, HttpRemoteFetcher.Request.class).extraHeaders().isEmpty()
            ? result(200, searchPage("Contoso.Tool", "next")) : result(status, ""));

    WingetSearchPage page = proxy.search(runtime(60), request(10), new byte[0], WingetSearchCursor.START, 10);

    assertEquals(List.of("Contoso.Tool"), identifiers(page));
    assertNull(page.next());
  }

  @Test
  void upstreamTokensThatCycleEndTheSearch() throws Exception {
    when(fetcher.fetch(any())).thenAnswer(invocation -> {
      String token = invocation.getArgument(0, HttpRemoteFetcher.Request.class)
          .extraHeaders().get("ContinuationToken");
      upstreamUrls.add(String.valueOf(token));
      return result(200, searchPage("Contoso.Tool" + token, "a".equals(token) ? "b" : "a"));
    });

    WingetSearchPage page = proxy.search(runtime(60),
        WingetSearchRequest.parse(mapper.readTree("{}")), new byte[0], WingetSearchCursor.START, null);

    assertEquals(List.of("null", "a", "b"), upstreamUrls);
    assertEquals(3, page.packages().size());
    assertNull(page.next());
  }

  @Test
  void aFailedContinuationIsNotAnsweredFromTheStartOfTheCache() throws Exception {
    hosted.cache(runtime(60), manifest("Cached.Tool", "1.0.0"));
    when(fetcher.fetch(any())).thenThrow(new IOException("down"));

    assertEquals(502, assertThrows(WingetException.class,
        () -> proxy.search(runtime(60), request(10), new byte[0],
            WingetSearchCursor.upstream("page-11"), 10)).status());
  }

  private static String searchPage(String identifier, String token) {
    return """
        {"Data":[{"PackageIdentifier":"%s","PackageName":"Tool","Publisher":"Contoso",
          "Versions":[{"PackageVersion":"1.0.0"}]}],"ContinuationToken":"%s"}
        """.formatted(identifier, token);
  }

  private static List<String> identifiers(WingetSearchPage page) {
    return page.packages().stream().map(pkg -> pkg.packageIdentifier()).toList();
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
           "DefaultLocale":{"PackageLocale":"en-US","Publisher":"%s","PackageName":"%s Tool","ShortDescription":"Contoso tool for tests"},
           "Installers":[{"InstallerType":"msi","Architecture":"x64","InstallerUrl":"https://contoso.example/setup.msi","InstallerSha256":"9f86d081884c7d659a2feaa0c55ad015a3bf4f1b2b0b822cd15d6c15b0f00a08"}]}
          """.formatted(identifier, versions[i], publisher, publisher));
    }
    return body.append("]}").toString();
  }
}
