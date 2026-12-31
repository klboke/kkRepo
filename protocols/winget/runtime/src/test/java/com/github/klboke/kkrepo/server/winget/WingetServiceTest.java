package com.github.klboke.kkrepo.server.winget;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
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
import com.github.klboke.kkrepo.protocol.winget.WingetPackage;
import com.github.klboke.kkrepo.protocol.winget.WingetSearchRequest;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import com.github.klboke.kkrepo.server.runtime.proxy.HttpRemoteFetcher;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Group semantics of the WinGet facade: a group is a read-only overlay of its members, the first
 * member wins on the (version, channel) identity, and a broken member must not take the group down.
 */
class WingetServiceTest {
  private final ObjectMapper mapper = new ObjectMapper();
  private final WingetManifestParser parser = new WingetManifestParser();
  private final FakeWingetDao dao = new FakeWingetDao();
  private final WingetHostedService hosted = new WingetHostedService(dao, mapper);
  private final WingetService service =
      new WingetService(hosted, new WingetProxyService(dao, hosted, null, mapper));
  private final HttpRemoteFetcher fetcher = mock(HttpRemoteFetcher.class);
  private final WingetService proxied =
      new WingetService(hosted, new WingetProxyService(dao, hosted, fetcher, mapper));

  @Test
  void groupManifestMergesMemberVersionsWithFirstMemberPrecedence() {
    publish(1L, "Contoso.Tool", "1.0.0", "3.0.0");
    publish(2L, "Contoso.Tool", "1.0.0", "2.0.0");

    WingetManifest merged = service.manifest(group(1L, 2L), "Contoso.Tool", null, null);

    assertEquals("Contoso.Tool", merged.packageIdentifier());
    assertEquals(List.of("1.0.0", "2.0.0", "3.0.0"), merged.versions().stream()
        .map(version -> version.packageVersion())
        .toList());
  }

  @Test
  void groupManifestSkipsMembersThatDoNotHostThePackage() {
    publish(1L, "Contoso.Tool", "1.0.0");
    publish(2L, "Fabrikam.Other", "1.0.0");

    WingetManifest merged = service.manifest(group(1L, 2L), "Contoso.Tool", null, null);

    assertEquals(1, merged.versions().size());
    assertEquals("1.0.0", merged.versions().getFirst().packageVersion());
  }

  @Test
  void groupManifestFailsWithNotFoundOnlyWhenEveryMemberMisses() {
    publish(1L, "Contoso.Tool", "1.0.0");

    WingetException missing = assertThrows(WingetException.class,
        () -> service.manifest(group(1L, 2L), "Fabrikam.Other", null, null));

    assertEquals(404, missing.status());
  }

  @Test
  void groupManifestProbesThroughAFailingMemberInsteadOfSurfacingItsFailure() throws Exception {
    // The proxy member cannot reach its upstream while the hosted member answers a definitive
    // miss: like the maven group (Nexus semantics), the overlay keeps probing and reports the
    // miss instead of turning a member outage into a gateway error.
    when(fetcher.fetch(any())).thenThrow(new java.io.IOException("connection refused"));

    assertEquals(404, assertThrows(WingetException.class,
        () -> proxied.manifest(
            groupOf(runtime(7L, RepositoryType.HOSTED, "ALLOW"), proxyMember()),
            "Fabrikam.Missing", null, null)).status());
  }

  @Test
  void groupSearchMergesDuplicatePackagesAndKeepsTheFirstMembersName() throws Exception {
    publish(1L, "Contoso.Tool", "1.0.0");
    publish(2L, "Contoso.Tool", "1.0.0", "2.0.0");
    publish(2L, "Fabrikam.Other", "5.0.0");

    WingetSearchPage page = service.search(group(1L, 2L), request(10), null, WingetSearchCursor.START, 10);

    assertEquals(List.of("Contoso.Tool", "Fabrikam.Other"), page.packages().stream()
        .map(pkg -> pkg.packageIdentifier())
        .toList());
    assertEquals(List.of("1.0.0", "2.0.0"),
        page.packages().getFirst().versions().stream()
            .map(version -> version.packageVersion())
            .toList());
    assertNull(page.next());
  }

  @Test
  void groupSearchTruncatesToTheRequestedLimit() throws Exception {
    for (int i = 0; i < 5; i++) {
      publish(1L, "Contoso.Tool" + i, "1.0.0");
    }

    WingetSearchPage page = service.search(group(1L), request(3), null, WingetSearchCursor.START, 3);

    assertEquals(3, page.packages().size());
  }

  @Test
  void groupSearchFollowsMemberPagesWhenMaximumResultsIsOmitted() throws Exception {
    // 21 packages on one hosted member: an omitted MaximumResults pages at the internal batch
    // size, so one response carries every package and no continuation is needed.
    for (int i = 0; i < 21; i++) {
      publish(1L, "Contoso.Tool" + i, "1.0.0");
    }

    List<String> found = new ArrayList<>();
    WingetSearchCursor cursor = WingetSearchCursor.START;
    while (cursor != null) {
      WingetSearchPage page = service.search(group(1L), request(), null, cursor, null);
      page.packages().forEach(pkg -> found.add(pkg.packageIdentifier()));
      cursor = page.next();
    }

    assertEquals(21, found.size());
    assertEquals(21, found.stream().distinct().count());
  }

  @Test
  void groupSearchPreservesTheUnconsumedRemainderOfAnUpstreamPage() throws Exception {
    // The review case: one upstream page of 37 packages, a group response bounded at 20. The
    // response keeps a resumable position inside that page instead of dropping the tail.
    upstreamSinglePage(37);

    WingetSearchPage first = proxied.search(
        groupOf(proxyMember()), request(20), new byte[0], WingetSearchCursor.START, 20);
    assertEquals(20, first.packages().size());
    assertNotNull(first.next());

    List<String> found = new ArrayList<>();
    first.packages().forEach(pkg -> found.add(pkg.packageIdentifier()));
    WingetSearchCursor cursor = first.next();
    while (cursor != null) {
      WingetSearchPage next = proxied.search(
          groupOf(proxyMember()), request(20), new byte[0], cursor, 20);
      next.packages().forEach(pkg -> found.add(pkg.packageIdentifier()));
      cursor = next.next();
    }
    assertEquals(37, found.size());
    assertEquals(37, found.stream().distinct().count(), "No package may repeat or go missing");
  }

  @Test
  void groupSearchKeepsHostedMatchesAheadOfAnUnconsumedProxyPage() throws Exception {
    // The review case: three hosted matches followed by a 20-package proxy page, a response
    // bounded at 20. The proxy tail (3 packages) survives as the continuation.
    publish(1L, "Hosted.Tool0", "1.0.0");
    publish(1L, "Hosted.Tool1", "1.0.0");
    publish(1L, "Hosted.Tool2", "1.0.0");
    upstreamSinglePage(20);

    WingetSearchPage first = proxied.search(
        groupOf(runtime(1L, RepositoryType.HOSTED, "ALLOW"), proxyMember()),
        request(20), new byte[0], WingetSearchCursor.START, 20);
    assertEquals(20, first.packages().size());
    assertTrue(first.packages().getFirst().packageIdentifier().startsWith("Hosted.Tool"),
        "First-member precedence: the hosted matches come before the proxy page");
    assertNotNull(first.next(), "The unconsumed proxy tail must come with a continuation token");

    List<String> found = new ArrayList<>();
    first.packages().forEach(pkg -> found.add(pkg.packageIdentifier()));
    WingetSearchCursor cursor = first.next();
    while (cursor != null) {
      WingetSearchPage next = proxied.search(
          groupOf(runtime(1L, RepositoryType.HOSTED, "ALLOW"), proxyMember()),
          request(20), new byte[0], cursor, 20);
      next.packages().forEach(pkg -> found.add(pkg.packageIdentifier()));
      cursor = next.next();
    }
    assertEquals(23, found.size());
    assertEquals(23, found.stream().distinct().count());
  }

  @Test
  void aFreshServiceInstanceServesTheGroupContinuation() throws Exception {
    // The continuation token must be self-contained: another replica holding the same database
    // but no in-memory state serves the next page.
    upstreamSinglePage(37);
    proxied.search(groupOf(proxyMember()), request(20), new byte[0], WingetSearchCursor.START, 20);

    WingetService replica = new WingetService(
        new WingetHostedService(dao, mapper),
        new WingetProxyService(dao, hosted, fetcher, mapper));
    List<String> found = new ArrayList<>();
    WingetSearchPage first = replica.search(
        groupOf(proxyMember()), request(20), new byte[0], WingetSearchCursor.START, 20);
    found.addAll(first.packages().stream().map(pkg -> pkg.packageIdentifier()).toList());
    WingetSearchCursor cursor = first.next();
    while (cursor != null) {
      WingetSearchPage next = replica.search(
          groupOf(proxyMember()), request(20), new byte[0], cursor, 20);
      next.packages().forEach(pkg -> found.add(pkg.packageIdentifier()));
      cursor = next.next();
    }
    assertEquals(37, found.stream().distinct().count());
  }

  @Test
  void offlineMembersAreSkippedWithoutLeakingTheirPackages() throws Exception {
    publish(1L, "Contoso.Tool", "1.0.0");
    publish(2L, "Contoso.Tool", "1.0.0", "2.0.0");
    RepositoryRuntime offline = offlineRuntime(2L);

    WingetSearchPage page = service.search(groupOf(runtime(1L, RepositoryType.HOSTED, "ALLOW"),
        offline), request(10), null, WingetSearchCursor.START, 10);
    WingetManifest merged = service.manifest(
        groupOf(runtime(1L, RepositoryType.HOSTED, "ALLOW"), offline), "Contoso.Tool", null, null);

    assertEquals(1, page.packages().size());
    assertEquals(1, merged.versions().size());
  }

  @Test
  void aGroupWithOnlyAnOfflineMemberFailsInsteadOfAnsweringEmpty() throws Exception {
    RepositoryRuntime offline = offlineRuntime(2L);

    assertEquals(503, assertThrows(WingetException.class,
        () -> service.search(groupOf(offline), request(10), null, WingetSearchCursor.START, 10))
        .status());
    assertEquals(503, assertThrows(WingetException.class,
        () -> service.manifest(groupOf(offline), "Contoso.Tool", null, null)).status());
  }

  private static RepositoryRuntime offlineRuntime(long id) {
    RepositoryRuntime online = runtime(id, RepositoryType.HOSTED, "ALLOW");
    return new RepositoryRuntime(id, online.name(), RepositoryFormat.WINGET,
        RepositoryType.HOSTED, "winget-hosted", false, 1L, "ALLOW", null, null, true, null,
        60, 30, true, null, List.of());
  }

  @Test
  void groupSearchPropagatesUpstreamFailureWithoutUsableResults() throws Exception {
    when(fetcher.fetch(any())).thenAnswer(
        invocation -> upstreamStatus(500));
    publish(1L, "Contoso.Tool", "1.0.0");
    RepositoryRuntime emptyHosted = runtime(7L, RepositoryType.HOSTED, "ALLOW");

    // The proxy member fails (500, cache miss) and the hosted member has nothing usable.
    WingetException failure = assertThrows(WingetException.class, () -> proxied.search(
        groupOf(emptyHosted, proxyMember()), request(10), new byte[0],
        WingetSearchCursor.START, 10));
    assertEquals(502, failure.status());
  }

  @Test
  void groupSearchKeepsPartialResultsFromHealthyMembers() throws Exception {
    // One member answers with its cached catalog while the other fails: partial success.
    when(fetcher.fetch(any())).thenThrow(new java.io.IOException("down"));
    publish(1L, "Contoso.Tool", "1.0.0");

    WingetSearchPage page = proxied.search(
        groupOf(proxyMember(), runtime(1L, RepositoryType.HOSTED, "ALLOW")), request(10),
        new byte[0], WingetSearchCursor.START, 10);

    assertEquals(1, page.packages().size());
  }

  @Test
  void groupSearchReadsOneCandidateBatchPerRequest() throws Exception {
    for (int i = 0; i < 2000; i++) {
      publish(1L, "Contoso.Tool" + i, "1.0.0");
    }
    dao.resetCounters();

    WingetSearchPage page = service.search(group(1L), request(), null, WingetSearchCursor.START, null);

    // An omitted MaximumResults pages at the internal batch size, so one response consumes a
    // full candidate batch instead of re-reading the same identifiers every 20 results.
    assertEquals(WingetHostedService.SEARCH_PAGE_SIZE, page.packages().size());
    assertNotNull(page.next());
    assertEquals(1, dao.identifierQueries);
    assertEquals(1, dao.summaryCalls);
    assertEquals(WingetHostedService.SEARCH_PAGE_SIZE, dao.summaryIdentifierTotal);

    List<String> found = new ArrayList<>();
    found.addAll(page.packages().stream().map(pkg -> pkg.packageIdentifier()).toList());
    WingetSearchCursor cursor = page.next();
    while (cursor != null) {
      WingetSearchPage next = service.search(group(1L), request(), null, cursor, null);
      next.packages().forEach(pkg -> found.add(pkg.packageIdentifier()));
      cursor = next.next();
    }
    // The whole 2,000-package traversal: 2000/200 full batches plus the final empty probe, with
    // one summary read per batch — not one identifier re-read per response.
    assertEquals(2000, found.stream().distinct().count());
    assertEquals(11, dao.identifierQueries);
    assertEquals(10, dao.summaryCalls);
    assertEquals(2000, dao.summaryIdentifierTotal);
  }

  @Test
  void groupSearchKeepsWorkingWhenAMemberThrows() throws Exception {
    publish(1L, "Contoso.Tool", "1.0.0");

    // A proxy member without a remote URL fails inside its own service; the group must skip it.
    RepositoryRuntime brokenProxy = runtime(9L, RepositoryType.PROXY, null);
    RepositoryRuntime group = new RepositoryRuntime(99L, "winget-group", RepositoryFormat.WINGET,
        RepositoryType.GROUP, "winget-group", true, null, null, null, null, true, null, 60, 30,
        true, null, List.of(runtime(1L, RepositoryType.HOSTED, "ALLOW"), brokenProxy));

    WingetSearchPage page = service.search(group, request(10), null, WingetSearchCursor.START, 10);

    assertEquals(1, page.packages().size());
    assertEquals("Contoso.Tool", page.packages().getFirst().packageIdentifier());
  }

  @Test
  void writesAreRejectedOnProxyAndGroupRepositories() {
    WingetManifest manifest = manifest("Contoso.Tool", "1.0.0");

    assertEquals(405, assertThrows(WingetException.class,
        () -> service.publish(runtime(2L, RepositoryType.PROXY, null), manifest)).status());
    assertEquals(405, assertThrows(WingetException.class,
        () -> service.replace(group(1L), manifest)).status());
    assertEquals(405, assertThrows(WingetException.class,
        () -> service.delete(group(1L), "Contoso.Tool", null, null)).status());
  }

  @Test
  void hostedWritesGoThroughTheHostedService() {
    publish(1L, "Contoso.Tool", "1.0.0");

    assertEquals(1, dao.rows.size());
    assertEquals(1L, dao.rows.getFirst().repositoryId());
  }

  @Test
  void groupSearchFollowsAProxyMemberPastItsResponseCap() throws Exception {
    // 12 upstream pages: the proxy answers ten and a cursor, the group has to follow it. One
    // extra upstream read comes from the per-identifier resolution: the hosted member's
    // candidate is looked up on the proxy member, so its versions merge into one entry.
    List<String> tokens = upstreamPages(12);
    publish(1L, "Contoso.Tool", "1.0.0");

    WingetSearchPage page = proxied.search(
        groupOf(runtime(1L, RepositoryType.HOSTED, "ALLOW"), proxyMember()), request(), new byte[0],
        WingetSearchCursor.START, null);

    assertEquals(13, tokens.size());
    assertEquals(13, page.packages().size());
    assertNull(page.next());
  }

  @Test
  void groupSearchAnswersABoundedPageAndResumesInsteadOfTruncating() throws Exception {
    // An upstream that never ends must not end the result set without a token, and one response
    // must stay bounded: each proxy cursor aggregates at most MAX_UPSTREAM_PAGES upstream pages
    // and the group follows at most MAX_PROXY_MEMBER_CURSORS cursors per member per response.
    List<String> tokens = upstreamPages(Integer.MAX_VALUE);

    WingetSearchPage page = proxied.search(
        groupOf(proxyMember()), request(), new byte[0], WingetSearchCursor.START, null);

    assertEquals(WingetService.MAX_PROXY_MEMBER_CURSORS * WingetProxyService.MAX_UPSTREAM_PAGES,
        page.packages().size());
    assertNotNull(page.next());
    assertTrue(page.next().hasGroupState());

    // Following the cursor in further requests keeps collecting without repeating.
    List<String> found = new ArrayList<>();
    page.packages().forEach(pkg -> found.add(pkg.packageIdentifier()));
    WingetSearchCursor cursor = page.next();
    int requests = 1;
    while (cursor != null && requests < 60) {
      WingetSearchPage next = proxied.search(
          groupOf(proxyMember()), request(), new byte[0], cursor, null);
      next.packages().forEach(pkg -> found.add(pkg.packageIdentifier()));
      cursor = next.next();
      requests++;
    }
    assertTrue(found.stream().distinct().count() >= 1000,
        "The resumable search collected beyond the first cap");
    assertTrue(requests > 1, "The search needed several bounded requests");
  }

  @Test
  void groupMembersSpellingAnIdentifierDifferentlyShareOnePackage() throws Exception {
    publish(1L, "Contoso.Tool", "1.0.0");
    publish(2L, "contoso.tool", "1.0.0", "2.0.0");

    WingetSearchPage page =
        service.search(group(1L, 2L), request(10), null, WingetSearchCursor.START, 10);

    assertEquals(1, page.packages().size());
    assertEquals("Contoso.Tool", page.packages().getFirst().packageIdentifier());
    assertEquals(2, page.packages().getFirst().versions().size());
  }

  @Test
  void groupSearchMergesLateVersionsAcrossPagesWithoutDuplicates() throws Exception {
    // The review reproduction: member A holds 2,000 identifiers and member B adds a version to
    // three of them — one before and two after the old 128-identifier seen window. Every
    // identifier must be returned exactly once with the complete version set.
    for (int i = 0; i < 2000; i++) {
      publish(1L, "Contoso.Tool" + i, "1.0.0");
    }
    publish(2L, "Contoso.Tool5", "1.0.0", "2.0.0");
    publish(2L, "Contoso.Tool700", "1.0.0", "2.0.0");
    publish(2L, "Contoso.Tool1900", "1.0.0", "2.0.0");

    List<String> found = new ArrayList<>();
    Map<String, Integer> versionCounts = new java.util.LinkedHashMap<>();
    WingetSearchCursor cursor = WingetSearchCursor.START;
    int requests = 0;
    while (cursor != null && requests++ < 200) {
      WingetSearchPage page = service.search(group(1L, 2L), request(20), null, cursor, 20);
      for (WingetPackage pkg : page.packages()) {
        found.add(pkg.packageIdentifier());
        versionCounts.put(pkg.packageIdentifier(), pkg.versions().size());
      }
      cursor = page.next();
    }

    assertEquals(2000, found.size());
    assertEquals(2000, found.stream().distinct().count(), "No identifier may repeat");
    assertEquals(2, versionCounts.get("Contoso.Tool5"));
    assertEquals(2, versionCounts.get("Contoso.Tool700"));
    assertEquals(2, versionCounts.get("Contoso.Tool1900"));
  }

  @Test
  void anExhaustedUpstreamNeverIssuesATokenAfterTheDeadline() throws Exception {
    // Six upstream pages at ~900 ms each: the last fetch crosses the group's time budget between
    // fetches, the member is exhausted, and echoing a continuation must not 400 the next page.
    java.util.concurrent.atomic.AtomicInteger fetches = new java.util.concurrent.atomic.AtomicInteger();
    when(fetcher.fetch(any())).thenAnswer(invocation -> {
      Thread.sleep(900);
      int number = fetches.incrementAndGet();
      String extra = number >= 6 ? "" : ",\"ContinuationToken\":\"" + (number + 1) + "\"";
      return upstream("{\"Data\":[{\"PackageIdentifier\":\"Upstream.Tool" + number
          + "\",\"PackageName\":\"Tool\",\"Publisher\":\"Upstream\","
          + "\"Versions\":[{\"PackageVersion\":\"1.0.0\"}]}]" + extra + "}");
    });

    WingetSearchPage page = proxied.search(
        groupOf(proxyMember()), request(20), new byte[0], WingetSearchCursor.START, 20);

    assertEquals(6, page.packages().size());
    assertNull(page.next(), "An exhausted member must not come with a continuation token");
  }

  @Test
  void aCutInsideAResolutionPageKeepsEveryCandidate() throws Exception {
    // Resolving one candidate against a slow proxy member costs an upstream read, so the group's
    // time budget cuts inside the page: the resume position must re-derive that page and skip
    // what was emitted, and the traversal must end with every package exactly once.
    java.util.concurrent.atomic.AtomicInteger calls = new java.util.concurrent.atomic.AtomicInteger();
    when(fetcher.fetch(any())).thenAnswer(invocation -> {
      Thread.sleep(50);
      HttpRemoteFetcher.Request outbound = invocation.getArgument(0, HttpRemoteFetcher.Request.class);
      calls.incrementAndGet();
      if (outbound.url().contains("manifestSearch")) {
        StringBuilder data = new StringBuilder("{\"Data\":[");
        for (int i = 0; i < 37; i++) {
          if (i > 0) data.append(',');
          data.append("{\"PackageIdentifier\":\"Upstream.Tool").append(i)
              .append("\",\"PackageName\":\"Tool ").append(i).append("\",\"Publisher\":\"Upstream\",")
              .append("\"Versions\":[{\"PackageVersion\":\"1.0.0\"}]}");
        }
        return upstream(data.append("]}").toString());
      }
      String identifier = outbound.url().substring(outbound.url().lastIndexOf('/') + 1);
      return upstream(manifestBody(java.net.URLDecoder.decode(identifier,
          java.nio.charset.StandardCharsets.UTF_8)));
    });
    WingetService.groupTimeBudgetNanos = 100_000_000L;
    try {
      List<String> found = new ArrayList<>();
      WingetSearchCursor cursor = WingetSearchCursor.START;
      int requests = 0;
      while (cursor != null && requests++ < 150) {
        WingetSearchPage page = proxied.search(
            groupOf(proxyMember(), proxyMember2()), request(20), new byte[0], cursor, 20);
        page.packages().forEach(pkg -> found.add(pkg.packageIdentifier()));
        cursor = page.next();
      }
      assertTrue(requests > 2, "The search needed several cut-and-resume requests: " + requests);
      assertEquals(37, found.size());
      assertEquals(37, found.stream().distinct().count(), "No package may repeat or go missing");
    } finally {
      WingetService.groupTimeBudgetNanos = WingetService.GROUP_TIME_BUDGET_NANOS;
    }
  }

  @Test
  void groupManifestPropagatesAFailureWhenNoMemberAnswersDefinitively() throws Exception {
    // All-failed is not all-missing: with no cache and every member failing, the group reports
    // the upstream failure instead of an unverifiable 404.
    when(fetcher.fetch(any())).thenAnswer(invocation -> upstreamStatus(500));

    assertEquals(502, assertThrows(WingetException.class,
        () -> proxied.manifest(groupOf(proxyMember()), "Contoso.Tool", null, null)).status());
    assertEquals(502, assertThrows(WingetException.class,
        () -> proxied.search(groupOf(proxyMember()), request(10), new byte[0],
            WingetSearchCursor.START, 10)).status());
  }

  @Test
  void cachedGroupSearchKeepsTheRemainingPositionAcrossFallbackPages() throws Exception {
    // The review reproduction: upstream down, 237 matching cached packages. The group page must
    // carry a resumable position instead of silently ending after the first fallback page.
    for (int i = 0; i < 237; i++) {
      hosted.cache(runtime(5L, RepositoryType.PROXY, null), manifest("Cached.Tool" + i, "1.0.0"));
    }
    when(fetcher.fetch(any())).thenThrow(new java.io.IOException("upstream down"));

    List<String> found = new ArrayList<>();
    WingetSearchCursor cursor = WingetSearchCursor.START;
    int requests = 0;
    while (cursor != null && requests++ < 40) {
      WingetSearchPage page = proxied.search(
          groupOf(proxyMember()), request(20), new byte[0], cursor, 20);
      page.packages().forEach(pkg -> found.add(pkg.packageIdentifier()));
      cursor = page.next();
    }

    assertEquals(237, found.size());
    assertEquals(237, found.stream().distinct().count());
  }

  @Test
  void groupSearchFillsNamesMissingFromTheFirstMember() throws Exception {
    when(fetcher.fetch(any())).thenAnswer(invocation -> upstream("""
        {"Data":[{"PackageIdentifier":"Contoso.Tool","Versions":[{"PackageVersion":"0.9.0"}]}]}
        """));
    publish(1L, "Contoso.Tool", "1.0.0");

    WingetSearchPage page = proxied.search(
        groupOf(proxyMember(), runtime(1L, RepositoryType.HOSTED, "ALLOW")), request(10),
        new byte[0], WingetSearchCursor.START, 10);

    assertEquals("Contoso Tool", page.packages().getFirst().packageName());
    assertEquals("Contoso", page.packages().getFirst().publisher());
    assertEquals(2, page.packages().getFirst().versions().size());
  }

  @Test
  void groupManifestSurvivesAMemberThatIsDown() throws Exception {
    when(fetcher.fetch(any())).thenThrow(new java.io.IOException("down"));
    publish(1L, "Contoso.Tool", "1.0.0");

    WingetManifest merged = proxied.manifest(
        groupOf(proxyMember(), runtime(1L, RepositoryType.HOSTED, "ALLOW")),
        "Contoso.Tool", null, null);

    assertEquals(1, merged.versions().size());
  }

  @Test
  void hostedFacadeReplacesAndDeletesVersions() {
    RepositoryRuntime target = runtime(1L, RepositoryType.HOSTED, "ALLOW");
    service.publish(target, manifest("Contoso.Tool", "1.0.0"));
    service.replace(target, manifest("Contoso.Tool", "2.0.0", "3.0.0"));

    assertEquals(1, service.delete(target, "Contoso.Tool", "2.0.0", null));
    assertEquals(List.of("3.0.0"), service.manifest(target, "Contoso.Tool", null, null)
        .versions().stream().map(version -> version.packageVersion()).toList());
  }

  /** Serves one package per upstream page and records the tokens received. */
  private List<String> upstreamPages(int count) throws Exception {
    List<String> tokens = new ArrayList<>();
    when(fetcher.fetch(any())).thenAnswer(invocation -> {
      String token = invocation.getArgument(0, HttpRemoteFetcher.Request.class)
          .extraHeaders().get("ContinuationToken");
      tokens.add(token);
      int number = token == null ? 1 : Integer.parseInt(token);
      return upstream("""
          {"Data":[{"PackageIdentifier":"Upstream.Tool%d","PackageName":"Tool","Publisher":"Upstream",
            "Versions":[{"PackageVersion":"1.0.0"}]}]%s}
          """.formatted(number, number == count ? "" : ",\"ContinuationToken\":\"" + (number + 1) + "\""));
    });
    return tokens;
  }

  /** A valid manifest body the upstream manifest endpoint serves for one identifier. */
  private static String manifestBody(String identifier) {
    return """
        {"Data":{"PackageIdentifier":"%s","Versions":[
          {"PackageIdentifier":"%s","PackageVersion":"1.0.0",
           "DefaultLocale":{"PackageLocale":"en-US","Publisher":"Upstream",
             "PackageName":"Upstream Tool","ShortDescription":"Upstream tool"},
           "Installers":[{"InstallerType":"msi","Architecture":"x64",
             "InstallerUrl":"https://upstream.example/setup.msi",
             "InstallerSha256":"9f86d081884c7d659a2feaa0c55ad015a3bf4f1b2b0b822cd15d6c15b0f00a08"}]}]}}
        """.formatted(identifier, identifier);
  }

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
    when(fetcher.fetch(any())).thenAnswer(
        invocation -> upstream(data.toString()));
  }

  private static HttpRemoteFetcher.Result upstream(String body) {
    return new HttpRemoteFetcher.Result(
        200, Map.of(), new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8)));
  }

  private static HttpRemoteFetcher.Result upstreamStatus(int status) {
    return new HttpRemoteFetcher.Result(status, Map.of(),
        new ByteArrayInputStream(new byte[0]));
  }

  private static RepositoryRuntime proxyMember() {
    return new RepositoryRuntime(5L, "winget-proxy", RepositoryFormat.WINGET, RepositoryType.PROXY,
        "winget-proxy", true, 1L, null, null, null, true, "https://upstream.example", 60, 30, true,
        null, List.of());
  }

  private static RepositoryRuntime proxyMember2() {
    return new RepositoryRuntime(6L, "winget-proxy-two", RepositoryFormat.WINGET,
        RepositoryType.PROXY, "winget-proxy-two", true, 1L, null, null, null, true,
        "https://upstream.example", 60, 30, true, null, List.of());
  }

  private static RepositoryRuntime groupOf(RepositoryRuntime... members) {
    return new RepositoryRuntime(99L, "winget-group", RepositoryFormat.WINGET,
        RepositoryType.GROUP, "winget-group", true, null, null, null, null, true, null, 60, 30,
        true, null, List.of(members));
  }

  private void publish(long repositoryId, String identifier, String... versions) {
    hosted.publish(runtime(repositoryId, RepositoryType.HOSTED, "ALLOW"), manifest(identifier, versions));
  }

  private static RepositoryRuntime group(long... repositoryIds) {
    List<RepositoryRuntime> members = java.util.Arrays.stream(repositoryIds)
        .mapToObj(id -> runtime(id, RepositoryType.HOSTED, "ALLOW"))
        .toList();
    return new RepositoryRuntime(99L, "winget-group", RepositoryFormat.WINGET,
        RepositoryType.GROUP, "winget-group", true, null, null, null, null, true, null, 60, 30,
        true, null, members);
  }

  private WingetSearchRequest request(int maximumResults) throws Exception {
    return WingetSearchRequest.parse(
        mapper.readTree("{\"MaximumResults\":" + maximumResults + "}"));
  }

  /** A search request with no MaximumResults: unbounded total, page size 20. */
  private WingetSearchRequest request() throws Exception {
    return WingetSearchRequest.parse(mapper.readTree("{}"));
  }

  private static RepositoryRuntime runtime(long id, RepositoryType type, String writePolicy) {
    return new RepositoryRuntime(id, "winget-" + id, RepositoryFormat.WINGET, type,
        "winget-" + type.name().toLowerCase(), true, 1L, writePolicy, null, null, true, null,
        60, 30, true, null, List.of());
  }

  private WingetManifest manifest(String identifier, String... versions) {
    String publisher = identifier.substring(0, identifier.indexOf('.'));
    StringBuilder body = new StringBuilder("{\"PackageIdentifier\":\"" + identifier + "\",\"Versions\":[");
    for (int i = 0; i < versions.length; i++) {
      if (i > 0) {
        body.append(',');
      }
      body.append("""
          {"PackageIdentifier":"%s","PackageVersion":"%s",
           "DefaultLocale":{"PackageLocale":"en-US","Publisher":"%s","PackageName":"%s Tool","ShortDescription":"Contoso tool for tests"},
           "Installers":[{"InstallerType":"msi","Architecture":"x64","InstallerUrl":"https://contoso.example/setup.msi","InstallerSha256":"9f86d081884c7d659a2feaa0c55ad015a3bf4f1b2b0b822cd15d6c15b0f00a08"}]}
          """.formatted(identifier, versions[i], publisher, publisher));
    }
    body.append("]}");
    try {
      return parser.parse(mapper.readTree(body.toString()));
    } catch (Exception invalid) {
      throw new IllegalStateException(invalid);
    }
  }
}
