package com.github.klboke.kkrepo.server.winget;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.persistence.jdbc.api.WingetDao;
import com.github.klboke.kkrepo.protocol.winget.WingetException;
import com.github.klboke.kkrepo.protocol.winget.WingetManifest;
import com.github.klboke.kkrepo.protocol.winget.WingetManifestParser;
import com.github.klboke.kkrepo.protocol.winget.WingetPackage;
import com.github.klboke.kkrepo.protocol.winget.WingetSearchRequest;
import com.github.klboke.kkrepo.server.runtime.proxy.HttpRemoteFetcher;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class WingetProxyServiceTest {
  private static final String UPSTREAM = "https://upstream.example/api";

  private final ObjectMapper mapper = new ObjectMapper();
  private final WingetManifestParser parser = new WingetManifestParser();
  private final FakeWingetDao dao = new FakeWingetDao();
  private final WingetHostedService hosted = new WingetHostedService(dao, mapper);
  private final HttpRemoteFetcher fetcher = mock(HttpRemoteFetcher.class);
  private final WingetProxyService proxy = new WingetProxyService(dao, hosted, fetcher, mapper);
  private final RepositoryRuntime runtime = proxyRuntime();
  private final List<String> upstreamUrls = new ArrayList<>();
  private final List<HttpRemoteFetcher.Request> sent = new ArrayList<>();

  /** Serves one single upstream page with {@code count} packages and no continuation. */
  private void upstreamSinglePage(int count) throws Exception {
    StringBuilder data = new StringBuilder("{\"Data\":[");
    for (int i = 0; i < count; i++) {
      if (i > 0) {
        data.append(',');
      }
      data.append("""
          {"PackageIdentifier":"Upstream.Tool%d","PackageName":"Tool %d","Publisher":"Upstream",
           "Versions":[{"PackageVersion":"1.0.0"}]}""".formatted(i, i));
    }
    data.append("]}");
    when(fetcher.fetch(any())).thenAnswer(invocation -> {
      sent.add(invocation.getArgument(0, HttpRemoteFetcher.Request.class));
      return new HttpRemoteFetcher.Result(200, Map.of(), new ByteArrayInputStream(
          data.toString().getBytes(StandardCharsets.UTF_8)));
    });
  }

  @Test
  void versionFilteredFetchDoesNotHideOtherUpstreamVersions() throws Exception {
    serveManifestHonouringFilters("Contoso.Tool", "1.0.0", "2.0.0");

    assertEquals(List.of("1.0.0"),
        versions(proxy.manifest(runtime, "Contoso.Tool", "1.0.0", null)));
    // Before the fix the filtered 1.0.0 response replaced the cache, so this fresh-cache lookup
    // threw 404 without contacting the upstream.
    assertEquals(List.of("2.0.0"),
        versions(proxy.manifest(runtime, "Contoso.Tool", "2.0.0", null)));
    assertEquals(List.of("1.0.0", "2.0.0"),
        versions(proxy.manifest(runtime, "Contoso.Tool", null, null)));
    assertEquals(3, upstreamUrls.size());

    // The unfiltered response is a complete snapshot: filtered lookups are now served from it.
    assertEquals(List.of("2.0.0"),
        versions(proxy.manifest(runtime, "Contoso.Tool", "2.0.0", null)));
    assertEquals(3, upstreamUrls.size());
  }

  @Test
  void searchConsumesUpstreamPagesUntilTheClientLimitIsMet() throws Exception {
    String pageOne = """
        {"Data":[{"PackageIdentifier":"Contoso.Tool","PackageName":"Contoso Tool",
          "Publisher":"Contoso","Versions":[{"PackageVersion":"1.0.0"}]}],
         "ContinuationToken":"upstream-page-2"}
        """;
    String pageTwo = """
        {"Data":[{"PackageIdentifier":"Fabrikam.Tool","PackageName":"Fabrikam Tool",
          "Publisher":"Fabrikam","Versions":[{"PackageVersion":"2.0.0"}]}]}
        """;
    List<HttpRemoteFetcher.Request> sent = new ArrayList<>();
    when(fetcher.fetch(any())).thenAnswer(invocation -> {
      HttpRemoteFetcher.Request outbound = invocation.getArgument(0, HttpRemoteFetcher.Request.class);
      sent.add(outbound);
      boolean secondPage = outbound.extraHeaders()
          .entrySet().stream().anyMatch(header -> header.getKey().equalsIgnoreCase("ContinuationToken")
              && header.getValue().equals("upstream-page-2"));
      return new HttpRemoteFetcher.Result(200, Map.of(),
          new ByteArrayInputStream((secondPage ? pageTwo : pageOne)
              .getBytes(StandardCharsets.UTF_8)));
    });

    WingetSearchPage page = proxy.search(runtime, searchAll(10), new byte[0], WingetSearchCursor.START, 10);

    // The package on the second upstream page is returned instead of being truncated.
    assertEquals(2, page.packages().size());
    assertEquals("Fabrikam.Tool", page.packages().get(1).packageIdentifier());
    assertNull(page.next());
    assertEquals(2, sent.size());
    // The opaque upstream token is forwarded as the ContinuationToken request header.
    assertEquals("upstream-page-2", sent.get(1).extraHeaders().get("ContinuationToken"));
  }

  @Test
  void searchStopsWhenTheUpstreamRunsOutOfPages() throws Exception {
    String singlePage = """
        {"Data":[{"PackageIdentifier":"Contoso.Tool","PackageName":"Contoso Tool",
          "Publisher":"Contoso","Versions":[{"PackageVersion":"1.0.0"}]}]}
        """;
    List<HttpRemoteFetcher.Request> sent = new ArrayList<>();
    when(fetcher.fetch(any())).thenAnswer(invocation -> {
      sent.add(invocation.getArgument(0, HttpRemoteFetcher.Request.class));
      return new HttpRemoteFetcher.Result(200, Map.of(),
          new ByteArrayInputStream(singlePage.getBytes(StandardCharsets.UTF_8)));
    });

    WingetSearchPage page = proxy.search(runtime, searchAll(10), new byte[0], WingetSearchCursor.START, 10);

    assertEquals(1, page.packages().size());
    assertNull(page.next());
    // One upstream page: the response carries no ContinuationToken, so no second fetch.
    assertEquals(1, sent.size());
  }

  @Test
  void searchDedupsRepeatedPackagesAndKeepsFreshPagesOnALateUpstreamFailure() throws Exception {
    String pageOne = """
        {"Data":[{"PackageIdentifier":"Contoso.Tool","PackageName":"Contoso Tool",
          "Publisher":"Contoso","Versions":[{"PackageVersion":"1.0.0"}]}],
         "ContinuationToken":"upstream-page-2"}
        """;
    String pageTwo = """
        {"Data":[{"PackageIdentifier":"Contoso.Tool","PackageName":"Contoso Tool",
          "Publisher":"Contoso","Versions":[{"PackageVersion":"1.0.0"}]},
         {"PackageIdentifier":"Fabrikam.Tool","PackageName":"Fabrikam Tool",
          "Publisher":"Fabrikam","Versions":[{"PackageVersion":"2.0.0"}]}],
         "ContinuationToken":"upstream-page-3"}
        """;
    when(fetcher.fetch(any())).thenAnswer(invocation -> {
      HttpRemoteFetcher.Request outbound = invocation.getArgument(0, HttpRemoteFetcher.Request.class);
      String token = outbound.extraHeaders().get("ContinuationToken");
      if (token == null) {
        return new HttpRemoteFetcher.Result(200, Map.of(),
            new ByteArrayInputStream(pageOne.getBytes(StandardCharsets.UTF_8)));
      }
      if (token.equals("upstream-page-2")) {
        return new HttpRemoteFetcher.Result(200, Map.of(),
            new ByteArrayInputStream(pageTwo.getBytes(StandardCharsets.UTF_8)));
      }
      throw new IOException("upstream down on page three");
    });
    // A cached package must not leak into the result: pages fetched before the failure are fresh.
    hosted.cache(runtime, manifest("Cached.Tool", "9.9.9"));

    WingetSearchPage page = proxy.search(runtime, searchAll(10), new byte[0], WingetSearchCursor.START, 10);

    // The page-two repeat of Contoso.Tool is dropped, and the fresh Fabrikam.Tool survives the
    // page-three failure instead of being replaced by the stale cache.
    assertEquals(List.of("Contoso.Tool", "Fabrikam.Tool"),
        page.packages().stream().map(pkg -> pkg.packageIdentifier()).toList());
    assertNull(page.next());
  }

  @Test
  void cachedSearchFallbackAdvertisesAResumablePosition() throws Exception {
    for (int i = 0; i < 25; i++) {
      hosted.cache(runtime, manifest("Contoso.Tool" + i, "1.0.0"));
    }
    when(fetcher.fetch(any())).thenThrow(new IOException("upstream down"));

    WingetSearchPage page = proxy.search(runtime, searchAll(10), new byte[0], WingetSearchCursor.START, 10);

    assertEquals(10, page.packages().size());
    // The fallback keeps the remaining position: a cache-offset cursor the client (or the group)
    // can echo back to page through the rest of the cached catalog instead of restarting.
    assertNotNull(page.next());
    List<String> found = new ArrayList<>(page.packages().stream()
        .map(pkg -> pkg.packageIdentifier()).toList());
    WingetSearchCursor cursor = page.next();
    while (cursor != null) {
      WingetSearchPage next = proxy.search(runtime, searchAll(10), new byte[0], cursor, 10);
      next.packages().stream().map(pkg -> pkg.packageIdentifier()).forEach(found::add);
      cursor = next.next();
    }
    assertEquals(25, found.size());
    assertEquals(25, found.stream().distinct().count());
  }

  @Test
  void searchFollowsEveryUpstreamPageWhenMaximumResultsIsOmitted() throws Exception {
    // 21 packages, two upstream pages, and a request body with no MaximumResults: the response
    // page size must not truncate the whole search.
    String pageOne = page(20, "Contoso.Tool", "\"ContinuationToken\":\"upstream-page-2\"");
    String pageTwo = page(1, "Fabrikam.Tool", "");
    List<HttpRemoteFetcher.Request> sent = new ArrayList<>();
    when(fetcher.fetch(any())).thenAnswer(invocation -> {
      HttpRemoteFetcher.Request outbound = invocation.getArgument(0, HttpRemoteFetcher.Request.class);
      sent.add(outbound);
      boolean secondPage = outbound.extraHeaders().entrySet().stream().anyMatch(header ->
          header.getKey().equalsIgnoreCase("ContinuationToken")
              && header.getValue().equals("upstream-page-2"));
      return new HttpRemoteFetcher.Result(200, Map.of(),
          new ByteArrayInputStream((secondPage ? pageTwo : pageOne)
              .getBytes(StandardCharsets.UTF_8)));
    });

    WingetSearchPage page = proxy.search(runtime, searchAll(), new byte[0], WingetSearchCursor.START, null);

    // Every match is retrieved exactly once through the proxy repository type.
    assertEquals(21, page.packages().size());
    assertEquals(21, page.packages().stream().map(WingetPackage::packageIdentifier).distinct().count());
    assertNull(page.next());
    assertEquals(2, sent.size());
    assertEquals("upstream-page-2", sent.get(1).extraHeaders().get("ContinuationToken"));
  }

  @Test
  void upstream204IsAnEmptySearchResultBeforeTheCacheFallback() throws Exception {
    // 204 is a successful search with no matches, not an upstream failure: the stale cache must
    // not leak in and no 502 may be raised.
    hosted.cache(runtime, manifest("Cached.Tool", "9.9.9"));
    when(fetcher.fetch(any())).thenAnswer(invocation ->
        new HttpRemoteFetcher.Result(204, Map.of(),
            new ByteArrayInputStream(new byte[0])));

    WingetSearchPage page = proxy.search(runtime, searchAll(), new byte[0], WingetSearchCursor.START, null);

    assertTrue(page.packages().isEmpty());
    assertNull(page.next());
  }

  @Test
  void upstreamEndpointsAppendToTheConfiguredSourceUrl() throws Exception {
    // A client configured with the same source URL calls /catalog/packageManifests/..., so the
    // outgoing request must go to the source root, not to /catalog/api/packageManifests.
    when(fetcher.fetch(any())).thenAnswer(invocation -> {
      upstreamUrls.add(invocation.getArgument(0, HttpRemoteFetcher.Request.class).url());
      return new HttpRemoteFetcher.Result(404, Map.of(),
          new ByteArrayInputStream("{}".getBytes(StandardCharsets.UTF_8)));
    });

    assertThrows(WingetException.class,
        () -> proxy.manifest(runtime("https://example.test/catalog"), "Contoso.Tool", null, null));
    assertEquals("https://example.test/catalog/packageManifests/Contoso.Tool", upstreamUrls.get(0));

    upstreamUrls.clear();
    proxy.search(runtime("https://example.test/catalog"), searchAll(), new byte[0], WingetSearchCursor.START, null);
    assertEquals("https://example.test/catalog/manifestSearch", upstreamUrls.get(0));

    // Sources that already end in /api keep their layout.
    upstreamUrls.clear();
    proxy.search(runtime("https://example.test/api"), searchAll(), new byte[0], WingetSearchCursor.START, null);
    assertEquals("https://example.test/api/manifestSearch", upstreamUrls.get(0));

    upstreamUrls.clear();
    assertThrows(WingetException.class,
        () -> proxy.manifest(
            runtime("https://example.test/api"), "Contoso.Tool", null, null));
    assertEquals("https://example.test/api/packageManifests/Contoso.Tool", upstreamUrls.get(0));
  }

  @Test
  void aCatalogLargerThanOneResponseIsRetrievedExactlyOnceThroughTheCursor() throws Exception {
    // 25 upstream pages of 20 packages. One response aggregates 10 pages, then hands out a cursor.
    when(fetcher.fetch(any())).thenAnswer(invocation -> {
      String token = invocation.getArgument(0, HttpRemoteFetcher.Request.class)
          .extraHeaders().get("ContinuationToken");
      int number = token == null ? 1 : Integer.parseInt(token);
      return new HttpRemoteFetcher.Result(200, Map.of(), new ByteArrayInputStream(
          page(20, "Page" + number, number == 25 ? "" : "\"ContinuationToken\":\"" + (number + 1) + "\"")
              .getBytes(StandardCharsets.UTF_8)));
    });

    List<String> identifiers = new ArrayList<>();
    List<Integer> sizes = new ArrayList<>();
    WingetSearchCursor cursor = WingetSearchCursor.START;
    while (cursor != null) {
      WingetSearchPage page =
          proxy.search(runtime, searchAll(), new byte[0], cursor, null);
      page.packages().forEach(pkg -> identifiers.add(pkg.packageIdentifier()));
      sizes.add(page.packages().size());
      cursor = page.next();
    }

    assertEquals(List.of(200, 200, 100), sizes);
    assertEquals(500, identifiers.stream().distinct().count());
    assertEquals(500, identifiers.size());
  }

  @Test
  void aWildcardRequestIsForwardedVerbatimToTheUpstream() throws Exception {
    // Schema match types this server parses (1.10 adds Wildcard/Fuzzy/FuzzySubstring) must not
    // be rejected before dispatch: a proxy forwards the raw request to a capable upstream.
    upstreamSinglePage(1);
    String body = "{\"Query\":{\"KeyWord\":\"Contoso.*\",\"MatchType\":\"Wildcard\"}}";

    proxy.search(runtime, parse(body), body.getBytes(StandardCharsets.UTF_8),
        WingetSearchCursor.START, 20);

    assertArrayEquals(body.getBytes(StandardCharsets.UTF_8), sent.get(0).requestBody());
  }

  @Test
  void aBoundedClientKeepsAResumablePositionInsideAnUpstreamPage() throws Exception {
    // The review case: a 37-package upstream page, MaximumResults=20. The response carries a
    // resume position inside the page so the remaining 17 stay retrievable.
    upstreamSinglePage(37);

    WingetSearchPage first = proxy.search(runtime, searchAll(20), new byte[0],
        WingetSearchCursor.START, 20);
    assertEquals(20, first.packages().size());
    assertNotNull(first.next());
    assertTrue(first.next().pageSkip() > 0, "The cursor resumes inside the upstream page");

    List<String> found = new ArrayList<>();
    first.packages().forEach(pkg -> found.add(pkg.packageIdentifier()));
    WingetSearchCursor cursor = first.next();
    while (cursor != null) {
      WingetSearchPage next = proxy.search(runtime, searchAll(20), new byte[0], cursor, 20);
      next.packages().forEach(pkg -> found.add(pkg.packageIdentifier()));
      cursor = next.next();
    }
    assertEquals(37, found.size());
    assertEquals(37, found.stream().distinct().count());
    assertEquals(2, sent.size());
  }

  @Test
  void aWarmCacheDoesNotHideAnUpstreamThatNowReportsThePackageAbsent() throws Exception {
    // TTL zero forces every read upstream, as in the review reproduction.
    RepositoryRuntime noCache = new RepositoryRuntime(
        2L, "winget-proxy", RepositoryFormat.WINGET, RepositoryType.PROXY, "winget-proxy",
        true, 1L, null, null, null, true, UPSTREAM, 0, 30, true, null, List.of());
    serveManifestHonouringFilters("Contoso.Tool", "1.0.0", "2.0.0");
    assertEquals(2, versions(proxy.manifest(noCache, "Contoso.Tool", null, null)).size());

    doAnswer(invocation -> {
      upstreamUrls.add(invocation.getArgument(0, HttpRemoteFetcher.Request.class).url());
      return new HttpRemoteFetcher.Result(404, Map.of(),
          new ByteArrayInputStream(new byte[0]));
    }).when(fetcher).fetch(any());

    assertEquals(404, assertThrows(WingetException.class,
        () -> proxy.manifest(noCache, "Contoso.Tool", null, null)).status());
    assertEquals(404, assertThrows(WingetException.class,
        () -> proxy.manifest(noCache, "Contoso.Tool", null, null)).status());
    // The absent package was invalidated instead of being served stale.
    assertTrue(dao.listByPackage(noCache.id(), "Contoso.Tool").isEmpty());
  }

  @Test
  void aVersionFilteredAbsenceKeepsUnrelatedCachedVersions() throws Exception {
    RepositoryRuntime noCache = new RepositoryRuntime(
        2L, "winget-proxy", RepositoryFormat.WINGET, RepositoryType.PROXY, "winget-proxy",
        true, 1L, null, null, null, true, UPSTREAM, 0, 30, true, null, List.of());
    serveManifestHonouringFilters("Contoso.Tool", "1.0.0", "2.0.0");
    assertEquals(2, versions(proxy.manifest(noCache, "Contoso.Tool", null, null)).size());

    doAnswer(invocation ->
        new HttpRemoteFetcher.Result(404, Map.of(), new ByteArrayInputStream(new byte[0])))
        .when(fetcher).fetch(any());

    assertEquals(404, assertThrows(WingetException.class,
        () -> proxy.manifest(noCache, "Contoso.Tool", "1.0.0", null)).status());
    // The miss removed only the requested version; unrelated versions stay cached.
    assertEquals(List.of("2.0.0"),
        dao.listByPackage(noCache.id(), "Contoso.Tool").stream()
            .map(WingetDao.ManifestRecord::packageVersion).sorted().toList());
  }

  @Test
  void aTransientUpstreamFailureStillServesTheStaleCache() throws Exception {
    RepositoryRuntime noCache = new RepositoryRuntime(
        2L, "winget-proxy", RepositoryFormat.WINGET, RepositoryType.PROXY, "winget-proxy",
        true, 1L, null, null, null, true, UPSTREAM, 0, 30, true, null, List.of());
    serveManifestHonouringFilters("Contoso.Tool", "1.0.0", "2.0.0");
    assertEquals(2, versions(proxy.manifest(noCache, "Contoso.Tool", null, null)).size());

    doThrow(new IOException("timed out")).when(fetcher).fetch(any());

    assertEquals(List.of("1.0.0", "2.0.0"),
        versions(proxy.manifest(noCache, "Contoso.Tool", null, null)));
  }

  @Test
  void aChannelAbsenceInvalidatesOnlyThatChannel() throws Exception {
    // The review reproduction: the beta channel is warmed, then the upstream reports it absent,
    // and an upstream failure after that must not resurrect the absent version from the cache.
    RepositoryRuntime noCache = new RepositoryRuntime(
        2L, "winget-proxy", RepositoryFormat.WINGET, RepositoryType.PROXY, "winget-proxy",
        true, 1L, null, null, null, true, UPSTREAM, 0, 30, true, null, List.of());
    String channelManifest = """
        {"Data":{"PackageIdentifier":"Contoso.Tool","Versions":[
          {"PackageIdentifier":"Contoso.Tool","PackageVersion":"1.0.0",
           "DefaultLocale":{"PackageLocale":"en-US","Publisher":"Contoso",
             "PackageName":"Contoso Tool","ShortDescription":"Contoso tool for tests"},
           "Installers":[{"InstallerType":"msi","Architecture":"x64",
             "InstallerUrl":"https://contoso.example/setup.msi",
             "InstallerSha256":"9f86d081884c7d659a2feaa0c55ad015a3bf4f1b2b0b822cd15d6c15b0f00a08"}]},
          {"PackageIdentifier":"Contoso.Tool","PackageVersion":"1.0.0","Channel":"beta",
           "DefaultLocale":{"PackageLocale":"en-US","Publisher":"Contoso",
             "PackageName":"Contoso Tool","ShortDescription":"Contoso tool for tests"},
           "Installers":[{"InstallerType":"msi","Architecture":"x64",
             "InstallerUrl":"https://contoso.example/setup-beta.msi",
             "InstallerSha256":"9f86d081884c7d659a2feaa0c55ad015a3bf4f1b2b0b822cd15d6c15b0f00a08"}]}]}}
        """;
    when(fetcher.fetch(any())).thenAnswer(invocation -> new HttpRemoteFetcher.Result(
        200, Map.of(),
        new ByteArrayInputStream(channelManifest.getBytes(StandardCharsets.UTF_8))));
    // The unfiltered read warms the cache with both channels (a filtered read does not write).
    assertEquals(2, versions(proxy.manifest(noCache, "Contoso.Tool", null, null)).size());
    assertEquals(List.of("1.0.0"), versions(proxy.manifest(noCache, "Contoso.Tool", null, "beta")));

    java.util.concurrent.atomic.AtomicInteger reads = new java.util.concurrent.atomic.AtomicInteger();
    when(fetcher.fetch(any())).thenAnswer(invocation -> {
      // The first re-read reports the channel absent; every later one fails.
      int status = reads.incrementAndGet() == 1 ? 404 : 500;
      return new HttpRemoteFetcher.Result(
          status, Map.of(), new ByteArrayInputStream(new byte[0]));
    });

    assertEquals(404, assertThrows(WingetException.class,
        () -> proxy.manifest(noCache, "Contoso.Tool", null, "beta")).status());
    // A later upstream failure must not serve the absent channel again.
    assertEquals(404, assertThrows(WingetException.class,
        () -> proxy.manifest(noCache, "Contoso.Tool", null, "beta")).status());
    // Only the absent channel was invalidated; the default channel's rows survive.
    assertEquals(List.of("1.0.0"), dao.listByPackage(noCache.id(), "Contoso.Tool").stream()
        .filter(row -> row.channel().isEmpty())
        .map(WingetDao.ManifestRecord::packageVersion).toList());
  }

  @Test
  void invalidUpstreamContentIsRejectedBeforeItReachesTheCache() throws Exception {
    RepositoryRuntime noCache = new RepositoryRuntime(
        2L, "winget-proxy", RepositoryFormat.WINGET, RepositoryType.PROXY, "winget-proxy",
        true, 1L, null, null, null, true, UPSTREAM, 0, 30, true, null, List.of());
    String unusable = """
        {"Data":{"PackageIdentifier":"Contoso.Tool","Versions":[
          {"PackageIdentifier":"Contoso.Tool","PackageVersion":"1.0.0",
           "DefaultLocale":{"PackageLocale":"en-US","Publisher":"Contoso","PackageName":"Contoso Tool","ShortDescription":"Contoso tool for tests"}}]}}
        """;
    when(fetcher.fetch(any())).thenAnswer(invocation -> new HttpRemoteFetcher.Result(
        200, Map.of(), new ByteArrayInputStream(unusable.getBytes(StandardCharsets.UTF_8))));

    assertEquals(502, assertThrows(WingetException.class,
        () -> proxy.manifest(noCache, "Contoso.Tool", null, null)).status());
    assertTrue(dao.listByPackage(noCache.id(), "Contoso.Tool").isEmpty());
  }

  private void serveManifestHonouringFilters(String identifier, String... versions)
      throws IOException {
    when(fetcher.fetch(any())).thenAnswer(invocation -> {
      String url = invocation.getArgument(0, HttpRemoteFetcher.Request.class).url();
      upstreamUrls.add(url);
      String filter = queryParameter(url, "Version");
      String[] served = filter == null ? versions
          : Arrays.stream(versions).filter(filter::equals).toArray(String[]::new);
      String body = "{\"Data\":" + manifestJson(identifier, served) + "}";
      return new HttpRemoteFetcher.Result(200, Map.of(),
          new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8)));
    });
  }

  private static String queryParameter(String url, String name) {
    int query = url.indexOf('?');
    if (query < 0) return null;
    for (String pair : url.substring(query + 1).split("&")) {
      if (pair.startsWith(name + "=")) {
        return URLDecoder.decode(pair.substring(name.length() + 1), StandardCharsets.UTF_8);
      }
    }
    return null;
  }

  private WingetSearchRequest searchAll(int maximumResults) throws Exception {
    return WingetSearchRequest.parse(
        mapper.readTree("{\"MaximumResults\":" + maximumResults + "}"));
  }

  private WingetSearchRequest parse(String body) throws Exception {
    return WingetSearchRequest.parse(mapper.readTree(body));
  }

  /** A search request with no MaximumResults: the whole match set must stay retrievable. */
  private WingetSearchRequest searchAll() throws Exception {
    return WingetSearchRequest.parse(mapper.readTree("{\"FetchAllManifests\":true}"));
  }

  /** A search response page with {@code count} distinct packages plus optional trailing JSON. */
  private static String page(int count, String prefix, String extra) {
    StringBuilder data = new StringBuilder("{\"Data\":[");
    for (int i = 0; i < count; i++) {
      if (i > 0) data.append(',');
      data.append("""
          {"PackageIdentifier":"%s.%d","PackageName":"%s %d","Publisher":"%s",
           "Versions":[{"PackageVersion":"1.0.0"}]}"""
          .formatted(prefix, i, prefix, i, prefix));
    }
    data.append(']');
    if (!extra.isEmpty()) {
      data.append(',').append(extra);
    }
    return data.append('}').toString();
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

  private static RepositoryRuntime proxyRuntime() {
    return runtime(UPSTREAM);
  }

  private static RepositoryRuntime runtime(String remoteUrl) {
    return new RepositoryRuntime(
        2L, "winget-proxy", RepositoryFormat.WINGET, RepositoryType.PROXY, "winget-proxy",
        true, 1L, null,
        null, null, true, remoteUrl, 60, 30, true, null, List.of());
  }
}
