package com.github.klboke.kkrepo.compat;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.Optional;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class RawRepositoryBlackBoxCompatibilityTest {
  private static final HttpClient HTTP = HttpClient.newBuilder()
      .connectTimeout(Duration.ofSeconds(20))
      .followRedirects(HttpClient.Redirect.NORMAL)
      .build();

  @Test
  void mountedRepositoriesExposeUsableUrlsInTheApiAndHtmlListing() throws Exception {
    CompatConfig config = CompatConfig.load();
    assumeTrue(config.setupEnabled() && config.configured()
        && List.of(config.nexus(), config.nexusPlus()).stream()
            .allMatch(server -> !URI.create(server.baseUrl().orElseThrow()).getPath().isBlank()),
        "Set both compatibility base URLs to installations with a context path");
    String name = "mounted-" + UUID.randomUUID();
    byte[] body = "mounted asset".getBytes(StandardCharsets.UTF_8);
    for (Endpoint server : List.of(config.nexus(), config.nexusPlus())) {
      boolean nexus = server == config.nexus();
      String api = nexus ? "/service/rest/v1/repositories" : "/internal/repositories";
      String definition = nexus
          ? """
            {"name":"%s","online":true,"storage":{"blobStoreName":"default","strictContentTypeValidation":false,
             "writePolicy":"ALLOW"},"raw":{"contentDisposition":"ATTACHMENT"}}
            """
          : """
            {"name":"%s","online":true,"recipe":"raw-hosted","blobStoreName":"default","hosted":{"writePolicy":"ALLOW"}}
            """;
      configure(server, "POST", api + (nexus ? "/raw/hosted" : ""), definition.formatted(name));
      Endpoint hosted = server.withRepository(name);
      String path = "dir/example.txt";
      try {
        assert2xx("write", put(hosted, path, body, "text/plain"));
        Exchange read = get(hosted, path);
        assertEquals(200, read.status(), server.name());
        assertArrayEquals(body, read.body());
        URI expected = hosted.request(path).build().uri();
        var listing = send(server.raw("/service/rest/repository/browse/" + name + "/dir/").GET());
        assertEquals(200, listing.status());
        String html = listing.bodyAsString();
        assertTrue(html.contains("href=\"" + expected.getPath() + "\"")
            || html.contains("href=\"" + expected + "\""), server.name() + " HTML download URL");
        var assets = send(server.raw("/service/rest/v1/assets?repository=" + name).GET());
        assertEquals(200, assets.status());
        assertTrue(assets.bodyAsString().contains(expected.toString()), server.name() + " asset download URL");
      } finally {
        delete(hosted, path);
        assert2xx("remove repository", send(server.raw(api + "/" + name).DELETE()));
      }
    }
  }

  @Test
  void offlineRejectsDirectRequestsAndChecksGroupMemberPolicy() throws Exception {
    CompatConfig config = CompatConfig.load();
    assumeTrue(config.configured() && config.setupEnabled(), "Requires disposable repository setup");
    checkOffline(config.nexus(), true);
    checkOffline(config.nexusPlus(), false);
  }

  private static void checkOffline(Endpoint server, boolean nexus) throws Exception {
    String name = "offline-" + UUID.randomUUID();
    Endpoint hosted = server.withRepository(name);
    Endpoint group = server.withRepository(name + "-group");
    String api = nexus ? "/service/rest/v1/repositories" : "/internal/repositories";
    String hostedApi = api + (nexus ? "/raw/hosted" : "");
    String groupApi = api + (nexus ? "/raw/group" : "");
    String hostedJson = nexus
        ? """
          {"name":"%s","online":%b,"storage":{"blobStoreName":"default","strictContentTypeValidation":false,
           "writePolicy":"ALLOW"},"raw":{"contentDisposition":"ATTACHMENT"}}
          """
        : """
          {"name":"%s","online":%b,"recipe":"raw-hosted","blobStoreName":"default","hosted":{"writePolicy":"ALLOW"}}
          """;
    String groupJson = nexus
        ? """
          {"name":"%s","online":%b,"storage":{"blobStoreName":"default","strictContentTypeValidation":false},
           "group":{"memberNames":["%s"]},"raw":{"contentDisposition":"ATTACHMENT"}}
          """
        : """
          {"name":"%s","online":%b,"recipe":"raw-group","blobStoreName":"default","group":{"memberNames":["%s"]}}
          """;
    String hostedBody = hostedJson.formatted(name, true);
    byte[] original = "original".getBytes(StandardCharsets.UTF_8);
    configure(server, "POST", hostedApi, hostedBody);
    try {
      assert2xx("seed hosted", put(hosted, "a.txt", original, "text/plain"));
      configure(server, "POST", groupApi, groupJson.formatted(group.repository(), true, name));
      try {
        Exchange online = get(group, "a.txt");
        assertEquals(200, online.status(), server.name());
        assertArrayEquals(original, online.body(), server.name());
        configure(server, "PUT", hostedApi + "/" + name, hostedJson.formatted(name, false));
        assertEquals(503, get(hosted, "a.txt").status(), server.name());
        assertEquals(503, head(hosted, "a.txt").status(), server.name());
        assertEquals(503, put(hosted, "a.txt", new byte[] {42}, "text/plain").status(), server.name());
        assertEquals(503, delete(hosted, "a.txt").status(), server.name());
        Exchange viaGroup = get(group, "a.txt");
        // Nexus 3.94 skips offline members. kkRepo follows Nexus 3.70.1 for group reads.
        if (nexus && viaGroup.server().orElse("").contains("Nexus/3.94.")) {
          assertEquals(404, viaGroup.status(), "Nexus 3.94 group with only an offline member");
        } else {
          assertEquals(200, viaGroup.status(), server.name());
          assertArrayEquals(original, viaGroup.body(), server.name());
        }
        configure(server, "PUT", groupApi + "/" + group.repository(),
            groupJson.formatted(group.repository(), false, name));
        assertEquals(503, get(group, "a.txt").status(), server.name());
      } finally {
        assert2xx("remove group", send(server.raw(api + "/" + group.repository()).DELETE()));
      }
      configure(server, "PUT", hostedApi + "/" + name, hostedBody);
      Exchange restored = get(hosted, "a.txt");
      assertEquals(200, restored.status(), server.name());
      assertArrayEquals(original, restored.body(), server.name());
    } finally {
      // A failed assertion may leave this temporary repository offline.
      configure(server, "PUT", hostedApi + "/" + name, hostedBody);
      delete(hosted, "a.txt");
      assert2xx("remove hosted", send(server.raw(api + "/" + name).DELETE()));
    }
  }

  private static void configure(Endpoint server, String method, String path, String json) throws Exception {
    assert2xx(method + " " + path, send(server.raw(path).header("Content-Type", "application/json")
        .method(method, HttpRequest.BodyPublishers.ofString(json))));
  }

  @Test
  void hostedProxyAndGroupRoundTripMatchNexusWhenConfigured() throws Exception {
    CompatConfig config = CompatConfig.load();
    assumeTrue(config.configured(),
        "Set NEXUS_COMPAT_BASE_URL and KKREPO_COMPAT_BASE_URL to run raw black-box compatibility");

    if (config.setupEnabled()) {
      ensureNexusRepositories(config);
      ensureKkRepoRepositories(config);
    }

    Fixture fixture = Fixture.create();
    try {
      Exchange referencePut = put(config.nexusHosted(), fixture.path(), fixture.body(), "text/plain");
      Exchange candidatePut = put(config.nexusPlusHosted(), fixture.path(), fixture.body(), "text/plain");
      assertSameStatus("hosted PUT", referencePut, candidatePut);
      assertEquals(201, referencePut.status(), "reference hosted PUT status");
      assertEquals(201, candidatePut.status(), "kkrepo hosted PUT status");

      assertBodyMatches("hosted GET",
          get(config.nexusHosted(), fixture.path()),
          get(config.nexusPlusHosted(), fixture.path()),
          fixture.body());
      assertSameStatus("hosted HEAD",
          head(config.nexusHosted(), fixture.path()),
          head(config.nexusPlusHosted(), fixture.path()));

      put(config.nexusHosted(), fixture.indexPath(), fixture.indexBody(), "text/html");
      put(config.nexusPlusHosted(), fixture.indexPath(), fixture.indexBody(), "text/html");
      assertBodyMatches("hosted directory index",
          get(config.nexusHosted(), fixture.indexDirectory()),
          get(config.nexusPlusHosted(), fixture.indexDirectory()),
          fixture.indexBody());

      assertBodyMatches("group hosted first-match",
          get(config.nexusGroup(), fixture.path()),
          get(config.nexusPlusGroup(), fixture.path()),
          fixture.body());

      Exchange referenceProxy = get(config.nexusProxy(), config.proxyProbePath());
      Exchange candidateProxy = get(config.nexusPlusProxy(), config.proxyProbePath());
      assertSameStatus("proxy GET", referenceProxy, candidateProxy);
      assert2xx("reference proxy GET", referenceProxy);
      assert2xx("kkrepo proxy GET", candidateProxy);
      assertArrayEquals(referenceProxy.body(), candidateProxy.body(), "proxy GET body");
      Exchange referenceHead = head(config.nexusProxy(), config.proxyProbePath());
      Exchange candidateHead = head(config.nexusPlusProxy(), config.proxyProbePath());
      assertSameStatus("proxy HEAD", referenceHead, candidateHead);
      assertEquals(0, candidateHead.body().length, "proxy HEAD body");
      referenceHead.contentLength().ifPresent(length -> {
        assertEquals(length, candidateHead.contentLength().orElseThrow(), "proxy HEAD Content-Length");
        assertEquals(Long.parseLong(length), candidateProxy.body().length, "proxy GET bytes");
      });

      Exchange referenceDelete = delete(config.nexusHosted(), fixture.path());
      Exchange candidateDelete = delete(config.nexusPlusHosted(), fixture.path());
      assertSameStatus("hosted DELETE", referenceDelete, candidateDelete);
      assertEquals(204, referenceDelete.status(), "reference hosted DELETE status");
      assertEquals(204, candidateDelete.status(), "kkrepo hosted DELETE status");
      assertSameStatus("hosted deleted GET",
          get(config.nexusHosted(), fixture.path()),
          get(config.nexusPlusHosted(), fixture.path()));
    } finally {
      delete(config.nexusHosted(), fixture.path());
      delete(config.nexusPlusHosted(), fixture.path());
      delete(config.nexusHosted(), fixture.indexPath());
      delete(config.nexusPlusHosted(), fixture.indexPath());
    }
  }

  @Test
  void offloadedRawDownloadMatchesNexusWhenConfigured() throws Exception {
    CompatConfig config = CompatConfig.load();
    var store = setting("compat.raw.offload.storeId", "COMPAT_RAW_OFFLOAD_STORE_ID");
    assumeTrue(config.configured() && store.isPresent(),
        "Configure matching Raw hosted repositories and the selected kkRepo File Blob Store ID");

    Fixture fixture = Fixture.create();
    String nonce = UUID.randomUUID().toString().replace("-", "");
    try {
      assert2xx("Nexus raw fixture", put(config.nexusHosted(), fixture.path(), fixture.body(), "text/plain"));
      assert2xx("kkRepo raw fixture", put(config.nexusPlusHosted(), fixture.path(), fixture.body(), "text/plain"));

      Exchange standard = get(config.nexusHosted(), fixture.path());
      var offloaded = HTTP.send(config.nexusPlusHosted().request(fixture.path())
          .header("X-KkRepo-Offload-Probe", nonce).GET().build(), HttpResponse.BodyHandlers.ofByteArray());
      assertEquals(standard.status(), offloaded.statusCode());
      assertArrayEquals(standard.body(), offloaded.body());
      assertArrayEquals(fixture.body(), offloaded.body());
      assertEquals(standard.contentLength(), offloaded.headers().firstValue("content-length"));
      assertEquals(standard.contentDisposition().isPresent(),
          offloaded.headers().firstValue("content-disposition").isPresent());
      assertEquals(nonce + ":" + store.orElseThrow(),
          offloaded.headers().firstValue("X-KkRepo-File-Served").orElseThrow());
      assertTrue(offloaded.headers().firstValue("X-Accel-Redirect").isEmpty());
      assertSameStatus("offload hosted HEAD",
          head(config.nexusHosted(), fixture.path()), head(config.nexusPlusHosted(), fixture.path()));
    } finally {
      delete(config.nexusHosted(), fixture.path());
      delete(config.nexusPlusHosted(), fixture.path());
    }
  }

  @Test
  void proxySupportsFreeBsdAbiPathsWhenConfigured() throws Exception {
    CompatConfig config = CompatConfig.load();
    assumeTrue(config.configured() && config.proxyProbePath().startsWith("FreeBSD:"),
        "Set COMPAT_RAW_PROXY_PROBE_PATH to a provisioned FreeBSD:14:amd64/... fixture");
    if (config.setupEnabled()) {
      ensureNexusRepositories(config);
      ensureKkRepoRepositories(config);
    }
    Exchange reference = get(config.nexusProxy(), config.proxyProbePath());
    Exchange candidate = get(config.nexusPlusProxy(), config.proxyProbePath());
    assert2xx("FreeBSD reference proxy", reference);
    assertSameStatus("FreeBSD proxy", reference, candidate);
    assertArrayEquals(reference.body(), candidate.body());
    assertSameStatus("FreeBSD proxy HEAD", head(config.nexusProxy(), config.proxyProbePath()),
        head(config.nexusPlusProxy(), config.proxyProbePath()));
  }

  @Test
  void proxyDirectoryPagesAndIndexFallbackMatchNexusWhenConfigured() throws Exception {
    CompatConfig configured = CompatConfig.load();
    assumeTrue(configured.configured(),
        "Set NEXUS_COMPAT_BASE_URL and KKREPO_COMPAT_BASE_URL for raw directory compatibility");
    String host = setting("compat.raw.upstreamHost", "RAW_COMPAT_UPSTREAM_HOST")
        .orElse("host.docker.internal");
    var upstream = com.sun.net.httpserver.HttpServer.create(
        new java.net.InetSocketAddress("0.0.0.0", 0), 0);
    byte[] listing = "<html><a href=\"file.txt\">download</a></html>".getBytes(StandardCharsets.UTF_8);
    byte[] index = "<html>Explicit index file</html>".getBytes(StandardCharsets.UTF_8);
    byte[] file = "Raw proxy download\n".getBytes(StandardCharsets.UTF_8);
    Map<String, byte[]> content = Map.of(
        "/archive/", listing,
        "/archive/sub/", listing,
        "/archive/head-first/", listing,
        "/archive/index.html", index,
        "/archive/sub/index.html", index,
        "/archive/static/index.html", index,
        "/archive/legacy/index.htm", index,
        "/archive/file.txt", file,
        "/archive/sub/file.txt", file);
    Map<String, AtomicInteger> requests = new ConcurrentHashMap<>();
    upstream.createContext("/", exchange -> {
      try (exchange) {
        String path = exchange.getRequestURI().getPath();
        requests.computeIfAbsent(path, ignored -> new AtomicInteger()).incrementAndGet();
        byte[] body = content.get(path);
        if (body == null) {
          exchange.sendResponseHeaders(404, -1);
        } else {
          exchange.getResponseHeaders().set("Content-Type", path.endsWith(".txt") ? "text/plain" : "text/html");
          exchange.getResponseHeaders().set("Content-Length", Integer.toString(body.length));
          if (exchange.getRequestMethod().equals("HEAD")) {
            exchange.sendResponseHeaders(200, -1);
          } else {
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
          }
        }
      }
    });
    upstream.start();
    String prefix = "raw-directory-" + UUID.randomUUID().toString().substring(0, 8);
    CompatConfig config = new CompatConfig(configured.nexus(), configured.nexusPlus(), true,
        prefix + "-hosted", prefix + "-proxy", prefix + "-group",
        "http://" + host + ":" + upstream.getAddress().getPort() + "/archive/", "file.txt");
    try (var fixtureAccess = allowDirectoryFixtureHost(config.nexus(), host)) {
      ensureNexusRepositories(config);
      ensureKkRepoRepositories(config);
      for (Endpoint endpoint : List.of(config.nexusProxy(), config.nexusPlusProxy())) {
        for (String path : List.of("", "sub/")) {
          Exchange page = get(endpoint, path);
          assertEquals(200, page.status(), endpoint.name() + " directory " + path);
          assertArrayEquals(listing, page.body(), endpoint.name() + " upstream directory body");
          assertTrue(page.contentType().orElse("").startsWith("text/html"));
          int before = requests.get("/archive/" + path).get();
          assertArrayEquals(listing, get(endpoint, path).body());
          assertEquals(before, requests.get("/archive/" + path).get(), "directory cache hit");
          // Nexus 3.68 only forwards directory GETs. Preserve kkRepo's existing HEAD
          // support while ensuring it describes the same content as GET.
          if (endpoint.name().equals("kkrepo")) assertEquals(200, head(endpoint, path).status());
        }
        // Directory responses must never occupy the explicit index.html cache entry.
        for (String path : List.of("index.html", "sub/index.html", "static/", "legacy/")) {
          Exchange page = get(endpoint, path);
          assertEquals(200, page.status(), endpoint.name() + " index " + path);
          assertArrayEquals(index, page.body());
        }
        if (endpoint.name().equals("kkrepo")) {
          Exchange firstHead = head(endpoint, "head-first/");
          assertEquals(200, firstHead.status());
          assertEquals(0, firstHead.body().length);
          assertArrayEquals(listing, get(endpoint, "head-first/").body(), "HEAD must not cache an empty page");
        }
        for (String path : List.of("file.txt", "sub/file.txt")) {
          assertArrayEquals(file, get(endpoint, path).body(), "relative directory link download");
        }
        assertEquals(404, get(endpoint, "missing/").status());
        assertEquals(400, send(endpoint.raw("/repository/" + endpoint.repository()).GET()).status());
      }
      Exchange referenceGroupRoot = get(config.nexusGroup(), "");
      Exchange candidateGroupRoot = get(config.nexusPlusGroup(), "");
      assertEquals(200, candidateGroupRoot.status(), "kkRepo group root directory");
      assertArrayEquals(listing, candidateGroupRoot.body(), "kkRepo group root directory body");
      // Nexus 3.68 forwards group roots, but 3.94 rejects them with 400 even for
      // a proxy-only group. Keep kkRepo's useful root forwarding and compare
      // nested group directories on both reference versions below.
      if (referenceGroupRoot.status() == 200) {
        assertBodyMatches("group root proxy directory", referenceGroupRoot, candidateGroupRoot, listing);
      } else {
        assertEquals(400, referenceGroupRoot.status(), "Nexus group root version difference");
      }
      assertBodyMatches("group nested proxy directory", get(config.nexusGroup(), "sub/"),
          get(config.nexusPlusGroup(), "sub/"), listing);
    } finally {
      upstream.stop(0);
      // kkRepo requires repositories to be empty before deletion. Directory pages use
      // ordinary asset cleanup too, including the root '.' entry.
      for (String path : List.of(".", "index.html", "sub", "static", "legacy", "head-first", "file.txt")) {
        send(config.nexusPlusInternal("/internal/browse/" + config.proxyRepository() + "?path=" + path).DELETE());
      }
      for (String repository : List.of(config.groupRepository(), config.proxyRepository(), config.hostedRepository())) {
        send(config.nexusAdmin("/service/rest/v1/repositories/" + repository).DELETE());
        Exchange deleted = send(config.nexusPlusInternal("/internal/repositories/" + repository).DELETE());
        assertTrue(deleted.status() == 204 || deleted.status() == 404,
            "fixture repository cleanup: " + deleted.bodyAsString());
      }
    }
  }

  @Test
  void streamingTogglePreservesFullAndRangeHttpSemanticsAgainstNexus() throws Exception {
    CompatConfig configured = CompatConfig.load();
    assumeTrue(configured.configured());
    String host = setting("compat.raw.upstreamHost", "RAW_COMPAT_UPSTREAM_HOST")
        .orElse("host.docker.internal");
    var upstream = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("0.0.0.0", 0), 0);
    byte[] bytes = new byte[256 * 1024];
    java.util.Arrays.fill(bytes, (byte) 'a'); // Identifiable text for Nexus strict content-type validation.
    upstream.createContext("/", exchange -> {
      try (exchange) {
        int start = 0, end = bytes.length - 1, status = 200;
        String range = exchange.getRequestHeaders().getFirst("Range");
        String ifRange = exchange.getRequestHeaders().getFirst("If-Range");
        if (range != null && (ifRange == null || ifRange.equals("\"upstream-v1\""))) {
          String[] spec = range.substring(6).split("-", -1);
          start = spec[0].isEmpty() ? Math.max(0, bytes.length - Integer.parseInt(spec[1]))
              : Integer.parseInt(spec[0]);
          if (!spec[0].isEmpty() && !spec[1].isEmpty()) end = Math.min(end, Integer.parseInt(spec[1]));
          status = 206;
        }
        if (start >= bytes.length) {
          exchange.getResponseHeaders().set("Content-Range", "bytes */" + bytes.length);
          exchange.sendResponseHeaders(416, -1);
          return;
        }
        exchange.getResponseHeaders().set("Content-Type", "application/octet-stream");
        exchange.getResponseHeaders().set("ETag", "\"upstream-v1\"");
        if (status == 206) exchange.getResponseHeaders().set("Content-Range", "bytes " + start + "-" + end + "/" + bytes.length);
        exchange.sendResponseHeaders(status, end - start + 1);
        exchange.getResponseBody().write(bytes, start, end - start + 1);
      }
    });
    upstream.start();
    String prefix = "raw-stream-" + UUID.randomUUID().toString().substring(0, 8);
    CompatConfig config = new CompatConfig(configured.nexus(), configured.nexusPlus(), true,
        prefix + "-hosted", prefix + "-proxy", prefix + "-group",
        "http://" + host + ":" + upstream.getAddress().getPort(), "unused.bin");
    List<String> paths = new java.util.ArrayList<>();
    try (var access = allowDirectoryFixtureHost(config.nexus(), host)) {
      ensureNexusRepositories(config);
      ensureKkRepoRepositories(config);
      for (boolean streaming : List.of(false, true)) {
        assert2xx("toggle streaming", send(config.nexusPlusInternal("/internal/repositories/" + config.proxyRepository())
            .header("Content-Type", "application/json")
            .PUT(HttpRequest.BodyPublishers.ofString("{\"proxy\":{\"streamingEnabled\":" + streaming + "}}"))));
        for (String kind : List.of("full", "range", "suffix", "unsatisfiable", "if-range")) {
          String path = streaming + "-" + kind + ".bin";
          paths.add(path);
          for (Endpoint endpoint : List.of(config.nexusProxy(), config.nexusPlusProxy())) {
            HttpRequest.Builder request = endpoint.request(path).GET();
            if (kind.equals("range")) request.header("Range", "bytes=100-199");
            if (kind.equals("suffix")) request.header("Range", "bytes=-100");
            if (kind.equals("unsatisfiable")) request.header("Range", "bytes=" + bytes.length + "-");
            if (kind.equals("if-range")) request.header("Range", "bytes=100-").header("If-Range", "\"old-version\"");
            var response = HTTP.send(request.timeout(Duration.ofSeconds(30)).build(), HttpResponse.BodyHandlers.ofByteArray());
            int expected = kind.equals("unsatisfiable") ? 416
                : kind.equals("range") || kind.equals("suffix") ? 206 : 200;
            // Preserve the pre-existing Raw behavior with the switch OFF. ON adds Nexus-style
            // local ranges for cache hits as well as upstream forwarding for cold requests.
            if (!streaming && endpoint.name().equals("kkrepo")) expected = 200;
            assertEquals(expected, response.statusCode(), endpoint.name() + " " + path);
            if (expected == 416) continue;
            byte[] wanted = expected == 200 ? bytes : kind.equals("range") ? java.util.Arrays.copyOfRange(bytes, 100, 200)
                : kind.equals("suffix") ? java.util.Arrays.copyOfRange(bytes, bytes.length - 100, bytes.length) : bytes;
            assertArrayEquals(wanted, response.body(), endpoint.name() + " " + path);
            assertEquals(wanted.length, Long.parseLong(response.headers().firstValue("Content-Length").orElseThrow()));
            if (expected == 206) assertTrue(response.headers().firstValue("Content-Range").orElse("").endsWith("/" + bytes.length));
          }
        }
        // Wait only on the browse API; HEAD would itself fetch and mask an absent cache fill.
        long deadline = System.nanoTime() + Duration.ofSeconds(15).toNanos();
        while (!send(config.nexusPlusInternal("/internal/browse/" + config.proxyRepository()).GET())
            .bodyAsString().contains(streaming + "-full.bin") && System.nanoTime() < deadline) Thread.sleep(50);
        assertTrue(send(config.nexusPlusInternal("/internal/browse/" + config.proxyRepository()).GET())
            .bodyAsString().contains(streaming + "-full.bin"), "complete cache entry must become visible");
        assertBodyMatches("cached full GET", get(config.nexusProxy(), streaming + "-full.bin"),
            get(config.nexusPlusProxy(), streaming + "-full.bin"), bytes);
        assertSameStatus("cached HEAD", head(config.nexusProxy(), streaming + "-full.bin"),
            head(config.nexusPlusProxy(), streaming + "-full.bin"));
      }
    } finally {
      upstream.stop(0);
      for (String path : paths) send(config.nexusPlusInternal("/internal/browse/" + config.proxyRepository() + "?path=" + path).DELETE());
      for (String repo : List.of(config.groupRepository(), config.proxyRepository(), config.hostedRepository())) {
        send(config.nexusAdmin("/service/rest/v1/repositories/" + repo).DELETE());
        send(config.nexusPlusInternal("/internal/repositories/" + repo).DELETE());
      }
    }
  }

  @Test
  void manuallyBlockedRawProxyServesCachedFilesWithoutContactingUpstream() throws Exception {
    CompatConfig configured = CompatConfig.load();
    assumeTrue(configured.configured() && Boolean.parseBoolean(
        setting("compat.write.enabled", "COMPAT_WRITE_ENABLED").orElse("false")));
    String host = setting("compat.raw.upstreamHost", "RAW_COMPAT_UPSTREAM_HOST")
        .orElse("host.docker.internal");
    var upstream = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("0.0.0.0", 0), 0);
    byte[] bytes = "raw proxy manual block fixture\n".getBytes(StandardCharsets.UTF_8);
    AtomicInteger requests = new AtomicInteger();
    upstream.createContext("/", exchange -> {
      try (exchange) {
        requests.incrementAndGet();
        exchange.getResponseHeaders().set("Content-Type", "text/plain");
        exchange.sendResponseHeaders(200, bytes.length);
        exchange.getResponseBody().write(bytes);
      }
    });
    upstream.start();
    String prefix = "raw-block-" + UUID.randomUUID().toString().substring(0, 8);
    CompatConfig config = new CompatConfig(configured.nexus(), configured.nexusPlus(), true,
        prefix + "-hosted", prefix + "-proxy", prefix + "-group",
        "http://" + host + ":" + upstream.getAddress().getPort(), "cached.txt");
    try (var access = allowDirectoryFixtureHost(config.nexus(), host)) {
      ensureNexusRepositories(config);
      ensureKkRepoRepositories(config);
      for (Endpoint endpoint : List.of(config.nexusProxy(), config.nexusPlusProxy())) {
        assertArrayEquals(bytes, get(endpoint, config.proxyProbePath()).body());
      }
      for (boolean blocked : List.of(true, false)) {
        assert2xx("set blocked on Nexus raw proxy", send(config.nexusAdmin(
            "/service/rest/v1/repositories/raw/proxy/" + config.proxyRepository())
            .header("Content-Type", "application/json")
            .PUT(HttpRequest.BodyPublishers.ofString("""
                {"name":"%s","online":true,"storage":{"blobStoreName":"default","strictContentTypeValidation":true},
                "proxy":{"remoteUrl":"%s","contentMaxAge":0,"metadataMaxAge":0},"negativeCache":{"enabled":true,"timeToLive":1440},
                "httpClient":{"blocked":%s,"autoBlock":true},"raw":{"contentDisposition":"ATTACHMENT"}}
                """.formatted(config.proxyRepository(), config.remoteUrl(), blocked)))));
        assert2xx("set blocked on kkRepo raw proxy", send(config.nexusPlusInternal(
            "/internal/repositories/" + config.proxyRepository())
            .header("Content-Type", "application/json")
            .PUT(HttpRequest.BodyPublishers.ofString("""
                {"proxy":{"blockOutboundConnections":%s,"contentMaxAgeMinutes":0,"metadataMaxAgeMinutes":0}}
                """.formatted(blocked)))));
        int before = requests.get();
        for (Endpoint endpoint : List.of(config.nexusProxy(), config.nexusPlusProxy())) {
          assertArrayEquals(bytes, get(endpoint, config.proxyProbePath()).body());
          Exchange miss = get(endpoint, "uncached.txt");
          assertEquals(blocked ? 404 : 200, miss.status(), endpoint.name());
        }
        if (blocked) assertEquals(before, requests.get());
        else assertTrue(requests.get() > before);
      }
    } finally {
      upstream.stop(0);
      for (String repo : List.of(config.groupRepository(), config.proxyRepository(), config.hostedRepository())) {
        send(config.nexusAdmin("/service/rest/v1/repositories/" + repo).DELETE());
        send(config.nexusPlusInternal("/internal/repositories/" + repo).DELETE());
      }
    }
  }

  private static AutoCloseable allowDirectoryFixtureHost(Endpoint nexus, String host) throws Exception {
    String path = "/service/rest/v1/security/ssrf-protection";
    Exchange response = send(nexus.raw(path).GET());
    if (response.status() == 404) return () -> {}; // Older Nexus has no outbound allowlist.
    assertEquals(200, response.status());
    var json = new com.fasterxml.jackson.databind.ObjectMapper();
    var config = (com.fasterxml.jackson.databind.node.ObjectNode) json.readTree(response.body());
    String field = host.matches("[0-9.]+") ? "allowedIPs" : "allowedDomains";
    var allowed = config.withArray(field);
    for (var entry : allowed) if (host.equals(entry.asText())) return () -> {};
    allowed.add(host);
    assertEquals(200, send(nexus.raw(path).header("Content-Type", "application/json")
        .PUT(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(config)))).status());
    return () -> {
      Exchange latest = send(nexus.raw(path).GET());
      assertEquals(200, latest.status());
      var restored = (com.fasterxml.jackson.databind.node.ObjectNode) json.readTree(latest.body());
      var entries = restored.withArray(field);
      for (int index = entries.size() - 1; index >= 0; index--) {
        if (host.equals(entries.get(index).asText())) entries.remove(index);
      }
      assertEquals(200, send(nexus.raw(path).header("Content-Type", "application/json")
          .PUT(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(restored)))).status());
    };
  }

  private static Exchange get(Endpoint endpoint, String path) throws Exception {
    return send(endpoint.request(path).GET());
  }

  private static Exchange head(Endpoint endpoint, String path) throws Exception {
    return send(endpoint.request(path).method("HEAD", HttpRequest.BodyPublishers.noBody()));
  }

  private static Exchange put(Endpoint endpoint, String path, byte[] body, String contentType) throws Exception {
    return send(endpoint.request(path)
        .header("Content-Type", contentType)
        .PUT(HttpRequest.BodyPublishers.ofByteArray(body)));
  }

  private static Exchange delete(Endpoint endpoint, String path) throws Exception {
    return send(endpoint.request(path).DELETE());
  }

  private static Exchange send(HttpRequest.Builder builder) throws Exception {
    HttpResponse<byte[]> response = HTTP.send(
        builder.header("User-Agent", "kkrepo-raw-compat-test/1")
            .timeout(Duration.ofSeconds(120))
            .build(),
        HttpResponse.BodyHandlers.ofByteArray());
    return new Exchange(
        response.statusCode(),
        response.body(),
        response.headers().firstValue("content-type"),
        response.headers().firstValue("content-length"),
        response.headers().firstValue("content-disposition"),
        response.headers().firstValue("server"));
  }

  private static void assertBodyMatches(String label, Exchange reference, Exchange candidate, byte[] expected) {
    assertSameStatus(label, reference, candidate);
    assert2xx(label + " reference", reference);
    assert2xx(label + " candidate", candidate);
    assertArrayEquals(expected, reference.body(), label + " reference body");
    assertArrayEquals(expected, candidate.body(), label + " candidate body");
    assertEquals(reference.contentDisposition().isPresent(), candidate.contentDisposition().isPresent(),
        label + " Content-Disposition presence");
  }

  private static void assertSameStatus(String label, Exchange reference, Exchange candidate) {
    assertEquals(reference.status(), candidate.status(), label + " status");
  }

  private static void assert2xx(String label, Exchange exchange) {
    assertTrue(exchange.status() >= 200 && exchange.status() < 300,
        label + " expected 2xx but got " + exchange.status()
            + " body=" + new String(exchange.body(), StandardCharsets.UTF_8));
  }

  private static void ensureNexusRepositories(CompatConfig config) throws Exception {
    String repositories = send(config.nexusAdmin("/service/rest/v1/repositories").GET()).bodyAsString();
    if (!repositories.contains("\"name\" : \"" + config.hostedRepository() + "\"")) {
      assert2xx("create Nexus raw hosted", send(config.nexusAdmin(
          "/service/rest/v1/repositories/raw/hosted")
          .header("Content-Type", "application/json")
          .POST(HttpRequest.BodyPublishers.ofString("""
              {"name":"%s","online":true,"storage":{"blobStoreName":"default","strictContentTypeValidation":true,"writePolicy":"allow"},"raw":{"contentDisposition":"ATTACHMENT"}}
              """.formatted(config.hostedRepository())))));
    }
    repositories = send(config.nexusAdmin("/service/rest/v1/repositories").GET()).bodyAsString();
    if (!repositories.contains("\"name\" : \"" + config.proxyRepository() + "\"")) {
      assert2xx("create Nexus raw proxy", send(config.nexusAdmin(
          "/service/rest/v1/repositories/raw/proxy")
          .header("Content-Type", "application/json")
          .POST(HttpRequest.BodyPublishers.ofString("""
              {"name":"%s","online":true,"storage":{"blobStoreName":"default","strictContentTypeValidation":true},"proxy":{"remoteUrl":"%s","contentMaxAge":1440,"metadataMaxAge":1440},"negativeCache":{"enabled":true,"timeToLive":1440},"httpClient":{"blocked":false,"autoBlock":true},"raw":{"contentDisposition":"ATTACHMENT"}}
              """.formatted(config.proxyRepository(), config.remoteUrl())))));
    }
    String groupPayload = """
        {"name":"%s","online":true,"storage":{"blobStoreName":"default","strictContentTypeValidation":true},"group":{"memberNames":["%s","%s"]},"raw":{"contentDisposition":"ATTACHMENT"}}
        """.formatted(config.groupRepository(), config.hostedRepository(), config.proxyRepository());
    repositories = send(config.nexusAdmin("/service/rest/v1/repositories").GET()).bodyAsString();
    if (!repositories.contains("\"name\" : \"" + config.groupRepository() + "\"")) {
      assert2xx("create Nexus raw group", send(config.nexusAdmin(
          "/service/rest/v1/repositories/raw/group")
          .header("Content-Type", "application/json")
          .POST(HttpRequest.BodyPublishers.ofString(groupPayload))));
    } else {
      assert2xx("update Nexus raw group", send(config.nexusAdmin(
          "/service/rest/v1/repositories/raw/group/" + config.groupRepository())
          .header("Content-Type", "application/json")
          .PUT(HttpRequest.BodyPublishers.ofString(groupPayload))));
    }
  }

  private static void ensureKkRepoRepositories(CompatConfig config) throws Exception {
    String repositories = send(config.nexusPlusInternal("/internal/repositories").GET()).bodyAsString();
    if (!repositories.contains("\"name\":\"" + config.hostedRepository() + "\"")) {
      assert2xx("create kkrepo raw hosted", send(config.nexusPlusInternal("/internal/repositories")
          .header("Content-Type", "application/json")
          .POST(HttpRequest.BodyPublishers.ofString("""
              {"name":"%s","recipe":"raw-hosted","online":true,"blobStoreName":"default","strictContentTypeValidation":true,"hosted":{"writePolicy":"ALLOW","versionPolicy":null,"layoutPolicy":null},"raw":{"contentDisposition":"ATTACHMENT"}}
              """.formatted(config.hostedRepository())))));
    }
    repositories = send(config.nexusPlusInternal("/internal/repositories").GET()).bodyAsString();
    if (!repositories.contains("\"name\":\"" + config.proxyRepository() + "\"")) {
      assert2xx("create kkrepo raw proxy", send(config.nexusPlusInternal("/internal/repositories")
          .header("Content-Type", "application/json")
          .POST(HttpRequest.BodyPublishers.ofString("""
              {"name":"%s","recipe":"raw-proxy","online":true,"blobStoreName":"default","strictContentTypeValidation":true,"proxy":{"remoteUrl":"%s","contentMaxAgeMinutes":1440,"metadataMaxAgeMinutes":1440,"autoBlock":true},"raw":{"contentDisposition":"ATTACHMENT"}}
              """.formatted(config.proxyRepository(), config.remoteUrl())))));
    }
    String groupPayload = """
        {"name":"%s","recipe":"raw-group","online":true,"blobStoreName":"default","strictContentTypeValidation":true,"group":{"memberNames":["%s","%s"]},"raw":{"contentDisposition":"ATTACHMENT"}}
        """.formatted(config.groupRepository(), config.hostedRepository(), config.proxyRepository());
    repositories = send(config.nexusPlusInternal("/internal/repositories").GET()).bodyAsString();
    if (!repositories.contains("\"name\":\"" + config.groupRepository() + "\"")) {
      assert2xx("create kkrepo raw group", send(config.nexusPlusInternal("/internal/repositories")
          .header("Content-Type", "application/json")
          .POST(HttpRequest.BodyPublishers.ofString(groupPayload))));
    } else {
      assert2xx("update kkrepo raw group", send(config.nexusPlusInternal(
          "/internal/repositories/" + config.groupRepository())
          .header("Content-Type", "application/json")
          .PUT(HttpRequest.BodyPublishers.ofString(groupPayload))));
    }
  }

  private record Exchange(
      int status,
      byte[] body,
      Optional<String> contentType,
      Optional<String> contentLength,
      Optional<String> contentDisposition,
      Optional<String> server) {
    String bodyAsString() {
      return new String(body, StandardCharsets.UTF_8);
    }
  }

  private record Fixture(String path, byte[] body, String indexDirectory, String indexPath, byte[] indexBody) {
    static Fixture create() {
      String stamp = String.valueOf(System.currentTimeMillis());
      String path = "compat/raw/" + stamp + "/fixture.txt";
      byte[] body = ("kkrepo raw compatibility " + stamp + "\n").getBytes(StandardCharsets.UTF_8);
      String indexDirectory = "compat/raw/" + stamp + "/site/";
      String indexPath = indexDirectory + "index.html";
      byte[] indexBody = ("<html><body>raw index " + stamp + "</body></html>\n")
          .getBytes(StandardCharsets.UTF_8);
      return new Fixture(path, body, indexDirectory, indexPath, indexBody);
    }
  }

  private record CompatConfig(
      Endpoint nexus,
      Endpoint nexusPlus,
      boolean setupEnabled,
      String hostedRepository,
      String proxyRepository,
      String groupRepository,
      String remoteUrl,
      String proxyProbePath) {
    static CompatConfig load() {
      Endpoint nexus = new Endpoint(
          "nexus",
          CompatDefaults.nexusBaseUrl(),
          CompatDefaults.nexusUsername(),
          CompatDefaults.nexusPassword(),
          "");
      Endpoint nexusPlus = new Endpoint(
          "kkrepo",
          CompatDefaults.nexusPlusBaseUrl(),
          CompatDefaults.nexusPlusUsername(),
          CompatDefaults.nexusPlusPassword(),
          "");
      boolean setup = Boolean.parseBoolean(
          setting("compat.raw.setup.enabled", "COMPAT_RAW_SETUP_ENABLED").orElse("true"));
      return new CompatConfig(
          nexus,
          nexusPlus,
          setup,
          setting("compat.raw.hostedRepository", "COMPAT_RAW_HOSTED_REPOSITORY").orElse("raw-hosted"),
          setting("compat.raw.proxyRepository", "COMPAT_RAW_PROXY_REPOSITORY").orElse("raw-proxy"),
          setting("compat.raw.groupRepository", "COMPAT_RAW_GROUP_REPOSITORY").orElse("raw-group"),
          stripTrailingSlash(setting("compat.raw.remoteUrl", "COMPAT_RAW_REMOTE_URL")
              .orElse("https://raw.githubusercontent.com/github/gitignore/main")),
          setting("compat.raw.proxyProbePath", "COMPAT_RAW_PROXY_PROBE_PATH").orElse("Java.gitignore"));
    }

    boolean configured() {
      return nexus.baseUrl().isPresent() && nexusPlus.baseUrl().isPresent();
    }

    Endpoint nexusHosted() { return nexus.withRepository(hostedRepository); }
    Endpoint nexusProxy() { return nexus.withRepository(proxyRepository); }
    Endpoint nexusGroup() { return nexus.withRepository(groupRepository); }
    Endpoint nexusPlusHosted() { return nexusPlus.withRepository(hostedRepository); }
    Endpoint nexusPlusProxy() { return nexusPlus.withRepository(proxyRepository); }
    Endpoint nexusPlusGroup() { return nexusPlus.withRepository(groupRepository); }

    HttpRequest.Builder nexusAdmin(String path) {
      return nexus.raw(path);
    }

    HttpRequest.Builder nexusPlusInternal(String path) {
      return nexusPlus.raw(path);
    }
  }

  private record Endpoint(
      String name,
      Optional<String> baseUrl,
      Optional<String> username,
      Optional<String> password,
      String repository) {
    HttpRequest.Builder request(String repositoryPath) {
      String suffix = repositoryPath == null || repositoryPath.isBlank()
          ? ""
          : repositoryPath;
      return raw("/repository/" + repository + "/" + suffix);
    }

    HttpRequest.Builder raw(String path) {
      URI uri = URI.create(baseUrl.orElseThrow() + path);
      HttpRequest.Builder builder = HttpRequest.newBuilder(uri);
      if (username.isPresent() && password.isPresent()) {
        String token = Base64.getEncoder().encodeToString(
            (username.get() + ":" + password.get()).getBytes(StandardCharsets.UTF_8));
        builder.header("Authorization", "Basic " + token);
      }
      return builder;
    }

    Endpoint withRepository(String repository) {
      return new Endpoint(name, baseUrl, username, password, repository);
    }
  }

  private static Optional<String> setting(String property, String env) {
    String value = System.getProperty(property);
    if (value == null || value.isBlank()) {
      value = System.getenv(env);
    }
    return value == null || value.isBlank()
        ? Optional.empty()
        : Optional.of(value.trim());
  }

  private static Optional<String> urlSetting(String property, String env) {
    return setting(property, env).map(RawRepositoryBlackBoxCompatibilityTest::stripTrailingSlash);
  }

  private static String stripTrailingSlash(String value) {
    String result = value;
    while (result.endsWith("/")) {
      result = result.substring(0, result.length() - 1);
    }
    return result;
  }
}
