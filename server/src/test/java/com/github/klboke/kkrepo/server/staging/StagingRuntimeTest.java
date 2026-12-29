package com.github.klboke.kkrepo.server.staging;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.klboke.kkrepo.persistence.jdbc.api.StagingDao;
import com.github.klboke.kkrepo.server.BlobStoresController;
import com.github.klboke.kkrepo.server.KkRepoApplication;
import com.github.klboke.kkrepo.server.catalog.RepositoryCommands.CreateCommand;
import com.github.klboke.kkrepo.server.catalog.RepositoryCommands.GroupSettings;
import com.github.klboke.kkrepo.server.catalog.RepositoryCommands.HostedSettings;
import com.github.klboke.kkrepo.server.repositories.RepositoryService;
import com.github.klboke.kkrepo.server.security.SecurityPayloads.AdminBootstrapCommand;
import com.github.klboke.kkrepo.server.security.SecurityManagementService;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.Connection;
import java.time.Duration;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;

/**
 * End-to-end staging guarantees over real HTTP and real databases: the session URL, freeze,
 * preflight, promotion as one transaction, the fail-closed rules, and both orderings of the
 * deletion race against session registration. Runs on MySQL and PostgreSQL in the regular CI job.
 *
 * <p>Real Maven deploy and resolution with a real client belongs to the client E2E suite; the
 * HTTP requests below are the same ones {@code mvn deploy} sends.
 */
class StagingRuntimeTest {
  private static final ObjectMapper JSON = new ObjectMapper();
  private static final String AUTH = "Basic " + Base64.getEncoder().encodeToString(
      "admin:12345678".getBytes(StandardCharsets.UTF_8));
  private static final String RAW = "raw-staging";
  private static final String MAVEN = "maven-staging";
  private static final String GROUP = "raw-staging-group";
  private static final String RAW_RULES = "raw-session-rules";
  private static final String RAW_EXPIRY = "raw-expiring";
  private static final String RAW_RACE = "raw-racing";

  @TempDir Path directory;
  private final ExecutorService executor = Executors.newCachedThreadPool();

  @Test
  void mysqlRunsAFullSessionAndBothDeletionRaceOrderings() throws Exception {
    try (var database = new org.testcontainers.mysql.MySQLContainer("mysql:8.0")
        .withDatabaseName("kkrepo").withUsername("kkrepo").withPassword("kkrepo")) {
      database.start();
      verify("mysql", database.getJdbcUrl()
          + "?useSSL=false&allowPublicKeyRetrieval=true&connectionTimeZone=UTC");
    }
  }

  @Test
  void postgresRunsAFullSessionAndBothDeletionRaceOrderings() throws Exception {
    try (var database = new org.testcontainers.postgresql.PostgreSQLContainer("postgres:12")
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
    properties.put("kkrepo.security.encryption.credential-secret", "staging-runtime-credential-secret");
    properties.put("kkrepo.security.encryption.api-key-payload-secret", "staging-runtime-api-key-secret");
    properties.put("kkrepo.catalog-cache.refresh-interval-ms", "3600000");
    properties.put("kkrepo.catalog-cache.initial-delay-ms", "3600000");
    properties.put("kkrepo.catalog-cache.jdbc.initial-delay-ms", "3600000");
    properties.put("kkrepo.blob-gc.enabled", "false");
    properties.put("kkrepo.repository-index-rebuild.enabled", "false");
    properties.put("kkrepo.maven.metadata-rebuild.enabled", "false");
    properties.put("kkrepo.storage.file.temp-cleanup-enabled", "false");
    properties.put("kkrepo.security.default-authenticated-role-id", "");
    try (var app = start(properties); var client = HttpClient.newHttpClient()) {
      app.getBean(SecurityManagementService.class)
          .initializeAdmin(new AdminBootstrapCommand("12345678", "12345678", false));
      app.getBean(BlobStoresController.class).create(new BlobStoresController.BlobStoreRequest(
          "default", "file", "file", null, null, null, null,
          directory.resolve("blobs").toString(), null, null, null));
      RepositoryService repositories = app.getBean(RepositoryService.class);

      createRaw(repositories, RAW);
      fullRawSessionRoundTrip(client, app);
      repositories.create(new CreateCommand(
          MAVEN, "maven2-hosted", true, "default", false,
          new HostedSettings("ALLOW", "RELEASE", "STRICT"), null, null, null, null, null));
      mavenReleaseRoundTrip(client, app);
      createRaw(repositories, RAW_RULES);
      sessionUrlFailureTable(client, app, repositories);
      createRaw(repositories, RAW_EXPIRY);
      expiredSessionsAreCancelledWithoutPublishing(client, app);
      deletionWinsWhenRepositoryDisappearsWhileRegistrationWaits(client, app);
      createRaw(repositories, RAW_RACE);
      registrationWinsWhenTheRepositoryKeepsItsActiveSession(client, app);
    }
  }

  private void createRaw(RepositoryService repositories, String name) {
    repositories.create(new CreateCommand(
        name, "raw-hosted", true, "default", false,
        new HostedSettings("ALLOW", null, null), null, null, null, null, null));
  }

  // -------------------------------------------------------------------------------------------
  // Guarantee 1, 2, 6, 7: freeze, session reads, promotion equals a normal upload
  // -------------------------------------------------------------------------------------------

  private void fullRawSessionRoundTrip(HttpClient client, ConfigurableApplicationContext app)
      throws Exception {
    String body = "release-body-" + System.nanoTime();
    long session = createSession(client, app, RAW);

    // CI reads through the session URL before anything is published.
    assertEquals(201, put(client, app, session, RAW, "docs/a.bin", body));
    assertEquals(body, get(client, app, session, RAW, "docs/a.bin"));
    // The normal URL shows nothing yet: staged files appear nowhere outside their session.
    assertEquals(404, liveStatus(client, app, RAW, "docs/a.bin"));

    assertEquals(200, freeze(client, app, session));
    var preflight = JSON.readTree(preflight(client, app, session).body());
    assertTrue(preflight.get("successful").asBoolean(), preflight.toString());

    assertEquals(200, promote(client, app, session));

    // Promotion published exactly the bytes the session served.
    assertEquals(body, liveGet(client, app, RAW, "docs/a.bin"));
    // The session is over: its URL now answers 409 and points at the normal URL.
    assertEquals(409, liveStatusSessionUrl(client, app, session, RAW, "docs/a.bin"));
    assertEquals(409, promote(client, app, session));

    var report = JSON.readTree(get2(client, app, "/internal/staging/sessions/"
        + session + "/report"));
    assertEquals("PROMOTION", report.get("kind").asText());
    assertTrue(report.get("successful").asBoolean());
    assertEquals("added", report.get("items").get(0).get("result").asText());

    // A terminal session keeps its history and never blocks a repository deletion; trunk requires
    // the repository to be emptied first, which a raw DELETE does through the normal URL.
    var manifest = JSON.readTree(
        get2(client, app, "/internal/staging/sessions/" + session + "/manifest"));
    assertFalse(manifest.get("manifestSha256").asText().isBlank());
    assertEquals(204, liveDelete(client, app, RAW, "docs/a.bin"));
    assertEquals(204, deleteRepository(client, app, RAW));
  }

  private void mavenReleaseRoundTrip(HttpClient client, ConfigurableApplicationContext app)
      throws Exception {
    String pom = "<project><modelVersion>4.0.0</modelVersion>"
        + "<groupId>com.acme.rt</groupId><artifactId>demo</artifactId><version>1.0</version></project>";
    String jar = "jar-bytes-" + System.nanoTime();
    long session = createSession(client, app, MAVEN);

    assertEquals(201, put(client, app, session, MAVEN, "com/acme/rt/demo/1.0/demo-1.0.pom", pom));
    assertEquals(201, put(client, app, session, MAVEN, "com/acme/rt/demo/1.0/demo-1.0.jar", jar));

    // The session view builds maven-metadata.xml from the staged versions, exactly what
    // mvn deploy reads back during the release.
    String metadata = get(client, app, session, MAVEN, "com/acme/rt/demo/maven-metadata.xml");
    assertTrue(metadata.contains("<version>1.0</version>"), metadata);

    assertEquals(200, freeze(client, app, session));
    assertEquals(200, promote(client, app, session));

    assertEquals(jar, liveGet(client, app, MAVEN, "com/acme/rt/demo/1.0/demo-1.0.jar"));
    assertEquals(pom, liveGet(client, app, MAVEN, "com/acme/rt/demo/1.0/demo-1.0.pom"));
  }

  // -------------------------------------------------------------------------------------------
  // Guarantee 4: fail closed through the session URL
  // -------------------------------------------------------------------------------------------

  private void sessionUrlFailureTable(HttpClient client, ConfigurableApplicationContext app,
      RepositoryService repositories)
      throws Exception {
    repositories.create(new CreateCommand(
        GROUP, "raw-group", true, "default", false, null, null, null, null, null,
        new GroupSettings(List.of(RAW_RULES), null)));
    long session = createSession(client, app, RAW_RULES, MAVEN);
    assertEquals(201, put(client, app, session, RAW_RULES, "docs/live.bin", "staged"));

    // A group repository through a session URL is 409, never live content.
    assertEquals(409, liveStatusSessionUrl(client, app, session, GROUP, "docs/a.bin"));
    // A repository outside the session is 409.
    long other = createSession(client, app, MAVEN);
    assertEquals(409, liveStatusSessionUrl(client, app, other, RAW_RULES, "docs/a.bin"));
    // An unknown session is 404.
    assertEquals(404, liveStatusSessionUrl(client, app, 999999, RAW_RULES, "docs/a.bin"));
    // A staged upload addressed without the session URL never publishes live content.
    assertEquals(400, putLiveWithLegacyHeader(client, app, RAW_RULES, "docs/dropped.bin",
        "must-not-publish"));
    assertEquals(404, liveStatus(client, app, RAW_RULES, "docs/dropped.bin"));
    assertEquals(404, liveStatusSessionUrl(client, app, session, RAW_RULES, "docs/dropped.bin"));
    // A DELETE through the session URL removes a staged file and never live content: a path the
    // session does not hold is 409 even when the live repository has content there.
    assertEquals(201, put(client, app, session, RAW_RULES, "docs/gone.bin", "temp"));
    assertEquals(204, deleteSessionUrl(client, app, session, RAW_RULES, "docs/gone.bin"));
    assertEquals(404, liveStatusSessionUrl(client, app, session, RAW_RULES, "docs/gone.bin"));
    assertEquals(201, putLive(client, app, RAW_RULES, "docs/live.bin", "live"));
    // The session already holds docs/live.bin as a staged file, so its DELETE removes the staged
    // file; a path that exists only live is refused, because live deletion is a follow-up.
    assertEquals(201, putLive(client, app, RAW_RULES, "docs/only-live.bin", "live"));
    assertEquals(409, deleteSessionUrl(client, app, session, RAW_RULES, "docs/only-live.bin"));
    assertEquals("live", liveGet(client, app, RAW_RULES, "docs/only-live.bin"));

    // Cancellation before publication leaves the live repository untouched.
    long doomed = createSession(client, app, RAW_RULES);
    assertEquals(201, put(client, app, doomed, RAW_RULES, "docs/cancelled.bin", "never"));
    assertEquals(200, cancel(client, app, doomed));
    assertEquals(404, liveStatus(client, app, RAW_RULES, "docs/cancelled.bin"));
    assertEquals(409, liveStatusSessionUrl(client, app, doomed, RAW_RULES, "docs/a.bin"));
    assertEquals(409, promote(client, app, doomed));
    // The staged uploads of the cancelled session never reached the live repository.
    assertEquals(204, liveDelete(client, app, RAW_RULES, "docs/only-live.bin"));
  }

  // -------------------------------------------------------------------------------------------
  // Locks and repository deletion: both orderings of the race
  // -------------------------------------------------------------------------------------------

  /** Deletion wins: registration waits for the repository lock, finds no row, and fails with 404. */
  private void deletionWinsWhenRepositoryDisappearsWhileRegistrationWaits(
      HttpClient client, ConfigurableApplicationContext app) throws Exception {
    app.getBean(RepositoryService.class).create(new CreateCommand(
        "raw-deleted-race", "raw-hosted", true, "default", false,
        new HostedSettings("ALLOW", null, null), null, null, null, null, null));
    long repositoryId = app.getBean(com.github.klboke.kkrepo.persistence.jdbc.api.RepositoryDao.class)
        .findByName("raw-deleted-race").orElseThrow().id();
    try (Connection connection = app.getBean(javax.sql.DataSource.class).getConnection()) {
      connection.setAutoCommit(false);
      // The deletion holds the repository row while the registration waits.
      try (var delete = connection.prepareStatement("DELETE FROM repository WHERE id = ?")) {
        delete.setLong(1, repositoryId);
        delete.executeUpdate();
      }
      Future<HttpResponse<String>> registration = executor.submit(
          () -> createSessionResponse(client, app, "raw-deleted-race"));
      // The registration must not complete while the deletion transaction is open.
      assertBlocks(registration);
      connection.commit();
      HttpResponse<String> response = registration.get(30, TimeUnit.SECONDS);
      assertEquals(404, response.statusCode(), response.body());
    }
    var sessions = JSON.readTree(get2(client, app,
        "/internal/staging/sessions?limit=100"));
    for (JsonNode item : sessions) {
      boolean referencesDeletedRepository = java.util.stream.StreamSupport
          .stream(item.get("repositories").spliterator(), false)
          .anyMatch(repository -> "raw-deleted-race".equals(
              repository.get("name").asText()));
      assertFalse(referencesDeletedRepository,
          "a failed registration must not leave a partial membership");
    }
  }

  /**
   * Registration wins: the deletion reads memberships behind the same repository row lock the
   * registration used, so a committed membership is always visible. It never waits for a busy
   * row, it fails fast; once the lock is free the committed membership answers 409.
   */
  private void registrationWinsWhenTheRepositoryKeepsItsActiveSession(
      HttpClient client, ConfigurableApplicationContext app) throws Exception {
    long session = createSession(client, app, RAW_RACE);
    try (Connection connection = app.getBean(javax.sql.DataSource.class).getConnection()) {
      connection.setAutoCommit(false);
      try (var lock = connection.prepareStatement(
          "SELECT id FROM repository WHERE name = ? FOR UPDATE")) {
        lock.setString(1, RAW_RACE);
        lock.executeQuery();
      }
      // The deletion fails fast on the busy row instead of waiting for this transaction.
      HttpResponse<String> busy =
          executor.submit(() -> deleteRepositoryResponse(client, app, RAW_RACE))
              .get(30, TimeUnit.SECONDS);
      assertEquals(400, busy.statusCode(), busy.body());
      connection.rollback();
    }
    // The committed membership is now visible and the deletion is refused.
    assertEquals(409, deleteRepository(client, app, RAW_RACE));
    assertEquals(200, cancel(client, app, session));
    // The session history stays readable while the repository is still there.
    var detail = JSON.readTree(get2(client, app,
        "/internal/staging/sessions/" + session));
    assertEquals("CANCELLED", detail.at("/session/state").asText());
    // A terminal session no longer blocks the deletion.
    assertEquals(204, deleteRepository(client, app, RAW_RACE));
    var manifest = JSON.readTree(get2(client, app,
        "/internal/staging/sessions/" + session + "/manifest"));
    assertTrue(manifest.get("manifestSha256").asText().isEmpty()
        || !manifest.get("manifestSha256").isNull());
  }

  // -------------------------------------------------------------------------------------------
  // Expiry
  // -------------------------------------------------------------------------------------------

  private void expiredSessionsAreCancelledWithoutPublishing(
      HttpClient client, ConfigurableApplicationContext app) throws Exception {
    long session = createSession(client, app, RAW_EXPIRY);
    assertEquals(201, put(client, app, session, RAW_EXPIRY, "docs/expired.bin", "never"));
    try (Connection connection = app.getBean(javax.sql.DataSource.class).getConnection()) {
      try (var update = connection.prepareStatement(
          "UPDATE staging_session SET expires_at = ? WHERE id = ?")) {
        update.setObject(1, java.sql.Timestamp.from(java.time.Instant.now().minusSeconds(30)));
        update.setLong(2, session);
        update.executeUpdate();
      }
    }
    assertTrue(app.getBean(StagingServiceImpl.class).expire(session));
    assertEquals(StagingDao.SESSION_CANCELLED,
        app.getBean(StagingServiceImpl.class).findSessionByKey(String.valueOf(session), false)
            .state());
    assertEquals(404, liveStatus(client, app, RAW_EXPIRY, "docs/expired.bin"));
    assertEquals(409, liveStatusSessionUrl(client, app, session, RAW_EXPIRY, "docs/a.bin"));
    // The cancelled session published nothing, so the repository is empty and deletable.
    assertEquals(204, deleteRepository(client, app, RAW_EXPIRY));
  }

  // -------------------------------------------------------------------------------------------
  // HTTP helpers
  // -------------------------------------------------------------------------------------------

  private long createSession(HttpClient client, ConfigurableApplicationContext app,
      String... repositories) throws Exception {
    HttpResponse<String> response = createSessionResponse(client, app, repositories);
    assertEquals(200, response.statusCode(), response.body());
    return JSON.readTree(response.body()).at("/session/id").asLong();
  }

  private HttpResponse<String> createSessionResponse(
      HttpClient client, ConfigurableApplicationContext app, String... repositories)
      throws Exception {
    StringBuilder list = new StringBuilder();
    for (String repository : repositories) {
      list.append(list.length() == 0 ? "" : ",").append('"').append(repository).append('"');
    }
    String body = "{\"name\":\"race-" + System.nanoTime() + "-" + (int) (Math.random() * 1000)
        + "\",\"repositories\":[" + list + "]}";
    return client.send(HttpRequest.newBuilder(URI.create(url(app) + "/internal/staging/sessions"))
        .timeout(Duration.ofSeconds(60)).header("Authorization", AUTH)
        .header("Content-Type", "application/json")
        .POST(HttpRequest.BodyPublishers.ofString(body)).build(),
        HttpResponse.BodyHandlers.ofString());
  }

  private int freeze(HttpClient client, ConfigurableApplicationContext app,
      long session) throws Exception {
    return post(client, app, "/internal/staging/sessions/" + session + "/freeze").statusCode();
  }

  private HttpResponse<String> preflight(HttpClient client, ConfigurableApplicationContext app,
      long session) throws Exception {
    return post(client, app, "/internal/staging/sessions/" + session + "/preflight");
  }

  private int promote(HttpClient client, ConfigurableApplicationContext app,
      long session) throws Exception {
    return post(client, app, "/internal/staging/sessions/" + session + "/promote").statusCode();
  }

  private int cancel(HttpClient client, ConfigurableApplicationContext app,
      long session) throws Exception {
    return post(client, app, "/internal/staging/sessions/" + session + "/cancel").statusCode();
  }

  private HttpResponse<String> post(HttpClient client, ConfigurableApplicationContext app,
      String path) throws Exception {
    return client.send(HttpRequest.newBuilder(URI.create(url(app) + path))
        .timeout(Duration.ofSeconds(120))
        .header("Authorization", AUTH).POST(HttpRequest.BodyPublishers.noBody()).build(),
        HttpResponse.BodyHandlers.ofString());
  }

  private int put(HttpClient client, ConfigurableApplicationContext app, long session,
      String repository, String path, String body) throws Exception {
    return status(client, HttpRequest.newBuilder(
            URI.create(url(app) + "/staging/" + session + "/repository/" + repository + "/" + path))
        .timeout(Duration.ofSeconds(60)).header("Authorization", AUTH)
        .PUT(HttpRequest.BodyPublishers.ofString(body)).build());
  }

  private int putLive(HttpClient client, ConfigurableApplicationContext app, String repository,
      String path, String body) throws Exception {
    return status(client, HttpRequest.newBuilder(
            URI.create(url(app) + "/repository/" + repository + "/" + path))
        .timeout(Duration.ofSeconds(60)).header("Authorization", AUTH)
        .PUT(HttpRequest.BodyPublishers.ofString(body)).build());
  }

  private int putLiveWithLegacyHeader(HttpClient client, ConfigurableApplicationContext app,
      String repository, String path, String body) throws Exception {
    return status(client, HttpRequest.newBuilder(
            URI.create(url(app) + "/repository/" + repository + "/" + path))
        .timeout(Duration.ofSeconds(60)).header("Authorization", AUTH)
        .header("X-KkRepo-Staging", String.valueOf(System.nanoTime()))
        .PUT(HttpRequest.BodyPublishers.ofString(body)).build());
  }

  private int deleteSessionUrl(HttpClient client, ConfigurableApplicationContext app,
      long session, String repository, String path) throws Exception {
    return status(client, HttpRequest.newBuilder(
            URI.create(url(app) + "/staging/" + session + "/repository/" + repository + "/" + path))
        .timeout(Duration.ofSeconds(60)).header("Authorization", AUTH)
        .DELETE().build());
  }

  private String get(HttpClient client, ConfigurableApplicationContext app, long session,
      String repository, String path) throws Exception {
    return body2(client, HttpRequest.newBuilder(
            URI.create(url(app) + "/staging/" + session + "/repository/" + repository + "/" + path))
        .timeout(Duration.ofSeconds(60)).header("Authorization", AUTH).GET().build());
  }

  private String liveGet(HttpClient client, ConfigurableApplicationContext app,
      String repository, String path) throws Exception {
    return body2(client, HttpRequest.newBuilder(
            URI.create(url(app) + "/repository/" + repository + "/" + path))
        .timeout(Duration.ofSeconds(60)).header("Authorization", AUTH).GET().build());
  }

  /** Removes live content through the normal URL, so the repository can be deleted. */
  private int liveDelete(HttpClient client, ConfigurableApplicationContext app,
      String repository, String path) throws Exception {
    return client.send(HttpRequest.newBuilder(
            URI.create(url(app) + "/repository/" + repository + "/" + path))
        .timeout(Duration.ofSeconds(60)).header("Authorization", AUTH).DELETE().build(),
        HttpResponse.BodyHandlers.ofString()).statusCode();
  }

  private int liveStatus(HttpClient client, ConfigurableApplicationContext app,
      String repository, String path) throws Exception {
    return status(client, HttpRequest.newBuilder(
            URI.create(url(app) + "/repository/" + repository + "/" + path))
        .timeout(Duration.ofSeconds(60)).header("Authorization", AUTH).GET().build());
  }

  private int liveStatusSessionUrl(HttpClient client, ConfigurableApplicationContext app,
      long session, String repository, String path) throws Exception {
    return status(client, HttpRequest.newBuilder(
            URI.create(url(app) + "/staging/" + session + "/repository/" + repository + "/" + path))
        .timeout(Duration.ofSeconds(60)).header("Authorization", AUTH).GET().build());
  }

  private HttpResponse<String> deleteRepositoryResponse(
      HttpClient client, ConfigurableApplicationContext app, String name) throws Exception {
    return client.send(HttpRequest.newBuilder(
            URI.create(url(app) + "/service/rest/v1/repositories/" + name))
        .timeout(Duration.ofSeconds(60)).header("Authorization", AUTH).DELETE().build(),
        HttpResponse.BodyHandlers.ofString());
  }

  private int deleteRepository(HttpClient client, ConfigurableApplicationContext app, String name)
      throws Exception {
    return deleteRepositoryResponse(client, app, name).statusCode();
  }

  private String get2(HttpClient client, ConfigurableApplicationContext app, String path)
      throws Exception {
    return client.send(HttpRequest.newBuilder(URI.create(url(app) + path))
        .timeout(Duration.ofSeconds(60)).header("Authorization", AUTH).GET().build(),
        HttpResponse.BodyHandlers.ofString()).body();
  }

  private String body2(HttpClient client, HttpRequest request) throws Exception {
    return client.send(request, HttpResponse.BodyHandlers.ofString()).body();
  }

  private int status(HttpClient client, HttpRequest request) throws Exception {
    return client.send(request, HttpResponse.BodyHandlers.ofString()).statusCode();
  }

  /** A held lock or barrier must block the other side; fail fast if it does not. */
  private static void assertBlocks(Future<HttpResponse<String>> future) throws Exception {
    try {
      HttpResponse<String> done = future.get(2, TimeUnit.SECONDS);
      throw new IllegalStateException(
          "the operation finished while the repository lock was still held; the race is not"
              + " exercised: " + done.statusCode() + " " + done.body());
    } catch (java.util.concurrent.TimeoutException expected) {
      // The operation is waiting for the lock, as the race requires.
    }
  }

  private String url(ConfigurableApplicationContext app) {
    return "http://127.0.0.1:"
        + ((WebServerApplicationContext) app).getWebServer().getPort();
  }

  private ConfigurableApplicationContext start(Map<String, Object> properties) {
    return new SpringApplicationBuilder(KkRepoApplication.class).profiles("test").run(
        properties.entrySet().stream()
            .map(entry -> "--" + entry.getKey() + "=" + entry.getValue())
            .toArray(String[]::new));
  }
}
