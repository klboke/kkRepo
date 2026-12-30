package com.github.klboke.kkrepo.server.runtime.proxy;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import java.io.ByteArrayInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.server.runtime.proxy.RepositoryOutboundBlock.Blocked;
import com.github.klboke.kkrepo.server.runtime.security.OutboundRequestPolicy;
import com.github.klboke.kkrepo.server.runtime.security.SecurityValidationException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class HttpRemoteFetcherTest {

  @Test
  void blockedRequestStopsBeforeDnsAndDoesNotCountAsAnUpstreamFailure() throws Exception {
    var guard = mock(com.github.klboke.kkrepo.server.runtime.proxy.RepositoryOutboundBlock.class);
    var policy = mock(OutboundRequestPolicy.class);
    var transport = mock(ProxiedHttpClientFactory.class);
    var metrics = mock(com.github.klboke.kkrepo.server.runtime.metrics.KkRepoMetrics.class);
    var fetcher = new HttpRemoteFetcher(policy, metrics, transport, "HTTP_1_1", 30, 60, 300, 5, 0);
    fetcher.setOutboundBlock(guard);
    org.mockito.Mockito.doThrow(new Blocked()).when(guard).check("proxy");
    assertThrows(Blocked.class, () -> fetcher.fetch(publicHttpsRequest(null, null, false)));
    org.mockito.Mockito.verifyNoInteractions(policy, transport);
    verify(metrics, org.mockito.Mockito.never()).recordProxyRemote(
        any(), any(), any(), any(), org.mockito.ArgumentMatchers.anyInt(), any(), any());
  }

  @Test
  void publicHttpsCanonicalRequestRejectsBodiesAndEnabledOutboundProxies() {
    byte[] body = "{}".getBytes(StandardCharsets.UTF_8);
    var error = assertThrows(IllegalArgumentException.class,
        () -> publicHttpsRequest(null, body, false));
    assertEquals("PUBLIC_HTTPS supports direct content GET/HEAD only", error.getMessage());
    for (var type : OutboundProxyConfig.Type.values()) {
      var proxy = new OutboundProxyConfig(type, "proxy.example", 8080, null, null);
      assertThrows(IllegalArgumentException.class, () -> publicHttpsRequest(proxy, null, false));
    }
    var disabled = new OutboundProxyConfig(null, "", 0, null, null);
    assertEquals(false, publicHttpsRequest(disabled, null, false).headOnly());
    assertEquals(true, publicHttpsRequest(null, null, true).headOnly());
  }

  private static HttpRemoteFetcher.Request publicHttpsRequest(
      OutboundProxyConfig proxy, byte[] body, boolean headOnly) {
    return new HttpRemoteFetcher.Request("https://repo.example/file", null, null, null, null,
        headOnly, "proxy", "maven2", null, null, Set.of(), proxy, null, body,
        body == null ? null : "application/json", null, null,
        com.github.klboke.kkrepo.server.runtime.security.ProxyRedirectPolicy.PUBLIC_HTTPS);
  }

  @Test
  void publicHttpsAllowsNewCdnButStripsCredentialsAndRejectsDowngrade() {
    var runtime = mock(RepositoryRuntime.class);
    when(runtime.name()).thenReturn("proxy");
    when(runtime.proxyRemoteUrl()).thenReturn("https://repo.example.com");
    when(runtime.proxyRemoteUsername()).thenReturn("robot");
    when(runtime.proxyRemotePassword()).thenReturn("secret");
    var ntlm = new com.github.klboke.kkrepo.server.runtime.proxy.NtlmCredentials("robot", "secret", "domain", "host");
    when(runtime.ntlmCredentials()).thenReturn(ntlm);
    when(runtime.allowedRedirectHosts()).thenReturn(Set.of());
    when(runtime.contentRedirectPolicy()).thenReturn(
        com.github.klboke.kkrepo.server.runtime.security.ProxyRedirectPolicy.PUBLIC_HTTPS);
    var request = HttpRemoteFetcher.Request.get("https://repo.example.com/file")
        .withRepositoryForContent(runtime).withAccept("application/octet-stream")
        .withConditional("etag", null).withTimeoutProfile(HttpRemoteFetcher.TimeoutProfile.METADATA);
    URI origin = URI.create(request.url());
    URI cdn = URI.create("https://rotating.example.org/file");
    assertSame(ntlm, request.ntlmCredentialsForRedirect(origin, origin));
    assertEquals("rotating.example.org", request.trustedHostForRedirect(origin, cdn));
    assertNull(request.authorizationHeaderForRedirect(origin, cdn));
    assertNull(request.ntlmCredentialsForRedirect(origin, cdn));
    assertThrows(SecurityValidationException.class, () ->
        request.trustedHostForRedirect(origin, URI.create("http://rotating.example.org/file")));
    var metadata = HttpRemoteFetcher.Request.get(cdn.toString()).withRepositoryRedirectBoundary(runtime);
    assertNull(metadata.authorizationHeader());
    assertEquals(request.redirectPolicy(), metadata.redirectPolicy());
    assertEquals(com.github.klboke.kkrepo.server.runtime.security.ProxyRedirectPolicy.ALLOWLIST,
        request.withBody("application/json", "{}".getBytes(StandardCharsets.UTF_8)).redirectPolicy());
    assertThrows(SecurityValidationException.class,
        () -> metadata.withBody("application/json", "{}".getBytes(StandardCharsets.UTF_8)));
    assertEquals(com.github.klboke.kkrepo.server.runtime.security.ProxyRedirectPolicy.ALLOWLIST,
        HttpRemoteFetcher.Request.get("https://repo.example.com/file")
            .withBody("application/json", "{}".getBytes(StandardCharsets.UTF_8))
            .withRepositoryForContent(runtime).redirectPolicy());
  }

  @Test
  void repositoryConfigurationAloneDoesNotGrantContentAuthorityToUnknownGetPurpose() {
    var runtime = mock(RepositoryRuntime.class);
    when(runtime.proxyRemoteUrl()).thenReturn("https://repo.example");
    when(runtime.contentRedirectPolicy()).thenReturn(com.github.klboke.kkrepo.server.runtime.security.ProxyRedirectPolicy.PUBLIC_HTTPS);
    when(runtime.strictRedirectHosts()).thenReturn(Set.of("cdn.example"));
    var unknown = HttpRemoteFetcher.Request.get("https://repo.example/authenticate").withRepository(runtime);
    assertEquals(com.github.klboke.kkrepo.server.runtime.security.ProxyRedirectPolicy.ALLOWLIST, unknown.redirectPolicy());
    assertEquals(Set.of("cdn.example"), unknown.allowedUnsignedRedirectHosts());
    assertThrows(SecurityValidationException.class, () -> unknown.trustedHostForRedirect(
        URI.create(unknown.url()), URI.create("https://unlisted.example/token")));
  }

  @Test
  void publicHttpsRequestUsesIndependentPublicAddressPolicy() {
    var policy = mock(OutboundRequestPolicy.class);
    var target = mock(OutboundRequestPolicy.ResolvedHttpTarget.class);
    when(target.uri()).thenReturn(URI.create("https://cdn.example.org/file"));
    when(policy.resolvePublicHttpsTarget("https://cdn.example.org/file", "content")).thenReturn(target);
    var runtime = mock(RepositoryRuntime.class);
    when(runtime.allowedRedirectHosts()).thenReturn(Set.of());
    when(runtime.contentRedirectPolicy()).thenReturn(
        com.github.klboke.kkrepo.server.runtime.security.ProxyRedirectPolicy.PUBLIC_HTTPS);
    var request = HttpRemoteFetcher.Request.get("https://cdn.example.org/file")
        .withRepositoryForContent(runtime, false);
    assertSame(target, request.resolvedTarget(policy, "content"));
    verify(policy).resolvePublicHttpsTarget("https://cdn.example.org/file", "content");
  }

  @Test
  void publicHttpsTransportFollowsRedirectsWithoutCredentialsAndBoundsCycles() throws Exception {
    var policy = mock(OutboundRequestPolicy.class);
    when(policy.resolvePublicHttpsTarget(anyString(), anyString())).thenAnswer(invocation -> {
      var target = mock(OutboundRequestPolicy.ResolvedHttpTarget.class);
      when(target.uri()).thenReturn(URI.create(invocation.getArgument(0, String.class)));
      return target;
    });
    var transport = mock(ProxiedHttpClientFactory.class);
    var headers = org.mockito.ArgumentCaptor.forClass(Map.class);
    var redirectResponse = response(307, Map.of("Location", "https://cdn.example.org/file"), "");
    var contentResponse = response(200, Map.of(), "artifact");
    when(transport.execute(nullable(String.class), nullable(OutboundProxyConfig.class), eq("GET"),
        any(OutboundRequestPolicy.ResolvedHttpTarget.class), headers.capture(), nullable(byte[].class), anyLong()))
        .thenReturn(redirectResponse, contentResponse);
    var runtime = mock(RepositoryRuntime.class);
    when(runtime.proxyRemoteUrl()).thenReturn("https://repo.example.com");
    when(runtime.proxyRemoteBearerToken()).thenReturn("test-token");
    when(runtime.allowedRedirectHosts()).thenReturn(Set.of());
    when(runtime.contentRedirectPolicy()).thenReturn(
        com.github.klboke.kkrepo.server.runtime.security.ProxyRedirectPolicy.PUBLIC_HTTPS);
    var request = HttpRemoteFetcher.Request.get("https://repo.example.com/file").withRepositoryForContent(runtime).withByteRange("bytes=100-", "\"v1\"");
    var fetcher = new HttpRemoteFetcher(policy, null, transport, "HTTP_1_1", 30, 60, 300, 0, 0);
    try (var result = fetcher.fetch(request)) {
      assertEquals("artifact", new String(result.body().readAllBytes(), StandardCharsets.UTF_8));
    }
    assertEquals("Bearer test-token", headers.getAllValues().get(0).get("Authorization"));
    assertNull(headers.getAllValues().get(1).get("Authorization"));
    for (var sent : headers.getAllValues()) {
      assertEquals("bytes=100-", sent.get("Range"));
      assertEquals("\"v1\"", sent.get("If-Range"));
      assertEquals("identity", sent.get("Accept-Encoding"));
    }
    when(transport.execute(nullable(String.class), nullable(OutboundProxyConfig.class), eq("GET"),
        any(OutboundRequestPolicy.ResolvedHttpTarget.class), anyMap(), nullable(byte[].class), anyLong()))
        .thenAnswer(invocation -> response(307,
            Map.of("Location", "https://cdn.example.org/loop?signature=private-fixture"), ""));
    var error = assertThrows(IOException.class, () -> fetcher.fetch(request));
    org.junit.jupiter.api.Assertions.assertFalse(error.getMessage().contains("private-fixture"));
  }

  @ParameterizedTest
  @ValueSource(strings = {"/maven/^4.2.0.pom", "/maven/a b.pom", "/maven/%zz.pom", "http://[invalid/path"})
  void malformedRedirectIsAnIoFailureAndReleasesResponse(String location) throws Exception {
    ProxiedHttpClientFactory transport = mock(ProxiedHttpClientFactory.class);
    var redirect = response(302, Map.of("Location", location), "");
    when(transport.execute(nullable(String.class), nullable(OutboundProxyConfig.class), eq("GET"),
        any(OutboundRequestPolicy.ResolvedHttpTarget.class), anyMap(), nullable(byte[].class), anyLong()))
        .thenReturn(redirect);
    var fetcher = new HttpRemoteFetcher(OutboundRequestPolicy.allowPrivateForTests(), null, transport,
        "HTTP_1_1", 30, 60, 300, 2, 1);

    IOException error = assertThrows(IOException.class, () -> fetcher.fetchWithBodyRetry(
        HttpRemoteFetcher.Request.get("http://127.0.0.1/artifact.pom"), "artifact.pom", result -> result.status()));

    assertEquals("Invalid redirect URI returned by upstream", error.getMessage());
    assertInstanceOf(IllegalArgumentException.class, error.getCause());
    verify(redirect, atLeastOnce()).close();
    verify(transport).execute(nullable(String.class), nullable(OutboundProxyConfig.class), eq("GET"),
        any(OutboundRequestPolicy.ResolvedHttpTarget.class), anyMap(), nullable(byte[].class), anyLong());
  }

  @Test
  void pinnedAlternateHostEnforcesEveryRedirectWithoutCredentials() {
    var request = HttpRemoteFetcher.Request.get("https://cdn.example.org/demo.tgz")
        .withRedirectBoundary();
    URI current = URI.create(request.url());
    assertEquals("cdn.example.org", request.trustedHostForRedirect(current, current.resolve("/next.tgz")));
    assertNull(request.authorizationHeaderForRedirect(current, current.resolve("/next.tgz")));
    assertThrows(SecurityValidationException.class, () -> request.trustedHostForRedirect(
        current, URI.create("https://unapproved.example/demo.tgz")));
    assertThrows(SecurityValidationException.class, () -> request.authorizationHeaderForRedirect(
        current, URI.create("https://unapproved.example/demo.tgz")));
  }

  @Test
  void metadataSelectedTarballsKeepRepositoryTimeoutUnlessTheCallerOverridesIt() {
    var runtime = org.mockito.Mockito.spy(runtime(
        "https://repo.example.com/npm", null, null, null, Set.of("cdn.example.org")));
    when(runtime.proxyTimeoutSeconds()).thenReturn(60);
    String url = "https://cdn.example.org/demo.tgz";
    var request = HttpRemoteFetcher.Request.get(url).withRepositoryRedirectBoundary(runtime)
        .withTimeoutProfile(HttpRemoteFetcher.TimeoutProfile.CONTENT);
    assertEquals(Duration.ofSeconds(60), request.timeout());
    var explicit = new HttpRemoteFetcher.Request(url, null, null, Duration.ofSeconds(8), false);
    assertEquals(Duration.ofSeconds(8), explicit.withRepositoryRedirectBoundary(runtime).timeout());
  }

  @Test
  void metadataRedirectsTrustOnlyTheConfiguredOriginAndApprovedCdnHosts() {
    var runtime = runtime("https://repo.example.com/npm", "robot", "secret", null, Set.of("cdn.example.org"));
    var request = HttpRemoteFetcher.Request.get("https://cdn.example.org/demo.tgz")
        .withRepositoryRedirectBoundary(runtime);
    URI cdn = URI.create(request.url());
    URI origin = URI.create("https://repo.example.com/npm/demo.tgz");
    assertNull(request.authorizationHeader());
    assertEquals("Basic cm9ib3Q6c2VjcmV0", request.authorizationHeaderForRedirect(cdn, origin));
    assertEquals("repo.example.com", request.trustedHostForRedirect(cdn, origin));
    assertNull(request.authorizationHeaderForRedirect(cdn, cdn.resolve("/next.tgz")));
    for (String unsafe : List.of("http://repo.example.com/demo.tgz", "https://repo.example.com:8443/demo.tgz",
        "https://other.example.org/demo.tgz")) {
      assertThrows(SecurityValidationException.class,
          () -> request.authorizationHeaderForRedirect(cdn, URI.create(unsafe)));
      assertThrows(SecurityValidationException.class,
          () -> request.trustedHostForRedirect(cdn, URI.create(unsafe)));
    }
    assertThrows(SecurityValidationException.class,
        () -> HttpRemoteFetcher.Request.get("https://other.example.org/demo.tgz").withRepositoryRedirectBoundary(runtime));
    var ntlmRuntime = org.mockito.Mockito.spy(runtime);
    var ntlm = new com.github.klboke.kkrepo.server.runtime.proxy.NtlmCredentials("robot", "secret", "domain", "host");
    when(ntlmRuntime.ntlmCredentials()).thenReturn(ntlm);
    var ntlmRequest = HttpRemoteFetcher.Request.get(cdn.toString()).withRepositoryRedirectBoundary(ntlmRuntime);
    assertNull(ntlmRequest.ntlmCredentials());
    assertSame(ntlm, ntlmRequest.ntlmCredentialsForRedirect(cdn, origin));
    assertNull(ntlmRequest.ntlmCredentialsForRedirect(origin, cdn));
  }

  @Test
  void fetchRestoresOriginAuthorizationAfterMultipleCdnHops() throws Exception {
    ProxiedHttpClientFactory transport = mock(ProxiedHttpClientFactory.class);
    List<String> authorizations = new ArrayList<>();
    List<String> targets = List.of("http://127.0.0.1:8082/start", "http://localhost:8081/first",
        "http://127.0.0.1:8082/again", "http://localhost:8081/final");
    when(transport.execute(anyString(), nullable(OutboundProxyConfig.class), eq("GET"),
        any(OutboundRequestPolicy.ResolvedHttpTarget.class), anyMap(), nullable(byte[].class), anyLong()))
        .thenAnswer(invocation -> {
          OutboundRequestPolicy.ResolvedHttpTarget target = invocation.getArgument(3);
          Map<String, String> headers = invocation.getArgument(4);
          int index = authorizations.size();
          assertEquals(targets.get(index), target.uri().toString());
          authorizations.add(headers.get("Authorization"));
          return index + 1 < targets.size()
              ? response(302, Map.of("Location", targets.get(index + 1)), "")
              : response(200, Map.of(), "tarball");
        });
    var fetcher = new HttpRemoteFetcher(OutboundRequestPolicy.allowPrivateForTests(), null, transport,
        "HTTP_1_1", 30, 60, 300, 2, 1);
    var request = HttpRemoteFetcher.Request.get(targets.getFirst())
        .withRepositoryRedirectBoundary(runtime("http://localhost:8081/npm", null, null, "secret", Set.of("127.0.0.1")))
        .withAccept("application/octet-stream").withConditional(null, null).withTimeoutProfile(HttpRemoteFetcher.TimeoutProfile.CONTENT);
    try (var result = fetcher.fetch(request)) {
      assertEquals("tarball", new String(result.body().readAllBytes(), StandardCharsets.UTF_8));
    }
    assertEquals(java.util.Arrays.asList(null, "Bearer secret", null, "Bearer secret"), authorizations);
  }

  @Test
  void resultParsesContentLengthDefensively() {
    assertEquals(
        42L,
        new HttpRemoteFetcher.Result(
            200, Map.of("content-length", " 42 "), InputStream.nullInputStream())
            .contentLength());
    assertEquals(
        0L,
        new HttpRemoteFetcher.Result(
            200, Map.of("Content-Length", "-1"), InputStream.nullInputStream())
            .contentLength());
    assertEquals(
        0L,
        new HttpRemoteFetcher.Result(
            200, Map.of("Content-Length", "invalid"), InputStream.nullInputStream())
            .contentLength());
    assertEquals(
        0L,
        new HttpRemoteFetcher.Result(200, Map.of(), InputStream.nullInputStream())
            .contentLength());
  }

  @Test
  void httpVersionDefaultsToHttp11() {
    assertEquals(HttpClient.Version.HTTP_1_1, HttpRemoteFetcher.httpVersion(null));
    assertEquals(HttpClient.Version.HTTP_1_1, HttpRemoteFetcher.httpVersion(""));
    assertEquals(HttpClient.Version.HTTP_1_1, HttpRemoteFetcher.httpVersion("HTTP_1_1"));
    assertEquals(HttpClient.Version.HTTP_1_1, HttpRemoteFetcher.httpVersion("HTTP/1.1"));
  }

  @Test
  void httpVersionRecognizesHttp2ForDowngradeWarning() {
    assertEquals(HttpClient.Version.HTTP_2, HttpRemoteFetcher.httpVersion("HTTP_2"));
    assertEquals(HttpClient.Version.HTTP_2, HttpRemoteFetcher.httpVersion("http2"));
    assertEquals(HttpClient.Version.HTTP_2, HttpRemoteFetcher.httpVersion("2"));

    HttpRemoteFetcher fetcher = new HttpRemoteFetcher(
        null, null, null, "HTTP_2", 11, 22, 33, 7, 1);
    assertEquals(
        Duration.ofSeconds(33),
        fetcher.requestTimeout(HttpRemoteFetcher.Request.get("https://repo.example/artifact.jar")));
  }

  @Test
  void convenienceConstructorCannotExecuteWithoutPinnedTransportFactory() {
    HttpRemoteFetcher fetcher =
        new HttpRemoteFetcher(OutboundRequestPolicy.allowPrivateForTests());

    IllegalStateException error = assertThrows(
        IllegalStateException.class,
        () -> fetcher.fetch(HttpRemoteFetcher.Request.get("http://localhost/artifact.jar")));

    assertEquals("Outbound HTTP client factory is required", error.getMessage());
  }

  @Test
  void requestTimeoutUsesSharedProxyDefaults() {
    HttpRemoteFetcher fetcher = new HttpRemoteFetcher(null, null, null, "HTTP_1_1", 11, 22, 33, 7, 1);

    assertEquals(
        Duration.ofSeconds(11),
        fetcher.requestTimeout(new HttpRemoteFetcher.Request(
            "https://repo.example/-/v1/search", null, null, null, false)
            .withTimeoutProfile(HttpRemoteFetcher.TimeoutProfile.SEARCH)));
    assertEquals(
        Duration.ofSeconds(22),
        fetcher.requestTimeout(new HttpRemoteFetcher.Request(
            "https://repo.example/maven-metadata.xml", null, null, null, false)
            .withTimeoutProfile(HttpRemoteFetcher.TimeoutProfile.METADATA)));
    assertEquals(
        Duration.ofSeconds(33),
        fetcher.requestTimeout(new HttpRemoteFetcher.Request(
            "https://repo.example/artifact.jar", null, null, null, false)
            .withTimeoutProfile(HttpRemoteFetcher.TimeoutProfile.CONTENT)));
    assertEquals(
        Duration.ofSeconds(33),
        fetcher.requestTimeout(new HttpRemoteFetcher.Request(
            "https://repo.example/artifact.jar", null, null, null, false)));
    assertEquals(
        Duration.ofSeconds(7),
        fetcher.requestTimeout(new HttpRemoteFetcher.Request(
            "https://repo.example/artifact.jar", null, null, null, true)));
    assertEquals(
        Duration.ofSeconds(9),
        fetcher.requestTimeout(new HttpRemoteFetcher.Request(
            "https://repo.example/artifact.jar", null, null, Duration.ofSeconds(9), false)));
  }

  @Test
  void requestUriMustPassOutboundPolicyValidation() {
    HttpRemoteFetcher.Request request = HttpRemoteFetcher.Request.get("http://127.0.0.1/artifact.jar");

    assertThrows(
        SecurityValidationException.class,
        () -> request.validatedUri(new OutboundRequestPolicy(false, ""), "remote fetch"));
  }

  @Test
  void requestWithoutTrustedHostDoesNotPinOutboundHost() {
    HttpRemoteFetcher.Request request = HttpRemoteFetcher.Request.get("https://localhost/artifact.jar");

    assertEquals("localhost",
        request.validatedUri(new OutboundRequestPolicy(false, "localhost"), "remote fetch").getHost());
  }

  @Test
  void requestUriMustRemainOnRepositoryRemoteHost() {
    RepositoryRuntime runtime = new RepositoryRuntime(
        1,
        "maven-proxy",
        RepositoryFormat.MAVEN2,
        RepositoryType.PROXY,
        "maven2-proxy",
        true,
        1L,
        null,
        "RELEASE",
        "STRICT",
        true,
        "https://localhost/maven2",
        1440,
        1440,
        List.of());
    HttpRemoteFetcher.Request trusted = HttpRemoteFetcher.Request
        .get("https://localhost/maven2/com/example/app.jar")
        .withRepository(runtime);
    HttpRemoteFetcher.Request tampered = new HttpRemoteFetcher.Request(
        "https://127.0.0.1/maven2/com/example/app.jar",
        trusted.etag(),
        trusted.lastModified(),
        trusted.timeout(),
        trusted.timeoutProfile(),
        trusted.headOnly(),
        trusted.repository(),
        trusted.format(),
        trusted.trustedHost());

    OutboundRequestPolicy policy = new OutboundRequestPolicy(false, "localhost,127.0.0.1");
    assertEquals("localhost", trusted.validatedUri(policy, "remote fetch").getHost());
    SecurityValidationException error = assertThrows(
        SecurityValidationException.class,
        () -> tampered.validatedUri(policy, "remote fetch"));
    assertEquals("remote fetch URL host must remain localhost", error.getMessage());
  }

  @Test
  void remoteAuthorizationIsPinnedToRepositoryRemoteOrigin() {
    RepositoryRuntime runtime = runtime("robot", "secret", null);

    HttpRemoteFetcher.Request httpSameHost = HttpRemoteFetcher.Request
        .get("http://repo.example.com/maven2/com/example/app.jar")
        .withRepository(runtime);
    HttpRemoteFetcher.Request differentPort = HttpRemoteFetcher.Request
        .get("https://repo.example.com:8443/maven2/com/example/app.jar")
        .withRepository(runtime);
    HttpRemoteFetcher.Request sameOrigin = HttpRemoteFetcher.Request
        .get("https://repo.example.com/maven2/com/example/app.jar")
        .withRepository(runtime);

    assertNull(httpSameHost.authorizationHeader());
    assertNull(differentPort.authorizationHeader());
    assertNotNull(sameOrigin.authorizationHeader());
  }

  @ParameterizedTest(name = "configured HTTP remote {0} trusts upgraded request {1}")
  @CsvSource({
      "http://repo.example.com/maven2, https://repo.example.com/maven2/app.jar",
      "http://repo.example.com:80/maven2, https://repo.example.com:443/maven2/app.jar",
      "http://repo.example.com:8080/maven2, https://repo.example.com:8080/maven2/app.jar"
  })
  void remoteAuthorizationRecognizesSafeSameHostHttpToHttpsUpgrade(
      String remoteUrl, String requestUrl) {
    HttpRemoteFetcher.Request request = HttpRemoteFetcher.Request
        .get(requestUrl)
        .withRepository(runtime(remoteUrl, "robot", "secret", null));

    assertEquals("repo.example.com", request.trustedHost());
    assertNotNull(request.authorizationHeader());
  }

  @Test
  void relativeRemoteRequestDoesNotReceiveRepositoryTrustOrCredentials() {
    HttpRemoteFetcher.Request request = HttpRemoteFetcher.Request
        .get("/maven2/com/example/app.jar")
        .withRepository(runtime("https://repo.example.com/maven2", "robot", "secret", null));

    assertNull(request.trustedHost());
    assertNull(request.authorizationHeader());
  }

  @Test
  void redirectAuthorizationRequiresSameOrigin() {
    HttpRemoteFetcher.Request request = HttpRemoteFetcher.Request
        .get("https://repo.example.com/maven2/com/example/app.jar")
        .withRepository(runtime("robot", "secret", null));
    URI current = URI.create("https://repo.example.com/maven2/com/example/app.jar");

    assertEquals(
        request.authorizationHeader(),
        request.authorizationHeaderForRedirect(current, URI.create("https://repo.example.com/maven2/redirect.jar")));
    assertThrows(
        SecurityValidationException.class,
        () -> request.authorizationHeaderForRedirect(current, URI.create("https://repo.example.com:8443/maven2/redirect.jar")));
    assertThrows(
        SecurityValidationException.class,
        () -> request.authorizationHeaderForRedirect(current, URI.create("http://repo.example.com/maven2/redirect.jar")));
  }

  @Test
  void credentiallessRepositoryRequestAllowsSameHostHttpToHttpsUpgrade() {
    HttpRemoteFetcher.Request credentialless = HttpRemoteFetcher.Request
        .get("http://repo.example.com/maven2/com/example/app.jar")
        .withRepository(runtime("http://repo.example.com/maven2", null, null, null));
    URI defaultCurrent = URI.create("http://repo.example.com/maven2/com/example/app.jar");
    URI defaultUpgrade = URI.create("https://repo.example.com/maven2/redirect.jar");

    assertNull(credentialless.authorizationHeader());
    assertNull(credentialless.authorizationHeaderForRedirect(defaultCurrent, defaultUpgrade));
    assertEquals("repo.example.com", credentialless.trustedHostForRedirect(defaultCurrent, defaultUpgrade));
  }

  @ParameterizedTest(name = "safe upgrade {0} -> {1}")
  @CsvSource({
      "http://repo.example.com/artifact.jar, https://repo.example.com/artifact.jar",
      "http://repo.example.com:80/artifact.jar, https://repo.example.com:443/artifact.jar",
      "http://repo.example.com:80/artifact.jar, https://repo.example.com/artifact.jar",
      "http://repo.example.com/artifact.jar, https://repo.example.com:443/artifact.jar",
      "http://repo.example.com:8080/artifact.jar, https://repo.example.com:8080/artifact.jar",
      "http://repo.example.com:443/artifact.jar, https://repo.example.com/artifact.jar",
      "http://repo.example.com/artifact.jar, https://repo.example.com:80/artifact.jar",
      "http://REPO.example.com/artifact.jar, https://repo.EXAMPLE.com/artifact.jar"
  })
  void redirectAuthorizationAllowsSafeSameHostHttpToHttpsUpgrade(
      String currentUrl, String redirectedUrl) {
    HttpRemoteFetcher.Request request = HttpRemoteFetcher.Request
        .get(currentUrl)
        .withRepository(runtime(currentUrl, "robot", "secret", null));
    URI current = URI.create(currentUrl);
    URI redirected = URI.create(redirectedUrl);

    assertNotNull(request.authorizationHeader());
    assertEquals(
        request.authorizationHeader(),
        request.authorizationHeaderForRedirect(current, redirected));
    assertEquals("repo.example.com", request.trustedHostForRedirect(current, redirected));
  }

  @ParameterizedTest(name = "unsafe redirect {0} -> {1}")
  @CsvSource({
      "https://repo.example.com/artifact.jar, http://repo.example.com/artifact.jar",
      "http://repo.example.com/artifact.jar, https://cdn.example.com/artifact.jar",
      "http://repo.example.com:8080/artifact.jar, https://repo.example.com/artifact.jar",
      "http://repo.example.com/artifact.jar, https://repo.example.com:8443/artifact.jar",
      "http://repo.example.com:8080/artifact.jar, https://repo.example.com:8443/artifact.jar",
      "https://repo.example.com/artifact.jar, https://repo.example.com:8443/artifact.jar",
      "http://repo.example.com/artifact.jar, ftp://repo.example.com/artifact.jar"
  })
  void redirectAuthorizationRejectsDowngradesCrossHostAndPortChanges(
      String currentUrl, String redirectedUrl) {
    HttpRemoteFetcher.Request request = HttpRemoteFetcher.Request
        .get(currentUrl)
        .withRepository(runtime(currentUrl, "robot", "secret", null));
    URI current = URI.create(currentUrl);
    URI redirected = URI.create(redirectedUrl);

    assertNotNull(request.authorizationHeader());
    assertThrows(
        SecurityValidationException.class,
        () -> request.authorizationHeaderForRedirect(current, redirected));
    assertThrows(
        SecurityValidationException.class,
        () -> request.trustedHostForRedirect(current, redirected));
  }

  @ParameterizedTest(name = "HTTP {0} follows same-host HTTPS upgrade")
  @ValueSource(ints = {301, 302, 303, 307, 308})
  void fetchFollowsSameHostHttpToHttpsUpgradeAndPreservesAuthorization(int redirectStatus)
      throws Exception {
    ProxiedHttpClientFactory transport = mock(ProxiedHttpClientFactory.class);
    List<URI> targets = new ArrayList<>();
    List<String> authorizations = new ArrayList<>();
    when(transport.execute(
        anyString(),
        nullable(OutboundProxyConfig.class),
        eq("GET"),
        any(OutboundRequestPolicy.ResolvedHttpTarget.class),
        anyMap(),
        nullable(byte[].class),
        anyLong())).thenAnswer(invocation -> {
          OutboundRequestPolicy.ResolvedHttpTarget target = invocation.getArgument(3);
          Map<String, String> headers = invocation.getArgument(4);
          targets.add(target.uri());
          authorizations.add(headers.get("Authorization"));
          if ("http".equalsIgnoreCase(target.uri().getScheme())) {
            return response(
                redirectStatus,
                Map.of("Location", "https://localhost/artifact.jar"),
                "");
          }
          return response(200, Map.of(), "upgraded");
        });
    HttpRemoteFetcher fetcher = new HttpRemoteFetcher(
        OutboundRequestPolicy.allowPrivateForTests(), null, transport,
        "HTTP_1_1", 30, 60, 300, 2, 1);
    HttpRemoteFetcher.Request request = HttpRemoteFetcher.Request
        .get("http://localhost/artifact.jar")
        .withRepository(runtime("http://localhost", "robot", "secret", null));

    try (HttpRemoteFetcher.Result result = fetcher.fetch(request)) {
      assertEquals(200, result.status());
      assertEquals("upgraded", new String(result.body().readAllBytes(), StandardCharsets.UTF_8));
    }

    assertEquals(List.of("http", "https"),
        targets.stream().map(URI::getScheme).toList());
    assertEquals(List.of(request.authorizationHeader(), request.authorizationHeader()), authorizations);
  }

  @Test
  void fetchPreservesAuthorizationAcrossUpgradeAndSubsequentSameOriginRedirect() throws Exception {
    ProxiedHttpClientFactory transport = mock(ProxiedHttpClientFactory.class);
    List<URI> targets = new ArrayList<>();
    List<String> authorizations = new ArrayList<>();
    when(transport.execute(
        anyString(),
        nullable(OutboundProxyConfig.class),
        eq("GET"),
        any(OutboundRequestPolicy.ResolvedHttpTarget.class),
        anyMap(),
        nullable(byte[].class),
        anyLong())).thenAnswer(invocation -> {
          OutboundRequestPolicy.ResolvedHttpTarget target = invocation.getArgument(3);
          Map<String, String> headers = invocation.getArgument(4);
          URI uri = target.uri();
          targets.add(uri);
          authorizations.add(headers.get("Authorization"));
          if ("http".equalsIgnoreCase(uri.getScheme())) {
            return response(301, Map.of("Location", "https://localhost/secure/artifact.jar"), "");
          }
          if ("/secure/artifact.jar".equals(uri.getPath())) {
            return response(307, Map.of("Location", "/cdn/artifact.jar"), "");
          }
          return response(200, Map.of(), "redirected");
        });
    HttpRemoteFetcher fetcher = new HttpRemoteFetcher(
        OutboundRequestPolicy.allowPrivateForTests(), null, transport,
        "HTTP_1_1", 30, 60, 300, 3, 1);
    HttpRemoteFetcher.Request request = HttpRemoteFetcher.Request
        .get("http://localhost/artifact.jar")
        .withRepository(runtime("http://localhost", "robot", "secret", null));

    try (HttpRemoteFetcher.Result result = fetcher.fetch(request)) {
      assertEquals(200, result.status());
      assertEquals("redirected", new String(result.body().readAllBytes(), StandardCharsets.UTF_8));
    }

    assertEquals(
        List.of(
            URI.create("http://localhost/artifact.jar"),
            URI.create("https://localhost/secure/artifact.jar"),
            URI.create("https://localhost/cdn/artifact.jar")),
        targets);
    assertEquals(
        List.of(
            request.authorizationHeader(),
            request.authorizationHeader(),
            request.authorizationHeader()),
        authorizations);
  }

  @Test
  void requestWithRepositoryAddsBasicRemoteAuthorizationWhenConfigured() {
    RepositoryRuntime runtime = runtime("robot", "secret", null);

    HttpRemoteFetcher.Request request = HttpRemoteFetcher.Request
        .get("https://repo.example.com/maven2/com/example/app.jar")
        .withRepository(runtime);

    String encoded = Base64.getEncoder().encodeToString("robot:secret".getBytes(StandardCharsets.UTF_8));
    assertEquals("Basic " + encoded, request.authorizationHeader());
  }

  @Test
  void requestWithRepositoryPrefersBearerRemoteAuthorizationWhenConfigured() {
    RepositoryRuntime runtime = runtime("robot", "secret", "upstream-token");

    HttpRemoteFetcher.Request request = HttpRemoteFetcher.Request
        .get("https://repo.example.com/maven2/com/example/app.jar")
        .withRepository(runtime);

    assertEquals("Bearer upstream-token", request.authorizationHeader());
  }

  @Test
  void ohpmUsesRawTokenAndKeepsItWithinTheConfiguredOrigin() {
    var runtime = mock(RepositoryRuntime.class);
    when(runtime.name()).thenReturn("ohpm-proxy");
    when(runtime.format()).thenReturn(RepositoryFormat.OHPM);
    when(runtime.proxyRemoteUrl()).thenReturn("https://registry.example/ohpm");
    when(runtime.proxyRemoteBearerToken()).thenReturn("upstream-token");
    when(runtime.strictRedirectHosts()).thenReturn(Set.of("cdn.example"));
    when(runtime.allowsRedirectHost("cdn.example")).thenReturn(true);
    URI origin = URI.create("https://registry.example/ohpm/@scope/pkg");
    URI cdn = URI.create("https://cdn.example/pkg.har");
    var request = HttpRemoteFetcher.Request.get(origin.toString()).withRepositoryRedirectBoundary(runtime);
    assertEquals("upstream-token", request.authorizationHeader());
    assertEquals("upstream-token", request.authorizationHeaderForRedirect(origin, origin.resolve("pkg.har")));
    assertNull(request.authorizationHeaderForRedirect(origin, cdn));
    var download = HttpRemoteFetcher.Request.get(cdn.toString()).withRepositoryRedirectBoundary(runtime);
    assertNull(download.authorizationHeader());
    assertEquals("upstream-token", download.authorizationHeaderForRedirect(cdn, origin));
  }

  @Test
  void requestWithRepositoryOnlyAddsAuthorizationForPinnedRemoteHost() {
    RepositoryRuntime runtime = runtime("robot", "secret", null);

    HttpRemoteFetcher.Request differentHost = HttpRemoteFetcher.Request
        .get("https://static.example.com/crates/demo/1.0.0/download")
        .withRepository(runtime);
    HttpRemoteFetcher.Request suppressed = HttpRemoteFetcher.Request
        .get("https://repo.example.com/maven2/com/example/app.jar")
        .withRepository(runtime, false);

    assertNull(differentHost.trustedHost());
    assertNull(differentHost.authorizationHeader());
    assertEquals("repo.example.com", suppressed.trustedHost());
    assertNull(suppressed.authorizationHeader());
  }

  @Test
  void repositoryRequestsCanDropAuthorizationForAllowedUnsignedCrossOriginRedirects() {
    RepositoryRuntime runtime = runtime(
        "https://repo.example.com/maven2",
        "robot",
        "secret",
        null,
        Set.of("configured-cdn.example.net"));
    HttpRemoteFetcher.Request request = HttpRemoteFetcher.Request
        .get("https://repo.example.com/maven2/com/example/app.jar")
        .withRepositoryAllowingUnsignedRedirects(runtime, true, Set.of("storage.example.net"));
    URI current = URI.create("https://repo.example.com/maven2/com/example/app.jar");
    URI storage = URI.create("https://storage.example.net/app.jar");
    URI configuredCdn = URI.create("https://configured-cdn.example.net/app.jar");

    assertEquals("repo.example.com", request.trustedHost());
    assertNotNull(request.authorizationHeader());
    assertEquals(
        request.authorizationHeader(),
        request.authorizationHeaderForRedirect(current, URI.create("https://repo.example.com/maven2/redirect.jar")));
    assertNull(request.authorizationHeaderForRedirect(current, storage));
    assertEquals("storage.example.net", request.trustedHostForRedirect(current, storage));
    assertNull(request.authorizationHeaderForRedirect(current, configuredCdn));
    assertEquals(
        "configured-cdn.example.net",
        request.trustedHostForRedirect(current, configuredCdn));
  }

  @Test
  void repositoryRequestsUseConfiguredRedirectHostsAndDropAuthorization() {
    RepositoryRuntime runtime = runtime(
        "https://plugins.gradle.org/m2/",
        "robot",
        "secret",
        null,
        Set.of("PLUGINS-ARTIFACTS.GRADLE.ORG."));
    HttpRemoteFetcher.Request request = HttpRemoteFetcher.Request
        .get("https://plugins.gradle.org/m2/com/example/app.pom")
        .withRepository(runtime);
    URI current = URI.create("https://plugins.gradle.org/m2/com/example/app.pom");
    URI redirected = URI.create("https://plugins-artifacts.gradle.org./com/example/app.pom");

    assertNotNull(request.authorizationHeader());
    assertNull(request.authorizationHeaderForRedirect(current, redirected));
    assertEquals(
        "plugins-artifacts.gradle.org",
        request.trustedHostForRedirect(current, redirected));
  }

  @Test
  void wildcardRedirectsMatchOnlySubdomainsAndDropCredentials() {
    var runtime = runtime("https://quay.io/", "robot", "secret", null, Set.of("*.QUAY.IO."));
    var request = HttpRemoteFetcher.Request.get("https://quay.io/image").withRepository(runtime);
    URI origin = URI.create("https://quay.io/image");
    for (String host : List.of("cdn01.quay.io", "cdn02.quay.io", "nested.cdn.quay.io.")) {
      URI target = URI.create("https://" + host + "/layer");
      assertNull(request.authorizationHeaderForRedirect(origin, target));
      assertEquals(host.replaceAll("\\.$", ""), request.trustedHostForRedirect(origin, target));
    }
    for (String host : List.of("evilquay.io", "quay.io.evil.test", "quay.io")) {
      URI current = URI.create("https://cdn01.quay.io/layer");
      assertThrows(SecurityValidationException.class,
          () -> request.trustedHostForRedirect(current, URI.create("https://" + host + "/layer")));
    }
  }

  @Test
  void explicitRedirectAllowlistDoesNotEstablishTrustWithoutRepositoryRuntime() {
    HttpRemoteFetcher.Request request = HttpRemoteFetcher.Request
        .get("https://repo.example.com/maven2/com/example/app.jar")
        .withRepositoryAllowingUnsignedRedirects(
            null, false, Set.of("cdn.example.net"));
    URI current = URI.create("https://repo.example.com/maven2/com/example/app.jar");
    URI redirected = URI.create("https://cdn.example.net/app.jar");

    assertNull(request.authorizationHeader());
    assertNull(request.trustedHost());
    assertNull(request.trustedHostForRedirect(current, redirected));
  }

  @Test
  void repositoryRequestsCanFollowAllowlistedCrossOriginRedirectsWithoutAuthorization() {
    RepositoryRuntime runtime = runtime(null, null, null);
    HttpRemoteFetcher.Request request = HttpRemoteFetcher.Request
        .get("https://repo.example.com/maven2/com/example/app.jar")
        .withRepositoryAllowingUnsignedRedirects(runtime, true, Set.of("cdn.example.net"));
    URI current = URI.create("https://repo.example.com/maven2/com/example/app.jar");
    URI cdn = URI.create("https://cdn.example.net/app.jar");

    assertEquals("repo.example.com", request.trustedHost());
    assertNull(request.authorizationHeader());
    assertNull(request.authorizationHeaderForRedirect(current, cdn));
    assertEquals("cdn.example.net", request.trustedHostForRedirect(current, cdn));
  }

  @Test
  void integrityPinnedRepositoryDownloadsCanFollowAnyPolicyApprovedUnsignedOrigin() {
    RepositoryRuntime runtime = runtime("robot", "secret", null);
    HttpRemoteFetcher.Request request = HttpRemoteFetcher.Request
        .get("https://repo.example.com/artifacts/app.tar.gz")
        .withRepositoryAllowingUnsignedRedirects(runtime, true, Set.of("*"));
    URI current = URI.create("https://repo.example.com/artifacts/app.tar.gz");
    URI signedObject = URI.create("https://objects.example.net/signed/app.tar.gz?signature=redacted");

    assertNotNull(request.authorizationHeader());
    assertNull(request.authorizationHeaderForRedirect(current, signedObject));
    assertEquals(
        "objects.example.net",
        request.trustedHostForRedirect(current, signedObject),
        "cross-origin redirect remains DNS pinned but carries no repository credential");
  }

  @Test
  void repositoryRequestsRejectUnsignedCrossOriginRedirectsOutsideAllowlist() {
    RepositoryRuntime runtime = runtime("robot", "secret", null);
    HttpRemoteFetcher.Request request = HttpRemoteFetcher.Request
        .get("https://repo.example.com/maven2/com/example/app.jar")
        .withRepositoryAllowingUnsignedRedirects(runtime, true, Set.of("storage.example.net"));
    URI current = URI.create("https://repo.example.com/maven2/com/example/app.jar");

    SecurityValidationException error = assertThrows(
        SecurityValidationException.class,
        () -> request.authorizationHeaderForRedirect(current, URI.create("https://evil.example.net/app.jar")));
    assertEquals("remote redirect URL host is not allowed: evil.example.net", error.getMessage());
  }

  @Test
  void repositoryRequestsRejectUnsignedCrossOriginRedirectsWithoutAllowlist() {
    RepositoryRuntime runtime = runtime(null, null, null);
    HttpRemoteFetcher.Request request = HttpRemoteFetcher.Request
        .get("https://repo.example.com/maven2/com/example/app.jar")
        .withRepository(runtime);
    URI current = URI.create("https://repo.example.com/maven2/com/example/app.jar");
    URI cdn = URI.create("https://cdn.example.net/app.jar");

    assertNull(request.authorizationHeader());
    SecurityValidationException error = assertThrows(
        SecurityValidationException.class,
        () -> request.trustedHostForRedirect(current, cdn));
    assertEquals("remote redirect URL host is not allowed: cdn.example.net", error.getMessage());
  }

  @Test
  void bodyReadFailureRetriesFreshGet() throws Exception {
    SequencedFetcher fetcher = new SequencedFetcher(
        result("first"),
        result("second"));

    String body = fetcher.fetchWithBodyRetry(
        HttpRemoteFetcher.Request.get("https://repo.example/artifact.jar"),
        "artifact.jar",
        result -> {
          if (fetcher.calls == 1) {
            throw new UpstreamBodyReadException(new EOFException("early EOF"));
          }
          return new String(result.body().readAllBytes(), StandardCharsets.UTF_8);
        });

    assertEquals("second", body);
    assertEquals(2, fetcher.calls);
  }

  @Test
  void handlerIoFailureIsNotBodyRetried() {
    SequencedFetcher fetcher = new SequencedFetcher(result("{bad-json"), result("{}"));
    IOException failure = new IOException("bad JSON");

    IOException thrown = assertThrows(IOException.class, () -> fetcher.fetchWithBodyRetry(
        HttpRemoteFetcher.Request.get("https://repo.example/-/v1/search"),
        "-/v1/search",
        result -> {
          throw failure;
        }));

    assertSame(failure, thrown);
    assertEquals(1, fetcher.calls);
  }

  @Test
  void uncheckedStorageFailureIsNotBodyRetried() {
    SequencedFetcher fetcher = new SequencedFetcher(result("artifact"), result("retry"));
    UncheckedIOException failure = new UncheckedIOException("Failed to upload file to S3", new IOException("s3"));

    UncheckedIOException thrown = assertThrows(UncheckedIOException.class, () -> fetcher.fetchWithBodyRetry(
        HttpRemoteFetcher.Request.get("https://repo.example/artifact.jar"),
        "artifact.jar",
        result -> {
          throw failure;
        }));

    assertSame(failure, thrown);
    assertEquals(1, fetcher.calls);
  }

  private static HttpRemoteFetcher.Result result(String body) {
    return new HttpRemoteFetcher.Result(
        200,
        Map.of(),
        new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8)));
  }

  private static ProxiedHttpClientFactory.ProxiedResponse response(
      int status, Map<String, String> headers, String body) throws IOException {
    ProxiedHttpClientFactory.ProxiedResponse response =
        mock(ProxiedHttpClientFactory.ProxiedResponse.class);
    when(response.status()).thenReturn(status);
    when(response.headers()).thenReturn(headers);
    when(response.header(anyString())).thenAnswer(invocation -> {
      String name = invocation.getArgument(0);
      return headers.entrySet().stream()
          .filter(entry -> entry.getKey().equalsIgnoreCase(name))
          .map(Map.Entry::getValue)
          .findFirst()
          .orElse(null);
    });
    when(response.body()).thenAnswer(ignored ->
        new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8)));
    return response;
  }

  private static RepositoryRuntime runtime(String username, String password, String bearerToken) {
    return runtime("https://repo.example.com/maven2", username, password, bearerToken);
  }

  private static RepositoryRuntime runtime(
      String remoteUrl, String username, String password, String bearerToken) {
    return runtime(remoteUrl, username, password, bearerToken, Set.of());
  }

  private static RepositoryRuntime runtime(
      String remoteUrl,
      String username,
      String password,
      String bearerToken,
      Set<String> allowedRedirectHosts) {
    return new RepositoryRuntime(
        1,
        "maven-proxy",
        RepositoryFormat.MAVEN2,
        RepositoryType.PROXY,
        "maven2-proxy",
        true,
        1L,
        null,
        "RELEASE",
        "STRICT",
        true,
        remoteUrl,
        1440,
        1440,
        null,
        username,
        password,
        bearerToken,
        null,
        null,
        null,
        null,
        null,
        List.of(),
        null,
        null,
        allowedRedirectHosts);
  }

  private static class SequencedFetcher extends HttpRemoteFetcher {
    private final Queue<HttpRemoteFetcher.Result> results = new ArrayDeque<>();
    private int calls;

    SequencedFetcher(HttpRemoteFetcher.Result... results) {
      super(null);
      for (HttpRemoteFetcher.Result result : results) {
        this.results.add(result);
      }
    }

    @Override
    public HttpRemoteFetcher.Result fetch(HttpRemoteFetcher.Request req) {
      calls++;
      return results.isEmpty()
          ? new HttpRemoteFetcher.Result(500, Map.of(), InputStream.nullInputStream())
          : results.remove();
    }
  }

  @Test
  void restPostCarriesOnlyTheExpectedContractAndNeverFollowsRedirects() throws Exception {
    var transport = mock(ProxiedHttpClientFactory.class);
    var target = HttpRemoteFetcher.Request.get("http://localhost/manifestSearch")
        .withRepository(runtime("http://localhost", null, null, null))
        .withBody("application/json", "{}".getBytes(StandardCharsets.UTF_8));
    var fetcher = new HttpRemoteFetcher(OutboundRequestPolicy.allowPrivateForTests(), null, transport,
        "HTTP_1_1", 30, 60, 300, 3, 1);
    var redirect = response(307, Map.of("Location", "/moved"), "");
    var requests = new ArrayList<Map<String, String>>();
    when(transport.execute(anyString(), nullable(OutboundProxyConfig.class), eq("POST"),
        any(OutboundRequestPolicy.ResolvedHttpTarget.class), anyMap(), any(byte[].class), anyLong()))
        .thenAnswer(call -> {
          requests.add(call.getArgument(4));
          return redirect;
        });
    assertThrows(IOException.class, () -> fetcher.fetchRest(target, "invalid", null));
    for (String invalid : List.of("", "bad\nheader", "x".repeat(4097))) {
      assertThrows(IOException.class, () -> fetcher.fetchRest(target, "1.10.0", invalid));
    }
    assertThrows(IOException.class, () -> fetcher.fetchRest(target, "1.10.0", "opaque+/=="));
    assertEquals(1, requests.size());
    assertEquals("1.10.0", requests.getFirst().get("Version"));
    assertEquals("opaque+/==", requests.getFirst().get("ContinuationToken"));
    verify(redirect, atLeastOnce()).close();
  }

  @Test
  void restManifestGetHasVersionWithoutSendingAPageToken() throws Exception {
    var transport = mock(ProxiedHttpClientFactory.class);
    var page = response(200, Map.of(), "manifest");
    var sent = new ArrayList<Map<String, String>>();
    when(transport.execute(nullable(String.class), nullable(OutboundProxyConfig.class), eq("GET"),
        any(OutboundRequestPolicy.ResolvedHttpTarget.class), anyMap(), nullable(byte[].class), anyLong()))
        .thenAnswer(call -> {
          sent.add(call.getArgument(4));
          return page;
        });
    var fetcher = new HttpRemoteFetcher(OutboundRequestPolicy.allowPrivateForTests(), null, transport,
        "HTTP_1_1", 30, 60, 300, 0, 0);
    var request = HttpRemoteFetcher.Request.get("https://127.0.0.1/packageManifests/Vendor.App");
    try (var result = fetcher.fetchRest(request, "1.10.0", null)) {
      assertEquals("manifest", new String(result.body().readAllBytes(), StandardCharsets.UTF_8));
      assertEquals("1.10.0", sent.getFirst().get("Version"));
      assertNull(sent.getFirst().get("ContinuationToken"));
    }
  }
}
