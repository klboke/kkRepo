package com.github.klboke.kkrepo.server.docker;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.persistence.jdbc.api.RepositoryDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.RepositoryRecord;
import com.github.klboke.kkrepo.server.runtime.metrics.KkRepoMetrics;
import com.github.klboke.kkrepo.server.runtime.proxy.HttpRemoteFetcher;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import com.github.klboke.kkrepo.server.runtime.proxy.OutboundProxyConfig;
import com.github.klboke.kkrepo.server.runtime.proxy.ProxiedHttpClientFactory;
import com.github.klboke.kkrepo.server.runtime.proxy.RepositoryOutboundBlock;
import com.github.klboke.kkrepo.server.runtime.security.OutboundRequestPolicy;
import com.github.klboke.kkrepo.server.runtime.security.SecurityValidationException;
import com.github.klboke.kkrepo.server.support.FakeHttpProxyServer;
import com.github.klboke.kkrepo.server.support.InMemorySharedCache;
import com.sun.net.httpserver.HttpServer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class DockerRemoteRegistryClientTest {
  @Test
  void manualBlockPreventsRegistryAndTokenRequestsUsingTheSameRuntime() throws Exception {
    try (TestRegistry registry = TestRegistry.start()) {
      var runtime = runtime(registry.baseUrl, null, null);
      var repositories = mock(RepositoryDao.class);
      var record = mock(RepositoryRecord.class);
      when(repositories.findByName(runtime.name())).thenReturn(Optional.of(record));
      when(record.type()).thenReturn(RepositoryType.PROXY);
      var blocked = new java.util.concurrent.atomic.AtomicBoolean(true);
      when(record.attributes()).thenAnswer(ignored ->
          Map.of("proxy", Map.of("blockOutboundConnections", blocked.get())));
      var client = new DockerRemoteRegistryClient(new RepositoryOutboundBlock(repositories),
          OutboundRequestPolicy.allowPrivateForTests(), null, false, 0, null, directFactory);
      AtomicInteger registryRequests = new AtomicInteger();
      AtomicInteger tokenRequests = new AtomicInteger();
      registry.server.createContext("/v2/", exchange -> {
        registryRequests.incrementAndGet();
        blocked.set(true); // Save the switch between the registry challenge and token request.
        try (exchange) {
          exchange.getResponseHeaders().set("WWW-Authenticate",
              "Bearer realm=\"" + registry.baseUrl + "/token\",service=\"fixture\"");
          exchange.sendResponseHeaders(401, -1);
        }
      });
      registry.server.createContext("/token", exchange -> {
        tokenRequests.incrementAndGet();
        try (exchange) {
          exchange.sendResponseHeaders(500, -1);
        }
      });

      assertThrows(RepositoryOutboundBlock.Blocked.class,
          () -> client.get(runtime, "library/test/manifests/latest", "application/json"));
      assertEquals(0, registryRequests.get());

      blocked.set(false);
      assertThrows(RepositoryOutboundBlock.Blocked.class,
          () -> client.get(runtime, "library/test/manifests/latest", "application/json"));
      assertEquals(1, registryRequests.get());
      assertEquals(0, tokenRequests.get());
    }
  }

  @Test
  void rangeAndIfRangeSurviveRegistryRedirectAndBearerAuthentication() throws Exception {
    try (TestRegistry registry = TestRegistry.start()) {
      List<String> ranges = new ArrayList<>();
      List<String> validators = new ArrayList<>();
      registry.server.createContext("/v2/library/test/blobs/sha256:abc", exchange -> {
        ranges.add(exchange.getRequestHeaders().getFirst("Range"));
        validators.add(exchange.getRequestHeaders().getFirst("If-Range"));
        exchange.getResponseHeaders().set("Location", registry.baseUrl + "/layer");
        exchange.sendResponseHeaders(307, -1);
        exchange.close();
      });
      registry.server.createContext("/layer", exchange -> {
        ranges.add(exchange.getRequestHeaders().getFirst("Range"));
        validators.add(exchange.getRequestHeaders().getFirst("If-Range"));
        if (!"Bearer scoped-token".equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
          exchange.getResponseHeaders().set("WWW-Authenticate", "Bearer realm=\"" + registry.baseUrl
              + "/token\",service=\"registry\",scope=\"repository:library/test:pull\"");
          exchange.sendResponseHeaders(401, -1);
        } else {
          exchange.getResponseHeaders().set("Content-Range", "bytes 2-4/5");
          exchange.sendResponseHeaders(206, 3);
          exchange.getResponseBody().write("yer".getBytes(StandardCharsets.UTF_8));
        }
        exchange.close();
      });
      registry.server.createContext("/token", exchange -> {
        byte[] token = "{\"token\":\"scoped-token\",\"expires_in\":300}".getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(200, token.length);
        exchange.getResponseBody().write(token);
        exchange.close();
      });
      try (var result = client().get(runtime(registry.baseUrl, "robot", "secret"),
          "library/test/blobs/sha256:abc", null, "application/octet-stream",
          new HttpRemoteFetcher.ByteRange("bytes=2-", "\"layer-v1\""))) {
        assertEquals(206, result.status());
        assertEquals("bytes 2-4/5", result.header("Content-Range"));
        assertEquals("yer", new String(result.body().readAllBytes(), StandardCharsets.UTF_8));
      }
      assertEquals(List.of("bytes=2-", "bytes=2-", "bytes=2-"), ranges);
      assertEquals(List.of("\"layer-v1\"", "\"layer-v1\"", "\"layer-v1\""), validators);
    }
  }

  @Test
  void publicHttpsRedirectStreamsUnlistedCdnWithoutRegistryCredentials() throws Exception {
    var policy = mock(OutboundRequestPolicy.class);
    when(policy.resolvePublicHttpsTarget(anyString(), anyString())).thenAnswer(invocation -> {
      var target = mock(OutboundRequestPolicy.ResolvedHttpTarget.class);
      when(target.uri()).thenReturn(URI.create(invocation.getArgument(0, String.class)));
      return target;
    });
    var transport = mock(ProxiedHttpClientFactory.class);
    var redirect = mock(ProxiedHttpClientFactory.ProxiedResponse.class);
    when(redirect.status()).thenReturn(307);
    when(redirect.header("Location")).thenReturn("https://changing.example.org/blob");
    var blob = mock(ProxiedHttpClientFactory.ProxiedResponse.class);
    when(blob.status()).thenReturn(200);
    when(blob.headers()).thenReturn(Map.of());
    when(blob.body()).thenReturn(new ByteArrayInputStream("layer".getBytes(StandardCharsets.UTF_8)));
    var headers = org.mockito.ArgumentCaptor.forClass(Map.class);
    when(transport.executeRepositoryRead(anyString(), nullable(OutboundProxyConfig.class), eq("GET"),
        any(OutboundRequestPolicy.ResolvedHttpTarget.class), headers.capture(), anyLong()))
        .thenReturn(redirect, blob);
    var runtime = mock(RepositoryRuntime.class);
    when(runtime.name()).thenReturn("docker-proxy");
    when(runtime.proxyRemoteUrl()).thenReturn("https://registry.example.org");
    when(runtime.proxyRemoteUsername()).thenReturn("robot");
    when(runtime.proxyRemotePassword()).thenReturn("secret");
    when(runtime.contentRedirectPolicy()).thenReturn(
        com.github.klboke.kkrepo.server.runtime.security.ProxyRedirectPolicy.PUBLIC_HTTPS);
    var client = new DockerRemoteRegistryClient(null, policy, null, true, 300, null, transport);
    try (var result = client.get(runtime, "library/test/blobs/sha256:abc", "application/octet-stream")) {
      assertEquals(200, result.status());
      assertEquals("layer", new String(result.body().readAllBytes(), StandardCharsets.UTF_8));
    }
    assertEquals(basic("robot", "secret"), headers.getAllValues().get(0).get("Authorization"));
    assertNull(headers.getAllValues().get(1).get("Authorization"));
    org.mockito.Mockito.verify(policy).resolvePublicHttpsTarget("https://changing.example.org/blob", "docker remote fetch");
  }

  @Test
  void publicHttpsDockerRedirectRejectsHttpEvenWhenAllowlisted() throws Exception {
    var policy = mock(OutboundRequestPolicy.class);
    when(policy.resolvePublicHttpsTarget(anyString(), anyString())).thenAnswer(invocation -> {
      var target = mock(OutboundRequestPolicy.ResolvedHttpTarget.class);
      when(target.uri()).thenReturn(URI.create(invocation.getArgument(0, String.class)));
      return target;
    });
    var transport = mock(ProxiedHttpClientFactory.class);
    var redirect = mock(ProxiedHttpClientFactory.ProxiedResponse.class);
    when(redirect.status()).thenReturn(302);
    when(redirect.header("Location")).thenReturn("http://changing.example.org/blob");
    when(transport.executeRepositoryRead(anyString(), nullable(OutboundProxyConfig.class), eq("GET"),
        any(OutboundRequestPolicy.ResolvedHttpTarget.class), anyMap(), anyLong())).thenReturn(redirect);
    var runtime = mock(RepositoryRuntime.class);
    when(runtime.name()).thenReturn("docker-proxy");
    when(runtime.proxyRemoteUrl()).thenReturn("https://registry.example.org");
    when(runtime.allowedRedirectHosts()).thenReturn(Set.of("changing.example.org"));
    when(runtime.contentRedirectPolicy()).thenReturn(
        com.github.klboke.kkrepo.server.runtime.security.ProxyRedirectPolicy.PUBLIC_HTTPS);
    var client = new DockerRemoteRegistryClient(null, policy, null, true, 300, null, transport);
    assertThrows(SecurityValidationException.class,
        () -> client.get(runtime, "library/test/blobs/sha256:abc", "application/octet-stream"));
    org.mockito.Mockito.verify(transport).executeRepositoryRead(anyString(), nullable(OutboundProxyConfig.class), eq("GET"),
        any(OutboundRequestPolicy.ResolvedHttpTarget.class), anyMap(), anyLong());
  }

  @Test
  void publicHttpsRedirectCyclesAreBoundedWithoutLeakingSignedUrls() throws Exception {
    var policy = mock(OutboundRequestPolicy.class);
    when(policy.resolvePublicHttpsTarget(anyString(), anyString())).thenAnswer(invocation -> {
      var target = mock(OutboundRequestPolicy.ResolvedHttpTarget.class);
      when(target.uri()).thenReturn(URI.create(invocation.getArgument(0, String.class)));
      return target;
    });
    var transport = mock(ProxiedHttpClientFactory.class);
    var redirect = mock(ProxiedHttpClientFactory.ProxiedResponse.class);
    when(redirect.status()).thenReturn(307);
    when(redirect.header("Location")).thenReturn("https://cdn.example/blob?signature=secret");
    when(transport.executeRepositoryRead(anyString(), nullable(OutboundProxyConfig.class), eq("GET"),
        any(OutboundRequestPolicy.ResolvedHttpTarget.class), anyMap(), anyLong())).thenReturn(redirect);
    var runtime = mock(RepositoryRuntime.class);
    when(runtime.name()).thenReturn("docker-proxy");
    when(runtime.proxyRemoteUrl()).thenReturn("https://registry.example");
    when(runtime.contentRedirectPolicy()).thenReturn(
        com.github.klboke.kkrepo.server.runtime.security.ProxyRedirectPolicy.PUBLIC_HTTPS);
    var client = new DockerRemoteRegistryClient(null, policy, null, true, 300, null, transport);
    var error = assertThrows(IOException.class,
        () -> client.get(runtime, "library/test/blobs/sha256:abc", "application/octet-stream"));
    assertEquals("Too many redirects fetching Docker remote from cdn.example", error.getMessage());
    org.mockito.Mockito.verify(transport, org.mockito.Mockito.times(6)).executeRepositoryRead(
        anyString(), nullable(OutboundProxyConfig.class), eq("GET"),
        any(OutboundRequestPolicy.ResolvedHttpTarget.class), anyMap(), anyLong());
    org.mockito.Mockito.verify(redirect, org.mockito.Mockito.times(6)).close();
  }

  private final ProxiedHttpClientFactory directFactory =
      new ProxiedHttpClientFactory(60000, 10000);

  @AfterEach
  void closeDirectFactory() {
    directFactory.close();
  }

  @Test
  void remoteFetchUsesConfiguredBasicCredentials() throws Exception {
    try (TestRegistry registry = TestRegistry.start()) {
      List<String> authorizations = new ArrayList<>();
      registry.server.createContext("/v2/library/alpine/manifests/latest", exchange -> {
        authorizations.add(exchange.getRequestHeaders().getFirst("Authorization"));
        byte[] body = "{}".getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(200, body.length);
        exchange.getResponseBody().write(body);
        exchange.close();
      });
      DockerRemoteRegistryClient client = client();

      try (HttpRemoteFetcher.Result result = client.get(
          runtime(registry.baseUrl, "robot", "secret"),
          "library/alpine/manifests/latest",
          "application/json")) {
        assertEquals(200, result.status());
      }

      assertEquals(List.of(basic("robot", "secret")), authorizations);
    }
  }

  @Test
  void bearerTokenRequestUsesBasicCredentialsThenRetriesWithBearerToken() throws Exception {
    try (TestRegistry registry = TestRegistry.start()) {
      List<String> tokenAuthorizations = new ArrayList<>();
      List<String> manifestAuthorizations = new ArrayList<>();
      AtomicInteger manifestCalls = new AtomicInteger();
      registry.server.createContext("/token", exchange -> {
        tokenAuthorizations.add(exchange.getRequestHeaders().getFirst("Authorization"));
        byte[] body = "{\"token\":\"remote-token\"}".getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(200, body.length);
        exchange.getResponseBody().write(body);
        exchange.close();
      });
      registry.server.createContext("/v2/library/alpine/manifests/latest", exchange -> {
        manifestAuthorizations.add(exchange.getRequestHeaders().getFirst("Authorization"));
        int call = manifestCalls.incrementAndGet();
        if (call == 1) {
          exchange.getResponseHeaders().add(
              "WWW-Authenticate",
              "Bearer realm=\"" + registry.baseUrl + "/token\",service=\"registry.local\",scope=\"repository:library/alpine:pull\"");
          exchange.sendResponseHeaders(401, -1);
        } else {
          byte[] body = "{}".getBytes(StandardCharsets.UTF_8);
          exchange.getResponseHeaders().add("Content-Type", "application/json");
          exchange.sendResponseHeaders(200, body.length);
          exchange.getResponseBody().write(body);
        }
        exchange.close();
      });
      DockerRemoteRegistryClient client = client();

      try (HttpRemoteFetcher.Result result = client.get(
          runtime(registry.baseUrl, "robot", "secret"),
          "library/alpine/manifests/latest",
          "application/json")) {
        assertEquals(200, result.status());
      }

      assertEquals(List.of(basic("robot", "secret")), tokenAuthorizations);
      assertEquals(List.of(basic("robot", "secret"), "Bearer remote-token"), manifestAuthorizations);
    }
  }

  @Test
  void bearerTokenRequestWorksWithoutConfiguredBasicCredentials() throws Exception {
    try (TestRegistry registry = TestRegistry.start()) {
      List<String> tokenAuthorizations = new ArrayList<>();
      List<String> manifestAuthorizations = new ArrayList<>();
      AtomicInteger manifestCalls = new AtomicInteger();
      registry.server.createContext("/token", exchange -> {
        tokenAuthorizations.add(exchange.getRequestHeaders().getFirst("Authorization"));
        byte[] body = "{\"token\":\"anonymous-token\"}".getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(200, body.length);
        exchange.getResponseBody().write(body);
        exchange.close();
      });
      registry.server.createContext("/v2/library/alpine/manifests/latest", exchange -> {
        manifestAuthorizations.add(exchange.getRequestHeaders().getFirst("Authorization"));
        int call = manifestCalls.incrementAndGet();
        if (call == 1) {
          exchange.getResponseHeaders().add(
              "WWW-Authenticate",
              "Bearer realm=\"" + registry.baseUrl + "/token\",service=\"registry.local\",scope=\"repository:library/alpine:pull\"");
          exchange.sendResponseHeaders(401, -1);
        } else {
          byte[] body = "{}".getBytes(StandardCharsets.UTF_8);
          exchange.getResponseHeaders().add("Content-Type", "application/json");
          exchange.sendResponseHeaders(200, body.length);
          exchange.getResponseBody().write(body);
        }
        exchange.close();
      });
      DockerRemoteRegistryClient client = client();

      try (HttpRemoteFetcher.Result result = client.get(
          runtime(registry.baseUrl, null, null),
          "library/alpine/manifests/latest",
          "application/json")) {
        assertEquals(200, result.status());
      }

      assertEquals(Collections.singletonList(null), tokenAuthorizations);
      assertEquals(java.util.Arrays.asList(null, "Bearer anonymous-token"), manifestAuthorizations);
    }
  }

  @Test
  void bearerChallengeParserKeepsCommaSeparatedScopeActionsInsideQuotes() throws Exception {
    try (TestRegistry registry = TestRegistry.start()) {
      List<String> tokenQueries = new ArrayList<>();
      AtomicInteger manifestCalls = new AtomicInteger();
      registry.server.createContext("/token", exchange -> {
        tokenQueries.add(exchange.getRequestURI().getRawQuery());
        byte[] body = "{\"token\":\"push-scope-token\"}".getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(200, body.length);
        exchange.getResponseBody().write(body);
        exchange.close();
      });
      registry.server.createContext("/v2/team/app/manifests/latest", exchange -> {
        int call = manifestCalls.incrementAndGet();
        if (call == 1) {
          exchange.getResponseHeaders().add(
              "WWW-Authenticate",
              "Bearer realm=\"" + registry.baseUrl + "/token\",service=\"registry.local\",scope=\"repository:team/app:pull,push\"");
          exchange.sendResponseHeaders(401, -1);
        } else {
          byte[] body = "{}".getBytes(StandardCharsets.UTF_8);
          exchange.getResponseHeaders().add("Content-Type", "application/json");
          exchange.sendResponseHeaders(200, body.length);
          exchange.getResponseBody().write(body);
        }
        exchange.close();
      });
      DockerRemoteRegistryClient client = client();

      try (HttpRemoteFetcher.Result result = client.get(
          runtime(registry.baseUrl, null, null),
          "team/app/manifests/latest",
          "application/json")) {
        assertEquals(200, result.status());
      }

      assertEquals(1, tokenQueries.size());
      assertEquals(
          "service=registry.local&scope=repository:team/app:pull,push",
          URLDecoder.decode(tokenQueries.get(0), StandardCharsets.UTF_8));
    }
  }

  @Test
  void fullRemoteRepositoryUrlWithV2PrefixIsUsedAsProxyBase() throws Exception {
    try (TestRegistry registry = TestRegistry.start()) {
      List<String> requestPaths = new ArrayList<>();
      registry.server.createContext("/v2/docker-hosted/library/alpine/manifests/latest", exchange -> {
        requestPaths.add(exchange.getRequestURI().getPath());
        byte[] body = "{}".getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(200, body.length);
        exchange.getResponseBody().write(body);
        exchange.close();
      });
      DockerRemoteRegistryClient client = client();

      try (HttpRemoteFetcher.Result result = client.get(
          runtime(registry.baseUrl + "/v2/docker-hosted", null, null),
          "library/alpine/manifests/latest",
          "application/json")) {
        assertEquals(200, result.status());
      }

      assertEquals(List.of("/v2/docker-hosted/library/alpine/manifests/latest"), requestPaths);
    }
  }

  @Test
  void remoteBlobFetchFollowsRegistryRedirects() throws Exception {
    try (TestRegistry registry = TestRegistry.start()) {
      List<String> requestPaths = new ArrayList<>();
      registry.server.createContext("/v2/library/nginx/blobs/sha256:abc", exchange -> {
        requestPaths.add(exchange.getRequestURI().getPath());
        exchange.getResponseHeaders().add("Location", registry.baseUrl + "/cdn/layers/abc");
        exchange.sendResponseHeaders(307, -1);
        exchange.close();
      });
      registry.server.createContext("/cdn/layers/abc", exchange -> {
        requestPaths.add(exchange.getRequestURI().getPath());
        byte[] body = "layer".getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/octet-stream");
        exchange.sendResponseHeaders(200, body.length);
        exchange.getResponseBody().write(body);
        exchange.close();
      });
      DockerRemoteRegistryClient client = client();

      try (HttpRemoteFetcher.Result result = client.get(
          runtime(registry.baseUrl, null, null),
          "library/nginx/blobs/sha256:abc",
          "application/octet-stream")) {
        assertEquals(200, result.status());
      }

      assertEquals(List.of("/v2/library/nginx/blobs/sha256:abc", "/cdn/layers/abc"), requestPaths);
    }
  }

  @Test
  void sameOriginTreatsSameHostHttpToHttpsUpgradeAsOriginPreserving() {
    assertTrue(DockerRemoteRegistryClient.sameOrigin(
        java.net.URI.create("http://registry.example.com/v2/a/b"),
        java.net.URI.create("https://registry.example.com/v2/a/b")));
    assertTrue(DockerRemoteRegistryClient.sameOrigin(
        java.net.URI.create("http://registry.example.com:8080/v2/a/b"),
        java.net.URI.create("https://registry.example.com:8080/v2/a/b")));
    assertTrue(DockerRemoteRegistryClient.sameOrigin(
        java.net.URI.create("http://registry.example.com:80/v2/a/b"),
        java.net.URI.create("https://registry.example.com:443/v2/a/b")));
    assertFalse(DockerRemoteRegistryClient.sameOrigin(
        java.net.URI.create("https://registry.example.com/v2/a/b"),
        java.net.URI.create("http://registry.example.com/v2/a/b")));
    assertFalse(DockerRemoteRegistryClient.sameOrigin(
        java.net.URI.create("http://registry.example.com/v2/a/b"),
        java.net.URI.create("https://other.example.com/v2/a/b")));
    assertFalse(DockerRemoteRegistryClient.sameOrigin(
        java.net.URI.create("http://registry.example.com:8080/v2/a/b"),
        java.net.URI.create("https://registry.example.com/v2/a/b")));
    assertTrue(DockerRemoteRegistryClient.sameOrigin(
        java.net.URI.create("https://registry.example.com/v2/a/b"),
        java.net.URI.create("https://registry.example.com:443/v2/a/b")));
  }

  @Test
  void directHttpToHttpsUpgradeUsesPinnedTransportAndPreservesCredentials() throws Exception {
    ProxiedHttpClientFactory transport = mock(ProxiedHttpClientFactory.class);
    List<TransportCall> calls = new ArrayList<>();
    when(transport.executeRepositoryRead(
        anyString(),
        nullable(OutboundProxyConfig.class),
        eq("GET"),
        any(OutboundRequestPolicy.ResolvedHttpTarget.class),
        anyMap(),
        anyLong())).thenAnswer(invocation -> {
          OutboundProxyConfig proxy = invocation.getArgument(1);
          OutboundRequestPolicy.ResolvedHttpTarget target = invocation.getArgument(3);
          Map<String, String> headers = Map.copyOf(invocation.getArgument(4));
          URI uri = target.uri();
          calls.add(new TransportCall(uri, proxy, headers));
          if ("http".equals(uri.getScheme())) {
            return response(307, Map.of(
                "Location", "https://localhost" + uri.getRawPath()), "");
          }
          if ("/token".equals(uri.getPath())) {
            return response(200, Map.of(), "{\"token\":\"tls-token\"}");
          }
          if ("Bearer tls-token".equals(headers.get("Authorization"))) {
            return response(200, Map.of("Content-Type", "application/json"), "{}");
          }
          return response(401, Map.of(
              "WWW-Authenticate",
              "Bearer realm=\"https://localhost/token\",service=\"registry.local\","
                  + "scope=\"repository:library/alpine:pull\""), "");
        });
    DockerRemoteRegistryClient client = new DockerRemoteRegistryClient(
        null,
        OutboundRequestPolicy.allowPrivateForTests(),
        null,
        true,
        300,
        null,
        transport);

    try (HttpRemoteFetcher.Result result = client.get(
        runtime("http://localhost", "robot", "secret"),
        "library/alpine/manifests/latest",
        "application/json")) {
      assertEquals(200, result.status());
    }

    assertEquals(List.of("http", "https", "https", "https"),
        calls.stream().map(call -> call.uri().getScheme()).toList());
    assertEquals(List.of(
            basic("robot", "secret"),
            basic("robot", "secret"),
            basic("robot", "secret"),
            "Bearer tls-token"),
        calls.stream().map(call -> call.headers().get("Authorization")).toList());
    assertTrue(calls.stream().allMatch(call -> call.proxy() == null),
        "a repository without an outbound proxy must still use the DNS-pinned transport");
  }

  @Test
  void sameOriginRedirectPreservesRegistryCredentials() throws Exception {
    try (TestRegistry registry = TestRegistry.start()) {
      List<String> authorizations = new ArrayList<>();
      registry.server.createContext("/v2/library/nginx/blobs/sha256:abc", exchange -> {
        authorizations.add(exchange.getRequestHeaders().getFirst("Authorization"));
        exchange.getResponseHeaders().add("Location", registry.baseUrl + "/cdn/layers/abc");
        exchange.sendResponseHeaders(307, -1);
        exchange.close();
      });
      registry.server.createContext("/cdn/layers/abc", exchange -> {
        authorizations.add(exchange.getRequestHeaders().getFirst("Authorization"));
        byte[] body = "layer".getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/octet-stream");
        exchange.sendResponseHeaders(200, body.length);
        exchange.getResponseBody().write(body);
        exchange.close();
      });
      DockerRemoteRegistryClient client = client();

      try (HttpRemoteFetcher.Result result = client.get(
          runtime(registry.baseUrl, "robot", "secret"),
          "library/nginx/blobs/sha256:abc",
          "application/octet-stream")) {
        assertEquals(200, result.status());
      }

      assertEquals(List.of(basic("robot", "secret"), basic("robot", "secret")), authorizations);
    }
  }

  @Test
  void crossOriginRedirectIsDeniedUnlessItsHostIsConfigured() throws Exception {
    try (TestRegistry registry = TestRegistry.start(); TestRegistry storage = TestRegistry.start()) {
      AtomicInteger storageCalls = new AtomicInteger();
      registry.server.createContext("/v2/library/nginx/blobs/sha256:abc", exchange -> {
        exchange.getResponseHeaders().add("Location", storage.baseUrl + "/layers/abc");
        exchange.sendResponseHeaders(307, -1);
        exchange.close();
      });
      storage.server.createContext("/layers/abc", exchange -> {
        storageCalls.incrementAndGet();
        exchange.sendResponseHeaders(200, -1);
        exchange.close();
      });

      SecurityValidationException error = assertThrows(
          SecurityValidationException.class,
          () -> client().get(
              runtime(registry.baseUrl, "robot", "secret"),
              "library/nginx/blobs/sha256:abc",
              "application/octet-stream"));

      assertEquals("remote redirect URL host is not allowed: 127.0.0.1", error.getMessage());
      assertEquals(0, storageCalls.get());
    }
  }

  @Test
  void redirectWithoutAHostIsDenied() throws Exception {
    try (TestRegistry registry = TestRegistry.start()) {
      registry.server.createContext("/v2/library/nginx/blobs/sha256:abc", exchange -> {
        exchange.getResponseHeaders().add("Location", "mailto:artifact");
        exchange.sendResponseHeaders(307, -1);
        exchange.close();
      });

      SecurityValidationException error = assertThrows(
          SecurityValidationException.class,
          () -> client().get(
              runtime(registry.baseUrl, "robot", "secret"),
              "library/nginx/blobs/sha256:abc",
              "application/octet-stream"));

      assertEquals("remote redirect URL host is not allowed: ", error.getMessage());
    }
  }

  @Test
  void allowlistedRedirectHostWithTrailingDotIsNormalized() throws Exception {
    try (TestRegistry registry = TestRegistry.start(); TestRegistry storage = TestRegistry.start()) {
      String storageUrl = storage.baseUrl.replace("127.0.0.1", "localhost.");
      registry.server.createContext("/v2/library/nginx/blobs/sha256:abc", exchange -> {
        exchange.getResponseHeaders().add("Location", storageUrl + "/layers/abc");
        exchange.sendResponseHeaders(307, -1);
        exchange.close();
      });
      storage.server.createContext("/layers/abc", exchange -> {
        byte[] body = "layer".getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(200, body.length);
        exchange.getResponseBody().write(body);
        exchange.close();
      });

      try (HttpRemoteFetcher.Result result = client().get(
          runtimeAllowingRedirectHost(registry.baseUrl, "robot", "secret", "localhost"),
          "library/nginx/blobs/sha256:abc",
          "application/octet-stream")) {
        assertEquals(200, result.status());
        assertEquals("layer", new String(result.body().readAllBytes(), StandardCharsets.UTF_8));
      }
    }
  }

  @Test
  void crossOriginRedirectStripsRegistryCredentials() throws Exception {
    try (TestRegistry registry = TestRegistry.start(); TestRegistry storage = TestRegistry.start()) {
      List<String> registryAuthorizations = new ArrayList<>();
      List<String> storageAuthorizations = new ArrayList<>();
      registry.server.createContext("/v2/library/nginx/blobs/sha256:abc", exchange -> {
        registryAuthorizations.add(exchange.getRequestHeaders().getFirst("Authorization"));
        exchange.getResponseHeaders().add("Location", storage.baseUrl + "/layers/abc");
        exchange.sendResponseHeaders(307, -1);
        exchange.close();
      });
      storage.server.createContext("/layers/abc", exchange -> {
        storageAuthorizations.add(exchange.getRequestHeaders().getFirst("Authorization"));
        byte[] body = "layer".getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/octet-stream");
        exchange.sendResponseHeaders(200, body.length);
        exchange.getResponseBody().write(body);
        exchange.close();
      });
      DockerRemoteRegistryClient client = client();

      try (HttpRemoteFetcher.Result result = client.get(
          runtimeAllowingRedirectHost(registry.baseUrl, "robot", "secret", "127.0.0.1"),
          "library/nginx/blobs/sha256:abc",
          "application/octet-stream")) {
        assertEquals(200, result.status());
      }

      assertEquals(List.of(basic("robot", "secret")), registryAuthorizations);
      assertEquals(Collections.singletonList(null), storageAuthorizations);
    }
  }

  @Test
  void crossOriginRedirectDoesNotHonorStorageBearerChallenge() throws Exception {
    try (TestRegistry registry = TestRegistry.start(); TestRegistry storage = TestRegistry.start()) {
      List<String> storageAuthorizations = new ArrayList<>();
      AtomicInteger storageTokenCalls = new AtomicInteger();
      registry.server.createContext("/v2/library/nginx/blobs/sha256:abc", exchange -> {
        exchange.getResponseHeaders().add("Location", storage.baseUrl + "/layers/abc");
        exchange.sendResponseHeaders(307, -1);
        exchange.close();
      });
      storage.server.createContext("/layers/abc", exchange -> {
        storageAuthorizations.add(exchange.getRequestHeaders().getFirst("Authorization"));
        exchange.getResponseHeaders().add(
            "WWW-Authenticate",
            "Bearer realm=\"" + storage.baseUrl + "/token\",service=\"storage.local\"");
        exchange.sendResponseHeaders(401, -1);
        exchange.close();
      });
      storage.server.createContext("/token", exchange -> {
        storageTokenCalls.incrementAndGet();
        byte[] body = "{\"token\":\"storage-token\"}".getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(200, body.length);
        exchange.getResponseBody().write(body);
        exchange.close();
      });
      DockerRemoteRegistryClient client = client();

      try (HttpRemoteFetcher.Result result = client.get(
          runtimeAllowingRedirectHost(registry.baseUrl, "robot", "secret", "127.0.0.1"),
          "library/nginx/blobs/sha256:abc",
          "application/octet-stream")) {
        assertEquals(401, result.status());
      }

      assertEquals(Collections.singletonList(null), storageAuthorizations);
      assertEquals(0, storageTokenCalls.get(),
          "a cross-origin storage challenge must not trigger a Registry credential exchange");
    }
  }

  @Test
  void crossOriginRedirectStripsRegistryBearerToken() throws Exception {
    try (TestRegistry registry = TestRegistry.start(); TestRegistry storage = TestRegistry.start()) {
      List<String> storageAuthorizations = new ArrayList<>();
      AtomicInteger manifestCalls = new AtomicInteger();
      registry.server.createContext("/token", exchange -> {
        byte[] body = "{\"token\":\"remote-token\"}".getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(200, body.length);
        exchange.getResponseBody().write(body);
        exchange.close();
      });
      registry.server.createContext("/v2/library/nginx/blobs/sha256:abc", exchange -> {
        int call = manifestCalls.incrementAndGet();
        if (call == 1) {
          exchange.getResponseHeaders().add(
              "WWW-Authenticate",
              "Bearer realm=\"" + registry.baseUrl + "/token\",service=\"registry.local\",scope=\"repository:library/nginx:pull\"");
          exchange.sendResponseHeaders(401, -1);
        } else {
          exchange.getResponseHeaders().add("Location", storage.baseUrl + "/layers/abc");
          exchange.sendResponseHeaders(307, -1);
        }
        exchange.close();
      });
      storage.server.createContext("/layers/abc", exchange -> {
        storageAuthorizations.add(exchange.getRequestHeaders().getFirst("Authorization"));
        byte[] body = "layer".getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/octet-stream");
        exchange.sendResponseHeaders(200, body.length);
        exchange.getResponseBody().write(body);
        exchange.close();
      });
      DockerRemoteRegistryClient client = client();

      try (HttpRemoteFetcher.Result result = client.get(
          runtimeAllowingRedirectHost(registry.baseUrl, "robot", "secret", "127.0.0.1"),
          "library/nginx/blobs/sha256:abc",
          "application/octet-stream")) {
        assertEquals(200, result.status());
      }

      assertEquals(Collections.singletonList(null), storageAuthorizations);
    }
  }

  @Test
  void bearerTokenIsCachedAcrossRemoteChallenges() throws Exception {
    try (TestRegistry registry = TestRegistry.start()) {
      AtomicInteger tokenCalls = new AtomicInteger();
      List<String> manifestAuthorizations = new ArrayList<>();
      registry.server.createContext("/token", exchange -> {
        tokenCalls.incrementAndGet();
        byte[] body = "{\"token\":\"cached-remote-token\",\"expires_in\":3600}".getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(200, body.length);
        exchange.getResponseBody().write(body);
        exchange.close();
      });
      registry.server.createContext("/v2/library/alpine/manifests/latest", exchange -> {
        String authorization = exchange.getRequestHeaders().getFirst("Authorization");
        manifestAuthorizations.add(authorization);
        if (!"Bearer cached-remote-token".equals(authorization)) {
          exchange.getResponseHeaders().add(
              "WWW-Authenticate",
              "Bearer realm=\"" + registry.baseUrl + "/token\",service=\"registry.local\",scope=\"repository:library/alpine:pull\"");
          exchange.sendResponseHeaders(401, -1);
        } else {
          byte[] body = "{}".getBytes(StandardCharsets.UTF_8);
          exchange.getResponseHeaders().add("Content-Type", "application/json");
          exchange.sendResponseHeaders(200, body.length);
          exchange.getResponseBody().write(body);
        }
        exchange.close();
      });
      DockerRemoteRegistryClient client = new DockerRemoteRegistryClient(
          null,
          OutboundRequestPolicy.allowPrivateForTests(),
          new InMemorySharedCache(),
          true,
          300,
          null,
          directFactory);
      RepositoryRuntime runtime = runtime(registry.baseUrl, null, null);

      for (int i = 0; i < 2; i++) {
        try (HttpRemoteFetcher.Result result = client.get(
            runtime,
            "library/alpine/manifests/latest",
            "application/json")) {
          assertEquals(200, result.status());
        }
      }

      assertEquals(1, tokenCalls.get());
      assertEquals(java.util.Arrays.asList(null, "Bearer cached-remote-token", null, "Bearer cached-remote-token"),
          manifestAuthorizations);
    }
  }

  @Test
  void cachedBearerTokenDoesNotHonorCrossOriginStorageChallenge() throws Exception {
    try (TestRegistry registry = TestRegistry.start(); TestRegistry storage = TestRegistry.start()) {
      AtomicInteger tokenCalls = new AtomicInteger();
      AtomicInteger bearerCalls = new AtomicInteger();
      List<String> storageAuthorizations = new ArrayList<>();
      registry.server.createContext("/token", exchange -> {
        tokenCalls.incrementAndGet();
        byte[] body = "{\"token\":\"cached-remote-token\",\"expires_in\":3600}"
            .getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(200, body.length);
        exchange.getResponseBody().write(body);
        exchange.close();
      });
      registry.server.createContext("/v2/library/alpine/manifests/latest", exchange -> {
        String authorization = exchange.getRequestHeaders().getFirst("Authorization");
        if (!"Bearer cached-remote-token".equals(authorization)) {
          exchange.getResponseHeaders().add(
              "WWW-Authenticate",
              "Bearer realm=\"" + registry.baseUrl
                  + "/token\",service=\"registry.local\",scope=\"repository:library/alpine:pull\"");
          exchange.sendResponseHeaders(401, -1);
        } else if (bearerCalls.incrementAndGet() == 1) {
          byte[] body = "{}".getBytes(StandardCharsets.UTF_8);
          exchange.getResponseHeaders().add("Content-Type", "application/json");
          exchange.sendResponseHeaders(200, body.length);
          exchange.getResponseBody().write(body);
        } else {
          exchange.getResponseHeaders().add("Location", storage.baseUrl + "/layers/abc");
          exchange.sendResponseHeaders(307, -1);
        }
        exchange.close();
      });
      storage.server.createContext("/layers/abc", exchange -> {
        storageAuthorizations.add(exchange.getRequestHeaders().getFirst("Authorization"));
        exchange.getResponseHeaders().add(
            "WWW-Authenticate",
            "Bearer realm=\"" + storage.baseUrl + "/token\",service=\"storage.local\"");
        exchange.sendResponseHeaders(401, -1);
        exchange.close();
      });
      storage.server.createContext("/token", exchange -> {
        tokenCalls.incrementAndGet();
        byte[] body = "{\"token\":\"storage-token\"}".getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(200, body.length);
        exchange.getResponseBody().write(body);
        exchange.close();
      });
      DockerRemoteRegistryClient client = new DockerRemoteRegistryClient(
          null,
          OutboundRequestPolicy.allowPrivateForTests(),
          new InMemorySharedCache(),
          true,
          300,
          null,
          directFactory);
      RepositoryRuntime runtime = runtimeAllowingRedirectHost(
          registry.baseUrl, "robot", "secret", "127.0.0.1");

      try (HttpRemoteFetcher.Result result = client.get(
          runtime,
          "library/alpine/manifests/latest",
          "application/json")) {
        assertEquals(200, result.status());
      }
      try (HttpRemoteFetcher.Result result = client.get(
          runtime,
          "library/alpine/manifests/latest",
          "application/json")) {
        assertEquals(401, result.status());
      }

      assertEquals(Collections.singletonList(null), storageAuthorizations);
      assertEquals(1, tokenCalls.get(),
          "a cached Registry token must not let storage refresh credentials cross-origin");
    }
  }

  @Test
  void remoteFetchRecordsDockerProxyRemoteMetrics() throws Exception {
    try (TestRegistry registry = TestRegistry.start()) {
      registry.server.createContext("/v2/library/alpine/manifests/latest", exchange -> {
        byte[] body = "{}".getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(200, body.length);
        exchange.getResponseBody().write(body);
        exchange.close();
      });
      SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
      DockerRemoteRegistryClient client = new DockerRemoteRegistryClient(
          null,
          OutboundRequestPolicy.allowPrivateForTests(),
          null,
          true,
          300,
          new KkRepoMetrics(meterRegistry),
          directFactory);

      try (HttpRemoteFetcher.Result result = client.get(
          runtime(registry.baseUrl, null, null),
          "library/alpine/manifests/latest",
          "application/json")) {
        assertEquals(200, result.status());
      }

      assertEquals(1.0, meterRegistry.counter(
          "kkrepo_proxy_remote_requests_total",
          "repo", "docker-proxy",
          "format", "docker",
          "method", "get",
          "remote_host", "127.0.0.1",
          "status", "200",
          "outcome", "success").count());
    }
  }

  @Test
  void proxiedRemoteFetchGoesThroughProxyWithBasicCredentials() throws Exception {
    try (FakeHttpProxyServer proxy = FakeHttpProxyServer.start(request ->
            FakeHttpProxyServer.FakeResponse.bytes(200,
                Map.of("Content-Type", "application/vnd.docker.distribution.manifest.v2+json"),
                "{}".getBytes(StandardCharsets.UTF_8)));
        ProxiedHttpClientFactory factory = new ProxiedHttpClientFactory(60000, 10000)) {
      DockerRemoteRegistryClient client = proxiedClient(factory);

      try (HttpRemoteFetcher.Result result = client.get(
          proxiedRuntime("http://localhost", "robot", "secret",
              outboundProxy(proxy.port())),
          "library/alpine/manifests/latest",
          "application/vnd.docker.distribution.manifest.v2+json")) {
        assertEquals(200, result.status());
      }

      assertEquals(1, proxy.requests().size());
      FakeHttpProxyServer.RecordedRequest recorded = proxy.requests().get(0);
      URI routed = URI.create(recorded.target());
      java.net.InetAddress routedAddress = java.net.InetAddress.getByName(routed.getHost());
      assertTrue(java.util.Arrays.stream(java.net.InetAddress.getAllByName("localhost"))
          .anyMatch(routedAddress::equals));
      assertEquals("/v2/library/alpine/manifests/latest", routed.getRawPath());
      assertEquals("localhost", recorded.header("Host"));
      assertEquals(basic("robot", "secret"), recorded.header("Authorization"));
      assertEquals("application/vnd.docker.distribution.manifest.v2+json", recorded.header("Accept"));
    }
  }

  @Test
  void proxiedCrossOriginRedirectStripsRegistryCredentials() throws Exception {
    try (FakeHttpProxyServer proxy = FakeHttpProxyServer.start(request -> {
          if (request.target().endsWith("/v2/library/nginx/blobs/sha256:abc")) {
            return FakeHttpProxyServer.FakeResponse.status(307,
                Map.of("Location", "http://127.0.0.1/layers/abc"));
          }
          return FakeHttpProxyServer.FakeResponse.bytes(200,
              Map.of("Content-Type", "application/octet-stream"),
              "layer".getBytes(StandardCharsets.UTF_8));
        });
        ProxiedHttpClientFactory factory = new ProxiedHttpClientFactory(60000, 10000)) {
      DockerRemoteRegistryClient client = proxiedClient(factory);

      try (HttpRemoteFetcher.Result result = client.get(
          proxiedRuntime("http://localhost", "robot", "secret",
              outboundProxy(proxy.port()), Set.of("127.0.0.1")),
          "library/nginx/blobs/sha256:abc",
          "application/octet-stream")) {
        assertEquals(200, result.status());
        assertEquals("layer", new String(result.body().readAllBytes(), StandardCharsets.UTF_8));
      }

      assertEquals(2, proxy.requests().size());
      assertEquals(basic("robot", "secret"), proxy.requests().get(0).header("Authorization"));
      URI redirected = URI.create(proxy.requests().get(1).target());
      assertEquals("127.0.0.1", redirected.getHost());
      assertEquals("/layers/abc", redirected.getRawPath());
      assertNull(proxy.requests().get(1).header("Authorization"),
          "registry credentials must not leak to the cross-origin storage URL");
    }
  }

  @Test
  void proxiedWildcardRedirectStripsRegistryCredentials() throws Exception {
    try (FakeHttpProxyServer proxy = FakeHttpProxyServer.start(request -> {
          if (request.target().endsWith("/v2/library/nginx/blobs/sha256:abc")) {
            return FakeHttpProxyServer.FakeResponse.status(307,
                Map.of("Location", "http://cdn01.quay.io/layers/abc"));
          }
          return FakeHttpProxyServer.FakeResponse.bytes(200,
              Map.of("Content-Type", "application/octet-stream"),
              "layer".getBytes(StandardCharsets.UTF_8));
        });
        ProxiedHttpClientFactory factory = new ProxiedHttpClientFactory(60000, 10000)) {
      DockerRemoteRegistryClient client = proxiedClient(factory);

      try (HttpRemoteFetcher.Result result = client.get(
          proxiedRuntime("http://localhost", "robot", "secret",
              outboundProxy(proxy.port()), Set.of("*.quay.io")),
          "library/nginx/blobs/sha256:abc",
          "application/octet-stream")) {
        assertEquals(200, result.status());
        assertEquals("layer", new String(result.body().readAllBytes(), StandardCharsets.UTF_8));
      }

      assertEquals(2, proxy.requests().size());
      assertEquals(basic("robot", "secret"), proxy.requests().get(0).header("Authorization"));
      URI redirected = URI.create(proxy.requests().get(1).target());
      assertEquals("cdn01.quay.io", redirected.getHost());
      assertEquals("/layers/abc", redirected.getRawPath());
      assertNull(proxy.requests().get(1).header("Authorization"),
          "registry credentials must not leak to the cross-origin storage URL");
    }
  }

  @Test
  void proxiedSameOriginRedirectPreservesRegistryCredentials() throws Exception {
    try (FakeHttpProxyServer proxy = FakeHttpProxyServer.start(request -> {
          if (request.target().endsWith("/v2/library/nginx/blobs/sha256:abc")) {
            return FakeHttpProxyServer.FakeResponse.status(307,
                Map.of("Location", "http://localhost/cdn/layers/abc"));
          }
          return FakeHttpProxyServer.FakeResponse.bytes(200, Map.of(),
              "layer".getBytes(StandardCharsets.UTF_8));
        });
        ProxiedHttpClientFactory factory = new ProxiedHttpClientFactory(60000, 10000)) {
      DockerRemoteRegistryClient client = proxiedClient(factory);

      try (HttpRemoteFetcher.Result result = client.get(
          proxiedRuntime("http://localhost", "robot", "secret",
              outboundProxy(proxy.port())),
          "library/nginx/blobs/sha256:abc",
          "application/octet-stream")) {
        assertEquals(200, result.status());
      }

      assertEquals(2, proxy.requests().size());
      assertEquals(basic("robot", "secret"), proxy.requests().get(0).header("Authorization"));
      assertEquals(basic("robot", "secret"), proxy.requests().get(1).header("Authorization"));
    }
  }

  @Test
  void proxiedBearerTokenFlowFetchesTokenThroughProxy() throws Exception {
    AtomicInteger manifestCalls = new AtomicInteger();
    try (FakeHttpProxyServer proxy = FakeHttpProxyServer.start(request -> {
          URI target = URI.create(request.target());
          if ("127.0.0.1".equals(target.getHost()) && "/token".equals(target.getPath())) {
            return FakeHttpProxyServer.FakeResponse.bytes(200,
                Map.of("Content-Type", "application/json"),
                "{\"token\":\"proxied-remote-token\"}".getBytes(StandardCharsets.UTF_8));
          }
          int call = manifestCalls.incrementAndGet();
          if (call == 1) {
            return FakeHttpProxyServer.FakeResponse.status(401,
                Map.of("WWW-Authenticate",
                    "Bearer realm=\"http://127.0.0.1/token\",service=\"registry.local\",scope=\"repository:library/alpine:pull\""));
          }
          return FakeHttpProxyServer.FakeResponse.bytes(200,
              Map.of("Content-Type", "application/json"),
              "{}".getBytes(StandardCharsets.UTF_8));
        });
        ProxiedHttpClientFactory factory = new ProxiedHttpClientFactory(60000, 10000)) {
      DockerRemoteRegistryClient client = proxiedClient(factory);

      try (HttpRemoteFetcher.Result result = client.get(
          proxiedRuntime("http://localhost", "robot", "secret",
              outboundProxy(proxy.port())),
          "library/alpine/manifests/latest",
          "application/json")) {
        assertEquals(200, result.status());
      }

      FakeHttpProxyServer.RecordedRequest tokenRequest = proxy.requests().stream()
          .filter(request -> "/token".equals(URI.create(request.target()).getPath()))
          .findFirst()
          .orElseThrow();
      assertEquals(basic("robot", "secret"), tokenRequest.header("Authorization"));
      assertEquals(2, manifestCalls.get());
      assertEquals("Bearer proxied-remote-token",
          proxy.requests().get(proxy.requests().size() - 1).header("Authorization"));
    }
  }

  @Test
  void proxiedRemoteFetchRecordsDockerProxyRemoteMetrics() throws Exception {
    try (FakeHttpProxyServer proxy = FakeHttpProxyServer.start(request ->
            FakeHttpProxyServer.FakeResponse.bytes(200,
                Map.of("Content-Type", "application/json"),
                "{}".getBytes(StandardCharsets.UTF_8)));
        ProxiedHttpClientFactory factory = new ProxiedHttpClientFactory(60000, 10000)) {
      SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
      DockerRemoteRegistryClient client = new DockerRemoteRegistryClient(
          null,
          OutboundRequestPolicy.allowPrivateForTests(),
          null,
          true,
          300,
          new KkRepoMetrics(meterRegistry),
          factory);

      try (HttpRemoteFetcher.Result result = client.get(
          proxiedRuntime("http://localhost", null, null, outboundProxy(proxy.port())),
          "library/alpine/manifests/latest",
          "application/json")) {
        assertEquals(200, result.status());
      }

      assertEquals(1.0, meterRegistry.counter(
          "kkrepo_proxy_remote_requests_total",
          "repo", "docker-proxy",
          "format", "docker",
          "method", "get",
          "remote_host", "localhost",
          "status", "200",
          "outcome", "success").count());
    }
  }

  private static DockerRemoteRegistryClient proxiedClient(ProxiedHttpClientFactory factory) {
    return new DockerRemoteRegistryClient(
        null, OutboundRequestPolicy.allowPrivateForTests(), null, true, 300, null, factory);
  }

  private static OutboundProxyConfig outboundProxy(int port) {
    return new OutboundProxyConfig(OutboundProxyConfig.Type.HTTP, "127.0.0.1", port, null, null);
  }

  private static RepositoryRuntime proxiedRuntime(
      String remoteUrl, String username, String password, OutboundProxyConfig outboundProxy) {
    return proxiedRuntime(remoteUrl, username, password, outboundProxy, Set.of());
  }

  private static RepositoryRuntime proxiedRuntime(
      String remoteUrl,
      String username,
      String password,
      OutboundProxyConfig outboundProxy,
      Set<String> allowedRedirectHosts) {
    return new RepositoryRuntime(
        10L,
        "docker-proxy",
        RepositoryFormat.DOCKER,
        RepositoryType.PROXY,
        "docker-proxy",
        true,
        1L,
        null,
        null,
        null,
        true,
        remoteUrl,
        1440,
        1440,
        true,
        username,
        password,
        null,
        null,
        null,
        null,
        null,
        null,
        List.of(),
        outboundProxy,
        null,
        allowedRedirectHosts);
  }

  private DockerRemoteRegistryClient client() {
    return new DockerRemoteRegistryClient(
        null, OutboundRequestPolicy.allowPrivateForTests(), null, true, 300, null, directFactory);
  }

  private static RepositoryRuntime runtime(String remoteUrl, String username, String password) {
    return new RepositoryRuntime(
        10L,
        "docker-proxy",
        RepositoryFormat.DOCKER,
        RepositoryType.PROXY,
        "docker-proxy",
        true,
        1L,
        null,
        null,
        null,
        true,
        remoteUrl,
        1440,
        1440,
        true,
        username,
        password,
        null,
        false,
        null,
        null,
        List.of());
  }

  private static RepositoryRuntime runtimeAllowingRedirectHost(
      String remoteUrl, String username, String password, String allowedRedirectHost) {
    return new RepositoryRuntime(
        10L,
        "docker-proxy",
        RepositoryFormat.DOCKER,
        RepositoryType.PROXY,
        "docker-proxy",
        true,
        1L,
        null,
        null,
        null,
        true,
        remoteUrl,
        1440,
        1440,
        true,
        username,
        password,
        null,
        null,
        false,
        null,
        null,
        null,
        List.of(),
        null,
        null,
        Set.of(allowedRedirectHost));
  }

  private static String basic(String username, String password) {
    return "Basic " + Base64.getEncoder()
        .encodeToString((username + ":" + password).getBytes(StandardCharsets.UTF_8));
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

  private record TransportCall(
      URI uri, OutboundProxyConfig proxy, Map<String, String> headers) {
  }

  private static final class TestRegistry implements AutoCloseable {
    private final HttpServer server;
    private final String baseUrl;

    private TestRegistry(HttpServer server) {
      this.server = server;
      this.baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    static TestRegistry start() throws IOException {
      HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
      server.start();
      return new TestRegistry(server);
    }

    @Override
    public void close() {
      server.stop(0);
    }
  }
}
