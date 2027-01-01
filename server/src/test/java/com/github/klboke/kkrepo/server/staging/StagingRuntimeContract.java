package com.github.klboke.kkrepo.server.staging;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.github.klboke.kkrepo.persistence.jdbc.api.PersistenceHashes;
import com.github.klboke.kkrepo.server.BlobStoresController;
import com.github.klboke.kkrepo.server.KkRepoApplication;
import com.github.klboke.kkrepo.server.catalog.RepositoryCommands.CreateCommand;
import com.github.klboke.kkrepo.server.catalog.RepositoryCommands.GroupSettings;
import com.github.klboke.kkrepo.server.catalog.RepositoryCommands.HostedSettings;
import com.github.klboke.kkrepo.server.catalog.RepositoryCommands.ProxySettings;
import com.github.klboke.kkrepo.server.catalog.RepositoryCommands.UpdateCommand;
import com.github.klboke.kkrepo.server.repositories.RepositoryService;
import com.github.klboke.kkrepo.server.runtime.BlobStorageRegistry;
import com.github.klboke.kkrepo.server.security.SecurityManagementService;
import com.github.klboke.kkrepo.server.security.SecurityPayloads.AdminBootstrapCommand;
import com.github.klboke.kkrepo.server.security.SecurityPayloads.PrivilegeCommand;
import com.github.klboke.kkrepo.server.security.SecurityPayloads.RepositoryTargetCommand;
import com.github.klboke.kkrepo.server.security.SecurityPayloads.RoleCommand;
import com.github.klboke.kkrepo.server.security.SecurityPayloads.UserCommand;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.test.util.ReflectionTestUtils;

/**
 * Staging guarantees, checked over HTTP on two replicas that share one real database.
 *
 * <p>Tests describe what a user can observe, not how it is implemented. Races are produced by
 * holding a database lock at a known point, never by waiting for a fixed time.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
abstract class StagingRuntimeContract {
  private static final ObjectMapper JSON = new ObjectMapper();
  private static final String PASSWORD = "StagingRuntime123!";
  private static final AtomicInteger NAMES = new AtomicInteger();

  private final HttpClient client = HttpClient.newHttpClient();
  private final ExecutorService executor = Executors.newCachedThreadPool();
  private ConfigurableApplicationContext a;
  private ConfigurableApplicationContext b;
  private Path blobs;

  /** Starts the database and returns the application properties that select it. */
  abstract Map<String, Object> startDatabase();

  abstract void stopDatabase();

  /** A connection that may observe the sessions of the application. */
  abstract Connection connect() throws Exception;

  /** Counts application statements that wait for a lock on this table. */
  abstract int waitingStatements(Connection connection, String table) throws Exception;

  /** Cuts the database connections whose statements wait for a row lock on this table. */
  abstract void killWaiting(Connection connection, String table) throws Exception;

  @BeforeAll
  void startReplicas(@TempDir Path directory) {
    blobs = directory.resolve("blobs");
    Map<String, Object> properties = new LinkedHashMap<>(startDatabase());
    properties.put("server.port", "0");
    properties.put("management.server.port", "0");
    properties.put("spring.datasource.hikari.maximum-pool-size", "12");
    properties.put("kkrepo.storage.file.base-dir", directory.toString());
    properties.put("kkrepo.security.encryption.credential-secret", "staging-runtime-credential-secret");
    properties.put("kkrepo.security.encryption.api-key-payload-secret", "staging-runtime-api-key-secret");
    properties.put("kkrepo.catalog-cache.jdbc.poll-delay-ms", "200");
    properties.put("kkrepo.catalog-cache.jdbc.initial-delay-ms", "200");
    // Runs once at startup, then only when a test calls it.
    properties.put("kkrepo.blob-gc.poll-interval-ms", "3600000");
    properties.put("kkrepo.blob-gc.deleted-grace-seconds", "0");
    properties.put("kkrepo.security.outbound.allow-private-addresses", "true");
    properties.put("kkrepo.staging.max-items", "5");
    properties.put("kkrepo.storage.file.temp-cleanup-enabled", "false");
    properties.put("kkrepo.security.default-authenticated-role-id", "");
    properties.put("kkrepo.security.rate-limit.login-per-minute", "0");
    a = start(properties);
    properties.put("kkrepo.staging.max-items", "3");
    // Session URLs must also work when the application is mounted under a context path.
    properties.put("server.servlet.context-path", "/kkrepo");
    b = start(properties);
    a.getBean(SecurityManagementService.class)
        .initializeAdmin(new AdminBootstrapCommand(PASSWORD, PASSWORD, false));
    a.getBean(BlobStoresController.class).create(new BlobStoresController.BlobStoreRequest(
        "default", "file", "file", null, null, null, null, blobs.toString(),
        null, null, null));
    b.getBean(BlobStorageRegistry.class).refreshAll();
  }

  @AfterAll
  void stopReplicas() {
    executor.shutdownNow();
    if (b != null) b.close();
    if (a != null) a.close();
    client.close();
    stopDatabase();
  }

  // Guarantee 1: freeze fixes the release

  @Test
  void deletionRacingWithFreezeNeverShrinksTheRelease() throws Exception {
    String kept = raw();
    String deleted = raw();
    Future<HttpResponse<String>> deletion;
    Future<String> release;
    try (Connection blocker = connect(); Connection observer = connect()) {
      pauseDeletion(blocker, deleted);
      deletion = executor.submit(() -> deleteRepository(b, deleted));
      awaitWaiting(observer, "security_privilege", 1);
      release = executor.submit(() -> {
        String session = session("admin", kept, deleted);
        assertStatus(201, put(a, kept, "a.txt", session, "a"));
        assertStatus(201, put(a, deleted, "b.txt", session, "b"));
        assertStatus(200, post(a, session, "freeze", "admin"));
        return session;
      });
      // An implementation that serializes both operations only continues after the lock is released.
      settle(release);
    }
    int deletionStatus = deletion.get(60, TimeUnit.SECONDS).statusCode();
    String session;
    try {
      session = release.get(60, TimeUnit.SECONDS);
    } catch (java.util.concurrent.ExecutionException refused) {
      assertEquals(2, deletionStatus / 100, "either the release or the deletion must win");
      return;
    }
    int frozen = items(session).size();
    var commit = post(a, session, "promote", "admin");
    assertAll(
        () -> assertTrue(deletionStatus / 100 == 4, "deletion of a frozen repository: " + deletionStatus),
        () -> assertEquals(2, frozen, "frozen files"),
        () -> assertStatus(200, commit),
        () -> assertStatus(200, get(a, kept, "a.txt", null)),
        () -> assertStatus(200, get(a, deleted, "b.txt", null)),
        () -> assertEquals(0, orphanedStagingReferences(), "blob references without a staging item"));
  }

  /** Deletion holds the repository first: registration waits for it, then nothing of it remains. */
  @Test
  void aDeletionThatStartedFirstMakesRegistrationFail() throws Exception {
    String kept = raw();
    String deleted = raw();
    String existing = session("admin", kept);
    String name = "release-" + NAMES.incrementAndGet();
    Future<HttpResponse<String>> deletion;
    Future<HttpResponse<String>> creation;
    Future<HttpResponse<String>> addition;
    try (Connection blocker = connect(); Connection observer = connect()) {
      pauseDeletion(blocker, deleted);
      deletion = executor.submit(() -> deleteRepository(b, deleted));
      awaitWaiting(observer, "security_privilege", 1);
      creation = executor.submit(() -> createSession("admin", name, kept, deleted));
      addition = executor.submit(() -> send(a, "POST", "/internal/staging/sessions/" + existing + "/repositories",
          "admin", null, "application/json", JSON.writeValueAsString(Map.of("repository", deleted))));
      awaitWaiting(observer, "repository", 2);
    }
    assertEquals(2, deletion.get(60, TimeUnit.SECONDS).statusCode() / 100);
    assertStatus(404, creation.get(60, TimeUnit.SECONDS));
    assertStatus(404, addition.get(60, TimeUnit.SECONDS));
    assertFalse(internal("/internal/staging/sessions?limit=100").toString().contains('"' + name + '"'));
    JsonNode members = internal("/internal/staging/sessions/" + existing).path("repositories");
    assertEquals(1, members.size(), members.toString());
    assertEquals(kept, members.get(0).path("name").asText());
  }

  /** Registration holds the repositories first: no deletion can shrink the release, in any state. */
  @Test
  void aRegistrationThatStartedFirstProtectsItsRepositories() throws Exception {
    String first = raw();
    String second = raw();
    String name = "release-" + NAMES.incrementAndGet();
    Future<HttpResponse<String>> creation;
    try (Connection blocker = connect(); Connection observer = connect()) {
      // Creation inserts its session after it locked the repositories, and waits for this name.
      blocker.setAutoCommit(false);
      try (var insert = blocker.prepareStatement("INSERT INTO staging_session"
          + " (name, state, owner_source, owner_user_id, attributes_json) VALUES (?, 'OPEN', 'Local', 'admin', '{}')")) {
        insert.setString(1, name);
        insert.executeUpdate();
      }
      creation = executor.submit(() -> createSession("admin", name, first, second));
      awaitWaiting(observer, "staging_session", 1);
      // A deletion never waits for a busy repository, so it is refused while creation is paused.
      assertEquals(4, deleteRepository(b, second).statusCode() / 100);
      assertFalse(creation.isDone());
      blocker.rollback();
    }
    assertStatus(200, creation.get(60, TimeUnit.SECONDS));
    String session = JSON.readTree(creation.get().body()).path("session").path("id").asText();
    assertStatus(409, deleteRepository(b, second));
    assertStatus(201, put(a, first, "a.txt", session, "a"));
    assertStatus(201, put(a, second, "b.txt", session, "b"));
    assertStatus(200, post(a, session, "freeze", "admin"));
    assertStatus(409, deleteRepository(b, second));
    assertStatus(200, post(a, session, "preflight", "admin"));
    assertStatus(409, deleteRepository(b, second));
    assertEquals(2, items(session).size());
    assertStatus(200, post(b, session, "promote", "admin"));
    assertEquals("a", get(a, first, "a.txt", null).body());
    assertEquals("b", get(a, second, "b.txt", null).body());
  }

  @ParameterizedTest
  @ValueSource(strings = {"promoted", "cancelled", "expired"})
  void aFinishedSessionKeepsItsReportAndReleasesTheRepository(String end) throws Exception {
    String repository = raw();
    String session = session("admin", repository);
    assertStatus(201, put(a, repository, "a.txt", session, "a"));
    assertStatus(200, post(a, session, "freeze", "admin"));
    assertStatus(200, post(a, session, "preflight", "admin"));
    switch (end) {
      case "promoted" -> {
        assertStatus(200, post(a, session, "promote", "admin"));
        assertStatus(204, send(a, "DELETE", "/repository/" + repository + "/a.txt", "admin", null, null, null));
      }
      case "cancelled" -> assertStatus(200, post(a, session, "cancel", "admin"));
      default -> {
        update("UPDATE staging_session SET expires_at = opened_at WHERE id = ?", Long.parseLong(session));
        for (var refused : List.of(get(a, repository, "a.txt", session), post(a, session, "promote", "admin"))) {
          assertStatus(409, refused);
        }
        b.getBean(StagingSessionCleanupWorker.class).sweep();
        assertEquals("CANCELLED", state(session));
      }
    }
    assertEquals(2, deleteRepository(b, repository).statusCode() / 100);
    JsonNode report = internal("/internal/staging/sessions/" + session + "/report");
    assertEquals(end.equals("cancelled") ? "PREFLIGHT" : "PROMOTION", report.path("kind").asText());
    assertEquals(!end.equals("expired"), report.path("successful").asBoolean());
    assertEquals(1, internal("/internal/staging/sessions/" + session + "/manifest").path("itemCount").asInt());
    assertEquals(0, orphanedStagingReferences());
  }

  @Test
  void aMissingRowIsNamedFromTheManifest() throws Exception {
    String repository = raw();
    String session = session("admin", repository);
    assertStatus(201, put(a, repository, "kept.txt", session, "kept"));
    assertStatus(201, put(a, repository, "lost.txt", session, "lost"));
    assertStatus(200, post(a, session, "freeze", "admin"));
    update("DELETE FROM staging_item WHERE session_id = ? AND logical_path = 'lost.txt'", Long.parseLong(session));
    var promotion = post(a, session, "promote", "admin");
    assertStatus(409, promotion);
    assertTrue(promotion.body().contains(repository + "/lost.txt"), promotion.body());
    assertStatus(404, get(a, repository, "kept.txt", null));
  }

  /** The database connection of the promotion dies after a file was written. */
  @Test
  void anInterruptedPromotionPublishesNothingAndCanBeRetried() throws Exception {
    String repository = raw();
    String session = session("admin", repository);
    assertStatus(201, put(a, repository, "a.txt", session, "a"));
    assertStatus(201, put(a, repository, "b.txt", session, "b"));
    assertStatus(200, post(a, session, "freeze", "admin"));
    try (Connection blocker = connect(); Connection observer = connect()) {
      lockBlobOwner(blocker, session, "b.txt");
      var promotion = executor.submit(() -> post(a, session, "promote", "admin"));
      awaitWaiting(observer, "blob_reference", 1);
      long deadline = System.nanoTime() + Duration.ofSeconds(60).toNanos();
      while (!promotion.isDone()) {
        assertTrue(System.nanoTime() < deadline, "the promotion survived the loss of its connection");
        killWaiting(observer, "blob_reference");
        Thread.sleep(50);
      }
      assertEquals(5, promotion.get().statusCode() / 100, promotion.get().body());
    }
    assertEquals("FROZEN", state(session));
    assertStatus(404, get(a, repository, "a.txt", null));
    assertStatus(200, post(b, session, "promote", "admin"));
    assertEquals("a", get(b, repository, "a.txt", null).body());
    assertEquals("b", get(b, repository, "b.txt", null).body());
  }

  /** The session expires while promotion runs. Both outcomes are complete ones. */
  @Test
  void expiryDuringAPromotionNeverPublishesAPart() throws Exception {
    String repository = raw();
    String session = session("admin", repository);
    assertStatus(201, put(a, repository, "a.txt", session, "a"));
    assertStatus(201, put(a, repository, "b.txt", session, "b"));
    assertStatus(200, post(a, session, "freeze", "admin"));
    var expiry = java.time.Instant.now().plusSeconds(5);
    update("UPDATE staging_session SET expires_at = ? WHERE id = ?",
        java.sql.Timestamp.from(expiry), Long.parseLong(session));
    Future<HttpResponse<String>> promotion;
    Future<Boolean> expired;
    try (Connection blocker = connect(); Connection observer = connect()) {
      lockBlobOwner(blocker, session, "b.txt");
      promotion = executor.submit(() -> post(a, session, "promote", "admin"));
      while (waitingStatements(observer, "blob_reference") == 0 && !promotion.isDone()) Thread.sleep(50);
      while (!java.time.Instant.now().isAfter(expiry)) Thread.sleep(50);
      expired = executor.submit(() -> b.getBean(StagingServiceImpl.class).expire(Long.parseLong(session)));
      settle(expired);
    }
    int promoted = promotion.get(60, TimeUnit.SECONDS).statusCode();
    assertEquals(promoted != 200, expired.get(60, TimeUnit.SECONDS), "promotion returned " + promoted);
    assertEquals(promoted == 200 ? "PROMOTED" : "CANCELLED", state(session));
    for (String path : List.of("a.txt", "b.txt")) {
      assertStatus(promoted == 200 ? 200 : 404, get(b, repository, path, null));
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"policy", "offline", "blobstore"})
  void aSettingsChangeAfterFreezeRejectsTheWholeRelease(String change) throws Exception {
    String first = raw();
    String second = raw();
    String session = session("admin", first, second);
    assertStatus(201, put(a, first, "a.txt", session, "a"));
    assertStatus(201, put(a, second, "b.txt", session, "b"));
    assertStatus(200, post(a, session, "freeze", "admin"));
    if (change.equals("blobstore")) {
      // The application refuses this change, so only a direct write can produce it.
      a.getBean(BlobStoresController.class).create(new BlobStoresController.BlobStoreRequest(
          "other", "file", "file", null, null, null, null, blobs.resolveSibling("other").toString(), null, null, null));
      update("UPDATE repository SET blob_store_id = (SELECT id FROM blob_store WHERE name = 'other') WHERE name = ?",
          second);
    } else {
      b.getBean(RepositoryService.class).update(second, new UpdateCommand(!change.equals("offline"), null, null,
          new HostedSettings(change.equals("policy") ? "DENY" : "ALLOW", null, null), null, null, null, null, null));
    }
    var promotion = post(a, session, "promote", "admin");
    assertStatus(409, promotion);
    assertTrue(promotion.body().contains(second + "/b.txt"), promotion.body());
    assertStatus(404, get(a, first, "a.txt", null));
    assertEquals("FROZEN", state(session));
  }

  /** Only the files of a cancelled session lose their last owner. */
  @Test
  void garbageCollectionKeepsStagedAndPublishedFiles() throws Exception {
    String repository = raw();
    String published = session("admin", repository);
    String cancelled = session("admin", repository);
    String kept = "kept-" + repository;
    String dropped = "dropped-" + repository;
    assertStatus(201, put(a, repository, "kept.txt", published, kept));
    assertStatus(201, put(a, repository, "dropped.txt", cancelled, dropped));
    collectGarbage();
    assertEquals(kept, get(a, repository, "kept.txt", published).body());
    assertEquals(dropped, get(a, repository, "dropped.txt", cancelled).body());
    assertStatus(200, publish(published, "admin"));
    assertStatus(200, post(a, cancelled, "cancel", "admin"));
    collectGarbage();
    assertEquals(kept, get(b, repository, "kept.txt", null).body());
    assertEquals(1, storedBlobs(kept));
    assertEquals(0, storedBlobs(dropped));
  }

  @ParameterizedTest
  @ValueSource(strings = {"raw", "maven2"})
  void driftInOneRepositoryRejectsTheWholeRelease(String format) throws Exception {
    String first = hosted(format);
    String second = hosted(format);
    String session = session("admin", first, second);
    assertStatus(201, put(a, first, POM, session, "staged"));
    assertStatus(201, put(a, second, POM, session, "staged"));
    assertStatus(200, post(a, session, "freeze", "admin"));
    assertStatus(200, post(a, session, "preflight", "admin"));
    assertStatus(201, put(b, second, POM, null, "live"));
    assertStatus(409, post(a, session, "promote", "admin"));
    assertStatus(404, get(a, first, POM, null));
    assertEquals("live", get(a, second, POM, null).body());
  }

  /** The live upload is newer than the release, so its bytes must survive whatever wins. */
  @ParameterizedTest
  @ValueSource(strings = {"raw", "maven2"})
  void aLiveUploadDuringPromotionIsNeverOverwritten(String format) throws Exception {
    String repository = hosted(format);
    String session = session("admin", repository);
    String earlier = "com/acme/a-first/1.0/a-first-1.0.pom";
    assertStatus(201, put(a, repository, earlier, session, "first"));
    assertStatus(201, put(a, repository, POM, session, "staged"));
    assertStatus(200, post(a, session, "freeze", "admin"));
    assertStatus(200, post(a, session, "preflight", "admin"));
    // Same bytes as the staged file: the release still matches the live repository.
    assertStatus(201, put(a, repository, POM, null, "staged"));
    Future<HttpResponse<String>> promotion;
    Future<HttpResponse<String>> upload;
    try (Connection blocker = connect(); Connection observer = connect()) {
      // Every check has passed and the first file is written when promotion reaches this row.
      lockBlobOwner(blocker, session, earlier);
      promotion = executor.submit(() -> post(a, session, "promote", "admin"));
      awaitWaiting(observer, "blob_reference", 1);
      upload = executor.submit(() -> put(b, repository, POM, null, "newer"));
      settle(upload);
    }
    int promoted = promotion.get(60, TimeUnit.SECONDS).statusCode();
    assertStatus(201, upload.get(60, TimeUnit.SECONDS));
    awaitBody("newer", a, repository, POM, "promotion returned " + promoted);
  }

  @Test
  void concurrentPromotionsKeepTheSuccessfulReport() throws Exception {
    String repository = raw();
    String session = session("admin", repository);
    assertStatus(201, put(a, repository, "a.txt", session, "a"));
    assertStatus(200, post(a, session, "freeze", "admin"));
    assertStatus(200, post(a, session, "preflight", "admin"));
    var barrier = new CyclicBarrier(2);
    List<Callable<Integer>> contenders = List.of(
        () -> { barrier.await(); return post(a, session, "promote", "admin").statusCode(); },
        () -> { barrier.await(); return post(b, session, "promote", "admin").statusCode(); });
    var statuses = executor.invokeAll(contenders).stream().map(Future::resultNow).sorted().toList();
    assertEquals(List.of(200, 409), statuses);
    assertTrue(JSON.readTree(
        send(b, "GET", "/internal/staging/sessions/" + session + "/report", "admin", null, null, null).body())
        .path("successful").asBoolean());
    assertEquals("a", get(b, repository, "a.txt", null).body());
  }

  /** A file published normally after staging is newer than the session, whatever the staged action. */
  @ParameterizedTest
  @ValueSource(strings = {"raw", "maven2"})
  void freezeRefusesALiveFileThatAppearedAfterStaging(String format) throws Exception {
    String repository = hosted(format);
    String session = session("admin", repository);
    assertStatus(201, put(a, repository, POM, session, "staged"));
    assertStatus(201, put(b, repository, POM, null, "live"));
    var refused = post(a, session, "freeze", "admin");
    assertStatus(409, refused);
    assertTrue(refused.body().contains(POM), refused.body());
    // The session stays open: staging the file again accepts the new live content.
    assertStatus(201, put(a, repository, POM, session, "staged"));
    assertStatus(200, publish(session, "admin"));
    awaitBody("staged", a, repository, POM, "after staging again");
  }

  /** Every file whose live content was replaced or removed since it was staged is named. */
  @ParameterizedTest
  @ValueSource(strings = {"raw", "maven2"})
  void freezeNamesEveryReplacedOrRemovedLiveFile(String format) throws Exception {
    String repository = hosted(format);
    String jar = POM.replace(".pom", ".jar");
    String same = POM.replace(".pom", "-sources.jar");
    for (String path : List.of(POM, jar, same)) assertStatus(201, put(a, repository, path, null, "old"));
    String session = session("admin", repository);
    for (String path : List.of(POM, jar, same)) assertStatus(201, put(a, repository, path, session, "staged"));
    assertStatus(201, put(b, repository, POM, null, "newer"));
    assertStatus(204, send(b, "DELETE", "/repository/" + repository + "/" + jar, "admin", null, null, null));
    var refused = post(a, session, "freeze", "admin");
    assertStatus(409, refused);
    assertTrue(refused.body().contains(POM) && refused.body().contains(jar), refused.body());
    assertFalse(refused.body().contains(same), refused.body());
    assertEquals("OPEN", state(session));
  }

  /** One conflict rejects the release, whatever happens to its other files. */
  @ParameterizedTest
  @ValueSource(strings = {"raw", "maven2"})
  void oneConflictRejectsUnchangedAndNewFilesToo(String format) throws Exception {
    String repository = hosted(format);
    String jar = POM.replace(".pom", ".jar");
    String added = POM.replace(".pom", "-sources.jar");
    String session = session("admin", repository);
    for (String path : List.of(POM, jar, added)) assertStatus(201, put(a, repository, path, session, "staged"));
    assertStatus(200, post(a, session, "freeze", "admin"));
    assertStatus(201, put(b, repository, POM, null, "staged"));
    assertStatus(201, put(b, repository, jar, null, "live"));
    String before = storedRow(repository, POM);
    for (String action : List.of("preflight", "promote")) {
      assertStatus(action.equals("promote") ? 409 : 200, post(a, session, action, "admin"));
      JsonNode report = internal("/internal/staging/sessions/" + session + "/report");
      assertFalse(report.path("successful").asBoolean());
      Map<String, String> results = new LinkedHashMap<>();
      report.path("items").forEach(item -> results.put(item.path("path").asText(), item.path("result").asText()));
      assertEquals(Map.of(POM, "unchanged", jar, "conflict", added, "added"), results, action);
    }
    assertEquals("FROZEN", state(session));
    assertEquals(before, storedRow(repository, POM));
    assertEquals("live", get(a, repository, jar, null).body());
    assertStatus(404, get(a, repository, added, null));
  }

  /** Identical live content is a success and its row is not written, for an addition or a replacement. */
  @ParameterizedTest
  @ValueSource(strings = {"raw,false", "raw,true", "maven2,false", "maven2,true"})
  void identicalLiveContentIsLeftUntouched(String scenario) throws Exception {
    String format = scenario.split(",")[0];
    String repository = hosted(format);
    if (scenario.endsWith("true")) assertStatus(201, put(a, repository, POM, null, "old"));
    String session = session("admin", repository);
    String jar = POM.replace(".pom", ".jar");
    assertStatus(201, put(a, repository, POM, session, "same"));
    assertStatus(201, put(a, repository, jar, session, "jar"));
    assertStatus(201, put(b, repository, POM, null, "same"));
    String before = storedRow(repository, POM);
    var promotion = publish(session, "admin");
    assertStatus(200, promotion);
    Map<String, String> results = new LinkedHashMap<>();
    for (JsonNode item : JSON.readTree(promotion.body()).path("items")) {
      results.put(item.path("path").asText(), item.path("result").asText());
    }
    assertAll(
        () -> assertEquals(Map.of(POM, "unchanged", jar, "added"), results),
        () -> assertEquals(before, storedRow(repository, POM)),
        () -> assertEquals("jar", get(a, repository, jar, null).body()));
  }

  @Test
  void theItemLimitRefusesNewPathsOnly() throws Exception {
    String repository = raw();
    String session = session("admin", repository);
    for (int i = 0; i < 5; i++) assertStatus(201, put(a, repository, i + ".txt", session, "v1"));
    assertStatus(409, put(b, repository, "5.txt", session, "v1"));
    assertStatus(201, put(b, repository, "4.txt", session, "v2"));
    assertStatus(200, post(a, session, "freeze", "admin"));
    // The limit of the other replica is lower than the size of the frozen release.
    assertStatus(409, post(b, session, "promote", "admin"));
    assertStatus(404, get(a, repository, "0.txt", null));
    assertStatus(200, post(a, session, "promote", "admin"));
    assertEquals("v2", get(a, repository, "4.txt", null).body());
    assertStatus(404, get(a, repository, "5.txt", null));
  }

  @Test
  void sessionsAreValidatedListedAndChangedWhileOpen() throws Exception {
    String first = raw();
    String second = raw();
    String name = "release-" + NAMES.incrementAndGet();
    String sessions = "/internal/staging/sessions";
    assertStatus(400, createSession("admin", "not a name", first));
    assertStatus(404, createSession("admin", name, first, "no-such-repository"));
    assertStatus(400, createSession("admin", name, group("raw", raw())));
    assertStatus(400, send(a, "POST", sessions, "admin", null, "application/json", JSON.writeValueAsString(
        Map.of("name", name, "repositories", List.of(first), "expiresAt", "2020-01-01T00:00:00Z"))));
    assertStatus(200, createSession("admin", name, first));
    assertStatus(409, createSession("admin", name, first));

    // A session can be addressed by its name, and is listed with its content.
    assertStatus(201, put(a, first, "a.txt", name, "a"));
    JsonNode listed = null;
    for (JsonNode session : internal(sessions + "?state=OPEN&limit=100")) {
      if (session.path("session").path("name").asText().equals(name)) listed = session;
    }
    assertEquals(1, listed.path("itemCount").asInt());
    assertEquals(first, listed.path("repositories").path(0).path("name").asText());
    String base = sessions + "/" + listed.path("session").path("id").asText();
    long member = listed.path("repositories").path(0).path("repositoryId").asLong();
    assertFalse(send(a, "GET", sessions, user(first, "read"), null, null, null).body().contains('"' + name + '"'));

    assertStatus(400, send(a, "POST", base + "/repositories", "admin", null, "application/json", "{}"));
    var added = send(a, "POST", base + "/repositories", "admin", null, "application/json",
        JSON.writeValueAsString(Map.of("repository", second)));
    assertStatus(200, added);
    long other = 0;
    for (JsonNode repository : JSON.readTree(added.body()).path("repositories")) {
      if (repository.path("name").asText().equals(second)) other = repository.path("repositoryId").asLong();
    }
    assertStatus(409, send(a, "DELETE", base + "/repositories/" + member, "admin", null, null, null));
    assertStatus(200, send(a, "DELETE", base + "/repositories/" + other, "admin", null, null, null));
    assertStatus(404, send(a, "DELETE", base + "/repositories/" + other, "admin", null, null, null));
    assertStatus(409, put(a, second, "b.txt", name, "b"));

    var head = send(a, "HEAD", "/repository/" + first + "/a.txt", "admin", name, null, null);
    assertStatus(200, head);
    assertEquals("1", head.headers().firstValue("Content-Length").orElse(null));
    assertStatus(404, send(a, "GET", base + "/manifest", "admin", null, null, null));
    assertStatus(404, send(a, "GET", base + "/report", "admin", null, null, null));
    assertStatus(409, send(a, "POST", base + "/promote", "admin", null, null, null));
    assertStatus(204, send(a, "DELETE", "/repository/" + first + "/a.txt", "admin", name, null, null));
    assertStatus(409, send(a, "POST", base + "/freeze", "admin", null, null, null));
    assertStatus(200, send(a, "POST", base + "/cancel", "admin", null, null, null));
    assertStatus(409, send(a, "POST", base + "/cancel", "admin", null, null, null));
  }

  /** The current policy decides when a file is staged, not only when it is published. */
  @Test
  void aStagedUploadFollowsTheWritePolicy() throws Exception {
    String repository = raw();
    assertStatus(201, put(a, repository, "live.txt", null, "live"));
    String session = session("admin", repository);
    a.getBean(RepositoryService.class).update(repository, new UpdateCommand(true, null, null,
        new HostedSettings("ALLOW_ONCE", null, null), null, null, null, null, null));
    var refused = put(a, repository, "live.txt", session, "staged");
    assertStatus(400, refused);
    assertTrue(refused.body().contains("live.txt"), refused.body());
    assertStatus(201, put(a, repository, "new.txt", session, "staged"));
    assertEquals(1, items(session).size());
  }

  // Guarantee 2: CI sees what promotion will serve

  @ParameterizedTest
  @ValueSource(strings = {"raw", "maven2"})
  void hostedFilesReadTheSameBeforeAndAfter(String format) throws Exception {
    String repository = hosted(format);
    assertStatus(201, put(a, repository, POM, null, "old"));
    String jar = POM.replace(".pom", ".jar");
    String session = session("admin", repository);
    assertStatus(201, put(a, repository, POM, session, "new"));
    assertStatus(201, put(a, repository, jar, session, "jar"));
    assertEquals("old", get(b, repository, POM, null).body());
    assertStatus(404, get(b, repository, jar, null));
    var before = List.of(observable(get(b, repository, POM, session)), observable(get(b, repository, jar, session)));
    assertStatus(200, publish(session, "admin"));
    assertEquals(before, List.of(
        observable(get(a, repository, POM, null)), observable(get(a, repository, jar, null))));
  }

  @Test
  void theCostOfASessionReadDoesNotGrowWithTheSession() throws Exception {
    String repository = raw();
    String session = session("admin", repository);
    assertStatus(201, put(a, repository, "a.txt", session, "a"));
    List<String> small = stagingQueries(repository, session);
    try (var connection = connect(); var insert = connection.prepareStatement("""
        INSERT INTO staging_item (session_id, repository_id, format, logical_path, logical_path_hash, action,
          status, blob_store_id, asset_blob_id, content_type, size, sha256, md5, sha1, source_path, attributes_json)
        SELECT session_id, repository_id, format, ?, ?, action,
          status, blob_store_id, asset_blob_id, content_type, size, sha256, md5, sha1, source_path, attributes_json
        FROM staging_item WHERE session_id = ? AND logical_path = 'a.txt'
        """)) {
      for (int i = 1; i < 1000; i++) {
        insert.setString(1, "file-" + i);
        insert.setBytes(2, PersistenceHashes.pathHash("file-" + i));
        insert.setLong(3, Long.parseLong(session));
        insert.addBatch();
      }
      insert.executeBatch();
    }
    assertEquals(1000, items(session).size());
    List<String> large = stagingQueries(repository, session);
    assertEquals(small, large);
    assertTrue(large.size() <= 3, large.toString());
  }

  // Guarantee 4: in doubt, nothing is published

  @Test
  void aSessionNeverReachesRepositoriesOutsideIt() throws Exception {
    String inside = raw();
    String outside = raw();
    String group = group("raw", outside);
    String proxy = "stg-" + String.format("%04d", NAMES.incrementAndGet());
    a.getBean(RepositoryService.class).create(new CreateCommand(proxy, "raw-proxy", true, "default", false, null,
        new ProxySettings("http://127.0.0.1:9/", null, null, null), null, null, null, null));
    assertStatus(201, put(a, outside, "live.txt", null, "live"));
    String session = session("admin", inside);
    for (String repository : List.of(outside, group, proxy, hosted("npm"))) {
      assertStatus(409, get(a, repository, "live.txt", session));
      assertStatus(409, put(a, repository, "stray.txt", session, "stray"));
    }
    assertStatus(404, get(a, inside, "live.txt", "no-such-session"));
    assertStatus(404, put(a, inside, "stray.txt", "no-such-session", "stray"));
    assertStatus(409, send(a, "DELETE", "/repository/" + inside + "/live.txt", "admin", session, null, null));
    assertStatus(200, post(a, session, "cancel", "admin"));
    assertStatus(409, get(a, inside, "stray.txt", session));
    assertStatus(409, put(a, inside, "stray.txt", session, "stray"));
    assertStatus(404, get(a, inside, "stray.txt", null));
    assertStatus(404, get(a, outside, "stray.txt", null));
  }

  // Guarantee 5: a session gives no extra rights

  @Test
  void anAuthorWhoLostTheRightToPublishCannotReachTheRelease() throws Exception {
    String repository = raw();
    String author = user(repository, "read", "add", "edit");
    String session = session(author, repository);
    assertStatus(201, send(a, "PUT", "/repository/" + repository + "/a.txt", author, session, "text/plain", "a"));
    assertStatus(200, post(a, session, "freeze", author));
    a.getBean(SecurityManagementService.class).saveRole(role(author, repository, "read"));
    awaitForbiddenUpload(repository, author);
    var preflight = post(a, session, "preflight", "admin");
    var promotion = post(a, session, "promote", "admin");
    assertAll(
        () -> assertEquals(409, promotion.statusCode(),
            "preflight " + preflight.statusCode() + ", promotion " + promotion.body()),
        () -> assertStatus(404, get(a, repository, "a.txt", null)));
  }

  /** The right to add files is not the right to replace them. */
  @Test
  void anAuthorWhoLostTheRightToReplaceCannotReplaceThroughTheRelease() throws Exception {
    String repository = raw();
    assertStatus(201, put(a, repository, "a.txt", null, "live"));
    String author = user(repository, "read", "add", "edit");
    String session = session(author, repository);
    String path = "/repository/" + repository + "/a.txt";
    assertStatus(201, send(a, "PUT", path, author, session, "text/plain", "staged"));
    assertStatus(200, post(a, session, "freeze", author));
    a.getBean(SecurityManagementService.class).saveRole(role(author, repository, "read", "add"));
    long deadline = System.nanoTime() + Duration.ofSeconds(60).toNanos();
    while (send(a, "PUT", path, author, null, "text/plain", "live").statusCode() != 403) {
      assertTrue(System.nanoTime() < deadline, "the role change did not take effect");
      Thread.sleep(200);
    }
    var promotion = post(a, session, "promote", "admin");
    assertAll(
        () -> assertStatus(409, promotion),
        () -> assertEquals("live", get(a, repository, "a.txt", null).body()));
  }

  /** One file that its author may no longer publish rejects the whole release. */
  @ParameterizedTest
  @ValueSource(strings = {"selector", "disabled"})
  void aSelectorOrADisabledAccountRejectsTheWholeRelease(String change) throws Exception {
    String repository = raw();
    String author = user(repository, "read", "add", "edit");
    String session = session(author, repository);
    for (String path : List.of("kept/a.txt", "lost/b.txt")) {
      assertStatus(201, send(a, "PUT", "/repository/" + repository + "/" + path, author, session, "text/plain", path));
    }
    assertStatus(200, post(a, session, "freeze", author));
    var security = a.getBean(SecurityManagementService.class);
    if (change.equals("disabled")) {
      security.saveUser(new UserCommand("Local", author, author, author, author + "@example.com",
          PASSWORD, null, "disabled", null, List.of(author), Map.of()));
    } else {
      security.createContentSelector(new RepositoryTargetCommand(author, author, "raw", "path =^ '/kept/'", List.of(),
          Map.of("source", "nexus-content-selector", "type", "csel")));
      security.savePrivilege(new PrivilegeCommand(author + "-kept", author + "-kept", "", "repository-content-selector",
          false, Map.of("contentSelector", author, "format", "raw", "repository", repository, "actions", "read,add,edit")));
      security.saveRole(new RoleCommand(author, "Local", author, null, false,
          List.of(author + "-staging", author + "-kept"), List.of(), Map.of(), List.of()));
    }
    var promotion = post(a, session, "promote", "admin");
    assertStatus(409, promotion);
    assertTrue(promotion.body().contains("lost/b.txt"), promotion.body());
    assertEquals(change.equals("disabled"), promotion.body().contains("kept/a.txt"), promotion.body());
    for (String path : List.of("kept/a.txt", "lost/b.txt")) assertStatus(404, get(a, repository, path, null));
  }

  @Test
  void aSessionNeedsRightsOnTheRepositoryAndAPermissionToPromote() throws Exception {
    String repository = raw();
    String stranger = userWithStaging("create,read,promote", repository);
    String own = session(stranger, repository);
    String path = "/repository/" + repository + "/a.txt";
    assertStatus(403, send(a, "GET", path, stranger, own, null, null));
    assertStatus(403, send(a, "PUT", path, stranger, own, "text/plain", "stray"));

    String author = userWithStaging("create,read", repository, "read", "add", "edit");
    String session = session(author, repository);
    assertStatus(201, send(a, "PUT", path, author, session, "text/plain", "confidential"));
    assertStatus(200, post(a, session, "freeze", author));
    var refused = post(a, session, "promote", author);
    assertStatus(403, refused);
    assertFalse(refused.body().contains("a.txt"), refused.body());
    assertStatus(404, get(a, repository, "a.txt", null));
    assertStatus(200, post(a, session, "promote", "admin"));
  }

  @Test
  void anotherUserCannotUseTheSession() throws Exception {
    String repository = raw();
    String owner = user(repository, "read", "add", "edit");
    String other = user(repository, "read", "add", "edit");
    String session = session(owner, repository);
    String path = "/repository/" + repository + "/a.txt";
    assertStatus(201, send(a, "PUT", path, owner, session, "text/plain", "confidential"));
    for (var response : List.of(
        send(a, "GET", path, other, session, null, null),
        send(a, "PUT", path, other, session, "text/plain", "changed"),
        send(a, "GET", "/internal/staging/sessions/" + session + "/items", other, null, null, null),
        publish(session, other))) {
      assertEquals(4, response.statusCode() / 100, response.body());
      assertFalse(response.body().contains("confidential"));
    }
    assertEquals("confidential", send(a, "GET", path, owner, session, null, null).body());
  }

  // Guarantee 6: promotion equals a normal upload

  @ParameterizedTest
  @ValueSource(strings = {"raw", "maven2"})
  void promotionLeavesTheSameRepositoryAsNormalUploads(String format) throws Exception {
    String normal = hosted(format);
    String staged = hosted(format);
    String session = session("admin", staged);
    String jar = POM.replace(".pom", ".jar");
    Map<String, String> files = new LinkedHashMap<>();
    files.put(POM, pom("1.0"));
    files.put(POM + ".sha1", sha1(pom("1.0")));
    files.put(jar, "jar");
    files.put(jar + ".sha1", sha1("jar"));
    for (var file : files.entrySet()) {
      assertStatus(201, put(a, normal, file.getKey(), null, file.getValue()));
      assertStatus(201, put(a, staged, file.getKey(), session, file.getValue()));
    }
    assertStatus(200, publish(session, "admin"));
    if (format.equals("maven2")) {
      // mvn deploy also uploads the version list. A session discards it and the worker generates it.
      String metadata = "<metadata><groupId>com.acme</groupId><artifactId>demo</artifactId><versioning>"
          + "<versions><version>1.0</version></versions></versioning></metadata>";
      assertStatus(201, put(a, normal, METADATA, null, metadata));
      long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
      while (get(a, staged, METADATA, null).statusCode() != 200 && System.nanoTime() < deadline) Thread.sleep(200);
      assertEquals(versions(get(a, normal, METADATA, null).body()), versions(get(a, staged, METADATA, null).body()));
    }
    List<org.junit.jupiter.api.function.Executable> checks = new ArrayList<>();
    for (String path : files.keySet()) {
      checks.add(() -> assertEquals(observable(get(a, normal, path, null)), observable(get(a, staged, path, null)), path));
    }
    for (String listing : List.of("search", "search/assets", "assets")) {
      checks.add(() -> assertEquals(withoutVersionList(listing(listing, normal).lines().toList()),
          withoutVersionList(listing(listing, staged).lines().toList()), listing));
    }
    checks.add(() -> assertEquals(withoutVersionList(rows(normal).lines().toList()),
        withoutVersionList(rows(staged).lines().toList()), "stored rows"));
    for (String folder : List.of("", "com/", "com/acme/", "com/acme/demo/", "com/acme/demo/1.0/")) {
      checks.add(() -> assertEquals(
          withoutVersionList(browse(normal, folder)), withoutVersionList(browse(staged, folder)), "browse " + folder));
    }
    assertAll(checks);
  }

  @Test
  void twoReleasesOfOneArtifactAreBothListed() throws Exception {
    String repository = hosted("maven2");
    String first = session("admin", repository);
    String second = session("admin", repository);
    deploy(repository, first, "1.0");
    deploy(repository, second, "1.1");
    assertStatus(200, publish(first, "admin"));
    var commit = publish(second, "admin");
    assertEquals(200, commit.statusCode(), "an unrelated version must not conflict: " + commit.body());
    long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
    TreeSet<String> versions;
    do {
      versions = versions(get(a, repository, METADATA, null).body());
      if (versions.size() == 2) break;
      Thread.sleep(200);
    } while (System.nanoTime() < deadline);
    assertEquals(new TreeSet<>(List.of("1.0", "1.1")), versions);
  }

  // Guarantee 7: staging does not disturb others

  @ParameterizedTest
  @ValueSource(strings = {"raw", "maven2"})
  void stagedFilesAppearNowhereOutsideTheirSession(String format) throws Exception {
    String repository = hosted(format);
    String group = group(format, repository);
    String published = "com/acme/demo/0.9/demo-0.9.pom";
    assertStatus(201, put(a, repository, published, null, pom("0.9")));
    String session = session("admin", repository);
    assertStatus(201, put(a, repository, POM, session, pom("1.0")));
    List<org.junit.jupiter.api.function.Executable> checks = new ArrayList<>();
    for (String name : List.of(repository, group)) {
      checks.add(() -> assertStatus(404, get(b, name, POM, null)));
      for (String folder : List.of("com/acme/demo/", "com/acme/demo/1.0/")) {
        checks.add(() -> assertFalse(browse(name, folder).toString().contains("1.0"), "browse " + name));
      }
    }
    for (String listing : List.of("search", "search/assets", "assets")) {
      checks.add(() -> {
        String content = listing(listing, repository).toString();
        assertTrue(content.contains("0.9"), listing + ": " + content);
        assertFalse(content.contains("1.0"), listing + ": " + content);
      });
    }
    if (format.equals("maven2")) {
      checks.add(() -> assertFalse(
          get(b, repository, METADATA, null).body().contains("1.0"), "version list"));
    }
    assertAll(checks);
  }

  @Test
  void normalUploadsContinueDuringAPromotion() throws Exception {
    String repository = raw();
    String session = session("admin", repository);
    assertStatus(201, put(a, repository, "a.txt", session, "a"));
    assertStatus(200, post(a, session, "freeze", "admin"));
    assertStatus(200, post(a, session, "preflight", "admin"));
    Future<HttpResponse<String>> promotion;
    Future<HttpResponse<String>> upload;
    boolean finished;
    try (Connection blocker = connect(); Connection observer = connect()) {
      lockBlobOwner(blocker, session, "a.txt");
      promotion = executor.submit(() -> post(a, session, "promote", "admin"));
      awaitWaiting(observer, "blob_reference", 1);
      upload = executor.submit(() -> put(b, repository, "unrelated.txt", null, "unrelated"));
      finished = settle(upload);
      assertEquals(4, deleteRepository(b, repository).statusCode() / 100);
    }
    assertStatus(200, promotion.get(60, TimeUnit.SECONDS));
    assertStatus(201, upload.get(60, TimeUnit.SECONDS));
    assertTrue(finished, "an upload to another path waited for the promotion");
  }

  // Helpers

  private static final String POM = "com/acme/demo/1.0/demo-1.0.pom";
  private static final String METADATA = "com/acme/demo/maven-metadata.xml";

  /** What mvn deploy sends: the files, then the version list it read merged with its own version. */
  private void deploy(String repository, String session, String version) throws Exception {
    String base = "com/acme/demo/" + version + "/demo-" + version;
    assertStatus(201, put(a, repository, base + ".jar", session, "jar-" + version));
    assertStatus(201, put(a, repository, base + ".pom", session, pom(version)));
    var current = get(a, repository, METADATA, session);
    TreeSet<String> versions = current.statusCode() == 200 ? versions(current.body()) : new TreeSet<>();
    versions.add(version);
    String metadata = "<metadata><groupId>com.acme</groupId><artifactId>demo</artifactId><versioning><release>"
        + version + "</release><versions><version>" + String.join("</version><version>", versions)
        + "</version></versions><lastUpdated>20261226000000</lastUpdated></versioning></metadata>";
    var sent = put(a, repository, METADATA, session, metadata);
    assertEquals(2, sent.statusCode() / 100, sent.body());
  }

  private static TreeSet<String> versions(String metadata) {
    var versions = new TreeSet<String>();
    var matcher = Pattern.compile("<version>([^<]+)</version>").matcher(metadata);
    while (matcher.find()) versions.add(matcher.group(1));
    return versions;
  }

  private static String pom(String version) {
    return "<project><modelVersion>4.0.0</modelVersion><groupId>com.acme</groupId><artifactId>demo</artifactId>"
        + "<version>" + version + "</version></project>";
  }

  private static String sha1(String content) throws Exception {
    return HexFormat.of().formatHex(
        MessageDigest.getInstance("SHA-1").digest(content.getBytes(StandardCharsets.UTF_8)));
  }

  private String raw() {
    return hosted("raw");
  }

  private String hosted(String format) {
    String name = "stg-" + String.format("%04d", NAMES.incrementAndGet());
    create(name, format + "-hosted", new HostedSettings("ALLOW",
        format.equals("maven2") ? "RELEASE" : null, format.equals("maven2") ? "PERMISSIVE" : null), null);
    return name;
  }

  private String group(String format, String... members) {
    String name = "stg-" + String.format("%04d", NAMES.incrementAndGet());
    create(name, format + "-group", null, new GroupSettings(List.of(members)));
    return name;
  }

  private void create(String name, String recipe, HostedSettings hosted, GroupSettings group) {
    a.getBean(RepositoryService.class).create(new CreateCommand(
        name, recipe, true, "default", false, hosted, null, null, null, null, group));
  }

  private String user(String repository, String... actions) {
    return userWithStaging("create,read,promote", repository, actions);
  }

  private String userWithStaging(String staging, String repository, String... actions) {
    String name = "user" + NAMES.incrementAndGet();
    var security = a.getBean(SecurityManagementService.class);
    security.savePrivilege(new PrivilegeCommand(name + "-staging", name + "-staging", null, "wildcard", false,
        Map.of("pattern", "nexus:staging:" + staging)));
    security.saveRole(role(name, repository, actions));
    security.saveUser(new UserCommand("Local", name, name, name, name + "@example.com",
        PASSWORD, null, "active", null, List.of(name), Map.of()));
    return name;
  }

  private static RoleCommand role(String name, String repository, String... actions) {
    List<String> privileges = new ArrayList<>(List.of(name + "-staging"));
    for (String action : actions) privileges.add("nx-repository-view-raw-" + repository + "-" + action);
    return new RoleCommand(name, "Local", name, null, false, privileges, List.of(), Map.of(), List.of());
  }

  private String session(String user, String... repositories) throws Exception {
    var created = createSession(user, "release-" + NAMES.incrementAndGet(), repositories);
    assertStatus(200, created);
    return JSON.readTree(created.body()).path("session").path("id").asText();
  }

  private HttpResponse<String> createSession(String user, String name, String... repositories) throws Exception {
    return send(a, "POST", "/internal/staging/sessions", user, null, "application/json",
        JSON.writeValueAsString(Map.of("name", name, "repositories", List.of(repositories))));
  }

  private HttpResponse<String> deleteRepository(ConfigurableApplicationContext replica, String name) throws Exception {
    return send(replica, "DELETE", "/internal/repositories/" + name, "admin", null, null, null);
  }

  private JsonNode internal(String path) throws Exception {
    var response = send(b, "GET", path, "admin", null, null, null);
    assertStatus(200, response);
    return JSON.readTree(response.body());
  }

  private JsonNode items(String session) throws Exception {
    return internal("/internal/staging/sessions/" + session + "/items");
  }

  private String state(String session) throws Exception {
    return internal("/internal/staging/sessions/" + session).path("session").path("state").asText();
  }

  private void update(String sql, Object... values) throws Exception {
    try (var connection = connect(); var statement = connection.prepareStatement(sql)) {
      for (int i = 0; i < values.length; i++) statement.setObject(i + 1, values[i]);
      assertEquals(1, statement.executeUpdate(), sql);
    }
  }

  /** The second pass starts where the first one ended, so that all blobs are visited. */
  private void collectGarbage() {
    for (int pass = 0; pass < 2; pass++) {
      ReflectionTestUtils.invokeMethod(a.getBean("blobGarbageCollectionWorker"), "drain");
    }
  }

  private int storedBlobs(String content) throws Exception {
    try (var connection = connect(); var statement = connection.prepareStatement(
        "SELECT COUNT(*) FROM asset_blob WHERE sha256 = ?")) {
      statement.setString(1, HexFormat.of().formatHex(
          MessageDigest.getInstance("SHA-256").digest(content.getBytes(StandardCharsets.UTF_8))));
      try (var rows = statement.executeQuery()) {
        rows.next();
        return rows.getInt(1);
      }
    }
  }

  /** Statements on staging and blob rows that one session read executes. */
  private List<String> stagingQueries(String repository, String session) throws Exception {
    var logger = (Logger) LoggerFactory.getLogger("org.springframework.jdbc.core.JdbcTemplate");
    var level = logger.getLevel();
    var events = new ListAppender<ILoggingEvent>();
    events.start();
    logger.addAppender(events);
    logger.setLevel(Level.DEBUG);
    try {
      assertEquals("a", get(a, repository, "a.txt", session).body());
    } finally {
      logger.setLevel(level);
      logger.detachAppender(events);
    }
    var queries = List.copyOf(events.list).stream()
        .filter(event -> !event.getThreadName().startsWith("scheduling"))
        .map(ILoggingEvent::getFormattedMessage)
        .filter(sql -> sql.contains("staging_") || sql.contains("asset_blob")).toList();
    assertFalse(queries.isEmpty());
    return queries;
  }

  /** Listing without what may legitimately differ: names, identifiers and timestamps. */
  private String listing(String kind, String repository) throws Exception {
    var response = send(a, "GET", "/service/rest/v1/" + kind + "?repository=" + repository, "admin", null, null, null);
    assertStatus(200, response);
    var rows = new TreeSet<String>();
    for (JsonNode item : JSON.readTree(response.body()).path("items")) {
      rows.add(comparable(item).toString().replace(repository, "REPOSITORY").replace(url(a), ""));
    }
    return String.join("\n", rows);
  }

  private static JsonNode comparable(JsonNode node) {
    if (node instanceof ObjectNode object) {
      object.remove(List.of("id", "assetId", "componentId", "lastModified", "lastUpdated", "blobCreated",
          "lastDownloaded", "createdAt", "updatedAt"));
    }
    var children = new ArrayList<JsonNode>();
    node.forEach(children::add);
    children.forEach(StagingRuntimeContract::comparable);
    if (node.isArray()) {
      children.sort(java.util.Comparator.comparing(JsonNode::toString));
      ((com.fasterxml.jackson.databind.node.ArrayNode) node).removeAll().addAll(children);
    }
    return node;
  }

  private TreeSet<String> browse(String repository, String folder) throws Exception {
    var links = new TreeSet<String>();
    var page = send(a, "GET", "/service/rest/repository/browse/" + repository + "/" + folder, "admin", null, null, null);
    if (page.statusCode() != 200) return links;
    var matcher = Pattern.compile("href=\"([^\"]+)\"").matcher(page.body());
    while (matcher.find()) links.add(matcher.group(1).replace(repository, "REPOSITORY").replace(url(a), ""));
    return links;
  }

  private static List<String> observable(HttpResponse<String> response) {
    var result = new ArrayList<>(List.of(String.valueOf(response.statusCode()), response.body()));
    for (String header : List.of("Content-Type", "Content-Length", "ETag", "Content-Disposition")) {
      result.add(header + "=" + response.headers().firstValue(header).orElse(null));
    }
    return result;
  }

  /** The version list has another author and other digests when the server generates it. */
  private static String withoutVersionList(Iterable<String> lines) {
    var kept = new ArrayList<String>();
    for (String line : lines) if (!line.contains("maven-metadata.xml")) kept.add(line);
    return String.join("\n", kept);
  }

  /** Stored assets with their component and blob, without identifiers and timestamps. */
  private String rows(String repository) throws Exception {
    try (var connection = connect(); var statement = connection.prepareStatement("""
        SELECT a.path, a.name, a.kind, a.content_type, a.size, a.attributes_json,
               c.namespace, c.name, c.version, c.kind, c.attributes_json,
               b.sha256, b.sha1, b.md5, b.content_type, b.created_by, b.created_by_ip, s.keywords
        FROM asset a JOIN repository r ON r.id = a.repository_id
        LEFT JOIN component c ON c.id = a.component_id
        LEFT JOIN component_search s ON s.component_id = c.id
        LEFT JOIN asset_blob b ON b.id = a.asset_blob_id
        WHERE r.name = ? ORDER BY a.path
        """)) {
      statement.setString(1, repository);
      var lines = new ArrayList<String>();
      try (var rows = statement.executeQuery()) {
        while (rows.next()) {
          var line = new ArrayList<String>();
          for (int column = 1; column <= 18; column++) line.add(rows.getString(column));
          lines.add(line.toString().replace(repository, "REPOSITORY")
              .replaceAll("\\d{4}-\\d\\d-\\d\\dT[0-9:.]+Z", "TIME"));
        }
      }
      assertFalse(lines.isEmpty());
      return String.join("\n", lines);
    }
  }

  /** Everything stored for one live file. Only the reference count of its blob may change. */
  private String storedRow(String repository, String path) throws Exception {
    try (var connection = connect(); var statement = connection.prepareStatement("""
        SELECT a.*, b.id, b.blob_ref, b.sha256, b.size, b.content_type, b.created_by, b.created_by_ip,
               b.created_at, b.blob_created_at, b.blob_updated_at, b.deleted_at
        FROM asset a JOIN repository r ON r.id = a.repository_id
        JOIN asset_blob b ON b.id = a.asset_blob_id WHERE r.name = ? AND a.path = ?
        """)) {
      statement.setString(1, repository);
      statement.setString(2, path);
      try (var rows = statement.executeQuery()) {
        assertTrue(rows.next(), path);
        var row = new StringBuilder();
        for (int column = 1; column <= rows.getMetaData().getColumnCount(); column++) {
          row.append(rows.getMetaData().getColumnLabel(column)).append('=').append(rows.getString(column)).append(' ');
        }
        return row.toString();
      }
    }
  }

  private int orphanedStagingReferences() throws Exception {
    try (var connection = connect(); var statement = connection.createStatement();
        var rows = statement.executeQuery("SELECT COUNT(*) FROM blob_reference r WHERE r.owner_type = 'staging_item'"
            + " AND NOT EXISTS (SELECT 1 FROM staging_item i WHERE i.id = r.owner_id)")) {
      rows.next();
      return rows.getInt(1);
    }
  }

  /** A deletion removes the privileges of the repository last, after it locked and deleted the row. */
  private void pauseDeletion(Connection connection, String repository) throws Exception {
    connection.setAutoCommit(false);
    try (var statement = connection.prepareStatement(
        "SELECT privilege_id FROM security_privilege WHERE privilege_id LIKE ? FOR UPDATE")) {
      statement.setString(1, "nx-repository-view-raw-" + repository + "-%");
      try (var rows = statement.executeQuery()) {
        assertTrue(rows.next(), repository);
      }
    }
  }

  private void lockBlobOwner(Connection connection, String session, String path) throws Exception {
    connection.setAutoCommit(false);
    try (var statement = connection.prepareStatement(
        "SELECT owner_id FROM blob_reference WHERE owner_type = 'staging_item' AND owner_id ="
            + " (SELECT id FROM staging_item WHERE session_id = ? AND logical_path = ?) FOR UPDATE")) {
      statement.setLong(1, Long.parseLong(session));
      statement.setString(2, path);
      try (var rows = statement.executeQuery()) {
        assertTrue(rows.next(), path);
      }
    }
  }

  private void awaitWaiting(Connection observer, String table, int count) throws Exception {
    long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
    while (waitingStatements(observer, table) < count) {
      assertTrue(System.nanoTime() < deadline, "no statement waits on " + table);
      Thread.sleep(50);
    }
  }

  /** Lets an operation finish if nothing blocks it. Returns whether it did. */
  private static boolean settle(Future<?> operation) throws Exception {
    try {
      operation.get(10, TimeUnit.SECONDS);
      return true;
    } catch (TimeoutException blocked) {
      return false;
    } catch (java.util.concurrent.ExecutionException failed) {
      return true;
    }
  }

  private void awaitBody(String expected, ConfigurableApplicationContext replica, String repository, String path,
      String message) throws Exception {
    long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
    String body;
    do {
      body = get(replica, repository, path, null).body();
      if (expected.equals(body)) return;
      Thread.sleep(200);
    } while (System.nanoTime() < deadline);
    assertEquals(expected, body, message);
  }

  private void awaitForbiddenUpload(String repository, String user) throws Exception {
    long deadline = System.nanoTime() + Duration.ofSeconds(60).toNanos();
    int status;
    do {
      status = send(a, "PUT", "/repository/" + repository + "/probe.txt", user, null, "text/plain", "x").statusCode();
      if (status == 403) return;
      Thread.sleep(200);
    } while (System.nanoTime() < deadline);
    assertEquals(403, status);
  }

  private static void assertStatus(int expected, HttpResponse<String> response) {
    assertEquals(expected, response.statusCode(),
        () -> response.request().method() + " " + response.uri() + ": " + response.body());
  }

  private HttpResponse<String> get(ConfigurableApplicationContext replica, String repository, String path,
      String session) throws Exception {
    return send(replica, "GET", "/repository/" + repository + "/" + path, "admin", session, null, null);
  }

  private HttpResponse<String> put(ConfigurableApplicationContext replica, String repository, String path,
      String session, String body) throws Exception {
    return send(replica, "PUT", "/repository/" + repository + "/" + path, "admin", session,
        "application/octet-stream", body);
  }

  /** Freezes the session and promotes it. */
  private HttpResponse<String> publish(String session, String user) throws Exception {
    var frozen = post(a, session, "freeze", user);
    return frozen.statusCode() == 200 ? post(a, session, "promote", user) : frozen;
  }

  private HttpResponse<String> post(ConfigurableApplicationContext replica, String session, String action,
      String user) throws Exception {
    return send(replica, "POST", "/internal/staging/sessions/" + session + "/" + action, user, null, null, null);
  }

  private HttpResponse<String> send(ConfigurableApplicationContext replica, String method, String path, String user,
      String session, String type, String body) throws Exception {
    var request = HttpRequest.newBuilder(
            URI.create(url(replica) + (session == null ? "" : "/staging/" + session) + path)).timeout(Duration.ofSeconds(90))
        .header("Authorization", "Basic " + Base64.getEncoder().encodeToString(
            (user + ":" + PASSWORD).getBytes(StandardCharsets.UTF_8)))
        .method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
    if (type != null) request.header("Content-Type", type);
    return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
  }

  private static ConfigurableApplicationContext start(Map<String, Object> properties) {
    return new SpringApplicationBuilder(KkRepoApplication.class).profiles("test").run(properties.entrySet().stream()
        .map(entry -> "--" + entry.getKey() + "=" + entry.getValue()).toArray(String[]::new));
  }

  private static String url(ConfigurableApplicationContext context) {
    return "http://127.0.0.1:" + ((WebServerApplicationContext) context).getWebServer().getPort()
        + context.getEnvironment().getProperty("server.servlet.context-path", "").replaceAll("/$", "");
  }
}
