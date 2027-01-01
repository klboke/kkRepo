package com.github.klboke.kkrepo.compat;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.klboke.kkrepo.protocol.yum.RpmMetadataParser;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.HexFormat;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;
import java.util.zip.InflaterInputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream;
import org.junit.jupiter.api.Test;

/**
 * Live black-box repository-format checks for Nexus formats that are not covered by the
 * security-admin compatibility suite. These tests compare the fixed Nexus 3.29 reference endpoint
 * with the local dev server using the same admin credentials.
 */
class NugetRubygemsYumRepositoryBlackBoxCompatibilityTest {
  private static final ObjectMapper MAPPER = new ObjectMapper();
  private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};
  private static final String DEFAULT_YUM_FIXTURE_URL =
      "https://kojipkgs.fedoraproject.org/packages/6tunnel/0.13/1.el9/x86_64/6tunnel-0.13-1.el9.x86_64.rpm";
  private static final HttpClient HTTP = HttpClient.newBuilder()
      .connectTimeout(Duration.ofSeconds(20))
      .followRedirects(HttpClient.Redirect.NORMAL)
      .build();

  @Test
  void nugetHostedServiceIndexAndProxyReadsMatchNexusWhenConfigured() throws Exception {
    CompatConfig config = CompatConfig.load();
    assumeLiveEndpoints(config);

    if (config.setupEnabled()) {
      ensureNugetRepositories(config);
    }

    assertNugetServiceIndexShape("hosted service index",
        get(config.nexus.repository(config.nugetHostedRepository(), "index.json")),
        get(config.nexusPlus.repository(config.nugetHostedRepository(), "index.json")),
        true);
    assertNugetProxyRead(config, config.nugetProxyRepository(), config.nugetProxyRepository());
    assertNugetProxyRead(config, config.nugetGroupRepository(), config.nugetGroupRepository());
    // Discover the advertised resource and exercise the actual Visual Studio Browse request.
    // Checking the service-index shape alone cannot detect a broken upstream search URL.
    for (String repository : List.of(config.nugetProxyRepository(), config.nugetGroupRepository())) {
      String query = "?q=&skip=0&take=26&prerelease=false&supportedFramework=net10.0&semVerLevel=2.0.0";
      for (Endpoint endpoint : List.of(config.nexus, config.nexusPlus)) {
        Map<String, Object> index = getJson(endpoint.repository(repository, "index.json"));
        String search = nugetResourceBase(index, "SearchQueryService");
        Exchange response = get(endpoint.absolute(search + query));
        assertEquals(200, response.status(), repository + " search status");
        assertEquals("application/json", normalizedContentType(response));
        JsonNode body = MAPPER.readTree(response.body());
        assertTrue(body.path("totalHits").asLong() > 0, repository + " search totalHits");
        assertTrue(body.path("data").isArray());
        assertTrue(body.path("data").size() > 0 && body.path("data").size() <= 26);
        assertTrue(body.path("data").get(0).path("id").isTextual());
        // Autocomplete is optional in V3; Nexus 3.94 does not advertise it.
        if (nugetResourceTypes(index).stream().anyMatch(type -> type.startsWith("SearchAutocompleteService"))) {
          String autocomplete = nugetResourceBase(index, "SearchAutocompleteService");
          Exchange suggestionResponse = get(endpoint.absolute(autocomplete
              + "?q=newtonsoft&take=10&prerelease=false&semVerLevel=2.0.0"));
          assertEquals(200, suggestionResponse.status(), repository + " autocomplete status");
          JsonNode suggestions = MAPPER.readTree(suggestionResponse.body());
          assertTrue(suggestions.path("data").isArray());
          assertTrue(suggestions.path("data").size() > 0, repository + " autocomplete results");
        }
      }
    }
  }

  @Test
  void nugetHostedMultipartPushMatchesNexusWhenWriteEnabled() throws Exception {
    CompatConfig config = CompatConfig.load();
    assumeLiveEndpoints(config);
    assumeTrue(config.writeEnabled(),
        "Set COMPAT_WRITE_ENABLED=true to run NuGet hosted multipart push compatibility");

    if (config.setupEnabled()) {
      ensureNugetRepositories(config);
    }

    NugetFixture fixture = NugetFixture.create();
    Exchange referencePut = putMultipart(config.nexus.repository(config.nugetHostedRepository(), ""), fixture);
    Exchange candidatePut = putMultipart(config.nexusPlus.repository(config.nugetHostedRepository(), ""), fixture);
    assertSameStatus("NuGet hosted multipart PUT", referencePut, candidatePut);
    assertEquals(201, referencePut.status(), "reference NuGet hosted multipart PUT status");
    assertEquals(201, candidatePut.status(), "kkrepo NuGet hosted multipart PUT status");

    String referenceBase = nugetResourceBase(getJson(
        config.nexus.repository(config.nugetHostedRepository(), "index.json")), "PackageBaseAddress");
    String candidateBase = nugetResourceBase(getJson(
        config.nexusPlus.repository(config.nugetHostedRepository(), "index.json")), "PackageBaseAddress");
    String versionIndexSuffix = fixture.normalizedId() + "/index.json";
    Map<String, Object> referenceVersions = getJson(config.nexus.absolute(appendPath(referenceBase, versionIndexSuffix)));
    Map<String, Object> candidateVersions = getJson(config.nexusPlus.absolute(appendPath(candidateBase, versionIndexSuffix)));
    assertVersionsContain("reference NuGet hosted version index", referenceVersions, fixture.version());
    assertVersionsContain("kkrepo NuGet hosted version index", candidateVersions, fixture.version());

    String packageSuffix = fixture.normalizedId() + "/" + fixture.normalizedVersion()
        + "/" + fixture.normalizedId() + "." + fixture.normalizedVersion() + ".nupkg";
    assertPackageHeadMatches("NuGet hosted package HEAD",
        head(config.nexus.absolute(appendPath(referenceBase, packageSuffix))),
        head(config.nexusPlus.absolute(appendPath(candidateBase, packageSuffix))));
  }

  @Test
  void rubygemsHostedPushAndGroupReadMatchNexusWhenConfigured() throws Exception {
    CompatConfig config = CompatConfig.load();
    assumeLiveEndpoints(config);

    if (config.setupEnabled()) {
      ensureRubygemsRepositories(config);
    }

    GemFixture fixture = GemFixture.create();
    Exchange referencePush = post(config.nexus.repository(config.rubygemsHostedRepository(), "api/v1/gems"),
        fixture.bytes(), "application/octet-stream");
    Exchange candidatePush = post(config.nexusPlus.repository(config.rubygemsHostedRepository(), "api/v1/gems"),
        fixture.bytes(), "application/octet-stream");
    assertSameStatus("RubyGems hosted push", referencePush, candidatePush);
    assertEquals(201, referencePush.status(), "reference RubyGems hosted push status");
    assertEquals(201, candidatePush.status(), "kkrepo RubyGems hosted push status");

    assertBodyMatches("RubyGems hosted gem",
        get(config.nexus.repository(config.rubygemsHostedRepository(), fixture.gemPath())),
        get(config.nexusPlus.repository(config.rubygemsHostedRepository(), fixture.gemPath())),
        fixture.bytes());
    assertBodyMatches("RubyGems group gem",
        get(config.nexus.repository(config.rubygemsGroupRepository(), fixture.gemPath())),
        get(config.nexusPlus.repository(config.rubygemsGroupRepository(), fixture.gemPath())),
        fixture.bytes());

    assertRubySpecsContain("RubyGems hosted specs",
        waitForRubySpecs(config.nexus, config.rubygemsHostedRepository(), fixture),
        waitForRubySpecs(config.nexusPlus, config.rubygemsHostedRepository(), fixture),
        fixture);
    assertRubySpecsContain("RubyGems group specs",
        waitForRubySpecs(config.nexus, config.rubygemsGroupRepository(), fixture),
        waitForRubySpecs(config.nexusPlus, config.rubygemsGroupRepository(), fixture),
        fixture);
    assertRubyCompactInfoContainsChecksum("RubyGems hosted compact info",
        get(config.nexusPlus.repository(config.rubygemsHostedRepository(), fixture.infoPath())),
        fixture);
    assertRubyCompactInfoContainsChecksum("RubyGems group compact info",
        get(config.nexusPlus.repository(config.rubygemsGroupRepository(), fixture.infoPath())),
        fixture);
    assertRubyDependenciesMatch("RubyGems hosted dependency API",
        get(config.nexus.repository(config.rubygemsHostedRepository(), fixture.dependenciesPath())),
        get(config.nexusPlus.repository(config.rubygemsHostedRepository(), fixture.dependenciesPath())),
        fixture);
    assertRubyDependenciesMatch("RubyGems group dependency API",
        get(config.nexus.repository(config.rubygemsGroupRepository(), fixture.dependenciesPath())),
        get(config.nexusPlus.repository(config.rubygemsGroupRepository(), fixture.dependenciesPath())),
        fixture);

    assertRubyQuickSpecContains("RubyGems quick spec",
        get(config.nexus.repository(config.rubygemsHostedRepository(), fixture.quickSpecPath())),
        get(config.nexusPlus.repository(config.rubygemsHostedRepository(), fixture.quickSpecPath())),
        fixture);
    assertRubyQuickSpecContains("RubyGems group quick spec",
        get(config.nexus.repository(config.rubygemsGroupRepository(), fixture.quickSpecPath())),
        get(config.nexusPlus.repository(config.rubygemsGroupRepository(), fixture.quickSpecPath())),
        fixture);
  }

  @Test
  void rubygemsColdProxyGroupIndexesMatchNexusWhenConfigured() throws Exception {
    CompatConfig config = CompatConfig.load();
    assumeLiveEndpoints(config);
    // Supply a Nexus base URL reachable from both servers; no public RubyGems dependency.
    Optional<String> upstream = setting("compat.rubygems.upstreamBaseUrl", "COMPAT_RUBYGEMS_UPSTREAM_BASE_URL");
    assumeTrue(config.setupEnabled() && config.writeEnabled() && upstream.isPresent(),
        "Enable writes/setup and set COMPAT_RUBYGEMS_UPSTREAM_BASE_URL for cold proxy compatibility");
    String prefix = "ruby-cold-" + System.currentTimeMillis();
    String source = prefix + "-source", proxy = prefix + "-proxy", group = prefix + "-group";
    String hosted = prefix + "-hosted";
    try {
      saveNexusRubygemsHosted(config, source);
      GemFixture fixture = GemFixture.create(prefix + "-gem", "1.0.0");
      assertEquals(201, post(config.nexus.repository(source, "api/v1/gems"),
          fixture.bytes(), "application/octet-stream").status());
      String remote = stripTrailingSlash(upstream.orElseThrow()) + "/repository/" + source + "/";
      String body = """
          {"name":"%s","online":true,"storage":{"blobStoreName":"default","strictContentTypeValidation":true},
           "proxy":{"remoteUrl":"%s","contentMaxAge":1440,"metadataMaxAge":1440},
           "negativeCache":{"enabled":true,"timeToLive":1440},
           "httpClient":{"blocked":false,"autoBlock":false}}
          """.formatted(proxy, remote);
      saveNexusRepository(config, "/service/rest/v1/repositories/rubygems/proxy", proxy, body);
      saveNexusRubygemsHosted(config, hosted);
      saveKkRepoHosted(config, hosted, "rubygems-hosted");
      GemFixture local = GemFixture.create(fixture.name(), "2.0.0");
      for (Endpoint endpoint : List.of(config.nexus, config.nexusPlus)) {
        assertEquals(201, post(endpoint.repository(hosted, "api/v1/gems"),
            local.bytes(), "application/octet-stream").status());
        waitForRubySpecs(endpoint, hosted, local);
      }
      // Nexus groups keep the latest release for each platform, including an older java
      // release alongside a newer ruby release. Do not collapse these by gem name alone.
      try (var javaGem = getClass().getResourceAsStream(
          "/rubygems/platform/kkrepo-compat-platform-gem-1.0-java.gem");
          var rubyGem = getClass().getResourceAsStream(
              "/rubygems/platform/kkrepo-compat-platform-gem-2.0.gem")) {
        assertEquals(201, post(config.nexus.repository(source, "api/v1/gems"),
            javaGem.readAllBytes(), "application/octet-stream").status());
        waitForRubyLatestPlatform(config.nexus, source, "1.0", "java");
        byte[] localPlatform = rubyGem.readAllBytes();
        for (Endpoint endpoint : List.of(config.nexus, config.nexusPlus)) {
          assertEquals(201, post(endpoint.repository(hosted, "api/v1/gems"),
              localPlatform, "application/octet-stream").status());
          waitForRubyLatestPlatform(endpoint, hosted, "2.0", "ruby");
        }
      }
      // Nexus publishes /versions asynchronously. Wait before a proxy can cache an empty snapshot.
      waitForRubyVersions(config.nexus, source, fixture);
      waitForRubyVersions(config.nexus, hosted, local);
      waitForRubyVersions(config.nexusPlus, hosted, local);
      saveNexusRubygemsGroup(config, group, List.of(hosted, proxy));
      saveKkRepoProxy(config, proxy, "rubygems-proxy", remote);
      saveKkRepoGroup(config, group, "rubygems-group", List.of(hosted, proxy));
      // Discover the upstream package through every index before downloading its .gem.
      for (String index : List.of("specs.4.8.gz", "latest_specs.4.8.gz")) {
        assertRubySpecsContain("cold RubyGems group " + index,
            get(config.nexus.repository(group, index)), get(config.nexusPlus.repository(group, index)),
            index.startsWith("latest") ? local : fixture);
      }
      for (Endpoint endpoint : List.of(config.nexus, config.nexusPlus)) {
        Exchange latest = get(endpoint.repository(group, "latest_specs.4.8.gz"));
        assert2xx("RubyGems latest platforms", latest);
        Object decoded = normalizeRubyMarshalValue(new RubyMarshalReader(gunzip(latest.body())).read());
        assertTrue(decoded instanceof List<?>);
        Set<Object> platformRows = new java.util.HashSet<>();
        for (Object row : (List<?>) decoded) {
          if (row instanceof List<?> fields && fields.getFirst().equals("kkrepo-compat-platform-gem")) {
            platformRows.add(row);
          }
        }
        assertEquals(Set.of(List.of("kkrepo-compat-platform-gem", "1.0", "java"),
            List.of("kkrepo-compat-platform-gem", "2.0", "ruby")), platformRows,
            endpoint.name() + " latest index must retain releases for both platforms");
      }
      Exchange info = get(config.nexusPlus.repository(group, fixture.infoPath()));
      assertRubyCompactInfoContainsChecksum("cold RubyGems group compact info", info, fixture);
      assertRubyDependenciesMatch("cold RubyGems group dependency API",
          get(config.nexus.repository(group, fixture.dependenciesPath())),
          get(config.nexusPlus.repository(group, fixture.dependenciesPath())), fixture);
      // Nexus 3.94 does not expose the optional /names endpoint. Verify the candidate's
      // supported endpoint separately; compare compact versions/info against Nexus below.
      Exchange names = get(config.nexusPlus.repository(group, "names"));
      assert2xx("RubyGems group names", names);
      assertTrue(names.bodyText().lines().anyMatch(fixture.name()::equals));
      for (Endpoint endpoint : List.of(config.nexus, config.nexusPlus)) {
        Exchange versions = get(endpoint.repository(group, "versions"));
        Exchange memberInfo = get(endpoint.repository(group, fixture.infoPath()));
        assert2xx("cold RubyGems versions", versions);
        String checksum = HexFormat.of().formatHex(MessageDigest.getInstance("MD5").digest(memberInfo.body()));
        List<String[]> rows = versions.bodyText().lines().filter(line -> line.startsWith(fixture.name() + " "))
            .map(line -> line.split(" ", 3)).toList();
        Set<String> published = new java.util.HashSet<>();
        rows.forEach(fields -> published.addAll(List.of(fields[1].split(","))));
        assertEquals(Set.of(fixture.version(), local.version()), published, endpoint.name() + " versions");
        assertRubyCompactInfoContainsChecksum(endpoint.name() + " group upstream info", memberInfo, fixture);
        assertRubyCompactInfoContainsChecksum(endpoint.name() + " group hosted info", memberInfo, local);
        // Nexus 3.94 can emit duplicate same-name rows for hosted+proxy (NEXUS-39223).
        // The candidate emits one merged row whose MD5 covers the complete group info.
        if (endpoint == config.nexusPlus) {
          assertEquals(1, rows.size());
          assertEquals(checksum, rows.getFirst()[2], "group versions must hash the merged info body");
        }
      }
      // Real RubyGems clients fetch this metadata before downloading the .gem archive.
      assertPackageHeadMatches("cold RubyGems group quick spec HEAD",
          head(config.nexus.repository(group, fixture.quickSpecPath())),
          head(config.nexusPlus.repository(group, fixture.quickSpecPath())));
      assertRubyQuickSpecContains("cold RubyGems group quick spec",
          get(config.nexus.repository(group, fixture.quickSpecPath())),
          get(config.nexusPlus.repository(group, fixture.quickSpecPath())), fixture);
      assertBodyMatches("RubyGems gem after quick spec",
          get(config.nexus.repository(group, fixture.gemPath())),
          get(config.nexusPlus.repository(group, fixture.gemPath())), fixture.bytes());
    } finally {
      for (String repository : List.of(group, proxy, hosted)) {
        send(config.nexusPlus.raw("/internal/repositories/" + repository).DELETE());
        send(config.nexus.raw("/service/rest/v1/repositories/" + repository).DELETE());
      }
      send(config.nexus.raw("/service/rest/v1/repositories/" + source).DELETE());
    }
  }

  @Test
  void rubygemsRepositoryRootPagesMatchNexusWhenConfigured() throws Exception {
    CompatConfig config = CompatConfig.load();
    assumeLiveEndpoints(config);

    if (config.setupEnabled()) {
      ensureRubygemsRepositories(config);
    }

    assertRubyRepositoryRootMatches(config, config.rubygemsHostedRepository());
    assertRubyRepositoryRootMatches(config, config.rubygemsGroupRepository());
  }

  @Test
  void yumHostedRootAndMissingPackageResponsesMatchNexusWhenConfigured() throws Exception {
    CompatConfig config = CompatConfig.load();
    assumeLiveEndpoints(config);

    if (config.setupEnabled()) {
      ensureYumRepositories(config);
    }

    Exchange referenceRoot = get(config.nexus.repository(config.yumHostedRepository(), ""));
    Exchange candidateRoot = get(config.nexusPlus.repository(config.yumHostedRepository(), ""));
    assertSameStatus("Yum hosted root", referenceRoot, candidateRoot);
    assertEquals(200, candidateRoot.status(), "kkrepo Yum hosted root status");
    assertContentTypeMatches(referenceRoot, candidateRoot, "Yum hosted root content type");

    assertSameStatus("Yum hosted missing package HEAD",
        head(config.nexus.repository(config.yumHostedRepository(), "packages/not-present-0.0.1-1.noarch.rpm")),
        head(config.nexusPlus.repository(config.yumHostedRepository(), "packages/not-present-0.0.1-1.noarch.rpm")));
  }

  @Test
  void yumHostedRpmPutMatchesNexusWhenWriteEnabled() throws Exception {
    CompatConfig config = CompatConfig.load();
    assumeLiveEndpoints(config);
    assumeTrue(config.writeEnabled(),
        "Set COMPAT_WRITE_ENABLED=true to run Yum hosted RPM PUT compatibility");

    if (config.setupEnabled()) {
      ensureYumRepositories(config);
    }

    byte[] rpm = download(config.yumFixtureUrl());
    String rpmFileName = fileName(config.yumFixtureUrl());
    String path = "Packages/kkrepo-compat-yum-" + System.currentTimeMillis() + "/" + rpmFileName;

    Exchange referencePut = put(config.nexus.repository(config.yumHostedRepository(), path),
        rpm, "application/x-rpm");
    Exchange candidatePut = put(config.nexusPlus.repository(config.yumHostedRepository(), path),
        rpm, "application/x-rpm");
    assertSameStatus("Yum hosted RPM PUT", referencePut, candidatePut);
    assertEquals(200, referencePut.status(), "reference Yum hosted RPM PUT status");
    assertEquals(200, candidatePut.status(), "kkrepo Yum hosted RPM PUT status");

    assertPackageHeadMatches("Yum hosted RPM HEAD",
        head(config.nexus.repository(config.yumHostedRepository(), path)),
        head(config.nexusPlus.repository(config.yumHostedRepository(), path)));
    assertBodyMatches("Yum hosted RPM GET",
        get(config.nexus.repository(config.yumHostedRepository(), path)),
        get(config.nexusPlus.repository(config.yumHostedRepository(), path)),
        rpm);

    String search = "/service/rest/v1/search?format=yum&repository="
        + URLEncoder.encode(config.yumHostedRepository(), StandardCharsets.UTF_8);
    // Resolve the configured fixture by checksum on Nexus, independently of its filename.
    JsonNode reference = yumComponent(config.nexus, search + "&sha256=" + sha256(rpm), path);
    String filters = "&name=" + URLEncoder.encode(reference.get("name").asText(), StandardCharsets.UTF_8)
        + "&version=" + URLEncoder.encode(reference.get("version").asText(), StandardCharsets.UTF_8);
    JsonNode candidate = yumComponent(config.nexusPlus, search + filters, path);
    for (String field : List.of("name", "version")) {
      assertEquals(reference.path(field).asText(null), candidate.path(field).asText(null),
          "Yum component " + field);
    }
    // kkRepo deliberately follows Nexus 3.70.1: architectures share one component (#694).
    assertNull(candidate.path("group").asText(null), "kkRepo Yum component group");
    String server = HTTP.send(config.nexus.raw("/service/rest/v1/status").GET().build(),
        HttpResponse.BodyHandlers.discarding()).headers().firstValue("Server").orElse("");
    String group = reference.path("group").asText(null);
    String arch = RpmMetadataParser.parse(rpm).arch();
    if (server.contains("Nexus/3.70.")) {
      assertNull(group, "Nexus 3.70 Yum component group");
    } else if (server.contains("Nexus/3.94.")) {
      assertEquals(arch, group, "Nexus 3.94 groups Yum components by RPM architecture");
    } else {
      assertTrue(group == null || arch.equals(group), "Unexpected Yum group " + group + " on " + server);
    }
    System.out.println("Yum search: " + server + " group=" + group + ", RPM arch=" + arch + ", kkRepo group=null");
  }

  private static JsonNode yumComponent(Endpoint endpoint, String query, String path) throws Exception {
    // Nexus updates its search index asynchronously. kkRepo commits the component with the asset.
    boolean reference = endpoint.name().equals("nexus");
    int attempts = reference ? 60 : 1;
    List<String> observed = new ArrayList<>();
    for (int i = 0; i < attempts; i++) {
      Exchange response = get(endpoint.raw(query));
      assertEquals(200, response.status(), endpoint.name() + " Yum component search");
      observed.clear();
      for (JsonNode item : MAPPER.readTree(response.body()).path("items")) {
        for (JsonNode asset : item.path("assets")) {
          String actual = asset.path("path").asText();
          // As in the asset API tests, only Nexus may prefix the repository-relative path with '/'.
          if (path.equals(actual)) return item;
          if (reference && ("/" + path).equals(actual)) {
            System.out.println("Nexus returned the Yum asset with a leading slash: " + actual);
            return item;
          }
          if (observed.size() < 5) observed.add(actual);
        }
      }
      if (i + 1 < attempts) Thread.sleep(500);
    }
    throw new AssertionError(endpoint.name() + " missing Yum asset " + path + " for " + query
        + "; observed paths: " + observed);
  }

  @Test
  void yumProxyRefreshesRepodataWithUnlimitedPackageAge() throws Exception {
    CompatConfig config = CompatConfig.load();
    var host = setting("compat.yum.upstreamHost", "COMPAT_YUM_UPSTREAM_HOST");
    assumeTrue(config.writeEnabled() && config.setupEnabled() && host.isPresent(),
        "Enable writes/setup and set COMPAT_YUM_UPSTREAM_HOST to the test runner's host");
    assumeLiveEndpoints(config);
    var upstream = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress(0), 0);
    var revision = new java.util.concurrent.atomic.AtomicInteger();
    upstream.createContext("/", exchange -> {
      try (exchange) {
        if (!exchange.getRequestURI().getPath().endsWith("/repodata/repomd.xml")) {
          exchange.sendResponseHeaders(404, -1);
          return;
        }
        byte[] xml = ("""
            <repomd xmlns="http://linux.duke.edu/metadata/repo"><revision>%d</revision></repomd>
            """).formatted(revision.get()).getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/xml");
        exchange.sendResponseHeaders(200, xml.length);
        exchange.getResponseBody().write(xml);
      }
    });
    upstream.start();
    try {
      String repository = "yum-ttl-" + java.util.UUID.randomUUID().toString().substring(0, 8);
      byte[] settings = """
          {"name":"%s","online":true,"storage":{"blobStoreName":"default","strictContentTypeValidation":true},
           "proxy":{"remoteUrl":"http://%s:%d/","contentMaxAge":-1,"metadataMaxAge":0},
           "negativeCache":{"enabled":false,"timeToLive":1},"httpClient":{"blocked":false,"autoBlock":false}}
          """.formatted(repository, host.get(), upstream.getAddress().getPort()).getBytes(StandardCharsets.UTF_8);
      for (Endpoint endpoint : List.of(config.nexus, config.nexusPlus)) {
        assert2xx("create " + endpoint.name(), post(endpoint.raw("/service/rest/v1/repositories/yum/proxy"),
            settings, "application/json"));
        try {
          for (String path : List.of("repodata/repomd.xml", "el/9/x86_64/repodata/repomd.xml")) {
            for (int version : List.of(1, 2)) {
              revision.set(version);
              Exchange result = get(endpoint.repository(repository, path));
              assertEquals(200, result.status(), endpoint.name() + " " + path);
              assertTrue(result.bodyText().contains("<revision>" + version + "</revision>"),
                  endpoint.name() + " stale " + path);
            }
          }
        } finally {
          send(endpoint.raw("/service/rest/v1/repositories/" + repository).DELETE());
        }
      }
    } finally {
      upstream.stop(0);
    }
  }

  @Test
  void streamingYumProxyPreservesRpmBytesAndHeadersAgainstNexus() throws Exception {
    CompatConfig config = CompatConfig.load();
    assumeLiveEndpoints(config);
    String fixture = config.yumFixtureUrl();
    String remote = fixture.substring(0, fixture.lastIndexOf('/') + 1);
    String path = fileName(fixture);
    String repository = "yum-stream-" + java.util.UUID.randomUUID().toString().substring(0, 8);
    String reference = """
        {"name":"%s","online":true,"storage":{"blobStoreName":"default","strictContentTypeValidation":true},
         "proxy":{"remoteUrl":"%s","contentMaxAge":1440,"metadataMaxAge":1440},
         "negativeCache":{"enabled":false,"timeToLive":1},"httpClient":{"blocked":false,"autoBlock":false}}
        """.formatted(repository, remote);
    saveNexusRepository(config, "/service/rest/v1/repositories/yum/proxy", repository, reference);
    saveKkRepoProxy(config, repository, "yum-proxy", remote);
    ProxyStreamingCompatibility.enable(config.nexusPlus.repository(repository, ""));
    byte[] expected = download(fixture);
    Exchange coldReference = get(config.nexus.repository(repository, path));
    Exchange coldCandidate = get(config.nexusPlus.repository(repository, path));
    assertBodyMatches("streaming Yum RPM", coldReference, coldCandidate, expected);
    assertEquals(sha256(expected), sha256(coldCandidate.body()));
    assertPackageHeadMatches("streaming Yum RPM HEAD",
        head(config.nexus.repository(repository, path)), head(config.nexusPlus.repository(repository, path)));
    assertBodyMatches("repeated Yum RPM", get(config.nexus.repository(repository, path)),
        get(config.nexusPlus.repository(repository, path)), expected);
  }

  @Test
  void yumHostedRpmRangesMatchNexusWhenWriteEnabled() throws Exception {
    CompatConfig config = CompatConfig.load();
    assumeLiveEndpoints(config);
    assumeTrue(config.writeEnabled() && config.setupEnabled(), "Enable writes and setup for Yum range checks");
    byte[] rpm = download(config.yumFixtureUrl());
    int start = rpm.length - 32;
    byte[] tail = Arrays.copyOfRange(rpm, start, rpm.length);
    String repository = "yum-range-" + System.currentTimeMillis();
    String collection = "/service/rest/v1/repositories/yum/hosted";
    byte[] settings = """
        {"name":"%s","online":true,
         "storage":{"blobStoreName":"default","strictContentTypeValidation":true,"writePolicy":"ALLOW_ONCE"},
         "yum":{"repodataDepth":0,"deployPolicy":"STRICT"}}
        """.formatted(repository).getBytes(StandardCharsets.UTF_8);
    for (Endpoint endpoint : List.of(config.nexus, config.nexusPlus)) {
      assert2xx(endpoint.name() + " create Yum repository",
          post(endpoint.raw(collection), settings, "application/json"));
      try {
        for (String file : List.of("standard-1-1.noarch.rpm", "upper-1-1.noarch.RPM",
            "source-1-1.src.srpm", "delta-1-1.noarch.drpm")) {
          String path = "Packages/" + file;
          String label = endpoint.name() + " " + path;
          assertEquals(200, put(endpoint.repository(repository, path), rpm, "application/x-rpm").status(), label);
          try {
            Exchange range = get(endpoint.repository(repository, path).header("Range", "bytes=" + start + "-"));
            assertEquals(206, range.status(), label);
            assertEquals("bytes " + start + "-" + (rpm.length - 1) + "/" + rpm.length,
                range.contentRange().orElseThrow(), label);
            assertEquals(Integer.toString(tail.length), range.contentLength().orElseThrow(), label);
            assertArrayEquals(tail, range.body(), label);
          } finally {
            send(endpoint.repository(repository, path).DELETE());
          }
        }
      } finally {
        send(endpoint.raw("/service/rest/v1/repositories/" + repository).DELETE());
      }
    }
  }

  @Test
  void repeatedYumMigrationRefreshesMavenMetadataChecksums() throws Exception {
    CompatConfig config = CompatConfig.load();
    assumeTrue(config.writeEnabled() && config.setupEnabled() && Boolean.parseBoolean(
        setting("compat.yum.migration.enabled", "COMPAT_YUM_MIGRATION_ENABLED").orElse("false")),
        "Enable Yum migration checks with a script-enabled Nexus reference");
    assumeLiveEndpoints(config);
    String repository = "yum-migration-" + Long.toUnsignedString(System.nanoTime());
    String collection = "/service/rest/v1/repositories/yum/hosted";
    byte[] settings = """
        {"name":"%s","online":true,
         "storage":{"blobStoreName":"default","strictContentTypeValidation":false,"writePolicy":"ALLOW"},
         "yum":{"repodataDepth":0,"deployPolicy":"PERMISSIVE"}}
        """.formatted(repository).getBytes(StandardCharsets.UTF_8);
    String path = "org/acme/dist/maven-metadata.xml";
    Map<String, String> checksums = Map.of(
        ".md5", "MD5", ".sha1", "SHA-1", ".sha256", "SHA-256", ".sha512", "SHA-512");
    List<Endpoint> created = new ArrayList<>();
    try {
      for (Endpoint endpoint : List.of(config.nexus, config.nexusPlus)) {
        assert2xx("create " + endpoint.name(), post(endpoint.raw(collection), settings, "application/json"));
        created.add(endpoint);
      }
      byte[] request = MAPPER.writeValueAsBytes(Map.of(
          "sourceBaseUrl", setting("compat.yum.migration.sourceUrl", "YUM_MIGRATION_SOURCE_URL")
              .orElse(config.nexus.baseUrl().orElseThrow()),
          "sourceUsername", config.nexus.username().orElseThrow(),
          "sourcePassword", config.nexus.password().orElseThrow(),
          "repositories", List.of(repository), "checksumValidation", true));
      // Publish a same-length change, repeat unchanged, then repair just one stale target file.
      // Pass 5 transfers while a publisher has replaced the XML but not yet its checksums.
      // Pass 6 runs after that publisher has finished, and has nothing left to copy.
      // Pass 7 finds the same outdated SHA-1 file on both servers.
      for (int pass = 1; pass <= 7; pass++) {
        byte[] xml = yumMetadata(Math.min(pass, 2));
        if (pass <= 2) {
          assert2xx("upload XML", put(config.nexus.repository(repository, path), xml, "application/xml"));
          for (var checksum : checksums.entrySet()) {
            String file = path + checksum.getKey();
            assert2xx("upload " + file, put(config.nexus.repository(repository, file),
                checksumBytes(checksum.getValue(), xml), "text/plain"));
          }
        } else if (pass == 4) {
          assert2xx("replace target SHA-1", put(config.nexusPlus.repository(repository, path + ".sha1"),
              "0".repeat(40).getBytes(StandardCharsets.US_ASCII), "text/plain"));
        } else if (pass == 5) {
          xml = yumMetadata(3);
          assert2xx("upload XML", put(config.nexus.repository(repository, path), xml, "application/xml"));
        } else if (pass == 6) {
          xml = yumMetadata(10);
          for (var checksum : checksums.entrySet()) {
            assert2xx("finish publishing", put(config.nexus.repository(repository, path + checksum.getKey()),
                checksumBytes(checksum.getValue(), xml), "text/plain"));
          }
        } else if (pass == 7) {
          xml = yumMetadata(10);
          for (Endpoint endpoint : created) {
            assert2xx("outdated SHA-1", put(endpoint.repository(repository, path + ".sha1"),
                "0".repeat(40).getBytes(StandardCharsets.US_ASCII), "text/plain"));
          }
        }

        String api = "/internal/migration/nexus/repository-data";
        Exchange started = post(config.nexusPlus.raw(api + "/start"), request, "application/json");
        assert2xx("start migration", started);
        long jobId = MAPPER.readTree(started.body()).path("jobId").asLong();
        assertTrue(jobId > 0);
        String job = api + "/jobs/" + jobId;
        JsonNode discovery = awaitYumMigration(config.nexusPlus, job, false);
        long pending = discovery.path("discoveredAssets").asLong() - discovery.path("migratedAssets").asLong();
        assertEquals(switch (pass) {
          case 3, 6 -> 0;
          case 4, 5, 7 -> 1;
          default -> 5;
        }, pending, "pending transfers after discovery on pass " + pass);
        if (pass == 5) {
          // The source publishes a longer XML between discovery and the downloads.
          xml = yumMetadata(10);
          assert2xx("upload XML", put(config.nexus.repository(repository, path), xml, "application/xml"));
        }
        transferYumPackages(config.nexusPlus, job, pending);

        Exchange migrated = get(config.nexusPlus.repository(repository, path));
        assertBodyMatches("XML pass " + pass, get(config.nexus.repository(repository, path)), migrated, xml);
        boolean published = pass != 5 && pass != 7;
        assertAll("checksums for pass " + pass, checksums.entrySet().stream().map(checksum -> () -> {
          String file = path + checksum.getKey();
          if (!published) {
            assertArrayEquals(checksumBytes(checksum.getValue(), migrated.body()),
                get(config.nexusPlus.repository(repository, file)).body(), file);
            return;
          }
          assertBodyMatches(file, get(config.nexus.repository(repository, file)),
              get(config.nexusPlus.repository(repository, file)), checksumBytes(checksum.getValue(), migrated.body()));
        }));
      }
    } finally {
      for (Endpoint endpoint : created) {
        for (String suffix : checksums.keySet()) {
          send(endpoint.repository(repository, path + suffix).DELETE());
        }
        send(endpoint.repository(repository, path).DELETE());
        send(endpoint.raw("/service/rest/v1/repositories/" + repository).DELETE());
      }
    }
  }

  /** Files that generation cannot reproduce must arrive with their own names and bytes. */
  private static Map<String, byte[]> verbatimYumFiles(byte[] xml) throws Exception {
    byte[] sha1 = checksumBytes("SHA-1", xml);
    byte[] withNewline = java.util.Arrays.copyOf(sha1, 41);
    withNewline[40] = '\n';
    byte[] sameLength = sha1.clone();
    sameLength[39] = '\n';
    return Map.of(
        "verbatim/maven-metadata.xml", xml,
        "verbatim/maven-metadata.xml.sha1", withNewline,
        "verbatim/maven-metadata.xml.SHA256", checksumBytes("SHA-256", xml),
        "short/maven-metadata.xml", xml,
        "short/maven-metadata.xml.sha1", sameLength,
        "standalone/maven-metadata.xml.sha1", sha1);
  }

  private static byte[] yumMetadata(int version) {
    return ("<metadata><version>" + version + "</version></metadata>").getBytes(StandardCharsets.UTF_8);
  }

  private static byte[] checksumBytes(String algorithm, byte[] xml) throws Exception {
    return HexFormat.of().formatHex(MessageDigest.getInstance(algorithm).digest(xml))
        .getBytes(StandardCharsets.US_ASCII);
  }

  private static JsonNode awaitYumMigration(Endpoint target, String job, boolean packages) throws Exception {
    long deadline = System.nanoTime() + Duration.ofMinutes(2).toNanos();
    do {
      Exchange response = get(target.raw(job));
      assert2xx("migration status", response);
      JsonNode status = MAPPER.readTree(response.body());
      assertEquals(0, status.path("failedAssets").asLong(), "asset migration failed");
      String state = status.path("repositoryJobs").path(0).path("status").asText();
      assertFalse(state.equals("failed"), "metadata migration failed");
      boolean discovered = status.path("discoveredAssets").asLong() > 0
          && !state.equals("discovering") && !state.equals("pending");
      if (packages ? "finished".equals(status.path("status").asText()) : discovered) {
        return status;
      }
      Thread.sleep(250);
    } while (System.nanoTime() < deadline);
    throw new AssertionError("Timed out waiting for Yum migration " + job);
  }

  @Test
  void yumMigrationKeepsChecksumFilesThatCannotBeGenerated() throws Exception {
    CompatConfig config = CompatConfig.load();
    assumeTrue(config.writeEnabled() && config.setupEnabled() && Boolean.parseBoolean(
        setting("compat.yum.migration.enabled", "COMPAT_YUM_MIGRATION_ENABLED").orElse("false")),
        "Enable Yum migration checks with a script-enabled Nexus reference");
    assumeLiveEndpoints(config);
    String repository = "yum-verbatim-" + Long.toUnsignedString(System.nanoTime());
    Map<String, byte[]> files = verbatimYumFiles(yumMetadata(1));
    String targetOnly = "short/maven-metadata.xml.md5";
    String collection = "/service/rest/v1/repositories/yum/hosted";
    byte[] settings = """
        {"name":"%s","online":true,
         "storage":{"blobStoreName":"default","strictContentTypeValidation":false,"writePolicy":"ALLOW"},
         "yum":{"repodataDepth":0,"deployPolicy":"PERMISSIVE"}}
        """.formatted(repository).getBytes(StandardCharsets.UTF_8);
    List<Endpoint> created = new ArrayList<>();
    try {
      for (Endpoint endpoint : List.of(config.nexus, config.nexusPlus)) {
        assert2xx("create " + endpoint.name(), post(endpoint.raw(collection), settings, "application/json"));
        created.add(endpoint);
      }
      for (var file : files.entrySet()) {
        assert2xx("upload " + file.getKey(),
            put(config.nexus.repository(repository, file.getKey()), file.getValue(), "text/plain"));
      }
      assertEquals(files.size(), migrateYum(config, repository), "pending transfers of the first import");
      assertEquals(0, migrateYum(config, repository), "pending transfers of the unchanged import");
      assertAll(files.entrySet().stream().map(file -> () -> assertBodyMatches(file.getKey(),
          get(config.nexus.repository(repository, file.getKey())),
          get(config.nexusPlus.repository(repository, file.getKey())), file.getValue())));
      for (String absent : List.of("verbatim/maven-metadata.xml.md5", "verbatim/maven-metadata.xml.sha512",
          "verbatim/maven-metadata.xml.sha256", "standalone/maven-metadata.xml")) {
        assertEquals(404, get(config.nexusPlus.repository(repository, absent)).status(), absent);
      }
      // The XML did not change, and the source does not have this file.
      assert2xx("outdated MD5", put(config.nexusPlus.repository(repository, targetOnly),
          "0".repeat(32).getBytes(StandardCharsets.US_ASCII), "text/plain"));
      assertEquals(1, migrateYum(config, repository), "pending transfers of the repair");
      assertArrayEquals(checksumBytes("MD5", yumMetadata(1)),
          get(config.nexusPlus.repository(repository, targetOnly)).body());
      assertEquals(0, migrateYum(config, repository), "pending transfers after the repair");
    } finally {
      for (Endpoint endpoint : created) {
        for (String file : files.keySet()) send(endpoint.repository(repository, file).DELETE());
        send(endpoint.repository(repository, targetOnly).DELETE());
        send(endpoint.raw("/service/rest/v1/repositories/" + repository).DELETE());
      }
    }
  }

  /** Runs one import to its end. Returns the number of transfers that were pending after discovery. */
  private static long migrateYum(CompatConfig config, String repository) throws Exception {
    String api = "/internal/migration/nexus/repository-data";
    Exchange started = post(config.nexusPlus.raw(api + "/start"), MAPPER.writeValueAsBytes(Map.of(
        "sourceBaseUrl", setting("compat.yum.migration.sourceUrl", "YUM_MIGRATION_SOURCE_URL")
            .orElse(config.nexus.baseUrl().orElseThrow()),
        "sourceUsername", config.nexus.username().orElseThrow(),
        "sourcePassword", config.nexus.password().orElseThrow(),
        "repositories", List.of(repository), "checksumValidation", true)), "application/json");
    assert2xx("start migration", started);
    String job = api + "/jobs/" + MAPPER.readTree(started.body()).path("jobId").asLong();
    JsonNode discovery = awaitYumMigration(config.nexusPlus, job, false);
    long pending = discovery.path("discoveredAssets").asLong() - discovery.path("migratedAssets").asLong();
    transferYumPackages(config.nexusPlus, job, pending);
    return pending;
  }

  /** Discovery finishes a job without pending transfers. A package run of it could end after the next change. */
  private static void transferYumPackages(Endpoint target, String job, long pending) throws Exception {
    if (pending == 0) return;
    assert2xx("start package transfer", send(target.raw(job + "/packages/start")
        .POST(HttpRequest.BodyPublishers.noBody())));
    awaitYumMigration(target, job, true);
  }

  @Test
  void yumHostedDeployPolicyMatchesNexusWhenWriteEnabled() throws Exception {
    CompatConfig config = CompatConfig.load();
    assumeLiveEndpoints(config);
    assumeTrue(config.writeEnabled() && config.setupEnabled(), "Enable writes and setup for Yum policy checks");
    String repository = "yum-policy-" + System.currentTimeMillis();
    String collection = "/service/rest/v1/repositories/yum/hosted";
    String resource = collection + "/" + repository;
    String path = "org/acme/demo/maven-metadata.xml";
    byte[] first = "<metadata/>".getBytes(StandardCharsets.UTF_8);
    byte[] second = "<metadata><version>2</version></metadata>".getBytes(StandardCharsets.UTF_8);
    String template = """
        {"name":"%s","online":true,
         "storage":{"blobStoreName":"default","strictContentTypeValidation":false,"writePolicy":"ALLOW_ONCE"},
         "yum":{"repodataDepth":0,"deployPolicy":"%s"}}
        """;
    for (Endpoint endpoint : List.of(config.nexus, config.nexusPlus)) {
      try {
        for (String policy : List.of("STRICT", "PERMISSIVE")) {
          boolean strict = "STRICT".equals(policy);
          HttpRequest.BodyPublisher body = HttpRequest.BodyPublishers.ofString(template.formatted(repository, policy));
          HttpRequest.Builder request = endpoint.raw(strict ? collection : resource)
              .header("Content-Type", "application/json");
          assert2xx(endpoint.name() + " " + policy, send(strict ? request.POST(body) : request.PUT(body)));
          Exchange settings = get(endpoint.raw(resource));
          assertEquals(200, settings.status());
          assertEquals(policy, MAPPER.readTree(settings.body()).path("yum").path("deployPolicy").asText());
          assertEquals(strict ? 400 : 200, put(endpoint.repository(repository, path), first,
              "application/xml").status(), endpoint.name() + " " + policy);
          if (strict) {
            assertEquals(404, get(endpoint.repository(repository, path)).status());
            assertEquals(200, put(endpoint.repository(repository, "repodata/comps.xml"),
                "<comps/>".getBytes(StandardCharsets.UTF_8), "application/xml").status());
          }
        }
        assertEquals(200, put(endpoint.repository(repository, path), second, "application/xml").status());
        assertArrayEquals(second, get(endpoint.repository(repository, path)).body());
      } finally {
        send(endpoint.repository(repository, path).DELETE());
        send(endpoint.repository(repository, "repodata/comps.xml").DELETE());
        send(endpoint.raw("/service/rest/v1/repositories/" + repository).DELETE());
      }
    }
  }

  @Test
  void yumHostedSubdirectoryRepodataMatchesNexusWhenWriteEnabled() throws Exception {
    CompatConfig config = CompatConfig.load();
    assumeLiveEndpoints(config);
    assumeTrue(config.writeEnabled() && config.setupEnabled(),
        "Enable live writes and repository setup for Yum repodata-depth compatibility");
    String repository = "yum-depth-" + System.currentTimeMillis();
    String groupRepository = repository + "-group";
    byte[] rpm = download(config.yumFixtureUrl());
    String filename = fileName(config.yumFixtureUrl());
    try {
      saveNexusRepository(config, "/service/rest/v1/repositories/yum/hosted", repository, """
          {"name":"%s","online":true,"storage":{"blobStoreName":"default","strictContentTypeValidation":true,"writePolicy":"allow"},"yum":{"repodataDepth":1}}
          """.formatted(repository));
      saveKkRepoRepository(config, repository, """
          {"name":"%s","recipe":"yum-hosted","online":true,"blobStoreName":"default","hosted":{"writePolicy":"ALLOW"},"yum":{"repodataDepth":1}}
          """.formatted(repository));
      var signing = AptCompatibilityFixtures.signingKey("Yum metadata fixture <yum@example.invalid>");
      var group = MAPPER.createObjectNode().put("name", groupRepository).put("online", true);
      group.putObject("storage").put("blobStoreName", "default").put("strictContentTypeValidation", true);
      group.putObject("group").putArray("memberNames").add(repository);
      group.putObject("yumSigning").put("keypair", signing.privateArmor());
      for (Endpoint endpoint : List.of(config.nexus, config.nexusPlus)) {
        String path = "/service/rest/v1/repositories/yum/group";
        byte[] body = MAPPER.writeValueAsBytes(group);
        assertEquals(201, send(endpoint.raw(path).header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofByteArray(body))).status());
        assertEquals(204, send(endpoint.raw(path + "/" + groupRepository).header("Content-Type", "application/json")
            .PUT(HttpRequest.BodyPublishers.ofByteArray(body))).status());
        assertEquals(400, put(endpoint.repository(repository, filename), rpm,
            "application/x-rpm").status(), endpoint.name() + " rejects shallow RPM paths");
        // Two independent release roots, with a deeper RPM path in the second one.
        for (String prefix : List.of("fedora-44/", "fedora-45/Packages/")) {
          assertEquals(200, put(endpoint.repository(repository, prefix + filename), rpm,
              "application/x-rpm").status(), endpoint.name() + " upload");
        }
      }
      for (Endpoint endpoint : List.of(config.nexus, config.nexusPlus)) {
        for (String readRepository : List.of(repository, groupRepository)) {
          for (String release : List.of("fedora-44/", "fedora-45/")) {
            Exchange repomd = null;
            for (int attempt = 0; attempt < 90; attempt++) {
              repomd = get(endpoint.repository(readRepository, release + "repodata/repomd.xml"));
              if (repomd.status() == 200) break;
              Thread.sleep(1000);
            }
            assertEquals(200, repomd.status(), endpoint.name() + " " + release + "repomd");
            if (readRepository.equals(groupRepository)) {
              Exchange signature = get(endpoint.repository(readRepository, release + "repodata/repomd.xml.asc"));
              assertEquals(200, signature.status(), endpoint.name() + " " + release + "detached signature");
              assertTrue(AptCompatibilityFixtures.verifyDetached(repomd.body(), signature.body(), signing.publicArmor()));
            }
            var metadata = javax.xml.parsers.DocumentBuilderFactory.newInstance()
                .newDocumentBuilder().parse(new ByteArrayInputStream(repomd.body()));
            var entries = metadata.getElementsByTagName("data");
            boolean foundPrimary = false;
            for (int i = 0; i < entries.getLength(); i++) {
              var entry = (org.w3c.dom.Element) entries.item(i);
              if (!"primary".equals(entry.getAttribute("type"))) continue;
              foundPrimary = true;
              String href = ((org.w3c.dom.Element) entry.getElementsByTagName("location").item(0))
                  .getAttribute("href");
              Exchange primary = get(endpoint.repository(readRepository, release + href));
              assertEquals(200, primary.status());
              assertEquals(entry.getElementsByTagName("checksum").item(0).getTextContent(), sha256(primary.body()));
              byte[] xml = new GZIPInputStream(new ByteArrayInputStream(primary.body())).readAllBytes();
              assertEquals(entry.getElementsByTagName("open-checksum").item(0).getTextContent(), sha256(xml));
              var packages = javax.xml.parsers.DocumentBuilderFactory.newInstance()
                  .newDocumentBuilder().parse(new ByteArrayInputStream(xml));
              var locations = packages.getElementsByTagName("location");
              assertEquals(1, locations.getLength(), endpoint.name() + " release isolation");
              String packageHref = ((org.w3c.dom.Element) locations.item(0)).getAttribute("href");
              assertEquals((release.equals("fedora-45/") ? "Packages/" : "") + filename, packageHref);
              assertArrayEquals(rpm, get(endpoint.repository(readRepository, release + packageHref)).body());
            }
            assertTrue(foundPrimary, endpoint.name() + " primary metadata entry");
          }
        }
        // Changing one metadata root must not republish an unrelated release's snapshot.
        Exchange untouched = get(endpoint.repository(repository, "fedora-44/repodata/repomd.xml"));
        Thread.sleep(1100); // repomd timestamps use seconds; an unrelated rebuild must be observable.
        int deleteStatus = send(endpoint.repository(repository, "fedora-45/Packages/" + filename)
            .DELETE()).status();
        // Both 200 and 204 are successful synchronous HTTP DELETE responses.
        assertTrue(deleteStatus == 200 || deleteStatus == 204, endpoint.name() + " delete last RPM: " + deleteStatus);
        boolean removed = false;
        for (int attempt = 0; attempt < 90; attempt++) {
          Exchange changed = get(endpoint.repository(repository, "fedora-45/repodata/repomd.xml"));
          if (changed.status() == 404) {
            // Nexus removes the empty root; kkRepo retains its existing empty-index behavior.
            removed = true;
            break;
          }
          if (changed.status() == 200) {
            var metadata = javax.xml.parsers.DocumentBuilderFactory.newInstance()
                .newDocumentBuilder().parse(new ByteArrayInputStream(changed.body()));
            var entries = metadata.getElementsByTagName("data");
            for (int i = 0; i < entries.getLength(); i++) {
              var entry = (org.w3c.dom.Element) entries.item(i);
              if (!"primary".equals(entry.getAttribute("type"))) continue;
              String href = ((org.w3c.dom.Element) entry.getElementsByTagName("location").item(0))
                  .getAttribute("href");
              Exchange primary = get(endpoint.repository(repository, "fedora-45/" + href));
              if (primary.status() != 200) continue;
              try (var input = new GZIPInputStream(new ByteArrayInputStream(primary.body()))) {
                var packages = javax.xml.parsers.DocumentBuilderFactory.newInstance()
                    .newDocumentBuilder().parse(input);
                removed = packages.getElementsByTagName("package").getLength() == 0;
              }
            }
          }
          if (removed) break;
          Thread.sleep(1000);
        }
        assertTrue(removed, endpoint.name() + " stops advertising deleted RPM");
        assertArrayEquals(untouched.body(),
            get(endpoint.repository(repository, "fedora-44/repodata/repomd.xml")).body(),
            endpoint.name() + " preserves the untouched release index");
      }
    } finally {
      send(config.nexus.raw("/service/rest/v1/repositories/" + groupRepository).DELETE());
      send(config.nexusPlus.raw("/internal/repositories/" + groupRepository).DELETE());
      send(config.nexus.raw("/service/rest/v1/repositories/" + repository).DELETE());
      // Like the other write fixtures, retain the non-empty candidate hosted repository until instance teardown.
    }
  }

  @Test
  void emptyYumHostedRepositoryCanBeDeletedWithoutDeletingRepodata() throws Exception {
    CompatConfig config = CompatConfig.load();
    assumeLiveEndpoints(config);
    assumeTrue(config.writeEnabled() && config.setupEnabled(),
        "Enable live writes and repository setup for Yum deletion compatibility");
    byte[] rpm = download(config.yumFixtureUrl());
    for (int depth : List.of(0, 1)) {
      String repository = "yum-delete-" + depth + "-" + System.currentTimeMillis();
      String root = depth == 0 ? "" : "release/";
      String path = root + "Packages/" + fileName(config.yumFixtureUrl());
      try {
        saveNexusRepository(config, "/service/rest/v1/repositories/yum/hosted", repository, """
            {"name":"%s","online":true,"storage":{"blobStoreName":"default","strictContentTypeValidation":true,"writePolicy":"allow"},"yum":{"repodataDepth":%d}}
            """.formatted(repository, depth));
        saveKkRepoRepository(config, repository, """
            {"name":"%s","recipe":"yum-hosted","online":true,"blobStoreName":"default","hosted":{"writePolicy":"ALLOW"},"yum":{"repodataDepth":%d}}
            """.formatted(repository, depth));
        for (Endpoint endpoint : List.of(config.nexus, config.nexusPlus)) {
          assertEquals(200, put(endpoint.repository(repository, path), rpm, "application/x-rpm").status());
          Exchange repomd = null;
          for (int attempt = 0; attempt < 90; attempt++) {
            repomd = get(endpoint.repository(repository, root + "repodata/repomd.xml"));
            if (repomd.status() == 200) break;
            Thread.sleep(1000);
          }
          assertEquals(200, repomd.status(), endpoint.name() + " must have generated metadata");
          int status = send(endpoint.repository(repository, path).DELETE()).status();
          assertTrue(status == 200 || status == 204, endpoint.name() + " RPM deletion");
          assertEquals(404, head(endpoint.repository(repository, path)).status());
        }
        Exchange reference = send(config.nexus.raw("/service/rest/v1/repositories/" + repository).DELETE());
        Exchange candidate = null;
        // A live worker may hold the repository lock; deletion must succeed once it finishes.
        for (int attempt = 0; attempt < 30; attempt++) {
          candidate = send(config.nexusPlus.raw("/internal/repositories/" + repository).DELETE());
          if (candidate.status() != 400) break;
          Thread.sleep(1000);
        }
        assertEquals(204, reference.status());
        assertSameStatus("delete empty Yum hosted repository with managed metadata", reference, candidate);
        assertEquals(404, get(config.nexusPlus.raw("/internal/repositories/" + repository)).status());
      } finally {
        send(config.nexus.raw("/service/rest/v1/repositories/" + repository).DELETE());
        send(config.nexusPlus.raw("/internal/repositories/" + repository).DELETE());
      }
    }
  }

  private static void assumeLiveEndpoints(CompatConfig config) {
    assumeTrue(config.referenceReachable(),
        "Reference Nexus is not reachable; start the fixed Nexus endpoint or override NEXUS_COMPAT_BASE_URL");
    assumeTrue(config.candidateReachable(),
        "kkrepo dev is not reachable; start it with scripts/dev.sh or override KKREPO_COMPAT_BASE_URL");
  }

  private static void assertNugetProxyRead(
      CompatConfig config,
      String referenceRepository,
      String candidateRepository) throws Exception {
    Map<String, Object> referenceIndex = getJson(config.nexus.repository(referenceRepository, "index.json"));
    Map<String, Object> candidateIndex = getJson(config.nexusPlus.repository(candidateRepository, "index.json"));
    assertNugetServiceIndexShape(referenceRepository + " service index", referenceIndex, candidateIndex, false);

    String referencePackageBase = nugetResourceBase(referenceIndex, "PackageBaseAddress");
    String candidatePackageBase = nugetResourceBase(candidateIndex, "PackageBaseAddress");
    String versionIndexSuffix = config.nugetReadPackageLower() + "/index.json";
    Map<String, Object> referenceVersions = getJson(config.nexus.absolute(
        appendPath(referencePackageBase, versionIndexSuffix)));
    Map<String, Object> candidateVersions = getJson(config.nexusPlus.absolute(
        appendPath(candidatePackageBase, versionIndexSuffix)));
    assertVersionsContain("reference NuGet version index", referenceVersions, config.nugetReadVersion());
    assertVersionsContain("kkrepo NuGet version index", candidateVersions, config.nugetReadVersion());

    String packageSuffix = config.nugetReadPackageLower() + "/" + config.nugetReadVersionLower()
        + "/" + config.nugetReadPackageLower() + "." + config.nugetReadVersionLower() + ".nupkg";
    assertPackageHeadMatches("NuGet proxy package HEAD",
        head(config.nexus.absolute(appendPath(referencePackageBase, packageSuffix))),
        head(config.nexusPlus.absolute(appendPath(candidatePackageBase, packageSuffix))));
  }

  private static void assertRubyRepositoryRootMatches(CompatConfig config, String repository)
      throws Exception {
    Exchange referenceBare = get(config.nexus.repositoryRoot(repository, false));
    Exchange candidateBare = get(config.nexusPlus.repositoryRoot(repository, false));
    assertSameStatus("RubyGems " + repository + " bare root GET", referenceBare, candidateBare);
    assertEquals(400, candidateBare.status(), "kkrepo RubyGems bare root GET status");
    assertContentTypeMatches(referenceBare, candidateBare,
        "RubyGems " + repository + " bare root GET content type");
    assertEquals("text/html", normalizedContentType(candidateBare));

    Exchange referenceRoot = get(config.nexus.repositoryRoot(repository, true));
    Exchange candidateRoot = get(config.nexusPlus.repositoryRoot(repository, true));
    assertSameStatus("RubyGems " + repository + " root GET", referenceRoot, candidateRoot);
    assertEquals(200, candidateRoot.status(), "kkrepo RubyGems root GET status");
    assertContentTypeMatches(referenceRoot, candidateRoot,
        "RubyGems " + repository + " root GET content type");
    assertEquals("text/html", normalizedContentType(candidateRoot));
    assertTrue(candidateRoot.bodyText().contains("This rubygems "),
        "kkrepo RubyGems root GET should render the repository HTML page");

    Exchange referenceBareHead = head(config.nexus.repositoryRoot(repository, false));
    Exchange candidateBareHead = head(config.nexusPlus.repositoryRoot(repository, false));
    assertSameStatus("RubyGems " + repository + " bare root HEAD",
        referenceBareHead, candidateBareHead);
    assertContentTypeMatches(referenceBareHead, candidateBareHead,
        "RubyGems " + repository + " bare root HEAD content type");

    Exchange referenceRootHead = head(config.nexus.repositoryRoot(repository, true));
    Exchange candidateRootHead = head(config.nexusPlus.repositoryRoot(repository, true));
    assertSameStatus("RubyGems " + repository + " root HEAD", referenceRootHead, candidateRootHead);
    assertContentTypeMatches(referenceRootHead, candidateRootHead,
        "RubyGems " + repository + " root HEAD content type");
  }

  private static void assertNugetServiceIndexShape(
      String label, Exchange reference, Exchange candidate, boolean requirePublish)
      throws Exception {
    assertSameStatus(label, reference, candidate);
    assert2xx(label + " reference", reference);
    assert2xx(label + " candidate", candidate);
    assertNugetServiceIndexShape(label,
        MAPPER.readValue(reference.body(), MAP_TYPE),
        MAPPER.readValue(candidate.body(), MAP_TYPE),
        requirePublish);
  }

  private static void assertNugetServiceIndexShape(
      String label, Map<String, Object> reference, Map<String, Object> candidate, boolean requirePublish) {
    assertEquals(reference.get("version"), candidate.get("version"), label + " version");
    Set<String> required = requirePublish
        ? Set.of("PackageBaseAddress", "SearchQueryService", "RegistrationsBaseUrl", "PackagePublish")
        : Set.of("PackageBaseAddress", "SearchQueryService", "RegistrationsBaseUrl");
    for (String type : required) {
      assertTrue(nugetResourceTypes(reference).stream().anyMatch(value -> value.startsWith(type)),
          label + " reference missing " + type);
      assertTrue(nugetResourceTypes(candidate).stream().anyMatch(value -> value.startsWith(type)),
          label + " candidate missing " + type);
    }
  }

  @SuppressWarnings("unchecked")
  private static List<String> nugetResourceTypes(Map<String, Object> index) {
    Object raw = index.get("resources");
    assertTrue(raw instanceof List<?>, "NuGet service index resources must be a list");
    return ((List<Object>) raw).stream()
        .filter(Map.class::isInstance)
        .map(Map.class::cast)
        .map(resource -> String.valueOf(resource.get("@type")))
        .toList();
  }

  @SuppressWarnings("unchecked")
  private static String nugetResourceBase(Map<String, Object> index, String typePrefix) {
    Object raw = index.get("resources");
    assertTrue(raw instanceof List<?>, "NuGet service index resources must be a list");
    for (Object item : (List<Object>) raw) {
      if (item instanceof Map<?, ?> resource
          && String.valueOf(resource.get("@type")).startsWith(typePrefix)) {
        String id = String.valueOf(resource.get("@id"));
        assertFalse(id == null || id.isBlank(), "NuGet resource " + typePrefix + " must expose @id");
        return id;
      }
    }
    throw new AssertionError("NuGet service index missing resource " + typePrefix);
  }

  @SuppressWarnings("unchecked")
  private static void assertVersionsContain(String label, Map<String, Object> doc, String version) {
    Object raw = doc.get("versions");
    assertTrue(raw instanceof List<?>, label + " versions must be a list: " + doc);
    assertTrue(((List<Object>) raw).stream().map(String::valueOf).anyMatch(version::equalsIgnoreCase),
        label + " should contain " + version + ": " + raw);
  }

  private static void assertPackageHeadMatches(String label, Exchange reference, Exchange candidate) {
    assertSameStatus(label, reference, candidate);
    assertEquals(200, candidate.status(), label + " candidate status");
    assertContentTypeMatches(reference, candidate, label + " content type");
    if (reference.contentLength().isPresent() && candidate.contentLength().isPresent()) {
      assertEquals(reference.contentLength().get(), candidate.contentLength().get(),
          label + " content length");
    }
  }

  private static void waitForRubyVersions(Endpoint endpoint, String repository, GemFixture fixture)
      throws Exception {
    for (int attempt = 0; attempt < 90; attempt++) {
      Exchange response = get(endpoint.repository(repository, "versions"));
      if (response.status() == 200 && response.bodyText().contains(fixture.name() + " " + fixture.version() + " ")) return;
      Thread.sleep(1000L);
    }
    throw new AssertionError(endpoint.name() + " versions did not publish " + fixture.name());
  }

  private static void waitForRubyLatestPlatform(Endpoint endpoint, String repository,
      String version, String platform) throws Exception {
    List<String> expected = List.of("kkrepo-compat-platform-gem", version, platform);
    for (int attempt = 0; attempt < 90; attempt++) {
      Exchange response = get(endpoint.repository(repository, "latest_specs.4.8.gz"));
      if (response.status() == 200) {
        Object decoded = normalizeRubyMarshalValue(new RubyMarshalReader(gunzip(response.body())).read());
        if (decoded instanceof List<?> rows && rows.contains(expected)) return;
      }
      Thread.sleep(1000L);
    }
    throw new AssertionError(endpoint.name() + " latest index did not publish " + expected);
  }

  private static Exchange waitForRubySpecs(Endpoint endpoint, String repository, GemFixture fixture)
      throws Exception {
    Exchange last = null;
    AssertionError lastError = null;
    for (int attempt = 0; attempt < 12; attempt++) {
      last = get(endpoint.repository(repository, "specs.4.8.gz"));
      try {
        assertRubySpecsContain(endpoint.name() + " RubyGems specs", last, fixture);
        return last;
      } catch (AssertionError e) {
        lastError = e;
        Thread.sleep(500L);
      }
    }
    if (lastError != null) throw lastError;
    return last == null ? get(endpoint.repository(repository, "specs.4.8.gz")) : last;
  }

  private static void assertRubySpecsContain(
      String label, Exchange reference, Exchange candidate, GemFixture fixture) throws Exception {
    assertSameStatus(label, reference, candidate);
    assertRubySpecsContain(label + " reference", reference, fixture);
    assertRubySpecsContain(label + " candidate", candidate, fixture);
  }

  private static void assertRubySpecsContain(String label, Exchange exchange, GemFixture fixture) throws Exception {
    assert2xx(label, exchange);
    String body = new String(gunzip(exchange.body()), StandardCharsets.ISO_8859_1);
    assertTrue(body.contains(fixture.name()), label + " should contain " + fixture.name());
    assertTrue(body.contains(fixture.version()), label + " should contain " + fixture.version());
  }

  private static void assertRubyCompactInfoContainsChecksum(
      String label, Exchange exchange, GemFixture fixture) throws Exception {
    assert2xx(label, exchange);
    String body = exchange.bodyText();
    String expectedLine = fixture.version() + " " + fixture.dependencyName()
        + ":" + String.join("&", fixture.dependencyRequirements())
        + "|checksum:" + sha256(fixture.bytes());
    assertTrue(body.contains(expectedLine), label + " should contain " + expectedLine + ": " + body);
  }

  private static void assertRubyDependenciesMatch(
      String label, Exchange reference, Exchange candidate, GemFixture fixture) {
    assertSameStatus(label, reference, candidate);
    assert2xx(label + " reference", reference);
    assert2xx(label + " candidate", candidate);
    List<RubyDependency> referenceBody = rubyDependencyApi(reference.body());
    List<RubyDependency> candidateBody = rubyDependencyApi(candidate.body());
    assertEquals(referenceBody.toString(), candidateBody.toString(), label + " normalized Marshal body");
    RubyDependency expected = new RubyDependency(
        fixture.name(), fixture.version(), "ruby", List.of(fixture.dependency()));
    assertTrue(referenceBody.toString().contains(expected.toString()),
        label + " should include fixture dependency: " + referenceBody);
  }

  private static void assertRubyQuickSpecContains(
      String label, Exchange reference, Exchange candidate, GemFixture fixture) throws Exception {
    assertSameStatus(label, reference, candidate);
    assert2xx(label + " reference", reference);
    assert2xx(label + " candidate", candidate);
    RubyQuickSpec referenceSpec = rubyQuickSpec(label + " reference", reference.body());
    RubyQuickSpec candidateSpec = rubyQuickSpec(label + " candidate", candidate.body());
    assertEquals(referenceSpec.comparableFields(), candidateSpec.comparableFields(),
        label + " normalized Gem::Specification fields");
    assertQuickSpecPayload(label + " reference", referenceSpec, fixture);
    assertQuickSpecPayload(label + " candidate", candidateSpec, fixture);
  }

  private static RubyQuickSpec rubyQuickSpec(String label, byte[] deflated) throws Exception {
    Object root = new RubyMarshalReader(inflate(deflated)).read();
    assertTrue(root instanceof RubyUserDefined, label + " root should be user-defined Gem::Specification");
    RubyUserDefined spec = (RubyUserDefined) root;
    assertEquals("Gem::Specification", spec.rubyClass(), label + " root class");
    assertTrue(spec.value() instanceof List<?>, label + " Gem::Specification payload must be a field array");
    List<Object> fields = ((List<?>) spec.value()).stream()
        .map(NugetRubygemsYumRepositoryBlackBoxCompatibilityTest::normalizeRubyMarshalValue)
        .toList();
    assertEquals(19, fields.size(), label + " Gem::Specification field count");
    return new RubyQuickSpec(fields);
  }

  private static void assertQuickSpecPayload(String label, RubyQuickSpec spec, GemFixture fixture) {
    assertEquals(fixture.name(), spec.name(), label + " name");
    assertEquals(fixture.version(), spec.version(), label + " version");
    assertTrue(spec.dependencies().contains(fixture.dependencyName()),
        label + " should contain dependency " + fixture.dependencyName() + ": " + spec.dependencies());
    for (String requirement : fixture.dependencyRequirements()) {
      String[] parts = splitGemRequirement(requirement);
      assertTrue(spec.dependencies().contains(parts[0]), label + " should contain " + parts[0]);
      assertTrue(spec.dependencies().contains(parts[1]), label + " should contain " + parts[1]);
    }
  }

  private static String[] splitGemRequirement(String requirement) {
    int versionStart = 0;
    while (versionStart < requirement.length() && !Character.isDigit(requirement.charAt(versionStart))) {
      versionStart++;
    }
    assertTrue(versionStart > 0 && versionStart < requirement.length(), "invalid gem requirement: " + requirement);
    return new String[] {
        requirement.substring(0, versionStart).trim(),
        requirement.substring(versionStart).trim()
    };
  }

  private static void assertBodyMatches(String label, Exchange reference, Exchange candidate, byte[] expected) {
    assertSameStatus(label, reference, candidate);
    assert2xx(label + " reference", reference);
    assert2xx(label + " candidate", candidate);
    assertArrayEquals(expected, reference.body(), label + " reference body");
    assertArrayEquals(expected, candidate.body(), label + " candidate body");
  }

  private static void ensureNugetRepositories(CompatConfig config) throws Exception {
    saveNexusNugetHosted(config, config.nugetHostedRepository());
    saveNexusNugetProxy(config, config.nugetProxyRepository(), config.nugetRemoteUrl());
    saveNexusNugetGroup(config, config.nugetGroupRepository(),
        List.of(config.nugetHostedRepository(), config.nugetProxyRepository()));

    saveKkRepoHosted(config, config.nugetHostedRepository(), "nuget-hosted");
    saveKkRepoProxy(config, config.nugetProxyRepository(), "nuget-proxy", config.nugetRemoteUrl());
    saveKkRepoGroup(config, config.nugetGroupRepository(), "nuget-group",
        List.of(config.nugetHostedRepository(), config.nugetProxyRepository()));
  }

  private static void ensureRubygemsRepositories(CompatConfig config) throws Exception {
    saveNexusRubygemsHosted(config, config.rubygemsHostedRepository());
    saveNexusRubygemsGroup(config, config.rubygemsGroupRepository(), List.of(config.rubygemsHostedRepository()));

    saveKkRepoHosted(config, config.rubygemsHostedRepository(), "rubygems-hosted");
    saveKkRepoGroup(config, config.rubygemsGroupRepository(), "rubygems-group",
        List.of(config.rubygemsHostedRepository()));
  }

  private static void ensureYumRepositories(CompatConfig config) throws Exception {
    saveNexusYumHosted(config, config.yumHostedRepository());
    saveKkRepoHosted(config, config.yumHostedRepository(), "yum-hosted");
  }

  private static void saveNexusNugetHosted(CompatConfig config, String repository) throws Exception {
    String body = """
        {"name":"%s","online":true,"storage":{"blobStoreName":"default","strictContentTypeValidation":true,"writePolicy":"allow"}}
        """.formatted(repository);
    saveNexusRepository(config, "/service/rest/v1/repositories/nuget/hosted", repository, body);
  }

  private static void saveNexusNugetProxy(CompatConfig config, String repository, String remoteUrl) throws Exception {
    String body = """
        {"name":"%s","online":true,"storage":{"blobStoreName":"default","strictContentTypeValidation":true},"proxy":{"remoteUrl":"%s","contentMaxAge":1440,"metadataMaxAge":1440},"negativeCache":{"enabled":true,"timeToLive":1440},"httpClient":{"blocked":false,"autoBlock":false},"nugetProxy":{"queryCacheItemMaxAge":3600,"nugetVersion":"V3"}}
        """.formatted(repository, remoteUrl);
    saveNexusRepository(config, "/service/rest/v1/repositories/nuget/proxy", repository, body);
  }

  private static void saveNexusNugetGroup(CompatConfig config, String repository, List<String> members)
      throws Exception {
    String body = """
        {"name":"%s","online":true,"storage":{"blobStoreName":"default","strictContentTypeValidation":true},"group":{"memberNames":%s}}
        """.formatted(repository, jsonArray(members));
    saveNexusRepository(config, "/service/rest/v1/repositories/nuget/group", repository, body);
  }

  private static void saveNexusRubygemsHosted(CompatConfig config, String repository) throws Exception {
    String body = """
        {"name":"%s","online":true,"storage":{"blobStoreName":"default","strictContentTypeValidation":true,"writePolicy":"allow"}}
        """.formatted(repository);
    saveNexusRepository(config, "/service/rest/v1/repositories/rubygems/hosted", repository, body);
  }

  private static void saveNexusRubygemsGroup(CompatConfig config, String repository, List<String> members)
      throws Exception {
    String body = """
        {"name":"%s","online":true,"storage":{"blobStoreName":"default","strictContentTypeValidation":true},"group":{"memberNames":%s}}
        """.formatted(repository, jsonArray(members));
    saveNexusRepository(config, "/service/rest/v1/repositories/rubygems/group", repository, body);
  }

  private static void saveNexusYumHosted(CompatConfig config, String repository) throws Exception {
    String body = """
        {"name":"%s","online":true,"storage":{"blobStoreName":"default","strictContentTypeValidation":true,"writePolicy":"allow"},"yum":{"repodataDepth":0}}
        """.formatted(repository);
    saveNexusRepository(config, "/service/rest/v1/repositories/yum/hosted", repository, body);
  }

  private static void saveNexusRepository(
      CompatConfig config, String collectionPath, String repository, String body) throws Exception {
    Exchange existing = send(config.nexus.raw(collectionPath + "/" + repository).GET());
    assertTrue(existing.status() == 200 || existing.status() == 404,
        "lookup Nexus repository " + repository + " status=" + existing.status()
            + " body=" + existing.bodyText());
    if (existing.status() == 200) {
      return;
    }
    HttpRequest.Builder request = config.nexus.raw(existing.status() == 200
            ? collectionPath + "/" + repository
            : collectionPath)
        .header("Content-Type", "application/json")
        .timeout(Duration.ofSeconds(60));
    Exchange saved = send(existing.status() == 200
        ? request.PUT(HttpRequest.BodyPublishers.ofString(body))
        : request.POST(HttpRequest.BodyPublishers.ofString(body)));
    assert2xx("save Nexus repository " + repository, saved);
  }

  private static void saveKkRepoHosted(CompatConfig config, String repository, String recipe)
      throws Exception {
    String body = """
        {"name":"%s","recipe":"%s","online":true,"blobStoreName":"default","strictContentTypeValidation":true,"hosted":{"writePolicy":"ALLOW","versionPolicy":null,"layoutPolicy":null}}
        """.formatted(repository, recipe);
    saveKkRepoRepository(config, repository, body);
  }

  private static void saveKkRepoProxy(
      CompatConfig config, String repository, String recipe, String remoteUrl) throws Exception {
    String body = """
        {"name":"%s","recipe":"%s","online":true,"blobStoreName":"default","strictContentTypeValidation":true,"proxy":{"streamingEnabled":true,"remoteUrl":"%s","contentMaxAgeMinutes":1440,"metadataMaxAgeMinutes":1440,"autoBlock":false}}
        """.formatted(repository, recipe, remoteUrl);
    saveKkRepoRepository(config, repository, body);
  }

  private static void saveKkRepoGroup(
      CompatConfig config, String repository, String recipe, List<String> members) throws Exception {
    String body = """
        {"name":"%s","recipe":"%s","online":true,"blobStoreName":"default","strictContentTypeValidation":true,"group":{"memberNames":%s}}
        """.formatted(repository, recipe, jsonArray(members));
    saveKkRepoRepository(config, repository, body);
  }

  private static void saveKkRepoRepository(CompatConfig config, String repository, String body)
      throws Exception {
    Exchange existing = send(config.nexusPlus.raw("/internal/repositories/" + repository).GET());
    assertTrue(existing.status() == 200 || existing.status() == 404,
        "lookup kkrepo repository " + repository + " status=" + existing.status()
            + " body=" + existing.bodyText());
    HttpRequest.Builder request = config.nexusPlus.raw(existing.status() == 200
            ? "/internal/repositories/" + repository
            : "/internal/repositories")
        .header("Content-Type", "application/json")
        .timeout(Duration.ofSeconds(60));
    Exchange saved = send(existing.status() == 200
        ? request.PUT(HttpRequest.BodyPublishers.ofString(body))
        : request.POST(HttpRequest.BodyPublishers.ofString(body)));
    assert2xx("save kkrepo repository " + repository, saved);
  }

  private static Map<String, Object> getJson(HttpRequest.Builder builder) throws Exception {
    Exchange exchange = get(builder);
    assert2xx("GET JSON " + exchange, exchange);
    return MAPPER.readValue(exchange.body(), MAP_TYPE);
  }

  private static Exchange get(HttpRequest.Builder builder) throws Exception {
    return send(builder.GET());
  }

  private static Exchange head(HttpRequest.Builder builder) throws Exception {
    return send(builder.method("HEAD", HttpRequest.BodyPublishers.noBody()));
  }

  private static Exchange post(HttpRequest.Builder builder, byte[] body, String contentType) throws Exception {
    return send(builder.header("Content-Type", contentType)
        .POST(HttpRequest.BodyPublishers.ofByteArray(body)));
  }

  private static Exchange put(HttpRequest.Builder builder, byte[] body, String contentType) throws Exception {
    return send(builder.header("Content-Type", contentType)
        .PUT(HttpRequest.BodyPublishers.ofByteArray(body)));
  }

  private static Exchange putMultipart(HttpRequest.Builder builder, NugetFixture fixture) throws Exception {
    String boundary = "kkrepo-nuget-compat-" + System.nanoTime();
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    out.write(("--" + boundary + "\r\n").getBytes(StandardCharsets.UTF_8));
    out.write(("Content-Disposition: form-data; name=\"package\"; filename=\"" + fixture.fileName() + "\"\r\n")
        .getBytes(StandardCharsets.UTF_8));
    out.write("Content-Type: application/octet-stream\r\n\r\n".getBytes(StandardCharsets.UTF_8));
    out.write(fixture.bytes());
    out.write(("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));
    return send(builder.header("Content-Type", "multipart/form-data; boundary=" + boundary)
        .PUT(HttpRequest.BodyPublishers.ofByteArray(out.toByteArray())));
  }

  private static Exchange send(HttpRequest.Builder builder) throws Exception {
    HttpResponse<byte[]> response = HTTP.send(
        builder.header("User-Agent", "kkrepo-nuget-rubygems-yum-compat-test/1")
            .timeout(Duration.ofSeconds(120))
            .build(),
        HttpResponse.BodyHandlers.ofByteArray());
    return new Exchange(
        response.statusCode(),
        response.body(),
        response.headers().firstValue("content-type"),
        response.headers().firstValue("content-length"),
        response.headers().firstValue("content-range"));
  }

  private static void assertSameStatus(String label, Exchange reference, Exchange candidate) {
    assertEquals(reference.status(), candidate.status(), label + " status");
  }

  private static void assert2xx(String label, Exchange exchange) {
    assertTrue(exchange.status() >= 200 && exchange.status() < 300,
        label + " expected 2xx but got " + exchange.status()
            + " body=" + exchange.bodyText());
  }

  private static void assertContentTypeMatches(Exchange reference, Exchange candidate, String label) {
    assertEquals(normalizedContentType(reference), normalizedContentType(candidate), label);
  }

  private static String normalizedContentType(Exchange exchange) {
    return exchange.contentType()
        .map(value -> value.split(";", 2)[0].trim().toLowerCase(Locale.ROOT))
        .orElse("");
  }

  private static byte[] gunzip(byte[] bytes) throws Exception {
    try (GZIPInputStream gzip = new GZIPInputStream(new ByteArrayInputStream(bytes))) {
      return gzip.readAllBytes();
    }
  }

  private static byte[] inflate(byte[] bytes) throws Exception {
    try (InflaterInputStream inflater = new InflaterInputStream(new ByteArrayInputStream(bytes))) {
      return inflater.readAllBytes();
    }
  }

  private static String appendPath(String base, String suffix) {
    String result = base == null ? "" : base;
    while (result.endsWith("/")) {
      result = result.substring(0, result.length() - 1);
    }
    String cleanSuffix = suffix == null ? "" : suffix;
    while (cleanSuffix.startsWith("/")) {
      cleanSuffix = cleanSuffix.substring(1);
    }
    return result + "/" + cleanSuffix;
  }

  private static String jsonArray(List<String> values) {
    return "[" + values.stream()
        .map(value -> "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\"")
        .reduce((left, right) -> left + "," + right)
        .orElse("") + "]";
  }

  private static byte[] gzip(byte[] bytes) throws Exception {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    try (GZIPOutputStream gzip = new GZIPOutputStream(out)) {
      gzip.write(bytes);
    }
    return out.toByteArray();
  }

  private static void tarEntry(TarArchiveOutputStream tar, String name, byte[] bytes) throws Exception {
    TarArchiveEntry entry = new TarArchiveEntry(name);
    entry.setSize(bytes.length);
    tar.putArchiveEntry(entry);
    tar.write(bytes);
    tar.closeArchiveEntry();
  }

  private static byte[] download(String url) throws Exception {
    Exchange exchange = get(HttpRequest.newBuilder(URI.create(url)));
    assert2xx("download Yum RPM fixture " + url, exchange);
    assertTrue(exchange.body().length > 0, "downloaded Yum RPM fixture must not be empty");
    return exchange.body();
  }

  private static String fileName(String url) {
    String path = URI.create(url).getPath();
    String fileName = path.substring(path.lastIndexOf('/') + 1);
    assertTrue(fileName.endsWith(".rpm"), "Yum fixture URL must end with .rpm: " + url);
    return fileName;
  }

  private static String sha256(byte[] bytes) throws Exception {
    return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
  }

  private static List<RubyDependency> rubyDependencyApi(byte[] bytes) {
    Object value = new RubyMarshalReader(bytes).read();
    assertTrue(value instanceof List<?>, "RubyGems dependency API body must be a Ruby Marshal array");
    List<RubyDependency> normalized = new ArrayList<>();
    for (Object item : (List<?>) value) {
      assertTrue(item instanceof Map<?, ?>, "RubyGems dependency entry must be a hash: " + item);
      Map<String, Object> entry = new LinkedHashMap<>();
      for (Map.Entry<?, ?> raw : ((Map<?, ?>) item).entrySet()) {
        entry.put(String.valueOf(raw.getKey()), normalizeRubyMarshalValue(raw.getValue()));
      }
      normalized.add(new RubyDependency(
          String.valueOf(entry.get("name")),
          String.valueOf(entry.get("number")),
          String.valueOf(entry.get("platform")),
          rubyDependencyList(entry.get("dependencies"))));
    }
    return normalized;
  }

  private static List<List<String>> rubyDependencyList(Object value) {
    if (value instanceof Map<?, ?> map) {
      return map.entrySet().stream()
          .map(entry -> List.of(String.valueOf(entry.getKey()), String.valueOf(entry.getValue())))
          .toList();
    }
    assertTrue(value instanceof List<?>, "RubyGems dependencies must be a list: " + value);
    List<List<String>> dependencies = new ArrayList<>();
    for (Object item : (List<?>) value) {
      assertTrue(item instanceof List<?>, "RubyGems dependency must be a list: " + item);
      dependencies.add(((List<?>) item).stream().map(String::valueOf).toList());
    }
    return dependencies;
  }

  private static Object normalizeRubyMarshalValue(Object value) {
    return normalizeRubyMarshalValue(value, Collections.newSetFromMap(new IdentityHashMap<>()));
  }

  private static Object normalizeRubyMarshalValue(Object value, Set<Object> active) {
    if (value instanceof List<?> list) {
      if (!active.add(list)) {
        return "<cycle>";
      }
      try {
        return list.stream()
            .map(item -> normalizeRubyMarshalValue(item, active))
            .toList();
      } finally {
        active.remove(list);
      }
    }
    if (value instanceof RubyUserMarshaled userMarshaled) {
      if (!active.add(userMarshaled)) {
        return "<cycle>";
      }
      try {
        if ("Gem::Requirement".equals(userMarshaled.rubyClass())) {
          Object normalized = normalizeRubyMarshalValue(userMarshaled.value(), active);
          if (isDefaultRubyRequirement(normalized)) {
            normalized = List.of(List.of());
          }
          return Map.of("class", userMarshaled.rubyClass(), "value", normalized);
        }
        if ("Gem::Version".equals(userMarshaled.rubyClass())
            && userMarshaled.value() instanceof List<?> list
            && !list.isEmpty()) {
          return normalizeRubyMarshalValue(list.getFirst(), active);
        }
        return Map.of(
            "class", userMarshaled.rubyClass(),
            "value", normalizeRubyMarshalValue(userMarshaled.value(), active));
      } finally {
        active.remove(userMarshaled);
      }
    }
    if (value instanceof RubyUserDefined userDefined) {
      if (!active.add(userDefined)) {
        return "<cycle>";
      }
      try {
        return Map.of(
            "class", userDefined.rubyClass(),
            "value", normalizeRubyMarshalValue(userDefined.value(), active));
      } finally {
        active.remove(userDefined);
      }
    }
    if (value instanceof RubyObject object) {
      if (!active.add(object)) {
        return "<cycle>";
      }
      try {
        return Map.of(
            "class", object.rubyClass(),
            "attributes", normalizeRubyMarshalValue(object.attributes(), active));
      } finally {
        active.remove(object);
      }
    }
    if (value instanceof byte[] raw) {
      return HexFormat.of().formatHex(raw);
    }
    if (value instanceof Map<?, ?> map) {
      if (!active.add(map)) {
        return "<cycle>";
      }
      Map<String, Object> normalized = new LinkedHashMap<>();
      try {
        for (Map.Entry<?, ?> entry : map.entrySet()) {
          normalized.put(String.valueOf(entry.getKey()), normalizeRubyMarshalValue(entry.getValue(), active));
        }
      } finally {
        active.remove(map);
      }
      return normalized;
    }
    return value;
  }

  private static boolean isDefaultRubyRequirement(Object value) {
    if (!(value instanceof List<?> list) || list.size() != 1) {
      return false;
    }
    Object item = list.getFirst();
    if (item instanceof List<?> pair && pair.size() == 2) {
      return ">=".equals(String.valueOf(pair.get(0))) && "0".equals(String.valueOf(pair.get(1)));
    }
    if (item instanceof List<?>) {
      return isDefaultRubyRequirement(item);
    }
    return false;
  }

  private record RubyQuickSpec(List<Object> fields) {
    List<Object> comparableFields() {
      List<Object> comparable = new ArrayList<>(fields);
      comparable.set(4, "<time>");
      return comparable;
    }

    String name() {
      return String.valueOf(fields.get(2));
    }

    String version() {
      return String.valueOf(fields.get(3));
    }

    String dependencies() {
      return String.valueOf(fields.get(9));
    }
  }

  private record RubyUserDefined(String rubyClass, Object value) {
  }

  private static final class RubyUserMarshaled {
    private final String rubyClass;
    private Object value;

    private RubyUserMarshaled(String rubyClass) {
      this.rubyClass = rubyClass;
    }

    String rubyClass() {
      return rubyClass;
    }

    Object value() {
      return value;
    }
  }

  private record RubyObject(String rubyClass, Map<String, Object> attributes) {
  }

  private static final class RubyMarshalReader {
    private final byte[] bytes;
    private final List<String> symbols = new ArrayList<>();
    private final List<Object> objects = new ArrayList<>();
    private int pos;

    RubyMarshalReader(byte[] bytes) {
      this.bytes = bytes;
    }

    Object read() {
      int major = readByte();
      int minor = readByte();
      assertEquals(4, major, "Ruby Marshal major version");
      assertEquals(8, minor, "Ruby Marshal minor version");
      Object value = readObject();
      assertEquals(bytes.length, pos, "Ruby Marshal payload should be fully consumed");
      return value;
    }

    private Object readObject() {
      int type = readByte();
      return switch (type) {
        case '[' -> readArray();
        case '{' -> readHash();
        case 'I' -> readIvar();
        case '"' -> readString();
        case ':' -> readSymbol();
        case ';' -> symbols.get(readFixnum());
        case 'T' -> Boolean.TRUE;
        case 'F' -> Boolean.FALSE;
        case '0' -> null;
        case '@' -> readObjectLink();
        case 'i' -> readFixnum();
        case 'U' -> readUserMarshaled();
        case 'u' -> readUserDefined();
        case 'o' -> readObjectInstance();
        default -> throw new AssertionError("Unsupported Ruby Marshal type 0x"
            + Integer.toHexString(type) + " at offset " + (pos - 1));
      };
    }

    private List<Object> readArray() {
      int size = readFixnum();
      List<Object> values = new ArrayList<>(size);
      remember(values);
      for (int i = 0; i < size; i++) {
        values.add(readObject());
      }
      return values;
    }

    private Map<Object, Object> readHash() {
      int size = readFixnum();
      Map<Object, Object> values = new LinkedHashMap<>();
      remember(values);
      for (int i = 0; i < size; i++) {
        values.put(readObject(), readObject());
      }
      return values;
    }

    private Object readIvar() {
      Object value = readObject();
      int count = readFixnum();
      for (int i = 0; i < count; i++) {
        readObject();
        readObject();
      }
      return value;
    }

    private Object readUserMarshaled() {
      RubyUserMarshaled value = remember(new RubyUserMarshaled(String.valueOf(readObject())));
      value.value = readObject();
      return value;
    }

    private Object readUserDefined() {
      Object rubyClass = readObject();
      byte[] payload = readRawBytes();
      if ("Gem::Specification".equals(rubyClass)) {
        return remember(new RubyUserDefined(String.valueOf(rubyClass), new RubyMarshalReader(payload).read()));
      }
      return remember(new RubyUserDefined(String.valueOf(rubyClass), payload));
    }

    private String readString() {
      byte[] raw = readRawBytes();
      return remember(new String(raw, StandardCharsets.UTF_8));
    }

    private RubyObject readObjectInstance() {
      String rubyClass = String.valueOf(readObject());
      int count = readFixnum();
      Map<String, Object> attributes = new LinkedHashMap<>();
      RubyObject object = new RubyObject(rubyClass, attributes);
      remember(object);
      for (int i = 0; i < count; i++) {
        attributes.put(String.valueOf(readObject()), readObject());
      }
      return object;
    }

    private Object readObjectLink() {
      int index = readFixnum();
      if (index < 0 || index >= objects.size()) {
        throw new AssertionError("Invalid Ruby Marshal object link " + index + " at offset " + pos);
      }
      return objects.get(index);
    }

    private byte[] readRawBytes() {
      int size = readFixnum();
      if (size < 0 || pos + size > bytes.length) {
        throw new AssertionError("Invalid Ruby Marshal string size " + size + " at offset " + pos);
      }
      byte[] value = java.util.Arrays.copyOfRange(bytes, pos, pos + size);
      pos += size;
      return value;
    }

    private String readSymbol() {
      byte[] raw = readRawBytes();
      String symbol = new String(raw, StandardCharsets.UTF_8);
      symbols.add(symbol);
      return symbol;
    }

    private int readFixnum() {
      int raw = readByte();
      if (raw == 0) {
        return 0;
      }
      if (raw >= 5 && raw < 128) {
        return raw - 5;
      }
      if (raw >= 128 && raw <= 251) {
        return raw - 256 + 5;
      }
      if (raw > 0 && raw < 5) {
        int value = 0;
        for (int i = 0; i < raw; i++) {
          value |= readByte() << (8 * i);
        }
        return value;
      }
      int count = 256 - raw;
      int value = -1;
      for (int i = 0; i < count; i++) {
        value &= ~(0xff << (8 * i));
        value |= readByte() << (8 * i);
      }
      return value;
    }

    private int readByte() {
      if (pos >= bytes.length) {
        throw new AssertionError("Unexpected end of Ruby Marshal payload");
      }
      return bytes[pos++] & 0xff;
    }

    private <T> T remember(T value) {
      objects.add(value);
      return value;
    }
  }

  private record Exchange(
      int status,
      byte[] body,
      Optional<String> contentType,
      Optional<String> contentLength,
      Optional<String> contentRange) {
    String bodyText() {
      return new String(body, StandardCharsets.UTF_8);
    }
  }

  private record RubyDependency(
      String name,
      String number,
      String platform,
      List<List<String>> dependencies) {
  }

  record NugetFixture(String id, String version, String fileName, byte[] bytes) {
    static NugetFixture create() throws Exception {
      String stamp = Long.toString(System.currentTimeMillis());
      String id = "KkRepo.Compat.NuGet." + stamp;
      String version = "1.0." + stamp;
      return create(id, version);
    }

    static NugetFixture create(String id, String version) throws Exception {
      String fileName = id + "." + version + ".nupkg";
      ByteArrayOutputStream out = new ByteArrayOutputStream();
      try (ZipOutputStream zip = new ZipOutputStream(out)) {
        putZip(zip, id + ".nuspec", """
            <?xml version="1.0"?>
            <package xmlns="http://schemas.microsoft.com/packaging/2013/05/nuspec.xsd">
              <metadata>
                <id>%s</id>
                <version>%s</version>
                <authors>codex</authors>
                <description>kkrepo NuGet compatibility fixture</description>
              </metadata>
            </package>
            """.formatted(id, version).getBytes(StandardCharsets.UTF_8));
        putZip(zip, "content/readme.txt", ("nuget fixture " + id + "\n").getBytes(StandardCharsets.UTF_8));
      }
      return new NugetFixture(id, version, fileName, out.toByteArray());
    }

    String normalizedId() {
      return id.toLowerCase(Locale.ROOT);
    }

    String normalizedVersion() {
      return version.toLowerCase(Locale.ROOT);
    }

    private static void putZip(ZipOutputStream zip, String name, byte[] bytes) throws Exception {
      ZipEntry entry = new ZipEntry(name);
      zip.putNextEntry(entry);
      zip.write(bytes);
      zip.closeEntry();
    }
  }

  record GemFixture(
      String name,
      String version,
      String dependencyName,
      List<String> dependencyRequirements,
      byte[] bytes) {
    static GemFixture create() throws Exception {
      String stamp = Long.toString(System.currentTimeMillis());
      String name = "kkrepo-compat-gem-" + stamp;
      String version = "0.0." + stamp;
      return create(name, version);
    }

    static GemFixture create(String name, String version) throws Exception {
      String dependencyName = "rack";
      List<String> dependencyRequirements = List.of(">= 2.0.0", "< 3.0.0");
      String metadata = """
          --- !ruby/object:Gem::Specification
          name: %s
          version: !ruby/object:Gem::Version
            version: %s
          platform: ruby
          summary: kkrepo RubyGems compatibility fixture
          authors:
          - codex
          files:
          - lib/%s.rb
          require_paths:
          - lib
          required_ruby_version: !ruby/object:Gem::Requirement
            requirements:
            - - ">="
              - !ruby/object:Gem::Version
                version: '0'
          required_rubygems_version: !ruby/object:Gem::Requirement
            requirements:
            - - ">="
              - !ruby/object:Gem::Version
                version: '0'
          dependencies:
          - !ruby/object:Gem::Dependency
            name: %s
            requirement: !ruby/object:Gem::Requirement
              requirements:
              - - ">="
                - !ruby/object:Gem::Version
                  version: 2.0.0
              - - "<"
                - !ruby/object:Gem::Version
                  version: 3.0.0
            type: :runtime
          """.formatted(name, version, name.replace('-', '_'), dependencyName);
      // Real gem archives include additional root fields after the dependency sequence.
      metadata += "requirements: []\n";
      ByteArrayOutputStream dataTarGz = new ByteArrayOutputStream();
      try (GZIPOutputStream gzip = new GZIPOutputStream(dataTarGz);
           TarArchiveOutputStream tar = new TarArchiveOutputStream(gzip)) {
        tarEntry(tar, "lib/" + name.replace('-', '_') + ".rb",
            ("module " + camelName(name) + "; end\n").getBytes(StandardCharsets.UTF_8));
      }

      ByteArrayOutputStream gem = new ByteArrayOutputStream();
      try (TarArchiveOutputStream tar = new TarArchiveOutputStream(gem)) {
        tarEntry(tar, "metadata.gz", gzip(metadata.getBytes(StandardCharsets.UTF_8)));
        tarEntry(tar, "data.tar.gz", dataTarGz.toByteArray());
        tarEntry(tar, "checksums.yaml.gz", gzip("---\nSHA256:\n".getBytes(StandardCharsets.UTF_8)));
      }
      return new GemFixture(name, version, dependencyName, dependencyRequirements, gem.toByteArray());
    }

    String fileName() {
      return name + "-" + version + ".gem";
    }

    String gemPath() {
      return "gems/" + fileName();
    }

    String quickSpecPath() {
      return "quick/Marshal.4.8/" + fileName() + "spec.rz";
    }

    String infoPath() {
      return "info/" + name;
    }

    String dependenciesPath() {
      return "api/v1/dependencies?gems=" + name;
    }

    List<String> dependency() {
      List<String> dependency = new ArrayList<>();
      dependency.add(dependencyName);
      dependency.addAll(dependencyRequirements);
      return dependency;
    }

    private static String camelName(String value) {
      StringBuilder out = new StringBuilder();
      boolean nextUpper = true;
      for (char c : value.toCharArray()) {
        if (c == '-' || c == '_' || c == '.') {
          nextUpper = true;
        } else if (nextUpper) {
          out.append(Character.toUpperCase(c));
          nextUpper = false;
        } else {
          out.append(c);
        }
      }
      return out.toString();
    }
  }

  private record CompatConfig(
      Endpoint nexus,
      Endpoint nexusPlus,
      boolean setupEnabled,
      boolean writeEnabled,
      String nugetHostedRepository,
      String nugetProxyRepository,
      String nugetGroupRepository,
      String nugetRemoteUrl,
      String nugetReadPackage,
      String nugetReadVersion,
      String rubygemsHostedRepository,
      String rubygemsGroupRepository,
      String yumHostedRepository,
      String yumFixtureUrl) {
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
      return new CompatConfig(
          nexus,
          nexusPlus,
          Boolean.parseBoolean(setting("compat.extended.setup.enabled", "COMPAT_EXTENDED_SETUP_ENABLED")
              .orElse("true")),
          Boolean.parseBoolean(setting("compat.write.enabled", "COMPAT_WRITE_ENABLED").orElse("false")),
          setting("compat.nuget.hostedRepository", "COMPAT_NUGET_HOSTED_REPOSITORY")
              .orElse("nuget-hosted"),
          setting("compat.nuget.proxyRepository", "COMPAT_NUGET_PROXY_REPOSITORY")
              .orElse("nuget.org-proxy"),
          setting("compat.nuget.groupRepository", "COMPAT_NUGET_GROUP_REPOSITORY")
              .orElse("nuget-group"),
          stripTrailingSlash(setting("compat.nuget.remoteUrl", "COMPAT_NUGET_REMOTE_URL")
              .orElse("https://api.nuget.org/v3/index.json")),
          setting("compat.nuget.readPackage", "COMPAT_NUGET_READ_PACKAGE")
              .orElse("Newtonsoft.Json"),
          setting("compat.nuget.readVersion", "COMPAT_NUGET_READ_VERSION")
              .orElse("13.0.3"),
          setting("compat.rubygems.hostedRepository", "COMPAT_RUBYGEMS_HOSTED_REPOSITORY")
              .orElse("ruby-hosted"),
          setting("compat.rubygems.groupRepository", "COMPAT_RUBYGEMS_GROUP_REPOSITORY")
              .orElse("ruby-group"),
          setting("compat.yum.hostedRepository", "COMPAT_YUM_HOSTED_REPOSITORY")
              .orElse("yum-hosted"),
          setting("compat.yum.fixtureUrl", "COMPAT_YUM_FIXTURE_URL")
              .orElse(DEFAULT_YUM_FIXTURE_URL));
    }

    boolean referenceReachable() {
      return nexus.reachable();
    }

    boolean candidateReachable() {
      return nexusPlus.reachable();
    }

    String nugetReadPackageLower() {
      return nugetReadPackage.toLowerCase(Locale.ROOT);
    }

    String nugetReadVersionLower() {
      return nugetReadVersion.toLowerCase(Locale.ROOT);
    }
  }

  private record Endpoint(
      String name,
      Optional<String> baseUrl,
      Optional<String> username,
      Optional<String> password,
      String repository) {
    HttpRequest.Builder repository(String repository, String repositoryPath) {
      String suffix = repositoryPath == null || repositoryPath.isBlank() ? "" : repositoryPath;
      return raw("/repository/" + repository + "/" + suffix);
    }

    HttpRequest.Builder repositoryRoot(String repository, boolean trailingSlash) {
      return raw("/repository/" + repository + (trailingSlash ? "/" : ""));
    }

    HttpRequest.Builder absolute(String url) {
      HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(url));
      addAuth(builder);
      return builder;
    }

    HttpRequest.Builder raw(String path) {
      String cleanPath = path.startsWith("/") ? path : "/" + path;
      HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(baseUrl.orElseThrow() + cleanPath));
      addAuth(builder);
      return builder;
    }

    boolean reachable() {
      if (baseUrl.isEmpty()) return false;
      try {
        Exchange exchange = send(raw("/").GET());
        return exchange.status() > 0 && exchange.status() < 500;
      } catch (Exception e) {
        return false;
      }
    }

    private void addAuth(HttpRequest.Builder builder) {
      if (username.isPresent() && password.isPresent()) {
        String token = Base64.getEncoder().encodeToString(
            (username.get() + ":" + password.get()).getBytes(StandardCharsets.UTF_8));
        builder.header("Authorization", "Basic " + token);
      }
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

  private static String stripTrailingSlash(String value) {
    String result = value;
    while (result.endsWith("/")) {
      result = result.substring(0, result.length() - 1);
    }
    return result;
  }
}
