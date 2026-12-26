package com.github.klboke.kkrepo.compat;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.zip.GZIPOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Live npm compatibility checks against a reference Nexus and kkrepo.
 *
 * <p>Skipped unless {@code NEXUS_COMPAT_BASE_URL} and {@code KKREPO_COMPAT_BASE_URL}
 * are supplied. Write-side hosted checks also require {@code COMPAT_WRITE_ENABLED=true}.
 */
class NpmRepositoryBlackBoxCompatibilityTest {
  private static final ObjectMapper MAPPER = new ObjectMapper();
  private static final TypeReference<LinkedHashMap<String, Object>> MAP_TYPE = new TypeReference<>() {};
  private static final HttpClient HTTP = HttpClient.newBuilder()
      .connectTimeout(Duration.ofSeconds(20))
      .followRedirects(HttpClient.Redirect.NORMAL)
      .build();

  @Test
  void repeatedHostedMigrationRefreshesPackumentsWhenEnabled(@TempDir Path tempDir) throws Exception {
    CompatConfig config = CompatConfig.load();
    assumeTrue(config.configured() && Boolean.parseBoolean(
        setting("compat.npm.migration.enabled", "COMPAT_NPM_MIGRATION_ENABLED").orElse("false")),
        "Enable COMPAT_NPM_MIGRATION_ENABLED with a script-enabled Nexus reference");
    String repository = "npm-migration-" + Long.toUnsignedString(System.nanoTime());
    Endpoint source = config.nexus().withRepository(repository);
    Endpoint target = config.nexusPlus().withRepository(repository);
    Endpoint group = target.withRepository(repository + "-group");
    String packageName = "@migration/versions";
    assert2xx("create migration source", adminRequest(source, "/service/rest/v1/repositories/npm/hosted",
        "POST", MAPPER.writeValueAsBytes(Map.of("name", repository, "online", true, "storage", Map.of(
            "blobStoreName", "default", "strictContentTypeValidation", true, "writePolicy", "ALLOW")))));
    try {
      assert2xx("create migration target", adminRequest(target, "/internal/repositories", "POST",
          MAPPER.writeValueAsBytes(Map.of("name", repository, "recipe", "npm-hosted", "online", true,
              "blobStoreName", "default", "hosted", Map.of("writePolicy", "ALLOW")))));
      assert2xx("create migration group", adminRequest(target, "/internal/repositories", "POST",
          MAPPER.writeValueAsBytes(Map.of("name", group.repository(), "recipe", "npm-group", "online", true,
              "blobStoreName", "default", "group", Map.of("memberNames", List.of(repository))))));
      for (int i = 0; i < 123; i++) {
        NpmFixture fixture = NpmFixture.create(packageName, "1.0." + i);
        assert2xx("publish source version", putJson(source, packageName, fixture.publishJson()));
      }
      migrateNpmRepository(source, target, null);
      assertMigratedNpmMetadata(source, target, group, packageName, 123);
      // The previous reads warm both hosted metadata and the persisted group packument.
      NpmFixture added = NpmFixture.create(packageName, "1.1.0");
      assert2xx("publish after first migration", putJson(source, packageName, added.publishJson()));
      migrateNpmRepository(source, target, null);
      assertMigratedNpmMetadata(source, target, group, packageName, 124);
      String since = Instant.now().minusSeconds(5).toString();
      added = NpmFixture.create(packageName, "1.2.0");
      assert2xx("publish before incremental migration", putJson(source, packageName, added.publishJson()));
      migrateNpmRepository(source, target, since);
      assertMigratedNpmMetadata(source, target, group, packageName, 125);
      assertArrayEquals(added.tarball(), get(target,
          tarballPath(target, getJson(target, packageName), added.version())).body());
      // Tag-only changes must refresh metadata too, without reimporting immutable tarballs.
      assert2xx("add source tag", putJson(source, distTagPath(packageName, "beta"),
          MAPPER.writeValueAsBytes("1.1.0")));
      migrateNpmRepository(source, target, null);
      assertMigratedNpmMetadata(source, target, group, packageName, 125);
      assertOverlappingNpmMigrationsRefetchStaleResponse(source, target, group, packageName);
      if (npmAvailable()) {
        Path npmrc = tempDir.resolve(".npmrc");
        writeNpmConfig(target, npmrc);
        runProcess(List.of("npm", "pack", packageName + "@1.2.0", "--ignore-scripts",
            "--userconfig", npmrc.toString(), "--cache", tempDir.resolve("cache").toString()),
            tempDir, Duration.ofMinutes(2));
      }
    } finally {
      adminRequest(target, "/service/rest/v1/repositories/" + group.repository(), "DELETE", null);
      adminRequest(target, "/service/rest/v1/repositories/" + repository, "DELETE", null);
      adminRequest(source, "/service/rest/v1/repositories/" + repository, "DELETE", null);
    }
  }

  private static void assertMigratedNpmMetadata(
      Endpoint source, Endpoint target, Endpoint group, String packageName, int count) throws Exception {
    var reference = MAPPER.readTree(get(source, packageName).body());
    assertEquals(count, reference.path("versions").size());
    for (Endpoint endpoint : List.of(target, group)) {
      for (String accept : List.of("application/json", "application/vnd.npm.install-v1+json")) {
        Exchange response = send(endpoint.request(packageName).header("Accept", accept).GET());
        assertEquals(200, response.status());
        var actual = MAPPER.readTree(response.body());
        assertEquals(count, actual.path("versions").size(), endpoint.repository() + " " + accept);
        assertEquals(reference.path("dist-tags"), actual.path("dist-tags"));
        for (var versions = reference.path("versions").fieldNames(); versions.hasNext();) {
          String version = versions.next();
          assertTrue(actual.path("versions").has(version), "Missing " + version);
          assertEquals(reference.path("versions").path(version).path("dist").path("shasum"),
              actual.path("versions").path(version).path("dist").path("shasum"));
        }
      }
    }
  }

  private static void migrateNpmRepository(Endpoint source, Endpoint target, String since) throws Exception {
    migrateNpmRepository(source, target, since,
        setting("compat.npm.migration.sourceUrl", "NPM_MIGRATION_SOURCE_URL")
            .orElse(source.baseUrl().orElseThrow()));
  }

  private static void migrateNpmRepository(
      Endpoint source, Endpoint target, String since, String sourceUrl) throws Exception {
    Map<String, Object> request = new LinkedHashMap<>(Map.of(
        "sourceBaseUrl", sourceUrl,
        "sourceUsername", source.username().orElseThrow(), "sourcePassword", source.password().orElseThrow(),
        "repositories", List.of(source.repository()), "pageSize", 100, "concurrency", 8,
        "checksumValidation", true));
    if (since != null) request.put("metadataSince", since);
    Exchange started = adminRequest(target, "/internal/migration/nexus/repository-data/start", "POST",
        MAPPER.writeValueAsBytes(request));
    assert2xx("start npm migration", started);
    long jobId = MAPPER.readTree(started.body()).path("jobId").asLong();
    assertTrue(jobId > 0);
    String jobPath = "/internal/migration/nexus/repository-data/jobs/" + jobId;
    awaitNpmMigration(target, jobPath, false);
    assert2xx("start package migration", adminRequest(target, jobPath + "/packages/start", "POST", null));
    awaitNpmMigration(target, jobPath, true);
  }

  private static void assertOverlappingNpmMigrationsRefetchStaleResponse(
      Endpoint source, Endpoint target, Endpoint group, String packageName) throws Exception {
    var captured = new java.util.concurrent.CountDownLatch(1);
    var release = new java.util.concurrent.CountDownLatch(1);
    var downloads = new java.util.concurrent.atomic.AtomicInteger();
    var relay = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("0.0.0.0", 0), 0);
    try (ExecutorService handlers = Executors.newCachedThreadPool();
         ExecutorService migration = Executors.newSingleThreadExecutor()) {
      relay.setExecutor(handlers);
      relay.createContext("/", exchange -> {
        try {
          var request = HttpRequest.newBuilder(URI.create(source.baseUrl().orElseThrow()
              + exchange.getRequestURI())).timeout(Duration.ofSeconds(30)).method(exchange.getRequestMethod(),
                  HttpRequest.BodyPublishers.ofByteArray(exchange.getRequestBody().readAllBytes()));
          for (String header : List.of("Authorization", "Content-Type", "Accept")) {
            String value = exchange.getRequestHeaders().getFirst(header);
            if (value != null) request.header(header, value);
          }
          var response = HTTP.send(request.build(), HttpResponse.BodyHandlers.ofByteArray());
          response.headers().firstValue("Content-Type")
              .ifPresent(value -> exchange.getResponseHeaders().set("Content-Type", value));
          byte[] body = response.body();
          exchange.sendResponseHeaders(response.statusCode(), body.length == 0 ? -1 : body.length);
          if (exchange.getRequestMethod().equals("GET") && exchange.getRequestURI().getPath()
              .equals("/repository/" + source.repository() + "/" + packageName)
              && downloads.incrementAndGet() == 1) {
            // Capture the OLD response before another job imports a newly published version.
            captured.countDown();
            if (!release.await(90, TimeUnit.SECONDS)) throw new IOException("Stale response was not released");
          }
          exchange.getResponseBody().write(body);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
        } finally {
          exchange.close();
        }
      });
      relay.start();
      String host = setting("compat.npm.upstreamHost", "NPM_COMPAT_UPSTREAM_HOST").orElse("host.docker.internal");
      String relayUrl = "http://" + host + ":" + relay.getAddress().getPort();
      Future<?> older = migration.submit(() -> {
        migrateNpmRepository(source, target, null, relayUrl);
        return null;
      });
      try {
        assertTrue(captured.await(60, TimeUnit.SECONDS), "older job must capture its source packument");
        NpmFixture added = NpmFixture.create(packageName, "1.3.0");
        assert2xx("publish while older response is held", putJson(source, packageName, added.publishJson()));
        Endpoint newerTarget = setting("compat.npm.migration.secondaryUrl", "KKREPO_MIGRATION_SECONDARY_URL")
            .map(url -> new Endpoint(target.name(), Optional.of(stripTrailingSlash(url)), target.repository(),
                target.username(), target.password())).orElse(target);
        migrateNpmRepository(source, newerTarget, null);
        // Sibling replicas observe committed watermarks on their bounded polling interval.
        long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (true) {
          try {
            assertMigratedNpmMetadata(source, target, group, packageName, 126);
            break;
          } catch (AssertionError stale) {
            if (System.nanoTime() >= deadline) throw stale;
            Thread.sleep(100);
          }
        }
      } finally {
        release.countDown();
      }
      older.get(120, TimeUnit.SECONDS);
      assertTrue(downloads.get() >= 2, "stale response must trigger a fresh source GET");
      assertMigratedNpmMetadata(source, target, group, packageName, 126);
    } finally {
      release.countDown();
      relay.stop(0);
    }
  }

  private static void awaitNpmMigration(Endpoint target, String jobPath, boolean packages) throws Exception {
    long deadline = System.nanoTime() + Duration.ofMinutes(2).toNanos();
    do {
      Exchange response = adminRequest(target, jobPath, "GET", null);
      assert2xx("migration status", response);
      var status = MAPPER.readTree(response.body());
      assertEquals(0, status.path("failedAssets").asLong(), "package migration failed");
      boolean discovering = false;
      for (var item : status.path("repositoryJobs")) {
        String state = item.path("status").asText();
        assertFalse(state.equals("failed"), "metadata migration failed");
        discovering |= state.equals("pending") || state.equals("discovering");
      }
      if (packages ? "finished".equals(status.path("status").asText())
          : !discovering && status.path("discoveredAssets").asLong() > 0) return;
      Thread.sleep(250);
    } while (System.nanoTime() < deadline);
    throw new AssertionError("Timed out waiting for npm migration " + jobPath);
  }

  @Test
  void proxyDownloadsScopedTarballFromDeclaredUpstreamUrlLikeNexus() throws Exception {
    verifyScopedUpstream(null);
  }

  @Test
  void npmInstallsScopedTarballFromDeclaredUpstreamUrlLikeNexus(@TempDir Path tempDir) throws Exception {
    assumeTrue(npmAvailable(), "Requires npm client");
    verifyScopedUpstream(tempDir);
  }

  @Test
  void coldLockfileDownloadsEncodedScopedTarballWithoutPriorMetadata() throws Exception {
    verifyScopedUpstream(null, true);
  }

  @Test
  void refusedMetadataAndTarballsDoNotBlockOtherPackages() throws Exception {
    CompatConfig config = CompatConfig.load();
    assumeTrue(config.configured() && config.writeEnabled(), "Requires disposable writable repositories");
    String host = setting("compat.npm.upstreamHost", "NPM_COMPAT_UPSTREAM_HOST").orElse("host.docker.internal");
    var upstream = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("0.0.0.0", 0), 0);
    String remote = "http://" + host + ":" + upstream.getAddress().getPort() + "/";
    String tarball = "allowed/-/allowed-1.0.0.tgz";
    var refusals = new java.util.concurrent.atomic.AtomicInteger();
    upstream.createContext("/", exchange -> {
      try (exchange) {
        String pkg = exchange.getRequestURI().getPath().substring(1);
        if (pkg.equals("-/v1/search")) {
          exchange.sendResponseHeaders(403, -1);
          return;
        }
        if (pkg.equals("denied") || pkg.equals(tarball)) {
          refusals.incrementAndGet();
          exchange.getResponseHeaders().set("Retry-After", "120");
          exchange.sendResponseHeaders(403, -1);
          return;
        }
        byte[] metadata = MAPPER.writeValueAsBytes(Map.of("name", pkg, "dist-tags", Map.of("latest", "1.0.0"),
            "versions", Map.of("1.0.0", Map.of("name", pkg, "version", "1.0.0",
                "dist", Map.of("tarball", remote + pkg + "/-/" + pkg + "-1.0.0.tgz")))));
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(200, metadata.length);
        exchange.getResponseBody().write(metadata);
      }
    });
    upstream.start();
    try (var access = allowNpmFixtureHost(config.nexusHosted(), host)) {
      for (Endpoint endpoint : List.of(config.nexusHosted(), config.nexusPlusHosted())) {
        boolean nexus = endpoint.baseUrl().equals(config.nexusHosted().baseUrl());
        String name = "compat-refused-" + System.nanoTime();
        String catalog = nexus ? "/service/rest/v1/repositories" : "/internal/repositories";
        var payload = Map.of(
            "name", name, "online", true,
            "storage", Map.of("blobStoreName", "default", "strictContentTypeValidation", true),
            "proxy", Map.of("remoteUrl", remote, "contentMaxAge", 1440, "metadataMaxAge", 1440),
            "negativeCache", Map.of("enabled", true, "timeToLive", 5),
            "httpClient", Map.of("blocked", false, "autoBlock", true));
        assert2xx("create npm proxy", adminRequest(endpoint, "/service/rest/v1/repositories/npm/proxy",
            "POST", MAPPER.writeValueAsBytes(payload)));
        Endpoint proxy = endpoint.withRepository(name);
        try {
          int before = refusals.get();
          for (String path : List.of("denied", tarball)) {
            assertEquals(404, get(proxy, path).status());
            assertEquals(404, get(proxy, path).status());
          }
          assertEquals(before + 2, refusals.get(), name);
          // Older Nexus returns 502 for a denied query and newer Nexus returns 403.
          int search = get(proxy, "-/v1/search?text=demo&size=10").status();
          assertTrue(search == 502 || (nexus && search == 403), name + " search " + search);
          assertEquals("healthy", getJson(proxy, "healthy").get("name"));
        } finally {
          if (!nexus) {
            for (String path : List.of("allowed", "healthy")) {
              adminRequest(endpoint, "/internal/browse/" + name + "?path=" + path + "&source=" + name, "DELETE", null);
            }
          }
          assertEquals(204, adminRequest(endpoint, catalog + "/" + name, "DELETE", null).status());
        }
      }
    } finally {
      upstream.stop(0);
    }
  }

  @Test
  @SuppressWarnings("unchecked")
  void mixedTarballPathsInstallFromAuthenticatedPackumentAndRemainCached(@TempDir Path tempDir) throws Exception {
    CompatConfig config = CompatConfig.load();
    assumeTrue(config.configured() && config.writeEnabled() && npmAvailable(), "Requires Nexus, kkRepo, and npm");
    String host = setting("compat.npm.upstreamHost", "NPM_COMPAT_UPSTREAM_HOST").orElse("host.docker.internal");
    String packageName = "@compat/mixed-" + System.nanoTime();
    List<NpmFixture> fixtures = List.of(NpmFixture.create(packageName, "1.0.0"),
        NpmFixture.create(packageName, "1.1.0"));
    String basename = packageName.substring(packageName.indexOf('/') + 1);
    Map<String, byte[]> tarballs = Map.of(
        packageName + "/-/" + basename + "-1.0.0.tgz", fixtures.get(0).tarball(),
        packageName + "/-/" + packageName + "-1.1.0.tgz", fixtures.get(1).tarball());
    var online = new java.util.concurrent.atomic.AtomicBoolean(true);
    var upstreamRequests = new java.util.concurrent.atomic.AtomicInteger();
    var upstream = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("0.0.0.0", 0), 0);
    String remote = "http://" + host + ":" + upstream.getAddress().getPort() + "/artgalaxy/mixed/";
    Map<String, Object> root = new LinkedHashMap<>(Map.of("name", packageName,
        "dist-tags", Map.of("latest", "1.1.0")));
    Map<String, Object> versions = new LinkedHashMap<>();
    for (NpmFixture fixture : fixtures) {
      Map<String, Object> doc = MAPPER.readValue(fixture.publishJson(), MAP_TYPE);
      Map<String, Object> version = version(doc, fixture.version());
      String suffix = fixture.version().equals("1.0.0") ? basename : packageName;
      ((Map<String, Object>) version.get("dist")).put("tarball",
          remote + packageName + "/-/" + suffix + "-" + fixture.version() + ".tgz");
      versions.put(fixture.version(), version);
    }
    root.put("versions", versions);
    byte[] metadata = MAPPER.writeValueAsBytes(root);
    String authentication = "Basic " + Base64.getEncoder().encodeToString(
        "fixture:fixture-password".getBytes(StandardCharsets.UTF_8));
    upstream.createContext("/artgalaxy/mixed/", exchange -> {
      upstreamRequests.incrementAndGet();
      if (!online.get()) {
        exchange.sendResponseHeaders(503, -1);
      } else if (!authentication.equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
        exchange.getResponseHeaders().set("WWW-Authenticate", "Basic realm=\"fixture\"");
        exchange.sendResponseHeaders(401, -1);
      } else {
        String path = exchange.getRequestURI().getPath().substring("/artgalaxy/mixed/".length());
        byte[] body = path.equals(packageName) ? metadata : tarballs.get(path);
        if (body == null) {
          exchange.sendResponseHeaders(404, -1);
        } else {
          exchange.getResponseHeaders().set("Content-Type",
              path.equals(packageName) ? "application/json" : "application/octet-stream");
          exchange.sendResponseHeaders(200, body.length);
          exchange.getResponseBody().write(body);
        }
      }
      exchange.close();
    });
    upstream.start();
    try (var access = allowNpmFixtureHost(config.nexusHosted(), host)) {
      for (Endpoint endpoint : List.of(config.nexusHosted(), config.nexusPlusHosted())) {
        boolean nexus = endpoint.baseUrl().equals(config.nexusHosted().baseUrl());
        online.set(true);
        String name = "compat-mixed-" + System.nanoTime();
        Map<String, Object> payload = new LinkedHashMap<>(Map.of("name", name, "online", true));
        if (nexus) {
          payload.put("proxy", Map.of("remoteUrl", remote, "contentMaxAge", 1440, "metadataMaxAge", 1440));
          payload.put("storage", Map.of("blobStoreName", "default", "strictContentTypeValidation", false));
          payload.put("negativeCache", Map.of("enabled", false, "timeToLive", 1));
          payload.put("httpClient", Map.of("blocked", false, "autoBlock", false,
              "authentication", Map.of("type", "username", "username", "fixture", "password", "fixture-password")));
        } else {
          payload.put("recipe", "npm-proxy");
          payload.put("blobStoreName", "default");
          payload.put("proxy", Map.of("remoteUrl", remote, "autoBlock", false,
              "contentMaxAgeMinutes", 1440, "metadataMaxAgeMinutes", 1440,
              "remoteUsername", "fixture", "remotePassword", "fixture-password"));
        }
        String catalog = nexus ? "/service/rest/v1/repositories" : "/internal/repositories";
        assert2xx("create authenticated mixed proxy", adminRequest(endpoint,
            catalog + (nexus ? "/npm/proxy" : ""), "POST", MAPPER.writeValueAsBytes(payload)));
        Endpoint proxy = endpoint.withRepository(name);
        try {
          // The first real install starts with an empty proxy: no preparatory packument GET.
          for (NpmFixture fixture : fixtures) {
            Path project = Files.createDirectories(tempDir.resolve(name + "-" + fixture.version()));
            Path npmrc = project.resolve(".npmrc");
            writeNpmConfig(proxy, npmrc);
            Files.writeString(project.resolve("package.json"), "{\"name\":\"mixed-proxy-test\",\"version\":\"1.0.0\"}");
            runProcess(List.of("npm", "install", packageName + "@" + fixture.version(),
                "--userconfig", npmrc.toString(), "--cache", project.resolve("cache").toString(),
                "--ignore-scripts", "--no-audit", "--no-fund"), project, Duration.ofMinutes(2));
            assertEquals(fixture.version(), MAPPER.readTree(project.resolve("node_modules")
                .resolve(packageName).resolve("package.json").toFile()).path("version").asText());
          }
          for (String separator : List.of("%2f", "%2F", "/")) {
            for (String accept : List.of("application/json", "application/vnd.npm.install-v1+json")) {
              Exchange packument = send(proxy.request(packageName.replace("/", separator)).header("Accept", accept).GET());
              assertEquals(200, packument.status(), endpoint.name() + " packument " + separator + " " + accept);
              assertEquals(Set.of("1.0.0", "1.1.0"), versions(MAPPER.readValue(packument.body(), MAP_TYPE)).keySet());
            }
          }
          Map<String, Object> projected = getJson(proxy, packageName.replace("/", "%2f"));
          Map<String, byte[]> servedTarballs = new LinkedHashMap<>();
          for (NpmFixture fixture : fixtures) {
            servedTarballs.put(tarballPath(proxy, projected, fixture.version()), fixture.tarball());
          }
          // Nexus advertises basename URLs; kkRepo preserves both complete declared identities.
          if (!nexus) assertEquals(tarballs.keySet(), servedTarballs.keySet());
          for (var tarball : servedTarballs.entrySet()) {
            Exchange download = get(proxy, tarball.getKey());
            assertEquals(200, download.status(), endpoint.name() + " " + tarball.getKey());
            assertArrayEquals(tarball.getValue(), download.body());
          }
          online.set(false);
          int requestsBefore = upstreamRequests.get();
          for (var tarball : servedTarballs.entrySet()) {
            Exchange cached = get(proxy, tarball.getKey());
            assertEquals(200, cached.status(), endpoint.name() + " cached " + tarball.getKey());
            assertArrayEquals(tarball.getValue(), cached.body());
          }
          assertEquals(requestsBefore, upstreamRequests.get(), "fresh tarballs must be served from persisted cache");
          if (!nexus) {
            Exchange indexed = adminRequest(endpoint,
                "/service/rest/v1/search/assets?repository=" + name, "GET", null);
            assertEquals(200, indexed.status());
            Set<String> persistedPaths = new LinkedHashSet<>();
            for (var asset : MAPPER.readTree(indexed.body()).path("items")) {
              persistedPaths.add(asset.path("path").asText());
            }
            assertTrue(persistedPaths.containsAll(tarballs.keySet()), "both tarball identities must be indexed");
            Exchange listing = send(proxy.internalBrowseRequest(packageName).GET());
            assertEquals(200, listing.status());
            String scopeDirectory = packageName + "/-/@compat";
            boolean visibleScope = false;
            for (var entry : MAPPER.readTree(listing.body()).path("entries")) {
              if (scopeDirectory.equals(entry.path("path").asText())) visibleScope = true;
            }
            assertTrue(visibleScope, "persisted scoped tarballs must remain navigable from the package browse view");
            Exchange scopedListing = send(proxy.internalBrowseRequest(scopeDirectory).GET());
            assertEquals(200, scopedListing.status());
            var scopedEntries = MAPPER.readTree(scopedListing.body()).path("entries");
            assertEquals(1, scopedEntries.size());
            assertEquals(packageName + "/-/" + packageName + "-1.1.0.tgz",
                scopedEntries.get(0).path("path").asText());
          }
        } finally {
          if (!nexus) adminRequest(endpoint, "/internal/browse/" + name + "?path="
              + URLEncoder.encode(packageName, StandardCharsets.UTF_8) + "&source=" + name, "DELETE", null);
          assertEquals(204, adminRequest(endpoint, catalog + "/" + name, "DELETE", null).status());
        }
      }
    } finally {
      upstream.stop(0);
    }
  }

  @Test
  void nestedTarballUrlsRemainRoutableWithoutPriorMetadata() throws Exception {
    verifyScopedUpstream(null, true, "signed/");
    verifyScopedUpstream(null, true, "signed/-/");
    verifyScopedUpstream(null, true, "@cdn/");
  }

  @Test
  void revisionLikeTarballSubdirectoriesRemainRoutable() throws Exception {
    verifyScopedUpstream(null, true, "signed/-rev/");
  }

  @Test
  void hostedAllowOnceRejectsStaleRepublishWithoutChangingTarballOrMetadata() throws Exception {
    CompatConfig config = CompatConfig.load();
    assumeTrue(config.configured() && config.writeEnabled(), "Requires disposable Nexus and kkRepo instances");
    NpmFixture fixture = NpmFixture.create("compat-immutable-" + System.nanoTime(), "1.0.0");
    for (Endpoint endpoint : List.of(config.nexusHosted(), config.nexusPlusHosted())) {
      boolean nexus = endpoint.baseUrl().equals(config.nexusHosted().baseUrl());
      String name = "compat-immutable-" + System.nanoTime();
      Map<String, Object> payload = new LinkedHashMap<>(Map.of("name", name, "online", true));
      if (nexus) {
        payload.put("storage", Map.of("blobStoreName", "default", "strictContentTypeValidation", false,
            "writePolicy", "ALLOW_ONCE"));
      } else {
        payload.put("recipe", "npm-hosted");
        payload.put("blobStoreName", "default");
        payload.put("hosted", Map.of("writePolicy", "ALLOW_ONCE"));
      }
      String catalog = nexus ? "/service/rest/v1/repositories" : "/internal/repositories";
      assert2xx("create immutable hosted repository", adminRequest(endpoint,
          catalog + (nexus ? "/npm/hosted" : ""), "POST", MAPPER.writeValueAsBytes(payload)));
      Endpoint hosted = endpoint.withRepository(name);
      try (AutoCloseable cleanup = () -> {
        if (!nexus) {
          assert2xx("empty immutable hosted fixture", adminRequest(endpoint, "/internal/browse/" + name + "?path="
              + URLEncoder.encode(fixture.packageName(), StandardCharsets.UTF_8) + "&source=" + name, "DELETE", null));
        }
        assert2xx("delete immutable hosted fixture", adminRequest(endpoint, catalog + "/" + name, "DELETE", null));
      }) {
        assertEquals(404, get(hosted, fixture.packageName()).status());
        assert2xx("first publish", putJson(hosted, fixture.packageName(), fixture.publishJson()));
        Map<String, Object> before = getJson(hosted, fixture.packageName());
        String path = tarballPath(hosted, before, fixture.version());
        Map<String, Object> replacement = MAPPER.readValue(fixture.publishJson(), MAP_TYPE);
        replacement.put("description", "losing publisher must not replace metadata");
        byte[] changedTarball = tarGz("package/package.json", ("{\"name\":\"" + fixture.packageName()
            + "\",\"version\":\"1.0.0\",\"description\":\"replacement\"}").getBytes(StandardCharsets.UTF_8));
        Map<String, Object> changedVersion = version(replacement, fixture.version());
        changedVersion.put("description", "replacement");
        @SuppressWarnings("unchecked")
        Map<String, Object> changedDist = (Map<String, Object>) changedVersion.get("dist");
        changedDist.put("shasum", hex(MessageDigest.getInstance("SHA-1").digest(changedTarball)));
        changedDist.put("integrity", "sha512-" + Base64.getEncoder().encodeToString(
            MessageDigest.getInstance("SHA-512").digest(changedTarball)));
        replacement.put("_attachments", Map.of(fixture.packageName() + "-1.0.0.tgz", Map.of(
            "content_type", "application/octet-stream",
            "data", Base64.getEncoder().encodeToString(changedTarball), "length", changedTarball.length)));
        Exchange rejected = putJson(hosted, fixture.packageName(), MAPPER.writeValueAsBytes(replacement));
        assertTrue(rejected.status() >= 400 && rejected.status() < 500,
            endpoint.name() + " stale publisher should receive a client write-policy error");
        assertArrayEquals(fixture.tarball(), get(hosted, path).body());
        assertEquals(before, getJson(hosted, fixture.packageName()));
        NpmFixture next = NpmFixture.create(fixture.packageName(), "1.1.0");
        assert2xx("add another immutable version", putJson(hosted, next.packageName(), next.publishJson()));
        assertArrayEquals(fixture.tarball(), get(hosted, path).body());
        assertTrue(getJson(hosted, fixture.packageName()).toString().contains("1.1.0"));
      }
    }
  }

  @Test
  @SuppressWarnings("unchecked")
  void hostedNestedPublishMetadataUsesStoredAttachmentPath() throws Exception {
    CompatConfig config = CompatConfig.load();
    assumeTrue(config.configured() && config.writeEnabled(), "Requires disposable Nexus and kkRepo instances");
    NpmFixture fixture = NpmFixture.create("@compat/hosted-" + System.nanoTime(), "1.0.0");
    Map<String, Object> publish = MAPPER.readValue(fixture.publishJson(), MAP_TYPE);
    ((Map<String, Object>) version(publish, fixture.version()).get("dist")).put("tarball",
        "https://upstream.example/download/-/" + fixture.packageName() + "-1.0.0.tgz");
    for (Endpoint endpoint : List.of(config.nexusHosted(), config.nexusPlusHosted())) {
      boolean nexus = endpoint.baseUrl().equals(config.nexusHosted().baseUrl());
      String name = "compat-hosted-path-" + System.nanoTime();
      Map<String, Object> payload = new LinkedHashMap<>(Map.of("name", name, "online", true));
      if (nexus) {
        payload.put("storage", Map.of("blobStoreName", "default", "strictContentTypeValidation", false,
            "writePolicy", "ALLOW"));
      } else {
        payload.put("recipe", "npm-hosted");
        payload.put("blobStoreName", "default");
        payload.put("hosted", Map.of("writePolicy", "ALLOW"));
      }
      String catalog = nexus ? "/service/rest/v1/repositories" : "/internal/repositories";
      Exchange created = adminRequest(endpoint,
          catalog + (nexus ? "/npm/hosted" : ""), "POST", MAPPER.writeValueAsBytes(payload));
      assert2xx(endpoint.name() + " create hosted path fixture: " + new String(created.body(), StandardCharsets.UTF_8), created);
      Endpoint hosted = endpoint.withRepository(name);
      try {
        assert2xx("publish nested metadata", putJson(hosted, fixture.packageName(), MAPPER.writeValueAsBytes(publish)));
        Map<String, Object> rewritten = getJson(hosted, fixture.packageName().replace("/", "%2f"));
        String path = tarballPath(hosted, rewritten, fixture.version());
        assertEquals(fixture.packageName() + "/-/"
            + fixture.packageName().substring(fixture.packageName().indexOf('/') + 1) + "-1.0.0.tgz", path);
        Exchange download = get(hosted, path);
        assertEquals(200, download.status());
        assertArrayEquals(fixture.tarball(), download.body());
        assertEquals(200, head(hosted, path).status());
        String groupName = name + "-group";
        Map<String, Object> groupPayload = new LinkedHashMap<>(Map.of(
            "name", groupName, "online", true, "group", Map.of("memberNames", List.of(name))));
        if (nexus) {
          groupPayload.put("storage", Map.of("blobStoreName", "default", "strictContentTypeValidation", false));
        } else {
          groupPayload.put("recipe", "npm-group");
          groupPayload.put("blobStoreName", "default");
        }
        assert2xx("create hosted group path fixture", adminRequest(endpoint,
            catalog + (nexus ? "/npm/group" : ""), "POST", MAPPER.writeValueAsBytes(groupPayload)));
        Endpoint group = endpoint.withRepository(groupName);
        try {
          String packagePath = fixture.packageName().replace("/", "%2f");
          for (String accept : List.of("application/json", "application/vnd.npm.install-v1+json")) {
            Exchange fresh = send(group.request(packagePath).header("Accept", accept).GET());
            Exchange cached = send(group.request(packagePath).header("Accept", accept).GET());
            assertEquals(200, fresh.status());
            assertEquals(fresh.status(), cached.status());
            assertEquals(fresh.contentType(), cached.contentType());
            Map<String, Object> cachedRoot = MAPPER.readValue(cached.body(), MAP_TYPE);
            if (nexus) {
              Map<String, Object> freshRoot = MAPPER.readValue(fresh.body(), MAP_TYPE);
              if ("application/json".equals(accept)) {
                // Nexus 3.94 emits the hosted _id on the first full group read only.
                freshRoot.remove("_id");
                cachedRoot.remove("_id");
              }
              assertEquals(freshRoot, cachedRoot, "Nexus cached group metadata changed for " + accept);
            } else {
              assertArrayEquals(fresh.body(), cached.body(), "kkRepo cached group metadata changed for " + accept);
            }
            String groupPath = tarballPath(group, cachedRoot, fixture.version());
            assertEquals(path, groupPath, "cached group metadata must retain the attachment path");
            Exchange groupDownload = get(group, groupPath);
            assertEquals(200, groupDownload.status());
            assertArrayEquals(fixture.tarball(), groupDownload.body());
          }
        } finally {
          assertEquals(204, adminRequest(endpoint, catalog + "/" + groupName, "DELETE", null).status());
        }
      } finally {
        if (!nexus) adminRequest(endpoint, "/internal/browse/" + name + "?path="
            + URLEncoder.encode(fixture.packageName(), StandardCharsets.UTF_8) + "&source=" + name, "DELETE", null);
        assertEquals(204, adminRequest(endpoint, catalog + "/" + name, "DELETE", null).status());
      }
    }
  }

  private void verifyScopedUpstream(Path installRoot) throws Exception {
    verifyScopedUpstream(installRoot, false);
  }

  @SuppressWarnings("unchecked")
  private void verifyScopedUpstream(Path installRoot, boolean coldLockfile) throws Exception {
    verifyScopedUpstream(installRoot, coldLockfile, "");
  }

  @SuppressWarnings("unchecked")
  private void verifyScopedUpstream(Path installRoot, boolean coldLockfile, String prefix) throws Exception {
    CompatConfig config = CompatConfig.load();
    assumeTrue(config.configured() && config.writeEnabled(), "Requires disposable Nexus and kkRepo instances");
    String host = setting("compat.npm.upstreamHost", "NPM_COMPAT_UPSTREAM_HOST").orElse("host.docker.internal");
    NpmFixture fixture = NpmFixture.create("@compat/scoped-" + System.nanoTime(), "0.1.1-beta.1");
    String tarballPath = fixture.packageName() + "/-/" + fixture.packageName() + "-" + fixture.version() + ".tgz";
    String encodedName = (prefix.isEmpty() ? fixture.packageName().replace("/", "%2F")
        : prefix + fixture.packageName().substring(fixture.packageName().indexOf('/') + 1))
        + "-" + fixture.version() + ".tgz";
    String advertisedPath = coldLockfile ? "downloads/" + fixture.packageName() + "/-/" + encodedName : tarballPath;
    var upstream = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("0.0.0.0", 0), 0);
    String remote = "http://" + host + ":" + upstream.getAddress().getPort() + "/artgalaxy/test/";
    Map<String, Object> root = MAPPER.readValue(fixture.publishJson(), MAP_TYPE);
    root.remove("_attachments");
    ((Map<String, Object>) version(root, fixture.version()).get("dist")).put("tarball", remote + advertisedPath + (coldLockfile ? "?token=signed" : ""));
    byte[] metadata = MAPPER.writeValueAsBytes(root);
    upstream.createContext("/artgalaxy/test/", exchange -> {
      String path = exchange.getRequestURI().getPath().substring("/artgalaxy/test/".length());
      String rawPath = exchange.getRequestURI().getRawPath().substring("/artgalaxy/test/".length());
      boolean correctTarball = coldLockfile
          ? rawPath.equals(advertisedPath) && "token=signed".equals(exchange.getRequestURI().getRawQuery())
          : path.equals(tarballPath);
      byte[] body = path.equals(fixture.packageName()) ? metadata : correctTarball ? fixture.tarball() : null;
      if (body == null) { exchange.sendResponseHeaders(404, -1); }
      else {
        exchange.getResponseHeaders().set("Content-Type", path.endsWith(".tgz") ? "application/octet-stream" : "application/json");
        exchange.sendResponseHeaders(200, body.length);
        exchange.getResponseBody().write(body);
      }
      exchange.close();
    });
    upstream.start();
    try (var fixtureAccess = allowNpmFixtureHost(config.nexusHosted(), host)) {
      for (Endpoint endpoint : List.of(config.nexusHosted(), config.nexusPlusHosted())) {
        boolean nexus = endpoint.baseUrl().equals(config.nexusHosted().baseUrl());
        String name = "compat-scoped-" + System.nanoTime();
        var payload = new LinkedHashMap<String, Object>();
        payload.put("name", name);
        payload.put("online", true);
        payload.put("proxy", nexus
            ? Map.of("remoteUrl", remote, "contentMaxAge", 1440, "metadataMaxAge", 1440)
            : Map.of("remoteUrl", remote, "autoBlock", false));
        if (nexus) {
          payload.put("storage", Map.of("blobStoreName", "default", "strictContentTypeValidation", false));
          payload.put("negativeCache", Map.of("enabled", false, "timeToLive", 1));
          payload.put("httpClient", Map.of("blocked", false, "autoBlock", false));
        } else {
          payload.put("recipe", "npm-proxy");
          payload.put("blobStoreName", "default");
        }
        String catalog = nexus ? "/service/rest/v1/repositories" : "/internal/repositories";
        assert2xx("create scoped proxy", adminRequest(endpoint,
            catalog + (nexus ? "/npm/proxy" : ""), "POST", MAPPER.writeValueAsBytes(payload)));
        Endpoint proxy = endpoint.withRepository(name);
        try {
          if (coldLockfile) {
            Exchange firstDownload = get(proxy, fixture.packageName() + "/-/" + encodedName);
            // Nexus 3.94 returns 404 for this custom encoded/signed URL, even after metadata.
            // kkRepo additionally supports it in direct lockfile downloads against a cold proxy.
            assertEquals(nexus ? 404 : 200, firstDownload.status(), endpoint.name() + " cold lockfile download");
            if (!nexus) assertArrayEquals(fixture.tarball(), firstDownload.body());
          }
          if (installRoot != null) {
            Path project = Files.createDirectories(installRoot.resolve(name));
            Path npmrc = project.resolve(".npmrc");
            writeNpmConfig(proxy, npmrc);
            Files.writeString(project.resolve("package.json"), "{\"name\":\"scoped-proxy-test\",\"version\":\"1.0.0\"}");
            runProcess(List.of("npm", "install", fixture.packageName() + "@" + fixture.version(),
                "--userconfig", npmrc.toString(), "--cache", project.resolve("cache").toString(),
                "--ignore-scripts", "--no-audit", "--no-fund"), project, Duration.ofMinutes(2));
            var installed = MAPPER.readTree(project.resolve("node_modules").resolve(fixture.packageName())
                .resolve("package.json").toFile());
            assertEquals(fixture.packageName(), installed.path("name").asText());
            assertEquals(fixture.version(), installed.path("version").asText());
          }
          Map<String, Object> rewritten = getJson(proxy, fixture.packageName().replace("/", "%2f"));
          Exchange result = get(proxy, tarballPath(proxy, rewritten, fixture.version()));
          int expectedStatus = nexus && coldLockfile ? 404 : 200;
          assertEquals(expectedStatus, result.status(), endpoint.name() + " declared tarball");
          if (expectedStatus == 200) assertArrayEquals(fixture.tarball(), result.body());
          assertEquals(expectedStatus, head(proxy, tarballPath(proxy, rewritten, fixture.version())).status());
          if (!nexus) {
            Exchange scopedLockfile = get(proxy, tarballPath);
            if (prefix.isEmpty()) {
              assertEquals(200, scopedLockfile.status());
              assertArrayEquals(fixture.tarball(), scopedLockfile.body(), "scoped URL from a lockfile");
            } else {
              assertEquals(404, scopedLockfile.status(), "unadvertised scoped directory must not alias the declared path");
            }
            String basename = fixture.packageName().substring(fixture.packageName().indexOf('/') + 1)
                + "-" + fixture.version() + ".tgz";
            Exchange legacyBasename = get(proxy, fixture.packageName() + "/-/" + basename);
            assertEquals(200, legacyBasename.status());
            assertArrayEquals(fixture.tarball(), legacyBasename.body(), "legacy basename-only lockfile alias");
          }
        } finally {
          if (!nexus) adminRequest(endpoint, "/internal/browse/" + name + "?path="
              + URLEncoder.encode(fixture.packageName(), StandardCharsets.UTF_8) + "&source=" + name, "DELETE", null);
          assertEquals(204, adminRequest(endpoint, catalog + "/" + name, "DELETE", null).status());
        }
      }
    } finally {
      upstream.stop(0);
    }
  }

  private static AutoCloseable allowNpmFixtureHost(Endpoint nexus, String host) throws Exception {
    String path = "/service/rest/v1/security/ssrf-protection";
    Exchange response = adminRequest(nexus, path, "GET", null);
    if (response.status() == 404) return () -> {};
    assertEquals(200, response.status());
    var config = (com.fasterxml.jackson.databind.node.ObjectNode) MAPPER.readTree(response.body());
    String field = host.matches("[0-9.]+") ? "allowedIPs" : "allowedDomains";
    var allowed = config.withArray(field);
    for (var entry : allowed) if (host.equals(entry.asText())) return () -> {};
    allowed.add(host);
    assertEquals(200, adminRequest(nexus, path, "PUT", MAPPER.writeValueAsBytes(config)).status());
    return () -> {
      Exchange latest = adminRequest(nexus, path, "GET", null);
      assertEquals(200, latest.status());
      var restored = (com.fasterxml.jackson.databind.node.ObjectNode) MAPPER.readTree(latest.body());
      var entries = restored.withArray(field);
      for (int i = entries.size() - 1; i >= 0; i--) if (host.equals(entries.get(i).asText())) entries.remove(i);
      assertEquals(200, adminRequest(nexus, path, "PUT", MAPPER.writeValueAsBytes(restored)).status());
    };
  }

  private static Exchange adminRequest(Endpoint endpoint, String path, String method, byte[] body) throws Exception {
    var builder = HttpRequest.newBuilder(URI.create(endpoint.baseUrl().orElseThrow() + path))
        .header("Content-Type", "application/json");
    endpoint.addAuth(builder);
    return send(builder.method(method, body == null ? HttpRequest.BodyPublishers.noBody()
        : HttpRequest.BodyPublishers.ofByteArray(body)));
  }

  @Test
  void hostedPublishTarballAndDistTagsMatchNexusWhenConfigured() throws Exception {
    CompatConfig config = CompatConfig.load();
    assumeTrue(config.configured(),
        "Set NEXUS_COMPAT_BASE_URL and KKREPO_COMPAT_BASE_URL to run npm compatibility");
    assumeTrue(config.writeEnabled(),
        "Set COMPAT_WRITE_ENABLED=true to run npm write/delete compatibility against disposable repos");

    NpmFixture fixture = NpmFixture.create();
    Endpoint nexus = config.nexusHosted();
    Endpoint nexusPlus = config.nexusPlusHosted();
    try {
      Exchange referencePut = putJson(nexus, fixture.packageName(), fixture.publishJson());
      Exchange candidatePut = putJson(nexusPlus, fixture.packageName(), fixture.publishJson());
      assert2xx("Nexus npm publish", referencePut);
      assert2xx("kkrepo npm publish", candidatePut);

      Map<String, Object> referencePackage = getJson(nexus, fixture.packageName());
      Map<String, Object> candidatePackage = getJson(nexusPlus, fixture.packageName());
      assertPackageShape(fixture, referencePackage);
      assertPackageShape(fixture, candidatePackage);

      Exchange referenceTarball = get(nexus, tarballPath(nexus, referencePackage, fixture.version()));
      Exchange candidateTarball = get(nexusPlus, tarballPath(nexusPlus, candidatePackage, fixture.version()));
      assertEquals(referenceTarball.status(), candidateTarball.status(), "tarball status");
      assertContentTypeMatches(referenceTarball, candidateTarball, "tarball content type");
      assertArrayEquals(referenceTarball.body(), candidateTarball.body(), "tarball body");
      assertArrayEquals(fixture.tarball(), candidateTarball.body(), "published tarball bytes");

      Exchange candidateHead = head(nexusPlus, tarballPath(nexusPlus, candidatePackage, fixture.version()));
      assertEquals(referenceTarball.status(), candidateHead.status(), "candidate HEAD tarball status");
      assertEquals(normalizedContentType(referenceTarball), normalizedContentType(candidateHead),
          "candidate HEAD tarball content type");

      assertDistTags(nexus, nexusPlus, fixture);
      assertSearchContains(nexus, fixture.packageName());
      assertSearchContains(nexusPlus, fixture.packageName());
    } finally {
      delete(nexus, fixture.packageName());
      delete(nexusPlus, fixture.packageName());
    }
  }

  @Test
  void hostedLargePublishWithRealNpmClientMatchesNexusWhenConfigured(@TempDir Path tempDir)
      throws Exception {
    CompatConfig config = CompatConfig.load();
    assumeTrue(config.configured(),
        "Set NEXUS_COMPAT_BASE_URL and KKREPO_COMPAT_BASE_URL to run npm compatibility");
    assumeTrue(config.writeEnabled(),
        "Set COMPAT_WRITE_ENABLED=true to run npm write/delete compatibility against disposable repos");
    assumeTrue(npmAvailable(), "Install npm to run the large real-client publish compatibility test");

    RealNpmFixture fixture = RealNpmFixture.create(tempDir);
    Endpoint nexus = config.nexusHosted();
    Endpoint nexusPlus = config.nexusPlusHosted();
    try {
      publishWithNpm(nexus, fixture.tarball(), tempDir.resolve("nexus.npmrc"), tempDir);
      publishWithNpm(nexusPlus, fixture.tarball(), tempDir.resolve("kkrepo.npmrc"), tempDir);

      Map<String, Object> referencePackage = getJson(nexus, fixture.packageName());
      Map<String, Object> candidatePackage = getJson(nexusPlus, fixture.packageName());
      assertFalse(referencePackage.containsKey("_attachments"),
          "Nexus stored package metadata must not retain publish attachments");
      assertFalse(candidatePackage.containsKey("_attachments"),
          "kkrepo stored package metadata must not retain publish attachments");

      Map<String, Object> referenceVersion = version(referencePackage, fixture.version());
      Map<String, Object> candidateVersion = version(candidatePackage, fixture.version());
      assertPublishedDigests(fixture, referenceVersion, "Nexus");
      assertPublishedDigests(fixture, candidateVersion, "kkrepo");

      Exchange referenceTarball = get(
          nexus,
          tarballPath(nexus, referencePackage, fixture.version()));
      Exchange candidateTarball = get(
          nexusPlus,
          tarballPath(nexusPlus, candidatePackage, fixture.version()));
      assert2xx("Nexus large npm tarball", referenceTarball);
      assert2xx("kkrepo large npm tarball", candidateTarball);
      assertArrayEquals(fixture.tarballBytes(), referenceTarball.body(),
          "Nexus large published tarball bytes");
      assertArrayEquals(fixture.tarballBytes(), candidateTarball.body(),
          "kkrepo large published tarball bytes");
    } finally {
      delete(nexus, fixture.packageName());
      delete(nexusPlus, fixture.packageName());
    }
  }

  @Test
  void proxyPackageMetadataAndTarballMatchNexusWhenConfigured() throws Exception {
    CompatConfig config = CompatConfig.load();
    assumeTrue(config.configured(),
        "Set NEXUS_COMPAT_BASE_URL and KKREPO_COMPAT_BASE_URL to run npm compatibility");

    ProxyStreamingCompatibility.enable(config.nexusPlusProxy().request(""));
    assertReadRepositoryMatches(config.nexusProxy(), config.nexusPlusProxy(), config.readPackage());
  }

  @Test
  void groupPackageMetadataAndTarballMatchNexusWhenConfigured() throws Exception {
    CompatConfig config = CompatConfig.load();
    assumeTrue(config.configured(),
        "Set NEXUS_COMPAT_BASE_URL and KKREPO_COMPAT_BASE_URL to run npm compatibility");

    assertReadRepositoryMatches(config.nexusGroup(), config.nexusPlusGroup(), config.readPackage());
  }

  @Test
  void groupAuditRequestsFailLikeNexusWithoutAnAdvisorySourceWhenConfigured() throws Exception {
    CompatConfig config = CompatConfig.load();
    assumeTrue(config.configured(),
        "Set NEXUS_COMPAT_BASE_URL and KKREPO_COMPAT_BASE_URL to run npm compatibility");

    for (String route : List.of("advisories/bulk", "audits/quick", "audits")) {
      String path = "-/npm/v1/security/" + route;
      Exchange reference = postJson(config.nexusGroup(), path);
      Exchange candidate = postJson(config.nexusPlusGroup(), path);

      assertEquals(400, reference.status(), "Nexus " + route);
      assertEquals(400, candidate.status(), "kkrepo " + route);
      var error = MAPPER.readTree(candidate.body());
      assertFalse(error.path("success").asBoolean(true), route);
      assertTrue(error.path("error").asText().contains("npm audit is not supported"), route);
    }
  }

  @Test
  void whoamiMatchesNexusWhenConfigured() throws Exception {
    CompatConfig config = CompatConfig.load();
    assumeTrue(config.configured(),
        "Set NEXUS_COMPAT_BASE_URL and KKREPO_COMPAT_BASE_URL to run npm compatibility");

    assertWhoamiMatches(config.nexusHosted(), config.nexusPlusHosted());
    assertWhoamiMatches(config.nexusProxy(), config.nexusPlusProxy());
    assertWhoamiMatches(config.nexusGroup(), config.nexusPlusGroup());
  }

  @Test
  void webLoginProbeAllowsPnpmToFallBackToClassicLoginWhenConfigured() throws Exception {
    CompatConfig config = CompatConfig.load();
    assumeTrue(config.configured(),
        "Set NEXUS_COMPAT_BASE_URL and KKREPO_COMPAT_BASE_URL to run npm compatibility");

    Exchange reference = webLoginProbe(config.nexusHosted());
    Exchange candidate = webLoginProbe(config.nexusPlusHosted());

    assertEquals(400, reference.status(), "Nexus web login probe status");
    assertEquals(405, candidate.status(),
        "kkrepo must return 405 so pnpm falls back to classic login");
  }

  @Test
  void proxyConcurrentTarballFetchesDoNotReturnServerErrorsWhenConfigured() throws Exception {
    CompatConfig config = CompatConfig.load();
    assumeTrue(config.configured(),
        "Set NEXUS_COMPAT_BASE_URL and KKREPO_COMPAT_BASE_URL to run npm compatibility");

    Endpoint candidate = config.nexusPlusProxy();
    String packageName = setting("compat.npm.concurrentPackage", "COMPAT_NPM_CONCURRENT_PACKAGE")
        .orElse(config.readPackage());
    int requestCount = positiveIntSetting("compat.npm.concurrentRequests",
        "COMPAT_NPM_CONCURRENT_REQUESTS", 50);
    int concurrency = positiveIntSetting("compat.npm.concurrentThreads",
        "COMPAT_NPM_CONCURRENT_THREADS", 16);
    Map<String, Object> packageRoot = getJson(candidate, packageName);
    List<String> uniqueTarballs = tarballPaths(candidate, packageRoot, requestCount);
    assumeTrue(!uniqueTarballs.isEmpty(), "Package " + packageName + " has no tarballs to fetch");

    List<String> requests = new ArrayList<>(requestCount);
    for (int i = 0; i < requestCount; i++) {
      requests.add(uniqueTarballs.get(i % uniqueTarballs.size()));
    }

    ExecutorService executor = Executors.newFixedThreadPool(Math.min(concurrency, requests.size()));
    try {
      List<Future<Exchange>> futures = new ArrayList<>(requests.size());
      for (String tarballPath : requests) {
        futures.add(executor.submit(() -> get(candidate, tarballPath)));
      }
      for (int i = 0; i < futures.size(); i++) {
        Exchange exchange = futures.get(i).get(120, TimeUnit.SECONDS);
        assertTrue(exchange.status() < 500,
            "concurrent npm tarball fetch should not return server error for " + requests.get(i)
                + ", got " + exchange.status());
        assert2xx("concurrent npm tarball fetch " + requests.get(i), exchange);
      }
    } finally {
      executor.shutdownNow();
    }
  }

  @Test
  void hostedConcurrentPublishesDoNotReturnServerErrorsWhenConfigured() throws Exception {
    CompatConfig config = CompatConfig.load();
    assumeTrue(config.configured(),
        "Set NEXUS_COMPAT_BASE_URL and KKREPO_COMPAT_BASE_URL to run npm compatibility");
    assumeTrue(config.writeEnabled(),
        "Set COMPAT_WRITE_ENABLED=true to run npm write/delete compatibility against disposable repos");

    Endpoint candidate = config.nexusPlusHosted();
    int publishCount = positiveIntSetting("compat.npm.concurrentPublishes",
        "COMPAT_NPM_CONCURRENT_PUBLISHES", 24);
    int concurrency = positiveIntSetting("compat.npm.concurrentPublishThreads",
        "COMPAT_NPM_CONCURRENT_PUBLISH_THREADS", 12);
    long batchId = System.currentTimeMillis();
    List<NpmFixture> fixtures = new ArrayList<>(publishCount);
    for (int i = 0; i < publishCount; i++) {
      fixtures.add(NpmFixture.create(
          "kkrepo-npm-compat-publish-" + batchId + "-" + i, "1.0." + i));
    }

    ExecutorService executor = Executors.newFixedThreadPool(Math.min(concurrency, publishCount));
    try {
      List<Future<Exchange>> futures = new ArrayList<>(publishCount);
      for (NpmFixture fixture : fixtures) {
        futures.add(executor.submit(
            () -> putJson(candidate, fixture.packageName(), fixture.publishJson())));
      }
      for (int i = 0; i < futures.size(); i++) {
        Exchange exchange = futures.get(i).get(120, TimeUnit.SECONDS);
        String packageName = fixtures.get(i).packageName();
        assertTrue(exchange.status() < 500,
            "concurrent npm publish should not return server error for " + packageName
                + ", got " + exchange.status());
        assert2xx("concurrent npm publish " + packageName, exchange);
      }
    } finally {
      executor.shutdownNow();
      for (NpmFixture fixture : fixtures) {
        try {
          delete(candidate, fixture.packageName());
        } catch (Exception ignored) {
          // best-effort cleanup; the test repository is disposable
        }
      }
    }
  }

  @Test
  void repositoryRootInfoPagesMatchNexusWhenConfigured() throws Exception {
    CompatConfig config = CompatConfig.load();
    assumeTrue(config.configured(),
        "Set NEXUS_COMPAT_BASE_URL and KKREPO_COMPAT_BASE_URL to run npm compatibility");

    assertRepositoryRootInfo(config.nexusHosted(), config.nexusPlusHosted());
    assertRepositoryRootInfo(config.nexusProxy(), config.nexusPlusProxy());
    assertRepositoryRootInfo(config.nexusGroup(), config.nexusPlusGroup());
  }

  @Test
  void htmlBrowsePackageIndexHidesNpmTarballDashDirectoryWhenConfigured() throws Exception {
    CompatConfig config = CompatConfig.load();
    assumeTrue(config.configured(),
        "Set NEXUS_COMPAT_BASE_URL and KKREPO_COMPAT_BASE_URL to run npm compatibility");

    Endpoint reference = config.nexusGroup();
    Endpoint candidate = config.nexusPlusGroup();
    String packagePath = config.readPackage() + "/";
    Exchange referenceIndex = send(reference.browseRequest(packagePath).GET());
    Exchange candidateIndex = send(candidate.browseRequest(packagePath).GET());
    assertTrue(referenceIndex.status() == 200 || referenceIndex.status() == 404,
        "reference npm browse package index should be OK or hidden, got " + referenceIndex.status());
    if (referenceIndex.status() == 200) {
      assertEquals(referenceIndex.status(), candidateIndex.status(), "npm browse package index status");
    }
    assertEquals(200, candidateIndex.status(), "candidate npm browse package index should be OK");

    String candidateBody = new String(candidateIndex.body(), StandardCharsets.UTF_8);
    assertFalse(candidateBody.contains(">-/<"),
        "candidate npm package browse index should not expose the internal - directory");
    assertTrue(candidateBody.contains(".tgz"),
        "candidate npm package browse index should show tarballs directly");

    Exchange referenceDash = send(reference.browseRequest(packagePath + "-/").GET());
    Exchange candidateDash = send(candidate.browseRequest(packagePath + "-/").GET());
    assertEquals(referenceDash.status(), candidateDash.status(), "npm internal dash browse status");
  }

  @Test
  void browseUiTreeHidesNpmTarballDashDirectoryWhenConfigured() throws Exception {
    CompatConfig config = CompatConfig.load();
    assumeTrue(config.configured(),
        "Set NEXUS_COMPAT_BASE_URL and KKREPO_COMPAT_BASE_URL to run npm compatibility");

    Endpoint candidate = config.nexusPlusGroup();
    Exchange candidateTree = send(candidate.internalBrowseRequest(config.readPackage()).GET());
    assert2xx("candidate npm internal browse tree", candidateTree);

    String body = new String(candidateTree.body(), StandardCharsets.UTF_8);
    assertFalse(body.contains("\"name\":\"-\""),
        "candidate npm browse tree should not expose the internal - directory: " + body);
    assertTrue(body.contains(".tgz"),
        "candidate npm browse tree should show tarballs directly: " + body);
    assertTrue(body.contains("\"downloadUrl\":\"/repository/" + candidate.repository()
            + "/" + config.readPackage() + "/-/"),
        "candidate npm browse tree should keep npm tarball download URL: " + body);
  }

  private void assertReadRepositoryMatches(Endpoint reference, Endpoint candidate, String packageName) throws Exception {
    Map<String, Object> referencePackage = getJson(reference, packageName);
    Map<String, Object> candidatePackage = getJson(candidate, packageName);
    String referenceLatest = latest(referencePackage);
    String candidateLatest = latest(candidatePackage);
    assertEquals(referencePackage.get("name"), candidatePackage.get("name"), "package name");
    assertEquals(referenceLatest, candidateLatest, "latest dist-tag");

    Exchange referenceTarball = get(reference, tarballPath(reference, referencePackage, referenceLatest));
    Exchange candidateTarball = get(candidate, tarballPath(candidate, candidatePackage, candidateLatest));
    assertEquals(referenceTarball.status(), candidateTarball.status(), "tarball status");
    assertContentTypeMatches(referenceTarball, candidateTarball, "tarball content type");
    assertArrayEquals(referenceTarball.body(), candidateTarball.body(), "tarball body");
    assertSearchContains(reference, packageName);
    assertSearchContains(candidate, packageName);
  }

  private void assertRepositoryRootInfo(Endpoint reference, Endpoint candidate) throws Exception {
    Exchange referenceRoot = get(reference, "");
    Exchange candidateRoot = get(candidate, "");
    assertEquals(referenceRoot.status(), candidateRoot.status(),
        candidate.repository() + " repository root status");
    assertEquals(200, candidateRoot.status(), candidate.repository() + " repository root should be OK");
    assertTrue(candidateRoot.contentType().orElse("").contains("text/html"),
        candidate.repository() + " repository root should be HTML");
    String referenceBody = new String(referenceRoot.body(), StandardCharsets.UTF_8);
    String candidateBody = new String(candidateRoot.body(), StandardCharsets.UTF_8);
    assertTrue(referenceBody.contains("not directly browseable"),
        reference.repository() + " Nexus repository root should explain direct browsing");
    assertTrue(candidateBody.contains("not directly browseable"),
        candidate.repository() + " repository root should explain direct browsing");
  }

  private void assertWhoamiMatches(Endpoint reference, Endpoint candidate) throws Exception {
    Exchange referenceWhoami = get(reference, "-/whoami");
    Exchange candidateWhoami = get(candidate, "-/whoami");
    assertEquals(referenceWhoami.status(), candidateWhoami.status(), candidate.repository() + " whoami status");
    assert2xx(candidate.name() + " whoami", candidateWhoami);
    Map<String, Object> referenceBody = MAPPER.readValue(referenceWhoami.body(), MAP_TYPE);
    Map<String, Object> candidateBody = MAPPER.readValue(candidateWhoami.body(), MAP_TYPE);
    assertWhoamiUsername(reference, referenceBody);
    assertWhoamiUsername(candidate, candidateBody);
  }

  private void assertWhoamiUsername(Endpoint endpoint, Map<String, Object> body) {
    assertEquals(endpoint.username().orElse("anonymous"), body.get("username"),
        endpoint.repository() + " whoami username");
  }

  private void assertDistTags(Endpoint nexus, Endpoint nexusPlus, NpmFixture fixture) throws Exception {
    Map<String, Object> referenceTags = getJson(nexus, distTagsPath(fixture.packageName()));
    Map<String, Object> candidateTags = getJson(nexusPlus, distTagsPath(fixture.packageName()));
    assertEquals(referenceTags.get("latest"), candidateTags.get("latest"), "latest dist-tag");
    assertEquals(fixture.version(), candidateTags.get("latest"), "candidate latest dist-tag");

    assert2xx("Nexus dist-tag put", putJson(nexus, distTagPath(fixture.packageName(), "beta"),
        MAPPER.writeValueAsBytes(fixture.version())));
    assert2xx("kkrepo dist-tag put", putJson(nexusPlus, distTagPath(fixture.packageName(), "beta"),
        MAPPER.writeValueAsBytes(fixture.version())));

    Map<String, Object> candidateAfterPut = getJson(nexusPlus, distTagsPath(fixture.packageName()));
    assertEquals(fixture.version(), candidateAfterPut.get("beta"), "candidate beta dist-tag");

    delete(nexus, distTagPath(fixture.packageName(), "beta"));
    delete(nexusPlus, distTagPath(fixture.packageName(), "beta"));
    Map<String, Object> candidateAfterDelete = getJson(nexusPlus, distTagsPath(fixture.packageName()));
    assertFalse(candidateAfterDelete.containsKey("beta"), "candidate beta dist-tag removed");
  }

  private static void assertPackageShape(NpmFixture fixture, Map<String, Object> doc) {
    assertEquals(fixture.packageName(), doc.get("name"));
    assertEquals(fixture.version(), latest(doc));
    assertTrue(versions(doc).containsKey(fixture.version()));
    assertTrue(doc.containsKey("_rev"), "Nexus-compatible package root revision");
  }

  private static Exchange putJson(Endpoint endpoint, String path, byte[] body) throws Exception {
    return send(endpoint.request(path)
        .timeout(Duration.ofSeconds(60))
        .header("Content-Type", "application/json")
        .PUT(HttpRequest.BodyPublishers.ofByteArray(body)));
  }

  private static Exchange webLoginProbe(Endpoint endpoint) throws Exception {
    return send(HttpRequest.newBuilder(URI.create(endpoint.repositoryUrl() + "-/v1/login"))
        .timeout(Duration.ofSeconds(60))
        .header("Content-Type", "application/json")
        .header("Accept", "application/json")
        .header("npm-auth-type", "web")
        .POST(HttpRequest.BodyPublishers.ofString("{}")));
  }

  private static Exchange postJson(Endpoint endpoint, String path) throws Exception {
    return send(endpoint.request(path)
        .header("Content-Type", "application/json")
        .POST(HttpRequest.BodyPublishers.ofString("{}")));
  }

  private static Exchange get(Endpoint endpoint, String path) throws Exception {
    return send(endpoint.request(path).GET());
  }

  private static Exchange head(Endpoint endpoint, String path) throws Exception {
    return send(endpoint.request(path).method("HEAD", HttpRequest.BodyPublishers.noBody()));
  }

  private static void delete(Endpoint endpoint, String path) throws Exception {
    send(endpoint.request(path).DELETE());
  }

  private static Map<String, Object> getJson(Endpoint endpoint, String path) throws Exception {
    Exchange exchange = get(endpoint, path);
    assert2xx(endpoint.name() + " GET " + path, exchange);
    return MAPPER.readValue(exchange.body(), MAP_TYPE);
  }

  private static Exchange send(HttpRequest.Builder builder) throws Exception {
    HttpResponse<byte[]> response = HTTP.send(
        builder.header("User-Agent", "kkrepo-npm-compat-test/1").build(),
        HttpResponse.BodyHandlers.ofByteArray());
    return new Exchange(response.statusCode(), response.body(),
        response.headers().firstValue("content-length"),
        response.headers().firstValue("content-type"));
  }

  private static void assert2xx(String label, Exchange exchange) {
    assertTrue(exchange.status() >= 200 && exchange.status() < 300,
        label + " expected 2xx but got " + exchange.status());
  }

  private static void assertContentTypeMatches(Exchange reference, Exchange candidate, String label) {
    assertEquals(normalizedContentType(reference), normalizedContentType(candidate), label);
  }

  private static String normalizedContentType(Exchange exchange) {
    String type = exchange.contentType()
        .map(value -> value.split(";", 2)[0].trim().toLowerCase(Locale.ROOT))
        .orElse("");
    if ("application/x-tgz".equals(type)) {
      return "application/octet-stream";
    }
    return type;
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Object> versions(Map<String, Object> doc) {
    return (Map<String, Object>) doc.get("versions");
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Object> version(Map<String, Object> doc, String version) {
    return (Map<String, Object>) versions(doc).get(version);
  }

  @SuppressWarnings("unchecked")
  private static String latest(Map<String, Object> doc) {
    return ((Map<String, Object>) doc.get("dist-tags")).get("latest").toString();
  }

  @SuppressWarnings("unchecked")
  private static String tarballPath(Endpoint endpoint, Map<String, Object> doc, String version) {
    Map<String, Object> versionDoc = (Map<String, Object>) versions(doc).get(version);
    Map<String, Object> dist = (Map<String, Object>) versionDoc.get("dist");
    return repositoryPathFromTarballUrl(endpoint, dist.get("tarball").toString());
  }

  @SuppressWarnings("unchecked")
  private static List<String> tarballPaths(Endpoint endpoint, Map<String, Object> doc, int maxItems) {
    Set<String> paths = new LinkedHashSet<>();
    for (Object versionRaw : versions(doc).values()) {
      if (!(versionRaw instanceof Map<?, ?> versionDoc)) {
        continue;
      }
      Object distRaw = versionDoc.get("dist");
      if (!(distRaw instanceof Map<?, ?> dist)) {
        continue;
      }
      Object tarball = dist.get("tarball");
      if (tarball != null) {
        paths.add(repositoryPathFromTarballUrl(endpoint, tarball.toString()));
      }
      if (paths.size() >= maxItems) {
        break;
      }
    }
    return new ArrayList<>(paths);
  }

  private static String repositoryPathFromTarballUrl(Endpoint endpoint, String tarball) {
    String marker = "/repository/" + endpoint.repository() + "/";
    int idx = tarball.indexOf(marker);
    if (idx >= 0) {
      return tarball.substring(idx + marker.length());
    }
    URI uri = URI.create(tarball);
    String path = uri.getPath();
    idx = path.indexOf(marker);
    return idx >= 0 ? path.substring(idx + marker.length()) : path.replaceFirst("^/", "");
  }

  private static String distTagsPath(String packageName) {
    return "-/package/" + packageName + "/dist-tags";
  }

  private static String distTagPath(String packageName, String tag) {
    return distTagsPath(packageName) + "/" + tag;
  }

  @SuppressWarnings("unchecked")
  private static void assertSearchContains(Endpoint endpoint, String packageName) throws Exception {
    Instant deadline = Instant.now().plusSeconds(15);
    AssertionError last = null;
    while (Instant.now().isBefore(deadline)) {
      Map<String, Object> search = getJson(endpoint, "-/v1/search?text=" + packageName + "&size=20");
      Object objectsRaw = search.get("objects");
      assertTrue(objectsRaw instanceof Iterable<?>, endpoint.name() + " search objects must be iterable");
      for (Object item : (Iterable<Object>) objectsRaw) {
        if (item instanceof Map<?, ?> itemMap && itemMap.get("package") instanceof Map<?, ?> packageMap
            && packageName.equals(packageMap.get("name"))) {
          return;
        }
      }
      last = new AssertionError(endpoint.name() + " npm search should contain " + packageName);
      Thread.sleep(1_000);
    }
    throw last == null
        ? new AssertionError(endpoint.name() + " npm search should contain " + packageName)
        : last;
  }

  private record Exchange(
      int status,
      byte[] body,
      Optional<String> contentLength,
      Optional<String> contentType) {}

  record NpmFixture(String packageName, String version, byte[] tarball, byte[] publishJson) {
    static NpmFixture create() throws Exception {
      long stamp = System.currentTimeMillis();
      return create("kkrepo-npm-compat-" + stamp, "1.0." + stamp);
    }

    static NpmFixture create(String packageName, String version) throws Exception {
      String tarballName = packageName + "-" + version + ".tgz";
      byte[] tarball = tarGz("package/package.json",
          ("{\"name\":\"" + packageName + "\",\"version\":\"" + version + "\"}\n")
              .getBytes(StandardCharsets.UTF_8));
      String sha1 = hex(MessageDigest.getInstance("SHA-1").digest(tarball));
      String integrity = "sha512-" + Base64.getEncoder().encodeToString(
          MessageDigest.getInstance("SHA-512").digest(tarball));

      Map<String, Object> root = new LinkedHashMap<>();
      root.put("_id", packageName);
      root.put("name", packageName);
      root.put("description", "kkrepo npm compatibility fixture");
      root.put("dist-tags", Map.of("latest", version));

      Map<String, Object> versionDoc = new LinkedHashMap<>();
      versionDoc.put("name", packageName);
      versionDoc.put("version", version);
      versionDoc.put("description", "kkrepo npm compatibility fixture");
      versionDoc.put("dist", Map.of(
          "shasum", sha1,
          "integrity", integrity,
          "tarball", "http://example.invalid/" + packageName + "/-/" + tarballName));
      root.put("versions", Map.of(version, versionDoc));
      root.put("_attachments", Map.of(tarballName, Map.of(
          "content_type", "application/octet-stream",
          "data", Base64.getEncoder().encodeToString(tarball),
          "length", tarball.length)));
      return new NpmFixture(packageName, version, tarball, MAPPER.writeValueAsBytes(root));
    }
  }

  private record RealNpmFixture(
      String packageName,
      String version,
      Path tarball,
      byte[] tarballBytes,
      String sha1,
      String integrity) {
    private static final int FIXTURE_BYTES = 30 * 1024 * 1024;

    static RealNpmFixture create(Path tempDir) throws Exception {
      long stamp = System.currentTimeMillis();
      String packageName = "kkrepo-npm-large-" + stamp;
      String version = "1.0.0";
      Path packageDir = Files.createDirectories(tempDir.resolve("package"));
      Files.write(
          packageDir.resolve("package.json"),
          MAPPER.writeValueAsBytes(Map.of(
              "name", packageName,
              "version", version,
              "description", "kkrepo large npm publish compatibility fixture")));
      Random random = new Random(stamp);
      try (OutputStream output = Files.newOutputStream(packageDir.resolve("fixture.bin"))) {
        byte[] buffer = new byte[64 * 1024];
        int remaining = FIXTURE_BYTES;
        while (remaining > 0) {
          random.nextBytes(buffer);
          int count = Math.min(buffer.length, remaining);
          output.write(buffer, 0, count);
          remaining -= count;
        }
      }

      runProcess(
          List.of(
              "npm",
              "pack",
              packageDir.toString(),
              "--pack-destination",
              tempDir.toString(),
              "--ignore-scripts"),
          tempDir,
          Duration.ofMinutes(3));
      Path tarball = tempDir.resolve(packageName + "-" + version + ".tgz");
      assertTrue(Files.isRegularFile(tarball), "npm pack should create " + tarball);
      assertTrue(Files.size(tarball) > 20_000_000L,
          "large npm fixture must exceed Jackson's default JSON string limit after base64 encoding");
      byte[] tarballBytes = Files.readAllBytes(tarball);
      String sha1 = hex(MessageDigest.getInstance("SHA-1").digest(tarballBytes));
      String integrity = "sha512-" + Base64.getEncoder().encodeToString(
          MessageDigest.getInstance("SHA-512").digest(tarballBytes));
      return new RealNpmFixture(packageName, version, tarball, tarballBytes, sha1, integrity);
    }
  }

  private static void publishWithNpm(
      Endpoint endpoint,
      Path tarball,
      Path npmrc,
      Path workingDirectory) throws Exception {
    String registry = endpoint.repositoryUrl();
    writeNpmConfig(endpoint, npmrc);
    runProcess(
        List.of(
            "npm",
            "publish",
            tarball.toString(),
            "--registry",
            registry,
            "--userconfig",
            npmrc.toString(),
            "--ignore-scripts"),
        workingDirectory,
        Duration.ofMinutes(5));
  }

  private static void writeNpmConfig(Endpoint endpoint, Path npmrc) throws IOException {
    String registry = endpoint.repositoryUrl();
    StringBuilder config = new StringBuilder("registry=").append(registry).append('\n');
    if (endpoint.username().isPresent() && endpoint.password().isPresent()) {
      URI registryUri = URI.create(registry);
      String authScope = "//" + registryUri.getRawAuthority() + registryUri.getRawPath();
      String credentials = Base64.getEncoder().encodeToString(
          (endpoint.username().get() + ":" + endpoint.password().get())
              .getBytes(StandardCharsets.UTF_8));
      config.append(authScope).append(":_auth=").append(credentials).append('\n');
    }
    Files.writeString(npmrc, config, StandardCharsets.UTF_8);
  }

  private static void assertPublishedDigests(
      RealNpmFixture fixture,
      Map<String, Object> version,
      String label) {
    assertTrue(version != null, label + " package metadata must contain " + fixture.version());
    Object rawDist = version.get("dist");
    assertTrue(rawDist instanceof Map<?, ?>, label + " version metadata must contain dist");
    Map<?, ?> dist = (Map<?, ?>) rawDist;
    assertEquals(fixture.sha1(), dist.get("shasum"), label + " tarball sha1");
    assertEquals(fixture.integrity(), dist.get("integrity"), label + " tarball integrity");
  }

  private static boolean npmAvailable() {
    try {
      Process process = new ProcessBuilder("npm", "--version")
          .redirectErrorStream(true)
          .start();
      if (!process.waitFor(15, TimeUnit.SECONDS)) {
        process.destroyForcibly();
        return false;
      }
      return process.exitValue() == 0;
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return false;
    } catch (IOException e) {
      return false;
    }
  }

  private static void runProcess(
      List<String> command,
      Path workingDirectory,
      Duration timeout) throws Exception {
    Path output = Files.createTempFile(workingDirectory, "npm-command-", ".log");
    Process process = new ProcessBuilder(command)
        .directory(workingDirectory.toFile())
        .redirectErrorStream(true)
        .redirectOutput(output.toFile())
        .start();
    boolean finished = process.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS);
    if (!finished) {
      process.destroyForcibly();
      process.waitFor(15, TimeUnit.SECONDS);
      throw new AssertionError("Command timed out: " + String.join(" ", command));
    }
    String processOutput = Files.readString(output, StandardCharsets.UTF_8);
    Files.deleteIfExists(output);
    assertEquals(0, process.exitValue(),
        () -> "Command failed: " + String.join(" ", command) + "\n" + processOutput);
  }

  private static byte[] tarGz(String entryName, byte[] content) throws IOException {
    ByteArrayOutputStream tar = new ByteArrayOutputStream();
    byte[] header = new byte[512];
    ascii(header, 0, 100, entryName);
    octal(header, 100, 8, 0644);
    octal(header, 108, 8, 0);
    octal(header, 116, 8, 0);
    octal(header, 124, 12, content.length);
    octal(header, 136, 12, System.currentTimeMillis() / 1000);
    for (int i = 148; i < 156; i++) {
      header[i] = (byte) ' ';
    }
    header[156] = '0';
    ascii(header, 257, 6, "ustar");
    ascii(header, 263, 2, "00");
    long sum = 0;
    for (byte b : header) {
      sum += b & 0xff;
    }
    octal(header, 148, 8, sum);
    tar.write(header);
    tar.write(content);
    int padding = (int) ((512 - (content.length % 512)) % 512);
    tar.write(new byte[padding]);
    tar.write(new byte[1024]);

    ByteArrayOutputStream gzipped = new ByteArrayOutputStream();
    try (GZIPOutputStream gzip = new GZIPOutputStream(gzipped)) {
      gzip.write(tar.toByteArray());
    }
    return gzipped.toByteArray();
  }

  private static void ascii(byte[] target, int offset, int length, String value) {
    byte[] bytes = value.getBytes(StandardCharsets.US_ASCII);
    System.arraycopy(bytes, 0, target, offset, Math.min(bytes.length, length));
  }

  private static void octal(byte[] target, int offset, int length, long value) {
    String text = Long.toOctalString(value);
    int digits = length - 2;
    String padded = "0".repeat(Math.max(0, digits - text.length())) + text;
    ascii(target, offset, digits, padded);
    target[offset + length - 2] = 0;
    target[offset + length - 1] = (byte) ' ';
  }

  private record CompatConfig(Endpoint nexus, Endpoint nexusPlus, boolean writeEnabled, String readPackage) {
    static CompatConfig load() {
      Endpoint nexus = new Endpoint(
          "nexus",
          CompatDefaults.nexusBaseUrl(),
          setting("compat.nexus.npm.repository", "NEXUS_COMPAT_NPM_REPOSITORY").orElse("npm-hosted"),
          CompatDefaults.nexusUsername(),
          CompatDefaults.nexusPassword());
      Endpoint nexusPlus = new Endpoint(
          "kkrepo",
          CompatDefaults.nexusPlusBaseUrl(),
          setting("compat.nexusPlus.npm.repository", "KKREPO_COMPAT_NPM_REPOSITORY").orElse("npm-hosted"),
          CompatDefaults.nexusPlusUsername(),
          CompatDefaults.nexusPlusPassword());
      boolean writeEnabled = Boolean.parseBoolean(
          setting("compat.write.enabled", "COMPAT_WRITE_ENABLED").orElse("false"));
      String readPackage = setting("compat.npm.readPackage", "COMPAT_NPM_READ_PACKAGE").orElse("is-number");
      return new CompatConfig(nexus, nexusPlus, writeEnabled, readPackage);
    }

    boolean configured() {
      return nexus.baseUrl().isPresent() && nexusPlus.baseUrl().isPresent();
    }

    Endpoint nexusHosted() {
      return nexus.withRepository(setting("compat.nexus.npm.hostedRepository", "NEXUS_COMPAT_NPM_HOSTED_REPOSITORY")
          .orElse(nexus.repository()));
    }

    Endpoint nexusPlusHosted() {
      return nexusPlus.withRepository(
          setting("compat.nexusPlus.npm.hostedRepository", "KKREPO_COMPAT_NPM_HOSTED_REPOSITORY")
              .orElse(nexusPlus.repository()));
    }

    Endpoint nexusProxy() {
      return nexus.withRepository(setting("compat.nexus.npm.proxyRepository", "NEXUS_COMPAT_NPM_PROXY_REPOSITORY")
          .orElse("npm-proxy"));
    }

    Endpoint nexusPlusProxy() {
      return nexusPlus.withRepository(
          setting("compat.nexusPlus.npm.proxyRepository", "KKREPO_COMPAT_NPM_PROXY_REPOSITORY")
              .orElse("npm-proxy"));
    }

    Endpoint nexusGroup() {
      return nexus.withRepository(setting("compat.nexus.npm.groupRepository", "NEXUS_COMPAT_NPM_GROUP_REPOSITORY")
          .orElse("npm-group"));
    }

    Endpoint nexusPlusGroup() {
      return nexusPlus.withRepository(
          setting("compat.nexusPlus.npm.groupRepository", "KKREPO_COMPAT_NPM_GROUP_REPOSITORY")
              .orElse("npm-group"));
    }
  }

  private record Endpoint(
      String name,
      Optional<String> baseUrl,
      String repository,
      Optional<String> username,
      Optional<String> password) {
    String repositoryUrl() {
      return baseUrl.orElseThrow() + "/repository/" + repository + "/";
    }

    HttpRequest.Builder request(String repositoryPath) {
      URI uri = URI.create(repositoryUrl() + repositoryPath);
      HttpRequest.Builder builder = HttpRequest.newBuilder(uri);
      addAuth(builder);
      return builder;
    }

    HttpRequest.Builder browseRequest(String repositoryPath) {
      URI uri = URI.create(baseUrl.orElseThrow() + "/service/rest/repository/browse/"
          + repository + "/" + repositoryPath);
      HttpRequest.Builder builder = HttpRequest.newBuilder(uri);
      addAuth(builder);
      return builder;
    }

    HttpRequest.Builder internalBrowseRequest(String repositoryPath) {
      String query = repositoryPath == null || repositoryPath.isBlank()
          ? ""
          : "?path=" + URLEncoder.encode(repositoryPath, StandardCharsets.UTF_8);
      URI uri = URI.create(baseUrl.orElseThrow() + "/internal/browse/" + repository + query);
      HttpRequest.Builder builder = HttpRequest.newBuilder(uri);
      addAuth(builder);
      return builder;
    }

    private void addAuth(HttpRequest.Builder builder) {
      if (username.isPresent() && password.isPresent()) {
        String token = Base64.getEncoder().encodeToString(
            (username.get() + ":" + password.get()).getBytes(StandardCharsets.UTF_8));
        builder.header("Authorization", "Basic " + token);
      }
    }

    Endpoint withRepository(String repository) {
      return new Endpoint(name, baseUrl, repository, username, password);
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

  private static int positiveIntSetting(String property, String env, int fallback) {
    return setting(property, env)
        .map(value -> {
          try {
            return Math.max(1, Integer.parseInt(value));
          } catch (NumberFormatException e) {
            return fallback;
          }
        })
        .orElse(fallback);
  }

  private static Optional<String> urlSetting(String property, String env) {
    return setting(property, env).map(NpmRepositoryBlackBoxCompatibilityTest::stripTrailingSlash);
  }

  private static String stripTrailingSlash(String value) {
    String result = value;
    while (result.endsWith("/")) {
      result = result.substring(0, result.length() - 1);
    }
    return result;
  }

  private static String hex(byte[] bytes) {
    StringBuilder builder = new StringBuilder(bytes.length * 2);
    for (byte b : bytes) {
      builder.append(String.format("%02x", b));
    }
    return builder.toString();
  }
}
