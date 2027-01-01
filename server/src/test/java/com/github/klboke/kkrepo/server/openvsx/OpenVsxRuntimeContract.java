package com.github.klboke.kkrepo.server.openvsx;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.klboke.kkrepo.server.BlobStoresController;
import com.github.klboke.kkrepo.server.KkRepoApplication;
import com.github.klboke.kkrepo.server.security.SecurityManagementService;
import com.github.klboke.kkrepo.server.security.SecurityPayloads.AdminBootstrapCommand;
import com.sun.net.httpserver.HttpServer;
import java.io.ByteArrayOutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;

/**
 * Open VSX guarantees, checked over HTTP on the running application and a real database.
 *
 * <p>Clients are imitated by following the links of the responses, as {@code ovsx} and VS Code do.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
abstract class OpenVsxRuntimeContract {
  private static final ObjectMapper JSON = new ObjectMapper();
  private static final String PASSWORD = "OpenVsxRuntime123!";
  private static final String VSIX_ASSET = "/Microsoft.VisualStudio.Services.VSIXPackage";
  private static final List<String> TARGETS = List.of("linux-x64", "win32-x64");
  private static final AtomicInteger NAMES = new AtomicInteger();

  private final HttpClient client = HttpClient.newHttpClient();
  /** Documents of the foreign registry by path; every other path answers 404. */
  private final Map<String, byte[]> upstream = new ConcurrentHashMap<>();
  private final List<String> upstreamRequests = new CopyOnWriteArrayList<>();
  private ConfigurableApplicationContext application;
  private HttpServer registry;

  /** Starts the database and returns the application properties that select it. */
  abstract Map<String, Object> startDatabase();

  abstract void stopDatabase();

  @BeforeAll
  void start(@TempDir Path directory) throws Exception {
    registry = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
    registry.createContext("/", exchange -> {
      String path = exchange.getRequestURI().getPath();
      upstreamRequests.add(path);
      byte[] body = upstream.get(path);
      exchange.sendResponseHeaders(body == null ? 404 : 200, body == null ? -1 : body.length);
      if (body != null) exchange.getResponseBody().write(body);
      exchange.close();
    });
    registry.start();
    Map<String, Object> properties = new LinkedHashMap<>(startDatabase());
    properties.put("server.port", "0");
    properties.put("management.server.port", "0");
    properties.put("spring.datasource.hikari.maximum-pool-size", "8");
    properties.put("kkrepo.storage.file.base-dir", directory.toString());
    properties.put("kkrepo.security.encryption.credential-secret", "openvsx-runtime-credential-secret");
    properties.put("kkrepo.security.encryption.api-key-payload-secret", "openvsx-runtime-api-key-secret");
    properties.put("kkrepo.security.outbound.allow-private-addresses", "true");
    properties.put("kkrepo.security.default-authenticated-role-id", "");
    properties.put("kkrepo.security.rate-limit.login-per-minute", "0");
    properties.put("kkrepo.blob-gc.enabled", "false");
    properties.put("kkrepo.storage.file.temp-cleanup-enabled", "false");
    application = new SpringApplicationBuilder(KkRepoApplication.class).profiles("test")
        .run(properties.entrySet().stream()
            .map(entry -> "--" + entry.getKey() + "=" + entry.getValue()).toArray(String[]::new));
    application.getBean(SecurityManagementService.class)
        .initializeAdmin(new AdminBootstrapCommand(PASSWORD, PASSWORD, false));
    application.getBean(BlobStoresController.class).create(new BlobStoresController.BlobStoreRequest(
        "default", "file", "file", null, null, null, null, directory.resolve("blobs").toString(),
        null, null, null));
  }

  @AfterAll
  void stop() {
    if (application != null) application.close();
    if (registry != null) registry.stop(0);
    client.close();
    stopDatabase();
  }

  /** {@code ovsx get acme.platform -t <target> -v 1.0.0} follows allVersions, then files.download. */
  @ParameterizedTest
  @ValueSource(strings = {"hosted", "proxy", "group", "group of proxy"})
  void aPinnedDownloadReturnsTheBuildOfTheRequestedPlatform(String type) throws Exception {
    String hosted = hosted();
    Map<String, byte[]> builds = publishPlatforms(hosted, "1.0.0", "2.0.0");
    String repository = switch (type) {
      case "hosted" -> hosted;
      case "proxy" -> proxy(url() + "/repository/" + hosted + "/");
      case "group" -> group(hosted);
      default -> group(proxy(url() + "/repository/" + hosted + "/"));
    };
    for (String target : TARGETS) {
      JsonNode latest = json(repository, "api/acme/platform/" + target);
      assertEquals("2.0.0", latest.path("version").asText());
      assertArrayEquals(builds.get("2.0.0@" + target), bytes(latest.at("/files/download").asText()));
      JsonNode pinned = json(latest.path("allVersions").path("1.0.0").asText());
      assertEquals(target, pinned.path("targetPlatform").asText());
      assertArrayEquals(builds.get("1.0.0@" + target), bytes(pinned.at("/files/download").asText()));

      // The link that ovsx follows when allVersions does not name the version.
      JsonNode linked = json(latest.path("allVersionsUrl").asText());
      assertEquals(target, json(linked.at("/versions/1.0.0").asText()).path("targetPlatform").asText());
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"hosted", "proxy", "group"})
  void versionListsAndSearchOnlyReportTheRequestedPlatform(String type) throws Exception {
    String hosted = hosted();
    publishPlatforms(hosted, "1.0.0", "2.0.0");
    publish(hosted, vsix("acme", "platform", "3.0.0", "win32-x64", ""));
    String repository = switch (type) {
      case "hosted" -> hosted;
      case "proxy" -> proxy(url() + "/repository/" + hosted + "/");
      default -> group(hosted);
    };
    for (String target : TARGETS) {
      List<String> expected = target.startsWith("win32")
          ? List.of("3.0.0", "2.0.0", "1.0.0") : List.of("2.0.0", "1.0.0");
      var versions = new ArrayList<String>();
      var references = new ArrayList<String>();
      for (int offset = 0; offset <= expected.size(); offset++) {
        String page = "?size=1&offset=" + offset;
        JsonNode list = json(repository, "api/acme/platform/" + target + "/versions" + page);
        assertEquals(expected.size(), list.path("totalSize").asInt());
        for (var version : list.path("versions").properties()) {
          versions.add(version.getKey());
          assertEquals(target, json(version.getValue().asText()).path("targetPlatform").asText());
        }
        list = json(repository, "api/acme/platform/" + target + "/version-references" + page);
        assertEquals(expected.size(), list.path("totalSize").asInt());
        for (JsonNode reference : list.path("versions")) {
          references.add(reference.path("version").asText());
          assertEquals(target, reference.path("targetPlatform").asText());
          assertEquals(target, json(reference.path("url").asText()).path("targetPlatform").asText());
        }
      }
      assertEquals(expected, versions);
      assertEquals(expected, references);
      JsonNode search = json(repository, "api/-/search?query=platform&targetPlatform=" + target);
      assertEquals(1, search.path("totalSize").asInt());
      assertEquals(expected.getFirst(), search.at("/extensions/0/version").asText());
    }
    // Without a platform, a version appears once in "versions" and once per build in the references.
    assertEquals(3, json(repository, "api/acme/platform/versions").path("totalSize").asInt());
    assertEquals(5, json(repository, "api/acme/platform/version-references").path("versions").size());
    for (String missing : List.of("darwin-arm64", "universal")) {
      JsonNode search = json(repository, "api/-/search?query=platform&targetPlatform=" + missing);
      assertEquals(0, search.path("totalSize").asInt(), missing);
      assertEquals(0, search.path("extensions").size(), missing);
      for (String list : List.of("versions", "version-references")) {
        JsonNode body = json(repository, "api/acme/platform/" + missing + "/" + list);
        assertEquals(0, body.path("totalSize").asInt(), missing + " " + body);
      }
      assertStatus(404, get(repository, "api/acme/platform/" + missing));
    }
  }

  /** POST needs the permission to add, so it must not become a way around the one to read. */
  @Test
  void postDoesNotReadPackages() throws Exception {
    String hosted = hosted();
    publish(hosted, vsix("acme", "posted", "1.0.0", null, ""));
    for (String path : List.of("api/acme/posted", "api/acme/posted/1.0.0/file/acme.posted-1.0.0.vsix")) {
      assertStatus(200, get(hosted, path));
      assertStatus(405, send("POST", "/repository/" + hosted + "/" + path, new byte[0]));
    }
  }

  @Test
  void anEncodedPathIsDecodedOnlyOnce() throws Exception {
    String hosted = hosted();
    publish(hosted, vsix("acme", "encoded", "1.0.0", null, ""));
    String file = "api/acme/encoded/1.0.0/file/extension";
    assertArrayEquals(get(hosted, file + "/package.json").body(), get(hosted, file + "/%70ackage.json").body());
    assertStatus(200, get(hosted, file + "/%70ackage.json"));
    assertStatus(404, get(hosted, file + "/%2570ackage.json"));
    assertStatus(400, get(hosted, file + "%2Fpackage.json"));
    String item = "/repository/" + hosted + "/vscode/%2569tem?itemName=acme.encoded";
    assertEquals(4, send("POST", item, new byte[0]).statusCode() / 100);
  }

  /** Each entry of the registry query is one build, so its links must stay on that build. */
  @Test
  void queryEntriesLinkToVersionsOfTheirOwnPlatform() throws Exception {
    String repository = hosted();
    publishPlatforms(repository, "1.0.0", "2.0.0");
    JsonNode entries = json(repository, "api/v2/-/query?namespaceName=acme&extensionName=platform")
        .path("extensions");
    assertEquals(4, entries.size());
    for (JsonNode entry : entries) {
      JsonNode pinned = json(entry.path("allVersions").path("1.0.0").asText());
      assertEquals(entry.path("targetPlatform").asText(), pinned.path("targetPlatform").asText());
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"group", "proxy"})
  void onlyAHostedRepositoryAcceptsAPublication(String type) throws Exception {
    String hosted = hosted();
    String repository = type.equals("group") ? group(hosted) : proxy(url() + "/repository/" + hosted + "/");
    byte[] archive = vsix("acme", "refused", "1.0.0", null, "");
    var response = send("POST", "/repository/" + repository + "/api/-/publish", archive);
    assertStatus(405, response);
    assertTrue(text(response).contains("hosted"), text(response));
    assertStatus(405, componentUpload(repository, archive));
    for (String path : List.of("api/acme/refused", "api/acme/refused/1.0.0")) {
      assertStatus(404, get(repository, path));
      assertStatus(404, get(hosted, path));
    }
    if (type.equals("group")) {
      var writable = send("PUT", "/internal/repositories/" + repository, JSON.writeValueAsBytes(Map.of(
          "online", true, "group", Map.of("memberNames", List.of(hosted), "writableMember", hosted))));
      assertStatus(400, writable);
    }
  }

  @Test
  void galleryUrlsOfOnePlatformReturnTheSameExactBuild() throws Exception {
    String universal = hosted();
    String exact = hosted();
    Map<String, byte[]> builds = publishPlatforms(exact, "1.0.0");
    builds.put("1.0.0@universal", vsix("acme", "platform", "1.0.0", null, ""));
    publish(universal, builds.get("1.0.0@universal"));
    for (String repository : List.of(group(universal, exact), group(universal, group(exact)))) {
      JsonNode versions = gallery(repository, 7, "acme.platform", 1).at("/0/versions");
      var targets = new TreeSet<String>();
      for (JsonNode version : versions) {
        String target = version.path("targetPlatform").asText();
        targets.add(target);
        byte[] expected = builds.get("1.0.0@" + target);
        assertArrayEquals(expected, bytes(source(version, VSIX_ASSET.substring(1))), target);
        for (String uri : List.of("assetUri", "fallbackAssetUri")) {
          assertArrayEquals(expected,
              bytes(version.path(uri).asText() + VSIX_ASSET + "?targetPlatform=" + target), uri + " " + target);
        }
        assertArrayEquals(expected, bytes(url(repository) + "/vscode/gallery/publishers/acme/vsextensions/"
            + "platform/1.0.0/vspackage?targetPlatform=" + target), target);
      }
      assertEquals(Set.of("linux-x64", "universal", "win32-x64"), targets);
    }
  }

  /** The proxy member has not listed the old build yet: metadata and file must still agree. */
  @Test
  void aColdProxyMemberProvidesItsExactBuildBeforeAUniversalFallback() throws Exception {
    String universal = hosted();
    publish(universal, vsix("third", "cold", "1.0.0", null, ""));
    byte[] linux = vsix("third", "cold", "1.0.0", "linux-x64", "");
    String file = "/cold/api/third/cold/linux-x64/1.0.0/file/third.cold-1.0.0@linux-x64.vsix";
    upstream.put(file, linux);
    upstream.put("/cold/api/third/cold", document("cold", "2.0.0", "win32-x64", "Latest", "^1.85.0", null));
    upstream.put("/cold/api/third/cold/linux-x64/1.0.0",
        document("cold", "1.0.0", "linux-x64", "First", "^1.70.0", registryUrl() + file));
    String repository = group(universal, proxy(registryUrl() + "/cold/"));
    assertArrayEquals(linux, bytes(url(repository) + "/vscode/asset/third/cold/1.0.0" + VSIX_ASSET
        + "?targetPlatform=linux-x64"));
    assertEquals("First", json(repository, "api/third/cold/linux-x64/1.0.0").path("description").asText());
  }

  @Test
  void theUpstreamPublisherAndItsVerificationStatusArePreserved() throws Exception {
    upstream.put("/unverified/api/third/example",
        document("example", "1.0.0", "universal", "Unverified", "^1.70.0", null));
    String proxy = proxy(registryUrl() + "/unverified/");
    for (String repository : List.of(proxy, group(proxy))) {
      for (String path : List.of("api/third/example", "api/third/example/1.0.0")) {
        JsonNode extension = json(repository, path);
        assertEquals("third", extension.path("namespace").asText());
        assertEquals("dev", extension.at("/publishedBy/loginName").asText());
        assertUnverified(extension);
      }
      assertUnverified(json(repository, "api/third"));
      assertUnverified(json(repository, "api/-/search?query=example").at("/extensions/0"));
      JsonNode query = json(repository, "api/-/query?namespaceName=third").at("/extensions/0");
      assertEquals("dev", query.at("/publishedBy/loginName").asText());
      assertUnverified(query);
      JsonNode gallery = gallery(repository, 7, "third.example", 1).get(0);
      assertEquals("third", gallery.at("/publisher/publisherName").asText());
      assertFalse(gallery.toString().toLowerCase(Locale.ROOT).contains("verified\":true"),
          gallery.toString());
    }
    String hosted = hosted();
    publish(hosted, vsix("acme", "own", "1.0.0", null, ""));
    JsonNode own = json(hosted, "api/acme/own");
    assertEquals("admin", own.at("/publishedBy/loginName").asText());
    assertUnverified(own);
    assertUnverified(json(hosted, "api/acme"));
    assertUnverified(json(hosted, "api/-/search?query=own").at("/extensions/0"));
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void theFirstGroupReadOfAnOldVersionAsksTheUpstreamForIt(boolean nested) throws Exception {
    String root = "/history" + nested;
    upstream.put(root + "/api/third/example",
        document("example", "2.0.0", "universal", "Second", "^1.85.0", null));
    upstream.put(root + "/api/third/example/1.0.0",
        document("example", "1.0.0", "universal", "First", "^1.70.0", null));
    String proxy = proxy(registryUrl() + root + "/");
    String repository = nested ? group(group(proxy)) : group(proxy);

    JsonNode first = json(repository, "api/third/example/1.0.0");

    assertEquals("1.0.0", first.path("version").asText());
    assertEquals("First", first.path("description").asText());
    assertEquals("^1.70.0", first.at("/engines/vscode").asText());
    assertTrue(upstreamRequests.contains(root + "/api/third/example/1.0.0"), upstreamRequests.toString());
    assertTrue(upstreamRequests.contains(root + "/api/v2/-/query"), upstreamRequests.toString());
  }

  /** Reads the packaged page, then sends what its form sends for the selected domain. */
  @ParameterizedTest
  @ValueSource(strings = {
      "/admin/index.html,security-api-key-domain,/internal/security/api-keys",
      "/browse/index.html,my-token-domain,/internal/security/api-keys/current"})
  void aTokenCreatedInAPackagedFormPublishes(String form) throws Exception {
    String[] parts = form.split(",");
    var page = send("GET", parts[0], null);
    assertStatus(200, page);
    var select = Pattern.compile("<select[^>]*id=\"" + parts[1] + "\"[^>]*>(.*?)</select>", Pattern.DOTALL)
        .matcher(text(page));
    assertTrue(select.find(), parts[1]);
    assertTrue(select.group(1).contains("<option value=\"OpenVsxToken\">"), select.group(1));
    var body = new LinkedHashMap<String, Object>(Map.of("domain", "OpenVsxToken", "displayName", "ci"));
    if (!parts[2].endsWith("current")) body.putAll(Map.of("ownerSource", "Local", "ownerUserId", "admin"));
    var created = send("POST", parts[2], JSON.writeValueAsBytes(body));
    assertStatus(200, created);
    String token = JSON.readTree(created.body()).path("token").asText();
    long id = JSON.readTree(created.body()).at("/apiKey/id").asLong();

    String hosted = hosted();
    String publish = url(hosted) + "/api/-/publish";
    assertStatus(201, anonymous("POST", publish, vsix("acme", "token", "1.0.0", null, ""),
        "Authorization", "Bearer " + token));
    assertStatus(201, anonymous("POST", publish + "?token=" + token, vsix("acme", "token", "2.0.0", null, "")));
    assertStatus(201, anonymous("POST", publish, vsix("acme", "token", "3.0.0", null, ""), "X-API-Key", token));
    assertEquals(3, json(hosted, "api/acme/token/versions").path("totalSize").asInt());
    byte[] refused = vsix("acme", "token", "4.0.0", null, "");
    assertStatus(401, anonymous("POST", publish, refused));
    assertStatus(401, anonymous("POST", publish + "?token=wrong", refused));
    assertStatus(401, anonymous("POST", publish, refused, "Authorization", "Bearer wrong"));
    assertStatus(404, get(hosted, "api/acme/token/4.0.0"));
    // A user holds one key per domain, and both forms create theirs for the same user.
    assertStatus(200, send("DELETE", "/internal/security/api-keys/" + id, null));
  }

  @Test
  void deletingAMissingFileOrAnEmbeddedMemberKeepsTheArchive() throws Exception {
    String hosted = hosted();
    byte[] archive = vsix("acme", "kept", "1.0.0", null, "");
    publish(hosted, archive);
    String version = "/repository/" + hosted + "/api/acme/kept/1.0.0/file/";
    for (String file : List.of("missing.txt", "extension/package.json")) {
      assertStatus(404, send("DELETE", version + file, null));
    }
    String download = json(hosted, "api/acme/kept").at("/files/download").asText();
    assertArrayEquals(archive, bytes(download));
    assertStatus(204, send("DELETE", version + "acme.kept-1.0.0.vsix", null));
    assertStatus(404, get(hosted, "api/acme/kept"));
  }

  @Test
  void galleryQueriesSeeEveryMemberAndHonourPublisherAndCategory() throws Exception {
    String first = hosted();
    String second = hosted();
    publish(first, vsix("acme", "demo", "1.0.0", null, ",\"categories\":[\"Themes\"]"));
    publish(second, vsix("bravo", "demo", "1.0.0", null, ",\"categories\":[\"Linters\"]"));
    String group = group(first, second);
    assertEquals(2, gallery(group, 7, "demo", 1).size());
    for (String publisher : List.of("acme", "bravo")) {
      JsonNode found = gallery(group, 7, publisher + ".demo", 1);
      assertEquals(1, found.size());
      assertEquals(publisher, found.at("/0/publisher/publisherName").asText());
      // VS Code looks an installed extension up by the UUID of the previous answer.
      assertEquals(found, gallery(group, 4, found.at("/0/extensionId").asText(), 1));
    }
    assertEquals("bravo", gallery(group, 5, "Linters", 1).at("/0/publisher/publisherName").asText());
    assertEquals(0, gallery(group, 5, "Debuggers", 1).size());
  }

  @Test
  void warmProxyReadsWriteNoComponentRow() throws Exception {
    String hosted = hosted();
    publishPlatforms(hosted, "1.0.0", "2.0.0");
    String proxy = proxy(url() + "/repository/" + hosted + "/");
    json(proxy, "api/acme/platform");
    List<List<String>> before = componentRows(proxy);
    assertEquals(4, before.size());
    for (int i = 0; i < 3; i++) {
      json(proxy, "api/acme/platform");
      json(proxy, "api/acme/platform/linux-x64/1.0.0");
      gallery(proxy, 7, "acme.platform", 1);
    }
    assertEquals(before, componentRows(proxy));
  }

  private List<List<String>> componentRows(String repository) throws Exception {
    var rows = new ArrayList<List<String>>();
    try (var connection = application.getBean(DataSource.class).getConnection();
        var query = connection.prepareStatement("SELECT c.* FROM component c "
            + "JOIN repository r ON r.id = c.repository_id WHERE r.name = ? ORDER BY c.id")) {
      query.setString(1, repository);
      try (var result = query.executeQuery()) {
        while (result.next()) {
          var row = new ArrayList<String>();
          for (int i = 1; i <= result.getMetaData().getColumnCount(); i++) row.add(result.getString(i));
          rows.add(row);
        }
      }
    }
    return rows;
  }

  private static void assertUnverified(JsonNode node) {
    assertTrue(node.path("verified").isBoolean() && !node.path("verified").asBoolean(), node.toString());
  }

  private static String source(JsonNode version, String assetType) {
    for (JsonNode file : version.path("files")) {
      if (file.path("assetType").asText().equals(assetType)) return file.path("source").asText();
    }
    throw new AssertionError("no " + assetType + " in " + version);
  }

  /** Metadata of {@code third.<name>} as a registry returns it, published by an unverified user. */
  private byte[] document(String name, String version, String platform, String description, String engine,
      String download) throws Exception {
    var document = new LinkedHashMap<String, Object>(Map.of(
        "namespace", "third", "name", name, "version", version, "targetPlatform", platform,
        "description", description, "engines", Map.of("vscode", engine), "verified", false,
        "publishedBy", Map.of("loginName", "dev"), "timestamp", "2026-01-01T00:00:00Z",
        "allVersions", Map.of("latest", "u", "2.0.0", "u", "1.0.0", "u")));
    if (version.equals("1.0.0") && name.equals("example") && description.equals("Unverified")) {
      document.put("allVersions", Map.of("latest", "u", "1.0.0", "u"));
    }
    if (download != null) document.put("files", Map.of("download", download));
    return JSON.writeValueAsBytes(document);
  }

  private Map<String, byte[]> publishPlatforms(String repository, String... versions) throws Exception {
    var builds = new LinkedHashMap<String, byte[]>();
    for (String version : versions) {
      for (String target : TARGETS) {
        byte[] archive = vsix("acme", "platform", version, target, "");
        builds.put(version + "@" + target, archive);
        publish(repository, archive);
      }
    }
    return builds;
  }

  private void publish(String repository, byte[] archive) throws Exception {
    assertStatus(201, send("POST", "/repository/" + repository + "/api/-/publish", archive));
  }

  /** The archive layout of vsce: the platform is recorded in the manifest, not in package.json. */
  private static byte[] vsix(String publisher, String name, String version, String target, String fields)
      throws Exception {
    var bytes = new ByteArrayOutputStream();
    try (var zip = new ZipOutputStream(bytes)) {
      zip.putNextEntry(new ZipEntry("extension.vsixmanifest"));
      zip.write(("<PackageManifest><Metadata><Identity Id=\"" + name + "\" Version=\"" + version
          + "\" Publisher=\"" + publisher + "\"" + (target == null ? "" : " TargetPlatform=\"" + target + "\"")
          + "/></Metadata></PackageManifest>").getBytes(StandardCharsets.UTF_8));
      zip.putNextEntry(new ZipEntry("extension/package.json"));
      zip.write(("{\"publisher\":\"" + publisher + "\",\"name\":\"" + name + "\",\"version\":\"" + version
          + "\",\"engines\":{\"vscode\":\"^1.80.0\"}" + fields + "}").getBytes(StandardCharsets.UTF_8));
    }
    return bytes.toByteArray();
  }

  private String hosted() throws Exception {
    return create("openvsx-hosted", "hosted", Map.of("writePolicy", "ALLOW"));
  }

  private String proxy(String remote) throws Exception {
    return create("openvsx-proxy", "proxy", remote.startsWith(registryUrl())
        ? Map.of("remoteUrl", remote)
        : Map.of("remoteUrl", remote, "remoteUsername", "admin", "remotePassword", PASSWORD));
  }

  private String group(String... members) throws Exception {
    return create("openvsx-group", "group", Map.of("memberNames", List.of(members)));
  }

  private String create(String recipe, String key, Map<String, ?> settings) throws Exception {
    String name = "vsx-" + NAMES.incrementAndGet();
    var created = send("POST", "/internal/repositories", JSON.writeValueAsBytes(Map.of(
        "name", name, "recipe", recipe, "online", true, "blobStoreName", "default", key, settings)));
    assertEquals(2, created.statusCode() / 100, text(created));
    return name;
  }

  private JsonNode gallery(String repository, int filterType, String value, int flags) throws Exception {
    var response = send("POST", "/repository/" + repository + "/vscode/gallery/extensionquery",
        JSON.writeValueAsBytes(Map.of("flags", flags, "filters", List.of(Map.of(
            "criteria", List.of(Map.of("filterType", filterType, "value", value)))))));
    assertStatus(200, response);
    return JSON.readTree(response.body()).at("/results/0/extensions");
  }

  private HttpResponse<byte[]> componentUpload(String repository, byte[] archive) throws Exception {
    var body = new ByteArrayOutputStream();
    body.write(("--b\r\nContent-Disposition: form-data; name=\"openvsx.asset\"; filename=\"a.vsix\"\r\n"
        + "Content-Type: application/octet-stream\r\n\r\n").getBytes(StandardCharsets.UTF_8));
    body.write(archive);
    body.write("\r\n--b--\r\n".getBytes(StandardCharsets.UTF_8));
    return anonymous("POST", url() + "/service/rest/v1/components?repository=" + repository, body.toByteArray(),
        "Authorization", basic(), "Content-Type", "multipart/form-data; boundary=b");
  }

  private JsonNode json(String repository, String path) throws Exception {
    return json(url(repository) + "/" + path);
  }

  private JsonNode json(String link) throws Exception {
    return JSON.readTree(bytes(link));
  }

  private byte[] bytes(String link) throws Exception {
    assertTrue(link.startsWith(url()), "link outside the repository: " + link);
    var response = anonymous("GET", link, null, "Authorization", basic());
    assertStatus(200, response);
    return response.body();
  }

  private HttpResponse<byte[]> get(String repository, String path) throws Exception {
    return send("GET", "/repository/" + repository + "/" + path, null);
  }

  private HttpResponse<byte[]> send(String method, String path, byte[] body) throws Exception {
    return anonymous(method, url() + path, body, "Authorization", basic(), "Content-Type",
        path.startsWith("/repository/") ? "application/octet-stream" : "application/json");
  }

  private HttpResponse<byte[]> anonymous(String method, String uri, byte[] body, String... headers)
      throws Exception {
    var request = HttpRequest.newBuilder(URI.create(uri)).timeout(Duration.ofSeconds(90))
        .method(method, body == null
            ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofByteArray(body));
    if (headers.length > 0) request.headers(headers);
    return client.send(request.build(), HttpResponse.BodyHandlers.ofByteArray());
  }

  private static void assertStatus(int expected, HttpResponse<byte[]> response) {
    assertEquals(expected, response.statusCode(), response.request().uri() + ": " + text(response));
  }

  private static String text(HttpResponse<byte[]> response) {
    return new String(response.body(), StandardCharsets.UTF_8);
  }

  private static String basic() {
    return "Basic " + Base64.getEncoder().encodeToString(("admin:" + PASSWORD).getBytes(StandardCharsets.UTF_8));
  }

  private String url(String repository) {
    return url() + "/repository/" + repository;
  }

  private String url() {
    return "http://127.0.0.1:" + ((WebServerApplicationContext) application).getWebServer().getPort();
  }

  private String registryUrl() {
    return "http://127.0.0.1:" + registry.getAddress().getPort();
  }
}
