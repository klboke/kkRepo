package com.github.klboke.kkrepo.server.repositories;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.klboke.kkrepo.persistence.jdbc.api.AssetDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.RepositoryDao;
import com.github.klboke.kkrepo.server.BlobStoresController;
import com.github.klboke.kkrepo.server.KkRepoApplication;
import com.github.klboke.kkrepo.server.catalog.RepositoryCommands.CreateCommand;
import com.github.klboke.kkrepo.server.catalog.RepositoryCommands.GroupSettings;
import com.github.klboke.kkrepo.server.catalog.RepositoryCommands.HostedSettings;
import com.github.klboke.kkrepo.server.runtime.BlobStorageRegistry;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntimeRegistry;
import com.github.klboke.kkrepo.server.security.SecurityManagementService;
import com.github.klboke.kkrepo.server.security.SecurityPayloads.AdminBootstrapCommand;
import com.github.klboke.kkrepo.server.security.SecurityPayloads.PrivilegeCommand;
import com.github.klboke.kkrepo.server.security.SecurityPayloads.RoleCommand;
import com.github.klboke.kkrepo.server.security.SecurityPayloads.UserCommand;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.testcontainers.mysql.MySQLContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Two running replicas share one database. Clients keep using the URL they were configured with
 * after a rename on replica A, with exactly the permissions they have through the current name.
 */
class RepositoryRenameRuntimeTest {
  private static final ObjectMapper JSON = new ObjectMapper();
  private static final String PASSWORD = "RenameRuntime123!";
  private static final String MANIFEST_TYPE = "application/vnd.oci.image.manifest.v1+json";
  @TempDir Path directory;
  private HttpClient client;
  private ConfigurableApplicationContext a;
  private ConfigurableApplicationContext b;

  @Test
  void mysqlRenamesKeepClientsWorking() throws Exception {
    try (var database = new MySQLContainer("mysql:8.0")
        .withDatabaseName("kkrepo").withUsername("kkrepo").withPassword("kkrepo")) {
      database.start();
      verify("mysql", database.getJdbcUrl()
          + "?useSSL=false&allowPublicKeyRetrieval=true&connectionTimeZone=UTC");
    }
  }

  @Test
  void postgresRenamesKeepClientsWorking() throws Exception {
    try (var database = new PostgreSQLContainer("postgres:12")
        .withDatabaseName("kkrepo").withUsername("kkrepo").withPassword("kkrepo")) {
      database.start();
      verify("postgresql", database.getJdbcUrl());
    }
  }

  private void verify(String databaseType, String jdbcUrl) throws Exception {
    Map<String, Object> properties = new LinkedHashMap<>();
    properties.put("server.port", "0");
    properties.put("management.server.port", "0");
    properties.put("spring.datasource.url", jdbcUrl);
    properties.put("spring.datasource.username", "kkrepo");
    properties.put("spring.datasource.password", "kkrepo");
    properties.put("spring.datasource.hikari.maximum-pool-size", "8");
    properties.put("kkrepo.database.type", databaseType);
    properties.put("kkrepo.storage.file.base-dir", directory.toString());
    properties.put("kkrepo.security.encryption.credential-secret", "rename-runtime-credential-secret");
    properties.put("kkrepo.security.encryption.api-key-payload-secret", "rename-runtime-api-key-secret");
    // Only the broadcast may refresh replica B: no scheduled reload, and a TTL beyond the test.
    properties.put("kkrepo.catalog-cache.refresh-interval-ms", "3600000");
    properties.put("kkrepo.catalog-cache.initial-delay-ms", "3600000");
    properties.put("kkrepo.maven.runtime-cache-ttl-seconds", "3600");
    properties.put("kkrepo.catalog-cache.jdbc.poll-delay-ms", "200");
    properties.put("kkrepo.catalog-cache.jdbc.initial-delay-ms", "200");
    properties.put("kkrepo.blob-gc.enabled", "false");
    properties.put("kkrepo.repository-index-rebuild.enabled", "false");
    properties.put("kkrepo.maven.metadata-rebuild.enabled", "false");
    properties.put("kkrepo.storage.file.temp-cleanup-enabled", "false");
    properties.put("kkrepo.security.default-authenticated-role-id", "");
    properties.put("kkrepo.security.rate-limit.login-per-minute", "0");
    try (var first = start(properties); var second = start(properties); var http = HttpClient.newHttpClient()) {
      a = first;
      b = second;
      client = http;
      setUp();
      rawUrlsAndPermissions();
      npmLinks();
      dockerRoutesAndTokens();
      competingRenames();
    }
  }

  private void setUp() {
    var security = a.getBean(SecurityManagementService.class);
    security.initializeAdmin(new AdminBootstrapCommand(PASSWORD, PASSWORD, false));
    a.getBean(BlobStoresController.class).create(new BlobStoresController.BlobStoreRequest(
        "default", "file", "file", null, null, null, null, directory.resolve("blobs").toString(),
        null, null, null));
    for (String format : List.of("raw", "npm", "docker")) create(format + "-hosted", format + "-old", null);
    create("raw-group", "raw-all", new GroupSettings(List.of("raw-old")));
    create("docker-group", "docker-all", new GroupSettings(List.of("docker-old"), "docker-old"));
    b.getBean(BlobStorageRegistry.class).refreshAll();
    security.savePrivilege(new PrivilegeCommand("raw-pattern", "raw-pattern", null, "wildcard", false,
        Map.of("pattern", "nexus:repository-view:raw:raw-old:browse")));
    security.saveRole(new RoleCommand("raw-reader", "Local", "raw-reader", null, false,
        List.of("nx-repository-view-raw-raw-old-read", "raw-pattern"), List.of(), Map.of(), List.of()));
    user(security, "reader", List.of("raw-reader"));
    user(security, "outsider", List.of());
  }

  private void create(String recipe, String name, GroupSettings group) {
    a.getBean(RepositoryService.class).create(new CreateCommand(name, recipe, true, "default", false,
        group == null ? new HostedSettings("ALLOW", null, null) : null, null, null, null, null, group));
  }

  private static void user(SecurityManagementService security, String name, List<String> roles) {
    security.saveUser(new UserCommand("Local", name, name, name, name + "@example.com",
        PASSWORD, null, "active", null, roles, Map.of()));
  }

  private void rawUrlsAndPermissions() throws Exception {
    assertEquals(201, put(a, "/repository/raw-old/before.txt", "before").statusCode());
    long id = a.getBean(RepositoryDao.class).findByName("raw-old").orElseThrow().id();
    var asset = a.getBean(AssetDao.class).findAssetByPath(id, "before.txt").orElseThrow();
    String oldAssetId = JSON.readTree(get(a, "/service/rest/v1/search/assets?repository=raw-old", "admin").body())
        .path("items").get(0).path("id").asText();
    // Warm replica B, including its negative entry for the future name.
    awaitStatus(200, b, "/repository/raw-old/before.txt", "reader");
    assertEquals(404, get(b, "/repository/raw-new/before.txt", "admin").statusCode());

    assertEquals(403, rename(a, "raw-old", "raw-new", null, "reader").statusCode());
    var renamed = rename(a, "raw-old", "raw-new", null, "admin");
    assertEquals(200, renamed.statusCode(), renamed.body());
    assertEquals("raw-new", JSON.readTree(renamed.body()).path("name").asText());

    var repository = a.getBean(RepositoryDao.class).findById(id).orElseThrow();
    assertEquals("raw-new", repository.name());
    assertEquals(asset.id(), a.getBean(AssetDao.class).findAssetByPath(id, "before.txt").orElseThrow().id());
    assertEquals(asset.assetBlobId(),
        a.getBean(AssetDao.class).findAssetByPath(id, "before.txt").orElseThrow().assetBlobId());

    awaitRenamed("raw-old", "raw-new");
    awaitStatus(200, b, "/repository/raw-new/before.txt", "reader");
    for (var replica : List.of(a, b)) {
      assertSamePermissions(replica, "raw-old", "raw-new");
      assertEquals("before", get(replica, "/repository/raw-all/before.txt", "admin").body());
      assertEquals(200, get(replica, "/service/rest/repository/browse/raw-old/", "admin").statusCode());
    }
    assertEquals(201, put(b, "/repository/raw-old/after.txt", "after").statusCode());
    assertEquals("after", get(a, "/repository/raw-new/after.txt", "admin").body());
    assertEquals("after", get(a, "/repository/raw-all/after.txt", "admin").body());
    assertEquals(204, send(a, "DELETE", "/repository/raw-old/after.txt", basic("admin"), null, null).statusCode());

    // Asset IDs issued before the rename, and searches by the former name.
    assertEquals("raw-new", JSON.readTree(
        get(a, "/service/rest/v1/assets/" + oldAssetId, "admin").body()).path("repository").asText());
    for (String search : List.of("/service/rest/v1/search/assets?", "/service/rest/v1/search?")) {
      assertEquals(1, JSON.readTree(
          get(a, search + "repository=raw-old", "admin").body()).path("items").size(), search);
    }
    assertEquals("raw-new", JSON.readTree(get(a, "/internal/repositories/raw-all", "admin").body())
        .path("group").path("memberNames").get(0).asText());
    assertEquals(204, upload(a, "raw-old"));
    assertEquals(200, get(a, "/repository/raw-new/uploaded.txt", "reader").statusCode());

    // The former name stays reserved, for creation and for other renames.
    var taken = createOverHttp("raw-old");
    assertEquals(400, taken.statusCode());
    assertTrue(taken.body().contains("alias of repository 'raw-new'"), taken.body());
    assertEquals(400, rename(a, "npm-old", "raw-old", null, "admin").statusCode());
    assertEquals(400, rename(a, "npm-old", "raw-new", null, "admin").statusCode());
    assertEquals(400, rename(a, "raw-new", "raw-new", null, "admin").statusCode());
    assertEquals(400, rename(a, "raw-new", "bad/name", null, "admin").statusCode());
    assertEquals(404, rename(a, "raw-old", "raw-x", null, "admin").statusCode());

    // A chain points every former name to the last one. Going back consumes the alias.
    assertEquals(200, rename(a, "raw-new", "raw-final", null, "admin").statusCode());
    for (String name : List.of("raw-old", "raw-new", "raw-final")) {
      assertEquals(200, get(a, "/repository/" + name + "/before.txt", "reader").statusCode(), name);
    }
    assertEquals(List.of("raw-old", "raw-new"), aliases("raw-final"));
    assertEquals(200, rename(a, "raw-final", "raw-old", null, "admin").statusCode());
    assertEquals(List.of("raw-new", "raw-final"), aliases("raw-old"));
    awaitStatus(200, b, "/repository/raw-old/before.txt", "reader");

    // Without an alias the old name is free, and its next owner inherits no permission.
    assertEquals(200, rename(a, "raw-old", "raw-kept", false, "admin").statusCode());
    assertEquals(404, get(a, "/repository/raw-old/before.txt", "reader").statusCode());
    awaitStatus(404, b, "/repository/raw-old/before.txt", "reader");
    assertEquals(201, createOverHttp("raw-old").statusCode());
    awaitStatus(403, b, "/repository/raw-old/before.txt", "reader");
    assertEquals(403, get(a, "/repository/raw-old/before.txt", "reader").statusCode());
    assertEquals(200, get(a, "/repository/raw-kept/before.txt", "reader").statusCode());

    // Deleting an alias stops the old URL on every replica.
    awaitStatus(200, b, "/repository/raw-new/before.txt", "reader");
    String alias = "/internal/repositories/raw-kept/aliases/raw-new";
    assertEquals(403, get(a, "/internal/repositories/raw-kept/aliases", "reader").statusCode());
    assertEquals(403, send(a, "DELETE", alias, basic("reader"), null, null).statusCode());
    assertEquals(204, send(a, "DELETE", alias, basic("admin"), null, null).statusCode());
    assertEquals(404, send(a, "DELETE", alias, basic("admin"), null, null).statusCode());
    assertEquals(404, get(a, "/repository/raw-new/before.txt", "reader").statusCode());
    awaitStatus(404, b, "/repository/raw-new/before.txt", "reader");
  }

  private void assertSamePermissions(ConfigurableApplicationContext replica, String... names) throws Exception {
    for (String name : names) {
      String file = "/repository/" + name + "/before.txt";
      assertEquals(200, get(replica, file, "reader").statusCode(), file);
      assertEquals(403, get(replica, file, "outsider").statusCode(), file);
      assertEquals(401, get(replica, file, null).statusCode(), file);
      assertEquals(403, send(replica, "PUT", file, basic("reader"), "text/plain", "x".getBytes()).statusCode(), file);
      assertEquals(403, send(replica, "DELETE", file, basic("reader"), null, null).statusCode(), file);
      assertEquals(200, get(replica, "/service/rest/repository/browse/" + name + "/", "reader").statusCode(), name);
      assertEquals(403, get(replica, "/service/rest/repository/browse/" + name + "/", "outsider").statusCode(), name);
    }
  }

  private void npmLinks() throws Exception {
    publishNpm("npm-old", "1.0.0");
    assertEquals(200, rename(a, "npm-old", "npm-new", null, "admin").statusCode());
    publishNpm("npm-old", "1.1.0");
    awaitRenamed("npm-old", "npm-new");
    awaitStatus(200, b, "/repository/npm-new/demo", "admin");
    for (var replica : List.of(a, b)) {
      for (String name : List.of("npm-old", "npm-new")) {
        // npm sends its token only to URLs below the configured registry.
        String registry = url(replica) + "/repository/" + name + "/";
        JsonNode versions = JSON.readTree(get(replica, "/repository/" + name + "/demo", "admin").body()).path("versions");
        assertEquals(2, versions.size());
        for (JsonNode version : versions) {
          String tarball = version.path("dist").path("tarball").asText();
          assertTrue(tarball.startsWith(registry), tarball);
          assertEquals(200, get(replica, tarball.substring(url(replica).length()), "admin").statusCode(), tarball);
        }
        assertEquals(403, get(replica, "/repository/" + name + "/demo", "outsider").statusCode());
      }
    }
  }

  private void publishNpm(String repository, String version) throws Exception {
    String tarball = "demo-" + version + ".tgz";
    byte[] content = npmPackage(version);
    String document = JSON.writeValueAsString(Map.of(
        "_id", "demo", "name", "demo", "dist-tags", Map.of("latest", version),
        "versions", Map.of(version, Map.of("name", "demo", "version", version, "dist", Map.of(
            "tarball", "http://client.invalid/demo/-/" + tarball,
            "shasum", HexFormat.of().formatHex(MessageDigest.getInstance("SHA-1").digest(content))))),
        "_attachments", Map.of(tarball, Map.of("content_type", "application/octet-stream",
            "data", Base64.getEncoder().encodeToString(content), "length", content.length))));
    var response = send(a, "PUT", "/repository/" + repository + "/demo", basic("admin"), "application/json",
        document.getBytes(StandardCharsets.UTF_8));
    assertTrue(response.statusCode() / 100 == 2, response.statusCode() + ": " + response.body());
  }

  private static byte[] npmPackage(String version) throws Exception {
    byte[] json = ("{\"name\":\"demo\",\"version\":\"" + version + "\"}").getBytes(StandardCharsets.UTF_8);
    var bytes = new java.io.ByteArrayOutputStream();
    try (var tar = new org.apache.commons.compress.archivers.tar.TarArchiveOutputStream(
        new java.util.zip.GZIPOutputStream(bytes))) {
      var entry = new org.apache.commons.compress.archivers.tar.TarArchiveEntry("package/package.json");
      entry.setSize(json.length);
      tar.putArchiveEntry(entry);
      tar.write(json);
      tar.closeArchiveEntry();
    }
    return bytes.toByteArray();
  }

  private void dockerRoutesAndTokens() throws Exception {
    String before = token(a, "admin", "docker-old/app");
    pushImage(a, "docker-old", before, "v1");
    awaitStatus(200, b, "/v2/docker-old/app/manifests/v1", "admin");
    assertEquals(200, rename(a, "docker-old", "docker-new", null, "admin").statusCode());

    // A bearer issued before the rename, and new ones for either name, work through either name.
    awaitRenamed("docker-old", "docker-new");
    awaitStatus(200, b, "/v2/docker-new/app/manifests/v1", "admin");
    for (var replica : List.of(a, b)) {
      for (String bearer : List.of(before, token(replica, "admin", "docker-old/app"),
          token(replica, "admin", "docker-new/app"))) {
        for (String name : List.of("docker-old", "docker-new")) {
          assertEquals(200, docker(replica, "GET", "/v2/" + name + "/app/manifests/v1", bearer, null, null)
              .statusCode(), name);
        }
      }
      for (String name : List.of("docker-old", "docker-new")) {
        var challenge = get(replica, "/v2/" + name + "/app/manifests/v1", null);
        assertEquals(401, challenge.statusCode());
        String header = challenge.headers().firstValue("WWW-Authenticate").orElseThrow();
        assertTrue(header.contains("scope=\"repository:" + name + "/app:pull\""), header);
        String denied = token(replica, "outsider", name + "/app");
        assertEquals(401, docker(replica, "GET", "/v2/" + name + "/app/manifests/v1", denied, null, null).statusCode());
      }
      // A token for another image is not widened by the alias.
      String other = token(replica, "admin", "docker-old/other");
      assertEquals(401, docker(replica, "GET", "/v2/docker-old/app/manifests/v1", other, null, null).statusCode());
    }
    String after = token(b, "admin", "docker-old/app");
    pushImage(b, "docker-old", after, "v2");
    assertEquals(200, docker(a, "GET", "/v2/docker-new/app/manifests/v2", after, null, null).statusCode());
    var mounted = docker(a, "POST", "/v2/docker-new/copy/blobs/uploads/?mount=" + digest("layer-v2")
        + "&from=docker-old/app", token(a, "admin", "docker-new/copy"), null, null);
    assertEquals(201, mounted.statusCode(), mounted.body());

    // The group still deploys to its writable member.
    var group = a.getBean(RepositoryDao.class).findByName("docker-all").orElseThrow();
    assertEquals(Map.of("writableMember", "docker-new"), group.attributes().get("group"));
    pushImage(a, "docker-all", token(a, "admin", "docker-all/app"), "v3");
    assertEquals(200, docker(a, "GET", "/v2/docker-old/app/manifests/v3", after, null, null).statusCode());
  }

  private void pushImage(ConfigurableApplicationContext replica, String repository, String bearer, String tag)
      throws Exception {
    for (String blob : List.of("config-" + tag, "layer-" + tag)) {
      var started = docker(replica, "POST", "/v2/" + repository + "/app/blobs/uploads/", bearer, null, null);
      assertEquals(202, started.statusCode(), started.body());
      String location = started.headers().firstValue("Location").orElseThrow();
      // Clients follow this link with a token scoped to the name they use.
      assertTrue(location.startsWith(url(replica) + "/v2/" + repository + "/app/blobs/uploads/"), location);
      var completed = docker(replica, "PUT", location.substring(url(replica).length()) + "?digest=" + digest(blob),
          bearer, "application/octet-stream", blob.getBytes(StandardCharsets.UTF_8));
      assertEquals(201, completed.statusCode(), completed.body());
    }
    byte[] manifest = JSON.writeValueAsBytes(Map.of("schemaVersion", 2, "mediaType", MANIFEST_TYPE,
        "config", descriptor("application/vnd.oci.image.config.v1+json", "config-" + tag),
        "layers", List.of(descriptor("application/vnd.oci.image.layer.v1.tar", "layer-" + tag))));
    var published = docker(replica, "PUT", "/v2/" + repository + "/app/manifests/" + tag, bearer, MANIFEST_TYPE, manifest);
    assertEquals(201, published.statusCode(), published.body());
    assertTrue(published.headers().firstValue("Location").orElseThrow().contains("/v2/" + repository + "/app/"));
  }

  private static Map<String, Object> descriptor(String type, String content) throws Exception {
    return Map.of("mediaType", type, "digest", digest(content), "size", content.length());
  }

  private static String digest(String content) throws Exception {
    return "sha256:" + HexFormat.of().formatHex(
        MessageDigest.getInstance("SHA-256").digest(content.getBytes(StandardCharsets.UTF_8)));
  }

  private String token(ConfigurableApplicationContext replica, String user, String image) throws Exception {
    var response = get(replica, "/service/rest/v1/docker/token?service=kkrepo&scope="
        + URLEncoder.encode("repository:" + image + ":pull,push", StandardCharsets.UTF_8), user);
    assertEquals(200, response.statusCode(), response.body());
    String token = JSON.readTree(response.body()).path("token").asText(null);
    assertNotNull(token);
    return token;
  }

  private HttpResponse<String> docker(ConfigurableApplicationContext replica, String method, String path,
      String bearer, String type, byte[] body) throws Exception {
    return send(replica, method, path, "Bearer " + bearer, type, body);
  }

  /** Each replica renames another repository to the same name: the database picks one winner. */
  private void competingRenames() throws Exception {
    create("raw-hosted", "race-a", null);
    create("raw-hosted", "race-b", null);
    var barrier = new CyclicBarrier(2);
    try (var executor = Executors.newFixedThreadPool(2)) {
      List<Callable<Integer>> contenders = List.of(
          () -> { barrier.await(); return rename(a, "race-a", "race-x", null, "admin").statusCode(); },
          () -> { barrier.await(); return rename(b, "race-b", "race-x", null, "admin").statusCode(); });
      var statuses = executor.invokeAll(contenders).stream().map(result -> result.resultNow()).sorted().toList();
      assertEquals(200, statuses.getFirst());
      assertTrue(List.of(400, 409).contains(statuses.getLast()), statuses.toString());
    }
    var repositories = a.getBean(RepositoryDao.class);
    assertTrue(repositories.findByName("race-x").isPresent());
    assertEquals(1, List.of("race-a", "race-b").stream()
        .filter(name -> repositories.findByName(name).isPresent()).count());
  }

  private HttpResponse<String> rename(ConfigurableApplicationContext replica, String from, String to,
      Boolean keepAlias, String user) throws Exception {
    Map<String, Object> body = new LinkedHashMap<>();
    body.put("name", to);
    if (keepAlias != null) body.put("keepAlias", keepAlias);
    return send(replica, "POST", "/internal/repositories/" + from + "/rename", basic(user), "application/json",
        JSON.writeValueAsBytes(body));
  }

  private HttpResponse<String> createOverHttp(String name) throws Exception {
    return send(a, "POST", "/internal/repositories", basic("admin"), "application/json",
        JSON.writeValueAsBytes(Map.of("name", name, "recipe", "raw-hosted", "blobStoreName", "default",
            "hosted", Map.of("writePolicy", "ALLOW"))));
  }

  private List<String> aliases(String name) throws Exception {
    return JSON.readTree(get(a, "/internal/repositories/" + name + "/aliases", "admin").body())
        .findValuesAsText("alias");
  }

  private int upload(ConfigurableApplicationContext replica, String repository) throws Exception {
    String body = "--rename\r\nContent-Disposition: form-data; name=\"raw.asset1\"; filename=\"uploaded.txt\"\r\n"
        + "Content-Type: text/plain\r\n\r\nuploaded\r\n--rename--\r\n";
    return send(replica, "POST", "/service/rest/v1/components?repository=" + repository, basic("admin"),
        "multipart/form-data; boundary=rename", body.getBytes(StandardCharsets.UTF_8)).statusCode();
  }

  private HttpResponse<String> get(ConfigurableApplicationContext replica, String path, String user) throws Exception {
    return send(replica, "GET", path, user == null ? null : basic(user), null, null);
  }

  private HttpResponse<String> put(ConfigurableApplicationContext replica, String path, String body) throws Exception {
    return send(replica, "PUT", path, basic("admin"), "text/plain", body.getBytes(StandardCharsets.UTF_8));
  }

  /** Replica B has cached the old name: only the broadcast can make it resolve to the new one. */
  private void awaitRenamed(String from, String to) throws Exception {
    var registry = b.getBean(RepositoryRuntimeRegistry.class);
    long deadline = System.nanoTime() + Duration.ofSeconds(15).toNanos();
    while (!registry.findRecordByName(from).orElseThrow().name().equals(to) && System.nanoTime() < deadline) {
      Thread.sleep(50);
    }
    assertEquals(to, registry.findRecordByName(from).orElseThrow().name());
    assertEquals(to, registry.resolve(from).orElseThrow().name());
  }

  private void awaitStatus(int expected, ConfigurableApplicationContext replica, String path, String user)
      throws Exception {
    long deadline = System.nanoTime() + Duration.ofSeconds(15).toNanos();
    int status;
    do {
      status = get(replica, path, user).statusCode();
      if (status == expected) return;
      Thread.sleep(100);
    } while (System.nanoTime() < deadline);
    assertEquals(expected, status, path);
  }

  private HttpResponse<String> send(ConfigurableApplicationContext replica, String method, String path,
      String authorization, String type, byte[] body) throws Exception {
    var request = HttpRequest.newBuilder(URI.create(url(replica) + path)).timeout(Duration.ofSeconds(30))
        .method(method, body == null ? HttpRequest.BodyPublishers.noBody()
            : HttpRequest.BodyPublishers.ofByteArray(body));
    if (authorization != null) request.header("Authorization", authorization);
    if (type != null) request.header("Content-Type", type);
    return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
  }

  private static String basic(String user) {
    return "Basic " + Base64.getEncoder().encodeToString((user + ":" + PASSWORD).getBytes(StandardCharsets.UTF_8));
  }

  private static ConfigurableApplicationContext start(Map<String, Object> properties) {
    return new SpringApplicationBuilder(KkRepoApplication.class).profiles("test").run(properties.entrySet().stream()
        .map(entry -> "--" + entry.getKey() + "=" + entry.getValue()).toArray(String[]::new));
  }

  private static String url(ConfigurableApplicationContext context) {
    return "http://127.0.0.1:" + ((WebServerApplicationContext) context).getWebServer().getPort();
  }
}
