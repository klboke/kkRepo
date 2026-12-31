package com.github.klboke.kkrepo.server.routing.winget;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.persistence.jdbc.api.WingetDao;
import com.github.klboke.kkrepo.server.routing.RepositoryProtocolRequest;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import com.github.klboke.kkrepo.server.runtime.proxy.HttpRemoteFetcher;
import com.github.klboke.kkrepo.server.winget.WingetHostedService;
import com.github.klboke.kkrepo.server.winget.WingetProxyService;
import com.github.klboke.kkrepo.server.winget.WingetService;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.IntStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.http.HttpMethod;
import org.springframework.mock.web.MockHttpServletRequest;

/** Pages like the WinGet client: it echoes the JSON token as a header until none is returned. */
class WingetSearchPaginationTest {
  private static final String BODY = "{\"FetchAllManifests\":true}";
  private static final List<String> IDENTIFIERS =
      IntStream.range(0, 21).mapToObj("Contoso.Tool%02d"::formatted).toList();

  private final ObjectMapper mapper = new ObjectMapper();
  private final WingetDao dao = mock(WingetDao.class);
  private final HttpRemoteFetcher fetcher = mock(HttpRemoteFetcher.class);
  private final WingetHostedService hosted = new WingetHostedService(dao, mapper);
  private final WingetProtocolHandler handler = new WingetProtocolHandler(
      new WingetService(hosted, new WingetProxyService(dao, hosted, fetcher, mapper)), mapper);
  private final RepositoryRuntime hostedRuntime = runtime(RepositoryType.HOSTED, List.of());

  @BeforeEach
  void storeTheCatalog() {
    when(dao.searchPackageIdentifiers(any(Long.class), any(), any(Integer.class), any(Integer.class)))
        .thenAnswer(call -> IDENTIFIERS.stream()
            .skip(call.<Integer>getArgument(3)).limit(call.<Integer>getArgument(2)).toList());
    when(dao.listSummaries(any(Long.class), any())).thenAnswer(call ->
        call.<List<String>>getArgument(1).stream().map(WingetSearchPaginationTest::row).toList());
  }

  @ParameterizedTest
  @EnumSource(RepositoryType.class)
  void everyPackageIsReturnedOnceWhenMaximumResultsIsOmitted(RepositoryType type) throws Exception {
    // The proxy reads another hosted repository, so its upstream answers with the same pages.
    when(fetcher.fetch(any())).thenAnswer(call -> new HttpRemoteFetcher.Result(200, Map.of(),
        new ByteArrayInputStream(mapper.writeValueAsBytes(search(hostedRuntime,
            call.getArgument(0, HttpRemoteFetcher.Request.class)
                .extraHeaders().get("ContinuationToken"))))));
    RepositoryRuntime repository = type == RepositoryType.HOSTED ? hostedRuntime
        : runtime(type, type == RepositoryType.GROUP ? List.of(hostedRuntime) : List.of());

    List<String> found = new ArrayList<>();
    Set<String> tokens = new HashSet<>();
    String token = null;
    do {
      JsonNode page = search(repository, token);
      page.path("Data").forEach(item -> found.add(item.path("PackageIdentifier").asText()));
      token = page.path("ContinuationToken").asText(null);
      assertTrue(token == null || tokens.add(token), "The client rejects a repeated token");
    } while (token != null);

    assertEquals(IDENTIFIERS, found);
  }

  private JsonNode search(RepositoryRuntime repository, String token) {
    MockHttpServletRequest servlet = new MockHttpServletRequest("POST", "/manifestSearch");
    servlet.setContent(BODY.getBytes(StandardCharsets.UTF_8));
    if (token != null) {
      servlet.addHeader("ContinuationToken", token);
    }
    var response = handler.handle(new RepositoryProtocolRequest(repository, repository.name(),
        "manifestSearch", HttpMethod.POST, servlet, "application/json", null));
    assertEquals(200, response.getStatusCode().value());
    return (ObjectNode) response.getBody();
  }

  private static WingetDao.ManifestRecord row(String identifier) {
    return new WingetDao.ManifestRecord(1L, 1L, identifier, "1.0.0", "", "en-US", "Tool",
        "Contoso", "", identifier.toLowerCase(), "{\"packageIdentifier\":\"" + identifier
        + "\",\"packageVersion\":\"1.0.0\"}", null, "sha", Instant.now());
  }

  private static RepositoryRuntime runtime(RepositoryType type, List<RepositoryRuntime> members) {
    return new RepositoryRuntime(1L, "winget-" + type, RepositoryFormat.WINGET, type,
        "winget-" + type.name().toLowerCase(), true, 1L, "ALLOW", null, null, true,
        "https://upstream.example/repository/winget", 60, 30, true, null, members);
  }
}
