package com.github.klboke.kkrepo.compat;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.klboke.kkrepo.protocol.maven.metadata.MavenMetadataXml;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Uses disposable repositories and a controlled redirect, without public upstream dependencies. */
class MavenGroupFailureCompatibilityTest {
  private static final ObjectMapper JSON = new ObjectMapper();
  private static final HttpClient HTTP = HttpClient.newBuilder()
      .connectTimeout(Duration.ofSeconds(10)).followRedirects(HttpClient.Redirect.NEVER).build();
  private static final String BASE = "com/github/klboke/compat/fallback/";
  private static final String POM_PATH = BASE + "1.0/fallback-1.0.pom";
  private static final byte[] POM = bytes("""
      <project><modelVersion>4.0.0</modelVersion><groupId>com.github.klboke.compat</groupId>
      <artifactId>fallback</artifactId><version>1.0</version></project>
      """);
  private static final byte[] METADATA = bytes("""
      <metadata><groupId>com.github.klboke.compat</groupId><artifactId>fallback</artifactId>
      <versioning><latest>1.0</latest><release>1.0</release><versions><version>1.0</version></versions>
      <lastUpdated>20260101000000</lastUpdated></versioning></metadata>
      """);

  @Test
  void cachedGroupArtifactDisappearsAfterDeletingTheWinningMemberAsset() throws Exception {
    assumeTrue(Boolean.parseBoolean(CompatDefaults.setting("compat.write.enabled", "COMPAT_WRITE_ENABLED")
        .orElse("false")), "Set COMPAT_WRITE_ENABLED=true on disposable compatibility instances");
    var nexus = new Endpoint(CompatDefaults.nexusBaseUrl().orElseThrow(),
        CompatDefaults.nexusUsername().orElseThrow(), CompatDefaults.nexusPassword().orElseThrow(), true);
    var kkrepo = new Endpoint(CompatDefaults.nexusPlusBaseUrl().orElseThrow(),
        CompatDefaults.nexusPlusUsername().orElseThrow(), CompatDefaults.nexusPlusPassword().orElseThrow(), false);
    for (Endpoint endpoint : List.of(nexus, kkrepo)) {
      String hosted = "compat-unlink-" + UUID.randomUUID().toString().substring(0, 8);
      String group = hosted + "-group";
      endpoint.create(hosted, "hosted", null, List.of());
      try {
        endpoint.create(group, "group", null, List.of(hosted));
        try {
          assertEquals(201, endpoint.content(hosted, POM_PATH, "PUT", POM).statusCode());
          assertArrayEquals(POM, endpoint.content(group, POM_PATH, "GET", null).body());
          assertArrayEquals(POM, endpoint.content(group, POM_PATH, "GET", null).body());
          if (endpoint.nexus()) {
            assertEquals(204, endpoint.content(hosted, POM_PATH, "DELETE", null).statusCode());
          } else {
            assertEquals(200, endpoint.send("/internal/browse/" + hosted + "?path=" + POM_PATH,
                "DELETE", null).statusCode());
          }
          assertEquals(404, endpoint.content(group, POM_PATH, "GET", null).statusCode(), endpoint.base());
        } finally {
          endpoint.delete(group);
        }
      } finally {
        endpoint.delete(hosted);
      }
    }
  }

  @Test
  void refusedPathIsCachedWithoutBlockingOtherArtifacts() throws Exception {
    assumeTrue(Boolean.parseBoolean(CompatDefaults.setting("compat.write.enabled", "COMPAT_WRITE_ENABLED")
        .orElse("false")), "Requires disposable writable repositories");
    var nexus = new Endpoint(CompatDefaults.nexusBaseUrl().orElseThrow(),
        CompatDefaults.nexusUsername().orElseThrow(), CompatDefaults.nexusPassword().orElseThrow(), true);
    var kkrepo = new Endpoint(CompatDefaults.nexusPlusBaseUrl().orElseThrow(),
        CompatDefaults.nexusPlusUsername().orElseThrow(), CompatDefaults.nexusPlusPassword().orElseThrow(), false);
    String host = CompatDefaults.setting("compat.mavenGroup.upstreamHost", "MAVEN_GROUP_COMPAT_UPSTREAM_HOST")
        .orElse("host.docker.internal");
    String denied = BASE + "2.0/fallback-2.0.pom";
    var refusals = new AtomicInteger();
    HttpServer upstream = HttpServer.create(new InetSocketAddress("0.0.0.0", 0), 0);
    upstream.createContext("/", exchange -> {
      try (exchange) {
        if (exchange.getRequestURI().getPath().equals("/" + denied)) {
          refusals.incrementAndGet();
          exchange.sendResponseHeaders(403, -1);
        } else {
          exchange.getResponseHeaders().set("Content-Type", "application/xml");
          exchange.sendResponseHeaders(200, POM.length);
          exchange.getResponseBody().write(POM);
        }
      }
    });
    upstream.start();
    try (var access = nexus.allowFixtureHost(host)) {
      String remote = "http://" + host + ":" + upstream.getAddress().getPort() + "/";
      for (var endpoint : List.of(nexus, kkrepo)) {
        String name = "compat-refused-" + UUID.randomUUID().toString().substring(0, 8);
        var settings = Map.of(
            "name", name, "online", true,
            "storage", Map.of("blobStoreName", "default", "strictContentTypeValidation", true),
            "maven", Map.of("versionPolicy", "RELEASE", "layoutPolicy", "PERMISSIVE"),
            "proxy", Map.of("remoteUrl", remote, "contentMaxAge", 1440, "metadataMaxAge", 1440),
            "negativeCache", Map.of("enabled", true, "timeToLive", 5),
            "httpClient", Map.of("blocked", false, "autoBlock", true));
        var created = endpoint.send("/service/rest/v1/repositories/maven/proxy", "POST",
            JSON.writeValueAsBytes(settings));
        assertTrue(created.statusCode() >= 200 && created.statusCode() < 300, endpoint.base());
        try {
          int before = refusals.get();
          assertEquals(404, endpoint.content(name, denied, "GET", null).statusCode());
          assertEquals(404, endpoint.content(name, denied, "GET", null).statusCode());
          assertEquals(before + 1, refusals.get(), endpoint.base());
          assertArrayEquals(POM, endpoint.content(name, POM_PATH, "GET", null).body());
        } finally {
          endpoint.delete(name);
        }
      }
    } finally {
      upstream.stop(0);
    }
  }

  @Test
  void manuallyBlockedProxyServesCachedContentAndStopsUpstreamRequestsLikeNexus() throws Exception {
    assumeTrue(Boolean.parseBoolean(CompatDefaults.setting("compat.write.enabled", "COMPAT_WRITE_ENABLED")
        .orElse("false")), "Set COMPAT_WRITE_ENABLED=true on disposable compatibility instances");
    String host = CompatDefaults.setting("compat.mavenGroup.upstreamHost", "MAVEN_GROUP_COMPAT_UPSTREAM_HOST")
        .orElse("host.docker.internal");
    final String metadata = BASE + "maven-metadata.xml";
    final String missing = BASE + "2.0/fallback-2.0.pom";
    byte[] secondPom = bytes(new String(POM, StandardCharsets.UTF_8)
        .replace("<version>1.0</version>", "<version>2.0</version>"));
    AtomicInteger requests = new AtomicInteger();
    HttpServer upstream = HttpServer.create(new InetSocketAddress("0.0.0.0", 0), 0);
    upstream.createContext("/", exchange -> {
      requests.incrementAndGet();
      byte[] body = switch (exchange.getRequestURI().getPath()) {
        case "/" + metadata -> METADATA;
        case "/" + missing -> secondPom;
        default -> POM;
      };
      exchange.getResponseHeaders().set("Content-Type", "application/xml");
      exchange.getResponseHeaders().set("Content-Length", Integer.toString(body.length));
      boolean head = "HEAD".equals(exchange.getRequestMethod());
      exchange.sendResponseHeaders(200, head ? -1 : body.length);
      if (!head) exchange.getResponseBody().write(body);
      exchange.close();
    });
    upstream.start();
    Endpoint nexus = new Endpoint(CompatDefaults.nexusBaseUrl().orElseThrow(),
        CompatDefaults.nexusUsername().orElseThrow(), CompatDefaults.nexusPassword().orElseThrow(), true);
    Endpoint kkrepo = new Endpoint(CompatDefaults.nexusPlusBaseUrl().orElseThrow(),
        CompatDefaults.nexusPlusUsername().orElseThrow(), CompatDefaults.nexusPlusPassword().orElseThrow(), false);
    String remote = "http://" + host + ":" + upstream.getAddress().getPort() + "/";
    try (var fixtureAccess = nexus.allowFixtureHost(host)) {
      for (Endpoint endpoint : List.of(nexus, kkrepo)) {
        String name = "compat-block-" + UUID.randomUUID().toString().substring(0, 8);
        String hosted = name + "-hosted";
        String group = name + "-group";
        List<String> created = new ArrayList<>();
        endpoint.create(name, "proxy", remote, List.of());
        created.add(name);
        try {
          assertArrayEquals(POM, endpoint.content(name, POM_PATH, "GET", null).body());
          assertArrayEquals(METADATA, endpoint.content(name, metadata, "GET", null).body());
          endpoint.blockOutbound(name, remote, true);
          int before = requests.get();
          assertArrayEquals(POM, endpoint.content(name, POM_PATH, "GET", null).body());
          assertArrayEquals(METADATA, endpoint.content(name, metadata, "GET", null).body());
          assertEquals(200, endpoint.content(name, POM_PATH, "HEAD", null).statusCode());
          assertEquals(404, endpoint.content(name, missing, "GET", null).statusCode());
          assertEquals(404, endpoint.content(name, missing, "HEAD", null).statusCode());
          endpoint.create(hosted, "hosted", remote, List.of());
          created.add(hosted);
          endpoint.create(group, "group", remote, List.of(name, hosted));
          created.add(group);
          assertEquals(201, endpoint.content(hosted, missing, "PUT", secondPom).statusCode());
          assertArrayEquals(secondPom, endpoint.content(group, missing, "GET", null).body());
          assertEquals(before, requests.get(), "A manually blocked proxy cannot contact upstream");
          endpoint.blockOutbound(name, remote, false);
          var unblocked = endpoint.content(name, missing, "GET", null);
          assertEquals(200, unblocked.statusCode());
          assertArrayEquals(secondPom, unblocked.body());
          assertTrue(requests.get() > before, "Unblocking allows the same cache miss to reach upstream");
        } finally {
          for (String repository : created.reversed()) endpoint.delete(repository);
        }
      }
    } finally {
      upstream.stop(0);
    }
  }

  @ParameterizedTest
  @ValueSource(ints = {303, 404, 400, 500})
  void failedProxyDoesNotHideLaterHostedContentLikeNexus(int upstreamStatus) throws Exception {
    assumeTrue(Boolean.parseBoolean(CompatDefaults.setting("compat.write.enabled", "COMPAT_WRITE_ENABLED")
        .orElse("false")), "Set COMPAT_WRITE_ENABLED=true on disposable compatibility instances");
    String host = CompatDefaults.setting("compat.mavenGroup.upstreamHost", "MAVEN_GROUP_COMPAT_UPSTREAM_HOST")
        .orElse("host.docker.internal");
    AtomicInteger redirectedRequests = new AtomicInteger();
    HttpServer target = HttpServer.create(new InetSocketAddress("0.0.0.0", 0), 0);
    HttpServer upstream = HttpServer.create(new InetSocketAddress("0.0.0.0", 0), 0);
    target.createContext("/", exchange -> {
      redirectedRequests.incrementAndGet();
      exchange.sendResponseHeaders(404, -1);
      exchange.close();
    });
    upstream.createContext("/", exchange -> {
      if (upstreamStatus == 303) {
        // A different port is a different origin, even with the same hostname.
        exchange.getResponseHeaders().set("Location", "http://" + host + ":"
            + target.getAddress().getPort() + exchange.getRequestURI().getRawPath());
      }
      exchange.sendResponseHeaders(upstreamStatus, -1);
      exchange.close();
    });
    target.start();
    upstream.start();
    try {
      String remote = "http://" + host + ":" + upstream.getAddress().getPort() + "/";
      Endpoint nexus = new Endpoint(CompatDefaults.nexusBaseUrl().orElseThrow(),
          CompatDefaults.nexusUsername().orElseThrow(), CompatDefaults.nexusPassword().orElseThrow(), true);
      Endpoint candidate = new Endpoint(CompatDefaults.nexusPlusBaseUrl().orElseThrow(),
          CompatDefaults.nexusPlusUsername().orElseThrow(), CompatDefaults.nexusPlusPassword().orElseThrow(), false);
      try (var fixtureAccess = nexus.allowFixtureHost(host)) {
        exercise(nexus, remote, upstreamStatus);
        if (upstreamStatus == 303) {
          assertTrue(redirectedRequests.get() > 0, "Nexus must actually follow the fixture redirect");
        }
      }
      int beforeCandidate = redirectedRequests.get();
      exercise(candidate, remote, upstreamStatus);
      assertEquals(beforeCandidate, redirectedRequests.get(), "kkRepo must not contact the rejected target");
    } finally {
      upstream.stop(0);
      target.stop(0);
    }
  }

  @ParameterizedTest
  @ValueSource(ints = {302, 307})
  void configuredSubdomainRedirectDownloadsTheSameBytesAsNexus(int redirectStatus) throws Exception {
    assumeTrue(Boolean.parseBoolean(CompatDefaults.setting("compat.write.enabled", "COMPAT_WRITE_ENABLED")
        .orElse("false")), "Set COMPAT_WRITE_ENABLED=true on disposable compatibility instances");
    String host = CompatDefaults.setting("compat.mavenGroup.upstreamHost", "MAVEN_GROUP_COMPAT_UPSTREAM_HOST")
        .orElse("host.docker.internal");
    assumeTrue(host.contains(".") && !host.matches("[0-9.]+"), "Use a hostname for wildcard comparison");
    String wildcard = "*" + host.substring(host.indexOf('.'));
    HttpServer upstream = HttpServer.create(new InetSocketAddress("0.0.0.0", 0), 0);
    HttpServer target = HttpServer.create(new InetSocketAddress("0.0.0.0", 0), 0);
    AtomicInteger downloads = new AtomicInteger();
    target.createContext("/", exchange -> {
      downloads.incrementAndGet();
      exchange.getResponseHeaders().set("Content-Type", "application/xml");
      exchange.getResponseHeaders().set("Content-Length", Integer.toString(POM.length));
      boolean head = exchange.getRequestMethod().equals("HEAD");
      exchange.sendResponseHeaders(200, head ? -1 : POM.length);
      if (!head) exchange.getResponseBody().write(POM);
      exchange.close();
    });
    upstream.createContext("/", exchange -> {
      exchange.getResponseHeaders().set("Location", "http://" + host + ":"
          + target.getAddress().getPort() + exchange.getRequestURI().getRawPath());
      exchange.sendResponseHeaders(redirectStatus, -1);
      exchange.close();
    });
    upstream.start();
    target.start();
    try {
      String remote = "http://" + host + ":" + upstream.getAddress().getPort() + "/";
      Endpoint nexus = new Endpoint(CompatDefaults.nexusBaseUrl().orElseThrow(),
          CompatDefaults.nexusUsername().orElseThrow(), CompatDefaults.nexusPassword().orElseThrow(), true);
      Endpoint candidate = new Endpoint(CompatDefaults.nexusPlusBaseUrl().orElseThrow(),
          CompatDefaults.nexusPlusUsername().orElseThrow(), CompatDefaults.nexusPlusPassword().orElseThrow(), false);
      try (var fixtureAccess = nexus.allowFixtureHost(host)) {
        for (Endpoint endpoint : List.of(nexus, candidate)) {
          String name = "compat-redirect-" + UUID.randomUUID().toString().substring(0, 8);
          endpoint.create(name, "proxy", remote, List.of(), List.of(wildcard));
          try {
            var response = endpoint.content(name, POM_PATH, "GET", null);
            assertEquals(200, response.statusCode());
            assertArrayEquals(POM, response.body());
            assertEquals(200, endpoint.content(name, POM_PATH, "HEAD", null).statusCode());
          } finally {
            endpoint.delete(name);
          }
        }
      }
      assertTrue(downloads.get() >= 2, "Both Nexus and kkRepo must follow the redirect");
    } finally {
      upstream.stop(0);
      target.stop(0);
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"/invalid/^4.2.0.pom", "/invalid/%zz.pom"})
  void malformedRedirectDoesNotHideLaterHostedContentLikeNexus(String location) throws Exception {
    assumeTrue(Boolean.parseBoolean(CompatDefaults.setting("compat.write.enabled", "COMPAT_WRITE_ENABLED")
        .orElse("false")), "Set COMPAT_WRITE_ENABLED=true on disposable compatibility instances");
    String host = CompatDefaults.setting("compat.mavenGroup.upstreamHost", "MAVEN_GROUP_COMPAT_UPSTREAM_HOST")
        .orElse("host.docker.internal");
    HttpServer upstream = HttpServer.create(new InetSocketAddress("0.0.0.0", 0), 0);
    AtomicInteger requests = new AtomicInteger();
    upstream.createContext("/", exchange -> {
      requests.incrementAndGet();
      if (exchange.getRequestURI().getRawPath().startsWith("/invalid/")) {
        exchange.sendResponseHeaders(404, -1);
      } else {
        exchange.getResponseHeaders().set("Location", location);
        exchange.sendResponseHeaders(302, -1);
      }
      exchange.close();
    });
    upstream.start();
    try {
      String remote = "http://" + host + ":" + upstream.getAddress().getPort() + "/";
      Endpoint nexus = new Endpoint(CompatDefaults.nexusBaseUrl().orElseThrow(),
          CompatDefaults.nexusUsername().orElseThrow(), CompatDefaults.nexusPassword().orElseThrow(), true);
      Endpoint candidate = new Endpoint(CompatDefaults.nexusPlusBaseUrl().orElseThrow(),
          CompatDefaults.nexusPlusUsername().orElseThrow(), CompatDefaults.nexusPlusPassword().orElseThrow(), false);
      try (var fixtureAccess = nexus.allowFixtureHost(host)) {
        exercise(nexus, remote, 302);
        assertTrue(requests.get() > 0, "Nexus must contact the malformed-redirect fixture");
      }
      int beforeCandidate = requests.get();
      exercise(candidate, remote, 302);
      assertTrue(requests.get() > beforeCandidate, "kkRepo must contact the malformed-redirect fixture");
    } finally {
      upstream.stop(0);
    }
  }

  private static void exercise(Endpoint endpoint, String remote, int upstreamStatus) throws Exception {
    String prefix = "compat-fallback-" + UUID.randomUUID().toString().substring(0, 8);
    String hosted = prefix + "-hosted";
    String proxy = prefix + "-proxy";
    String group = prefix + "-group";
    List<String> created = new ArrayList<>();
    try {
      endpoint.create(hosted, "hosted", remote, List.of());
      created.add(hosted);
      endpoint.create(proxy, "proxy", remote, List.of());
      created.add(proxy);
      endpoint.create(group, "group", remote, List.of(proxy, hosted));
      created.add(group);
      byte[] sha1 = bytes(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-1").digest(POM)));
      for (var asset : Map.of(POM_PATH, POM, POM_PATH + ".sha1", sha1,
          BASE + "maven-metadata.xml", METADATA).entrySet()) {
        assertEquals(201, endpoint.content(hosted, asset.getKey(), "PUT", asset.getValue()).statusCode());
      }
      var direct = endpoint.content(proxy, POM_PATH, "GET", null);
      if (upstreamStatus == 303 || upstreamStatus == 404) {
        assertEquals(endpoint.nexus || upstreamStatus == 404 ? 404 : 400,
            direct.statusCode(), "direct proxy diagnostic status");
      } else if (upstreamStatus == 302) {
        assertEquals(502, direct.statusCode(), "malformed redirect must remain an upstream diagnostic");
      } else {
        assertTrue(direct.statusCode() >= 400, "fixture proxy must fail before testing group fallback");
      }
      if (!endpoint.nexus && upstreamStatus == 303) {
        assertTrue(new String(direct.body(), StandardCharsets.UTF_8)
            .contains("remote redirect URL host is not allowed:"));
      }
      assertArrayEquals(POM, endpoint.content(hosted, POM_PATH, "GET", null).body());
      // HEAD first: GET can populate the group cache and otherwise hide a HEAD fanout regression.
      for (String method : List.of("HEAD", "GET")) {
        for (var asset : Map.of(POM_PATH, POM, POM_PATH + ".sha1", sha1).entrySet()) {
          var response = endpoint.content(group, asset.getKey(), method, null);
          assertEquals(200, response.statusCode(), endpoint.base + " group " + method);
          assertEquals(asset.getValue().length,
              response.headers().firstValueAsLong("Content-Length").orElseThrow());
          assertArrayEquals(method.equals("GET") ? asset.getValue() : new byte[0], response.body());
        }
        assertEquals(404, endpoint.content(group, BASE + "2.0/fallback-2.0.pom", method, null).statusCode());
      }
      var metadataHead = endpoint.content(group, BASE + "maven-metadata.xml", "HEAD", null);
      assertEquals(200, metadataHead.statusCode());
      var metadata = endpoint.content(group, BASE + "maven-metadata.xml", "GET", null);
      assertEquals(200, metadata.statusCode());
      var parsed = MavenMetadataXml.read(metadata.body());
      assertEquals(List.of("1.0"), parsed.versions);
      assertEquals("1.0", parsed.latest);
      assertEquals("1.0", parsed.release);
      System.out.printf("Maven group fallback: %s upstream=%d directProxy=%d artifact/sha1 HEAD+GET=200 "
          + "metadata HEAD+GET=200 missing HEAD+GET=404%n",
          endpoint.nexus ? "Nexus" : "kkRepo", upstreamStatus, direct.statusCode());
    } finally {
      assertAll(created.reversed().stream().map(name -> () -> endpoint.delete(name)));
    }
  }

  private record Endpoint(String base, String username, String password, boolean nexus) {
    AutoCloseable allowFixtureHost(String host) throws Exception {
      String path = "/service/rest/v1/security/ssrf-protection";
      var response = send(path, "GET", null);
      if (response.statusCode() == 404) return () -> {}; // Older Nexus has no configuration guard.
      assertEquals(200, response.statusCode());
      var config = (com.fasterxml.jackson.databind.node.ObjectNode) JSON.readTree(response.body());
      String field = host.matches("[0-9.]+") ? "allowedIPs" : "allowedDomains";
      var allowed = config.withArray(field);
      for (var entry : allowed) {
        if (host.equals(entry.asText())) return () -> {};
      }
      allowed.add(host);
      assertEquals(200, send(path, "PUT", JSON.writeValueAsBytes(config)).statusCode());
      return () -> {
        // Remove only this test's entry; preserve unrelated settings or allowlist changes.
        var latest = send(path, "GET", null);
        assertEquals(200, latest.statusCode());
        var restored = (com.fasterxml.jackson.databind.node.ObjectNode) JSON.readTree(latest.body());
        var entries = restored.withArray(field);
        for (int i = entries.size() - 1; i >= 0; i--) {
          if (host.equals(entries.get(i).asText())) entries.remove(i);
        }
        assertEquals(200, send(path, "PUT", JSON.writeValueAsBytes(restored)).statusCode());
      };
    }

    String catalog() {
      return nexus ? "/service/rest/v1/repositories" : "/internal/repositories";
    }

    void delete(String name) throws Exception {
      if (!nexus) {
        // kkRepo requires empty repositories. Explicit source also removes the group's own cache.
        var empty = send("/internal/browse/" + name + "?path=" + BASE + "&source=" + name, "DELETE", null);
        assertTrue(empty.statusCode() == 200 || empty.statusCode() == 404,
            () -> "empty " + name + ": " + new String(empty.body(), StandardCharsets.UTF_8));
      }
      var response = send(catalog() + "/" + name, "DELETE", null);
      assertEquals(204, response.statusCode(),
          () -> "delete " + name + ": " + new String(response.body(), StandardCharsets.UTF_8));
    }

    void create(String name, String type, String remote, List<String> members) throws Exception {
      create(name, type, remote, members, List.of());
    }

    void create(String name, String type, String remote, List<String> members, List<String> redirectHosts)
        throws Exception {
      var payload = new java.util.LinkedHashMap<String, Object>();
      payload.put("name", name);
      payload.put("online", true);
      if (nexus) {
        payload.put("storage", Map.of("blobStoreName", "default", "strictContentTypeValidation", true,
            "writePolicy", "ALLOW"));
        payload.put("maven", Map.of("versionPolicy", "RELEASE", "layoutPolicy", "PERMISSIVE"));
      } else {
        payload.put("recipe", "maven2-" + type);
        payload.put("blobStoreName", "default");
        payload.put("strictContentTypeValidation", true);
        if (type.equals("hosted")) {
          payload.put("hosted", Map.of("writePolicy", "ALLOW", "versionPolicy", "RELEASE",
              "layoutPolicy", "PERMISSIVE"));
        }
      }
      if (type.equals("proxy")) {
        payload.put("proxy", Map.of("remoteUrl", remote, "autoBlock", false, "allowedRedirectHosts", redirectHosts));
        if (nexus) {
          payload.put("proxy", Map.of("remoteUrl", remote, "contentMaxAge", 0, "metadataMaxAge", 0));
          payload.put("negativeCache", Map.of("enabled", false, "timeToLive", 1));
          payload.put("httpClient", Map.of("blocked", false, "autoBlock", false));
        }
      } else if (type.equals("group")) {
        payload.put("group", Map.of("memberNames", members));
      }
      var response = send(catalog() + (nexus ? "/maven/" + type : ""), "POST", JSON.writeValueAsBytes(payload));
      assertTrue(response.statusCode() >= 200 && response.statusCode() < 300,
          () -> "create " + name + ": " + response.statusCode() + " " + new String(response.body(), StandardCharsets.UTF_8));
    }

    HttpResponse<byte[]> content(String repo, String path, String method, byte[] body) throws Exception {
      return send("/repository/" + repo + "/" + path, method, body);
    }

    void blockOutbound(String name, String remote, boolean blocked) throws Exception {
      Map<String, Object> payload = nexus
          ? Map.of("name", name, "online", true,
              "storage", Map.of("blobStoreName", "default", "strictContentTypeValidation", true),
              "maven", Map.of("versionPolicy", "RELEASE", "layoutPolicy", "PERMISSIVE"),
              "proxy", Map.of("remoteUrl", remote, "contentMaxAge", 0, "metadataMaxAge", 0),
              "negativeCache", Map.of("enabled", false, "timeToLive", 1),
              "httpClient", Map.of("blocked", blocked, "autoBlock", false))
          : Map.of("proxy", Map.of("blockOutboundConnections", blocked,
              "contentMaxAgeMinutes", 0, "metadataMaxAgeMinutes", 0));
      var response = send(catalog() + (nexus ? "/maven/proxy/" : "/") + name, "PUT",
          JSON.writeValueAsBytes(payload));
      assertTrue(response.statusCode() >= 200 && response.statusCode() < 300,
          () -> "set blocked=" + blocked + " status=" + response.statusCode()
              + " " + new String(response.body(), StandardCharsets.UTF_8));
    }

    HttpResponse<byte[]> send(String path, String method, byte[] body) throws Exception {
      String auth = Base64.getEncoder().encodeToString(bytes(username + ":" + password));
      return HTTP.send(HttpRequest.newBuilder(URI.create(base + path)).timeout(Duration.ofSeconds(30))
          .header("Authorization", "Basic " + auth)
          .header("Content-Type", path.startsWith("/repository/") ? "application/xml" : "application/json")
          .method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofByteArray(body))
          .build(), HttpResponse.BodyHandlers.ofByteArray());
    }
  }

  private static byte[] bytes(String value) {
    return value.getBytes(StandardCharsets.UTF_8);
  }
}
