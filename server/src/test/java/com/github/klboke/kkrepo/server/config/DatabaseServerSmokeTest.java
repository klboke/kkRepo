package com.github.klboke.kkrepo.server.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.core.security.SecretCipher;
import com.github.klboke.kkrepo.persistence.jdbc.api.AssetDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.BrowseNodeDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.CacheVersionDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.CleanupPolicyDao.CleanupRun;
import com.github.klboke.kkrepo.persistence.jdbc.api.MetadataRebuildDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.RepositoryDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.SecurityAuditDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.RepositoryRecord;
import com.github.klboke.kkrepo.persistence.jdbc.internal.JdbcBrowseNodeDao;
import com.github.klboke.kkrepo.persistence.jdbc.internal.support.JsonColumns;
import com.github.klboke.kkrepo.persistence.jdbc.spi.DatabaseDialect;
import com.github.klboke.kkrepo.persistence.jdbc.spi.DatabaseDialects;
import com.github.klboke.kkrepo.persistence.jdbc.spi.DatabaseType;
import com.github.klboke.kkrepo.protocol.maven.path.MavenPath;
import com.github.klboke.kkrepo.server.BlobStoresController.BlobStoreRequest;
import com.github.klboke.kkrepo.server.BlobStoresController;
import com.github.klboke.kkrepo.server.KkRepoApplication;
import com.github.klboke.kkrepo.server.cleanup.CleanupPolicyService.PolicyCommand;
import com.github.klboke.kkrepo.server.cleanup.CleanupPolicyService.ScheduleCommand;
import com.github.klboke.kkrepo.server.cleanup.CleanupPolicyService;
import com.github.klboke.kkrepo.server.cleanup.CleanupRunService.RunCommand;
import com.github.klboke.kkrepo.server.cleanup.CleanupRunService;
import com.github.klboke.kkrepo.server.runtime.BlobStorageRegistry;
import com.github.klboke.kkrepo.server.runtime.RepositoryExceptions.NotFoundException;
import com.github.klboke.kkrepo.server.maven.MavenHostedService;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntimeRegistry;
import com.github.klboke.kkrepo.server.raw.RawHostedService;
import com.github.klboke.kkrepo.server.catalog.RepositoryCommands.CreateCommand;
import com.github.klboke.kkrepo.server.catalog.RepositoryCommands.GroupSettings;
import com.github.klboke.kkrepo.server.catalog.RepositoryCommands.HostedSettings;
import com.github.klboke.kkrepo.server.catalog.RepositoryCommands.ProxySettings;
import com.github.klboke.kkrepo.server.repositories.RepositoryService;
import com.github.klboke.kkrepo.server.security.SecurityManagementService;
import com.github.klboke.kkrepo.server.security.SecurityPayloads.AdminBootstrapCommand;
import com.sun.net.httpserver.HttpServer;
import java.io.ByteArrayInputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.health.actuate.endpoint.HealthEndpoint;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.session.FindByIndexNameSessionRepository;
import org.springframework.session.Session;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.mysql.MySQLContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** Full runtime smoke matrix for fresh migration, repeat startup, health, and cross-node sessions. */
class DatabaseServerSmokeTest {
  private static final MySQLContainer MYSQL = new MySQLContainer("mysql:8.0")
      .withDatabaseName("kkrepo")
      .withUsername("kkrepo")
      .withPassword("kkrepo")
      .withTmpFs(Map.of("/var/lib/mysql", "rw"));
  private static final PostgreSQLContainer POSTGRESQL = new PostgreSQLContainer(
      System.getProperty("kkrepo.test.postgresql.image", "postgres:12"))
      .withDatabaseName("kkrepo")
      .withUsername("kkrepo")
      .withPassword("kkrepo")
      // An explicit test data path works across PostgreSQL 12 and the new 18+ image layout.
      .withEnv("PGDATA", "/var/lib/postgresql/kkrepo-test-data")
      .withTmpFs(Map.of("/var/lib/postgresql", "rw"));

  @AfterAll
  static void stopDatabases() {
    if (MYSQL.isRunning()) {
      MYSQL.stop();
    }
    if (POSTGRESQL.isRunning()) {
      POSTGRESQL.stop();
    }
  }

  @Test
  void mysqlSupportsFreshAndRepeatStartupWithCrossNodeSession() throws Exception {
    MYSQL.start();
    smoke(
        DatabaseType.MYSQL,
        MYSQL.getJdbcUrl() + "?useUnicode=true&characterEncoding=utf8&useSSL=false"
            + "&allowPublicKeyRetrieval=true&connectionTimeZone=UTC",
        MYSQL.getUsername(),
        MYSQL.getPassword());
  }

  @Test
  void postgresqlSupportsFreshAndRepeatStartupWithCrossNodeSession() throws Exception {
    POSTGRESQL.start();
    smoke(DatabaseType.POSTGRESQL, POSTGRESQL.getJdbcUrl(),
        POSTGRESQL.getUsername(), POSTGRESQL.getPassword());
  }

  private static void concurrentSiblingDeletion(ConfigurableApplicationContext first,
      ConfigurableApplicationContext second, String mode) throws Exception {
    String directory = "sibling-delete-" + mode;
    boolean batch = mode.equals("directory-batch");
    boolean deleteDirectory = batch || mode.equals("directory");
    // Each first file leaves a sibling, keeping its branch locked until the last file
    // reaches the shared parent. Both branches must take that parent lock up front.
    String leftBranch = directory + "/first";
    String rightBranch = directory + "/second";
    String firstPath = leftBranch + (deleteDirectory ? "/a.txt" : ".txt");
    String secondPath = rightBranch + (deleteDirectory ? "/a.txt" : ".txt");
    List<String> paths = batch
        ? List.of(firstPath, secondPath, leftBranch + "/b.txt", rightBranch + "/b.txt")
        : List.of(firstPath, secondPath);
    var runtime = first.getBean(RepositoryRuntimeRegistry.class).resolve("directory-raw").orElseThrow();
    var otherRuntime = second.getBean(RepositoryRuntimeRegistry.class).resolve("directory-raw").orElseThrow();
    // Distinct batch payloads keep shared blob locks out of the concurrency test.
    for (String path : paths) put(first, runtime, path, batch ? path : "retained");
    var secondAsset = second.getBean(AssetDao.class).findAssetByPath(runtime.id(), secondPath).orElseThrow();
    var branchNodes = deleteDirectory ? java.util.Set.of(
        first.getBean(BrowseNodeDao.class).findNode(runtime.id(), leftBranch).orElseThrow().id(),
        first.getBean(BrowseNodeDao.class).findNode(runtime.id(), rightBranch).orElseThrow().id())
        : java.util.Set.<Long>of();
    var branchesLocked = new CountDownLatch(2);
    var batches = new java.util.concurrent.atomic.AtomicInteger();
    var attempts = new java.util.concurrent.atomic.AtomicInteger();
    var deadlocks = new java.util.concurrent.atomic.AtomicInteger();
    var failOnce = new java.util.concurrent.atomic.AtomicBoolean(!batch);
    for (ConfigurableApplicationContext context : List.of(first, second)) {
      var initial = new java.util.concurrent.atomic.AtomicBoolean(true);
      JdbcTemplate jdbc = new JdbcTemplate(context.getBean(JdbcTemplate.class).getDataSource()) {
        @Override public <T> List<T> queryForList(String sql, Class<T> type, Object... args) {
          List<T> result = super.queryForList(sql, type, args);
          if (batch && sql.contains("AND asset_id IS NULL FOR UPDATE")) synchronizeBranches();
          if (sql.contains("WHERE asset_id = ? FOR UPDATE")) {
            attempts.incrementAndGet();
            if (branchNodes.isEmpty()) synchronizeBranches();
          }
          return result;
        }
        @Override public <T> List<T> query(String sql, RowMapper<T> mapper, Object... args) {
          List<T> result = super.query(sql, mapper, args);
          if (sql.startsWith("SELECT parent_id, asset_id, has_asset_subtree")
              && branchNodes.contains(args[0])) synchronizeBranches();
          return result;
        }
        private void synchronizeBranches() {
          // Give the other deletion time to lock its own branch before either reaches the common
          // ancestor. Parent-first locking keeps it out, so its arrival is not required.
          if (initial.getAndSet(false)) {
            branchesLocked.countDown();
            try { branchesLocked.await(2, TimeUnit.SECONDS); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new AssertionError(e); }
          }
        }
      };
      for (String bean : List.of("rawAssetWriter", "browseContentDeleteController")) {
        org.springframework.test.util.ReflectionTestUtils.setField(
            context.getBean(bean), "browseNodeDao",
            new JdbcBrowseNodeDao(jdbc, context.getBean(DatabaseDialect.class)) {
              @Override public boolean deleteFlatLeaves(long repositoryId, long directoryId, List<Long> ids) {
                batches.incrementAndGet();
                assertTrue(branchNodes.contains(directoryId));
                assertEquals(paths.size() / 2, ids.size());
                try {
                  return super.deleteFlatLeaves(repositoryId, directoryId, ids);
                } catch (PessimisticLockingFailureException e) {
                  deadlocks.incrementAndGet();
                  throw e;
                }
              }
              @Override public int deleteByAssetId(long assetId) {
                int deleted;
                try {
                  deleted = super.deleteByAssetId(assetId);
                } catch (PessimisticLockingFailureException e) {
                  deadlocks.incrementAndGet();
                  throw e;
                }
                if (failOnce.getAndSet(false)) throw new CannotAcquireLockException("injected after pruning");
                return deleted;
              }
            });
      }
    }
    try (var executor = Executors.newFixedThreadPool(2)) {
      java.util.concurrent.Callable<Integer> deleteLeft;
      java.util.concurrent.Callable<Integer> deleteRight;
      if (deleteDirectory) {
        String route = "/internal/browse/directory-raw/directory-deletion";
        String leftCommand = BrowseDirectoryDeletionSmokeChecks.command(
            BrowseDirectoryDeletionSmokeChecks.preview(first, route, leftBranch));
        String rightCommand = BrowseDirectoryDeletionSmokeChecks.command(
            BrowseDirectoryDeletionSmokeChecks.preview(second, route, rightBranch));
        deleteLeft = () -> BrowseDirectoryDeletionSmokeChecks.request(first, "POST", route, leftCommand, true).statusCode();
        deleteRight = () -> BrowseDirectoryDeletionSmokeChecks.request(second, "POST", route, rightCommand, true).statusCode();
      } else if (mode.equals("browse")) {
        String route = "/internal/browse/directory-raw?path=";
        deleteLeft = () -> BrowseDirectoryDeletionSmokeChecks.request(first, "DELETE", route + firstPath, null, true).statusCode();
        deleteRight = () -> BrowseDirectoryDeletionSmokeChecks.request(second, "DELETE", route + secondPath, null, true).statusCode();
      } else {
        deleteLeft = () -> first.getBean(RawHostedService.class).delete(runtime, firstPath).status();
        deleteRight = () -> second.getBean(RawHostedService.class).deleteById(otherRuntime, secondAsset.id()).status();
      }
      var left = executor.submit(deleteLeft);
      var right = executor.submit(deleteRight);
      assertEquals(mode.equals("raw") ? 204 : 200, left.get(40, TimeUnit.SECONDS));
      assertEquals(mode.equals("raw") ? 204 : 200, right.get(40, TimeUnit.SECONDS));
    } finally {
      for (ConfigurableApplicationContext context : List.of(first, second)) {
        for (String bean : List.of("rawAssetWriter", "browseContentDeleteController")) {
          org.springframework.test.util.ReflectionTestUtils.setField(
              context.getBean(bean), "browseNodeDao", context.getBean(BrowseNodeDao.class));
        }
      }
    }
    assertEquals(0, deadlocks.get(), mode + ": sibling deletions must serialize on their common ancestor");
    if (batch) {
      assertEquals(2, batches.get(), "each directory must be pruned in one batch without retries");
      assertEquals(0, attempts.get(), "flat sibling directories should not trigger per-file pruning");
    } else {
      assertTrue(attempts.get() >= 3, mode + ": a transient failure must retry the entire deletion");
    }
    assertTrue(first.getBean(BrowseNodeDao.class).findNode(runtime.id(), directory).isEmpty());
    for (String path : paths) {
      assertTrue(first.getBean(AssetDao.class).findAssetByPath(runtime.id(), path).isEmpty(), path);
    }
  }

  private static void concurrentBrowseInsertion(ConfigurableApplicationContext first,
      ConfigurableApplicationContext second, boolean assetParent) throws Exception {
    String directory = "concurrent-index-" + (assetParent ? "bound" : "folder");
    String oldPath = assetParent ? directory : directory + "/old.txt";
    String newPath = directory + "/new.txt";
    var runtime = first.getBean(RepositoryRuntimeRegistry.class).resolve("directory-raw").orElseThrow();
    var otherRuntime = second.getBean(RepositoryRuntimeRegistry.class).resolve("directory-raw").orElseThrow();
    put(first, runtime, oldPath, "retained");
    var oldAsset = first.getBean(AssetDao.class).findAssetByPath(runtime.id(), oldPath).orElseThrow();
    var parent = first.getBean(BrowseNodeDao.class).findNode(runtime.id(), directory).orElseThrow();
    var uploaded = new CountDownLatch(1);
    var commitUpload = new CountDownLatch(1);
    var pruning = new CountDownLatch(1);
    JdbcTemplate jdbc = new JdbcTemplate(first.getBean(JdbcTemplate.class).getDataSource()) {
      @Override public <T> List<T> query(String sql, RowMapper<T> mapper, Object... args) {
        if (sql.contains("FROM browse_node WHERE id = ? FOR UPDATE") && args[0].equals(parent.id())) pruning.countDown();
        return super.query(sql, mapper, args);
      }
      @Override public <T> List<T> queryForList(String sql, Class<T> type, Object... args) {
        if (assetParent && sql.contains("WHERE asset_id = ? FOR UPDATE")) pruning.countDown();
        return super.queryForList(sql, type, args);
      }
      @Override public int update(String sql, Object... args) {
        // Also reaches the former unsafe implementation, after it computed stale child counts.
        if (sql.startsWith("DELETE FROM browse_node WHERE id IN")
            || (assetParent && sql.equals("DELETE FROM browse_node WHERE asset_id = ?"))) pruning.countDown();
        return super.update(sql, args);
      }
    };
    try (var executor = Executors.newFixedThreadPool(2)) {
      var upload = executor.submit(() -> transaction(second, TransactionDefinition.ISOLATION_DEFAULT)
          .execute(status -> {
            put(second, otherRuntime, newPath, "retained");
            uploaded.countDown();
            await(commitUpload);
            return null;
          }));
      try {
        assertTrue(uploaded.await(10, TimeUnit.SECONDS), "upload holds an uncommitted Browse child");
        var delete = executor.submit(() -> transaction(first, TransactionDefinition.ISOLATION_DEFAULT)
            .execute(status -> {
              // Establish an old MySQL snapshot: only locking reads can observe the later commit.
              jdbc.queryForObject("SELECT COUNT(*) FROM browse_node", Long.class);
              return new JdbcBrowseNodeDao(jdbc, first.getBean(DatabaseDialect.class))
                  .deleteByAssetId(oldAsset.id());
            }));
        try {
          assertTrue(pruning.await(10, TimeUnit.SECONDS), "pruning must reach the contested parent");
          assertThrows(TimeoutException.class, () -> delete.get(250, TimeUnit.MILLISECONDS));
        } finally { commitUpload.countDown(); }
        upload.get(20, TimeUnit.SECONDS);
        assertEquals(1, delete.get(20, TimeUnit.SECONDS));
      } finally { commitUpload.countDown(); }
    }
    var nodes = first.getBean(BrowseNodeDao.class);
    var retainedParent = nodes.findNode(runtime.id(), directory).orElseThrow();
    assertNull(retainedParent.assetId());
    assertTrue(retainedParent.hasAssetSubtree());
    assertTrue(nodes.listChildren(runtime.id(), directory).stream().anyMatch(node -> newPath.equals(node.path()) && node.leaf()));
    assertTrue(first.getBean(AssetDao.class).findAssetByPath(runtime.id(), newPath).isPresent());
    assertEquals("retained", BrowseDirectoryDeletionSmokeChecks.request(first, "GET",
        "/repository/directory-raw/" + newPath, null, true).body());
  }

  private static void put(ConfigurableApplicationContext context, RepositoryRuntime runtime, String path, String body) {
    context.getBean(RawHostedService.class).put(runtime, path,
        new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8)), "text/plain", "admin", null);
  }

  private static void await(CountDownLatch latch) {
    try { assertTrue(latch.await(30, TimeUnit.SECONDS)); }
    catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new AssertionError(e); }
  }

  private static TransactionTemplate transaction(ConfigurableApplicationContext context, int isolation) {
    var transaction = new TransactionTemplate(context.getBean(PlatformTransactionManager.class));
    transaction.setIsolationLevel(isolation);
    return transaction;
  }

  private static void smoke(
      DatabaseType type,
      String url,
      String username,
      String password) throws Exception {
    Map<String, Object> properties = properties(type, url, username, password);
    HttpServer upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    upstream.createContext("/artifact.txt", exchange -> {
      try (exchange) {
        if (!"Bearer legacy-fixture-bearer".equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
          exchange.sendResponseHeaders(401, -1);
          return;
        }
        byte[] body = "authenticated legacy proxy artifact".getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "text/plain");
        exchange.sendResponseHeaders(200, body.length);
        exchange.getResponseBody().write(body);
      }
    });
    upstream.start();
    try {
      smokeWithCredentialUpgrade(type, new DriverManagerDataSource(url, username, password), properties,
          "http://127.0.0.1:" + upstream.getAddress().getPort() + "/");
    } finally {
      upstream.stop(0);
    }
  }

  private static void smokeWithCredentialUpgrade(DatabaseType type, DriverManagerDataSource source,
      Map<String, Object> properties, String remoteUrl) throws Exception {
    var dialect = DatabaseDialects.load(type);
    var baseline = Flyway.configure().dataSource(source).locations("classpath:db/migration/" + type.id()).target("60");
    new DatabaseBackendConfiguration().databaseFlywayCustomizer(dialect).customize(baseline);
    baseline.load().migrate();
    var jdbc = new JdbcTemplate(source);
    var json = new JsonColumns(new ObjectMapper(), dialect);
    var configured = new SecretCipher(properties.get("kkrepo.security.encryption.credential-secret").toString());
    var legacy = new SecretCipher("kkrepo-development-credential-secret");
    var legacyToken = legacy.encrypt("legacy-fixture-bearer");
    var currentToken = configured.encrypt("current-fixture-bearer");
    var legacyPassword = legacy.encrypt("legacy-upstream-password");
    var legacyProxyPassword = legacy.encrypt("legacy-egress-password");
    var unknown = new SecretCipher("unrelated-test-key").encrypt("unreadable-password");
    jdbc.update("INSERT INTO blob_store (name, type, attributes_json) VALUES ('credential-fixture', 'file', ?)",
        json.parameter(Map.of("path", "credential-fixture")));
    Long store = jdbc.queryForObject("SELECT id FROM blob_store WHERE name = 'credential-fixture'", Long.class);
    insertCredentialProxy(jdbc, json, "credential-fixture-legacy", store, remoteUrl, true,
        Map.of("remoteBearerToken", legacyToken));
    insertCredentialProxy(jdbc, json, "credential-fixture-mixed", store, remoteUrl, false,
        Map.of("remoteBearerToken", currentToken, "remotePassword", legacyPassword,
            "outboundProxyPassword", legacyProxyPassword));
    insertCredentialProxy(jdbc, json, "credential-fixture-unknown", store, remoteUrl, false,
        Map.of("remotePassword", unknown));
    jdbc.update("""
        INSERT INTO repository (name, format, type, recipe_name, online, blob_store_id, attributes_json)
        VALUES ('credential-fixture-docker', 'docker', 'hosted', 'docker-hosted', false, ?, ?)
        """, store, json.parameter(Map.of("docker", Map.of("connectorPort", 5100, "connectorEnabled", false))));
    var failure = assertThrows(RuntimeException.class, () -> {
      try (var ignored = start(properties)) {
        // Opening the context must fail while database initialization validates the encrypted rows.
      }
    });
    Throwable cause = failure;
    while (cause.getCause() != null) {
      cause = cause.getCause();
    }
    assertTrue(cause.getMessage().contains("remotePassword for repository credential-fixture-unknown"));
    assertFalse(cause.getMessage().contains(unknown));
    assertEquals(legacyToken, proxyFields(jdbc, json, "credential-fixture-legacy").get("remoteBearerToken"));
    assertEquals(legacyPassword, proxyFields(jdbc, json, "credential-fixture-mixed").get("remotePassword"));
    assertEquals(unknown, proxyFields(jdbc, json, "credential-fixture-unknown").get("remotePassword"));
    jdbc.update("DELETE FROM repository WHERE name = 'credential-fixture-unknown'");

    smokeAfterUpgrade(type, properties, jdbc, json, configured, currentToken);
  }

  private static void smokeAfterUpgrade(DatabaseType type, Map<String, Object> properties, JdbcTemplate upgradeJdbc,
      JsonColumns json, SecretCipher configured, String currentToken) throws Exception {
    Map<?, ?> migrated;
    try (ConfigurableApplicationContext first = start(properties);
         ConfigurableApplicationContext second = start(properties)) {
      migrated = proxyFields(upgradeJdbc, json, "credential-fixture-mixed");
      assertEquals(currentToken, migrated.get("remoteBearerToken"));
      assertEquals("legacy-upstream-password", configured.decrypt(migrated.get("remotePassword").toString()));
      assertEquals("legacy-egress-password", configured.decrypt(migrated.get("outboundProxyPassword").toString()));

      var repositoryDao = first.getBean(RepositoryDao.class);
      var docker = repositoryDao.listDockerConnectorRepositories().stream()
          .filter(record -> record.name().equals("credential-fixture-docker")).findFirst().orElseThrow();
      assertEquals(5100, docker.settings().get("connectorPort"));
      var legacy = repositoryDao.findByName("credential-fixture-legacy").orElseThrow();
      repositoryDao.insert(new RepositoryRecord(null, "credential-fixture-new", RepositoryFormat.RAW,
          RepositoryType.PROXY, "raw-proxy", false, legacy.blobStoreId(), null, legacy.proxyRemoteUrl(),
          null, null, null, true, Map.of("proxy", Map.of("remotePassword", "new-upstream-password"))));
      String newCiphertext = proxyFields(upgradeJdbc, json, "credential-fixture-new").get("remotePassword").toString();
      assertTrue(SecretCipher.isEncrypted(newCiphertext));
      assertEquals("new-upstream-password", configured.decrypt(newCiphertext));
      assertEquals(type, first.getBean(DatabaseDialect.class).type());
      assertEquals(type, second.getBean(DatabaseDialect.class).type());
      assertEquals(0, first.getBean(Flyway.class).info().pending().length);
      assertEquals(0, second.getBean(Flyway.class).info().pending().length);
      assertTrue(((WebServerApplicationContext) first).getWebServer().getPort() > 0);
      assertEquals("UP", first.getBean(HealthEndpoint.class).health().getStatus().getCode());
      assertEquals("UP", second.getBean(HealthEndpoint.class).health().getStatus().getCode());

      exerciseSharedApplicationFlows(first, second);
      verifyUpgradedProxyDownload(second);
      NexusManagementSmokeChecks.exercise(first, second);
      YumRepositoryDeletionSmokeChecks.exercise(first, second);
      GroupCacheReclamationSmokeChecks.exercise(first, second);
      MavenSnapshotCleanupSmokeChecks.exercise(first, second, repositoryId -> {
        JdbcTemplate jdbc = first.getBean(JdbcTemplate.class);
        jdbc.update("UPDATE asset SET last_updated_at = ? WHERE repository_id = ?",
            java.sql.Timestamp.from(Instant.now().minusSeconds(86400 * 30L)), repositoryId);
        jdbc.update("DELETE FROM maven_snapshot_family WHERE repository_id = ?", repositoryId);
      });
      com.github.klboke.kkrepo.server.cache.CacheInvalidationSmokeChecks.verify(
          first.getBean(com.zaxxer.hikari.HikariDataSource.class), source -> {
            JdbcTemplate jdbc = new JdbcTemplate(source);
            return new com.github.klboke.kkrepo.server.cache.CacheInvalidationSmokeChecks.Persistence(
                new com.github.klboke.kkrepo.persistence.jdbc.internal.JdbcCacheVersionDao(
                    jdbc, first.getBean(DatabaseDialect.class)),
                new org.springframework.jdbc.datasource.DataSourceTransactionManager(source), jdbc::execute);
          }, type == DatabaseType.MYSQL);
      com.github.klboke.kkrepo.server.docker.DockerUploadTransactionSmokeChecks.verify(
          first.getBean(com.zaxxer.hikari.HikariDataSource.class), source ->
              new com.github.klboke.kkrepo.server.docker.DockerUploadTransactionSmokeChecks.Persistence(
                  com.github.klboke.kkrepo.persistence.jdbc.internal.JdbcPersistenceStoreFactory.createStores(
                      new JdbcTemplate(source), first.getBean(DatabaseDialect.class)),
                  new org.springframework.jdbc.datasource.DataSourceTransactionManager(source)));
      com.github.klboke.kkrepo.server.pypi.PypiCacheInvalidationSmokeChecks.verify(first, second);
      com.github.klboke.kkrepo.server.composer.ComposerRouteCacheSmokeChecks.verify(first, second);
      BrowseDirectoryDeletionSmokeChecks.exercise(first, second);
      for (String mode : List.of("raw", "browse", "directory", "directory-batch")) {
        concurrentSiblingDeletion(first, second, mode);
      }
      concurrentBrowseInsertion(first, second, false);
      concurrentBrowseInsertion(first, second, true);
      com.github.klboke.kkrepo.server.npm.NpmHostedPublicationSmokeSupport.verify(first, second);
      com.github.klboke.kkrepo.server.npm.NpmHostedPublicationSmokeSupport.verifyDeadlockRetry(first, second);

      @SuppressWarnings("unchecked")
      FindByIndexNameSessionRepository<Session> firstSessions =
          (FindByIndexNameSessionRepository<Session>) first.getBean(
              FindByIndexNameSessionRepository.class);
      @SuppressWarnings("unchecked")
      FindByIndexNameSessionRepository<Session> secondSessions =
          (FindByIndexNameSessionRepository<Session>) second.getBean(
              FindByIndexNameSessionRepository.class);
      Session created = firstSessions.createSession();
      created.setAttribute("replica", "node-one");
      firstSessions.save(created);
      Session loaded = secondSessions.findById(created.getId());
      assertNotNull(loaded);
      assertEquals("node-one", loaded.getAttribute("replica"));
    }
    Map<String, Object> custom = new LinkedHashMap<>(properties);
    custom.put("kkrepo.compatibility.repository-url-prefix", "/r");
    custom.put("kkrepo.security.forwarded-headers.trusted-proxies", "127.0.0.1");
    try (ConfigurableApplicationContext application = start(custom)) {
      RecentIssueSmokeChecks.exercise(application);
    }
    assertEquals(migrated, proxyFields(upgradeJdbc, json, "credential-fixture-mixed"));
  }

  private static void insertCredentialProxy(JdbcTemplate jdbc, JsonColumns json, String name, long store,
      String remoteUrl, boolean online, Map<String, Object> credentials) {
    jdbc.update("""
        INSERT INTO repository (name, format, type, recipe_name, online, blob_store_id, proxy_remote_url, attributes_json)
        VALUES (?, 'raw', 'proxy', 'raw-proxy', ?, ?, ?, ?)
        """, name, online, store, remoteUrl, json.parameter(Map.of("proxy", credentials)));
  }

  private static Map<?, ?> proxyFields(JdbcTemplate jdbc, JsonColumns json, String repository) {
    String raw = jdbc.queryForObject("SELECT attributes_json FROM repository WHERE name = ?", String.class, repository);
    return (Map<?, ?>) json.read(raw).get("proxy");
  }

  private static void verifyUpgradedProxyDownload(ConfigurableApplicationContext context) throws Exception {
    int port = ((WebServerApplicationContext) context).getWebServer().getPort();
    String authorization = "Basic " + Base64.getEncoder().encodeToString(
        "admin:SmokeAdmin1234!".getBytes(StandardCharsets.UTF_8));
    try (var client = HttpClient.newHttpClient()) {
      var request = HttpRequest.newBuilder(
          URI.create("http://127.0.0.1:" + port + "/repository/credential-fixture-legacy/artifact.txt"))
          .header("Authorization", authorization).timeout(Duration.ofSeconds(15)).build();
      var response = client.send(request, HttpResponse.BodyHandlers.ofString());
      assertEquals(200, response.statusCode(), response.body());
      assertEquals("authenticated legacy proxy artifact", response.body());
    }
  }

  private static void exerciseSharedApplicationFlows(
      ConfigurableApplicationContext first,
      ConfigurableApplicationContext second) throws Exception {
    SecurityManagementService firstSecurity = first.getBean(SecurityManagementService.class);
    SecurityManagementService secondSecurity = second.getBean(SecurityManagementService.class);
    assertTrue(firstSecurity.adminBootstrapStatus().required());
    firstSecurity.initializeAdmin(new AdminBootstrapCommand(
        "SmokeAdmin1234!", "SmokeAdmin1234!", false));
    assertFalse(secondSecurity.adminBootstrapStatus().required());
    assertEquals("admin", secondSecurity.findUser("Local", "admin").orElseThrow().userId());

    String blobPath = Files.createTempDirectory("kkrepo-smoke-blob-").toString();
    first.getBean(BlobStoresController.class).create(new BlobStoreRequest(
        "smoke-file", "file", "file", null, null, null, null, blobPath,
        null, null, null));

    RepositoryService firstRepositories = first.getBean(RepositoryService.class);
    var hosted = firstRepositories.create(new CreateCommand(
        "smoke-hosted", "maven2-hosted", true, "smoke-file", true,
        new HostedSettings("ALLOW", "RELEASE", "STRICT"),
        null, null, null, null, null));
    var proxy = firstRepositories.create(new CreateCommand(
        "smoke-proxy", "maven2-proxy", true, "smoke-file", true,
        null, new ProxySettings("http://127.0.0.1:9/maven2", 1440, 1440, true),
        null, null, null, null));
    var group = firstRepositories.create(new CreateCommand(
        "smoke-group", "maven2-group", true, "smoke-file", true,
        null, null, null, null, null,
        new GroupSettings(List.of("smoke-hosted", "smoke-proxy"))));
    assertEquals(RepositoryType.HOSTED, hosted.type());
    assertEquals(RepositoryType.PROXY, proxy.type());
    assertEquals(RepositoryType.GROUP, group.type());
    assertEquals(List.of("smoke-hosted", "smoke-proxy"), group.group().memberNames());
    RepositoryService secondRepositories = second.getBean(RepositoryService.class);
    assertEquals(RepositoryType.HOSTED, secondRepositories.get("smoke-hosted").type());
    assertEquals(RepositoryType.PROXY, secondRepositories.get("smoke-proxy").type());
    assertEquals(RepositoryType.GROUP, secondRepositories.get("smoke-group").type());

    RepositoryRuntimeRegistry firstRuntimes = first.getBean(RepositoryRuntimeRegistry.class);
    MavenHostedService firstMaven = first.getBean(MavenHostedService.class);
    byte[] artifact = "dual-database-smoke".getBytes(java.nio.charset.StandardCharsets.UTF_8);
    var path = firstMaven.parser().parsePath("/com/acme/smoke/1.0/smoke-1.0.jar");
    assertEquals(201, firstMaven.put(
        firstRuntimes.resolve("smoke-hosted").orElseThrow(), path,
        new ByteArrayInputStream(artifact), "application/java-archive", "admin", "127.0.0.1")
        .status());

    second.getBean(BlobStorageRegistry.class).refreshAll();
    RepositoryRuntimeRegistry secondRuntimes = second.getBean(RepositoryRuntimeRegistry.class);
    var downloaded = second.getBean(MavenHostedService.class).get(
        secondRuntimes.resolve("smoke-hosted").orElseThrow(), path, false);
    assertEquals(200, downloaded.status());
    try (var body = downloaded.body()) {
      assertEquals("dual-database-smoke",
          new String(body.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8));
    }
    DownloadOffloadSmokeChecks.exercise(first, second);

    // Artifact timestamps use the app clock; cleanup cutoffs use the database clock. Make the
    // fixture unambiguously old instead of relying on sub-second host/container clock agreement.
    first.getBean(JdbcTemplate.class).update("UPDATE asset SET last_updated_at = ? WHERE repository_id = ?",
        java.sql.Timestamp.from(java.time.Instant.now().minusSeconds(3600)), hosted.id());
    CleanupPolicyService firstCleanup = first.getBean(CleanupPolicyService.class);
    var cleanupPolicy = firstCleanup.create(new PolicyCommand(
        "server-smoke-cleanup",
        RepositoryFormat.MAVEN2,
        "cross-node cleanup validation",
        Map.of(
            "patternType", "GLOB",
            "pattern", "*",
            "publishedOlderThanDays", 0),
        List.of(hosted.id()),
        100,
        10,
        new ScheduleCommand("0 0 2 * * ?", "UTC", false),
        null));
    CleanupPolicyService secondCleanup = second.getBean(CleanupPolicyService.class);
    assertEquals(1, secondCleanup.get(cleanupPolicy.policy().id()).repositories().size());
    assertFalse(secondCleanup.get(cleanupPolicy.policy().id()).schedule().enabled());

    CleanupRunService cleanupRuns = second.getBean(CleanupRunService.class);
    var queuedTryRun = cleanupRuns.startManual(
        cleanupPolicy.policy().id(),
        new RunCommand("TRY_RUN", cleanupPolicy.policy().revision(), 100),
        "server-smoke");
    var tryRun = awaitCleanupRun(
        cleanupRuns, queuedTryRun.run().id(), Duration.ofSeconds(20));
    assertEquals(1, tryRun.run().matchedSubjects(), tryRun.toString());
    var tryRunRepository = tryRun.repositories().getFirst();
    assertEquals(
        "WOULD_DELETE",
        cleanupRuns.listItems(tryRun.run().id(), tryRunRepository.id(), 0, 10)
            .getFirst().decision());

    var queuedExecution = cleanupRuns.startManual(
        cleanupPolicy.policy().id(),
        new RunCommand("EXECUTE", cleanupPolicy.policy().revision(), null),
        "server-smoke");
    var execution = awaitCleanupRun(
        cleanupRuns, queuedExecution.run().id(), Duration.ofSeconds(20));
    assertEquals(1, execution.run().deletedSubjects());
    awaitMavenDeletionVisible(
        second.getBean(MavenHostedService.class),
        secondRuntimes.resolve("smoke-hosted").orElseThrow(),
        path,
        Duration.ofSeconds(5));

    ZonedDateTime fireAt = ZonedDateTime.now(ZoneOffset.UTC).plusSeconds(10);
    String cron = "%d %d %d * * ?".formatted(
        fireAt.getSecond(), fireAt.getMinute(), fireAt.getHour());
    var activePolicy = firstCleanup.update(cleanupPolicy.policy().id(), new PolicyCommand(
        cleanupPolicy.policy().name(),
        cleanupPolicy.policy().format(),
        cleanupPolicy.policy().notes(),
        cleanupPolicy.policy().criteria(),
        List.of(hosted.id()),
        cleanupPolicy.policy().scanLimitPerRepository(),
        cleanupPolicy.policy().deleteLimitPerRepository(),
        new ScheduleCommand(cron, "UTC", true),
        cleanupPolicy.policy().revision()));
    assertTrue(activePolicy.schedule().enabled());
    long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
    List<CleanupRun> scheduledRuns = List.of();
    while (System.nanoTime() < deadline) {
      scheduledRuns = cleanupRuns.listRuns(activePolicy.policy().id(), 0, 100).stream()
          .filter(run -> "SCHEDULED".equals(run.triggerKind()))
          .toList();
      if (!scheduledRuns.isEmpty()) {
        break;
      }
      Thread.sleep(100);
    }
    assertEquals(1, scheduledRuns.size(), scheduledRuns.toString());
    var scheduledRun = awaitCleanupRun(
        cleanupRuns, scheduledRuns.getFirst().id(), Duration.ofSeconds(20)).run();
    assertEquals(activePolicy.policy().revision(), scheduledRun.policyRevision());
    assertEquals("SUCCEEDED", scheduledRun.state());

    MetadataRebuildDao firstMarkers = first.getBean(MetadataRebuildDao.class);
    MetadataRebuildDao secondMarkers = second.getBean(MetadataRebuildDao.class);
    long markerCount = secondMarkers.countBacklog();
    firstMarkers.enqueue(hosted.id(), "server-smoke-explicit");
    assertEquals(markerCount + 1, secondMarkers.countBacklog());

    CacheVersionDao firstVersions = first.getBean(CacheVersionDao.class);
    CacheVersionDao secondVersions = second.getBean(CacheVersionDao.class);
    assertEquals(firstVersions.bump("server-smoke"), secondVersions.current("server-smoke"));

    first.getBean(SecurityAuditDao.class).insert(new SecurityAuditDao.AuditLogRecord(
        LocalDateTime.of(2026, 7, 13, 18, 0), "Local", "admin", "Local", null,
        "127.0.0.1", "PUT", "/repository/smoke-hosted/com/acme/smoke/1.0/smoke-1.0.jar",
        "repository-view", 201, "SUCCESS", Map.of("node", "one")));
    var audit = second.getBean(SecurityAuditDao.class).search(new SecurityAuditDao.AuditLogQuery(
        "smoke-hosted", null, null, null, null, null, null, null, null,
        null, null, 0, 10));
    assertEquals(1, audit.total());
    assertEquals("admin", audit.items().getFirst().actorUserId());

    verifyPagedVersionRetention(first, second);
    DockerBrowseDeleteSmokeChecks.exercise(first, second);
    DockerWritableGroupSmokeChecks.exercise(first, second);
    WingetSmokeChecks.exercise(first, second);
    com.github.klboke.kkrepo.server.migration.DockerMigrationCleanupSmokeChecks.exercise(
        first, second, dockerMigrationDatabase(first), dockerMigrationDatabase(second));
  }

  private static void verifyPagedVersionRetention(ConfigurableApplicationContext first,
      ConfigurableApplicationContext second) throws Exception {
    var hosted = first.getBean(RepositoryService.class).create(new CreateCommand(
        "smoke-retention", "maven2-hosted", true, "smoke-file", true,
        new HostedSettings("ALLOW", "RELEASE", "STRICT"), null, null, null, null, null));
    var runtime = first.getBean(RepositoryRuntimeRegistry.class).resolve(hosted.name()).orElseThrow();
    var maven = first.getBean(MavenHostedService.class);
    Map<Integer, MavenPath> paths = new LinkedHashMap<>();
    for (int version : List.of(5, 1, 4, 2, 3)) {
      var path = maven.parser().parsePath("/com/acme/lib/" + version + "/lib-" + version + ".jar");
      paths.put(version, path);
      assertEquals(201, maven.put(runtime, path, new ByteArrayInputStream(new byte[] {(byte) version}),
          "application/java-archive", "admin", "127.0.0.1").status());
    }
    var policy = first.getBean(CleanupPolicyService.class).create(new PolicyCommand("smoke-retained-versions",
        RepositoryFormat.MAVEN2, null, Map.of("retainCount", 3), List.of(hosted.id()), 2, 2, null, null)).policy();
    long deleted = 0;
    for (int i = 0; i < 8 && deleted < 2; i++) {
      var runs = (i % 2 == 0 ? first : second).getBean(CleanupRunService.class);
      var queued = runs.startManual(policy.id(), new RunCommand("EXECUTE", policy.revision(), null), "admin");
      var result = awaitCleanupRun(runs, queued.run().id(), Duration.ofSeconds(20));
      assertTrue(result.run().state().startsWith("SUCCEEDED"), result.toString());
      assertTrue(result.run().scannedSubjects() <= 2);
      deleted += result.run().deletedSubjects();
    }
    assertEquals(2, deleted);
    var reader = second.getBean(MavenHostedService.class);
    for (int version : List.of(1, 2)) awaitMavenDeletionVisible(reader, runtime, paths.get(version), Duration.ofSeconds(5));
    for (int version : List.of(3, 4, 5)) assertEquals(200, reader.get(runtime, paths.get(version), true).status());
  }

  private static com.github.klboke.kkrepo.server.migration.DockerMigrationCleanupSmokeChecks.Database
      dockerMigrationDatabase(ConfigurableApplicationContext context) {
    JdbcTemplate jdbc = context.getBean(JdbcTemplate.class);
    return new com.github.klboke.kkrepo.server.migration.DockerMigrationCleanupSmokeChecks.Database() {
      @Override
      public int update(String sql, Object... arguments) {
        return jdbc.update(sql, arguments);
      }

      @Override
      public <T> T queryForObject(String sql, Class<T> type, Object... arguments) {
        return jdbc.queryForObject(sql, type, arguments);
      }

      @Override
      public <T> List<T> queryForList(String sql, Class<T> type, Object... arguments) {
        return jdbc.queryForList(sql, type, arguments);
      }
    };
  }

  static CleanupRunService.RunView awaitCleanupRun(
      CleanupRunService runs, long runId, Duration timeout) throws InterruptedException {
    long deadline = System.nanoTime() + timeout.toNanos();
    CleanupRunService.RunView current = runs.getRun(runId);
    while (System.nanoTime() < deadline) {
      if (isTerminalCleanupState(current.run().state())) {
        return current;
      }
      Thread.sleep(50);
      current = runs.getRun(runId);
    }
    throw new AssertionError("cleanup run did not finish: " + current);
  }

  private static void awaitMavenDeletionVisible(
      MavenHostedService maven,
      RepositoryRuntime runtime,
      MavenPath path,
      Duration timeout) throws InterruptedException {
    long deadline = System.nanoTime() + timeout.toNanos();
    while (System.nanoTime() < deadline) {
      try {
        maven.get(runtime, path, false);
      } catch (NotFoundException missing) {
        return;
      }
      Thread.sleep(50);
    }
    throw new AssertionError("cleanup deletion did not become visible on the sibling replica");
  }

  private static boolean isTerminalCleanupState(String state) {
    return switch (state) {
      case "SUCCEEDED", "SUCCEEDED_TRUNCATED", "PARTIAL", "PARTIAL_LIMIT_REACHED",
          "FAILED", "CANCELLED" -> true;
      default -> false;
    };
  }

  private static ConfigurableApplicationContext start(Map<String, Object> properties) {
    String[] arguments = properties.entrySet().stream()
        .map(entry -> "--" + entry.getKey() + "=" + entry.getValue())
        .toArray(String[]::new);
    return new SpringApplicationBuilder(KkRepoApplication.class)
        .profiles("test")
        .run(arguments);
  }

  private static Map<String, Object> properties(
      DatabaseType type,
      String url,
      String username,
      String password) throws Exception {
    Map<String, Object> values = new LinkedHashMap<>();
    values.put("server.port", "0");
    values.put("management.server.port", "0");
    values.put("spring.datasource.url", url);
    values.put("spring.datasource.username", username);
    values.put("spring.datasource.password", password);
    values.put("spring.datasource.hikari.maximum-pool-size", "4");
    values.put("spring.datasource.hikari.minimum-idle", "0");
    values.put("kkrepo.database.type", type.id());
    values.put("kkrepo.download-offload.trusted-proxies", "127.0.0.1/32");
    values.put("kkrepo.storage.file.base-dir", Files.createTempDirectory("kkrepo-smoke-").toString());
    values.put("kkrepo.security.encryption.credential-secret",
        "smoke-credential-secret-0123456789abcdef");
    values.put("kkrepo.security.encryption.api-key-payload-secret",
        "smoke-api-key-secret-0123456789abcdef");
    values.put("kkrepo.catalog-cache.refresh-interval-ms", "3600000");
    values.put("kkrepo.catalog-cache.initial-delay-ms", "3600000");
    values.put("kkrepo.catalog-cache.jdbc.initial-delay-ms", "3600000");
    values.put("kkrepo.cleanup.scheduler.projection-delay-ms", "100");
    values.put("kkrepo.cleanup.scheduler.projection-initial-delay-ms", "100");
    values.put("kkrepo.cleanup.worker.poll-delay-ms", "50");
    values.put("kkrepo.cleanup.worker.initial-delay-ms", "50");
    values.put("kkrepo.blob-gc.enabled", "false");
    values.put("kkrepo.repository-index-rebuild.enabled", "false");
    values.put("kkrepo.maven.metadata-rebuild.enabled", "false");
    values.put("kkrepo.maven.snapshot-backfill.initial-delay-ms", "3600000");
    values.put("kkrepo.storage.file.temp-cleanup-enabled", "false");
    values.put("kkrepo.security.outbound.allow-private-addresses", "true");
    return values;
  }
}
