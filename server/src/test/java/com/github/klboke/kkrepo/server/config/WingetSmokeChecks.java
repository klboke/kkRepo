package com.github.klboke.kkrepo.server.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.protocol.winget.WingetException;
import com.github.klboke.kkrepo.server.catalog.RepositoryCommands.CreateCommand;
import com.github.klboke.kkrepo.server.catalog.RepositoryCommands.GroupSettings;
import com.github.klboke.kkrepo.server.catalog.RepositoryCommands.HostedSettings;
import com.github.klboke.kkrepo.server.catalog.RepositoryCommands.ProxySettings;
import com.github.klboke.kkrepo.server.repositories.RepositoryService;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntimeRegistry;
import com.github.klboke.kkrepo.server.routing.RepositoryProtocolRequest;
import com.github.klboke.kkrepo.server.routing.winget.WingetProtocolHandler;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.http.HttpMethod;
import org.springframework.mock.web.MockHttpServletRequest;

/**
 * End-to-end winget REST smoke on the shared application contexts: source information, publish,
 * search, versioned manifest read, missing package and the group overlay — the first steps a real
 * Windows client performs when adding a kkRepo winget source. The proxy's upstream is a local
 * controlled HTTP server, so absence (404) and failure (500) are deterministic answers instead of
 * a connection error at a dead port. (The Windows client itself cannot be exercised in this JVM
 * suite; it stays a manual verification step.)
 */
final class WingetSmokeChecks {
  private static final ObjectMapper MAPPER = new ObjectMapper();
  private static final String MANIFEST = """
      {"PackageIdentifier":"Contoso.Smoke","Versions":[
        {"PackageIdentifier":"Contoso.Smoke","PackageVersion":"1.0.0",
         "DefaultLocale":{"PackageLocale":"en-US","Publisher":"Contoso",
           "PackageName":"Contoso Smoke","ShortDescription":"Contoso tool for tests"},
         "Installers":[{"InstallerType":"msi","Architecture":"x64",
           "InstallerUrl":"https://contoso.example/smoke-1.0.0.msi",
           "InstallerSha256":"9f86d081884c7d659a2feaa0c55ad015a3bf4f1b2b0b822cd15d6c15b0f00a08"}]}]}
      """;

  private WingetSmokeChecks() {}

  static void exercise(ConfigurableApplicationContext first, ConfigurableApplicationContext second)
      throws Exception {
    // A controlled upstream so the proxy's missing-package and failure cases answer
    // deterministically: /packageManifests/Contoso.Smoke serves the manifest, a dedicated
    // identifier answers 500, everything else (including manifestSearch) is a definitive 404.
    HttpServer upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    upstream.createContext("/winget", exchange -> {
      try (exchange) {
        String path = exchange.getRequestURI().getPath();
        byte[] body = new byte[0];
        int status;
        if (path.endsWith("/packageManifests/Contoso.Smoke")) {
          status = 200;
          body = MANIFEST.getBytes(StandardCharsets.UTF_8);
        } else if (path.endsWith("/packageManifests/Fabrikam.Error")) {
          status = 500;
        } else {
          status = 404;
        }
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, body.length == 0 ? -1 : body.length);
        if (body.length > 0) {
          exchange.getResponseBody().write(body);
        }
      }
    });
    upstream.start();
    try {
      String proxyRemote = "http://127.0.0.1:" + upstream.getAddress().getPort() + "/winget";
      RepositoryService repositories = first.getBean(RepositoryService.class);
      repositories.create(new CreateCommand(
          "winget-smoke-hosted", "winget-hosted", true, "smoke-file", true,
          new HostedSettings("ALLOW", "RELEASE", "STRICT"),
          null, null, null, null, null));
      // Manifests live in the shared metadata store, but creation still requires a blob store.
      assertThrows(Exception.class, () -> repositories.create(new CreateCommand(
          "winget-smoke-noblob", "winget-hosted", true, null, true,
          new HostedSettings("ALLOW", "RELEASE", "STRICT"),
          null, null, null, null, null)));
      repositories.create(new CreateCommand(
          "winget-smoke-proxy", "winget-proxy", true, "smoke-file", true,
          null, new ProxySettings(proxyRemote, 1440, 1440, true),
          null, null, null, null));
      var group = repositories.create(new CreateCommand(
          "winget-smoke-group", "winget-group", true, "smoke-file", true,
          null, null, null, null, null,
          new GroupSettings(List.of("winget-smoke-hosted", "winget-smoke-proxy"))));
      assertEquals(RepositoryType.GROUP, group.type());

      publishAndReadThrough(first, true);
      // The second node sees the same store: it reads without re-publishing.
      publishAndReadThrough(second, false);
    } finally {
      upstream.stop(0);
    }
  }

  private static void publishAndReadThrough(ConfigurableApplicationContext context,
      boolean publish) throws Exception {
    RepositoryRuntimeRegistry runtimes = context.getBean(RepositoryRuntimeRegistry.class);
    WingetProtocolHandler handler = context.getBean(WingetProtocolHandler.class);
    RepositoryRuntime hosted = runtimes.resolve("winget-smoke-hosted").orElseThrow();
    RepositoryRuntime proxy = runtimes.resolve("winget-smoke-proxy").orElseThrow();
    RepositoryRuntime group = runtimes.resolve("winget-smoke-group").orElseThrow();

    // Source setup starts with the information endpoint.
    assertEquals(200, status(handler.handle(request(hosted, "/api/information",
        HttpMethod.GET, null, null))));
    JsonNode information = json(handler.handle(request(hosted, "/api/information",
        HttpMethod.GET, null, null)));
    assertEquals("kkrepo-winget-smoke-hosted",
        information.path("Data").path("SourceIdentifier").asText());
    assertTrue(information.path("Data").path("ServerSupportedVersions").isArray());

    if (publish) {
      // An empty catalog is a successful empty search on the hosted source.
      assertEquals(200, status(handler.handle(request(hosted, "/api/manifestSearch",
          HttpMethod.POST, "{\"FetchAllManifests\":true}", "application/json"))));
      assertEquals(0, json(handler.handle(request(hosted, "/api/manifestSearch",
          HttpMethod.POST, "{\"FetchAllManifests\":true}", "application/json")))
          .path("Data").size());
      // The group overlay distinguishes all-missing from all-failed: both members answer a
      // definitive miss, so the empty catalog is a success with no data.
      assertEquals(200, status(handler.handle(request(group, "/api/manifestSearch",
          HttpMethod.POST, "{\"FetchAllManifests\":true}", "application/json"))));
      assertEquals(0, json(handler.handle(request(group, "/api/manifestSearch",
          HttpMethod.POST, "{\"FetchAllManifests\":true}", "application/json")))
          .path("Data").size());
    }

    // Publish a valid manifest.
    if (publish) {
      assertEquals(201, status(handler.handle(request(hosted, "/api/packageManifests",
          HttpMethod.POST, MANIFEST, "application/json"))));
    }

    // The package is searchable and its version is readable through both layouts.
    assertEquals(200, status(handler.handle(request(group, "/api/manifestSearch",
        HttpMethod.POST, "{\"Query\":{\"KeyWord\":\"smoke\",\"MatchType\":\"Substring\"}}",
        "application/json"))));
    JsonNode search = json(handler.handle(request(group, "/api/manifestSearch",
        HttpMethod.POST, "{\"Query\":{\"KeyWord\":\"smoke\",\"MatchType\":\"Substring\"}}",
        "application/json")));
    assertEquals("Contoso.Smoke", search.path("Data").get(0).path("PackageIdentifier").asText());

    for (String repository : new String[] {"winget-smoke-hosted", "winget-smoke-group"}) {
      var response = handler.handle(request(runtimes.resolve(repository).orElseThrow(),
          "/api/packageManifests/Contoso.Smoke?Version=1.0.0", HttpMethod.GET, null, null));
      // The status is asserted before the body is parsed: an error body must never satisfy a
      // success-shaped assertion.
      assertEquals(200, status(response), "versioned GET on " + repository);
      JsonNode manifest = json(response);
      assertEquals(1, manifest.path("Data").path("Versions").size());
      assertEquals("1.0.0",
          manifest.path("Data").path("Versions").get(0).path("PackageVersion").asText());
    }

    // A missing package stays a definitive miss: the hosted source answers 404 directly, the
    // proxy sees the controlled upstream's 404, and the group overlay probes through its
    // members (maven-group semantics) instead of surfacing a gateway error.
    for (String repository : new String[] {"winget-smoke-hosted", "winget-smoke-proxy",
        "winget-smoke-group"}) {
      assertEquals(404, status(handler.handle(request(
          runtimes.resolve(repository).orElseThrow(),
          "/api/packageManifests/Fabrikam.Missing", HttpMethod.GET, null, null))),
          "missing package on " + repository);
    }

    // A failing upstream is not a miss: the proxy reports the gateway error, while the group
    // still has the hosted member's definitive miss to answer 404.
    assertEquals(502, status(handler.handle(request(proxy,
        "/api/packageManifests/Fabrikam.Error", HttpMethod.GET, null, null))));
    assertEquals(404, status(handler.handle(request(group,
        "/api/packageManifests/Fabrikam.Error", HttpMethod.GET, null, null))));
  }

  private static RepositoryProtocolRequest request(
      RepositoryRuntime runtime, String path, HttpMethod method, String body, String contentType) {
    // Split the query string off: the protocol path is routed by name, and version filters travel
    // as real servlet parameters (GET /api/packageManifests/{id}?Version=1.0.0).
    String protocolPath = path.startsWith("/") ? path.substring(1) : path;
    String query = null;
    int marker = protocolPath.indexOf('?');
    if (marker >= 0) {
      query = protocolPath.substring(marker + 1);
      protocolPath = protocolPath.substring(0, marker);
    }
    String uri = "/repository/" + runtime.name() + "/" + protocolPath
        + (query == null ? "" : "?" + query);
    MockHttpServletRequest servlet = new MockHttpServletRequest(method.name(), uri);
    servlet.setRequestURI(uri);
    if (query != null) {
      servlet.setQueryString(query);
      for (String pair : query.split("&")) {
        int equals = pair.indexOf('=');
        servlet.addParameter(equals < 0 ? pair : pair.substring(0, equals),
            equals < 0 ? "" : pair.substring(equals + 1));
      }
    }
    if (body != null) {
      servlet.setContent(body.getBytes(StandardCharsets.UTF_8));
    }
    if (contentType != null) {
      servlet.setContentType(contentType);
    }
    return new RepositoryProtocolRequest(
        runtime, runtime.name(), protocolPath, method, servlet, contentType, null);
  }

  private static JsonNode json(org.springframework.http.ResponseEntity<?> response) {
    Object body = response.getBody();
    if (body instanceof com.fasterxml.jackson.databind.JsonNode node) {
      return node;
    }
    if (body instanceof org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody stream) {
      try {
        java.io.ByteArrayOutputStream output = new java.io.ByteArrayOutputStream();
        stream.writeTo(output);
        return MAPPER.readTree(output.toByteArray());
      } catch (java.io.IOException failure) {
        throw new IllegalStateException(failure);
      }
    }
    throw new IllegalStateException("Unexpected winget smoke body: " + body);
  }

  private static int status(org.springframework.http.ResponseEntity<?> response) {
    return response.getStatusCode().value();
  }
}
