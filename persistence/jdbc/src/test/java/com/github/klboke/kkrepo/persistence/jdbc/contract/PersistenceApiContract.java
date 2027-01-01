package com.github.klboke.kkrepo.persistence.jdbc.contract;

import static com.github.klboke.kkrepo.security.scan.ScanEnums.SCANNER_OBSERVATION_UNAVAILABLE;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.github.klboke.kkrepo.persistence.jdbc.api.MavenPublicationTimesDao.PublicationTime;
import com.github.klboke.kkrepo.persistence.jdbc.api.StorageStatisticsDao.BlobStoreUsage;
import com.github.klboke.kkrepo.persistence.jdbc.api.StorageStatisticsDao.RepositoryUsage;
import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.persistence.jdbc.api.AnsibleGalaxyRegistryDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.ArtifactChangeDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.AssetDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.CleanupPolicyDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.ComponentDao.ComponentSearchCursor;
import com.github.klboke.kkrepo.persistence.jdbc.api.DockerAuthTokenDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.DockerAuthTokenDao.ScannerResourceKind;
import com.github.klboke.kkrepo.persistence.jdbc.api.DockerAuthTokenDao.ScannerTokenResource;
import com.github.klboke.kkrepo.persistence.jdbc.api.DockerAuthTokenDao.TokenKind;
import com.github.klboke.kkrepo.persistence.jdbc.api.DockerRegistryDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.DockerUploadDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.PersistenceHashes;
import com.github.klboke.kkrepo.persistence.jdbc.api.PersistenceStores;
import com.github.klboke.kkrepo.persistence.jdbc.api.PubUploadSessionDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.RepositoryDataMigrationDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.SecurityDao.ObjectKey;
import com.github.klboke.kkrepo.persistence.jdbc.api.SecurityDao.ObjectType;
import com.github.klboke.kkrepo.persistence.jdbc.api.RepositoryIndexRebuildDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.SecurityAuditDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.SecurityScanDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.SwiftRegistryDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.TerraformRegistryDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.ApiKeyRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.AssetBlobRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.AssetRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.BlobStoreRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.ComponentSearchFilter;
import com.github.klboke.kkrepo.persistence.jdbc.api.ComponentSearchFilter.TextCriterion;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.ComponentRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.MigrationCheckpointRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.PubUploadSessionRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.RepositoryRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.RepositoryDataMigrationAssetRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.SecurityAnonymousConfigRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.SecurityPrivilegeRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.SecurityRealmRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.SecurityRoleRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.SecurityUserRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.docker.DockerManifestRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.docker.DockerTagRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.docker.DockerUploadSessionRecord;
import com.github.klboke.kkrepo.security.scan.ScanEnums.EnforcementMode;
import com.github.klboke.kkrepo.security.scan.ScanEnums.OciPlatformPolicy;
import com.github.klboke.kkrepo.security.scan.ScanEnums.PolicyAction;
import com.github.klboke.kkrepo.security.scan.ScanEnums.PolicyDecision;
import com.github.klboke.kkrepo.security.scan.ScanEnums.RequestReason;
import com.github.klboke.kkrepo.security.scan.ScanEnums.ScanCompleteness;
import com.github.klboke.kkrepo.security.scan.ScanEnums.ScanStage;
import com.github.klboke.kkrepo.security.scan.ScanEnums.ScanState;
import com.github.klboke.kkrepo.security.scan.ScanEnums.Severity;
import com.github.klboke.kkrepo.security.scan.ScanEnums.SubjectKind;
import com.github.klboke.kkrepo.security.scan.ScanEnums.TaskStatus;
import com.github.klboke.kkrepo.security.scan.ScanTaskPriorities;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.function.ToLongFunction;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;

/** Reusable black-box contract that every database backend must pass through the public API. */
public abstract class PersistenceApiContract {
  @Test
  void mavenPublicationTimesAreScopedToTheirSourceAndRemovedWithTheRepository() {
    var repository = stores().repositories();
    long id = repository.insert(new RepositoryRecord(null, "verified-maven", RepositoryFormat.MAVEN2,
        RepositoryType.PROXY, "maven2-proxy", true, null, null, "https://first.example/",
        null, null, null, true, Map.of()));
    var times = stores().mavenPublicationTimes();
    var hash = PersistenceHashes.sha256("https://first.example/", "org.example", "artifact", "1.0");
    var other = PersistenceHashes.sha256("https://second.example/", "org.example", "artifact", "1.0");
    Instant published = Instant.parse("2026-11-18T12:00:00Z");
    Instant verified = published.plusSeconds(3600);
    var first = new PublicationTime(published, verified);
    assertTrue(times.find(id, hash).isEmpty());
    times.record(id, hash, first);
    assertEquals(Optional.of(first), times.find(id, hash));
    assertTrue(times.find(id, other).isEmpty());
    var refreshed = new PublicationTime(published, verified.plusSeconds(60));
    times.record(id, hash, refreshed);
    assertEquals(Optional.of(refreshed), times.find(id, hash));
    assertEquals(1, repository.deleteById(id));
    assertTrue(times.find(id, hash).isEmpty());
  }

  @Test
  void anonymousAccountProjectionRechecksIdentityAndActivationIndependentlyOfSourceChanges() {
    var dao = stores().security();
    dao.insertUser(new SecurityUserRecord(null, "Local", "reader", "Guest", "Reader",
        "reader@example.com", "hash", "active", null, Map.of()));
    var expected = new SecurityAnonymousConfigRecord(true, "Local", "reader", "local", List.of("192.0.2.1"));
    assertTrue(dao.findUserForAnonymousAccount("Local", "reader", expected).isEmpty());
    dao.upsertAnonymousConfig(expected);
    assertEquals("reader", dao.findUserForAnonymousAccount("Local", "reader", expected).orElseThrow().userId());
    dao.upsertAnonymousAccount(new SecurityAnonymousConfigRecord(true, "Local", "reader", "local", List.of("::1")));
    assertTrue(dao.findUserForAnonymousAccount("Local", "reader", expected).isPresent());
    for (var changed : List.of(
        new SecurityAnonymousConfigRecord(false, "Local", "reader", "local"),
        new SecurityAnonymousConfigRecord(true, "Local", "READER", "local"),
        new SecurityAnonymousConfigRecord(true, "Local", "reader", "other"),
        new SecurityAnonymousConfigRecord(true, "LDAP", "reader", "local"))) {
      dao.upsertAnonymousConfig(changed);
      assertTrue(dao.findUserForAnonymousAccount("Local", "reader", expected).isEmpty());
    }
  }

  @Test
  void anonymousSourceRestrictionsSurviveLegacyEditsUntilExplicitlyCleared() {
    var dao = stores().security();
    var sources = List.of("192.0.2.0/24", "2001:db8::1");
    var restricted = new SecurityAnonymousConfigRecord(true, "Local", "reader", "local", sources);
    dao.upsertAnonymousConfig(restricted);
    assertEquals(restricted, dao.findAnonymousConfig().orElseThrow());
    dao.upsertAnonymousConfig(new SecurityAnonymousConfigRecord(false, "Local", "guest", "ImportedRealm"));
    dao.upsertAnonymousAccount(new SecurityAnonymousConfigRecord(true, "Local", "reader", "local"));
    assertEquals(new SecurityAnonymousConfigRecord(true, "Local", "reader", "ImportedRealm", sources),
        dao.findAnonymousConfig().orElseThrow());
    dao.upsertAnonymousAccount(new SecurityAnonymousConfigRecord(true, "Local", "guest", "local", List.of()));
    assertEquals(List.of(), dao.findAnonymousConfig().orElseThrow().allowedSources());
    dao.upsertAnonymousAccount(restricted);
    assertEquals(sources, dao.findAnonymousConfig().orElseThrow().allowedSources());
  }

  @Test
  void concurrentApiKeyInsertsLeaveTheWinnerIntact() throws Exception {
    var security = stores().security();
    String owner = "api-key-race-" + UUID.randomUUID();
    var candidates = List.of("first", "second").stream()
        .map(name -> new ApiKeyRecord(
            null, "GenericToken", "Local", owner, name, "ACTIVE", owner + "/" + name,
            null, Map.of("values", List.of("read")), name, null, null, null, null))
        .toList();
    var barrier = new CyclicBarrier(2);
    var contenders = candidates.stream().<Callable<Boolean>>map(candidate -> () -> {
      barrier.await(10, java.util.concurrent.TimeUnit.SECONDS);
      return inTransaction(() -> {
        boolean inserted = security.insertApiKeyIfAbsent(candidate);
        assertTrue(security.findApiKey("GenericToken", "Local", owner).isPresent());
        return inserted;
      });
    }).toList();
    try (var executor = Executors.newFixedThreadPool(2)) {
      var results = executor.invokeAll(contenders);
      boolean firstWon = results.get(0).get();
      assertNotEquals(firstWon, results.get(1).get());
      var keys = security.listApiKeysForOwner("Local", owner);
      assertEquals(1, keys.size());
      var winner = candidates.get(firstWon ? 0 : 1);
      assertEquals(winner.displayName(), keys.getFirst().displayName());
      assertEquals(winner.apiKeyHash(), keys.getFirst().apiKeyHash());
      assertEquals(winner.encryptedPayload(), keys.getFirst().encryptedPayload());
    } finally {
      security.deleteApiKeysForOwner("Local", owner);
    }
  }

  @Test
  void dockerConnectorsReservePortsAcrossProtocolsAndReleaseOnUpdateAndDelete() {
    var repositories = stores().repositories();
    long first = inTransaction(() -> repositories.insert(dockerConnectorRepository(
        null, "tls-ports-a", Map.of("connectorPort", 15443, "httpsConnectorPort", 15444))));
    assertThrows(DuplicateKeyException.class, () -> inTransaction(() -> repositories.insert(
        dockerConnectorRepository(null, "tls-ports-b", Map.of("httpsConnectorPort", 15443)))));
    assertTrue(repositories.findByName("tls-ports-b").isEmpty());
    long second = inTransaction(() -> repositories.insert(dockerConnectorRepository(
        null, "tls-ports-b", Map.of("connectorPort", 15445))));
    assertThrows(DuplicateKeyException.class, () -> inTransaction(() -> {
      repositories.update(dockerConnectorRepository(second, "tls-ports-b", Map.of("connectorPort", 15444)));
      return null;
    }));
    assertEquals(15445, ((Map<?, ?>) repositories.findById(second).orElseThrow().attributes().get("docker")).get("connectorPort"));
    inTransaction(() -> {
      repositories.update(dockerConnectorRepository(first, "tls-ports-a", Map.of("connectorPort", 15443)));
      repositories.update(dockerConnectorRepository(second, "tls-ports-b", Map.of("httpsConnectorPort", 15444)));
      return null;
    });
    repositories.deleteById(first);
    inTransaction(() -> {
      repositories.update(dockerConnectorRepository(second, "tls-ports-b", Map.of("httpsConnectorPort", 15443)));
      return null;
    });
    repositories.deleteById(second);
  }

  @Test
  void concurrentHttpAndHttpsPortReservationsHaveOneWinner() throws Exception {
    var barrier = new CyclicBarrier(2);
    try (var executor = Executors.newFixedThreadPool(2)) {
      List<Callable<Boolean>> actions = List.of(
          () -> reserveConcurrentDockerPort(barrier, "http"),
          () -> reserveConcurrentDockerPort(barrier, "https"));
      var results = executor.invokeAll(actions);
      int winners = 0;
      for (var result : results) if (result.get()) winners++;
      assertEquals(1, winners);
    } finally {
      for (String scheme : List.of("http", "https")) {
        stores().repositories().findByName("tls-race-" + scheme)
            .ifPresent(record -> stores().repositories().deleteById(record.id()));
      }
    }
  }

  private boolean reserveConcurrentDockerPort(CyclicBarrier barrier, String scheme) throws Exception {
    barrier.await(10, java.util.concurrent.TimeUnit.SECONDS);
    try {
      inTransaction(() -> stores().repositories().insert(dockerConnectorRepository(null, "tls-race-" + scheme,
          Map.of(scheme.equals("http") ? "connectorPort" : "httpsConnectorPort", 15446))));
      return true;
    } catch (DuplicateKeyException expected) {
      return false;
    }
  }

  private static RepositoryRecord dockerConnectorRepository(Long id, String name, Map<String, Object> docker) {
    return new RepositoryRecord(id, name, RepositoryFormat.DOCKER, RepositoryType.HOSTED,
        "docker-hosted", true, null, null, null, null, null, "ALLOW", true, Map.of("docker", docker));
  }

  @Test
  void routingRulesPersistBindingsAndRenamesAcrossStoreInstances() {
    var rules = stores().routingRules();
    long id = rules.insert("routing-contract", "Namespace policy", "BLOCK", List.of("/private/.*", "/internal/.*"));
    assertEquals(List.of("/private/.*", "/internal/.*"), rules.findById(id).orElseThrow().matchers());
    assertThrows(DuplicateKeyException.class,
        () -> rules.insert("routing-contract", "", "ALLOW", List.of("/.*")));
    long repository = stores().repositories().insert(new RepositoryRecord(null, "routing-proxy-contract",
        com.github.klboke.kkrepo.core.RepositoryFormat.RAW,
        com.github.klboke.kkrepo.core.RepositoryType.PROXY, "raw-proxy", true, null, id,
        "https://example.com/", null, null, null, false, Map.of()));
    assertEquals(List.of("routing-proxy-contract"), rules.repositoriesUsing(id));
    assertTrue(rules.bindings().stream().anyMatch(binding -> binding.repositoryId() == repository
        && binding.rule().id() == id));
    inTransaction(() -> {
      assertEquals(id, rules.lockByName("routing-contract").orElseThrow().id());
      assertEquals(repository, stores().repositories().lockByName("routing-proxy-contract").orElseThrow().id());
      rules.update(id, "routing-renamed-contract", "", "ALLOW", List.of("/public/.*"));
      return null;
    });
    assertTrue(rules.findByName("routing-contract").isEmpty());
    assertEquals("ALLOW", rules.findByName("routing-renamed-contract").orElseThrow().mode());
    assertEquals(id, stores().repositories().findById(repository).orElseThrow().routingRuleId());
    stores().repositories().deleteById(repository);
    rules.delete(id);
    assertTrue(rules.findById(id).isEmpty());
  }

  @Test
  void repositoryLockPreservesRoutingBindingsCommittedAfterItsSnapshot() throws Exception {
    var repositories = stores().repositories();
    var rules = stores().routingRules();
    String name = "routing-concurrent-contract";
    long rule = rules.insert(name, "", "BLOCK", List.of("/private/.*"));
    long repository = repositories.insert(new RepositoryRecord(null, name, RepositoryFormat.RAW,
        RepositoryType.PROXY, "raw-proxy", true, null, null, "https://example.com/",
        null, null, null, false, Map.of()));
    CountDownLatch assigned = new CountDownLatch(1);
    CountDownLatch snapshot = new CountDownLatch(1);
    try (var executor = Executors.newFixedThreadPool(2)) {
      var writer = executor.submit(() -> inTransaction(() -> {
        rules.lockByName(name).orElseThrow();
        repositories.lockByName(name).orElseThrow();
        repositories.update(new RepositoryRecord(repository, name, RepositoryFormat.RAW,
            RepositoryType.PROXY, "raw-proxy", true, null, rule, "https://example.com/",
            null, null, null, false, Map.of()));
        assigned.countDown();
        awaitPolicyDeletionLatch(snapshot);
        return null;
      }));
      assertTrue(assigned.await(10, java.util.concurrent.TimeUnit.SECONDS));
      var updater = executor.submit(() -> inTransaction(() -> {
        assertNull(repositories.findByName(name).orElseThrow().routingRuleId()); // Establish RR snapshot.
        snapshot.countDown();
        var current = repositories.lockByName(name).orElseThrow();
        assertEquals(rule, current.routingRuleId());
        repositories.update(new RepositoryRecord(repository, name, RepositoryFormat.RAW,
            RepositoryType.PROXY, "raw-proxy", false, null, current.routingRuleId(),
            "https://example.com/", null, null, null, false, Map.of()));
        return null;
      }));
      writer.get(10, java.util.concurrent.TimeUnit.SECONDS);
      updater.get(10, java.util.concurrent.TimeUnit.SECONDS);
      assertEquals(rule, repositories.findByName(name).orElseThrow().routingRuleId());
      assertFalse(repositories.findByName(name).orElseThrow().online());
    } finally {
      snapshot.countDown();
      repositories.deleteById(repository);
      rules.delete(rule);
    }
  }

  @Test
  void realmUpdateReadsCredentialsRotatedAfterItsTransactionSnapshot() {
    var security = stores().security();
    String realm = "ldap-rotation-contract";
    security.upsertRealm(new SecurityRealmRecord(null, realm, "LDAP", "LDAP", true, 10,
        Map.of("bindPassword", "original")));
    inTransaction(() -> {
      var snapshot = security.findRealm(realm).orElseThrow();
      assertEquals("original", snapshot.attributes().get("bindPassword"));
      CompletableFuture.runAsync(() -> security.upsertRealm(
          new SecurityRealmRecord(snapshot.id(), realm, "LDAP", "LDAP", true, 10, Map.of("bindPassword", "rotated"))))
          .orTimeout(10, java.util.concurrent.TimeUnit.SECONDS).join();

      var current = security.findRealmForUpdate(realm).orElseThrow();
      security.upsertRealm(new SecurityRealmRecord(current.id(), realm, "LDAP", "LDAP", true, 20,
          current.attributes()));
      return null;
    });
    var updated = security.findRealm(realm).orElseThrow();
    assertEquals("rotated", updated.attributes().get("bindPassword"));
    assertEquals(20, updated.priority());
  }

  @Test
  void blobStoreBackendIsImmutableEvenForEmptyStoresAndImports() {
    var dao = stores().blobStores();
    String name = "immutable-store";
    long id = dao.insert(new BlobStoreRecord(null, name, "s3", "https://s3.example.org", "us-east-1",
        "bucket", "", Map.of("engine", "aws-s3")));
    var before = dao.findById(id).orElseThrow();
    var file = new BlobStoreRecord(id, name, "file", null, null, null, "",
        Map.of("engine", "file", "path", "local"));
    var oss = new BlobStoreRecord(id, name, "s3", "https://oss-cn-hangzhou.aliyuncs.com",
        "cn-hangzhou", "other", "", Map.of("engine", "oss-native"));
    for (var change : List.of(file, oss)) {
      assertThrows(IllegalArgumentException.class, () -> dao.updateById(change));
      assertThrows(IllegalArgumentException.class, () -> dao.update(change));
      assertThrows(IllegalArgumentException.class, () -> dao.upsertByName(change));
      assertEquals(before, dao.findById(id).orElseThrow());
    }
    dao.upsertByName(before.withSettings(before.endpoint(), before.region(), before.bucket(), "team", Map.of()));
    assertEquals("team", dao.findById(id).orElseThrow().prefix());
    assertEquals("aws-s3", dao.findById(id).orElseThrow().storedEngine());
  }

  @Test
  void blobStoreSettingsKeepLegacyRowsWithoutAnEngineEditable() {
    var dao = stores().blobStores();
    long id = dao.insert(new BlobStoreRecord(null, "legacy-file", "file", null, null, null, "",
        Map.of("path", "local")));
    var store = dao.findById(id).orElseThrow();
    var edit = store.withSettings(null, null, null, "", Map.of("engine", "file", "path", "data"));
    dao.updateById(edit);
    dao.updateById(edit);
    assertEquals(Map.of("path", "data"), dao.findById(id).orElseThrow().attributes());
  }

  @Test
  void blobStoreCredentialsRoundTripFromStaticToEmptyAndNull() {
    var dao = stores().blobStores();
    long id = dao.insert(new BlobStoreRecord(null, "s3-credentials-contract", "s3",
        "https://s3.us-east-1.amazonaws.com", "us-east-1", "bucket", "",
        Map.of("engine", "aws-s3", "accessKey", "test-ak", "secretKey", "test-sk")));
    assertEquals("test-sk", dao.findById(id).orElseThrow().attributes().get("secretKey"));
    for (String empty : new String[] {"", null}) {
      Map<String, Object> attributes = new java.util.LinkedHashMap<>();
      attributes.put("engine", "aws-s3");
      attributes.put("accessKey", empty);
      attributes.put("secretKey", empty);
      dao.updateById(new BlobStoreRecord(id, "s3-credentials-contract", "s3",
          "https://s3.us-east-1.amazonaws.com", "us-east-1", "bucket", "", attributes));
      BlobStoreRecord reread = dao.findByName("s3-credentials-contract").orElseThrow();
      assertTrue(reread.attributes().containsKey("accessKey"));
      assertTrue(reread.attributes().containsKey("secretKey"));
      assertEquals(empty, reread.attributes().get("accessKey"));
      assertEquals(empty, reread.attributes().get("secretKey"));
    }
  }

  @Test
  void ossRoleSelectionRoundTripsWithoutThePreviousStaticCredentials() {
    var dao = stores().blobStores();
    String endpoint = "https://oss-cn-hangzhou.aliyuncs.com";
    long id = dao.insert(new BlobStoreRecord(null, "oss-roles", "s3", endpoint, "cn-hangzhou", "bucket", "",
        Map.of("engine", "oss-native", "accessKey", "test-ak", "secretKey", "test-sk")));
    for (String role : List.of("ecs-ram-role", "oidc-role-arn")) {
      Map<String, Object> attributes = Map.of("engine", "oss-native", "credentialSource", role,
          "accessKey", "", "secretKey", "");
      dao.updateById(new BlobStoreRecord(id, "oss-roles", "s3", endpoint, "cn-hangzhou", "bucket", "", attributes));
      assertEquals(attributes, dao.findById(id).orElseThrow().attributes());
    }
  }

  @Test
  void concurrentSelectorCreationNeverOverwritesTheWinningExpression() throws Exception {
    CyclicBarrier ready = new CyclicBarrier(2);
    List<Callable<String>> attempts = List.of("path =^ '/one/'", "path =^ '/two/'").stream()
        .<Callable<String>>map(expression -> () -> {
          ready.await(10, java.util.concurrent.TimeUnit.SECONDS);
          try {
            return inTransaction(() -> {
              stores().security().insertRepositoryTarget(
                  new com.github.klboke.kkrepo.persistence.jdbc.api.model.SecurityRepositoryTargetRecord(
                      null, "concurrent-selector", "concurrent-selector", "*", expression,
                      Map.of("patterns", List.of()), Map.of("source", "nexus-content-selector", "type", "csel")));
              return expression;
            });
          } catch (DuplicateKeyException expected) {
            return "duplicate";
          }
        }).toList();
    List<String> results = invokeConcurrently(attempts, 2);
    assertEquals(1, results.stream().filter("duplicate"::equals).count());
    String winner = results.stream().filter(result -> !result.equals("duplicate")).findFirst().orElseThrow();
    assertEquals(winner, stores().security().findRepositoryTarget("concurrent-selector").orElseThrow().contentExpression());
  }

  @Test
  void selectorCandidateBooleanScopesStayWithinTheirRepositories() {
    long repo = createRepository("selector-boolean", RepositoryFormat.RAW);
    long other = createRepository("selector-boolean-other", RepositoryFormat.RAW);
    for (long repository : List.of(repo, other)) {
      for (String path : List.of("team/public.txt", "private/secret.txt")) {
        stores().assets().insertAsset(new AssetRecord(null, repository, null, null, RepositoryFormat.RAW,
            path, sha256(path), path, "FILE", "text/plain", 1L, null, Instant.EPOCH, Map.of()));
      }
    }
    var prefix = com.github.klboke.kkrepo.persistence.jdbc.api.AssetPathFilter.prefix("team/");
    var exact = com.github.klboke.kkrepo.persistence.jdbc.api.AssetPathFilter.exact("team/public.txt");
    var alternative = com.github.klboke.kkrepo.persistence.jdbc.api.AssetPathFilter.exact("private/secret.txt");
    var combined = com.github.klboke.kkrepo.persistence.jdbc.api.AssetPathFilter.and(prefix,
        com.github.klboke.kkrepo.persistence.jdbc.api.AssetPathFilter.or(exact, alternative));
    var rows = stores().assets().listSelectorCandidates(Map.of(repo, combined,
        other, com.github.klboke.kkrepo.persistence.jdbc.api.AssetPathFilter.NONE), 0, 20);
    assertEquals(1, rows.size()); assertEquals(repo, rows.getFirst().repositoryId());
    assertEquals("team/public.txt", rows.getFirst().path());
    assertEquals(2, stores().assets().listSelectorCandidates(
        Map.of(repo, com.github.klboke.kkrepo.persistence.jdbc.api.AssetPathFilter.ALL), 0, 20).size());
  }

  @Test
  void selectorCandidatesFilterBeforePaginationAndEscapeSqlWildcards() {
    long repo = createRepository("selector-candidates", RepositoryFormat.RAW);
    long other = createRepository("selector-other", RepositoryFormat.RAW);
    var now = Instant.parse("2026-09-08T00:00:00Z");
    long matchedComponent = 0;
    long matchedAsset = 0;
    for (int index = 0; index < 1005; index++) {
      long repository = index == 1004 ? other : repo;
      String path = index >= 1003 ? "team/%_!/allowed.txt" : "private/" + index;
      long component = stores().components().upsertReturningId(component(repository,
          RepositoryFormat.RAW, "", "file" + index, "1", Map.of(), now.minusSeconds(index)));
      long asset = stores().assets().insertAsset(new AssetRecord(null, repository, component, null,
          RepositoryFormat.RAW, path, sha256(path), "file" + index, "FILE", "text/plain", 1L,
          null, now, Map.of()));
      if (index == 1003) { matchedComponent = component; matchedAsset = asset; }
    }
    var filters = Map.of(repo, com.github.klboke.kkrepo.persistence.jdbc.api.AssetPathFilter.prefix("team/%_!/"));
    var results = stores().components().searchPageByRepositoryIds(List.of(repo), null, null, null, 20, filters);
    assertEquals(List.of(matchedComponent), results.stream().map(row -> row.id()).toList());
    var candidates = stores().assets().listSelectorCandidates(filters, 0, 20);
    assertEquals(List.of(matchedAsset), candidates.stream().map(asset -> asset.id()).toList());
    assertTrue(stores().assets().listSelectorCandidates(filters, matchedAsset, 20).isEmpty());
    assertTrue(stores().assets().listSelectorCandidates(Map.of(), 0, 20).isEmpty());
    var exact = Map.of(repo, com.github.klboke.kkrepo.persistence.jdbc.api.AssetPathFilter.exact("team/%_!/allowed.txt"));
    assertEquals(1, stores().assets().listSelectorCandidates(exact, 0, 20).size());
  }

  protected abstract PersistenceStores stores();

  /** Backends may also assert how expected duplicate scan writes are handled. */
  protected SecurityScanDao scanReplayDao() {
    return stores().securityScanning();
  }

  protected abstract <T> T inTransaction(Supplier<T> action);

  protected abstract <T> T inReadCommittedTransaction(Supplier<T> action);

  protected abstract Set<String> databaseTables();

  protected abstract void verifySecurityScanCompletionPlans(
      long repositoryId, long taskId, long runId);

  protected abstract void verifyComponentSearchPagePlans(
      long repositoryId, String namespace, String name);

  /** Rows of the asset table read by one filtered asset search page, after refreshing statistics. */
  protected abstract long assetRowsReadBySearchPage(List<Long> componentIds, long afterAssetId, int maxItems);

  protected abstract int seedHelmProxyLegacyCacheFence(long repositoryId, long assetId);

  protected abstract int activateHelmProxyLegacyCacheFence(long repositoryId);

  @Test
  void storageUsageCountsSharedObjectsPendingGcAndRepositoryOwnedAssets() {
    String prefix = "usage-" + java.util.UUID.randomUUID();
    long store = stores().blobStores().insert(blobStore(prefix));
    long otherStore = stores().blobStores().insert(blobStore(prefix + "-other"));
    long first = insertRepository(prefix + "-hosted", RepositoryFormat.RAW, store);
    long group = insertRepository(prefix + "-group", RepositoryFormat.RAW, RepositoryType.GROUP, store);
    long empty = insertRepository(prefix + "-empty", RepositoryFormat.RAW, otherStore);
    long shared = stores().assets().insertBlob(blob(store, "shared", "shared"));
    long report = stores().assets().insertBlob(blob(store, "report", "report"));
    long other = stores().assets().insertBlob(blob(otherStore, "other", "other"));
    long firstAsset = stores().assets().insertAsset(new AssetRecord(null, first, null, shared,
        RepositoryFormat.RAW, "one.bin", sha256("one.bin"), "one.bin", "PACKAGE",
        "application/octet-stream", 42L, null, Instant.now(), Map.of()));
    stores().assets().insertAsset(new AssetRecord(null, first, null, shared,
        RepositoryFormat.RAW, "copy.bin", sha256("copy.bin"), "copy.bin", "PACKAGE",
        "application/octet-stream", 42L, null, Instant.now(), Map.of()));
    stores().assets().insertAsset(new AssetRecord(null, first, null, null,
        RepositoryFormat.RAW, "unknown", sha256("unknown"), "unknown", "METADATA",
        "text/plain", null, null, Instant.now(), Map.of()));
    long groupAsset = stores().assets().insertAsset(new AssetRecord(null, group, null, shared,
        RepositoryFormat.RAW, "cached.bin", sha256("cached.bin"), "cached.bin", "PACKAGE",
        "application/octet-stream", 42L, null, Instant.now(), Map.of()));
    var statistics = stores().storageStatistics();
    assertEquals(new BlobStoreUsage(2, 84, 0, 0), statistics.blobStoreUsage().get(store));
    assertEquals(BigInteger.valueOf(1), statistics.blobStoreUsage().get(otherStore).blobCount());
    assertEquals(new RepositoryUsage(3, 84, 1), statistics.repositoryUsage().get(first));
    assertEquals(BigInteger.valueOf(1), statistics.repositoryUsage().get(group).assetCount());
    assertFalse(statistics.repositoryUsage().containsKey(empty));

    // Non-asset owners are counted, but their live blobs are not reclaimable.
    assertTrue(stores().blobReferences().retain("usage-report", report, report));
    assertEquals(0, stores().assets().markBlobDeletedIfUnreferenced(report, "still referenced"));
    stores().blobReferences().releaseOwner("usage-report", report);
    assertEquals(1, stores().assets().markBlobDeletedIfUnreferenced(report, "report deleted"));
    assertEquals(new BlobStoreUsage(2, 84, 1, 42), statistics.blobStoreUsage().get(store));
    assertEquals(1, stores().assets().hardDeleteBlobByIdIfDeleted(report));
    assertEquals(BigInteger.valueOf(1), statistics.blobStoreUsage().get(store).blobCount());

    stores().assets().deleteAssetById(firstAsset);
    assertEquals(BigInteger.valueOf(2), statistics.repositoryUsage().get(first).assetCount());
    assertEquals(BigInteger.valueOf(1), statistics.blobStoreUsage().get(store).blobCount());
    stores().assets().updateAssetBlobBinding(groupAsset, other, "application/octet-stream", 100L, Instant.now());
    assertEquals(BigInteger.valueOf(1), statistics.repositoryUsage().get(group).assetCount());
    assertEquals(BigInteger.valueOf(100), statistics.repositoryUsage().get(group).totalBytes());
  }

  @Test
  void storageUsagePreservesSumsBeyondLongRange() {
    String prefix = "usage-large-" + java.util.UUID.randomUUID();
    long store = stores().blobStores().insert(blobStore(prefix));
    long repository = insertRepository(prefix, RepositoryFormat.RAW, store);
    BigInteger total = BigInteger.valueOf(Long.MAX_VALUE).multiply(BigInteger.TWO);
    List<Long> blobs = new ArrayList<>();
    for (int index = 0; index < 2; index++) {
      String path = "large-" + index;
      blobs.add(stores().assets().insertBlob(blob(store, path, path, Long.MAX_VALUE)));
      // Independent asset sizes exercise the logical aggregate as well as physical inventory.
      stores().assets().insertAsset(new AssetRecord(null, repository, null, null,
          RepositoryFormat.RAW, path, sha256(path), path, "PACKAGE",
          "application/octet-stream", Long.MAX_VALUE, null, Instant.now(), Map.of()));
    }
    stores().assets().insertAsset(new AssetRecord(null, repository, null, null,
        RepositoryFormat.RAW, "unknown", sha256("unknown"), "unknown", "METADATA",
        "text/plain", null, null, Instant.now(), Map.of()));
    var statistics = stores().storageStatistics();
    assertEquals(new BlobStoreUsage(BigInteger.TWO, total, BigInteger.ZERO, BigInteger.ZERO),
        statistics.blobStoreUsage().get(store));
    assertEquals(new RepositoryUsage(BigInteger.valueOf(3), total, BigInteger.ONE),
        statistics.repositoryUsage().get(repository));
    for (long blob : blobs) {
      assertEquals(1, stores().assets().markBlobDeletedIfUnreferenced(blob, "large inventory contract"));
    }
    assertEquals(new BlobStoreUsage(BigInteger.TWO, total, BigInteger.TWO, total),
        statistics.blobStoreUsage().get(store));
  }

  @Test
  void changingProxyRouteClearsBackoffWithoutRecordingSyntheticSuccess() {
    var states = stores().proxyStates();
    long changed = createRepository("proxy-route-change", RepositoryFormat.MAVEN2, RepositoryType.PROXY);
    long unchanged = createRepository("proxy-route-unchanged", RepositoryFormat.MAVEN2, RepositoryType.PROXY);
    var lastSuccess = Instant.parse("2026-01-12T00:00:00Z");
    var now = lastSuccess.plusSeconds(30);
    states.recordSuccess(changed, lastSuccess);
    states.recordFailure(changed, 60, "upstream unavailable", now);
    states.recordFailure(unchanged, 60, "other upstream unavailable", now);
    assertTrue(states.isBlocked(changed, now));
    assertTrue(states.blockedRepositoryIds(now).containsAll(Set.of(changed, unchanged)));
    assertFalse(states.blockedRepositoryIds(now.plusSeconds(60)).contains(changed));

    states.clearBackoff(changed);
    states.clearBackoff(changed);

    var state = states.loadState(changed).orElseThrow();
    assertEquals(lastSuccess, state.lastSuccessAt());
    assertEquals(0, state.failCount());
    assertNull(state.lastFailureAt());
    assertNull(state.lastError());
    assertFalse(states.isBlocked(changed, now));
    assertTrue(states.isBlocked(unchanged, now));
    assertFalse(states.blockedRepositoryIds(now).contains(changed));
    assertTrue(states.blockedRepositoryIds(now).contains(unchanged));
  }

  protected Set<String> backendSpecificTables() {
    return Set.of();
  }

  @Test
  void baselineContainsTheCompleteSharedLogicalSchema() {
    var expected = new HashSet<>(Set.of(
        "gitlfs_object",
        "gitlfs_upload",
        "ohpm_import_job",
        "ohpm_import_item",
        "ohpm_login_key",
        "ohpm_login_nonce",
        "ohpm_fetch_lease",
        "maven_proxy_publication_time",
        "maven_snapshot_family",
        "maven_snapshot_build",
        "maven_snapshot_asset",
        "api_key",
        "ansible_collection_signature",
        "ansible_collection_version",
        "ansible_group_binding",
        "ansible_import_task",
        "ansible_proxy_inventory",
        "ansible_proxy_inventory_version",
        "ansible_proxy_version_state",
        "ansible_registry_lease",
        "alpine_group_binding",
        "alpine_group_snapshot_stage",
        "alpine_package_record",
        "alpine_package_relation",
        "alpine_package_tombstone",
        "alpine_proxy_distribution",
        "alpine_publish_lease",
        "alpine_signing_key",
        "alpine_snapshot",
        "alpine_suite_state",
        "apt_package_record",
        "apt_package_tombstone",
        "apt_proxy_distribution",
        "apt_publish_lease",
        "apt_signing_key",
        "apt_snapshot",
        "apt_suite_state",
        "asset",
        "asset_blob",
        "asset_security_policy_state",
        "asset_security_state",
        "artifact_change_event",
        "auth_ticket",
        "blob_store",
        "blob_reference",
        "browse_node",
        "cache_version",
        "cleanup_policy",
        "cleanup_policy_repository_cursor",
        "cleanup_policy_schedule",
        "cleanup_protection",
        "cleanup_repository_lease",
        "cleanup_run",
        "cleanup_run_item",
        "cleanup_run_repository",
        "cleanup_usage",
        "cleanup_usage_tracking_repository",
        "conda_channel_state",
        "conda_coordinate_lease",
        "conda_group_source_binding",
        "conda_package_record",
        "conda_package_tombstone",
        "conan_auth_token",
        "conan_coordinate_lease",
        "conan_group_binding",
        "conan_package",
        "conan_package_revision",
        "conan_recipe",
        "conan_recipe_revision",
        "conan_repository_state",
        "conan_revision_file",
        "conan_upload_file",
        "conan_upload_session",
        "component",
        "component_search",
        "content_selector",
        "docker_auth_token",
        "docker_connector_binding",
        "docker_manifest",
        "docker_manifest_reference",
        "docker_scanner_token_resource",
        "docker_tag",
        "docker_upload_chunk",
        "docker_upload_session",
        "helm_group_invalidation_marker",
        "helm_proxy_legacy_cache_fence",
        "huggingface_api_cache",
        "huggingface_file",
        "huggingface_model_revision",
        "huggingface_revision_ref",
        "huggingface_route_projection",
        "kkq_analysis",
        "kkq_branch",
        "kkq_issue",
        "kkq_issue_occurrence",
        "kkq_measure",
        "kkq_project",
        "kkq_quality_gate",
        "kkq_rule",
        "maintenance_cursor",
        "metadata_rebuild_marker",
        "migration_checkpoint",
        "migration_job",
        "migration_validation_result",
        "npm_release_index_v2_entry",
        "npm_release_index_v2_revision",
        "npm_release_index_entry",
        "npm_release_index_revision",
        "proxy_fetch_lease",
        "proxy_remote_state",
        "pub_upload_session",
        "qrtz_blob_triggers",
        "qrtz_calendars",
        "qrtz_cron_triggers",
        "qrtz_fired_triggers",
        "qrtz_job_details",
        "qrtz_locks",
        "qrtz_paused_trigger_grps",
        "qrtz_scheduler_state",
        "qrtz_simple_triggers",
        "qrtz_simprop_triggers",
        "qrtz_triggers",
        "r_group_binding",
        "r_group_snapshot_stage",
        "r_package_record",
        "r_package_relation",
        "r_package_tombstone",
        "r_proxy_distribution",
        "r_publish_lease",
        "r_snapshot",
        "r_suite_state",
        "repository",
        "repository_cleanup_policy",
        "repository_data_migration_asset",
        "repository_data_migration_repository",
        "repository_index_rebuild_marker",
        "repository_member",
        "repository_security_scan_config",
        "routing_rule",
        "security_anonymous_config",
        "security_audit_log",
        "security_privilege",
        "security_realm",
        "security_realm_config",
        "security_repository_target",
        "security_role",
        "security_role_inheritance",
        "security_role_privilege",
        "security_sbom",
        "security_sbom_component",
        "security_scan_backfill_job",
        "security_scan_candidate",
        "security_scan_finding",
        "security_scan_policy",
        "security_scan_profile",
        "security_scan_run",
        "security_scan_run_subject",
        "security_scan_task",
        "security_scan_waiver",
        "security_scan_waiver_revision",
        "security_scanner_snapshot",
        "security_user",
        "security_user_role",
        "spring_session",
        "spring_session_attributes",
        "swift_coordinate_lease",
        "swift_group_source_binding",
        "swift_manifest",
        "swift_proxy_inventory",
        "swift_proxy_negative_cache",
        "swift_proxy_source",
        "swift_release",
        "swift_release_tombstone",
        "swift_repository_url",
        "terraform_provider_platform",
        "terraform_provider_signing_state",
        "terraform_publish_lease",
        "terraform_signing_key",
        "terraform_source_binding",
        "ui_settings",
        "yum_signing_key",
        "outbound_proxy_settings",
        "download_offload_settings"));
    expected.addAll(backendSpecificTables());
    assertEquals(expected, databaseTables());
  }

  @Test
  void scanPolicyOptionsPageHeadsWithoutWalkingHistoricalRevisions() {
    SecurityScanDao scans = stores().securityScanning();
    Instant now = Instant.parse("2026-09-25T00:00:00Z");
    SecurityScanDao.ScanPolicy first = null;
    SecurityScanDao.ScanPolicy latest = null;
    for (int revision = 1; revision <= 125; revision++) {
      latest = scans.createPolicy(new SecurityScanDao.ScanPolicy(
          null, revision % 2 == 0 ? "option-history" : "OPTION-HISTORY", revision < 125,
          Severity.CRITICAL, false, false, false, 604800L, List.of(), revision, "contract", now, now));
      if (first == null) first = latest;
    }
    SecurityScanDao.ScanPolicy other = scans.createPolicy(new SecurityScanDao.ScanPolicy(
        null, "other-option", true, Severity.HIGH, false, false, false,
        null, List.of(), 1, "contract", now, now));
    assertEquals(List.of(), scans.findLatestPolicyIds(List.of()));
    assertEquals(List.of(), scans.findLatestPolicyIds(List.of(first.id())));
    assertEquals(List.of(latest.id(), other.id()), scans.findLatestPolicyIds(
        List.of(first.id(), latest.id(), other.id(), Long.MAX_VALUE)));
    long before = first.id() - 1;
    assertEquals(List.of(latest.id(), other.id()), scans.listPolicyOptions(null, before, 100)
        .stream().map(SecurityScanDao.ScanPolicy::id).toList());
    assertFalse(scans.listPolicyOptions(null, before, 1).getFirst().enabled(),
        "a disabled latest revision must not fall back to an enabled historical revision");
    assertEquals(List.of(first.id(), latest.id()), scans.listPolicyOptions(first.id(), before, 2)
        .stream().map(SecurityScanDao.ScanPolicy::id).toList());
    assertEquals(List.of(other.id()), scans.listPolicyOptions(first.id(), latest.id(), 2)
        .stream().map(SecurityScanDao.ScanPolicy::id).toList());
  }

  @Test
  void cleanupPoliciesPersistTargetsSchedulesAndBoundedRunResults() {
    CleanupPolicyDao cleanup = stores().cleanupPolicies();
    Instant now = Instant.parse("2026-08-01T00:00:00Z");
    long blobStoreId = stores().blobStores().insert(blobStore("cleanup-contract"));
    long firstRepositoryId = insertRepository(
        "cleanup-first", RepositoryFormat.MAVEN2, blobStoreId);
    long secondRepositoryId = insertRepository(
        "cleanup-second", RepositoryFormat.MAVEN2, blobStoreId);
    long policyId = cleanup.createPolicy(new CleanupPolicyDao.CleanupPolicy(
        null,
        "contract cleanup",
        RepositoryFormat.MAVEN2,
        "contract",
        Map.of("pattern", "fixture-*", "retainCount", 2),
        1,
        "PAUSED",
        50,
        5,
        now,
        now));
    cleanup.replaceTargets(policyId, List.of(firstRepositoryId, secondRepositoryId));
    assertTrue(cleanup.hasRepositoryReferences(firstRepositoryId));
    cleanup.upsertSchedule(new CleanupPolicyDao.CleanupSchedule(
        policyId,
        "0 0 10 * * ?",
        "Asia/Shanghai",
        true,
        null,
        now,
        now));

    assertEquals(List.of(policyId), cleanup.listPolicies(0, 10).stream()
        .map(CleanupPolicyDao.CleanupPolicy::id).toList());
    assertEquals(Set.of(policyId), cleanup.findPolicies(List.of(policyId, policyId, -1L)).keySet());
    assertEquals(2, cleanup.listTargets(policyId).size());
    assertEquals(2, cleanup.listTargets(List.of(policyId, policyId)).get(policyId).size());
    assertEquals(
        "0 0 10 * * ?",
        cleanup.findSchedule(policyId).orElseThrow().cronExpression());
    assertEquals("0 0 10 * * ?",
        cleanup.findSchedules(List.of(policyId, policyId)).get(policyId).cronExpression());
    assertEquals(1, cleanup.listSchedules().size());
    cleanup.upsertSchedule(new CleanupPolicyDao.CleanupSchedule(
        policyId,
        "0 30 11 * * ?",
        "UTC",
        false,
        null,
        now,
        now.plusSeconds(1)));
    CleanupPolicyDao.CleanupSchedule updatedSchedule =
        cleanup.findSchedule(policyId).orElseThrow();
    assertEquals("0 30 11 * * ?", updatedSchedule.cronExpression());
    assertEquals("UTC", updatedSchedule.timeZone());
    assertFalse(updatedSchedule.enabled());

    long runId = cleanup.createRun(new CleanupPolicyDao.CleanupRun(
        null,
        policyId,
        1,
        "TRY_RUN",
        "MANUAL",
        "RUNNING",
        "contract",
        null,
        50,
        5,
        Map.of("retainCount", 2),
        List.of(Map.of("id", firstRepositoryId, "name", "cleanup-first")),
        0,
        0,
        0,
        0,
        0,
        null,
        now,
        null,
        now,
        now));
    long shardId = cleanup.createRunRepository(new CleanupPolicyDao.CleanupRunRepository(
        null,
        runId,
        firstRepositoryId,
        "cleanup-first",
        RepositoryFormat.MAVEN2,
        RepositoryType.HOSTED,
        "RUNNING",
        0,
        0,
        0,
        0,
        false,
        null,
        now,
        null,
        now,
        now));
    cleanup.insertRunItems(List.of(new CleanupPolicyDao.CleanupRunItem(
        null,
        shardId,
        "COMPONENT",
        "component:1",
        PersistenceHashes.sha256("component:1"),
        "fixture",
        "fixture:1.0.0",
        "1.0.0",
        "org/example/fixture/1.0.0",
        null,
        now,
        2,
        42,
        "WOULD_DELETE",
        Map.of("versionRank", 3),
        null,
        now,
        now)));
    cleanup.upsertRunItem(new CleanupPolicyDao.CleanupRunItem(
        null,
        shardId,
        "COMPONENT",
        "component:1",
        PersistenceHashes.sha256("component:1"),
        "fixture",
        "fixture:1.0.0",
        "1.0.0",
        "org/example/fixture/1.0.0",
        null,
        now,
        2,
        84,
        "content-token",
        2,
        null,
        now.plusSeconds(1),
        "KEEP_PROTECTED",
        Map.of("versionRank", 2),
        "protection added",
        now,
        now.plusSeconds(1)));
    cleanup.completeRunRepository(
        shardId, "SUCCEEDED", 3, 1, 1, 0, 0, false, null, now.plusSeconds(1));
    cleanup.completeRun(
        runId, "SUCCEEDED", 3, 1, 1, 0, 0, 0, null, now.plusSeconds(1));

    CleanupPolicyDao.CleanupRun completedRun = cleanup.findRun(runId).orElseThrow();
    assertEquals("SUCCEEDED", completedRun.state());
    assertEquals(1, completedRun.wouldDeleteSubjects());
    assertEquals(1, cleanup.listRunRepositories(runId).size());
    CleanupPolicyDao.CleanupRunItem persistedItem =
        cleanup.listRunItems(shardId, 0, 10).getFirst();
    assertEquals("fixture:1.0.0", persistedItem.displayName());
    assertEquals("KEEP_PROTECTED", persistedItem.decision());
    assertEquals(84, persistedItem.estimatedBytes());
    assertEquals("KEEP_PROTECTED",
        cleanup.listRunItems(List.of(shardId, shardId), 10)
            .get(shardId).getFirst().decision());
    CleanupPolicyDao.CleanupRunItemSummary protectedSummary =
        cleanup.summarizeRunItems(shardId);
    assertEquals(1, protectedSummary.decisions());
    assertEquals(0, protectedSummary.wouldDeleteSubjects());
    assertEquals(0, protectedSummary.deletedSubjects());
    assertEquals(0, protectedSummary.failedSubjects());
    cleanup.upsertRunItem(new CleanupPolicyDao.CleanupRunItem(
        null,
        shardId,
        persistedItem.subjectKind(),
        persistedItem.subjectKey(),
        persistedItem.subjectKeyHash(),
        persistedItem.familyKey(),
        persistedItem.displayName(),
        persistedItem.version(),
        persistedItem.deletePath(),
        persistedItem.lastDownloadedAt(),
        persistedItem.publishedAt(),
        persistedItem.assetCount(),
        persistedItem.estimatedBytes(),
        persistedItem.expectedContentToken(),
        persistedItem.expectedUsageRevision(),
        null,
        now.plusSeconds(2),
        "DELETED",
        Map.of("deletedAssets", 2),
        null,
        now,
        now.plusSeconds(2)));
    CleanupPolicyDao.CleanupRunItemSummary deletedSummary =
        cleanup.summarizeRunItems(shardId);
    assertEquals(1, deletedSummary.decisions());
    assertEquals(1, deletedSummary.deletedSubjects());
    assertEquals(shardId, cleanup.findRunRepository(runId, shardId).orElseThrow().id());
    assertFalse(cleanup.listRuns(null, 0, 10).isEmpty());

    cleanup.deleteSchedule(policyId);
    cleanup.replaceTargets(policyId, List.of());
    assertFalse(
        cleanup.hasRepositoryReferences(firstRepositoryId),
        "terminal run history must not permanently block repository deletion");
    assertTrue(cleanup.markPolicyDeleted(policyId, 1, now.plusSeconds(2)));
    assertTrue(cleanup.findPolicy(policyId).isEmpty());
    long replacementPolicyId = cleanup.createPolicy(new CleanupPolicyDao.CleanupPolicy(
        null,
        "contract cleanup",
        RepositoryFormat.MAVEN2,
        null,
        Map.of("publishedOlderThanDays", 30),
        1,
        "PAUSED",
        50,
        5,
        now,
        now));
    assertTrue(replacementPolicyId > policyId, "a deleted policy name must be reusable");
  }

  @Test
  void cleanupRuntimeIsMonotonicFencedRecoverableAndGloballyBounded() {
    CleanupPolicyDao cleanup = stores().cleanupPolicies();
    assertNotNull(cleanup.currentTime());
    // Run shards initialize next_attempt_at from the database clock. Keep this synthetic lease
    // timeline comfortably ahead of real setup time so slower container hosts do not make the
    // first shard ineligible before the claim assertions begin.
    Instant base = cleanup.currentTime().plus(Duration.ofHours(1))
        .truncatedTo(ChronoUnit.MILLIS);
    long blobStoreId = stores().blobStores().insert(blobStore("cleanup-runtime-contract"));
    long firstRepositoryId = insertRepository(
        "cleanup-runtime-first", RepositoryFormat.RAW, blobStoreId);
    long secondRepositoryId = insertRepository(
        "cleanup-runtime-second", RepositoryFormat.RAW, blobStoreId);
    long blobId = stores().assets().insertBlob(
        blob(blobStoreId, "cleanup/runtime.bin", "cleanup-runtime-blob"));
    String path = "runtime.bin";
    long assetId = stores().assets().insertAsset(new AssetRecord(
        null,
        firstRepositoryId,
        null,
        blobId,
        RepositoryFormat.RAW,
        path,
        PersistenceHashes.pathHash(path),
        path,
        "FILE",
        "application/octet-stream",
        42L,
        null,
        base.minusSeconds(3_600),
        Map.of()));

    assertTrue(cleanup.synchronizeUsageTracking(
        Map.of(firstRepositoryId, base.minusSeconds(60)), base));
    long usageTrackingRevision = cleanup.usageTrackingRevision();
    assertFalse(cleanup.synchronizeUsageTracking(
        Map.of(firstRepositoryId, base.minusSeconds(60)), base.plusSeconds(30)));
    assertEquals(usageTrackingRevision, cleanup.usageTrackingRevision(),
        "an unchanged usage projection must not bump its shared revision");
    assertEquals(
        CleanupPolicyDao.CleanupUsageWriteOutcome.WRITTEN,
        inTransaction(() -> cleanup.recordAssetUsage(
            assetId, firstRepositoryId, Duration.ofMinutes(5))));
    CleanupPolicyDao.CleanupUsage firstUsage = inTransaction(() ->
        cleanup.upsertAssetUsage(assetId, base).orElseThrow());
    CleanupPolicyDao.CleanupUsage outOfOrderUsage = inTransaction(() ->
        cleanup.upsertAssetUsage(assetId, base.minusSeconds(30)).orElseThrow());
    CleanupPolicyDao.CleanupUsage latestUsage = inTransaction(() ->
        cleanup.upsertAssetUsage(assetId, base.plusSeconds(30)).orElseThrow());
    assertEquals(base, firstUsage.lastDownloadedAt());
    assertEquals(firstUsage.usageRevision(), outOfOrderUsage.usageRevision());
    assertEquals(base, outOfOrderUsage.lastDownloadedAt());
    assertTrue(latestUsage.usageRevision() > firstUsage.usageRevision());
    assertEquals(base.plusSeconds(30), latestUsage.lastDownloadedAt());
    assertEquals(
        CleanupPolicyDao.CleanupUsageWriteOutcome.COALESCED,
        inTransaction(() -> cleanup.recordAssetUsage(
            assetId, firstRepositoryId, Duration.ofMinutes(5))));

    String subjectKey = "asset:" + assetId;
    long protectionId = cleanup.createProtection(new CleanupPolicyDao.CleanupProtection(
        null,
        "SUBJECT",
        firstRepositoryId,
        "ASSET",
        subjectKey,
        PersistenceHashes.sha256(subjectKey),
        "MANUAL",
        null,
        "contract hold",
        true,
        base.plusSeconds(3_600),
        null,
        "contract",
        base,
        base));
    assertEquals(protectionId, cleanup.findActiveProtection(
        firstRepositoryId,
        "ASSET",
        subjectKey,
        PersistenceHashes.sha256(subjectKey),
        base.plusSeconds(1)).orElseThrow().id());
    CleanupPolicyDao.CleanupProtection storedProtection =
        cleanup.findProtection(protectionId).orElseThrow();
    assertFalse(cleanup.listProtections(0, 10, null).isEmpty());
    assertFalse(cleanup.listProtections(0, 10, base.plusSeconds(1)).isEmpty());
    Instant updatedProtectionAt = storedProtection.updatedAt().plusSeconds(1);
    assertTrue(cleanup.updateProtection(new CleanupPolicyDao.CleanupProtection(
        storedProtection.id(),
        storedProtection.scope(),
        storedProtection.repositoryId(),
        storedProtection.subjectKind(),
        storedProtection.subjectKey(),
        storedProtection.subjectKeyHash(),
        storedProtection.source(),
        storedProtection.externalId(),
        "updated contract hold",
        storedProtection.enabled(),
        storedProtection.expiresAt(),
        storedProtection.freshnessAt(),
        storedProtection.createdBy(),
        storedProtection.createdAt(),
        updatedProtectionAt), storedProtection.updatedAt()));
    assertEquals(
        "updated contract hold",
        cleanup.findProtection(protectionId).orElseThrow().reason());
    long repositoryProtectionId = cleanup.createProtection(
        new CleanupPolicyDao.CleanupProtection(
            null,
            "REPOSITORY",
            firstRepositoryId,
            null,
            null,
            null,
            "MANUAL",
            null,
            "contract repository hold",
            true,
            base.plusSeconds(3_600),
            null,
            "contract",
            base,
            base));
    String otherSubjectKey = "asset:other";
    Map<String, CleanupPolicyDao.CleanupProtection> batchedProtections =
        cleanup.findActiveProtections(
            firstRepositoryId,
            List.of(
                new CleanupPolicyDao.CleanupProtectionLookup(
                    "exact", "ASSET", subjectKey, PersistenceHashes.sha256(subjectKey)),
                new CleanupPolicyDao.CleanupProtectionLookup(
                    "broad", "ASSET", otherSubjectKey,
                    PersistenceHashes.sha256(otherSubjectKey))),
            base.plusSeconds(1));
    assertEquals(protectionId, batchedProtections.get("exact").id());
    assertEquals(repositoryProtectionId, batchedProtections.get("broad").id());
    CleanupPolicyDao.CleanupProtection repositoryProtection =
        cleanup.findProtection(repositoryProtectionId).orElseThrow();
    assertFalse(cleanup.deleteProtection(
        repositoryProtectionId, repositoryProtection.updatedAt().minusSeconds(1)));
    assertTrue(cleanup.deleteProtection(repositoryProtectionId, repositoryProtection.updatedAt()));
    assertEquals(1, cleanup.listUsageTrackingRepositories().size());
    assertEquals(latestUsage.lastDownloadedAt(),
        cleanup.findAssetUsage(List.of(assetId)).get(assetId).lastDownloadedAt());

    long policyId = cleanup.createPolicy(new CleanupPolicyDao.CleanupPolicy(
        null,
        "cleanup runtime contract",
        RepositoryFormat.RAW,
        null,
        Map.of("publishedOlderThanDays", 1),
        1,
        "ACTIVE",
        30_000,
        100,
        base,
        base));
    cleanup.replaceTargets(policyId, List.of(firstRepositoryId, secondRepositoryId));
    long budgetRunId = cleanup.createRun(cleanupRun(policyId, "TRY_RUN", base));
    long firstBudgetShard = cleanup.createRunRepository(cleanupShard(
        budgetRunId, firstRepositoryId, "cleanup-runtime-first", base));
    long secondBudgetShard = cleanup.createRunRepository(cleanupShard(
        budgetRunId, secondRepositoryId, "cleanup-runtime-second", base));
    assertEquals(30_000, cleanup.reserveTryRunScanBudget(
        budgetRunId, firstBudgetShard, 30_000, 50_000));
    assertEquals(20_000, cleanup.reserveTryRunScanBudget(
        budgetRunId, secondBudgetShard, 30_000, 50_000));
    assertEquals(30_000, cleanup.reserveTryRunScanBudget(
        budgetRunId, firstBudgetShard, 30_000, 50_000));
    cleanup.completeRunRepository(
        firstBudgetShard, "SUCCEEDED", 30_000, 0, 0, 0, 0, false, null, base);
    cleanup.completeRunRepository(
        secondBudgetShard, "SUCCEEDED", 20_000, 0, 0, 0, 0, false, null, base);
    cleanup.completeRun(
        budgetRunId, "SUCCEEDED", 50_000, 0, 0, 0, 0, 0, null, base);

    long leaseRunId = cleanup.createRun(cleanupRun(policyId, "EXECUTE", base));
    long leaseShardId = cleanup.createRunRepository(cleanupShard(
        leaseRunId, firstRepositoryId, "cleanup-runtime-first", base));
    CleanupPolicyDao.ClaimedRunRepository firstClaim = inTransaction(() ->
        cleanup.claimRunRepositories("worker-a", base, base.plusSeconds(2), 1)).getFirst();
    assertEquals(leaseShardId, firstClaim.id());
    assertTrue(inTransaction(() -> cleanup.claimRunRepositories(
        "worker-b", base.plusSeconds(1), base.plusSeconds(3), 1)).isEmpty());
    CleanupPolicyDao.ClaimedRunRepository takeover = inTransaction(() ->
        cleanup.claimRunRepositories(
            "worker-b", base.plusSeconds(3), base.plusSeconds(30), 1)).getFirst();
    assertEquals(leaseShardId, takeover.id());
    assertTrue(takeover.fencingToken() > firstClaim.fencingToken());
    assertFalse(cleanup.heartbeatRunRepository(
        firstClaim.id(),
        firstClaim.leaseToken(),
        firstClaim.fencingToken(),
        base.plusSeconds(30),
        base.plusSeconds(3)));
    assertTrue(takeover.takeover());
    CleanupPolicyDao.CleanupScanCursor startCursor =
        cleanup.acquireRunRepositoryScanCursor(
            takeover.id(),
            takeover.leaseToken(),
            takeover.fencingToken(),
            "COMPONENT",
            base.plusSeconds(3));
    assertEquals("COMPONENT", startCursor.phase());
    assertEquals(0, startCursor.revision());
    CleanupPolicyDao.CleanupScanCursor nextCursor = new CleanupPolicyDao.CleanupScanCursor(
        startCursor.policyId(),
        startCursor.repositoryId(),
        "FAMILY_SWEEP",
        "scope",
        "pkg",
        "package",
        assetId,
        startCursor.revision(),
        startCursor.wrappedCount(), List.of(11L, 13L));
    CleanupPolicyDao.CleanupCursorCompletion cursorCompletion =
        cleanup.completeClaimedRunRepositoryAndAdvanceCursor(
        takeover.id(),
        takeover.leaseToken(),
        takeover.fencingToken(),
        "SUCCEEDED",
        0,
        0,
        0,
        0,
        0,
        false,
        null,
        base.plusSeconds(4),
        startCursor,
        nextCursor);
    assertTrue(cursorCompletion.completed());
    assertTrue(cursorCompletion.cursorAdvanced());

    long runningCancellationRunId = cleanup.createRun(cleanupRun(policyId, "EXECUTE", base));
    long runningCancellationShardId = cleanup.createRunRepository(cleanupShard(
        runningCancellationRunId, firstRepositoryId, "cleanup-runtime-first", base));
    CleanupPolicyDao.ClaimedRunRepository runningCancellationClaim = inTransaction(() ->
        cleanup.claimRunRepositories(
            "worker-c", base.plusSeconds(5), base.plusSeconds(30), 1)).getFirst();
    assertEquals(runningCancellationShardId, runningCancellationClaim.id());
    CleanupPolicyDao.CleanupScanCursor resumedCursor =
        cleanup.acquireRunRepositoryScanCursor(
            runningCancellationClaim.id(),
            runningCancellationClaim.leaseToken(),
            runningCancellationClaim.fencingToken(),
            "COMPONENT",
            base.plusSeconds(5));
    assertEquals("FAMILY_SWEEP", resumedCursor.phase());
    assertEquals(nextCursor.retainedComponentIds(), resumedCursor.retainedComponentIds());
    assertEquals(resumedCursor, cleanup.acquireRunRepositoryScanCursor(runningCancellationClaim.id(),
        runningCancellationClaim.leaseToken(), runningCancellationClaim.fencingToken(), "COMPONENT", base.plusSeconds(5)));
    assertEquals(assetId, resumedCursor.subjectId());
    assertEquals(1, resumedCursor.revision());
    assertTrue(cleanup.requestRunCancellation(
        runningCancellationRunId, base.plusSeconds(6)));
    assertTrue(inTransaction(() -> cleanup.lockCurrentRunRepositoryLease(
        runningCancellationClaim.id(),
        runningCancellationClaim.leaseToken(),
        runningCancellationClaim.fencingToken(),
        base.plusSeconds(6))),
        "a valid owner must enter its short transaction and observe cancellation");
    assertTrue(cleanup.retryClaimedRunRepository(
        runningCancellationClaim.id(),
        runningCancellationClaim.leaseToken(),
        runningCancellationClaim.fencingToken(),
        base.plusSeconds(20),
        "TRANSIENT",
        "cancelled while retrying",
        base.plusSeconds(6)));
    assertEquals(
        "CANCELLED",
        cleanup.listRunRepositories(runningCancellationRunId).getFirst().state());

    long abandonedCancellationRunId = cleanup.createRun(cleanupRun(policyId, "EXECUTE", base));
    long abandonedCancellationShardId = cleanup.createRunRepository(cleanupShard(
        abandonedCancellationRunId, firstRepositoryId, "cleanup-runtime-first", base));
    CleanupPolicyDao.ClaimedRunRepository abandonedCancellationClaim = inTransaction(() ->
        cleanup.claimRunRepositories(
            "worker-abandoned", base.plusSeconds(7), base.plusSeconds(9), 1)).getFirst();
    assertEquals(abandonedCancellationShardId, abandonedCancellationClaim.id());
    assertTrue(cleanup.requestRunCancellation(
        abandonedCancellationRunId, base.plusSeconds(8)));
    assertTrue(inTransaction(() -> cleanup.claimRunRepositories(
        "worker-before-expiry", base.plusSeconds(8), base.plusSeconds(10), 1)).isEmpty());
    CleanupPolicyDao.ClaimedRunRepository cancelledTakeover = inTransaction(() ->
        cleanup.claimRunRepositories(
            "worker-cancel-takeover", base.plusSeconds(10), base.plusSeconds(30), 1)).getFirst();
    assertEquals(abandonedCancellationShardId, cancelledTakeover.id());
    assertTrue(cancelledTakeover.fencingToken() > abandonedCancellationClaim.fencingToken());
    assertTrue(cleanup.completeClaimedRunRepository(
        cancelledTakeover.id(),
        cancelledTakeover.leaseToken(),
        cancelledTakeover.fencingToken(),
        "CANCELLED",
        0,
        0,
        0,
        0,
        0,
        false,
        "cancelled shard recovered after owner loss",
        base.plusSeconds(11)));

    long busyRunId = cleanup.createRun(cleanupRun(policyId, "EXECUTE", base));
    long busyShardId = cleanup.createRunRepository(cleanupShard(
        busyRunId, firstRepositoryId, "cleanup-runtime-first", base));
    CleanupPolicyDao.ClaimedRunRepository busyClaim = inTransaction(() ->
        cleanup.claimRunRepositories(
            "worker-busy", base.plusSeconds(12), base.plusSeconds(120), 1)).getFirst();
    assertEquals(busyShardId, busyClaim.id());
    for (int index = 0; index < 4; index++) {
      long blockedRunId = cleanup.createRun(cleanupRun(policyId, "EXECUTE", base));
      cleanup.createRunRepository(cleanupShard(
          blockedRunId, firstRepositoryId, "cleanup-runtime-first", base));
    }
    long availableRunId = cleanup.createRun(cleanupRun(policyId, "EXECUTE", base));
    long availableShardId = cleanup.createRunRepository(cleanupShard(
        availableRunId, secondRepositoryId, "cleanup-runtime-second", base));
    CleanupPolicyDao.ClaimedRunRepository availableClaim = inTransaction(() ->
        cleanup.claimRunRepositories(
            "worker-available", base.plusSeconds(13), base.plusSeconds(60), 1)).getFirst();
    assertEquals(
        availableShardId,
        availableClaim.id(),
        "queued shards behind a busy repository must not starve an available repository");

    long cancelledRunId = cleanup.createRun(cleanupRun(policyId, "EXECUTE", base));
    cleanup.createRunRepository(cleanupShard(
        cancelledRunId, secondRepositoryId, "cleanup-runtime-second", base));
    assertTrue(cleanup.requestRunCancellation(cancelledRunId, base.plusSeconds(5)));
    assertTrue(cleanup.isRunCancellationRequested(cancelledRunId));
    assertEquals("CANCELLED", cleanup.listRunRepositories(cancelledRunId).getFirst().state());
  }

  @Test
  void cleanupHistoryRetentionIsBoundedAndPreservesRecentPolicyRuns() {
    CleanupPolicyDao cleanup = stores().cleanupPolicies();
    Instant base = Instant.parse("2025-01-01T00:00:00Z");
    long blobStoreId = stores().blobStores().insert(blobStore("cleanup-history-contract"));
    long repositoryId = insertRepository(
        "cleanup-history-contract", RepositoryFormat.RAW, blobStoreId);
    long policyId = cleanup.createPolicy(new CleanupPolicyDao.CleanupPolicy(
        null,
        "cleanup history contract",
        RepositoryFormat.RAW,
        null,
        Map.of("publishedOlderThanDays", 1),
        1,
        "ACTIVE",
        100,
        10,
        base,
        base));
    List<Long> createdRunIds = new ArrayList<>();
    for (int index = 0; index < 4; index++) {
      long runId = cleanup.createRun(cleanupRun(policyId, "TRY_RUN", base.plusSeconds(index)));
      createdRunIds.add(runId);
      long shardId = cleanup.createRunRepository(cleanupShard(
          runId, repositoryId, "cleanup-history-contract", base.plusSeconds(index)));
      if (index == 0) {
        List<CleanupPolicyDao.CleanupRunItem> items = new ArrayList<>();
        for (int itemIndex = 0; itemIndex < 3; itemIndex++) {
          String subjectKey = "history:" + itemIndex;
          items.add(new CleanupPolicyDao.CleanupRunItem(
              null,
              shardId,
              "ASSET",
              subjectKey,
              PersistenceHashes.sha256(subjectKey),
              "history",
              subjectKey,
              null,
              subjectKey,
              null,
              base,
              1,
              1,
              "WOULD_DELETE",
              Map.of(),
              null,
              base,
              base));
        }
        cleanup.insertRunItems(items);
      }
      Instant completedAt = base.plusSeconds(100 + index);
      cleanup.completeRunRepository(
          shardId, "SUCCEEDED", 1, 0, 0, 0, 0, false, null, completedAt);
      assertTrue(cleanup.completeRun(
          runId, "SUCCEEDED", 1, 0, 0, 0, 0, 0, null, completedAt));
    }

    List<CleanupPolicyDao.CleanupRun> newestRuns = cleanup.listRunsBefore(policyId, 0, 2);
    assertEquals(List.of(createdRunIds.get(3), createdRunIds.get(2)),
        newestRuns.stream().map(CleanupPolicyDao.CleanupRun::id).toList());
    assertEquals(List.of(createdRunIds.get(1), createdRunIds.get(0)),
        cleanup.listRunsBefore(policyId, newestRuns.getLast().id(), 2).stream()
            .map(CleanupPolicyDao.CleanupRun::id)
            .toList());
    assertEquals(List.of(createdRunIds.get(3), createdRunIds.get(2)),
        cleanup.listRunsBefore(null, 0, 2).stream()
            .map(CleanupPolicyDao.CleanupRun::id)
            .toList());
    assertEquals(List.of(createdRunIds.get(1), createdRunIds.get(0)),
        cleanup.listRunsBefore(null, newestRuns.getLast().id(), 2).stream()
            .map(CleanupPolicyDao.CleanupRun::id)
            .toList());

    CleanupPolicyDao.CleanupHistoryPruneResult firstBatch = inTransaction(() ->
        cleanup.pruneTerminalRunHistory(base.plusSeconds(1_000), 1, 2, 2));
    assertEquals(0, firstBatch.deletedRuns());
    assertEquals(2, firstBatch.deletedRunItems());
    assertEquals(4, cleanup.listRuns(policyId, 0, 100).size());
    CleanupPolicyDao.CleanupHistoryPruneResult secondBatch = inTransaction(() ->
        cleanup.pruneTerminalRunHistory(base.plusSeconds(1_000), 1, 2, 2));
    assertEquals(1, secondBatch.deletedRuns());
    assertEquals(1, secondBatch.deletedRunItems());
    assertEquals(3, cleanup.listRuns(policyId, 0, 100).size());
    assertEquals(1, inTransaction(() -> cleanup.deleteTerminalRunsBefore(
        base.plusSeconds(1_000), 10, 2)));
    assertEquals(2, cleanup.listRuns(policyId, 0, 100).size());
    assertEquals(0, inTransaction(() -> cleanup.deleteTerminalRunsBefore(
        base.plusSeconds(1_000), 10, 2)));
  }

  @Test
  void assetPathLockFindsConcurrentInsertAfterAnEmptySnapshot() throws Exception {
    long repository = createRepository("asset-lock-insert", RepositoryFormat.RAW);
    String path = "@scope/package";
    AssetRecord root = new AssetRecord(null, repository, null, null, RepositoryFormat.RAW,
        path, PersistenceHashes.pathHash(path), "package", "metadata", "application/json",
        null, null, Instant.now(), Map.of("revision", 1));
    CountDownLatch snapshot = new CountDownLatch(1);
    CountDownLatch inserted = new CountDownLatch(1);
    try (var executor = Executors.newFixedThreadPool(2)) {
      var reader = executor.submit(() -> inTransaction(() -> {
        assertTrue(stores().assets().findAssetByPath(repository, path).isEmpty());
        snapshot.countDown();
        await(inserted);
        assertTrue(stores().assets().tryInsertAsset(root).isEmpty());
        AssetRecord current = stores().assets().findAssetByPathForUpdate(repository, path).orElseThrow();
        assertEquals(1, ((Number) current.attributes().get("revision")).intValue());
        return current.id();
      }));
      await(snapshot);
      long winner = inTransaction(() -> stores().assets().insertAsset(root));
      inserted.countDown();
      assertEquals(winner, reader.get(10, java.util.concurrent.TimeUnit.SECONDS));
    }
  }

  @Test
  void assetPathLockSerializesMetadataMutationsAcrossTransactions() throws Exception {
    long repository = createRepository("asset-lock-update", RepositoryFormat.RAW);
    String path = "@scope/package";
    long root = stores().assets().insertAsset(new AssetRecord(
        null, repository, null, null, RepositoryFormat.RAW, path, PersistenceHashes.pathHash(path),
        "package", "metadata", "application/json", null, null, Instant.now(), Map.of("revision", 0)));
    CyclicBarrier snapshots = new CyclicBarrier(2);
    Callable<Void> update = () -> inTransaction(() -> {
      assertEquals(0, ((Number) stores().assets().findAssetByPath(repository, path)
          .orElseThrow().attributes().get("revision")).intValue());
      await(snapshots);
      AssetRecord current = stores().assets().findAssetByPathForUpdate(repository, path).orElseThrow();
      int next = ((Number) current.attributes().get("revision")).intValue() + 1;
      stores().assets().touchAssetLastUpdatedAndAttributes(root, Instant.now(), Map.of("revision", next));
      return null;
    });
    try (var executor = Executors.newFixedThreadPool(2)) {
      var first = executor.submit(update);
      var second = executor.submit(update);
      first.get(10, java.util.concurrent.TimeUnit.SECONDS);
      second.get(10, java.util.concurrent.TimeUnit.SECONDS);
    }
    assertEquals(2, ((Number) stores().assets().findAssetById(root).orElseThrow()
        .attributes().get("revision")).intValue());
    assertThrows(IllegalStateException.class, () -> inTransaction(() -> {
      stores().assets().findAssetByPathForUpdate(repository, path).orElseThrow();
      stores().assets().touchAssetLastUpdatedAndAttributes(root, Instant.now(), Map.of("revision", 3));
      throw new IllegalStateException("rollback");
    }));
    assertEquals(2, ((Number) stores().assets().findAssetById(root).orElseThrow()
        .attributes().get("revision")).intValue());
  }

  @Test
  void cleanupAssetBatchReadsAndLocksUseBoundedProductionQueries() {
    long repositoryId = createRepository("cleanup-asset-batches", RepositoryFormat.RAW);
    long blobStoreId = stores().repositories().findById(repositoryId).orElseThrow().blobStoreId();
    Instant now = Instant.parse("2026-08-02T00:00:00Z");
    long componentId = stores().components().insert(component(
        repositoryId, RepositoryFormat.RAW, "acme", "fixture", "1.0.0", Map.of(), now));
    long boundBlobId = stores().assets().insertBlob(
        blob(blobStoreId, "cleanup/bound.bin", "cleanup-bound-blob"));
    String boundPath = "acme/fixture/1.0.0/bound.bin";
    long boundAssetId = stores().assets().insertAsset(new AssetRecord(
        null, repositoryId, componentId, boundBlobId, RepositoryFormat.RAW,
        boundPath, PersistenceHashes.pathHash(boundPath), "bound.bin", "FILE",
        "application/octet-stream", 42L, null, now, Map.of()));
    long unboundBlobId = stores().assets().insertBlob(
        blob(blobStoreId, "cleanup/unbound.bin", "cleanup-unbound-blob", 47));
    String unboundPath = "unbound.bin";
    long unboundAssetId = stores().assets().insertAsset(new AssetRecord(
        null, repositoryId, null, unboundBlobId, RepositoryFormat.RAW,
        unboundPath, PersistenceHashes.pathHash(unboundPath), "unbound.bin", "FILE",
        "application/octet-stream", 42L, null, now, Map.of()));

    var unboundPage = stores().assets().listUnboundAssetWithBlobPage(repositoryId, 0, 10);
    assertEquals(List.of(unboundAssetId),
        unboundPage.stream().map(row -> row.asset().id()).toList());
    assertEquals(unboundBlobId, unboundPage.getFirst().blob().id());
    var cleanupPage = stores().assets().listUnboundCleanupAssets(repositoryId, 0, 1);
    assertEquals(1, cleanupPage.size());
    assertEquals(unboundAssetId, cleanupPage.getFirst().asset().id());
    assertEquals(42L, cleanupPage.getFirst().estimatedBytes());
    String unknownSizePath = "size-from-blob.bin";
    long unknownSizeId = stores().assets().insertAsset(new AssetRecord(
        null, repositoryId, null, unboundBlobId, RepositoryFormat.RAW,
        unknownSizePath, PersistenceHashes.pathHash(unknownSizePath), unknownSizePath, "FILE",
        "application/octet-stream", null, now, now, Map.of()));
    var withBlobSize = stores().assets().listUnboundCleanupAssets(repositoryId, unboundAssetId, 10);
    assertEquals(1, withBlobSize.size());
    assertEquals(unknownSizeId, withBlobSize.getFirst().asset().id());
    assertNull(withBlobSize.getFirst().asset().size());
    assertEquals(now, withBlobSize.getFirst().asset().lastDownloadedAt());
    assertEquals(47L, withBlobSize.getFirst().estimatedBytes());
    assertEquals(List.of(boundAssetId), stores().assets()
        .listAssetsByComponents(List.of(componentId, componentId, -1L)).stream()
        .map(AssetRecord::id).toList());
    assertEquals(List.of(new AssetDao.CleanupWitnessAsset(componentId, "FILE", null)),
        stores().assets().listCleanupWitnessAssets(List.of(componentId), false));
    assertEquals(List.of(new AssetDao.CleanupWitnessAsset(componentId, "FILE", boundPath)),
        stores().assets().listCleanupWitnessAssets(List.of(componentId), true));
    assertEquals(Set.of(boundAssetId, unboundAssetId), stores().assets()
        .findAssetsByIds(List.of(boundAssetId, unboundAssetId, boundAssetId, 0L)).keySet());
    assertEquals(Set.of(boundPath, unboundPath), stores().assets()
        .findAssetsByPaths(repositoryId, List.of(boundPath, "missing", unboundPath, boundPath))
        .keySet());
    assertTrue(stores().assets().findAssetsByIds(null).isEmpty());
    assertTrue(stores().assets().findAssetsByPaths(repositoryId, null).isEmpty());

    inTransaction(() -> {
      assertEquals(boundAssetId,
          stores().assets().findAssetByIdForUpdate(boundAssetId).orElseThrow().id());
      assertEquals(List.of(boundAssetId), stores().assets()
          .listAssetsByComponentForUpdate(componentId).stream().map(AssetRecord::id).toList());
      return null;
    });
  }

  /** PostgreSQL binds at most 65,535 parameters in one statement. */
  @Test
  void blobLookupAcceptsMoreIdsThanOneStatementCanBind() {
    long repositoryId = createRepository("blob-batches", RepositoryFormat.RAW);
    long blobStoreId = stores().repositories().findById(repositoryId).orElseThrow().blobStoreId();
    List<Long> stored = new ArrayList<>();
    for (int index = 0; index < 3; index++) {
      stored.add(stores().assets().insertBlob(blob(blobStoreId, "batch/" + index, "batch-" + index)));
    }
    List<Long> requested = new ArrayList<>(java.util.Arrays.asList(stored.get(0), null, stored.get(0), -1L));
    for (long offset = 1; offset <= 70_000; offset++) {
      requested.add(stored.getLast() + offset);
    }
    requested.addAll(stored.subList(1, 3));

    Map<Long, AssetBlobRecord> blobs = stores().assets().findBlobsByIds(requested);

    assertEquals(Set.copyOf(stored), blobs.keySet());
    assertEquals("batch/2", blobs.get(stored.get(2)).objectKey());
    assertTrue(stores().assets().findBlobsByIds(null).isEmpty());
  }

  @Test
  void componentCleanupPageUsesCaseSensitiveFamilyKeysetOrdering() {
    long repositoryId = createRepository("cleanup-keyset-contract", RepositoryFormat.RAW);
    Instant now = Instant.parse("2026-08-01T00:00:00Z");
    for (String name : List.of("Artifact", "artifact", "beta")) {
      stores().components().insert(new ComponentRecord(
          null,
          repositoryId,
          RepositoryFormat.RAW,
          "scope",
          name,
          "1",
          "package",
          PersistenceHashes.sha256("cleanup-keyset:" + name),
          Map.of(),
          now));
    }

    List<ComponentRecord> firstPage = stores().components().listCleanupPage(
        repositoryId, null, 10);
    assertEquals(List.of("Artifact", "artifact", "beta"),
        firstPage.stream().map(ComponentRecord::name).toList());
    List<ComponentRecord> resumed = stores().components().listCleanupPage(
        repositoryId,
        new com.github.klboke.kkrepo.persistence.jdbc.api.ComponentDao.CleanupFamilyCursor(
            "scope", "Artifact", "package"),
        10);
    var family = new com.github.klboke.kkrepo.persistence.jdbc.api.ComponentDao.CleanupFamilyCursor("scope", "Artifact", "package");
    var single = stores().components().listCleanupFamilyPage(repositoryId, family, false, 0, 2);
    assertEquals(List.of(firstPage.getFirst().id()), single.stream().map(ComponentRecord::id).toList());
    assertTrue(stores().components().listCleanupFamilyPage(repositoryId, family, true, single.getFirst().id(), 2).isEmpty());
    assertEquals(single.getFirst().id(), inTransaction(() -> stores().components().findCleanupWitnesses(
        repositoryId, List.of(single.getFirst().id()), true)).getFirst().id());
    assertEquals(List.of("artifact", "beta"),
        resumed.stream().map(ComponentRecord::name).toList());
  }

  @Test
  void componentSearchPageIsAnExactCaseSensitiveIdKeysetWithinOneRepository() {
    long repositoryId = createRepository("component-search-page", RepositoryFormat.MAVEN2);
    long otherRepositoryId = createRepository("component-search-page-other", RepositoryFormat.MAVEN2);
    Instant now = Instant.parse("2026-12-01T00:00:00Z");
    String longPrefix = "x".repeat(300);
    ToLongFunction<String[]> insert = coordinates -> stores().components().insert(component(
        coordinates[0].equals("other") ? otherRepositoryId : repositoryId,
        RepositoryFormat.MAVEN2, coordinates[1], coordinates[2], coordinates[3], Map.of(), now));
    long first = insert.applyAsLong(new String[] {"main", "com.acme", "tool", "1.0"});
    insert.applyAsLong(new String[] {"other", "com.acme", "tool", "1.0"});
    long second = insert.applyAsLong(new String[] {"main", "com.acme", "tool", "2.0"});
    long upperCase = insert.applyAsLong(new String[] {"main", "com.acme", "Tool", "1.0"});
    long otherGroup = insert.applyAsLong(new String[] {"main", "com.acme.other", "tool", "1.0"});
    long trailingSpace = insert.applyAsLong(new String[] {"main", "com.acme", "tool ", "1.0"});
    long longName = insert.applyAsLong(new String[] {"main", "com.acme", longPrefix + "a", "1.0"});
    long longSibling = insert.applyAsLong(new String[] {"main", "com.acme", longPrefix + "b", "1.0"});
    SearchPages components = (repository, format, filter, after, maxItems) -> stores().components()
        .listSearchPage(repository, format, filter, after, maxItems, 1_000).components();
    ToLongFunction<ComponentRecord> id = ComponentRecord::id;

    assertEquals(
        List.of(first, second, upperCase, otherGroup, trailingSpace, longName, longSibling),
        components.listSearchPage(repositoryId, RepositoryFormat.MAVEN2,
            ComponentSearchFilter.exact(null, null, null), 0, 100)
            .stream().mapToLong(id).boxed().toList());
    assertEquals(List.of(first, second),
        components.listSearchPage(repositoryId, RepositoryFormat.MAVEN2,
            ComponentSearchFilter.exact(null, null, null), 0, 2)
            .stream().mapToLong(id).boxed().toList());
    assertEquals(List.of(upperCase, otherGroup),
        components.listSearchPage(repositoryId, RepositoryFormat.MAVEN2,
            ComponentSearchFilter.exact(null, null, null), second, 2)
            .stream().mapToLong(id).boxed().toList());
    assertEquals(List.of(first, second, otherGroup),
        components.listSearchPage(repositoryId, RepositoryFormat.MAVEN2,
            ComponentSearchFilter.exact(null, "tool", null), 0, 100)
            .stream().mapToLong(id).boxed().toList());
    assertEquals(List.of(second, otherGroup),
        components.listSearchPage(repositoryId, RepositoryFormat.MAVEN2,
            ComponentSearchFilter.exact(null, "tool", null), first, 100)
            .stream().mapToLong(id).boxed().toList());
    assertEquals(List.of(first, second),
        components.listSearchPage(repositoryId, RepositoryFormat.MAVEN2,
            ComponentSearchFilter.exact("com.acme", "tool", null), 0, 100)
            .stream().mapToLong(id).boxed().toList());
    assertEquals(List.of(first),
        components.listSearchPage(repositoryId, RepositoryFormat.MAVEN2,
            ComponentSearchFilter.exact("com.acme", "tool", "1.0"), 0, 100)
            .stream().mapToLong(id).boxed().toList());
    assertEquals(List.of(otherGroup),
        components.listSearchPage(repositoryId, RepositoryFormat.MAVEN2,
            ComponentSearchFilter.exact("com.acme.other", null, null), 0, 100)
            .stream().mapToLong(id).boxed().toList());
    assertEquals(List.of(upperCase),
        components.listSearchPage(repositoryId, RepositoryFormat.MAVEN2,
            ComponentSearchFilter.exact(null, "Tool", null), 0, 100)
            .stream().mapToLong(id).boxed().toList());
    assertEquals(List.of(longName),
        components.listSearchPage(repositoryId, RepositoryFormat.MAVEN2,
            ComponentSearchFilter.exact(null, longPrefix + "a", null), 0, 100)
            .stream().mapToLong(id).boxed().toList());
    assertTrue(components.listSearchPage(repositoryId, RepositoryFormat.MAVEN2,
            ComponentSearchFilter.exact(null, "TOOL", null), 0, 100).isEmpty());
    assertTrue(components.listSearchPage(repositoryId, RepositoryFormat.MAVEN2,
            ComponentSearchFilter.exact(null, null, "1.0 "), 0, 100).isEmpty());
    assertTrue(components.listSearchPage(repositoryId, RepositoryFormat.NPM,
            ComponentSearchFilter.exact(null, "tool", null), 0, 100).isEmpty());
  }

  @Test
  void componentSearchPageMatchesKeywordWordsAndTrailingWildcardsLikeTheReferenceFilter() {
    long mavenId = createRepository("component-search-keyword", RepositoryFormat.MAVEN2);
    long pypiId = createRepository("component-search-keyword-pypi", RepositoryFormat.PYPI);
    long rawId = createRepository("component-search-keyword-raw", RepositoryFormat.RAW);
    Instant now = Instant.parse("2026-12-01T00:00:00Z");
    String longPrefix = "x".repeat(300);
    List<String[]> maven = List.of(
        new String[] {"com.acme", "acme-widget-lib", "1.0"},
        new String[] {"com.acme", "unrelated", "1.0"},
        new String[] {"com.acme", "Acme-WIDGET-Lib", "2.0"},
        new String[] {"com.acme", "acme-widget-lib-plugin", "1.0"},
        new String[] {"Acme-Widget-Lib", "other", "1.0"},
        new String[] {"org.example", "widget", "1.10"},
        new String[] {"org.acme", "x%y_z", "1.10"},
        new String[] {"org.acme", "xay_z", "1.10"},
        new String[] {"org.acme", "x%yaz", "1.10"},
        new String[] {null, longPrefix + "A", "1.0"},
        new String[] {null, longPrefix + "b", "1.0"},
        new String[] {"com.acme", "acme-widget-lib", "1.1"});
    for (String[] coordinates : maven) {
      stores().components().insert(component(
          mavenId, RepositoryFormat.MAVEN2, coordinates[0], coordinates[1], coordinates[2], Map.of(), now));
    }
    long pypi = stores().components().insert(component(
        pypiId, RepositoryFormat.PYPI, null, "acme-widget-lib", "3.0.0", Map.of(), now));
    stores().components().insert(component(
        pypiId, RepositoryFormat.PYPI, null, "other-package", "3.0.0", Map.of(), now));
    List<Long> raw = new ArrayList<>();
    for (String path : List.of("com/acme/release/widget/0.5.0/widget-0.5.0-linux-x86_64.tar.gz",
        "com/acme/release/widget/maven-metadata.xml", "docs/other/readme.txt")) {
      int slash = path.lastIndexOf('/');
      raw.add(stores().components().insert(component(rawId, RepositoryFormat.RAW,
          "/" + path.substring(0, slash), path, null, Map.of(), now)));
    }
    var keyword = (java.util.function.Function<String, ComponentSearchFilter>) value ->
        new ComponentSearchFilter(null, null, null, new ComponentSearchFilter.KeywordCriterion(value));
    var text = (java.util.function.Function<String, ComponentSearchFilter.TextCriterion>) value ->
        new ComponentSearchFilter.TextCriterion(value, true);

    // An underscore keyword finds the hyphen-named package, as Nexus does through its word index.
    assertEquals(List.of(pypi), searchAll(pypiId, RepositoryFormat.PYPI, keyword.apply("acme_widget_lib")));
    // A raw component is found by any segment of its path.
    assertEquals(raw.subList(0, 2), searchAll(rawId, RepositoryFormat.RAW, keyword.apply("widget*")));
    assertEquals(5, referenceMatches(mavenId, RepositoryFormat.MAVEN2, keyword.apply("acme-widget-lib")));

    // Indexed words hold no underscore here: the MySQL parser keeps it inside a word.
    for (ComponentSearchFilter filter : List.of(
        keyword.apply("acme-widget-lib"),
        keyword.apply("ACME-WIDGET-LIB"),
        keyword.apply("acme_widget_lib"),
        keyword.apply("Acme.Widget"),
        keyword.apply("widget*"),
        keyword.apply("widge"),
        keyword.apply("widge*"),
        keyword.apply("acme-widge*"),
        keyword.apply("plugin"),
        keyword.apply("com"),
        keyword.apply("com*"),
        keyword.apply("c*"),
        keyword.apply("1.10"),
        keyword.apply("1.1*"),
        keyword.apply("com.acme.1"),
        keyword.apply("x86_64"),
        keyword.apply("gz-64"),
        keyword.apply("zz"),
        keyword.apply(longPrefix + "a"),
        keyword.apply("maven2"),
        keyword.apply("missing-word"),
        keyword.apply("---"),
        keyword.apply("_acme__widget_"),
        keyword.apply("acme-\uD840\uDC00"),
        keyword.apply("\u0130stanbul-widget*"),
        new ComponentSearchFilter(null, text.apply("acme-widget"), null, null),
        new ComponentSearchFilter(null, text.apply("Acme"), null, null),
        new ComponentSearchFilter(null, text.apply("x%y_"), null, null),
        new ComponentSearchFilter(null, text.apply(longPrefix), null, null),
        new ComponentSearchFilter(text.apply("com."), null, null, null),
        new ComponentSearchFilter(null, null, text.apply("1.1"), null),
        new ComponentSearchFilter(null, null, ComponentSearchFilter.TextCriterion.exact("1.1"),
            new ComponentSearchFilter.KeywordCriterion("acme-widget-lib")),
        new ComponentSearchFilter(null, null, text.apply("1."),
            new ComponentSearchFilter.KeywordCriterion("widget")),
        new ComponentSearchFilter(text.apply("com."), null, null,
            new ComponentSearchFilter.KeywordCriterion("acme")),
        new ComponentSearchFilter(null, text.apply("acme-"), null,
            new ComponentSearchFilter.KeywordCriterion("1.0")),
        new ComponentSearchFilter(ComponentSearchFilter.TextCriterion.exact("com.acme"), text.apply("Acme"),
            text.apply("2"), new ComponentSearchFilter.KeywordCriterion("com")),
        new ComponentSearchFilter(text.apply("com."), ComponentSearchFilter.TextCriterion.exact("acme-widget-lib"),
            null, new ComponentSearchFilter.KeywordCriterion("1.1")),
        new ComponentSearchFilter(null, null, ComponentSearchFilter.TextCriterion.exact("1.10"),
            new ComponentSearchFilter.KeywordCriterion("org")),
        // No indexed word and no name criterion: MySQL walks the documents with the version applied.
        new ComponentSearchFilter(null, null, ComponentSearchFilter.TextCriterion.exact("1.10"),
            new ComponentSearchFilter.KeywordCriterion("com")),
        new ComponentSearchFilter(null, null, text.apply("1.1"),
            new ComponentSearchFilter.KeywordCriterion("c*")))) {
      assertSearchPagesMatchReference(mavenId, RepositoryFormat.MAVEN2, filter);
      assertSearchPagesMatchReference(pypiId, RepositoryFormat.PYPI, filter);
      assertSearchPagesMatchReference(rawId, RepositoryFormat.RAW, filter);
    }
  }

  /** The repository listing and the filtered search must select the same components for a name. */
  @Test
  void assetListingByComponentNameIsCaseSensitiveInAssetIdOrder() {
    long repositoryId = createRepository("asset-listing-name-case", RepositoryFormat.MAVEN2);
    Instant now = Instant.parse("2026-12-01T00:00:00Z");
    Map<String, List<Long>> stored = new java.util.HashMap<>();
    Map<String, Long> components = new java.util.HashMap<>();
    for (String name : List.of("tool", "Tool", "toolbox", "tool ")) {
      components.put(name, stores().components().insert(component(
          repositoryId, RepositoryFormat.MAVEN2, "com.acme", name, "1.0", Map.of(), now)));
    }
    for (int index = 0; index < 3; index++) {
      for (String name : List.of("tool", "Tool", "toolbox", "tool ")) {
        String path = "com/acme/" + name + "/1.0/" + index + ".jar";
        stored.computeIfAbsent(name, ignored -> new ArrayList<>()).add(stores().assets().insertAsset(
            new AssetRecord(null, repositoryId, components.get(name), null, RepositoryFormat.MAVEN2, path,
                PersistenceHashes.pathHash(path), index + ".jar", "ARTIFACT", "application/java-archive", 1L,
                null, now, Map.of())));
      }
    }

    for (String name : List.of("tool", "Tool")) {
      assertEquals(stored.get(name), stores().assets()
          .listAssetWithBlobPageByComponentName(repositoryId, name, 0, 51).stream()
          .map(row -> row.asset().id()).toList());
      assertEquals(stored.get(name).subList(1, 2), stores().assets()
          .listAssetWithBlobPageByComponentName(repositoryId, name, stored.get(name).getFirst(), 1).stream()
          .map(row -> row.asset().id()).toList());
      // The same request with a format goes through the component search.
      assertEquals(List.of(components.get(name)), searchAll(repositoryId, RepositoryFormat.MAVEN2,
          ComponentSearchFilter.exact(null, name, null)));
    }
    assertTrue(stores().assets().listAssetWithBlobPageByComponentName(repositoryId, "TOOL", 0, 51).isEmpty());
  }

  @Test
  void assetPageByComponentsResumesInsideAComponentAndReadsOnlyThePage() {
    long repositoryId = createRepository("asset-page-by-components", RepositoryFormat.MAVEN2);
    Instant now = Instant.parse("2026-12-01T00:00:00Z");
    List<Long> componentIds = new ArrayList<>();
    for (int index = 0; index < 22; index++) {
      componentIds.add(stores().components().insert(component(
          repositoryId, RepositoryFormat.MAVEN2, "com.acme", "tool" + index, "1.0-SNAPSHOT", Map.of(), now)));
    }
    long unrelated = componentIds.removeLast();
    long large = componentIds.getFirst();
    Map<Long, List<Long>> stored = new java.util.TreeMap<>();
    java.util.function.LongConsumer insert = componentId -> {
      String path = "com/acme/" + componentId + "/" + stored.getOrDefault(componentId, List.of()).size() + ".jar";
      stored.computeIfAbsent(componentId, ignored -> new ArrayList<>())
          .add(stores().assets().insertAsset(new AssetRecord(
              null, repositoryId, componentId, null, RepositoryFormat.MAVEN2, path,
              PersistenceHashes.pathHash(path), "tool.jar", "ARTIFACT", "application/java-archive", 1L,
              null, now, Map.of())));
    };
    // Asset ids of the components interleave, so ordering by asset id alone would show.
    for (int index = 0; index < 3_000; index++) {
      insert.accept(large);
      insert.accept(unrelated);
      if (index < 40) {
        insert.accept(componentIds.get(1 + index % 20));
      }
    }
    List<Long> expected = componentIds.stream().flatMap(id -> stored.get(id).stream()).toList();

    List<Long> walked = new ArrayList<>();
    List<Long> pending = componentIds;
    long after = 0;
    long loaded = 0;
    while (true) {
      List<AssetRecord> page = stores().assets().listAssetPageByComponents(pending, after, 151);
      loaded += page.size();
      page.stream().limit(150).map(AssetRecord::id).forEach(walked::add);
      if (page.size() <= 150) {
        break;
      }
      AssetRecord last = page.get(149);
      pending = pending.subList(pending.indexOf(last.componentId()), pending.size());
      after = last.id();
    }

    assertEquals(expected, walked);
    assertTrue(loaded <= expected.size() + expected.size() / 150 + 1, "rows loaded: " + loaded);
    assertTrue(stores().assets().listAssetPageByComponents(List.of(), 0, 10).isEmpty());
    List<Long> single = stored.get(componentIds.get(1));
    assertEquals(single, stores().assets().listAssetPageByComponents(List.of(componentIds.get(1)), 0, 51)
        .stream().map(AssetRecord::id).toList());
    assertEquals(single.subList(1, single.size()),
        stores().assets().listAssetPageByComponents(List.of(componentIds.get(1)), single.getFirst(), 51)
            .stream().map(AssetRecord::id).toList());
    // 51 index rows of the large component and the two of each other one, plus a few per-range probes.
    for (long cursor : List.of(0L, stored.get(large).get(1_500), stored.get(large).get(2_900))) {
      long read = assetRowsReadBySearchPage(componentIds, cursor, 51);
      assertTrue(read <= 400, "rows read after " + cursor + ": " + read);
    }
  }

  /**
   * Keyword results of ten coordinates. kkRepo requires every word of the keyword; Nexus 3.70.1
   * requires one of them, so it also returns acme and widget for acme-widget.
   */
  @Test
  void componentSearchKeywordMatchesWholeWordsUnlessItEndsWithAWildcard() {
    long repositoryId = createRepository("component-search-words", RepositoryFormat.MAVEN2);
    Instant now = Instant.parse("2026-12-01T00:00:00Z");
    List<String> names = List.of(
        "Tool", "tool", "toolbox", "acme", "acme-widget", "widget", "go", "alpha", "beta", "gamma");
    for (String name : names) {
      stores().components().insert(component(
          repositoryId, RepositoryFormat.MAVEN2, "com.example", name, "1.0", Map.of(), now));
    }
    Map<String, List<String>> expected = new java.util.LinkedHashMap<>();
    expected.put("tool", List.of("Tool", "tool"));
    expected.put("TOOL", List.of("Tool", "tool"));
    expected.put("tool*", List.of("Tool", "tool", "toolbox"));
    expected.put("acme-widget", List.of("acme-widget"));
    expected.put("acme_widget", List.of("acme-widget"));
    expected.put("acme-widge", List.of());
    expected.put("acme", List.of("acme", "acme-widget"));
    expected.put("go", List.of("go"));
    expected.put("g*", List.of("go", "gamma"));
    expected.put("1.0", names);
    expected.put("go-1.0", List.of("go"));
    expected.put("1.2", List.of());
    expected.put("com", names);
    expected.put("of", List.of());
    expected.forEach((keyword, matches) -> assertEquals(matches,
        stores().components().listSearchPage(repositoryId, RepositoryFormat.MAVEN2,
                new ComponentSearchFilter(null, null, null, new ComponentSearchFilter.KeywordCriterion(keyword)),
                0, 100, 1_000).components().stream()
            .map(ComponentRecord::name).toList(),
        keyword));
  }

  private List<Long> searchAll(long repositoryId, RepositoryFormat format, ComponentSearchFilter filter) {
    return stores().components().listSearchPage(repositoryId, format, filter, 0, 100, 1_000).components().stream()
        .map(ComponentRecord::id)
        .toList();
  }

  private int referenceMatches(long repositoryId, RepositoryFormat format, ComponentSearchFilter filter) {
    return (int) stores().components().listByRepositoryId(repositoryId).stream()
        .filter(component -> component.format() == format)
        .filter(filter::matches)
        .count();
  }

  private interface SearchPages {
    List<ComponentRecord> listSearchPage(
        long repositoryId, RepositoryFormat format, ComponentSearchFilter filter, long after, int maxItems);
  }

  /**
   * Walks the whole repository two components at a time and compares with the reference filter. The
   * smaller document budgets end inside, at the end of and beyond runs of documents without a match.
   */
  private void assertSearchPagesMatchReference(
      long repositoryId, RepositoryFormat format, ComponentSearchFilter filter) {
    assertSearchPagesMatchReference(repositoryId, format, filter, 2, List.of(1, 3, 1_000));
  }

  private void assertSearchPagesMatchReference(
      long repositoryId, RepositoryFormat format, ComponentSearchFilter filter, int maxItems, List<Integer> budgets) {
    List<Long> expected = stores().components().listByRepositoryId(repositoryId).stream()
        .filter(component -> component.format() == format)
        .filter(filter::matches)
        .map(ComponentRecord::id)
        .sorted()
        .toList();
    for (int maxExamined : budgets) {
      List<Long> walked = new ArrayList<>();
      Long after = 0L;
      while (after != null) {
        var page = stores().components().listSearchPage(repositoryId, format, filter, after, maxItems, maxExamined);
        page.components().forEach(component -> walked.add(component.id()));
        assertTrue(page.examined() <= maxExamined, filter + " examined " + page.examined());
        assertTrue(page.components().size() <= maxItems, filter.toString());
        assertTrue(page.resumeAfter() == null || page.resumeAfter() > after, filter.toString());
        after = page.resumeAfter();
      }
      assertEquals(expected, walked, filter + " examining " + maxExamined);
    }
  }

  @Test
  void componentSearchPagesUseRepositoryKeysetAndCoordinateIndexes() {
    long repositoryId = createRepository("component-search-plan", RepositoryFormat.MAVEN2);
    long largerRepositoryId = createRepository("component-search-plan-large", RepositoryFormat.MAVEN2);
    Instant now = Instant.parse("2026-12-01T00:00:00Z");
    // The searched repository is a small share of the table, yet holds 300 components with sparse
    // keyword matches, so a plan that walks it in id order and filters on the name would show.
    // Matches of a word that MySQL does not index, more than one window of its document walk apart.
    for (int index = 0; index < 6_300; index++) {
      if (index % 3_149 == 0) {
        stores().components().insert(component(
            largerRepositoryId, RepositoryFormat.MAVEN2, "com.acme", "go-" + index, "1.0", Map.of(), now));
      }
      stores().components().insert(component(
          index % 21 == 0 ? repositoryId : largerRepositoryId, RepositoryFormat.MAVEN2,
          "com.acme.g" + (index % 7), "lib" + index, "1.0", Map.of(), now));
    }

    verifyComponentSearchPagePlans(repositoryId, "com.acme.g0", "lib42");
    // Exercise both the ordered window and the fallback with interleaved repository ids.
    for (ComponentSearchFilter filter : List.of(
        new ComponentSearchFilter(null, null, null, new ComponentSearchFilter.KeywordCriterion("acme")),
        ComponentSearchFilter.exact("com.acme.g1", null, null),
        ComponentSearchFilter.exact("com.acme.g2", null, "9.9"))) {
      assertSearchPagesMatchReference(largerRepositoryId, RepositoryFormat.MAVEN2, filter, 51, List.of(50_000));
    }
    // "acme" exceeds the MySQL plan threshold. Both search orders must still narrow the
    // same tied timestamps by group, case-sensitive name prefix and version.
    var matching = wholeWords(new ComponentSearchFilter(TextCriterion.exact("com.acme.g1"),
        new TextCriterion("lib62", true), TextCriterion.exact("1.0"), null), "acme");
    assertSearchPagesMatchReference(largerRepositoryId, RepositoryFormat.MAVEN2, matching, 3, List.of(50_000));
    var first = stores().components().searchPageByRepositoryIds(
        List.of(largerRepositoryId), RepositoryFormat.MAVEN2, null, matching, null, 2, Map.of());
    assertEquals(List.of("lib6294", "lib6287"), first.stream().map(row -> row.name()).toList());
    var second = stores().components().searchPageByRepositoryIds(List.of(largerRepositoryId), RepositoryFormat.MAVEN2,
        null, matching, ComponentSearchCursor.after(first.getLast()), 2, Map.of());
    assertEquals(List.of("lib6280", "lib6273"), second.stream().map(row -> row.name()).toList());
    for (var miss : List.of(ComponentSearchFilter.exact("COM.acme.g1", null, null),
        ComponentSearchFilter.exact(null, null, "9.9"))) {
      var filter = wholeWords(miss, "acme");
      assertEquals(List.of(), searchNames(largerRepositoryId, RepositoryFormat.MAVEN2, null, filter));
      assertEquals(List.of(), stores().components().listSearchPage(
          largerRepositoryId, RepositoryFormat.MAVEN2, filter, 0, 51, 50_000).components());
    }
    for (String word : List.of("go", "zz")) {
      var keyword = new ComponentSearchFilter.KeywordCriterion(word);
      for (int maxItems : List.of(1, 51)) {
        assertSearchPagesMatchReference(largerRepositoryId, RepositoryFormat.MAVEN2,
            new ComponentSearchFilter(null, null, null, keyword), maxItems, List.of(2_500, 50_000));
      }
      assertSearchPagesMatchReference(largerRepositoryId, RepositoryFormat.MAVEN2,
          new ComponentSearchFilter(new ComponentSearchFilter.TextCriterion("com.", true), null,
              ComponentSearchFilter.TextCriterion.exact("1.0"), keyword), 51, List.of(2_500, 50_000));
    }
  }

  @Test
  void componentCleanupCursorMatchesIndexedLongFamilyKeys() {
    long repositoryId = createRepository("cleanup-long-keyset-contract", RepositoryFormat.RAW);
    Instant now = Instant.parse("2026-08-01T00:00:00Z");
    String sharedPrefix = "x".repeat(400);
    for (String suffix : List.of("alpha", "beta", "gamma")) {
      String name = sharedPrefix + suffix;
      stores().components().insert(new ComponentRecord(
          null,
          repositoryId,
          RepositoryFormat.RAW,
          "scope",
          name,
          "1",
          "package",
          PersistenceHashes.sha256("cleanup-long-keyset:" + suffix),
          Map.of(),
          now));
    }

    List<ComponentRecord> ordered = stores().components().listCleanupPage(
        repositoryId, null, 10);
    assertEquals(3, ordered.size());
    for (int index = 0; index < ordered.size(); index++) {
      ComponentRecord current = ordered.get(index);
      List<ComponentRecord> resumed = stores().components().listCleanupPage(
          repositoryId,
          new com.github.klboke.kkrepo.persistence.jdbc.api.ComponentDao.CleanupFamilyCursor(
              current.namespace(), current.name(), current.kind()),
          10);
      assertEquals(
          ordered.subList(index + 1, ordered.size()).stream().map(ComponentRecord::id).toList(),
          resumed.stream().map(ComponentRecord::id).toList());
    }
  }

  @Test
  void securityScanPolicyDeletionRemovesOnlyUnusedFamiliesAndFencesRevisions() {
    var scans = stores().securityScanning();
    var first = deletionPolicy("unused-delete");
    var second = inTransaction(() -> scans.createNextPolicyRevision(first.id(), first).orElseThrow());
    var unrelated = deletionPolicy("other-delete");
    assertEquals(SecurityScanDao.PolicyDeletion.STALE_REVISION,
        inTransaction(() -> scans.deletePolicyIfUnused(first.id())));
    assertTrue(scans.findPolicy(first.id()).isPresent());
    assertTrue(scans.findPolicy(second.id()).isPresent());
    assertThrows(IllegalStateException.class, () -> inTransaction(() -> {
      assertEquals(SecurityScanDao.PolicyDeletion.DELETED, scans.deletePolicyIfUnused(second.id()));
      throw new IllegalStateException("audit insert failed");
    }));
    assertTrue(scans.findPolicy(first.id()).isPresent(), "failed outer mutation must restore all revisions");
    assertEquals(SecurityScanDao.PolicyDeletion.DELETED,
        inTransaction(() -> scans.deletePolicyIfUnused(second.id())));
    assertTrue(scans.findPolicy(first.id()).isEmpty());
    assertTrue(scans.findPolicy(second.id()).isEmpty());
    assertTrue(scans.findPolicy(unrelated.id()).isPresent());
    assertEquals(SecurityScanDao.PolicyDeletion.NOT_FOUND,
        inTransaction(() -> scans.deletePolicyIfUnused(second.id())));
    assertTrue(inTransaction(() -> scans.createNextPolicyRevision(second.id(), second)).isEmpty());
    assertTrue(scans.createPolicyIfAbsent(first).isPresent(), "an unused deleted name can be reused");
  }

  @Test
  void securityScanPolicyDeletionProtectsEveryReferenceIncludingOlderRevisions() {
    var scans = stores().securityScanning();
    Instant now = Instant.now();
    var profile = scans.createProfile(new SecurityScanDao.ScanProfile(
        null, "delete-profile", true, "syft", "grype", List.of("vuln"), Map.of(),
        1024, 100, 4096, 1024, 2, 60, OciPlatformPolicy.REQUIRED_SET,
        List.of(), "e".repeat(64), 1, now, now));
    for (String kind : List.of("repository", "asset", "context", "waiver")) {
      var first = deletionPolicy("delete-reference-" + kind);
      var head = inTransaction(() -> scans.createNextPolicyRevision(first.id(), first).orElseThrow());
      long repo = createRepository("delete-reference-" + kind, RepositoryFormat.MAVEN2);
      if (kind.equals("repository")) {
        // A disabled repository still owns its policy binding.
        scans.upsertRepositoryConfig(new SecurityScanDao.RepositoryScanConfig(
            repo, false, profile.id(), true, true, EnforcementMode.AUDIT,
            PolicyAction.ALLOW, PolicyAction.ALLOW, PolicyAction.ALLOW, null,
            first.id(), 1, now, now));
      } else if (kind.equals("waiver")) {
        // Expired waivers still retain their original policy scope.
        scans.createWaiver(new SecurityScanDao.ScanWaiver(null, "GLOBAL", null, null, null,
            "CVE-delete", null, Map.of(), "retained expired waiver", first.id(), 1L,
            "test", "test", now.minusSeconds(1), now, now));
      } else {
        long blobStore = stores().repositories().findById(repo).orElseThrow().blobStoreId();
        long blobId = stores().assets().insertBlob(blob(blobStore, kind, kind));
        String path = "test.jar";
        long asset = stores().assets().insertAsset(new AssetRecord(null, repo, null, blobId,
            RepositoryFormat.MAVEN2, path, PersistenceHashes.pathHash(path), path,
            "ARTIFACT", "application/java-archive", 42L, null, now, Map.of()));
        foldArtifactChanges("delete-reference-" + kind);
        if (kind.equals("asset")) {
          scans.upsertAssetStateIfCurrent(new SecurityScanDao.AssetSecurityState(
              asset, profile.id(), 1, new byte[32], null, ScanState.COMPLETE,
              ScanCompleteness.COMPLETE, true, Severity.UNKNOWN, Map.of(), first.id(), 1L,
              PolicyDecision.ALLOW, "TEST", null, now, 0));
          assertEquals(first.id(), scans.findAssetState(asset, profile.id()).orElseThrow().policyId());
        } else {
          scans.upsertAssetPolicyStateIfCurrent(new SecurityScanDao.AssetPolicyState(
              asset, profile.id(), repo, 1, null, first.id(), 1L, 1,
              PolicyDecision.ALLOW, "TEST", 0, null, null, now, 0));
          assertEquals(first.id(), scans.findAssetPolicyState(asset, profile.id(), repo).orElseThrow().policyId());
        }
      }
      assertEquals(SecurityScanDao.PolicyDeletion.IN_USE,
          inTransaction(() -> scans.deletePolicyIfUnused(head.id())), kind);
      assertTrue(scans.findPolicy(first.id()).isPresent(), kind);
      assertTrue(scans.findPolicy(head.id()).isPresent(), kind);
    }
  }

  @Test
  void securityScanPolicyDeletionSeesAssignmentsCommittedAfterItsSnapshot() throws Exception {
    var scans = stores().securityScanning();
    var policy = deletionPolicy("delete-concurrent-assignment");
    Instant now = Instant.now();
    var profile = scans.createProfile(new SecurityScanDao.ScanProfile(
        null, "delete-concurrent-profile", true, "syft", "grype", List.of("vuln"), Map.of(),
        1024, 100, 4096, 1024, 2, 60, OciPlatformPolicy.REQUIRED_SET,
        List.of(), "f".repeat(64), 1, now, now));
    long repo = createRepository("delete-concurrent-assignment", RepositoryFormat.MAVEN2);
    CountDownLatch assigned = new CountDownLatch(1);
    CountDownLatch snapshot = new CountDownLatch(1);
    try (var executor = Executors.newFixedThreadPool(2)) {
      var writer = executor.submit(() -> inTransaction(() -> {
        var config = scans.upsertRepositoryConfig(new SecurityScanDao.RepositoryScanConfig(
            repo, true, profile.id(), true, true, EnforcementMode.AUDIT,
            PolicyAction.ALLOW, PolicyAction.ALLOW, PolicyAction.ALLOW, null,
            policy.id(), 1, now, now));
        assigned.countDown();
        awaitPolicyDeletionLatch(snapshot);
        return config;
      }));
      assertTrue(assigned.await(10, java.util.concurrent.TimeUnit.SECONDS));
      var deleter = executor.submit(() -> inTransaction(() -> {
        assertTrue(scans.findPolicy(policy.id()).isPresent()); // Establish MySQL RR snapshot.
        snapshot.countDown();
        return scans.deletePolicyIfUnused(policy.id());
      }));
      assertEquals(policy.id(), writer.get(10, java.util.concurrent.TimeUnit.SECONDS).policyId());
      assertEquals(SecurityScanDao.PolicyDeletion.IN_USE,
          deleter.get(10, java.util.concurrent.TimeUnit.SECONDS));
      assertEquals(policy.id(), scans.findRepositoryConfig(repo).orElseThrow().policyId());
    } finally {
      snapshot.countDown();
    }
  }

  @Test
  void securityScanPolicyDeletionRejectsWritersThatLoseTheRace() throws Exception {
    var scans = stores().securityScanning();
    Instant now = Instant.now();
    var profile = scans.createProfile(new SecurityScanDao.ScanProfile(
        null, "delete-first-profile", true, "syft", "grype", List.of("vuln"), Map.of(),
        1024, 100, 4096, 1024, 2, 60, OciPlatformPolicy.REQUIRED_SET,
        List.of(), "a".repeat(64), 1, now, now));
    for (String kind : List.of("repository", "asset", "context", "waiver", "replacement")) {
      var policy = deletionPolicy("delete-first-" + kind);
      long repo = createRepository("delete-first-" + kind, RepositoryFormat.MAVEN2);
      long blobStore = stores().repositories().findById(repo).orElseThrow().blobStoreId();
      long blobId = stores().assets().insertBlob(blob(blobStore, kind, kind));
      String path = "test.jar";
      long asset = stores().assets().insertAsset(new AssetRecord(null, repo, null, blobId,
          RepositoryFormat.MAVEN2, path, PersistenceHashes.pathHash(path), path,
          "ARTIFACT", "application/java-archive", 42L, null, now, Map.of()));
      foldArtifactChanges("delete-first-" + kind);
      var retained = deletionPolicy("retained-" + kind);
      // The repository write exercises UPDATE as well as guarding INSERT paths below.
      scans.upsertRepositoryConfig(new SecurityScanDao.RepositoryScanConfig(
          repo, false, profile.id(), true, true, EnforcementMode.AUDIT,
          PolicyAction.ALLOW, PolicyAction.ALLOW, PolicyAction.ALLOW, null,
          retained.id(), 1, now, now));
      Runnable write = switch (kind) {
        case "repository" -> () -> scans.upsertRepositoryConfig(new SecurityScanDao.RepositoryScanConfig(
            repo, true, profile.id(), true, true, EnforcementMode.AUDIT,
            PolicyAction.ALLOW, PolicyAction.ALLOW, PolicyAction.ALLOW, null,
            policy.id(), 2, now, now));
        case "asset" -> () -> scans.upsertAssetStateIfCurrent(new SecurityScanDao.AssetSecurityState(
            asset, profile.id(), 1, new byte[32], null, ScanState.COMPLETE,
            ScanCompleteness.COMPLETE, true, Severity.UNKNOWN, Map.of(), policy.id(), 1L,
            PolicyDecision.ALLOW, "TEST", null, now, 0));
        case "context" -> () -> scans.upsertAssetPolicyStateIfCurrent(new SecurityScanDao.AssetPolicyState(
            asset, profile.id(), repo, 1, null, policy.id(), 1L, 1,
            PolicyDecision.ALLOW, "TEST", 0, null, null, now, 0));
        case "waiver" -> () -> scans.createWaiver(new SecurityScanDao.ScanWaiver(
            null, "GLOBAL", null, null, null, "CVE-delete-first", null, Map.of(),
            "race", policy.id(), 1L, "test", "test", null, now, now));
        default -> () -> scans.replaceRepositoryPolicy(retained.id(), policy.id(), now);
      };
      CountDownLatch deleted = new CountDownLatch(1);
      CountDownLatch attempted = new CountDownLatch(1);
      CountDownLatch commitDeletion = new CountDownLatch(1);
      try (var executor = Executors.newFixedThreadPool(2)) {
        var deleter = executor.submit(() -> inTransaction(() -> {
          var result = scans.deletePolicyIfUnused(policy.id());
          deleted.countDown();
          awaitPolicyDeletionLatch(commitDeletion);
          return result;
        }));
        assertTrue(deleted.await(10, java.util.concurrent.TimeUnit.SECONDS));
        var writer = executor.submit(() -> assertThrows(
            com.github.klboke.kkrepo.persistence.jdbc.api.ScanPolicyReferenceConflictException.class,
            () -> inTransaction(() -> {
              // The same successful validation performed by the management service. This
              // establishes a snapshot before deletion commits on MySQL REPEATABLE READ.
              assertTrue(scans.findPolicy(policy.id()).isPresent());
              attempted.countDown();
              write.run();
              return null;
            })));
        try {
          assertTrue(attempted.await(10, java.util.concurrent.TimeUnit.SECONDS));
          assertThrows(java.util.concurrent.TimeoutException.class,
              () -> writer.get(100, java.util.concurrent.TimeUnit.MILLISECONDS));
        } finally {
          commitDeletion.countDown();
        }
        assertEquals(SecurityScanDao.PolicyDeletion.DELETED,
            deleter.get(10, java.util.concurrent.TimeUnit.SECONDS));
        assertTrue(writer.get(10, java.util.concurrent.TimeUnit.SECONDS).getMessage()
            .contains("no longer exists"), kind);
      } finally {
        commitDeletion.countDown();
      }
      assertTrue(scans.findPolicy(policy.id()).isEmpty(), kind);
      assertEquals(retained.id(), scans.findRepositoryConfig(repo).orElseThrow().policyId(), kind);
      assertTrue(scans.findAssetState(asset, profile.id()).isEmpty(), kind);
      assertTrue(scans.findAssetPolicyState(asset, profile.id(), repo).isEmpty(), kind);
      assertTrue(scans.listWaivers(null, 0, 10).isEmpty(), kind);
    }
  }

  @Test
  void securityScanPolicyDeletionSerializesWithConcurrentRevisions() throws Exception {
    var scans = stores().securityScanning();
    var policy = deletionPolicy("delete-concurrent-revision");
    CountDownLatch revised = new CountDownLatch(1);
    CountDownLatch snapshot = new CountDownLatch(1);
    try (var executor = Executors.newFixedThreadPool(2)) {
      var writer = executor.submit(() -> inTransaction(() -> {
        var next = scans.createNextPolicyRevision(policy.id(), policy).orElseThrow();
        revised.countDown();
        awaitPolicyDeletionLatch(snapshot);
        return next;
      }));
      assertTrue(revised.await(10, java.util.concurrent.TimeUnit.SECONDS));
      var deleter = executor.submit(() -> inTransaction(() -> {
        assertTrue(scans.findPolicy(policy.id()).isPresent());
        snapshot.countDown();
        return scans.deletePolicyIfUnused(policy.id());
      }));
      var next = writer.get(10, java.util.concurrent.TimeUnit.SECONDS);
      assertEquals(SecurityScanDao.PolicyDeletion.STALE_REVISION,
          deleter.get(10, java.util.concurrent.TimeUnit.SECONDS));
      assertTrue(scans.findPolicy(next.id()).isPresent());
      assertEquals(SecurityScanDao.PolicyDeletion.DELETED,
          inTransaction(() -> scans.deletePolicyIfUnused(next.id())));
    } finally {
      snapshot.countDown();
    }
  }

  private SecurityScanDao.ScanPolicy deletionPolicy(String name) {
    Instant now = Instant.now();
    return stores().securityScanning().createPolicy(new SecurityScanDao.ScanPolicy(
        null, name, true, Severity.CRITICAL, false, false, false,
        604800L, List.of(), 1, "contract", now, now));
  }

  private static void awaitPolicyDeletionLatch(CountDownLatch latch) {
    try {
      assertTrue(latch.await(10, java.util.concurrent.TimeUnit.SECONDS));
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(interrupted);
    }
  }

  @Test
  void securityScanningIsIdempotentFencedAndProtectsImmutableDocuments() throws Exception {
    SecurityScanDao scans = stores().securityScanning();
    SecurityScanDao replays = scanReplayDao();
    long repositoryId = createRepository("scan-contract", RepositoryFormat.MAVEN2);
    assertTrue(stores().repositories().findUpdatedAt(repositoryId).isPresent());
    long blobStoreId = stores().repositories().findById(repositoryId).orElseThrow().blobStoreId();
    Instant now = Instant.parse("2026-07-24T12:00:00Z");

    long artifactBlobId = stores().assets().insertBlob(
        blob(blobStoreId, "scan/app-1.0.jar", "scan-artifact"));
    String path = "com/acme/app/1.0/app-1.0.jar";
    long assetId = stores().assets().insertAsset(new AssetRecord(
        null, repositoryId, null, artifactBlobId, RepositoryFormat.MAVEN2, path,
        PersistenceHashes.pathHash(path), "app-1.0.jar", "ARTIFACT",
        "application/java-archive", 42L, null, now, Map.of()));

    assertTrue(
        scans.findCandidate(assetId).isEmpty(),
        "the core asset write path must not update scan-specific tables");
    List<ArtifactChangeDao.ArtifactChange> originalEvents = stores().artifactChanges()
        .listAfter(0, 1000).stream()
        .filter(event -> event.assetId() == assetId)
        .toList();
    assertEquals(1, originalEvents.size());
    assertEquals(ArtifactChangeDao.ChangeKind.CONTENT_CREATED, originalEvents.getFirst().changeKind());

    String artifactChangeCursor = "contract_security_scan_artifact_change";
    assertEquals(1, foldArtifactChanges(artifactChangeCursor));
    SecurityScanDao.ScanCandidate originalCandidate = scans.findCandidate(assetId).orElseThrow();
    assertEquals(1, originalCandidate.contentGeneration());
    assertEquals(0, inTransaction(() -> replays.recordArtifactContentChange(assetId)));
    assertEquals(originalCandidate, scans.findCandidate(assetId).orElseThrow());
    stores().assets().touchAssetLastUpdated(assetId, now.plusSeconds(1));
    stores().assets().updateAssetAttributes(assetId, Map.of("metadataOnly", true));
    Map<String, Object> boundAttributes = Map.of(
        "metadataOnly", true,
        "configuration", "current");
    assertEquals(1, stores().assets().putAssetStringAttributeIfAbsent(
        assetId, "configuration", "current"));
    assertEquals(0, stores().assets().putAssetStringAttributeIfAbsent(
        assetId, "configuration", "stale"));
    assertEquals(
        boundAttributes,
        stores().assets().findAssetById(assetId).orElseThrow().attributes());
    assertEquals(
        1,
        stores().artifactChanges().listAfter(0, 1000).stream()
            .filter(event -> event.assetId() == assetId)
            .count(),
        "metadata-only changes must not emit content-change events");
    assertEquals(0, foldArtifactChanges(artifactChangeCursor));
    assertEquals(
        originalCandidate.contentGeneration(),
        scans.findCandidate(assetId).orElseThrow().contentGeneration(),
        "metadata-only changes must not create a new content generation");

    SecurityScanDao.BackfillPage firstBackfill = inTransaction(
        () -> scans.markRepositoryAssetsForBackfill(repositoryId, 0, 100));
    SecurityScanDao.BackfillPage repeatedBackfill = inTransaction(
        () -> scans.markRepositoryAssetsForBackfill(repositoryId, 0, 100));
    assertEquals(0, firstBackfill.markedAssets());
    assertEquals(0, repeatedBackfill.markedAssets());
    assertEquals(
        1,
        scans.findCandidate(assetId).orElseThrow().contentGeneration(),
        "backfill must be idempotent for an unchanged blob binding");
    assertEquals(
        assetId,
        inTransaction(() -> scans.claimCandidates(10)).getFirst().assetId(),
        "the generated pending projection must expose unqueued content");
    assertTrue(scans.markCandidateEnqueued(assetId, 1));
    assertTrue(
        inTransaction(() -> scans.claimCandidates(10)).isEmpty(),
        "the generated pending projection must hide the acknowledged generation");
    SecurityScanDao.BackfillPage enabledRepositoryBackfill = inTransaction(
        () -> scans.markRepositoryAssetsForBackfill(repositoryId, 0, 100));
    SecurityScanDao.BackfillPage repeatedEnabledRepositoryBackfill = inTransaction(
        () -> scans.markRepositoryAssetsForBackfill(repositoryId, 0, 100));
    assertEquals(1, enabledRepositoryBackfill.markedAssets());
    assertEquals(0, repeatedEnabledRepositoryBackfill.markedAssets());
    assertEquals(
        1,
        scans.findCandidate(assetId).orElseThrow().contentGeneration(),
        "enabling a profile must requeue an unchanged candidate without inventing new content");
    assertEquals(
        assetId,
        inTransaction(() -> scans.claimCandidates(10)).getFirst().assetId(),
        "a repository backfill must expose an acknowledged unchanged candidate again");
    assertTrue(scans.markCandidateEnqueued(assetId, 1));

    SecurityScanDao.ScanProfile profile = scans.createProfile(new SecurityScanDao.ScanProfile(
        null, "contract-profile", true, "syft", "grype", List.of("vuln"), Map.of(),
        1024 * 1024, 1000, 10 * 1024 * 1024, 1024 * 1024, 2, 60,
        OciPlatformPolicy.REQUIRED_SET, List.of("linux/amd64"), "9".repeat(64), 1, now, now));
    SecurityScanDao.ScanPolicy policy = scans.createPolicy(new SecurityScanDao.ScanPolicy(
        null, "contract-policy", true, Severity.HIGH, false, false, true,
        3600L, List.of("linux/amd64"), 1, "contract", now, now));
    assertTrue(scans.createPolicyIfAbsent(new SecurityScanDao.ScanPolicy(
        null, "CONTRACT-POLICY", true, Severity.HIGH, false, false, true,
        3600L, List.of("linux/amd64"), 1, "contract", now, now)).isEmpty(),
        "logical policy names must be unique independent of case");
    List<Boolean> policyCreateResults = invokeConcurrently(List.of(
        () -> inTransaction(() -> scans.createPolicyIfAbsent(new SecurityScanDao.ScanPolicy(
            null, "Concurrent-Create", true, Severity.HIGH, false, false, true,
            3600L, List.of(), 1, "contract", now, now)).isPresent()),
        () -> inTransaction(() -> scans.createPolicyIfAbsent(new SecurityScanDao.ScanPolicy(
            null, "concurrent-create", true, Severity.HIGH, false, false, true,
            3600L, List.of(), 1, "contract", now, now)).isPresent())), 2);
    assertEquals(
        1,
        policyCreateResults.stream().filter(Boolean::booleanValue).count(),
        "concurrent case variants must atomically create one logical policy");
    SecurityScanDao.ScanPolicy concurrentPolicy = scans.createPolicy(
        new SecurityScanDao.ScanPolicy(
            null, "concurrent-policy", true, Severity.HIGH, false, false, true,
            3600L, List.of("linux/amd64"), 1, "contract", now, now));
    SecurityScanDao.ScanPolicy revisionDraft = new SecurityScanDao.ScanPolicy(
        null, "CONCURRENT-POLICY", true, Severity.HIGH, false, false, true,
        3600L, List.of("linux/amd64"), 1, "contract", now, now);
    List<Long> allocatedRevisions = invokeConcurrently(List.of(
        () -> inTransaction(() -> scans.createNextPolicyRevision(
                concurrentPolicy.id(), revisionDraft)
            .map(SecurityScanDao.ScanPolicy::revision)
            .orElse(0L)),
        () -> inTransaction(() -> scans.createNextPolicyRevision(
                concurrentPolicy.id(), revisionDraft)
            .map(SecurityScanDao.ScanPolicy::revision)
            .orElse(0L))), 2);
    assertEquals(
        List.of(0L, 2L),
        allocatedRevisions.stream().sorted().toList(),
        "only one replica may revise the expected immutable policy head");
    long profileId = profile.id();
    long policyId = policy.id();

    long concurrentConfigRepositoryId =
        createRepository("scan-config-concurrent", RepositoryFormat.MAVEN2);
    SecurityScanDao.RepositoryScanConfig firstConcurrentConfig =
        new SecurityScanDao.RepositoryScanConfig(
            concurrentConfigRepositoryId, true, profileId, true, false,
            EnforcementMode.AUDIT, PolicyAction.ALLOW, PolicyAction.BLOCK,
            PolicyAction.ALLOW, 3600L, null, 1, now, now);
    SecurityScanDao.RepositoryScanConfig secondConcurrentConfig =
        new SecurityScanDao.RepositoryScanConfig(
            concurrentConfigRepositoryId, false, profileId, true, false,
            EnforcementMode.ENFORCE, PolicyAction.BLOCK, PolicyAction.ALLOW,
            PolicyAction.BLOCK, 7200L, null, 1, now.plusSeconds(1), now.plusSeconds(1));
    CyclicBarrier concurrentConfigStart = new CyclicBarrier(2);
    List<SecurityScanDao.RepositoryScanConfig> concurrentConfigs = invokeConcurrently(List.of(
        () -> {
          concurrentConfigStart.await();
          return inTransaction(() -> scans.upsertRepositoryConfig(firstConcurrentConfig));
        },
        () -> {
          concurrentConfigStart.await();
          return inTransaction(() -> scans.upsertRepositoryConfig(secondConcurrentConfig));
        }), 2);
    assertTrue(concurrentConfigs.getFirst().enabled());
    assertEquals(EnforcementMode.AUDIT, concurrentConfigs.getFirst().enforcementMode());
    assertFalse(concurrentConfigs.getLast().enabled());
    assertEquals(EnforcementMode.ENFORCE, concurrentConfigs.getLast().enforcementMode());
    assertEquals(
        List.of(1L, 2L),
        concurrentConfigs.stream()
            .map(SecurityScanDao.RepositoryScanConfig::configRevision)
            .sorted()
            .toList(),
        "both concurrent first writes must be applied and receive distinct revisions");

    SecurityScanDao.RepositoryScanConfig config = scans.upsertRepositoryConfig(
        new SecurityScanDao.RepositoryScanConfig(
            repositoryId, true, profileId, true, true, EnforcementMode.AUDIT,
            PolicyAction.ALLOW, PolicyAction.BLOCK, PolicyAction.ALLOW,
            3600L, policyId, 1, now, now));
    assertTrue(config.enabled());
    assertEquals(1, config.configRevision());
    List<SecurityScanDao.DownloadPolicyContext> directPolicyContexts =
        scans.findDownloadPolicyContexts(repositoryId, repositoryId);
    assertEquals(1, directPolicyContexts.size());
    assertEquals(repositoryId, directPolicyContexts.getFirst().config().repositoryId());
    assertEquals(profileId, directPolicyContexts.getFirst().profile().id());
    long proxyPolicyRepositoryId =
        createRepository(
            "scan-policy-proxy", RepositoryFormat.MAVEN2, RepositoryType.PROXY);
    scans.upsertRepositoryConfig(new SecurityScanDao.RepositoryScanConfig(
        proxyPolicyRepositoryId, true, profileId, false, true, EnforcementMode.ENFORCE,
        PolicyAction.BLOCK, PolicyAction.BLOCK, PolicyAction.BLOCK,
        3600L, null, 1, now, now));
    assertEquals(
        List.of(proxyPolicyRepositoryId),
        scans.findDownloadPolicyContexts(proxyPolicyRepositoryId, null).stream()
            .map(context -> context.config().repositoryId())
            .toList(),
        "uncached proxy policy lookup must honor the proxy-content toggle");
    assertEquals(
        List.of(repositoryId),
        scans.findRepositoryConfigs(List.of(repositoryId, repositoryId, Long.MAX_VALUE)).stream()
            .map(SecurityScanDao.RepositoryScanConfig::repositoryId)
            .toList(),
        "repository configuration scope must be deduplicated and relation-backed");

    SecurityScanDao.TaskDraft draft = new SecurityScanDao.TaskDraft(
        repositoryId,
        assetId,
        SubjectKind.ASSET_BLOB,
        "sha256:" + "2".repeat(64),
        1,
        profileId,
        1,
        null,
        ScanStage.CATALOG_AND_MATCH,
        RequestReason.CONTENT_CHANGED,
        0,
        5,
        "contract",
        null,
        null,
        now);
    long taskId = scans.createTask(draft);
    assertEquals(taskId, replays.createTask(draft), "automatic task creation must deduplicate");
    SecurityScanDao.AssetSecurityState initialPendingState =
        scans.findAssetState(assetId, profileId).orElseThrow();
    assertEquals(ScanState.PENDING, initialPendingState.scanState());
    assertEquals(PolicyDecision.ALLOW, initialPendingState.policyDecision());
    assertEquals("SCAN_PENDING", initialPendingState.policyReasonCode());
    assertArrayEquals(
        PersistenceHashes.sha256("sha256:" + "2".repeat(64)),
        initialPendingState.subjectIdentityHash(),
        "task creation must atomically materialize the pending projection");
    assertEquals(
        taskId,
        scans.listTasks(null, null, "scan-contract", 0, 10).getFirst().id(),
        "task search must include repository names");
    assertEquals(
        taskId,
        scans.listTasksByRepositories(
                List.of(repositoryId), null, "scan-contract", 0, 10)
            .getFirst()
            .id(),
        "global task pages must filter a visible repository relation in one query");
    assertTrue(scans.listTasksByRepositories(
        List.of(Long.MAX_VALUE), null, null, 0, 10).isEmpty());
    assertTrue(scans.listTasks(null, null, "missing-task", 0, 10).isEmpty());
    assertEquals(
        Optional.of(now),
        scans.oldestPendingTaskCreatedAt(),
        "the oldest pending task timestamp must be observable");
    assertEquals(
        1,
        scans.metricSummary(100).pendingTasks(),
        "periodic task metrics must use a bounded status projection");

    scans.upsertAssetPolicyStateIfCurrent(new SecurityScanDao.AssetPolicyState(
        assetId,
        profileId,
        repositoryId,
        1,
        null,
        policyId,
        1L,
        config.configRevision(),
        PolicyDecision.ALLOW,
        "SCAN_PENDING",
        0,
        null,
        null,
        now,
        0));
    assertTrue(scans.cancelTask(taskId, now.plusSeconds(1)));
    SecurityScanDao.AssetSecurityState cancelledState =
        scans.findAssetState(assetId, profileId).orElseThrow();
    assertEquals(ScanState.CANCELLED, cancelledState.scanState());
    assertEquals(PolicyDecision.BLOCK_SCAN_FAILED, cancelledState.policyDecision());
    assertEquals("TASK_CANCELLED", cancelledState.policyReasonCode());
    SecurityScanDao.AssetPolicyState cancelledPolicyState =
        scans.findAssetPolicyState(assetId, profileId, repositoryId).orElseThrow();
    assertEquals(PolicyDecision.BLOCK_SCAN_FAILED, cancelledPolicyState.policyDecision());
    assertEquals("TASK_CANCELLED", cancelledPolicyState.policyReasonCode());
    assertTrue(scans.requeueTask(taskId, now.plusSeconds(2), "contract"));
    assertEquals(
        ScanState.PENDING,
        scans.findAssetState(assetId, profileId).orElseThrow().scanState(),
        "retrying a cancelled task must restore pending-action semantics");
    assertEquals(
        PolicyDecision.ALLOW,
        scans.findAssetPolicyState(assetId, profileId, repositoryId)
            .orElseThrow()
            .policyDecision());

    CountDownLatch administrativeLockHeld = new CountDownLatch(1);
    CountDownLatch claimAttemptFinished = new CountDownLatch(1);
    List<Boolean> lockFenceOutcomes = invokeConcurrently(List.of(
        () -> inTransaction(() -> {
          SecurityScanDao.ScanTask locked =
              scans.findTaskForUpdate(taskId).orElseThrow();
          administrativeLockHeld.countDown();
          try {
            assertTrue(claimAttemptFinished.await(
                30, java.util.concurrent.TimeUnit.SECONDS));
          } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(stopped);
          }
          return locked.status() == TaskStatus.PENDING;
        }),
        () -> {
          assertTrue(administrativeLockHeld.await(
              30, java.util.concurrent.TimeUnit.SECONDS));
          try {
            return inTransaction(() -> scans.claimTasks(
                "replica-while-admin-locked",
                now.plusSeconds(2),
                now.plusSeconds(30),
                1).isEmpty());
          } finally {
            claimAttemptFinished.countDown();
          }
        }), 2);
    assertEquals(List.of(true, true), lockFenceOutcomes);

    CountDownLatch projectionCandidateLockHeld = new CountDownLatch(1);
    CountDownLatch releaseProjectionCandidateLock = new CountDownLatch(1);
    CountDownLatch administrativeLookupStarted = new CountDownLatch(1);
    CountDownLatch administrativeLookupReturned = new CountDownLatch(1);
    try (var executor = Executors.newFixedThreadPool(2)) {
      var projection = executor.submit(() -> inTransaction(() -> {
        scans.taskProjectionIsSuperseded(taskId);
        projectionCandidateLockHeld.countDown();
        try {
          assertTrue(releaseProjectionCandidateLock.await(
              30, java.util.concurrent.TimeUnit.SECONDS));
        } catch (InterruptedException stopped) {
          Thread.currentThread().interrupt();
          throw new IllegalStateException(stopped);
        }
        return true;
      }));
      assertTrue(projectionCandidateLockHeld.await(
          30, java.util.concurrent.TimeUnit.SECONDS));
      var administration = executor.submit(() -> {
        administrativeLookupStarted.countDown();
        try {
          return inTransaction(() -> scans.findTaskForUpdate(taskId).isPresent());
        } finally {
          administrativeLookupReturned.countDown();
        }
      });
      assertTrue(administrativeLookupStarted.await(
          30, java.util.concurrent.TimeUnit.SECONDS));
      try {
        assertFalse(
            administrativeLookupReturned.await(
                500, java.util.concurrent.TimeUnit.MILLISECONDS),
            "administrative lookup must wait for the candidate before locking the task");
      } finally {
        releaseProjectionCandidateLock.countDown();
      }
      assertTrue(projection.get(30, java.util.concurrent.TimeUnit.SECONDS));
      assertTrue(administration.get(30, java.util.concurrent.TimeUnit.SECONDS));
    }

    SecurityScanDao.ScanTask firstLease = inTransaction(() -> scans.claimTasks(
        "replica-a", now.plusSeconds(2), now.plusSeconds(30), 1).getFirst());
    assertTrue(inTransaction(() -> scans.claimTasks(
        "replica-b", now.plusSeconds(29), now.plusSeconds(59), 1)).isEmpty());
    SecurityScanDao.ScanTask takeover = inTransaction(() -> scans.claimTasks(
        "replica-b", now.plusSeconds(31), now.plusSeconds(61), 1).getFirst());
    assertNotEquals(firstLease.leaseToken(), takeover.leaseToken());
    assertFalse(scans.heartbeatTask(
        taskId, firstLease.leaseToken(), now.plusSeconds(90), now.plusSeconds(32)));
    assertFalse(scans.completeTask(taskId, firstLease.leaseToken(), now.plusSeconds(32)));
    assertFalse(inTransaction(
        () -> scans.lockCurrentTaskLease(taskId, firstLease.leaseToken())));
    assertTrue(inTransaction(
        () -> scans.lockCurrentTaskLease(taskId, takeover.leaseToken())));

    long cancellationFenceBlobId = stores().assets().insertBlob(
        blob(blobStoreId, "security/cancellation-fence.json", "scan-cancellation-fence"));
    String cancellationKey = "cancel-publication-fence";
    long cancellationTaskId = scans.createTask(new SecurityScanDao.TaskDraft(
        repositoryId,
        assetId,
        SubjectKind.ASSET_BLOB,
        "sha256:" + "2".repeat(64),
        1,
        profileId,
        1,
        null,
        ScanStage.CATALOG_AND_MATCH,
        RequestReason.MANUAL,
        ScanTaskPriorities.MANUAL,
        2,
        "contract",
        cancellationKey,
        cancellationKey,
        now.plusSeconds(2)));
    SecurityScanDao.ScanTask cancellationLease = inTransaction(() ->
        scans.claimTasks(
                "cancellation-fence-replica",
                now.plusSeconds(2),
                now.plusSeconds(62),
                10)
            .stream()
            .filter(task -> task.id() == cancellationTaskId)
            .findFirst()
            .orElseThrow());
    CyclicBarrier cancellationFenceStart = new CyclicBarrier(2);
    List<Boolean> cancellationFenceOutcomes = invokeConcurrently(List.of(
        () -> {
          cancellationFenceStart.await();
          return inTransaction(() -> {
            if (!scans.lockCurrentTaskLease(
                cancellationTaskId, cancellationLease.leaseToken())) {
              return false;
            }
            return stores().blobReferences().retain(
                "security-scan-persisting", cancellationTaskId, cancellationFenceBlobId);
          });
        },
        () -> {
          cancellationFenceStart.await();
          return inTransaction(() -> {
            boolean cancelled =
                scans.cancelTask(cancellationTaskId, now.plusSeconds(3));
            stores().blobReferences().releaseOwner(
                "security-scan-persisting", cancellationTaskId);
            return cancelled;
          });
        }), 2);
    assertTrue(cancellationFenceOutcomes.getLast());
    assertFalse(
        stores().blobReferences().isReferenced(cancellationFenceBlobId),
        "cancellation must either reject a late report owner or remove an earlier publication");
    assertEquals(
        1,
        stores().assets().markBlobDeletedIfUnreferenced(
            cancellationFenceBlobId, "scan-cancellation-fence-cleanup"));
    assertEquals(
        1,
        stores().assets().hardDeleteBlobByIdIfDeleted(cancellationFenceBlobId));

    SecurityScanDao.ScannerSnapshot snapshot = scans.insertSnapshotOrFindExisting(
        new SecurityScanDao.ScannerSnapshot(
            null, "contract-adapter", "v1", "grype", "0.1.0", "fixture-db",
            now.minusSeconds(60), "a".repeat(64), "b".repeat(64), now, true,
            Map.of("catalogEngineVersion", "1.0.0")));
    SecurityScanDao.ScannerSnapshot observedAgain = replays.insertSnapshotOrFindExisting(
        new SecurityScanDao.ScannerSnapshot(
            null, "contract-adapter", "v1", "grype", "0.1.0", "fixture-db",
            now.minusSeconds(30), "a".repeat(64), "b".repeat(64), now.plusSeconds(1), true,
            Map.of("catalogEngineVersion", "1.0.0")));
    assertEquals(snapshot.id(), observedAgain.id());
    assertEquals(now.plusSeconds(1), observedAgain.observedAt());
    SecurityScanDao.ScannerSnapshot staleObservation = scans.insertSnapshotOrFindExisting(
        new SecurityScanDao.ScannerSnapshot(
            null, "contract-adapter", "v1", "grype", "0.1.0", "fixture-db",
            now.minusSeconds(90), "a".repeat(64), "b".repeat(64), now.minusSeconds(1), true,
            Map.of("catalogEngineVersion", "stale")));
    assertEquals(snapshot.id(), staleObservation.id());
    assertEquals(
        now.plusSeconds(1),
        staleObservation.observedAt(),
        "an older replica observation must not move the shared snapshot timestamp backwards");
    assertEquals(
        now.minusSeconds(60),
        staleObservation.vulnerabilityDatabaseUpdatedAt(),
        "database build provenance is immutable for one snapshot fingerprint");
    assertEquals("1.0.0", staleObservation.details().get("catalogEngineVersion"));
    SecurityScanDao.ScannerSnapshot newestDatabase =
        scans.insertSnapshotOrFindExisting(new SecurityScanDao.ScannerSnapshot(
            null, "contract-adapter", "v1", "grype", "0.1.0", "newest-db",
            now.minusSeconds(10), "a".repeat(64), "c".repeat(64), now.plusSeconds(2), true,
            Map.of()));
    SecurityScanDao.ScannerSnapshot laggingReplica =
        scans.insertSnapshotOrFindExisting(new SecurityScanDao.ScannerSnapshot(
            null, "contract-adapter", "v1", "grype", "0.1.0", "lagging-db",
            now.minusSeconds(300), "a".repeat(64), "d".repeat(64), now.plusSeconds(3), true,
            Map.of()));
    assertEquals(
        laggingReplica.id(),
        scans.latestScannerSnapshot().orElseThrow().id(),
        "latest observation still represents scanner health");
    assertEquals(
        newestDatabase.id(),
        scans.latestReadyScannerSnapshot(now.plusSeconds(5)).orElseThrow().id(),
        "a later observation from a lagging replica must not regress the authoritative DB epoch");
    Instant equalDatabaseEpoch = now.minusSeconds(5);
    SecurityScanDao.ScannerSnapshot equalEpochFirst =
        scans.insertSnapshotOrFindExisting(new SecurityScanDao.ScannerSnapshot(
            null, "contract-adapter", "v1", "grype", "0.1.0", "equal-db-first",
            equalDatabaseEpoch, "a".repeat(64), "e".repeat(64), now.plusSeconds(4), true,
            Map.of()));
    SecurityScanDao.ScannerSnapshot equalEpochSecond =
        scans.insertSnapshotOrFindExisting(new SecurityScanDao.ScannerSnapshot(
            null, "contract-adapter", "v1", "grype", "0.2.0", "equal-db-second",
            equalDatabaseEpoch, "a".repeat(64), "f".repeat(64), now.plusSeconds(5), true,
            Map.of()));
    assertTrue(equalEpochSecond.id() > equalEpochFirst.id());
    scans.insertSnapshotOrFindExisting(new SecurityScanDao.ScannerSnapshot(
        null, "contract-adapter", "v1", "grype", "0.1.0", "equal-db-first",
        equalDatabaseEpoch, "a".repeat(64), "e".repeat(64), now.plusSeconds(6), true,
        Map.of()));
    assertEquals(
        equalEpochFirst.id(),
        scans.latestScannerSnapshot().orElseThrow().id(),
        "mutable observation time remains the scanner-health signal");
    assertEquals(
        equalEpochSecond.id(),
        scans.latestReadyScannerSnapshot(now.plusSeconds(7)).orElseThrow().id(),
        "equal database epochs must use the immutable snapshot ID tie-breaker");
    SecurityScanDao.TaskDraft snapshotDraft = new SecurityScanDao.TaskDraft(
        repositoryId,
        assetId,
        SubjectKind.ASSET_BLOB,
        "sha256:" + "2".repeat(64),
        1,
        profileId,
        1,
        snapshot.id(),
        ScanStage.MATCH_ONLY,
        RequestReason.VULNERABILITY_DB_CHANGED,
        25,
        1,
        "contract",
        "snapshot-reactivation",
        "snapshot-reactivation",
        now.plusSeconds(2));
    long snapshotTaskId = scans.createTask(snapshotDraft);
    assertEquals(snapshotTaskId, replays.createTask(snapshotDraft), "a rematch replay must find its task");
    SecurityScanDao.ScanTask snapshotLease = inTransaction(() -> scans.claimTasks(
        "snapshot-replica", now.plusSeconds(2), now.plusSeconds(32), 1).getFirst());
    assertEquals(snapshotTaskId, snapshotLease.id());
    assertTrue(scans.completeTask(
        snapshotTaskId, snapshotLease.leaseToken(), now.plusSeconds(3)));
    assertTrue(scans.reactivateSnapshotTask(
        snapshotTaskId, snapshot.id(), now.plusSeconds(4), "snapshot-reconciler"));
    SecurityScanDao.ScanTask reactivatedSnapshotTask =
        scans.findTask(snapshotTaskId).orElseThrow();
    assertEquals(
        com.github.klboke.kkrepo.security.scan.ScanEnums.TaskStatus.PENDING,
        reactivatedSnapshotTask.status());
    assertEquals(0, reactivatedSnapshotTask.attempts());
    assertFalse(scans.reactivateSnapshotTask(
        snapshotTaskId, snapshot.id() + 1, now.plusSeconds(5), "snapshot-reconciler"));
    SecurityScanDao.ScanTask reactivatedSnapshotLease = inTransaction(() -> scans.claimTasks(
        "snapshot-replica-2", now.plusSeconds(5), now.plusSeconds(35), 1).getFirst());
    assertEquals(snapshotTaskId, reactivatedSnapshotLease.id());
    assertTrue(scans.completeTask(
        snapshotTaskId, reactivatedSnapshotLease.leaseToken(), now.plusSeconds(6)));

    long deletedDocumentBlobId = stores().assets().insertBlob(
        blob(blobStoreId, "security/deleted-sbom.json", "scan-deleted-sbom"));
    assertEquals(
        1,
        stores().assets()
            .markBlobDeletedIfUnreferenced(deletedDocumentBlobId, "gc-race-fixture"));
    assertFalse(
        inTransaction(() ->
            stores()
                .blobReferences()
                .retain("security-scan-persisting", taskId, deletedDocumentBlobId)),
        "a committed soft-delete fence must reject late ownership publication");
    SecurityScanDao.Sbom rejectedSbom = new SecurityScanDao.Sbom(
        null,
        SubjectKind.ASSET_BLOB,
        "sha256:" + "7".repeat(64),
        null,
        "syft",
        "1.0.0",
        "7".repeat(64),
        "8".repeat(64),
        deletedDocumentBlobId,
        "9".repeat(64),
        "CycloneDX",
        "1.6",
        1,
        0,
        true,
        now);
    assertThrows(
        IllegalStateException.class,
        () -> inTransaction(() -> scans.insertSbomOrFindExisting(rejectedSbom)),
        "metadata publication must abort when GC committed the document deletion fence");
    assertTrue(
        scans.findSbomByCatalogFingerprint(rejectedSbom.catalogFingerprint()).isEmpty(),
        "a rejected document must not leave committed metadata pointing at deleted content");
    assertEquals(
        1,
        stores().assets().hardDeleteBlobByIdIfDeleted(deletedDocumentBlobId));
    long recoveredDocumentBlobId = stores().assets().insertBlob(
        blob(blobStoreId, "security/recovered-sbom.json", "scan-recovered-sbom"));
    assertEquals(
        1,
        stores().assets()
            .markBlobDeletedIfUnreferenced(
                recoveredDocumentBlobId, "gc-recovery-fixture"));
    inTransaction(() -> {
      assertTrue(
          stores().assets().restoreDeletedBlobById(recoveredDocumentBlobId).isPresent());
      assertTrue(
          stores().blobReferences().retain(
              "security-scan-persisting", taskId, recoveredDocumentBlobId));
      return null;
    });
    assertEquals(
        0,
        stores().assets()
            .markBlobDeletedIfUnreferenced(
                recoveredDocumentBlobId, "gc-recovery-referenced-fixture"));
    assertEquals(
        1,
        stores().blobReferences().releaseOwner("security-scan-persisting", taskId));
    assertEquals(
        1,
        stores().assets()
            .markBlobDeletedIfUnreferenced(
                recoveredDocumentBlobId, "gc-recovery-cleanup"));
    assertEquals(
        1,
        stores().assets().hardDeleteBlobByIdIfDeleted(recoveredDocumentBlobId));
    long sbomBlobId = stores().assets().insertBlob(
        blob(blobStoreId, "security/sbom.json", "scan-sbom"));
    assertTrue(inTransaction(() ->
        stores().blobReferences().retain("security-scan-persisting", taskId, sbomBlobId)));
    assertEquals(
        0,
        stores().assets().markBlobDeletedIfUnreferenced(sbomBlobId, "gc-race-fixture"),
        "ownership published first must prevent the soft-delete fence");
    long concurrentFenceBlobId = stores().assets().insertBlob(
        blob(blobStoreId, "security/concurrent-sbom.json", "scan-concurrent-sbom"));
    CyclicBarrier concurrentFenceStart = new CyclicBarrier(2);
    List<Boolean> concurrentFenceOutcomes = invokeConcurrently(List.of(
        () -> {
          concurrentFenceStart.await();
          return inTransaction(() -> stores().blobReferences().retain(
              "security-scan-persisting", taskId, concurrentFenceBlobId));
        },
        () -> {
          concurrentFenceStart.await();
          return inTransaction(() -> stores().assets().markBlobDeletedIfUnreferenced(
              concurrentFenceBlobId, "gc-concurrent-race-fixture") == 1);
        }), 2);
    assertEquals(
        1,
        concurrentFenceOutcomes.stream().filter(Boolean::booleanValue).count(),
        "concurrent ownership publication and the GC fence must have exactly one winner");
    if (concurrentFenceOutcomes.getFirst()) {
      assertEquals(
          1,
          stores().blobReferences().release(
              "security-scan-persisting", taskId, concurrentFenceBlobId));
      assertEquals(
          1,
          stores().assets().markBlobDeletedIfUnreferenced(
              concurrentFenceBlobId, "gc-concurrent-cleanup"));
    }
    assertEquals(1, stores().assets().hardDeleteBlobByIdIfDeleted(concurrentFenceBlobId));
    long concurrentReconcileBlobId = stores().assets().insertBlob(
        blob(blobStoreId, "security/reconcile-sbom.json", "scan-reconcile-sbom"));
    CyclicBarrier concurrentReconcileStart = new CyclicBarrier(2);
    List<Boolean> concurrentReconcileOutcomes = invokeConcurrently(List.of(
        () -> {
          concurrentReconcileStart.await();
          return inTransaction(() -> stores().blobReferences().retain(
              "security-scan-persisting", taskId, concurrentReconcileBlobId));
        },
        () -> {
          concurrentReconcileStart.await();
          return inTransaction(() -> stores().assets().markUnreferencedBlobsDeletedAfter(
              concurrentReconcileBlobId - 1,
              1,
              1,
              "gc-concurrent-reconcile-fixture").marked() == 1);
        }), 2);
    assertEquals(
        1,
        concurrentReconcileOutcomes.stream().filter(Boolean::booleanValue).count(),
        "concurrent ownership publication and orphan reconciliation must have one winner");
    if (concurrentReconcileOutcomes.getFirst()) {
      assertEquals(
          1,
          stores().blobReferences().release(
              "security-scan-persisting", taskId, concurrentReconcileBlobId));
      assertEquals(
          1,
          stores().assets().markBlobDeletedIfUnreferenced(
              concurrentReconcileBlobId, "gc-concurrent-reconcile-cleanup"));
    }
    assertEquals(1, stores().assets().hardDeleteBlobByIdIfDeleted(concurrentReconcileBlobId));
    SecurityScanDao.Sbom sbomDraft = new SecurityScanDao.Sbom(
        null, SubjectKind.ASSET_BLOB, "sha256:" + "2".repeat(64), null,
        "syft", "1.0.0", "c".repeat(64), "d".repeat(64), sbomBlobId,
        "e".repeat(64), "CycloneDX", "1.6", 1, 0, true, now);
    List<Long> sbomIds = invokeConcurrently(List.of(
        () -> inTransaction(() -> scans.insertSbomOrFindExisting(sbomDraft).id()),
        () -> inTransaction(() -> scans.insertSbomOrFindExisting(sbomDraft).id())), 2);
    assertEquals(1, new HashSet<>(sbomIds).size());
    long sbomId = sbomIds.getFirst();
    assertEquals(
        1,
        stores().blobReferences().release("security-scan-persisting", taskId, sbomBlobId));
    SecurityScanDao.SbomComponent component = new SecurityScanDao.SbomComponent(
        null, sbomId, "pkg:maven/com.acme/app@1.0", null,
        "pkg:maven/com.acme/app@1.0", null, "library", "com.acme", "app", "1.0",
        "direct", List.of("app.jar"), List.of("Apache-2.0"), Map.of());
    assertEquals(1, inTransaction(() -> scans.insertSbomComponents(sbomId, List.of(component))));
    assertEquals(0, inTransaction(() -> scans.insertSbomComponents(sbomId, List.of(component))));
    long atomicSbomBlobId = stores().assets().insertBlob(
        blob(blobStoreId, "security/atomic-sbom.json", "scan-atomic-sbom"));
    SecurityScanDao.Sbom atomicSbom = new SecurityScanDao.Sbom(
        null, SubjectKind.ASSET_BLOB, "sha256:" + "4".repeat(64), null,
        "syft", "1.0.0", "f".repeat(64), "atomic-" + "f".repeat(57), atomicSbomBlobId,
        "a".repeat(64), "CycloneDX", "1.6", 1, 0, true, now);
    SecurityScanDao.SbomComponent invalidComponent = new SecurityScanDao.SbomComponent(
        null, 0, "pkg:maven/com.acme/invalid@1.0", null,
        "pkg:maven/com.acme/invalid@1.0", null, "library", "com.acme", null, "1.0",
        "direct", List.of(), List.of(), Map.of());
    assertThrows(
        RuntimeException.class,
        () -> inTransaction(() -> scans.publishSbom(atomicSbom, List.of(invalidComponent))),
        "SBOM metadata and its component projection must roll back together");
    assertTrue(scans.findSbomByCatalogFingerprint(atomicSbom.catalogFingerprint()).isEmpty());
    assertEquals(
        1,
        stores().assets().markBlobDeletedIfUnreferenced(
            atomicSbomBlobId, "atomic-sbom-rollback"));
    assertEquals(1, stores().assets().hardDeleteBlobByIdIfDeleted(atomicSbomBlobId));

    long deletedReportBlobId = stores().assets().insertBlob(
        blob(blobStoreId, "security/deleted-report.json", "scan-deleted-report"));
    assertEquals(
        1,
        stores().assets()
            .markBlobDeletedIfUnreferenced(deletedReportBlobId, "gc-report-race-fixture"));
    SecurityScanDao.ScanRun rejectedRun = new SecurityScanDao.ScanRun(
        null,
        taskId,
        sbomId,
        snapshot.id(),
        "6".repeat(64),
        "7".repeat(64),
        ScanState.COMPLETE,
        ScanCompleteness.COMPLETE,
        deletedReportBlobId,
        "8".repeat(64),
        0,
        0,
        0,
        0,
        0,
        0,
        0,
        Severity.UNKNOWN,
        List.of(),
        List.of(),
        now,
        now.plusSeconds(2),
        now.plusSeconds(2));
    assertThrows(
        IllegalStateException.class,
        () -> inTransaction(() -> scans.insertRunOrFindExisting(rejectedRun)),
        "run publication must abort when GC committed the report deletion fence");
    assertTrue(
        scans.findRunByMatchFingerprint(rejectedRun.matchFingerprint()).isEmpty(),
        "a rejected report must not leave committed run metadata");
    assertEquals(
        1,
        stores().assets().hardDeleteBlobByIdIfDeleted(deletedReportBlobId));

    long reportBlobId = stores().assets().insertBlob(
        blob(blobStoreId, "security/report.json", "scan-report"));
    SecurityScanDao.ScanRun runDraft = new SecurityScanDao.ScanRun(
        null, taskId, sbomId, snapshot.id(), "f".repeat(64), "0".repeat(64),
        ScanState.COMPLETE, ScanCompleteness.COMPLETE, reportBlobId, "1".repeat(64),
        1, 1, 0, 1, 0, 0, 0, Severity.HIGH,
        List.of("linux/amd64"), List.of("linux/arm64"),
        now, now.plusSeconds(2), now.plusSeconds(2));
    SecurityScanDao.ScanFinding finding = new SecurityScanDao.ScanFinding(
        null, 0, "GHSA-fixture|pkg:maven/com.acme/app@1.0", null,
        "GHSA-fixture", List.of("CVE-2026-0001"), "fixture",
        "pkg:maven/com.acme/app@1.0", "app", "1.0", List.of("1.1"),
        Severity.HIGH, "fixture", "CVSS:3.1/AV:N", 8.1,
        "<script>fixture</script>", "details", "javascript:alert(1)",
        List.of("app.jar"), "active", now.plusSeconds(2));
    assertThrows(
        IllegalStateException.class,
        () -> inTransaction(() -> replays.publishRun(runDraft, List.of())),
        "a missing detail must roll back the new run and its blob reference");
    assertTrue(scans.findRunByMatchFingerprint(runDraft.matchFingerprint()).isEmpty());

    List<Long> runIds = invokeConcurrently(List.of(
        () -> inTransaction(() -> replays.publishRun(runDraft, List.of(finding)).id()),
        () -> inTransaction(() -> replays.publishRun(runDraft, List.of(finding)).id())), 2);
    assertEquals(1, new HashSet<>(runIds).size());
    long runId = runIds.getFirst();
    var lateFinding = new SecurityScanDao.ScanFinding(
        null, 0, "late-key", null, "late-advisory", List.of(), "fixture", null, "other", "1.0",
        List.of(), Severity.HIGH, "fixture", null, null, null, null, null, List.of(), "active", now);
    var winningRun = inTransaction(() -> replays.publishRun(runDraft, List.of(lateFinding)));
    assertEquals(runId, winningRun.id());
    assertEquals(runId, inTransaction(() -> replays.publishRun(winningRun, List.of())).id());
    var published = scans.listFindings(null, runId, null, 0, 10);
    assertEquals(winningRun.findingCount(), published.size());
    assertEquals(
        List.of(finding.findingKey()),
        published.stream().map(SecurityScanDao.ScanFinding::findingKey).toList(),
        "a losing publisher cannot append different findings to an immutable run");
    assertEquals(List.of("linux/amd64"), scans.findRun(runId).orElseThrow().scannedPlatforms());
    assertEquals(List.of("linux/arm64"), scans.findRun(runId).orElseThrow().missingPlatforms());
    long groupRepositoryId =
        createRepository("scan-contract-group", RepositoryFormat.MAVEN2, RepositoryType.GROUP);
    stores().repositories().addMember(groupRepositoryId, repositoryId, 0);
    inTransaction(() -> {
      scans.associateRun(
          runId, repositoryId, assetId, profileId, 1, now.plusSeconds(2));
      replays.associateRun(
          runId, repositoryId, assetId, profileId, 1, now.plusSeconds(3));
      assertEquals(now.plusSeconds(2),
          scans.listRunSubjects(runId, 0, 0, 10).getFirst().associatedAt());
      scans.associateRun(
          runId, groupRepositoryId, assetId, profileId, 1, now.plusSeconds(2));
      return null;
    });
    assertEquals(
        java.util.stream.Stream.of(repositoryId, groupRepositoryId).sorted().toList(),
        scans.listRepositoryIdsForRun(runId));
    assertEquals(
        runId,
        scans.listRuns(repositoryId, "complete", 0, 10).getFirst().id(),
        "run search must include status and completeness");
    assertEquals(
        runId,
        scans.listRunsByRepositories(
                List.of(repositoryId, groupRepositoryId), "scan-contract-group", 0, 10)
            .getFirst()
            .id(),
        "global run pages must search names inside the visible repository relation");

    assertEquals(0, inTransaction(() -> replays.insertFindings(runId, List.of(finding))),
        "expected duplicate findings must not raise a database error");
    SecurityScanDao.ScanFinding storedFinding =
        scans.listFindings(repositoryId, runId, Severity.HIGH, 0, 10).getFirst();
    assertNull(storedFinding.primaryUrl(), "unsafe finding URLs must not reach the UI projection");
    assertEquals(
        storedFinding.id(),
        inTransaction(() -> scans.findFindingForUpdate(storedFinding.id()).orElseThrow()).id());
    assertEquals(
        storedFinding.id(),
        scans.listFindings(repositoryId, null, null, "ghsa-fixture", 0, 10)
            .getFirst().id(),
        "finding search must include advisory identifiers");
    assertEquals(
        storedFinding.id(),
        scans.listFindingsByRepositories(
                List.of(repositoryId, groupRepositoryId),
                null,
                null,
                "scan-contract-group",
                0,
                10)
            .getFirst()
            .id(),
        "global finding pages must search names inside the visible repository relation");
    assertEquals(
        policyId,
        scans.listPolicies("contract-policy", 0, 10).getFirst().id(),
        "policy search must include policy names");
    SecurityScanDao.ScanWaiver waiver = scans.createWaiver(new SecurityScanDao.ScanWaiver(
        null, "FINDING", repositoryId, assetId, storedFinding.id(), null, null, Map.of(),
        "Accepted until the scheduled upgrade", policyId, 1L, "contract", "contract",
        now.plusSeconds(3600), now.plusSeconds(2), now.plusSeconds(2)));
    assertThrows(
        IllegalArgumentException.class,
        () -> scans.createWaiver(new SecurityScanDao.ScanWaiver(
            null,
            "FINDING",
            repositoryId,
            assetId,
            storedFinding.id(),
            null,
            null,
            Map.of(),
            "r".repeat(SecurityScanDao.MAX_WAIVER_REASON_LENGTH + 1),
            policyId,
            1L,
            "contract",
            "contract",
            now.plusSeconds(3600),
            now.plusSeconds(2),
            now.plusSeconds(2))),
        "persistence must never silently truncate an audit justification");
    assertEquals(
        waiver.id(),
        scans.listWaivers(null, "scheduled upgrade", 0, 10).getFirst().id(),
        "waiver search must include reasons");
    assertEquals(
        waiver.id(),
        scans.listWaivers(null, "com/acme/app", 0, 10).getFirst().id(),
        "waiver search must include artifact paths");
    assertEquals(
        waiver.id(),
        scans.listWaivers(null, "ghsa-fixture", 0, 10).getFirst().id(),
        "waiver search must include exact-finding advisories");
    assertEquals(
        waiver.id(),
        scans.listActiveWaivers(
                repositoryId, assetId, now.plusSeconds(3), 0, 10)
            .getFirst()
            .id(),
        "active waiver lookup must cover repository-and-asset scoped rows");
    assertEquals(
        waiver.id(),
        scans.listWaiversForFindings(
                List.of(storedFinding.id()),
                List.of(runId),
                List.of(storedFinding.advisoryId(), "CVE-2026-0001"),
                List.of(storedFinding.packageUrl(), storedFinding.packageName()),
                0,
                10)
            .getFirst()
            .id(),
        "finding pages must query only waivers matching their finding and subject keys");
    assertTrue(scans.listWaiversForFindings(
        List.of(storedFinding.id()),
        List.of(runId),
        List.of(storedFinding.advisoryId()),
        List.of(storedFinding.packageUrl()),
        waiver.id(),
        10).isEmpty(), "finding waiver keyset cursor must exclude earlier rows");
    assertTrue(scans.listWaiversForFindings(
        List.of(storedFinding.id()),
        List.of(runId + 1),
        List.of(storedFinding.advisoryId()),
        List.of(storedFinding.packageUrl()),
        0,
        10).isEmpty());
    assertTrue(scans.runSubjectExists(runId, repositoryId, assetId));
    var projected = scans.listRunSubjectAssets(runId, 0, 0, 10, false);
    assertEquals(scans.listRunSubjects(runId, 0, 0, 10),
        projected.stream().map(SecurityScanDao.ScanRunSubjectAsset::subject).toList());
    assertTrue(projected.stream().allMatch(row -> row.sourceRepositoryId().equals(repositoryId)));
    var firstProjected = scans.listRunSubjectAssets(runId, 0, 0, 1, false).getFirst();
    assertEquals(projected.subList(1, projected.size()), scans.listRunSubjectAssets(
        runId, firstProjected.subject().repositoryId(), firstProjected.subject().assetId(), 10, false));
    assertEquals(
        List.of(repositoryId, groupRepositoryId),
        scans.listRunSubjects(runId, 0, 0, 10).stream()
            .map(SecurityScanDao.ScanRunSubject::repositoryId)
            .toList());
    assertEquals(
        List.of(repositoryId, groupRepositoryId),
        scans.listCurrentRunSubjects(runId, 0, 0, 10).stream()
            .map(SecurityScanDao.ScanRunSubject::repositoryId)
            .toList());
    assertEquals(
        List.of(repositoryId, groupRepositoryId),
        scans.listCurrentRunSubjects(
                runId, List.of(repositoryId, groupRepositoryId), 0, 0, 10).stream()
            .map(SecurityScanDao.ScanRunSubject::repositoryId)
            .toList());
    assertEquals(
        2,
        scans.countCurrentRunSubjects(runId, List.of(repositoryId, groupRepositoryId)));

    SecurityScanDao.AssetSecurityState storedState = scans.upsertAssetStateIfCurrent(
        new SecurityScanDao.AssetSecurityState(
            assetId, profileId, 1, PersistenceHashes.sha256("sha256:" + "2".repeat(64)),
            runId, ScanState.COMPLETE, ScanCompleteness.COMPLETE, true, Severity.HIGH,
            Map.of("high", 1), policyId, 1L, PolicyDecision.BLOCK_VULNERABILITY,
            "SEVERITY_THRESHOLD", now.plusSeconds(3600), now.plusSeconds(2), 0));
    assertEquals(runId, storedState.latestScanRunId());
    SecurityScanDao.AssetPolicyState policyState = scans.upsertAssetPolicyStateIfCurrent(
        new SecurityScanDao.AssetPolicyState(
            assetId, profileId, repositoryId, 1, runId, policyId, 1L,
            config.configRevision(), PolicyDecision.BLOCK_VULNERABILITY,
            "SEVERITY_THRESHOLD", 0, now.plusSeconds(3600), null,
            now.plusSeconds(2), 0));
    assertEquals(
        PolicyDecision.BLOCK_VULNERABILITY,
        scans.findAssetPolicyState(assetId, profileId, repositoryId)
            .orElseThrow().policyDecision());

    List<SecurityScanDao.DownloadPolicySnapshot> directSnapshots =
        scans.findDownloadPolicySnapshots(assetId, repositoryId);
    assertEquals(1, directSnapshots.size());
    SecurityScanDao.DownloadPolicySnapshot directSnapshot = directSnapshots.getFirst();
    assertEquals(assetId, directSnapshot.assetId());
    assertEquals(repositoryId, directSnapshot.sourceRepositoryId());
    assertEquals(RepositoryFormat.MAVEN2, directSnapshot.format());
    assertEquals(path, directSnapshot.path());
    assertEquals("ARTIFACT", directSnapshot.kind());
    assertEquals("application/java-archive", directSnapshot.contentType());
    assertEquals(42L, directSnapshot.blobSize());
    assertEquals(repositoryId, directSnapshot.config().repositoryId());
    assertEquals(profileId, directSnapshot.profile().id());
    assertEquals(artifactBlobId, directSnapshot.candidate().assetBlobId());
    assertEquals(runId, directSnapshot.assetState().latestScanRunId());
    assertEquals(policyId, directSnapshot.policy().id());
    assertEquals(
        PolicyDecision.BLOCK_VULNERABILITY,
        directSnapshot.policyState().policyDecision());
    assertEquals(
        List.of(assetId),
        scans.findDownloadPolicySnapshots(
                List.of(assetId, assetId), repositoryId).stream()
            .map(SecurityScanDao.DownloadPolicySnapshot::assetId)
            .distinct()
            .toList(),
        "batch policy lookup must deduplicate asset IDs and preserve snapshot semantics");
    assertEquals(1, scans.findDownloadPolicySnapshots(assetId, null).size());
    SecurityScanDao.ScanSummary visibleSummary = scans.summary(List.of(repositoryId));
    assertEquals(1, visibleSummary.completeAssets());
    assertEquals(1, visibleSummary.highFindings());
    assertEquals(
        1,
        scans.metricSummary(100).highRiskFindings(),
        "operational finding counters must include the current authoritative run");
    assertEquals(
        1,
        scans.summary(List.of(repositoryId, groupRepositoryId)).highFindings(),
        "a finding associated with multiple visible repositories must be counted once");
    assertEquals(
        new SecurityScanDao.ScanSummary(0, 0, 0, 0, 0, 0, 0, 0, 0, 0),
        scans.summary(List.of()),
        "an empty permission scope must not query or expose global scan totals");

    scans.upsertRepositoryConfig(
        new SecurityScanDao.RepositoryScanConfig(
            groupRepositoryId, true, profileId, false, true, EnforcementMode.ENFORCE,
            PolicyAction.BLOCK, PolicyAction.BLOCK, PolicyAction.BLOCK,
            3600L, null, 1, now, now));
    assertEquals(
        1,
        scans.findDownloadPolicySnapshots(assetId, groupRepositoryId).size(),
        "a group hosted-content toggle must exclude hosted member assets");
    assertTrue(
        scans.listTasksByRepositories(List.of(groupRepositoryId), null, null, 0, 10).isEmpty(),
        "a group task scope must honor the hosted-content toggle");
    SecurityScanDao.RepositoryScanConfig groupConfig = scans.upsertRepositoryConfig(
        new SecurityScanDao.RepositoryScanConfig(
            groupRepositoryId, true, profileId, true, true, EnforcementMode.ENFORCE,
            PolicyAction.BLOCK, PolicyAction.BLOCK, PolicyAction.BLOCK,
            3600L, null, 1, now, now));
    assertEquals(
        taskId,
        scans.listTasksByRepositories(List.of(groupRepositoryId), null, null, 0, 10)
            .getFirst()
            .id(),
        "group-visible task pages must include work stored against the concrete member source");
    assertEquals(
        1,
        scans.summary(List.of(groupRepositoryId)).runningTasks(),
        "group-only overview metrics must use the same member task scope as task pages");
    List<SecurityScanDao.DownloadPolicySnapshot> groupSnapshots =
        scans.findDownloadPolicySnapshots(assetId, groupRepositoryId);
    assertEquals(2, groupSnapshots.size());
    assertEquals(
        List.of(repositoryId, groupRepositoryId),
        scans.findDownloadPolicyContexts(repositoryId, groupRepositoryId).stream()
            .map(context -> context.config().repositoryId())
            .toList(),
        "uncached policy lookup must include only configurations on the entry-to-source path");
    SecurityScanDao.DownloadPolicySnapshot sourceContext = groupSnapshots.stream()
        .filter(row -> row.config().repositoryId() == repositoryId)
        .findFirst()
        .orElseThrow();
    SecurityScanDao.DownloadPolicySnapshot groupContext = groupSnapshots.stream()
        .filter(row -> row.config().repositoryId() == groupRepositoryId)
        .findFirst()
        .orElseThrow();
    assertEquals(policyId, sourceContext.policy().id());
    assertEquals(groupConfig.configRevision(), groupContext.config().configRevision());
    assertEquals(profileId, groupContext.profile().id());
    assertEquals(runId, groupContext.assetState().latestScanRunId());
    assertNull(groupContext.policy());
    assertNull(groupContext.policyState());
    scans.upsertAssetPolicyStateIfCurrent(
        new SecurityScanDao.AssetPolicyState(
            assetId,
            profileId,
            repositoryId,
            1,
            runId,
            policyId,
            1L,
            config.configRevision(),
            PolicyDecision.ALLOW,
            "SOURCE_ALLOW",
            0,
            now.plusSeconds(3600),
            null,
            now.plusSeconds(2),
            policyState.version()));
    scans.upsertAssetPolicyStateIfCurrent(
        new SecurityScanDao.AssetPolicyState(
            assetId,
            profileId,
            groupRepositoryId,
            1,
            runId,
            null,
            null,
            groupConfig.configRevision(),
            PolicyDecision.BLOCK_VULNERABILITY,
            "GROUP_BLOCK",
            0,
            now.plusSeconds(3600),
            null,
            now.plusSeconds(2),
            0));
    SecurityScanDao.ScanSummary sourceOnlySummary = scans.summary(List.of(repositoryId));
    assertEquals(1, sourceOnlySummary.completeAssets());
    assertEquals(0, sourceOnlySummary.blockedAssets());
    SecurityScanDao.ScanSummary groupOnlySummary = scans.summary(List.of(groupRepositoryId));
    assertEquals(1, groupOnlySummary.completeAssets());
    assertEquals(1, groupOnlySummary.blockedAssets());
    var sourceAndGroupSummary = scans.summary(List.of(repositoryId, groupRepositoryId));
    assertEquals(1, sourceAndGroupSummary.completeAssets());
    assertEquals(1, sourceAndGroupSummary.blockedAssets(),
        "a blocking context must count even when another visible context for the profile allows");
    assertEquals(
        1,
        groupOnlySummary.highFindings(),
        "group-only visibility must include findings associated with the group policy context");
    scans.upsertRepositoryConfig(new SecurityScanDao.RepositoryScanConfig(
        groupRepositoryId,
        true,
        profileId,
        true,
        true,
        EnforcementMode.ENFORCE,
        PolicyAction.ALLOW,
        PolicyAction.BLOCK,
        PolicyAction.BLOCK,
        3600L,
        null,
        groupConfig.configRevision(),
        now,
        now.plusSeconds(3)));
    assertEquals(
        0,
        scans.summary(List.of(groupRepositoryId)).blockedAssets(),
        "a stale materialized block must not be counted when the current pending action allows");
    scans.upsertRepositoryConfig(new SecurityScanDao.RepositoryScanConfig(
        groupRepositoryId,
        true,
        profileId,
        true,
        true,
        EnforcementMode.ENFORCE,
        PolicyAction.BLOCK,
        PolicyAction.BLOCK,
        PolicyAction.BLOCK,
        3600L,
        null,
        groupConfig.configRevision() + 1,
        now,
        now.plusSeconds(4)));
    assertEquals(
        1,
        scans.summary(List.of(groupRepositoryId)).blockedAssets(),
        "a current blocking pending action must count before a policy row is rematerialized");
    assertEquals(1, scans.summary(List.of(repositoryId, groupRepositoryId)).blockedAssets(),
        "an authoritative allow must not suppress another context's pending action");
    long outerGroupRepositoryId =
        createRepository("scan-contract-outer", RepositoryFormat.MAVEN2, RepositoryType.GROUP);
    stores().repositories().addMember(outerGroupRepositoryId, groupRepositoryId, 0);
    scans.upsertRepositoryConfig(new SecurityScanDao.RepositoryScanConfig(
        outerGroupRepositoryId,
        true,
        profileId,
        true,
        true,
        EnforcementMode.ENFORCE,
        PolicyAction.BLOCK,
        PolicyAction.BLOCK,
        PolicyAction.BLOCK,
        3600L,
        null,
        1,
        now,
        now));
    assertEquals(
        java.util.stream.Stream.of(repositoryId, groupRepositoryId, outerGroupRepositoryId)
            .sorted()
            .toList(),
        scans.findDownloadPolicySnapshots(assetId, outerGroupRepositoryId).stream()
            .map(snapshotRow -> snapshotRow.config().repositoryId())
            .sorted()
            .toList(),
        "nested downloads must enforce every configured group on the actual source-to-entry path");
    long unrelatedGroupRepositoryId =
        createRepository("scan-contract-unrelated", RepositoryFormat.MAVEN2, RepositoryType.GROUP);
    scans.upsertRepositoryConfig(new SecurityScanDao.RepositoryScanConfig(
        unrelatedGroupRepositoryId,
        true,
        profileId,
        true,
        true,
        EnforcementMode.ENFORCE,
        PolicyAction.BLOCK,
        PolicyAction.BLOCK,
        PolicyAction.BLOCK,
        3600L,
        null,
        1,
        now,
        now));
    assertEquals(
        List.of(repositoryId),
        scans.findDownloadPolicySnapshots(assetId, unrelatedGroupRepositoryId).stream()
            .map(snapshotRow -> snapshotRow.config().repositoryId())
            .toList(),
        "an unrelated entry repository must not inject its policy into the download path");
    assertEquals(1, scans.invalidatePolicyStatesForWaiver(waiver));
    assertTrue(scans.findAssetPolicyState(assetId, profileId, repositoryId).isEmpty());
    assertTrue(scans.findAssetPolicyState(assetId, profileId, groupRepositoryId).isPresent());
    assertThrows(
        IllegalStateException.class,
        () -> scans.upsertAssetPolicyStateIfCurrent(policyState),
        "an evaluator that read waivers before their revision changed must be fenced");
    long currentWaiverRevision = scans.waiverRevision().currentRevision();
    SecurityScanDao.AssetPolicyState refreshedPolicyState =
        scans.upsertAssetPolicyStateIfCurrent(new SecurityScanDao.AssetPolicyState(
            policyState.assetId(),
            policyState.profileId(),
            policyState.repositoryId(),
            policyState.contentGeneration(),
            policyState.latestScanRunId(),
            policyState.policyId(),
            policyState.policyRevision(),
            policyState.configRevision(),
            policyState.policyDecision(),
            policyState.policyReasonCode(),
            policyState.waivedFindings(),
            policyState.staleAt(),
            policyState.nextWaiverExpiry(),
            now.plusSeconds(3),
            policyState.version(),
            currentWaiverRevision));
    scans.upsertRepositoryConfig(new SecurityScanDao.RepositoryScanConfig(
        repositoryId,
        true,
        profileId,
        false,
        true,
        EnforcementMode.AUDIT,
        PolicyAction.ALLOW,
        PolicyAction.ALLOW,
        PolicyAction.ALLOW,
        3600L,
        policyId,
        config.configRevision(),
        now,
        now));
    assertEquals(
        assetId,
        scans.listSnapshotRematchCandidates(
                profileId, profile.revision(), snapshot.id() + 1000, 0, 10)
            .getFirst()
            .assetId(),
        "group-only applicable policy state must participate in database rematching");
    SecurityScanDao.RepositoryScanConfig restoredSourceConfig =
        scans.upsertRepositoryConfig(new SecurityScanDao.RepositoryScanConfig(
            repositoryId,
            true,
            profileId,
            true,
            true,
            EnforcementMode.AUDIT,
            PolicyAction.ALLOW,
            PolicyAction.ALLOW,
            PolicyAction.ALLOW,
            3600L,
            policyId,
            config.configRevision(),
            now,
            now));

    SecurityScanDao.AssetSecurityState partialState = scans.upsertAssetStateIfCurrent(
        new SecurityScanDao.AssetSecurityState(
            storedState.assetId(),
            storedState.profileId(),
            storedState.contentGeneration(),
            storedState.subjectIdentityHash(),
            storedState.latestScanRunId(),
            ScanState.PARTIAL,
            ScanCompleteness.PARTIAL,
            false,
            storedState.maxSeverity(),
            storedState.findingCounts(),
            storedState.policyId(),
            storedState.policyRevision(),
            storedState.policyDecision(),
            storedState.policyReasonCode(),
            storedState.staleAt(),
            now.plusSeconds(3),
            storedState.version()));
    Instant partialPolicyStaleAt =
        Instant.ofEpochMilli(Instant.now().plusSeconds(3600).toEpochMilli());
    SecurityScanDao.AssetPolicyState partialSourcePolicyState =
        scans.upsertAssetPolicyStateIfCurrent(new SecurityScanDao.AssetPolicyState(
            refreshedPolicyState.assetId(),
            refreshedPolicyState.profileId(),
            refreshedPolicyState.repositoryId(),
            refreshedPolicyState.contentGeneration(),
            refreshedPolicyState.latestScanRunId(),
            refreshedPolicyState.policyId(),
            refreshedPolicyState.policyRevision(),
            restoredSourceConfig.configRevision(),
            PolicyDecision.BLOCK_VULNERABILITY,
            "PARTIAL_SOURCE_BLOCK",
            refreshedPolicyState.waivedFindings(),
            partialPolicyStaleAt,
            refreshedPolicyState.nextWaiverExpiry(),
            now.plusSeconds(3),
            refreshedPolicyState.version(),
            currentWaiverRevision));
    SecurityScanDao.RepositoryScanConfig currentGroupConfig =
        scans.findRepositoryConfig(groupRepositoryId).orElseThrow();
    SecurityScanDao.AssetPolicyState currentGroupPolicyState =
        scans.findAssetPolicyState(assetId, profileId, groupRepositoryId).orElseThrow();
    scans.upsertAssetPolicyStateIfCurrent(new SecurityScanDao.AssetPolicyState(
        currentGroupPolicyState.assetId(),
        currentGroupPolicyState.profileId(),
        currentGroupPolicyState.repositoryId(),
        currentGroupPolicyState.contentGeneration(),
        currentGroupPolicyState.latestScanRunId(),
        currentGroupPolicyState.policyId(),
        currentGroupPolicyState.policyRevision(),
        currentGroupConfig.configRevision(),
        PolicyDecision.ALLOW,
        "PARTIAL_GROUP_ALLOW",
        currentGroupPolicyState.waivedFindings(),
        partialPolicyStaleAt,
        currentGroupPolicyState.nextWaiverExpiry(),
        now.plusSeconds(3),
        currentGroupPolicyState.version(),
        currentWaiverRevision));
    SecurityScanDao.ScanSummary partialSourceSummary = scans.summary(List.of(repositoryId));
    assertEquals(1, partialSourceSummary.partialAssets());
    assertEquals(
        1,
        partialSourceSummary.blockedAssets(),
        "a partial scan must count its authoritative vulnerability block when partial is allowed");
    assertEquals(
        0,
        scans.summary(List.of(groupRepositoryId)).blockedAssets(),
        "a partial scan must count its authoritative allow when the partial fallback blocks");

    assertTrue(scans.listPolicyEvaluationTargets(
        repositoryId, repositoryId, profileId, restoredSourceConfig.configRevision(),
        policyId, 1L, 0, now.plusSeconds(3), 10).isEmpty());
    SecurityScanDao.PolicyEvaluationTarget ageExpired =
        scans.listPolicyEvaluationTargets(
                repositoryId,
                repositoryId,
                profileId,
                restoredSourceConfig.configRevision(),
                policyId,
                1L,
                0,
                partialPolicyStaleAt.plusSeconds(1),
                10)
            .getFirst();
    assertEquals(partialPolicyStaleAt, ageExpired.staleAt());
    assertEquals(1, scans.listPolicyEvaluationTargets(
        repositoryId, repositoryId, profileId, restoredSourceConfig.configRevision() + 1,
        policyId, 1L, 0, now.plusSeconds(3), 10).size());
    assertEquals(ScanState.PARTIAL, partialState.scanState());
    assertTrue(scans.completeTask(taskId, takeover.leaseToken(), now.plusSeconds(3)));
    assertTrue(
        scans.oldestPendingTaskCreatedAt().isEmpty(),
        "completed tasks must leave the pending-age gauge");

    assertTrue(stores().blobReferences().isReferenced(sbomBlobId));
    assertTrue(stores().blobReferences().isReferenced(reportBlobId));
    assertEquals(
        0,
        stores().assets().markBlobDeletedIfUnreferenced(sbomBlobId, "contract"),
        "SBOM document blobs remain live while referenced");
    assertEquals(
        0,
        stores().assets().markBlobDeletedIfUnreferenced(reportBlobId, "contract"),
        "raw report blobs remain live while referenced");

    AssetBlobRecord replacement = blob(blobStoreId, "scan/app-2.0.jar", "scan-replacement");
    long replacementBlobId = stores().assets().insertBlob(new AssetBlobRecord(
        replacement.id(), replacement.blobStoreId(), replacement.blobRef(),
        replacement.blobRefHash(), replacement.objectKey(), replacement.objectKeyHash(),
        replacement.sha1(), "4".repeat(64), replacement.md5(), replacement.size(),
        replacement.contentType(), replacement.createdBy(), replacement.createdByIp(),
        replacement.blobCreatedAt(), replacement.blobUpdatedAt(), replacement.attributes()));
    stores().assets().updateAssetBlobBinding(
        assetId, replacementBlobId, "application/java-archive", 42, now.plusSeconds(4));
    assertEquals(
        1,
        scans.findCandidate(assetId).orElseThrow().contentGeneration(),
        "asset writes must not synchronously mutate scan candidates");
    assertTrue(
        scans.listCurrentRunSubjects(runId, 0, 0, 10).isEmpty(),
        "the live asset binding must hide historical findings before projection catches up");
    assertEquals(
        0,
        scans.countCurrentRunSubjects(runId, List.of(repositoryId, groupRepositoryId)),
        "the affected-artifact count must use the live asset binding as its final truth");
    List<ArtifactChangeDao.ArtifactChange> replacementEvents = stores().artifactChanges()
        .listAfter(originalEvents.getFirst().id(), 1000).stream()
        .filter(event -> event.assetId() == assetId)
        .toList();
    assertEquals(1, replacementEvents.size());
    assertEquals(
        ArtifactChangeDao.ChangeKind.CONTENT_REPLACED,
        replacementEvents.getFirst().changeKind());
    assertEquals(artifactBlobId, replacementEvents.getFirst().previousAssetBlobId());
    assertEquals(replacementBlobId, replacementEvents.getFirst().assetBlobId());
    assertEquals(1, foldArtifactChanges(artifactChangeCursor));
    assertEquals(2, scans.findCandidate(assetId).orElseThrow().contentGeneration());
    assertTrue(
        scans.listCurrentRunSubjects(runId, 0, 0, 10).isEmpty(),
        "historical findings must not target an asset after its content generation changes");
    SecurityScanDao.ScanSummary obsoleteGenerationSummary =
        scans.summary(List.of(repositoryId));
    assertEquals(0, obsoleteGenerationSummary.completeAssets());
    assertEquals(0, obsoleteGenerationSummary.partialAssets());
    assertEquals(0, obsoleteGenerationSummary.staleAssets());
    assertEquals(
        0,
        obsoleteGenerationSummary.highFindings(),
        "overview finding counters must exclude obsolete content generations");
    assertEquals(
        0,
        scans.metricSummary(100).partialAssets(),
        "operational state counters must exclude obsolete content generations");
    assertEquals(
        0,
        scans.metricSummary(100).highRiskFindings(),
        "operational finding counters must exclude obsolete content generations");
    SecurityScanDao.AssetSecurityState afterStaleFinalize = scans.upsertAssetStateIfCurrent(
        new SecurityScanDao.AssetSecurityState(
            assetId, profileId, 1, PersistenceHashes.sha256("stale"), runId, ScanState.COMPLETE,
            ScanCompleteness.COMPLETE, true, Severity.UNKNOWN, Map.of(), policyId, 1L,
            PolicyDecision.ALLOW, "STALE_WORKER", null, now.plusSeconds(5), 0));
    assertEquals(
        PolicyDecision.BLOCK_VULNERABILITY,
        afterStaleFinalize.policyDecision(),
        "an old generation cannot overwrite the latest materialized state");
    SecurityScanDao.AssetPolicyState afterStalePolicy = scans.upsertAssetPolicyStateIfCurrent(
        new SecurityScanDao.AssetPolicyState(
            assetId, profileId, repositoryId, 1, runId, policyId, 1L,
            config.configRevision(), PolicyDecision.ALLOW, "STALE_POLICY_WORKER", 0,
            null, null, now.plusSeconds(5), partialSourcePolicyState.version(),
            currentWaiverRevision));
    assertEquals(
        PolicyDecision.BLOCK_VULNERABILITY,
        afterStalePolicy.policyDecision(),
        "an old generation cannot overwrite repository-context policy state");

    SecurityScanDao.ScanPolicy replacementPolicy =
        inTransaction(() -> scans.createNextPolicyRevision(
            policyId,
            new SecurityScanDao.ScanPolicy(
                null, "contract-policy", true, Severity.CRITICAL, true, false, true,
                7200L, List.of("linux/amd64"), 1, "contract", now.plusSeconds(6),
                now.plusSeconds(6))).orElseThrow());
    assertEquals(
        1,
        scans.replaceRepositoryPolicy(
            policyId, replacementPolicy.id(), now.plusSeconds(6)));
    SecurityScanDao.RepositoryScanConfig reboundConfig =
        scans.findRepositoryConfig(repositoryId).orElseThrow();
    assertEquals(replacementPolicy.id(), reboundConfig.policyId());
    assertEquals(
        restoredSourceConfig.configRevision() + 1,
        reboundConfig.configRevision(),
        "switching policy revisions must invalidate materialized repository decisions");
    assertTrue(
        inTransaction(() -> scans.createNextPolicyRevision(
            policyId,
            new SecurityScanDao.ScanPolicy(
                null, "contract-policy", true, Severity.CRITICAL, true, false, true,
                7200L, List.of("linux/amd64"), 1, "contract", now.plusSeconds(7),
                now.plusSeconds(7)))).isEmpty(),
        "a stale policy revision must not publish another immutable head");

    SecurityScanDao.ScanWaiver globalWaiver =
        scans.createWaiver(new SecurityScanDao.ScanWaiver(
            null,
            "GLOBAL",
            null,
            null,
            null,
            "GHSA-fixture",
            null,
            Map.of(),
            "Installation-wide advisory exception",
            null,
            null,
            "contract",
            "contract",
            null,
            now.plusSeconds(7),
            now.plusSeconds(7)));
    assertTrue(scans.findAssetPolicyState(assetId, profileId, repositoryId).isPresent());
    assertEquals(
        0,
        scans.invalidatePolicyStatesForWaiver(globalWaiver),
        "global waiver changes must advance a watermark instead of deleting the state table");
    SecurityScanDao.WaiverRevision globalRevision = scans.waiverRevision();
    assertEquals(currentWaiverRevision + 1, globalRevision.currentRevision());
    assertEquals(globalRevision.currentRevision(), globalRevision.globalInvalidationRevision());
    assertTrue(scans.findAssetPolicyState(assetId, profileId, repositoryId).isPresent());
    assertEquals(
        globalRevision.globalInvalidationRevision(),
        scans.findDownloadPolicySnapshots(assetId, repositoryId)
            .getFirst()
            .requiredWaiverRevision());
  }

  @Test
  void helmProxyLegacyCacheBindingIsFencedByUpgradeAndConfigurationChanges() throws Exception {
    long repositoryId = createRepository(
        "helm-proxy-legacy-fence", RepositoryFormat.HELM, RepositoryType.PROXY);
    RepositoryRecord repository = stores().repositories().findById(repositoryId).orElseThrow();
    long assetId = insertLegacyHelmIndex(repository, "helm-legacy-index");
    assertEquals(1, seedHelmProxyLegacyCacheFence(repositoryId, assetId));

    // A node clock ahead of the database cannot make a genuinely pre-activation row ineligible.
    stores().assets().touchAssetLastUpdated(assetId, Instant.now().plusSeconds(3600));
    assertEquals(1, stores().assets().bindLegacyHelmProxyCacheConfiguration(
        assetId, repositoryId, "helmProxyConfiguration", "initial"));
    assertEquals(0, stores().assets().bindLegacyHelmProxyCacheConfiguration(
        assetId, repositoryId, "helmProxyConfiguration", "concurrent"));

    stores().assets().updateAssetAttributes(assetId, Map.of("remoteUrls", Map.of()));
    assertEquals(1, activateHelmProxyLegacyCacheFence(repositoryId));
    // An old replica's 304 verification touch changes the asset row but not its cached bytes. The
    // pre-activation blob remains eligible for one atomic configuration binding.
    stores().assets().touchAssetLastUpdated(assetId, Instant.EPOCH);
    assertEquals(1, stores().assets().bindLegacyHelmProxyCacheConfiguration(
        assetId, repositoryId, "helmProxyConfiguration", "late-old-replica-304"));

    // A real content generation created after activation must remain fenced even when a lagging
    // old replica supplies an application timestamp from before the upgrade.
    stores().assets().updateAssetAttributes(assetId, Map.of("remoteUrls", Map.of()));
    Thread.sleep(10);
    long postActivationBlobId = stores().assets().insertBlob(
        blob(repository.blobStoreId(), "helm/post-activation-index.yaml", "post-activation"));
    stores().assets().updateAssetBlobBinding(
        assetId, postActivationBlobId, "text/x-yaml", 42L, Instant.EPOCH);
    assertEquals(0, stores().assets().bindLegacyHelmProxyCacheConfiguration(
        assetId, repositoryId, "helmProxyConfiguration", "late-old-replica-content"));

    Instant previousConfigurationTime = stores().repositories().findUpdatedAt(repositoryId)
        .orElseThrow();
    Thread.sleep(10);
    stores().repositories().update(new RepositoryRecord(
        repository.id(),
        repository.name(),
        repository.format(),
        repository.type(),
        repository.recipeName(),
        repository.online(),
        repository.blobStoreId(),
        repository.routingRuleId(),
        "https://changed.example.test/",
        repository.versionPolicy(),
        repository.layoutPolicy(),
        repository.writePolicy(),
        repository.strictContentTypeValidation(),
        repository.attributes()));
    assertTrue(stores().repositories().findUpdatedAt(repositoryId).orElseThrow()
        .isAfter(previousConfigurationTime));
    assertEquals(0, stores().assets().bindLegacyHelmProxyCacheConfiguration(
        assetId, repositoryId, "helmProxyConfiguration", "changed"));
    assertEquals(
        Map.of("remoteUrls", Map.of()),
        stores().assets().findAssetById(assetId).orElseThrow().attributes());

    long preconfiguredRepositoryId = createRepository(
        "helm-proxy-configured-before-upgrade", RepositoryFormat.HELM, RepositoryType.PROXY);
    RepositoryRecord preconfigured = stores().repositories()
        .findById(preconfiguredRepositoryId).orElseThrow();
    Thread.sleep(10);
    stores().repositories().update(new RepositoryRecord(
        preconfigured.id(),
        preconfigured.name(),
        preconfigured.format(),
        preconfigured.type(),
        preconfigured.recipeName(),
        preconfigured.online(),
        preconfigured.blobStoreId(),
        preconfigured.routingRuleId(),
        "https://configured-before-upgrade.example.test/",
        preconfigured.versionPolicy(),
        preconfigured.layoutPolicy(),
        preconfigured.writePolicy(),
        preconfigured.strictContentTypeValidation(),
        preconfigured.attributes()));
    long postConfigurationAssetId = insertLegacyHelmIndex(
        preconfigured, "helm-post-configuration-legacy-index");

    assertEquals(0, seedHelmProxyLegacyCacheFence(
        preconfiguredRepositoryId, postConfigurationAssetId));
    assertEquals(0, stores().assets().bindLegacyHelmProxyCacheConfiguration(
        postConfigurationAssetId,
        preconfiguredRepositoryId,
        "helmProxyConfiguration",
        "stale-pre-upgrade-writer"));
  }

  @Test
  void securityScanningReconcilesWritesThatMissedAnAlreadyAdvancedEventCursor() {
    SecurityScanDao scans = stores().securityScanning();
    long repositoryId =
        createRepository("scan-rolling-upgrade-reconcile", RepositoryFormat.MAVEN2);
    long blobStoreId =
        stores().repositories().findById(repositoryId).orElseThrow().blobStoreId();
    Instant now = Instant.parse("2026-07-24T12:00:00Z");
    long firstBlobId = stores().assets().insertBlob(
        blob(blobStoreId, "scan/reconcile-1.jar", "scan-reconcile-1"));
    String path = "com/acme/reconcile/1.0/reconcile-1.0.jar";
    long assetId = stores().assets().insertAsset(new AssetRecord(
        null,
        repositoryId,
        null,
        firstBlobId,
        RepositoryFormat.MAVEN2,
        path,
        PersistenceHashes.pathHash(path),
        "reconcile-1.0.jar",
        "ARTIFACT",
        "application/java-archive",
        42L,
        null,
        now,
        Map.of()));
    assertEquals(1, scans.recordArtifactContentChange(assetId));
    assertTrue(scans.markCandidateEnqueued(assetId, 1));

    long recentBlobId = stores().assets().insertBlob(
        blob(blobStoreId, "scan/reconcile-2.jar", "scan-reconcile-2"));
    assertEquals(
        1,
        stores().assets().updateAssetBlobBinding(
            assetId,
            recentBlobId,
            "application/java-archive",
            43,
            now.plusSeconds(1)));

    SecurityScanDao.ReconciliationPage recent = inTransaction(
        () -> scans.reconcileArtifactChanges(
            assetId, now, 10, 10));
    assertEquals(1, recent.recentAssets());
    assertEquals(0, recent.scannedAssets());
    assertEquals(1, recent.markedAssets());
    assertEquals(recentBlobId, scans.findCandidate(assetId).orElseThrow().assetBlobId());
    assertEquals(2, scans.findCandidate(assetId).orElseThrow().contentGeneration());
    assertTrue(scans.markCandidateEnqueued(assetId, 2));

    long oldTimestampBlobId = stores().assets().insertBlob(
        blob(blobStoreId, "scan/reconcile-3.jar", "scan-reconcile-3"));
    assertEquals(
        1,
        stores().assets().updateAssetBlobBinding(
            assetId,
            oldTimestampBlobId,
            "application/java-archive",
            44,
            now.minusSeconds(1)));

    SecurityScanDao.ReconciliationPage wrap = inTransaction(
        () -> scans.reconcileArtifactChanges(
            assetId, now, 10, 10));
    assertEquals(0, wrap.markedAssets());
    assertTrue(wrap.wrapped());
    assertEquals(0, wrap.nextAssetId());
    SecurityScanDao.ReconciliationPage cyclic = inTransaction(
        () -> scans.reconcileArtifactChanges(
            wrap.nextAssetId(), now, 10, 10));
    assertEquals(1, cyclic.scannedAssets());
    assertEquals(1, cyclic.markedAssets());
    assertEquals(
        oldTimestampBlobId,
        scans.findCandidate(assetId).orElseThrow().assetBlobId());
    assertEquals(3, scans.findCandidate(assetId).orElseThrow().contentGeneration());
  }

  @Test
  void securityScanningKeepsNewestScannerSnapshotWhenRematchesCompleteOutOfOrder()
      throws Exception {
    SecurityScanDao scans = stores().securityScanning();
    long repositoryId =
        createRepository("scan-snapshot-publication-fence", RepositoryFormat.MAVEN2);
    long blobStoreId =
        stores().repositories().findById(repositoryId).orElseThrow().blobStoreId();
    Instant now = Instant.parse("2026-07-24T12:00:00Z");
    long artifactBlobId = stores().assets().insertBlob(
        blob(blobStoreId, "scan/snapshot-fence.jar", "scan-snapshot-fence-artifact"));
    String path = "com/acme/snapshot-fence/1.0/snapshot-fence-1.0.jar";
    long assetId = stores().assets().insertAsset(new AssetRecord(
        null,
        repositoryId,
        null,
        artifactBlobId,
        RepositoryFormat.MAVEN2,
        path,
        PersistenceHashes.pathHash(path),
        "snapshot-fence-1.0.jar",
        "ARTIFACT",
        "application/java-archive",
        42L,
        null,
        now,
        Map.of()));
    assertEquals(1, scans.recordArtifactContentChange(assetId));

    SecurityScanDao.ScanProfile profile = scans.createProfile(new SecurityScanDao.ScanProfile(
        null,
        "snapshot-publication-fence-profile",
        true,
        "syft",
        "grype",
        List.of("vuln"),
        Map.of(),
        1024 * 1024,
        1000,
        10 * 1024 * 1024,
        1024 * 1024,
        2,
        60,
        OciPlatformPolicy.REQUIRED_SET,
        List.of(),
        "1".repeat(64),
        1,
        now,
        now));
    SecurityScanDao.ScannerSnapshot newerSnapshot =
        scans.insertSnapshotOrFindExisting(new SecurityScanDao.ScannerSnapshot(
            null,
            "contract-adapter",
            "v1",
            "grype",
            "0.1.0",
            "newer-db",
            now.minusSeconds(60),
            "2".repeat(64),
            "4".repeat(64),
            now,
            true,
            Map.of()));
    SecurityScanDao.ScannerSnapshot olderSnapshot =
        scans.insertSnapshotOrFindExisting(new SecurityScanDao.ScannerSnapshot(
            null,
            "contract-adapter",
            "v1",
            "grype",
            "0.1.0",
            "older-db",
            now.minusSeconds(120),
            "2".repeat(64),
            "3".repeat(64),
            now.plusSeconds(1),
            true,
            Map.of()));
    assertTrue(
        olderSnapshot.id() > newerSnapshot.id(),
        "snapshot IDs intentionally run opposite to vulnerability database chronology");
    assertEquals(
        newerSnapshot.id(),
        scans.latestReadyScannerSnapshot(now.plusSeconds(5)).orElseThrow().id());
    long olderTaskId = scans.createTask(new SecurityScanDao.TaskDraft(
        repositoryId,
        assetId,
        SubjectKind.ASSET_BLOB,
        "sha256:" + "5".repeat(64),
        1,
        profile.id(),
        profile.revision(),
        olderSnapshot.id(),
        ScanStage.MATCH_ONLY,
        RequestReason.VULNERABILITY_DB_CHANGED,
        25,
        3,
        "contract",
        "older-snapshot-task",
        "older-snapshot-task",
        now));
    long newerTaskId = scans.createTask(new SecurityScanDao.TaskDraft(
        repositoryId,
        assetId,
        SubjectKind.ASSET_BLOB,
        "sha256:" + "5".repeat(64),
        1,
        profile.id(),
        profile.revision(),
        newerSnapshot.id(),
        ScanStage.MATCH_ONLY,
        RequestReason.VULNERABILITY_DB_CHANGED,
        25,
        3,
        "contract",
        "newer-snapshot-task",
        "newer-snapshot-task",
        now.plusSeconds(1)));
    assertTrue(newerTaskId > olderTaskId);

    scans.upsertAssetStateIfCurrent(new SecurityScanDao.AssetSecurityState(
        assetId,
        profile.id(),
        1,
        PersistenceHashes.sha256("sha256:" + "5".repeat(64)),
        null,
        ScanState.PENDING,
        ScanCompleteness.PARTIAL,
        false,
        Severity.UNKNOWN,
        Map.of(),
        null,
        null,
        PolicyDecision.BLOCK_PENDING,
        "NEWER_TASK_PENDING",
        null,
        now.plusSeconds(1),
        0));
    assertTrue(scans.cancelTask(olderTaskId, now.plusSeconds(1)));
    SecurityScanDao.AssetSecurityState afterOlderPendingCancel =
        scans.findAssetState(assetId, profile.id()).orElseThrow();
    assertEquals(ScanState.PENDING, afterOlderPendingCancel.scanState());
    assertEquals(PolicyDecision.BLOCK_PENDING, afterOlderPendingCancel.policyDecision());
    assertTrue(scans.requeueTask(olderTaskId, now.plusSeconds(1), "contract"));
    SecurityScanDao.AssetSecurityState afterOlderPendingRetry =
        scans.findAssetState(assetId, profile.id()).orElseThrow();
    assertEquals(ScanState.PENDING, afterOlderPendingRetry.scanState());
    assertEquals(PolicyDecision.BLOCK_PENDING, afterOlderPendingRetry.policyDecision());

    long sbomBlobId = stores().assets().insertBlob(
        blob(blobStoreId, "security/snapshot-fence-sbom.json", "snapshot-fence-sbom"));
    SecurityScanDao.Sbom sbom = scans.insertSbomOrFindExisting(new SecurityScanDao.Sbom(
        null,
        SubjectKind.ASSET_BLOB,
        "sha256:" + "5".repeat(64),
        null,
        "syft",
        "1.0.0",
        "6".repeat(64),
        "7".repeat(64),
        sbomBlobId,
        "8".repeat(64),
        "CycloneDX",
        "1.6",
        1,
        0,
        true,
        now));
    long reportBlobId = stores().assets().insertBlob(
        blob(blobStoreId, "security/snapshot-fence-report.json", "snapshot-fence-report"));
    SecurityScanDao.ScanRun olderRun =
        scans.insertRunOrFindExisting(new SecurityScanDao.ScanRun(
            null,
            olderTaskId,
            sbom.id(),
            olderSnapshot.id(),
            "9".repeat(64),
            "a".repeat(64),
            ScanState.COMPLETE,
            ScanCompleteness.COMPLETE,
            reportBlobId,
            "b".repeat(64),
            0,
            0,
            0,
            0,
            0,
            0,
            0,
            Severity.UNKNOWN,
            now,
            now.plusSeconds(2),
            now.plusSeconds(2)));
    SecurityScanDao.ScanRun newerRun =
        scans.insertRunOrFindExisting(new SecurityScanDao.ScanRun(
            null,
            newerTaskId,
            sbom.id(),
            newerSnapshot.id(),
            "9".repeat(64),
            "c".repeat(64),
            ScanState.COMPLETE,
            ScanCompleteness.COMPLETE,
            reportBlobId,
            "b".repeat(64),
            1,
            1,
            1,
            0,
            0,
            0,
            0,
            Severity.CRITICAL,
            now.plusSeconds(1),
            now.plusSeconds(3),
            now.plusSeconds(3)));

    SecurityScanDao.AssetSecurityState olderState =
        new SecurityScanDao.AssetSecurityState(
            assetId,
            profile.id(),
            1,
            PersistenceHashes.sha256("sha256:" + "5".repeat(64)),
            olderRun.id(),
            ScanState.COMPLETE,
            ScanCompleteness.COMPLETE,
            true,
            Severity.UNKNOWN,
            Map.of(),
            null,
            null,
            PolicyDecision.ALLOW,
            "OLDER_SNAPSHOT",
            null,
            now.plusSeconds(2),
            0);
    SecurityScanDao.AssetSecurityState newerState =
        new SecurityScanDao.AssetSecurityState(
            assetId,
            profile.id(),
            1,
            PersistenceHashes.sha256("sha256:" + "5".repeat(64)),
            newerRun.id(),
            ScanState.COMPLETE,
            ScanCompleteness.COMPLETE,
            true,
            Severity.CRITICAL,
            Map.of("critical", 1),
            null,
            null,
            PolicyDecision.BLOCK_VULNERABILITY,
            "NEWER_SNAPSHOT",
            null,
            now.plusSeconds(3),
            0);
    scans.upsertAssetStateIfCurrent(olderState);
    verifyRematchHoldsCandidateUntilCommit(olderState, now.plusSeconds(3));
    CyclicBarrier publicationStart = new CyclicBarrier(2);
    invokeConcurrently(List.of(
        () -> {
          publicationStart.await();
          return inTransaction(() -> scans.upsertAssetStateIfCurrent(olderState));
        },
        () -> {
          publicationStart.await();
          return inTransaction(() -> scans.upsertAssetStateIfCurrent(newerState));
        }), 2);
    SecurityScanDao.AssetSecurityState published =
        scans.findAssetState(assetId, profile.id()).orElseThrow();
    assertEquals(
        newerRun.id(),
        published.latestScanRunId(),
        "an older vulnerability snapshot must not replace a newer rematch result");
    assertEquals(PolicyDecision.BLOCK_VULNERABILITY, published.policyDecision());
    assertFalse(inReadCommittedTransaction(() -> scans.markAssetStateStale(
        assetId, profile.id(), 1, olderRun.id(), now.plusSeconds(4))));
    assertEquals(ScanState.COMPLETE, scans.findAssetState(assetId, profile.id()).orElseThrow().scanState());

    long waiverRevision = scans.waiverRevision().currentRevision();
    SecurityScanDao.AssetPolicyState newerPolicyState =
        scans.upsertAssetPolicyStateIfCurrent(new SecurityScanDao.AssetPolicyState(
            assetId,
            profile.id(),
            repositoryId,
            1,
            newerRun.id(),
            null,
            null,
            1,
            PolicyDecision.BLOCK_VULNERABILITY,
            "NEWER_SNAPSHOT",
            0,
            null,
            null,
            now.plusSeconds(3),
            0,
            waiverRevision));
    SecurityScanDao.AssetPolicyState afterOlderPolicy =
        scans.upsertAssetPolicyStateIfCurrent(new SecurityScanDao.AssetPolicyState(
            assetId,
            profile.id(),
            repositoryId,
            1,
            olderRun.id(),
            null,
            null,
            1,
            PolicyDecision.ALLOW,
            "OLDER_SNAPSHOT",
            0,
            null,
            null,
            now.plusSeconds(4),
            newerPolicyState.version(),
            waiverRevision));
    assertEquals(newerRun.id(), afterOlderPolicy.latestScanRunId());
    assertEquals(PolicyDecision.BLOCK_VULNERABILITY, afterOlderPolicy.policyDecision());

    assertTrue(scans.cancelTask(olderTaskId, now.plusSeconds(5)));
    SecurityScanDao.AssetSecurityState afterHistoricalCancel =
        scans.findAssetState(assetId, profile.id()).orElseThrow();
    assertEquals(newerRun.id(), afterHistoricalCancel.latestScanRunId());
    assertEquals(ScanState.COMPLETE, afterHistoricalCancel.scanState());
    assertEquals(PolicyDecision.BLOCK_VULNERABILITY, afterHistoricalCancel.policyDecision());
    assertEquals(
        PolicyDecision.BLOCK_VULNERABILITY,
        scans.findAssetPolicyState(assetId, profile.id(), repositoryId)
            .orElseThrow()
            .policyDecision());

    assertTrue(scans.requeueTask(olderTaskId, now.plusSeconds(6), "contract"));
    SecurityScanDao.AssetSecurityState afterHistoricalRetry =
        scans.findAssetState(assetId, profile.id()).orElseThrow();
    assertEquals(newerRun.id(), afterHistoricalRetry.latestScanRunId());
    assertEquals(ScanState.COMPLETE, afterHistoricalRetry.scanState());
    assertEquals(PolicyDecision.BLOCK_VULNERABILITY, afterHistoricalRetry.policyDecision());
    assertEquals(
        PolicyDecision.BLOCK_VULNERABILITY,
        scans.findAssetPolicyState(assetId, profile.id(), repositoryId)
            .orElseThrow()
            .policyDecision());

    Instant equalDatabaseEpoch = now.minusSeconds(30);
    SecurityScanDao.ScannerSnapshot equalEpochLower =
        scans.insertSnapshotOrFindExisting(new SecurityScanDao.ScannerSnapshot(
            null,
            "contract-adapter",
            "v1",
            "grype",
            "0.2.0",
            "equal-epoch-lower",
            equalDatabaseEpoch,
            "2".repeat(64),
            "5".repeat(64),
            now.plusSeconds(7),
            true,
            Map.of()));
    SecurityScanDao.ScannerSnapshot equalEpochHigher =
        scans.insertSnapshotOrFindExisting(new SecurityScanDao.ScannerSnapshot(
            null,
            "contract-adapter",
            "v1",
            "grype",
            "0.3.0",
            "equal-epoch-higher",
            equalDatabaseEpoch,
            "2".repeat(64),
            "6".repeat(64),
            now.plusSeconds(8),
            true,
            Map.of()));
    assertTrue(equalEpochHigher.id() > equalEpochLower.id());
    scans.insertSnapshotOrFindExisting(new SecurityScanDao.ScannerSnapshot(
        null,
        "contract-adapter",
        "v1",
        "grype",
        "0.2.0",
        "equal-epoch-lower",
        equalDatabaseEpoch,
        "2".repeat(64),
        "5".repeat(64),
        now.plusSeconds(9),
        true,
        Map.of()));
    assertEquals(
        equalEpochHigher.id(),
        scans.latestReadyScannerSnapshot(now.plusSeconds(10)).orElseThrow().id(),
        "a refreshed observation must not change equal-epoch authority");

    long equalEpochHigherTaskId = scans.createTask(new SecurityScanDao.TaskDraft(
        repositoryId,
        assetId,
        SubjectKind.ASSET_BLOB,
        "sha256:" + "5".repeat(64),
        1,
        profile.id(),
        profile.revision(),
        equalEpochHigher.id(),
        ScanStage.MATCH_ONLY,
        RequestReason.VULNERABILITY_DB_CHANGED,
        25,
        3,
        "contract",
        "equal-epoch-higher-task",
        "equal-epoch-higher-task",
        now.plusSeconds(10)));
    long equalEpochLowerTaskId = scans.createTask(new SecurityScanDao.TaskDraft(
        repositoryId,
        assetId,
        SubjectKind.ASSET_BLOB,
        "sha256:" + "5".repeat(64),
        1,
        profile.id(),
        profile.revision(),
        equalEpochLower.id(),
        ScanStage.MATCH_ONLY,
        RequestReason.VULNERABILITY_DB_CHANGED,
        25,
        3,
        "contract",
        "equal-epoch-lower-task",
        "equal-epoch-lower-task",
        now.plusSeconds(11)));
    assertTrue(
        equalEpochLowerTaskId > equalEpochHigherTaskId,
        "task chronology intentionally opposes the immutable snapshot tie-breaker");

    SecurityScanDao.ScanRun equalEpochHigherRun =
        scans.insertRunOrFindExisting(new SecurityScanDao.ScanRun(
            null,
            equalEpochHigherTaskId,
            sbom.id(),
            equalEpochHigher.id(),
            "9".repeat(64),
            "d".repeat(64),
            ScanState.COMPLETE,
            ScanCompleteness.COMPLETE,
            reportBlobId,
            "b".repeat(64),
            1,
            1,
            1,
            0,
            0,
            0,
            0,
            Severity.CRITICAL,
            now.plusSeconds(10),
            now.plusSeconds(12),
            now.plusSeconds(12)));
    SecurityScanDao.ScanRun equalEpochLowerRun =
        scans.insertRunOrFindExisting(new SecurityScanDao.ScanRun(
            null,
            equalEpochLowerTaskId,
            sbom.id(),
            equalEpochLower.id(),
            "9".repeat(64),
            "e".repeat(64),
            ScanState.COMPLETE,
            ScanCompleteness.COMPLETE,
            reportBlobId,
            "b".repeat(64),
            0,
            0,
            0,
            0,
            0,
            0,
            0,
            Severity.UNKNOWN,
            now.plusSeconds(11),
            now.plusSeconds(13),
            now.plusSeconds(13)));

    SecurityScanDao.AssetSecurityState equalEpochHigherState =
        scans.upsertAssetStateIfCurrent(new SecurityScanDao.AssetSecurityState(
            assetId,
            profile.id(),
            1,
            PersistenceHashes.sha256("sha256:" + "5".repeat(64)),
            equalEpochHigherRun.id(),
            ScanState.COMPLETE,
            ScanCompleteness.COMPLETE,
            true,
            Severity.CRITICAL,
            Map.of("critical", 1),
            null,
            null,
            PolicyDecision.BLOCK_VULNERABILITY,
            "EQUAL_EPOCH_HIGHER",
            null,
            now.plusSeconds(12),
            afterHistoricalRetry.version()));
    assertTrue(
        inTransaction(() -> scans.taskProjectionIsSuperseded(equalEpochLowerTaskId)),
        "the immutable snapshot order must supersede a later task for the lower snapshot");
    SecurityScanDao.AssetSecurityState afterEqualEpochLower =
        scans.upsertAssetStateIfCurrent(new SecurityScanDao.AssetSecurityState(
            assetId,
            profile.id(),
            1,
            PersistenceHashes.sha256("sha256:" + "5".repeat(64)),
            equalEpochLowerRun.id(),
            ScanState.COMPLETE,
            ScanCompleteness.COMPLETE,
            true,
            Severity.UNKNOWN,
            Map.of(),
            null,
            null,
            PolicyDecision.ALLOW,
            "EQUAL_EPOCH_LOWER",
            null,
            now.plusSeconds(13),
            equalEpochHigherState.version()));
    assertEquals(equalEpochHigherRun.id(), afterEqualEpochLower.latestScanRunId());
    assertEquals(
        PolicyDecision.BLOCK_VULNERABILITY,
        afterEqualEpochLower.policyDecision());

    SecurityScanDao.AssetPolicyState equalEpochHigherPolicy =
        scans.upsertAssetPolicyStateIfCurrent(new SecurityScanDao.AssetPolicyState(
            assetId,
            profile.id(),
            repositoryId,
            1,
            equalEpochHigherRun.id(),
            null,
            null,
            1,
            PolicyDecision.BLOCK_VULNERABILITY,
            "EQUAL_EPOCH_HIGHER",
            0,
            null,
            null,
            now.plusSeconds(12),
            afterOlderPolicy.version(),
            waiverRevision));
    SecurityScanDao.AssetPolicyState afterEqualEpochLowerPolicy =
        scans.upsertAssetPolicyStateIfCurrent(new SecurityScanDao.AssetPolicyState(
            assetId,
            profile.id(),
            repositoryId,
            1,
            equalEpochLowerRun.id(),
            null,
            null,
            1,
            PolicyDecision.ALLOW,
            "EQUAL_EPOCH_LOWER",
            0,
            null,
            null,
            now.plusSeconds(13),
            equalEpochHigherPolicy.version(),
            waiverRevision));
    assertEquals(
        equalEpochHigherRun.id(),
        afterEqualEpochLowerPolicy.latestScanRunId());
    assertEquals(
        PolicyDecision.BLOCK_VULNERABILITY,
        afterEqualEpochLowerPolicy.policyDecision());
  }

  private void verifyRematchHoldsCandidateUntilCommit(
      SecurityScanDao.AssetSecurityState observed, Instant now) {
    SecurityScanDao scans = stores().securityScanning();
    assertEquals(observed.assetId(),
        inReadCommittedTransaction(() -> scans.claimCandidates(1).getFirst().assetId()));
    inReadCommittedTransaction(() -> {
      assertTrue(scans.markAssetStateStale(observed.assetId(), observed.profileId(),
          observed.contentGeneration(), observed.latestScanRunId(), now));
      // Between marking STALE and creating the task, a second connection must skip this
      // candidate. Otherwise a publisher could hold it while waiting for our state row.
      var claimed = CompletableFuture.supplyAsync(
          () -> inReadCommittedTransaction(() -> scans.claimCandidates(1)))
          .orTimeout(10, java.util.concurrent.TimeUnit.SECONDS).join();
      assertTrue(claimed.isEmpty());
      return null;
    });
    assertEquals(observed.assetId(),
        inReadCommittedTransaction(() -> scans.claimCandidates(1).getFirst().assetId()));
  }

  @Test
  void securityScanningRequeuesAFirstObservationFailureExactlyOnce() {
    SecurityScanDao scans = stores().securityScanning();
    long repositoryId =
        createRepository("scan-observation-recovery", RepositoryFormat.MAVEN2);
    long blobStoreId =
        stores().repositories().findById(repositoryId).orElseThrow().blobStoreId();
    Instant now = Instant.parse("2026-07-24T12:00:00Z");
    long artifactBlobId = stores().assets().insertBlob(
        blob(blobStoreId, "scan/observation-recovery.jar", "scan-observation-recovery"));
    String path = "com/acme/recovery/1.0/recovery-1.0.jar";
    long assetId = stores().assets().insertAsset(new AssetRecord(
        null,
        repositoryId,
        null,
        artifactBlobId,
        RepositoryFormat.MAVEN2,
        path,
        PersistenceHashes.pathHash(path),
        "recovery-1.0.jar",
        "ARTIFACT",
        "application/java-archive",
        42L,
        null,
        now,
        Map.of()));
    assertEquals(1, scans.recordArtifactContentChange(assetId));
    assertTrue(scans.markCandidateEnqueued(assetId, 1));

    SecurityScanDao.ScanProfile profile = scans.createProfile(new SecurityScanDao.ScanProfile(
        null,
        "observation-recovery-profile",
        true,
        "syft",
        "grype",
        List.of("vuln"),
        Map.of(),
        1024 * 1024,
        1000,
        10 * 1024 * 1024,
        1024 * 1024,
        2,
        60,
        OciPlatformPolicy.REQUIRED_SET,
        List.of(),
        "8".repeat(64),
        1,
        now,
        now));
    SecurityScanDao.RepositoryScanConfig config =
        scans.upsertRepositoryConfig(new SecurityScanDao.RepositoryScanConfig(
            repositoryId,
            true,
            profile.id(),
            true,
            true,
            EnforcementMode.AUDIT,
            PolicyAction.ALLOW,
            PolicyAction.ALLOW,
            PolicyAction.ALLOW,
            null,
            null,
            1,
            now,
            now));
    scans.upsertAssetStateIfCurrent(new SecurityScanDao.AssetSecurityState(
        assetId,
        profile.id(),
        1,
        PersistenceHashes.sha256("sha256:" + "a".repeat(64)),
        null,
        ScanState.FAILED,
        ScanCompleteness.UNKNOWN,
        false,
        Severity.UNKNOWN,
        Map.of(),
        null,
        null,
        PolicyDecision.ALLOW,
        SCANNER_OBSERVATION_UNAVAILABLE,
        null,
        now,
        0));
    scans.upsertAssetPolicyStateIfCurrent(new SecurityScanDao.AssetPolicyState(
        assetId,
        profile.id(),
        repositoryId,
        1,
        null,
        null,
        null,
        config.configRevision(),
        PolicyDecision.ALLOW,
        SCANNER_OBSERVATION_UNAVAILABLE,
        0,
        null,
        null,
        now,
        0,
        scans.waiverRevision().currentRevision()));

    assertEquals(
        assetId,
        scans.listSnapshotRematchCandidates(profile.id(), profile.revision(), 99L, 0, 10)
            .getFirst()
            .assetId());
    assertTrue(scans.requeueCandidateAfterObservationFailure(
        assetId, profile.id(), 1, now.plusSeconds(1)));
    assertEquals(
        assetId,
        inTransaction(() -> scans.claimCandidates(10)).getFirst().assetId());
    assertFalse(scans.requeueCandidateAfterObservationFailure(
        assetId, profile.id(), 1, now.plusSeconds(2)));
  }

  @Test
  void securityScanningBatchesFindingsAtomicallyAndReplaysMixedKeys() {
    var scans = scanReplayDao();
    long store = stores().blobStores().insert(blobStore("batch-findings"));
    long document = stores().assets().insertBlob(blob(store, "batch/sbom", "batch-sbom"));
    long report = stores().assets().insertBlob(blob(store, "batch/report", "batch-report"));
    Instant now = Instant.parse("2026-10-24T12:00:00Z");
    var snapshot = scans.insertSnapshotOrFindExisting(new SecurityScanDao.ScannerSnapshot(
        null, "contract-adapter", "v1", "grype", "1", "batch-db",
        now, "ba01".repeat(16), "ba02".repeat(16), now, true, Map.of()));
    var sbom = scans.insertSbomOrFindExisting(new SecurityScanDao.Sbom(
        null, SubjectKind.ASSET_BLOB, "sha256:" + "ba03".repeat(16), null,
        "syft", "1", "ba04".repeat(16), "ba05".repeat(16), document,
        "ba06".repeat(16), "CycloneDX", "1.6", 1, 0, true, now));
    int count = 259;
    var draft = new SecurityScanDao.ScanRun(
        null, null, sbom.id(), snapshot.id(), "ba07".repeat(16), "ba08".repeat(16),
        ScanState.COMPLETE, ScanCompleteness.COMPLETE, report, "ba09".repeat(16),
        count, count, 0, count, 0, 0, 0, Severity.HIGH, now, now, now);
    List<SecurityScanDao.ScanFinding> rows = new ArrayList<>();
    for (int i = 0; i < count; i++) {
      rows.add(new SecurityScanDao.ScanFinding(
          null, 0, "batch-" + i, i % 2 == 0 ? null : PersistenceHashes.sha256("batch-" + i),
          "CVE-" + i, List.of("GHSA-" + i), "fixture", null, "app-" + i, "1",
          List.of("2"), Severity.HIGH, "fixture", null, i % 2 == 0 ? null : 8.1,
          "title", "description", "https://example.org/" + i, List.of("app-" + i + ".jar"),
          "active", now));
    }

    // A conflict or integrity violation in the tail must roll back earlier batches and ownership.
    var last = rows.set(count - 1, rows.getFirst());
    assertThrows(IllegalStateException.class, () -> inTransaction(() -> scans.publishRun(draft, rows)));
    assertTrue(scans.findRunByMatchFingerprint(draft.matchFingerprint()).isEmpty());
    assertFalse(stores().blobReferences().isReferenced(report));
    rows.set(count - 1, new SecurityScanDao.ScanFinding(
        null, 0, "invalid", null, "CVE-bad", List.of(), null, null, null, null,
        List.of(), Severity.HIGH, null, null, null, null, null, null, List.of(), null, now));
    assertThrows(DataIntegrityViolationException.class,
        () -> inTransaction(() -> scans.publishRun(draft, rows)));
    assertTrue(scans.findRunByMatchFingerprint(draft.matchFingerprint()).isEmpty());
    assertFalse(stores().blobReferences().isReferenced(report));

    rows.set(count - 1, last);
    var run = inTransaction(() -> scans.publishRun(draft, rows));
    var stored = scans.listFindings(null, run.id(), null, 0, count);
    assertEquals(count, stored.size());
    for (int i : List.of(0, 127, 128, 255, 256, count - 1)) {
      var row = stored.get(i);
      assertEquals(rows.get(i).findingKey(), row.findingKey());
      assertArrayEquals(PersistenceHashes.sha256(row.findingKey()), row.findingKeyHash());
      assertEquals(rows.get(i).aliases(), row.aliases());
      assertEquals(rows.get(i).locations(), row.locations());
      assertEquals(rows.get(i).cvssScore(), row.cvssScore());
      assertEquals(rows.get(i).primaryUrl(), row.primaryUrl());
    }
    assertEquals(0, inTransaction(() -> scans.insertFindings(run.id(), rows.subList(0, 2))));

    // Exercise the low-level replay contract separately from immutable publication.
    var replay = inTransaction(() -> {
      var target = scans.insertRunOrFindExisting(new SecurityScanDao.ScanRun(
          null, null, sbom.id(), snapshot.id(), "ba07".repeat(16), "ba10".repeat(16),
          ScanState.COMPLETE, ScanCompleteness.COMPLETE, report, "ba09".repeat(16),
          2, 2, 0, 2, 0, 0, 0, Severity.HIGH, now, now, now));
      var first = rows.getFirst();
      assertEquals(1, scans.insertFindings(target.id(), List.of(first)));
      assertEquals(1, scans.insertFindings(target.id(), List.of(first, last, last)));
      return target;
    });
    assertEquals(List.of(rows.getFirst().findingKey(), last.findingKey()),
        scans.listFindings(null, replay.id(), null, 0, 10).stream()
            .map(SecurityScanDao.ScanFinding::findingKey).toList());
  }

  @Test
  void securityScanningFiltersCurrentFindingsBeforePaginationWithinVisibleSubjects() {
    SecurityScanDao scans = stores().securityScanning();
    long repositoryId = createRepository("current-findings", RepositoryFormat.MAVEN2);
    long hiddenId = createRepository("current-hidden", RepositoryFormat.MAVEN2);
    long groupId = createRepository("current-group", RepositoryFormat.MAVEN2, RepositoryType.GROUP);
    stores().repositories().addMember(groupId, repositoryId, 0);
    long blobStoreId = stores().repositories().findById(repositoryId).orElseThrow().blobStoreId();
    Instant now = Instant.parse("2026-10-24T12:00:00Z");
    long blobId = stores().assets().insertBlob(blob(blobStoreId, "current/artifact", "current-artifact"));
    List<Long> assets = new ArrayList<>();
    for (long repo : List.of(repositoryId, repositoryId, hiddenId)) {
      String path = "current/artifact-" + assets.size() + ".jar";
      long assetId = stores().assets().insertAsset(new AssetRecord(
          null, repo, null, blobId, RepositoryFormat.MAVEN2, path,
          PersistenceHashes.pathHash(path), "artifact.jar", "ARTIFACT",
          "application/java-archive", 42L, null, now, Map.of()));
      scans.recordArtifactContentChange(assetId);
      assets.add(assetId);
    }
    var profile = scans.createProfile(new SecurityScanDao.ScanProfile(
        null, "current-findings", true, "syft", "grype", List.of("vuln"), Map.of(),
        1048576, 1000, 10485760, 1048576, 2, 60, OciPlatformPolicy.REQUIRED_SET,
        List.of(), "438a".repeat(16), 1, now, now));
    var snapshot = scans.insertSnapshotOrFindExisting(new SecurityScanDao.ScannerSnapshot(
        null, "contract-adapter", "v1", "grype", "1", "current-db",
        now, "438b".repeat(16), "438c".repeat(16), now, true, Map.of()));
    long documentId = stores().assets().insertBlob(blob(blobStoreId, "current/sbom", "current-sbom"));
    var sbom = scans.insertSbomOrFindExisting(new SecurityScanDao.Sbom(
        null, SubjectKind.ASSET_BLOB, "sha256:" + "438d".repeat(16), null,
        "syft", "1", "438e".repeat(16), "438f".repeat(16), documentId,
        "4380".repeat(16), "CycloneDX", "1.6", 1, 0, true, now));
    List<Long> runs = new ArrayList<>();
    List<Long> findings = new ArrayList<>();
    for (int i = 0; i < 3; i++) {
      long task = scans.createTask(new SecurityScanDao.TaskDraft(
          repositoryId, null, SubjectKind.ASSET_BLOB, "current-subject-" + i, 1,
          profile.id(), 1, snapshot.id(), ScanStage.CATALOG_AND_MATCH, RequestReason.MANUAL,
          0, 5, "contract", null, null, now));
      String fingerprint = String.format("%064x", 43800 + i);
      // Deliberately reverse completion order: current is a published pointer, not MAX(time).
      Instant completed = now.plusSeconds(3 - i);
      var run = scans.insertRunOrFindExisting(new SecurityScanDao.ScanRun(
          null, task, sbom.id(), snapshot.id(), fingerprint, fingerprint,
          ScanState.COMPLETE, ScanCompleteness.COMPLETE, documentId, fingerprint,
          1, 1, 0, 1, 0, 0, 0, Severity.HIGH, now, completed, completed));
      runs.add(run.id());
      scans.insertFindings(run.id(), List.of(new SecurityScanDao.ScanFinding(
          null, run.id(), "CVE-current|app", null, "CVE-current", List.of(), "fixture",
          "pkg:maven/app@1", "app", "1", List.of("2"), Severity.HIGH, "fixture",
          null, null, "current fixture", null, null, List.of(), "active", now)));
      findings.add(scans.listFindings(null, run.id(), null, 0, 10).getFirst().id());
    }
    long asset = assets.get(0), other = assets.get(1), hidden = assets.get(2);
    for (long run : runs) {
      scans.associateRun(run, repositoryId, asset, profile.id(), 1, now);
      scans.associateRun(run, groupId, asset, profile.id(), 1, now);
    }
    scans.associateRun(runs.get(1), repositoryId, other, profile.id(), 1, now);
    scans.associateRun(runs.get(0), hiddenId, hidden, profile.id(), 1, now);
    publishCurrentFindingState(scans, asset, profile.id(), runs.get(2), ScanState.RUNNING, now);
    publishCurrentFindingState(scans, other, profile.id(), runs.get(1), ScanState.PARTIAL, now);
    publishCurrentFindingState(scans, hidden, profile.id(), runs.get(0), ScanState.COMPLETE, now);
    List<Long> visible = List.of(repositoryId, groupId);
    assertEquals(3, scans.listFindingsByRepositories(visible, null, null, null, 0, 10).size());
    assertEquals(2, scans.summary(visible).highFindings());
    assertEquals(List.of(findings.get(1), findings.get(2)),
        scans.listFindingsByRepositories(visible, null, Severity.HIGH, "CVE-current", 0, 10, true)
            .stream().map(SecurityScanDao.ScanFinding::id).toList());
    assertEquals(findings.get(1), scans.listFindingsByRepositories(
        visible, null, Severity.HIGH, "app", 0, 1, true).getFirst().id(),
        "the historical first row must be excluded before LIMIT");
    assertEquals(findings.get(2), scans.listFindingsByRepositories(
        visible, null, Severity.HIGH, "app", findings.get(1), 1, true).getFirst().id());
    assertTrue(scans.listFindingsByRepositories(
        visible, null, null, null, findings.get(2), 1, true).isEmpty());
    assertTrue(scans.listFindings(repositoryId, runs.get(0), null, null, 0, 10, true).isEmpty(),
        "a hidden current subject must not admit a visible historical association");
    assertEquals(1, scans.listFindings(hiddenId, runs.get(0), null, null, 0, 10, true).size());
    assertEquals(1, scans.listFindings(groupId, null, null, "current-group", 0, 10, true).size());
    assertEquals(1, scans.summary(List.of(groupId)).highFindings());
    // Filtered and grouped current findings follow live group membership: a repository
    // removed from the group no longer contributes to it.
    var groupCurrent = new SecurityScanDao.FindingQuery(
        List.of(groupId), null, null, null, null, true, null, null, null, null, null, null, null);
    assertEquals(1, scans.listFindings(groupCurrent, 0, 10).size());
    assertEquals(1, scans.listFindingGroups(
        groupCurrent, SecurityScanDao.FindingGroupBy.PACKAGE, null, 10).size());
    stores().repositories().clearMembers(groupId);
    assertTrue(scans.listFindings(groupCurrent, 0, 10).isEmpty());
    assertTrue(scans.listFindingGroups(
        groupCurrent, SecurityScanDao.FindingGroupBy.PACKAGE, null, 10).isEmpty());
    stores().repositories().addMember(groupId, repositoryId, 0);
    assertEquals(1, scans.listFindings(groupCurrent, 0, 10).size());
    assertTrue(scans.listFindingsByRepositories(List.of(), null, null, null, 0, 10, true).isEmpty());
    assertTrue(scans.listFindings(repositoryId, null, Severity.CRITICAL, null, 0, 10, true).isEmpty());
    assertTrue(scans.listFindings(repositoryId, null, null, "no-match", 0, 10, true).isEmpty());
    assertEquals(List.of(other), scans.listRunSubjects(runs.get(1), 0, 0, 10, true)
        .stream().map(SecurityScanDao.ScanRunSubject::assetId).toList());
    for (long run : runs) {
      for (boolean currentOnly : List.of(false, true)) {
        var projected = scans.listRunSubjectAssets(run, 0, 0, 10, currentOnly);
        assertEquals(scans.listRunSubjects(run, 0, 0, 10, currentOnly),
            projected.stream().map(SecurityScanDao.ScanRunSubjectAsset::subject).toList());
        assertTrue(projected.stream().allMatch(row -> row.sourceRepositoryId().equals(
            row.subject().assetId() == hidden ? hiddenId : repositoryId)));
      }
    }
    assertEquals(3, scans.countCurrentRunSubjects(runs.get(1), visible));
    assertEquals(1, scans.countCurrentRunSubjects(runs.get(1), visible, true));
    assertEquals(List.of(other), scans.listCurrentRunSubjects(runs.get(1), visible, 0, 0, 1, true)
        .stream().map(SecurityScanDao.ScanRunSubject::assetId).toList());
    assertTrue(scans.listCurrentRunSubjects(runs.get(1), visible, repositoryId, other, 1, true).isEmpty());
    assertTrue(scans.listRunSubjectAssets(runs.get(1), repositoryId, other, 1, true).isEmpty());

    // Supersede the remaining visible association without changing its content generation.
    publishCurrentFindingState(scans, other, profile.id(), runs.get(2), ScanState.COMPLETE, now.plusSeconds(10));
    assertTrue(scans.listFindings(repositoryId, runs.get(1), null, null, 0, 10, true).isEmpty());
    assertEquals(0, scans.countCurrentRunSubjects(runs.get(1), visible, true));
    assertEquals(1, scans.listFindings(repositoryId, runs.get(1), null, null, 0, 10).size());
    // A state pointer alone does not suffice: its profile/generation must match a run subject.
    scans.associateRun(runs.get(2), repositoryId, other, profile.id(), 2, now);
    assertEquals(1, scans.countCurrentRunSubjects(runs.get(2), List.of(repositoryId), true));

    long replacement = stores().assets().insertBlob(blob(blobStoreId, "current/replaced", "current-replaced"));
    stores().assets().updateAssetBlobBinding(asset, replacement, "application/java-archive", 42, now.plusSeconds(20));
    scans.recordArtifactContentChange(asset);
    assertEquals(2, scans.findCandidate(asset).orElseThrow().contentGeneration());
    assertEquals(0, scans.summary(visible).highFindings());
    assertTrue(scans.listFindingsByRepositories(visible, null, null, null, 0, 10, true).isEmpty());
    assertEquals(3, scans.listFindingsByRepositories(visible, null, null, null, 0, 10).size());
  }

  @Test
  void securityScanningGroupsFindingsByPackageAndArtifactAndHidesWaivedAssociations() {
    SecurityScanDao scans = stores().securityScanning();
    long hostedId = createRepository("finding-groups-hosted", RepositoryFormat.MAVEN2);
    long hiddenId = createRepository("finding-groups-hidden", RepositoryFormat.MAVEN2);
    long blobStoreId = stores().repositories().findById(hostedId).orElseThrow().blobStoreId();
    Instant now = Instant.parse("2026-11-20T12:00:00Z");
    java.util.function.BiFunction<Long, String, Long> componentOf = (repository, version) ->
        stores().components().insert(component(
            repository, RepositoryFormat.MAVEN2, "org.acme", "app", version, Map.of(), now));
    java.util.function.Function<Object[], Long> assetOf = spec -> {
      String path = (String) spec[2];
      long blobId = stores().assets().insertBlob(blob(blobStoreId, path, "groups-" + path));
      return stores().assets().insertAsset(new AssetRecord(
          null, (Long) spec[0], (Long) spec[1], blobId, RepositoryFormat.MAVEN2, path,
          PersistenceHashes.pathHash(path), path.substring(path.lastIndexOf('/') + 1),
          "ARTIFACT", "application/java-archive", 42L, null, now, Map.of()));
    };
    long app1 = assetOf.apply(new Object[] {hostedId, componentOf.apply(hostedId, "1.0"),
        "org/acme/app/1.0/app-1.0.jar"});
    long app2 = assetOf.apply(new Object[] {hostedId, componentOf.apply(hostedId, "2.0"),
        "org/acme/app/2.0/app-2.0.jar"});
    long tool = assetOf.apply(new Object[] {hostedId, null, "raw/tool.bin"});
    long hiddenApp = assetOf.apply(new Object[] {hiddenId, componentOf.apply(hiddenId, "1.0"),
        "org/acme/app/1.0/hidden-app-1.0.jar"});
    var profile = scans.createProfile(new SecurityScanDao.ScanProfile(
        null, "finding-groups", true, "syft", "grype", List.of("vuln"), Map.of(),
        1048576, 1000, 10485760, 1048576, 2, 60, OciPlatformPolicy.REQUIRED_SET,
        List.of(), "5a1a".repeat(16), 1, now, now));
    var snapshot = scans.insertSnapshotOrFindExisting(new SecurityScanDao.ScannerSnapshot(
        null, "contract-adapter", "v1", "grype", "1", "groups-db",
        now, "5a1b".repeat(16), "5a1c".repeat(16), now, true, Map.of()));
    long documentId = stores().assets().insertBlob(blob(blobStoreId, "groups/sbom", "groups-sbom"));
    var sbom = scans.insertSbomOrFindExisting(new SecurityScanDao.Sbom(
        null, SubjectKind.ASSET_BLOB, "sha256:" + "5a1d".repeat(16), null,
        "syft", "1", "5a1e".repeat(16), "5a1f".repeat(16), documentId,
        "5a10".repeat(16), "CycloneDX", "1.6", 1, 0, true, now));
    List<Long> runs = new ArrayList<>();
    for (int i = 0; i < 3; i++) {
      long task = scans.createTask(new SecurityScanDao.TaskDraft(
          hostedId, null, SubjectKind.ASSET_BLOB, "groups-subject-" + i, 1,
          profile.id(), 1, snapshot.id(), ScanStage.CATALOG_AND_MATCH, RequestReason.MANUAL,
          0, 5, "contract", null, null, now));
      String fingerprint = String.format("%064x", 5100 + i);
      runs.add(scans.insertRunOrFindExisting(new SecurityScanDao.ScanRun(
          null, task, sbom.id(), snapshot.id(), fingerprint, fingerprint,
          ScanState.COMPLETE, ScanCompleteness.COMPLETE, documentId, fingerprint,
          1, 1, 0, 1, 0, 0, 0, Severity.HIGH, now, now, now)).id());
    }
    // Run 0 scanned identical content at app 1.0 and the component-less tool; run 1 is app 2.0.
    scans.associateRun(runs.get(0), hostedId, app1, profile.id(), 1, now);
    scans.associateRun(runs.get(0), hostedId, tool, profile.id(), 1, now);
    scans.associateRun(runs.get(1), hostedId, app2, profile.id(), 1, now);
    scans.associateRun(runs.get(2), hiddenId, hiddenApp, profile.id(), 1, now);
    java.util.function.Function<Object[], Long> findingOf = spec -> {
      long run = runs.get((Integer) spec[0]);
      String advisory = (String) spec[1];
      String packageName = (String) spec[3];
      String version = (String) spec[4];
      scans.insertFindings(run, List.of(new SecurityScanDao.ScanFinding(
          null, run, advisory + "|" + packageName, null, advisory,
          spec[5] == null ? List.of() : List.of((String) spec[5]), "fixture",
          "pkg:maven/" + packageName + "@" + version, packageName, version, List.of(),
          (Severity) spec[2], "fixture", null, null, advisory, null, null, List.of(),
          "active", now)));
      return scans.listFindings(null, run, null, 0, 10).stream()
          .filter(finding -> finding.advisoryId().equals(advisory))
          .findFirst().orElseThrow().id();
    };
    long log4j = findingOf.apply(new Object[] {0, "CVE-GROUP-1", Severity.CRITICAL,
        "log4j-core", "2.14.1", "GHSA-Group-Alias"});
    long yaml1 = findingOf.apply(new Object[] {0, "CVE-GROUP-2", Severity.HIGH,
        "snakeyaml", "1.30", null});
    long yaml2 = findingOf.apply(new Object[] {1, "CVE-GROUP-2", Severity.HIGH,
        "snakeyaml", "1.30", null});
    long zlib = findingOf.apply(new Object[] {1, "CVE-GROUP-3", Severity.LOW,
        "zlib", null, null});
    findingOf.apply(new Object[] {2, "CVE-GROUP-9", Severity.CRITICAL,
        "hidden-only", "1.0", null});
    List<Long> visible = List.of(hostedId);
    java.util.function.BiFunction<Instant, String[], SecurityScanDao.FindingQuery> query =
        (unwaivedAt, filters) -> new SecurityScanDao.FindingQuery(
            visible, null, null, null, filters[0], false, unwaivedAt, filters[1], filters[2],
            filters[3], filters[4], filters[5], filters[6]);
    String[] none = new String[7];
    String[] acmeApp = {null, null, null, "maven2", "org.acme", "app", null};

    var packages = scans.listFindingGroups(
        query.apply(null, none), SecurityScanDao.FindingGroupBy.PACKAGE, null, 10);
    assertEquals(List.of("log4j-core|2.14.1", "snakeyaml|1.30", "zlib|"),
        packages.stream().map(group -> group.packageName() + "|" + group.installedVersion())
            .toList(), "worst severity first; hidden repositories never contribute");
    assertEquals(List.of(Severity.CRITICAL, Severity.HIGH, Severity.LOW),
        packages.stream().map(SecurityScanDao.FindingGroup::maxSeverity).toList());
    var yaml = packages.get(1);
    assertEquals(List.of(2L, 1L, 3L, 2L), List.of(
        yaml.findingCount(), yaml.advisoryCount(), yaml.artifactCount(), yaml.highCount()));
    assertNull(yaml.artifactName());

    var artifacts = scans.listFindingGroups(
        query.apply(null, none), SecurityScanDao.FindingGroupBy.ARTIFACT, null, 10);
    assertEquals(List.of("maven2||raw/tool.bin", "maven2|org.acme|app"),
        artifacts.stream().map(group -> group.artifactFormat() + "|"
            + group.artifactNamespace() + "|" + group.artifactName()).toList(),
        "component coordinates, else the asset path; ties order by key");
    assertEquals(List.of(4L, 2L), List.of(
        artifacts.get(1).findingCount(), artifacts.get(1).artifactCount()));
    assertNull(artifacts.get(1).artifactVersion());

    var versions = scans.listFindingGroups(
        query.apply(null, acmeApp), SecurityScanDao.FindingGroupBy.ARTIFACT_VERSION, null, 10);
    assertEquals(List.of("1.0", "2.0"),
        versions.stream().map(SecurityScanDao.FindingGroup::artifactVersion).toList());
    assertEquals(List.of(Severity.CRITICAL, Severity.HIGH),
        versions.stream().map(SecurityScanDao.FindingGroup::maxSeverity).toList());
    assertEquals(List.of(log4j, yaml1), ids(scans.listFindings(
        query.apply(null, new String[] {null, null, null, "maven2", "org.acme", "app", "1.0"}),
        0, 10)));
    assertEquals(List.of("log4j-core", "snakeyaml", "zlib"), scans.listFindingGroups(
            query.apply(null, acmeApp), SecurityScanDao.FindingGroupBy.PACKAGE, null, 10)
        .stream().map(SecurityScanDao.FindingGroup::packageName).toList());
    assertEquals(List.of(zlib), ids(scans.listFindings(
        query.apply(null, new String[] {null, "zlib", "", null, null, null, null}), 0, 10)),
        "an empty installed version selects findings without one");
    assertEquals(List.of(yaml1, yaml2), ids(scans.listFindings(
        query.apply(null, new String[] {"snake", null, null, null, null, null, null}), 0, 10)));
    assertEquals(List.of(yaml2), ids(scans.listFindings(new SecurityScanDao.FindingQuery(
            visible, hostedId, runs.get(1), Severity.HIGH, String.valueOf(yaml2), false, null,
            null, null, null, null, null, null), 0, 10)),
        "repository, run, severity, and numeric ID search narrow scoped finding queries");

    List<String> paged = new ArrayList<>();
    SecurityScanDao.FindingGroupCursor cursor = null;
    while (true) {
      var page = scans.listFindingGroups(
          query.apply(null, none), SecurityScanDao.FindingGroupBy.PACKAGE, cursor, 1);
      if (page.isEmpty()) break;
      paged.add(page.getFirst().packageName());
      cursor = page.getFirst().cursor(SecurityScanDao.FindingGroupBy.PACKAGE);
    }
    assertEquals(List.of("log4j-core", "snakeyaml", "zlib"), paged);
    assertThrows(IllegalArgumentException.class, () -> scans.listFindingGroups(
        query.apply(null, none), SecurityScanDao.FindingGroupBy.ARTIFACT,
        new SecurityScanDao.FindingGroupCursor(5, List.of("log4j-core", "2.14.1")), 10),
        "a cursor from another grouping is rejected before querying");
    assertTrue(scans.listFindingGroups(new SecurityScanDao.FindingQuery(
            visible, null, null, null, null, true, null, null, null, null, null, null, null),
        SecurityScanDao.FindingGroupBy.PACKAGE, null, 10).isEmpty(),
        "no published current state means no current associations");
    assertTrue(scans.listFindingGroups(new SecurityScanDao.FindingQuery(
            List.of(), null, null, null, null, false, null, null, null, null, null, null, null),
        SecurityScanDao.FindingGroupBy.PACKAGE, null, 10).isEmpty());

    java.util.function.Function<Object[], Long> waiverOf = spec -> scans.createWaiver(
        new SecurityScanDao.ScanWaiver(null, (String) spec[0], (Long) spec[1], (Long) spec[2],
            (Long) spec[3], (String) spec[4], (String) spec[5], Map.of(), "contract", null, null,
            "contract", (String) spec[6], (Instant) spec[7], now, now)).id();
    // An alias selector waives only the app 1.0 association, ignoring case.
    waiverOf.apply(new Object[] {"ASSET", hostedId, app1, null, "ghsa-group-ALIAS", null,
        "approver", null});
    // Neither an expired nor an unapproved waiver hides anything.
    long expiredPackageWaiver = waiverOf.apply(new Object[] {"GLOBAL", null, null, null, null,
        "pkg:maven/snakeyaml@1.30",
        "approver", now.minusSeconds(1)});
    waiverOf.apply(new Object[] {"GLOBAL", null, null, null, null, "snakeyaml", null, null});
    // Package selectors match exactly, as in policy evaluation: a selector that differs only in
    // case must not hide zlib on a backend whose columns use a case-insensitive collation.
    waiverOf.apply(new Object[] {"GLOBAL", null, null, null, null, "ZLIB", "approver", null});
    waiverOf.apply(new Object[] {"GLOBAL", null, null, null, null, "PKG:MAVEN/ZLIB@NULL",
        "approver", null});
    var partial = scans.listFindingGroups(
        query.apply(now, none), SecurityScanDao.FindingGroupBy.PACKAGE, null, 10);
    assertEquals(List.of("log4j-core", "snakeyaml", "zlib"),
        partial.stream().map(SecurityScanDao.FindingGroup::packageName).toList());
    assertEquals(1L, partial.getFirst().artifactCount(), "the tool association is still exposed");
    assertEquals(List.of(log4j, yaml1, yaml2, zlib), ids(scans.listFindings(
        query.apply(now, none), 0, 10)));
    assertEquals(List.of(yaml1), ids(scans.listFindings(query.apply(
        now, new String[] {null, null, null, "maven2", "org.acme", "app", "1.0"}), 0, 10)));

    // A policy-bound waiver hides a finding only while the repository is configured with that
    // policy revision, as in policy evaluation; otherwise the finding still blocks downloads.
    java.util.function.Function<String, SecurityScanDao.ScanPolicy> policyOf = name ->
        scans.createPolicy(new SecurityScanDao.ScanPolicy(
            null, name, true, Severity.CRITICAL, false, false, false, null, List.of(), 1,
            "contract", now, now));
    var boundPolicy = policyOf.apply("finding-groups-bound");
    var otherPolicy = policyOf.apply("finding-groups-other");
    java.util.function.Consumer<Long> configurePolicy = policyId ->
        scans.upsertRepositoryConfig(new SecurityScanDao.RepositoryScanConfig(
            hostedId, true, profile.id(), true, true, EnforcementMode.AUDIT,
            PolicyAction.ALLOW, PolicyAction.ALLOW, PolicyAction.ALLOW, null, policyId, 1,
            now, now));
    java.util.function.Consumer<Long> policyWaiverOf = revision -> scans.createWaiver(
        new SecurityScanDao.ScanWaiver(null, "GLOBAL", null, null, null, null, "zlib", Map.of(),
            "contract", boundPolicy.id(), revision, "contract", "approver", null, now, now));
    java.util.function.Supplier<Boolean> zlibHidden = () -> !ids(scans.listFindings(
        query.apply(now, none), 0, 10)).contains(zlib);
    policyWaiverOf.accept(boundPolicy.revision() + 1);
    assertFalse(zlibHidden.get(), "a repository without a policy honors no policy-bound waiver");
    configurePolicy.accept(boundPolicy.id());
    assertFalse(zlibHidden.get(), "a waiver bound to another revision of the policy is ignored");
    policyWaiverOf.accept(boundPolicy.revision());
    assertTrue(zlibHidden.get(), "a waiver bound to the configured policy revision applies");
    assertEquals(List.of("log4j-core", "snakeyaml"), scans.listFindingGroups(
            query.apply(now, none), SecurityScanDao.FindingGroupBy.PACKAGE, null, 10)
        .stream().map(SecurityScanDao.FindingGroup::packageName).toList());
    configurePolicy.accept(otherPolicy.id());
    assertFalse(zlibHidden.get(), "after the repository switches policies the waiver lapses");
    configurePolicy.accept(null);
    assertFalse(zlibHidden.get(), "removing the policy leaves policy-bound waivers inactive");

    // A finding-scoped repository waiver covers the remaining association.
    long log4jFindingWaiver = waiverOf.apply(new Object[] {"FINDING", hostedId, null, log4j,
        "CVE-GROUP-1", "log4j-core",
        "approver", now.plusSeconds(60)});
    // An active advisory plus package selector waives every snakeyaml association.
    waiverOf.apply(new Object[] {"GLOBAL", null, null, null, "cve-group-2", "snakeyaml",
        "approver", null});
    assertEquals(List.of("zlib"), scans.listFindingGroups(
            query.apply(now, none), SecurityScanDao.FindingGroupBy.PACKAGE, null, 10)
        .stream().map(SecurityScanDao.FindingGroup::packageName).toList());
    assertEquals(List.of(zlib), ids(scans.listFindings(query.apply(now, none), 0, 10)));
    assertEquals(List.of("maven2|org.acme|app|2.0"), scans.listFindingGroups(
            query.apply(now, none), SecurityScanDao.FindingGroupBy.ARTIFACT_VERSION, null, 10)
        .stream().map(group -> group.artifactFormat() + "|" + group.artifactNamespace() + "|"
            + group.artifactName() + "|" + group.artifactVersion()).toList());
    assertEquals(List.of(log4j, yaml1, yaml2, zlib),
        ids(scans.listFindings(query.apply(null, none), 0, 10)),
        "waived findings remain listed unless they are hidden");
    assertEquals(List.of(log4j, zlib), ids(scans.listFindings(
        query.apply(now.plusSeconds(120), none), 0, 10)),
        "after the finding waiver expires, its tool association is exposed again");

    // Package waivers: scopes and the existing waivers a package-URL waiver would replace.
    assertEquals(List.of(new SecurityScanDao.FindingPackageScope(hostedId, "pkg:maven/snakeyaml@1.30")),
        scans.listFindingPackageScopes(query.apply(null,
            new String[] {null, "snakeyaml", "1.30", null, null, null, null}), null, 10),
        "both snakeyaml runs share one repository and package URL");
    assertTrue(scans.listFindingPackageScopes(new SecurityScanDao.FindingQuery(
            List.of(hiddenId), null, null, null, null, false, null, "snakeyaml", "1.30",
            null, null, null, null), null, 10).isEmpty());
    assertEquals(List.of(expiredPackageWaiver), scans.listPackageWaivers(
            "snakeyaml", "1.30", List.of("pkg:maven/snakeyaml@1.30"), null, 0L, 10)
        .stream().map(SecurityScanDao.ScanWaiver::id).toList(),
        "a package-URL selector is replaced even when expired; name-only selectors are not");
    assertEquals(List.of(log4jFindingWaiver), scans.listPackageWaivers(
            "log4j-core", "2.14.1", List.of("pkg:maven/log4j-core@2.14.1"), hostedId, 0L, 10)
        .stream().map(SecurityScanDao.ScanWaiver::id).toList(),
        "a finding waiver is tied to the package through its finding");
    assertTrue(scans.listPackageWaivers(
        "log4j-core", "2.14.1", List.of("pkg:maven/log4j-core@2.14.1"), hiddenId, 0L, 10).isEmpty());
    assertTrue(scans.listPackageWaivers("log4j-core", "2.14.1", List.of(), null, 0L, 10).isEmpty());
    assertTrue(scans.listPackageWaivers(
        "snakeyaml", "1.30", List.of("PKG:MAVEN/SNAKEYAML@1.30"), null, 0L, 10).isEmpty(),
        "a package URL that differs only in case selects other waivers");
    assertTrue(scans.listPackageWaivers(
        "log4j-core", "2.14.1", List.of("pkg:maven/LOG4J-CORE@2.14.1"), hostedId, 0L, 10).isEmpty());
    assertTrue(scans.listPackageWaivers(
        "snakeyaml", "1.30", List.of("pkg:maven/snakeyaml@1.30"), null, expiredPackageWaiver, 10)
        .isEmpty(), "package waivers page by ID");

    // Scopes page by repository and package URL; a finding without a URL sorts first as "".
    scans.insertFindings(runs.get(0), List.of(new SecurityScanDao.ScanFinding(
        null, runs.get(0), "CVE-GROUP-4|snakeyaml", null, "CVE-GROUP-4", List.of(), "fixture",
        null, "snakeyaml", "1.30", List.of(), Severity.LOW, "fixture", null, null,
        "CVE-GROUP-4", null, null, List.of(), "active", now)));
    findingOf.apply(new Object[] {2, "CVE-GROUP-2", Severity.HIGH, "snakeyaml", "1.30", null});
    var everyScope = new SecurityScanDao.FindingQuery(
        List.of(hostedId, hiddenId), null, null, null, null, false, null, "snakeyaml", "1.30",
        null, null, null, null);
    List<SecurityScanDao.FindingPackageScope> expectedScopes = List.of(
        new SecurityScanDao.FindingPackageScope(hostedId, ""),
        new SecurityScanDao.FindingPackageScope(hostedId, "pkg:maven/snakeyaml@1.30"),
        new SecurityScanDao.FindingPackageScope(hiddenId, "pkg:maven/snakeyaml@1.30"));
    List<SecurityScanDao.FindingPackageScope> pagedScopes = new ArrayList<>();
    SecurityScanDao.FindingPackageScope afterScope = null;
    while (true) {
      var page = scans.listFindingPackageScopes(everyScope, afterScope, 1);
      if (page.isEmpty()) break;
      pagedScopes.addAll(page);
      afterScope = page.getLast();
    }
    assertEquals(expectedScopes, pagedScopes);
    assertEquals(expectedScopes.subList(1, 3), scans.listFindingPackageScopes(
        everyScope, new SecurityScanDao.FindingPackageScope(hostedId, null), 10),
        "a cursor without a package URL continues after the empty URL");

    // A group reaches the artifacts of its current, possibly nested, members only. The run
    // subjects of a repository removed from the group stay stored but leave its groups.
    long innerGroupId = createRepository(
        "finding-groups-inner", RepositoryFormat.MAVEN2, RepositoryType.GROUP);
    long outerGroupId = createRepository(
        "finding-groups-outer", RepositoryFormat.MAVEN2, RepositoryType.GROUP);
    stores().repositories().addMember(innerGroupId, hiddenId, 0);
    stores().repositories().addMember(outerGroupId, innerGroupId, 0);
    scans.associateRun(runs.get(2), outerGroupId, hiddenApp, profile.id(), 1, now);
    java.util.function.Function<String[], SecurityScanDao.FindingQuery> throughGroup = filters ->
        new SecurityScanDao.FindingQuery(
            List.of(outerGroupId), null, null, null, null, false, null, null, null,
            filters[3], filters[4], filters[5], filters[6]);
    java.util.function.Function<SecurityScanDao.FindingGroupBy, List<SecurityScanDao.FindingGroup>>
        groupsThroughGroup = groupBy ->
            scans.listFindingGroups(throughGroup.apply(none), groupBy, null, 10);
    assertEquals(List.of("app"),
        groupsThroughGroup.apply(SecurityScanDao.FindingGroupBy.ARTIFACT).stream()
            .map(SecurityScanDao.FindingGroup::artifactName).toList(),
        "a nested member is reachable through the outer group");
    assertFalse(groupsThroughGroup.apply(SecurityScanDao.FindingGroupBy.PACKAGE).isEmpty());
    assertFalse(scans.listFindings(throughGroup.apply(acmeApp), 0, 10).isEmpty());
    stores().repositories().clearMembers(innerGroupId);
    assertTrue(groupsThroughGroup.apply(SecurityScanDao.FindingGroupBy.ARTIFACT).isEmpty(),
        "artifacts of a removed member are not named through the group");
    assertTrue(groupsThroughGroup.apply(SecurityScanDao.FindingGroupBy.PACKAGE).isEmpty());
    assertTrue(scans.listFindings(throughGroup.apply(acmeApp), 0, 10).isEmpty(),
        "an artifact filter does not confirm an artifact of a removed member");
    assertFalse(scans.listFindings(throughGroup.apply(none), 0, 10).isEmpty(),
        "historical findings of the group stay listed without artifact identity");

    // Packages whose names or versions differ only in case are different packages on both
    // backends: separate groups, separate filters, and separate package URLs to waive.
    long upperModule = findingOf.apply(new Object[] {1, "CVE-GROUP-5", Severity.MEDIUM,
        "example.com/Foo", "v1.0.0-RC", null});
    long lowerModule = findingOf.apply(new Object[] {1, "CVE-GROUP-6", Severity.MEDIUM,
        "example.com/foo", "v1.0.0-RC", null});
    long lowerVersion = findingOf.apply(new Object[] {1, "CVE-GROUP-7", Severity.MEDIUM,
        "example.com/foo", "v1.0.0-rc", null});
    List<String> moduleGroups = new ArrayList<>();
    SecurityScanDao.FindingGroupCursor moduleCursor = null;
    while (true) {
      var page = scans.listFindingGroups(query.apply(null, none),
          SecurityScanDao.FindingGroupBy.PACKAGE, moduleCursor, 1);
      if (page.isEmpty()) break;
      var group = page.getFirst();
      if (group.packageName().equalsIgnoreCase("example.com/foo")) {
        assertEquals(1L, group.findingCount());
        moduleGroups.add(group.packageName() + "@" + group.installedVersion());
      }
      moduleCursor = new SecurityScanDao.FindingGroupCursor(
          group.maxSeverity().rank(), List.of(group.packageName(), group.installedVersion()));
    }
    assertEquals(Set.of("example.com/Foo@v1.0.0-RC", "example.com/foo@v1.0.0-RC",
        "example.com/foo@v1.0.0-rc"), Set.copyOf(moduleGroups));
    assertEquals(3, moduleGroups.size(), "the cursor steps over each group exactly once");
    java.util.function.BiFunction<String, String, SecurityScanDao.FindingQuery> moduleQuery =
        (name, version) -> query.apply(null,
            new String[] {null, name, version, null, null, null, null});
    assertEquals(List.of(upperModule), ids(scans.listFindings(
        moduleQuery.apply("example.com/Foo", "v1.0.0-RC"), 0, 10)));
    assertEquals(List.of(lowerModule), ids(scans.listFindings(
        moduleQuery.apply("example.com/foo", "v1.0.0-RC"), 0, 10)));
    assertEquals(List.of(lowerVersion), ids(scans.listFindings(
        moduleQuery.apply("example.com/foo", "v1.0.0-rc"), 0, 10)));
    assertEquals(
        List.of(new SecurityScanDao.FindingPackageScope(
            hostedId, "pkg:maven/example.com/Foo@v1.0.0-RC")),
        scans.listFindingPackageScopes(
            moduleQuery.apply("example.com/Foo", "v1.0.0-RC"), null, 10),
        "a package waiver collects the package URLs of the selected package only");

    // Artifacts whose coordinates differ only in case are different artifacts too. Run 2 is
    // associated with three of them and run 1 with the fourth, next to app 1.0 and 2.0 above.
    java.util.function.BiConsumer<Integer, String[]> scannedAs = (run, coordinates) -> {
      long componentId = stores().components().insert(component(hostedId, RepositoryFormat.MAVEN2,
          coordinates[0], coordinates[1], coordinates[2], Map.of(), now));
      scans.associateRun(runs.get(run), hostedId, assetOf.apply(new Object[] {
          hostedId, componentId, "case/" + coordinates[3]}), profile.id(), 1, now);
    };
    scannedAs.accept(2, new String[] {"org.acme", "App", "1.0", "name/App-1.0.jar"});
    scannedAs.accept(2, new String[] {"Org.Acme", "app", "1.0", "namespace/app-1.0.jar"});
    scannedAs.accept(2, new String[] {"org.acme", "app", "3.0-RC", "version-upper/app.jar"});
    scannedAs.accept(1, new String[] {"org.acme", "app", "3.0-rc", "version-lower/app.jar"});
    List<Long> runOne = ids(scans.listFindings(null, runs.get(1), null, 0, 10));
    List<Long> runTwo = ids(scans.listFindings(null, runs.get(2), null, 0, 10));
    List<String> appArtifacts = new ArrayList<>();
    SecurityScanDao.FindingGroupCursor artifactCursor = null;
    while (true) {
      var page = scans.listFindingGroups(query.apply(null, none),
          SecurityScanDao.FindingGroupBy.ARTIFACT, artifactCursor, 1);
      if (page.isEmpty()) break;
      var group = page.getFirst();
      if (group.artifactName().equalsIgnoreCase("app")) {
        appArtifacts.add(group.artifactNamespace() + ":" + group.artifactName());
      }
      artifactCursor = group.cursor(SecurityScanDao.FindingGroupBy.ARTIFACT);
    }
    assertEquals(Set.of("org.acme:app", "org.acme:App", "Org.Acme:app"),
        Set.copyOf(appArtifacts));
    assertEquals(3, appArtifacts.size(), "the cursor steps over each artifact exactly once");
    java.util.function.Function<String[], List<String>> versionsOf = coordinates ->
        scans.listFindingGroups(query.apply(null, new String[] {
            null, null, null, "maven2", coordinates[0], coordinates[1], null}),
            SecurityScanDao.FindingGroupBy.ARTIFACT_VERSION, null, 10).stream()
            .map(SecurityScanDao.FindingGroup::artifactVersion).toList();
    assertEquals(Set.of("1.0", "2.0", "3.0-RC", "3.0-rc"),
        Set.copyOf(versionsOf.apply(new String[] {"org.acme", "app"})));
    assertEquals(4, versionsOf.apply(new String[] {"org.acme", "app"}).size());
    assertEquals(List.of("1.0"), versionsOf.apply(new String[] {"org.acme", "App"}));
    assertEquals(List.of("1.0"), versionsOf.apply(new String[] {"Org.Acme", "app"}));
    java.util.function.Function<String[], List<Long>> findingsOf = coordinates ->
        ids(scans.listFindings(query.apply(null, new String[] {
            null, null, null, "maven2", coordinates[0], coordinates[1], coordinates[2]}), 0, 20));
    assertEquals(runTwo, findingsOf.apply(new String[] {"org.acme", "App", "1.0"}),
        "expanding an artifact lists the findings of that artifact only");
    assertEquals(runTwo, findingsOf.apply(new String[] {"Org.Acme", "app", "1.0"}));
    assertEquals(runTwo, findingsOf.apply(new String[] {"org.acme", "app", "3.0-RC"}));
    assertEquals(runOne, findingsOf.apply(new String[] {"org.acme", "app", "3.0-rc"}));
  }

  @Test
  void securityScanningWaiverInvalidationSerializesWaiverWriters() throws Exception {
    // A package waiver relies on this: once a writer has invalidated policy states, the next
    // writers wait for its commit and then, under READ COMMITTED, read the waivers it committed.
    // Writers that waited together must not deadlock on the waiver revision row either.
    SecurityScanDao scans = stores().securityScanning();
    long repositoryId = createRepository("waiver-writers", RepositoryFormat.MAVEN2);
    // The migration seeds the waiver revision row; contracts that truncate the schema remove it.
    scans.waiverRevision();
    Instant now = Instant.parse("2026-11-26T12:00:00Z");
    String packageUrl = "pkg:maven/waiver-writers@1.0";
    Supplier<SecurityScanDao.ScanWaiver> writeWaiver = () -> {
      var waiver = scans.createWaiver(new SecurityScanDao.ScanWaiver(
          null, "REPOSITORY", repositoryId, null, null, null, packageUrl, Map.of(), "contract",
          null, null, "contract", "approver", null, now, now));
      scans.invalidatePolicyStatesForWaiver(waiver);
      return waiver;
    };
    CountDownLatch firstInvalidated = new CountDownLatch(1);
    CountDownLatch commitFirst = new CountDownLatch(1);

    try (var executor = Executors.newFixedThreadPool(3)) {
      var first = executor.submit(() -> inTransaction(() -> {
        long id = writeWaiver.get().id();
        firstInvalidated.countDown();
        await(commitFirst);
        return id;
      }));
      assertTrue(firstInvalidated.await(30, java.util.concurrent.TimeUnit.SECONDS));

      Callable<List<Long>> waitingWriter = () -> inReadCommittedTransaction(() -> {
        writeWaiver.get();
        return scans.listPackageWaivers(
            "waiver-writers", "1.0", List.of(packageUrl), repositoryId, 0L, 10).stream()
            .map(SecurityScanDao.ScanWaiver::id).toList();
      });
      var second = executor.submit(waitingWriter);
      var third = executor.submit(waitingWriter);

      assertThrows(
          java.util.concurrent.TimeoutException.class,
          () -> second.get(500, java.util.concurrent.TimeUnit.MILLISECONDS),
          "a writer waits while the first holds the waiver revision row");
      assertFalse(third.isDone());
      commitFirst.countDown();
      long firstId = first.get(30, java.util.concurrent.TimeUnit.SECONDS);
      List<Long> seenBySecond = second.get(30, java.util.concurrent.TimeUnit.SECONDS);
      List<Long> seenByThird = third.get(30, java.util.concurrent.TimeUnit.SECONDS);
      assertTrue(seenBySecond.contains(firstId) && seenByThird.contains(firstId),
          "after waiting, a writer sees the waiver the first one committed");
      assertEquals(5, seenBySecond.size() + seenByThird.size(),
          "the two waiting writers also pass one at a time: the later one sees all three");
    } finally {
      commitFirst.countDown();
    }
  }

  private static List<Long> ids(List<SecurityScanDao.ScanFinding> findings) {
    return findings.stream().map(SecurityScanDao.ScanFinding::id).toList();
  }

  private void publishCurrentFindingState(
      SecurityScanDao scans, long assetId, long profileId, long runId, ScanState state, Instant now) {
    scans.upsertAssetStateIfCurrent(new SecurityScanDao.AssetSecurityState(
        assetId, profileId, 1, PersistenceHashes.sha256("current-subject"), runId,
        state, ScanCompleteness.COMPLETE, true, Severity.HIGH, Map.of("high", 1),
        null, null, PolicyDecision.ALLOW, "fixture", null, now, 0));
  }

  @Test
  void securityScanningSortsCompletionPagesAcrossTiesNullsAndRepositoryScopes() {
    SecurityScanDao scans = stores().securityScanning();
    long repositoryId = createRepository("scan-completion-order", RepositoryFormat.MAVEN2);
    long hiddenRepositoryId = createRepository("scan-completion-hidden", RepositoryFormat.MAVEN2);
    long blobStoreId = stores().repositories().findById(repositoryId).orElseThrow().blobStoreId();
    Instant now = Instant.parse("2026-09-23T12:00:00.123Z");
    long blobId = stores().assets().insertBlob(blob(blobStoreId, "sort/artifact", "sort-artifact"));
    String path = "sort/artifact.jar";
    long assetId = stores().assets().insertAsset(new AssetRecord(
        null, repositoryId, null, blobId, RepositoryFormat.MAVEN2, path,
        PersistenceHashes.pathHash(path), "artifact.jar", "ARTIFACT",
        "application/java-archive", 42L, null, now, Map.of()));
    var profile = scans.createProfile(new SecurityScanDao.ScanProfile(
        null, "completion-order", true, "syft", "grype", List.of("vuln"), Map.of(),
        1048576, 1000, 10485760, 1048576, 2, 60, OciPlatformPolicy.REQUIRED_SET,
        List.of(), "329a".repeat(16), 1, now, now));
    var snapshot = scans.insertSnapshotOrFindExisting(new SecurityScanDao.ScannerSnapshot(
        null, "contract-adapter", "v1", "grype", "1", "completion-order-db",
        now, "329b".repeat(16), "329c".repeat(16), now, true, Map.of()));
    long documentId = stores().assets().insertBlob(blob(blobStoreId, "sort/sbom", "sort-sbom"));
    var sbom = scans.insertSbomOrFindExisting(new SecurityScanDao.Sbom(
        null, SubjectKind.ASSET_BLOB, "sha256:" + "329d".repeat(16), null,
        "syft", "1", "329e".repeat(16), "329f".repeat(16), documentId,
        "3290".repeat(16), "CycloneDX", "1.6", 1, 0, true, now));
    List<Long> tasks = new ArrayList<>();
    List<Long> runs = new ArrayList<>();
    // IDs deliberately disagree with completion order; two timestamps tie and two tasks are pending.
    for (int i = 0; i < 6; i++) {
      long repo = i == 5 ? hiddenRepositoryId : repositoryId;
      long task = scans.createTask(new SecurityScanDao.TaskDraft(
          repo, null, SubjectKind.ASSET_BLOB, "sort-subject-" + i, 1, profile.id(), 1,
          snapshot.id(), ScanStage.CATALOG_AND_MATCH, RequestReason.MANUAL, 0, 5,
          "contract", null, null, now));
      tasks.add(task);
      if (i < 3 || i == 5) {
        Instant completed = now.plusSeconds(i == 0 || i == 2 ? 30 : 10);
        assertTrue(scans.cancelTask(task, completed));
        String fingerprint = String.format("%064x", 32900 + i);
        var run = scans.insertRunOrFindExisting(new SecurityScanDao.ScanRun(
            null, task, sbom.id(), snapshot.id(), fingerprint, fingerprint,
            ScanState.COMPLETE, ScanCompleteness.COMPLETE, documentId, fingerprint,
            0, 0, 0, 0, 0, 0, 0, Severity.UNKNOWN, now, completed, completed));
        runs.add(run.id());
        inTransaction(() -> {
          scans.associateRun(run.id(), repo, assetId, profile.id(), 1, completed);
          return null;
        });
      }
    }
    for (boolean ascending : List.of(true, false)) {
      List<Long> expectedTasks = ascending
          ? List.of(tasks.get(1), tasks.get(0), tasks.get(2), tasks.get(3), tasks.get(4))
          : List.of(tasks.get(2), tasks.get(0), tasks.get(1), tasks.get(4), tasks.get(3));
      assertEquals(expectedTasks.subList(0, 4), scans.listTasks(
          repositoryId, null, null, 0, 4, new SecurityScanDao.CompletionOrder(ascending, 0, null))
          .stream().map(SecurityScanDao.ScanTask::id).toList(),
          "a page spanning completed and unfinished ranges preserves nulls-last ordering");
      List<Long> expectedRuns = ascending
          ? List.of(runs.get(1), runs.get(0), runs.get(2))
          : List.of(runs.get(2), runs.get(0), runs.get(1));
      for (boolean scoped : List.of(true, false)) {
        List<Long> actualTasks = new ArrayList<>();
        var order = new SecurityScanDao.CompletionOrder(ascending, 0, null);
        for (int page = 0; page < 10; page++) {
          var rows = scoped
              ? scans.listTasksByRepositories(List.of(repositoryId), null, "completion-order", 0, 1, order)
              : scans.listTasks(repositoryId, null, "completion-order", 0, 1, order);
          if (rows.isEmpty()) break;
          var row = rows.getFirst();
          actualTasks.add(row.id());
          order = new SecurityScanDao.CompletionOrder(ascending, row.id(), row.finishedAt());
        }
        assertEquals(expectedTasks, actualTasks);
        List<Long> actualRuns = new ArrayList<>();
        order = new SecurityScanDao.CompletionOrder(ascending, 0, null);
        for (int page = 0; page < 10; page++) {
          var rows = scoped
              ? scans.listRunsByRepositories(List.of(repositoryId), "complete", 0, 1, order)
              : scans.listRuns(repositoryId, "complete", 0, 1, order);
          if (rows.isEmpty()) break;
          var row = rows.getFirst();
          actualRuns.add(row.id());
          order = new SecurityScanDao.CompletionOrder(ascending, row.id(), row.completedAt());
        }
        assertEquals(expectedRuns, actualRuns);
      }
    }
    var newest = new SecurityScanDao.CompletionOrder(false, 0, null);
    assertEquals(3, scans.listTasks(repositoryId, TaskStatus.CANCELLED, null, 0, 10, newest).size());
    assertTrue(scans.listTasksByRepositories(List.of(), null, null, 0, 10, newest).isEmpty());
    assertTrue(scans.listRunsByRepositories(List.of(), null, 0, 10, newest).isEmpty());
    assertEquals(tasks.subList(0, 5), scans.listTasks(repositoryId, null, 0, 10).stream()
        .map(SecurityScanDao.ScanTask::id).toList(), "legacy ID pagination stays unchanged");
    // A retried boundary loses finished_at; the previous cursor still uses its captured timestamp.
    assertTrue(scans.requeueTask(tasks.get(2), now.plusSeconds(60), "contract"));
    assertEquals(List.of(tasks.get(0), tasks.get(1)), scans.listTasks(
        repositoryId, TaskStatus.CANCELLED, null, 0, 10,
        new SecurityScanDao.CompletionOrder(false, tasks.get(2), now.plusSeconds(30)))
        .stream().map(SecurityScanDao.ScanTask::id).toList());
    verifySecurityScanCompletionPlans(repositoryId, tasks.get(0), runs.get(0));
  }

  @Test
  void securityScanningSupersedesQueuedRematchesWithoutTakingActiveLeases() {
    SecurityScanDao scans = stores().securityScanning();
    long repositoryId = createRepository("scan-rematch", RepositoryFormat.MAVEN2);
    long blobStoreId = stores().repositories().findById(repositoryId).orElseThrow().blobStoreId();
    Instant now = Instant.parse("2026-07-24T12:00:00Z");
    long blobId = stores().assets().insertBlob(blob(blobStoreId, "scan/rematch.jar", "rematch"));
    String path = "com/acme/rematch/1.0/rematch-1.0.jar";
    long assetId = insertPendingScanAsset(repositoryId, blobId, path, now);
    var profile = scans.createProfile(new SecurityScanDao.ScanProfile(
        null, "rematch-profile", true, "syft", "grype", List.of("vuln"), Map.of(),
        1048576, 1000, 10485760, 1048576, 2, 60, OciPlatformPolicy.REQUIRED_SET,
        List.of(), "8".repeat(64), 1, now, now));
    // Insert the older database second to ensure snapshot ID order alone cannot supersede it.
    var current = scans.insertSnapshotOrFindExisting(new SecurityScanDao.ScannerSnapshot(
        null, "adapter", "v1", "grype", "1", "current", now.minusSeconds(10),
        "1".repeat(64), "2".repeat(64), now, true, Map.of()));
    var old = scans.insertSnapshotOrFindExisting(new SecurityScanDao.ScannerSnapshot(
        null, "adapter", "v1", "grype", "1", "old", now.minusSeconds(30),
        "1".repeat(64), "3".repeat(64), now.plusSeconds(1), true, Map.of()));
    seedRematchResult(repositoryId, blobStoreId, profile.id(), now, assetId);
    Supplier<SecurityScanDao.SnapshotRematchCandidate> oldPage = () ->
        scans.listSnapshotRematchCandidates(profile.id(), 1, old.id(), 0, 1).getFirst();
    java.util.function.BiFunction<Long, String, Long> rematch = (snapshotId, request) ->
        scans.createTask(new SecurityScanDao.TaskDraft(
            repositoryId, assetId, SubjectKind.ASSET_BLOB, "sha256:" + "1".repeat(64),
            1, profile.id(), 1, snapshotId, ScanStage.MATCH_ONLY,
            RequestReason.VULNERABILITY_DB_CHANGED, ScanTaskPriorities.VULNERABILITY_DATABASE,
            3, "contract", request, request, now));
    long retry = rematch.apply(old.id(), "old-retry");
    var observed = oldPage.get();
    assertFalse(observed.alreadyScheduled(), "a fresh publication still needs the stale marker");
    assertTrue(inTransaction(() -> scans.markAssetStateStale(
        assetId, profile.id(), observed.contentGeneration(), observed.latestScanRunId(), now)));
    assertTrue(oldPage.get().alreadyScheduled(), "pending rematch");
    assertFalse(scans.listSnapshotRematchCandidates(profile.id(), 2, old.id(), 0, 1)
        .getFirst().alreadyScheduled(), "a profile revision needs its own rematch");
    assertFalse(scans.listSnapshotRematchCandidates(profile.id(), 1, current.id(), 0, 1)
        .getFirst().alreadyScheduled(), "an older queued snapshot cannot hide a new one");
    var first = inTransaction(() -> scans.claimTasks("replica-a", now, now.plusSeconds(30), 1))
        .getFirst();
    assertEquals(retry, first.id());
    assertTrue(oldPage.get().alreadyScheduled(), "running rematch");
    assertTrue(scans.retryTask(
        retry, first.leaseToken(), now.plusSeconds(100), "SCANNER_SNAPSHOT_MISMATCH", "old", now));
    assertTrue(oldPage.get().alreadyScheduled(), "retry backoff must be preserved");
    long running = rematch.apply(old.id(), "old-running");
    var lease = inTransaction(() -> scans.claimTasks("replica-b", now, now.plusSeconds(30), 1))
        .getFirst();
    assertEquals(running, lease.id());
    long pending = rematch.apply(old.id(), "old-pending");
    assertFalse(scans.snapshotRematchIsSuperseded(running),
        "a newer observation alone must not retire work for this subject");

    long replacement = inTransaction(() -> {
      long taskId = rematch.apply(current.id(), "current");
      assertEquals(2, scans.cancelQueuedRematchesBefore(taskId, current, now));
      return taskId;
    });
    for (long id : List.of(retry, pending)) {
      var cancelled = scans.findTask(id).orElseThrow();
      assertEquals(TaskStatus.CANCELLED, cancelled.status());
      assertEquals("SCAN_SNAPSHOT_SUPERSEDED", cancelled.lastErrorCode());
    }
    assertEquals(TaskStatus.RUNNING, scans.findTask(running).orElseThrow().status());
    assertTrue(scans.snapshotRematchIsSuperseded(running));
    assertFalse(scans.snapshotRematchIsSuperseded(replacement));
    assertFalse(scans.cancelClaimedTask(running, first.leaseToken(), now));
    assertTrue(scans.cancelClaimedTask(running, lease.leaseToken(), now));

    assertEquals(TaskStatus.PENDING, scans.findTask(replacement).orElseThrow().status());
    assertFalse(oldPage.get().alreadyScheduled(), "terminal tasks must remain eligible for recovery");
    assertTrue(scans.listSnapshotRematchCandidates(profile.id(), 1, current.id(), 0, 1)
        .getFirst().alreadyScheduled());
  }

  @Test
  void securityScanningBatchesOnlyCurrentRematchesAndRecoversTerminalTasks() {
    SecurityScanDao scans = scanReplayDao();
    long repo = createRepository("rematch-batch", RepositoryFormat.MAVEN2);
    long store = stores().repositories().findById(repo).orElseThrow().blobStoreId();
    Instant now = Instant.parse("2026-07-24T12:00:00Z");
    long blob = stores().assets().insertBlob(blob(store, "scan/rematch.jar", "rematch"));
    long first = insertPendingScanAsset(repo, blob, "first.jar", now);
    long second = insertPendingScanAsset(repo, blob, "second.jar", now);
    long changed = insertPendingScanAsset(repo, blob, "changed.jar", now);
    var profile = scans.createProfile(new SecurityScanDao.ScanProfile(
        null, "batch-profile", true, "syft", "grype", List.of("vuln"), Map.of(),
        1048576, 1000, 10485760, 1048576, 2, 60, OciPlatformPolicy.REQUIRED_SET,
        List.of(), "8".repeat(64), 1, now, now));
    var snapshot = scans.insertSnapshotOrFindExisting(new SecurityScanDao.ScannerSnapshot(
        null, "adapter", "v1", "grype", "1", "new", now.minusSeconds(10),
        "1".repeat(64), "2".repeat(64), now, true, Map.of()));
    long run = seedRematchResult(repo, store, profile.id(), now, first, second, changed);
    java.util.function.LongFunction<SecurityScanDao.SnapshotRematch> rematch = id ->
        new SecurityScanDao.SnapshotRematch(new SecurityScanDao.TaskDraft(
            repo, id, SubjectKind.ASSET_BLOB, "sha256:" + "1".repeat(64),
            1, profile.id(), 1, snapshot.id(), ScanStage.MATCH_ONLY,
            RequestReason.VULNERABILITY_DB_CHANGED, ScanTaskPriorities.VULNERABILITY_DATABASE,
            3, "worker", "request-" + id, "snapshot:" + id, now), blob, run);
    var stale = rematch.apply(changed);
    var page = List.of(rematch.apply(second),
        new SecurityScanDao.SnapshotRematch(stale.task(), blob, run + 1), rematch.apply(first));
    assertThrows(IllegalArgumentException.class, () -> inReadCommittedTransaction(() ->
        scans.enqueueSnapshotRematches(List.of(stale, stale), snapshot)));
    assertThrows(IllegalStateException.class, () -> inReadCommittedTransaction(() -> {
      assertEquals(2, scans.enqueueSnapshotRematches(page, snapshot));
      throw new IllegalStateException("roll back the whole page");
    }));
    assertTrue(scans.listTasks(repo, null, 0, 10).isEmpty());
    assertEquals(ScanState.COMPLETE, scans.findAssetState(first, profile.id()).orElseThrow().scanState());

    inReadCommittedTransaction(() -> {
      assertEquals(2, scans.enqueueSnapshotRematches(page, snapshot));
      var claims = CompletableFuture.supplyAsync(
          () -> inReadCommittedTransaction(() -> scans.claimCandidates(3)))
          .orTimeout(10, java.util.concurrent.TimeUnit.SECONDS).join();
      assertTrue(claims.isEmpty(), "publication must wait for the cursor transaction");
      return null;
    });
    assertEquals(ScanState.COMPLETE, scans.findAssetState(changed, profile.id()).orElseThrow().scanState());
    long replacementBlob = stores().assets().insertBlob(blob(store, "scan/other.jar", "other"));
    stores().assets().updateAssetBlobBinding(
        changed, replacementBlob, "application/java-archive", 42, now);
    assertEquals(0, inReadCommittedTransaction(() ->
        scans.enqueueSnapshotRematches(List.of(stale), snapshot)), "asset binding changed");
    var rebound = new SecurityScanDao.SnapshotRematch(stale.task(), replacementBlob, run);
    assertEquals(0, inReadCommittedTransaction(() -> scans.enqueueSnapshotRematches(
        List.of(rebound), snapshot)), "candidate still points to the old blob");
    inTransaction(() -> scans.recordArtifactContentChange(changed));
    assertEquals(0, inReadCommittedTransaction(() -> scans.enqueueSnapshotRematches(
        List.of(rebound), snapshot)), "candidate generation advanced");
    assertEquals(ScanState.STALE, scans.findAssetState(second, profile.id()).orElseThrow().scanState());
    var tasks = inTransaction(() -> scans.claimTasks("replica", now, now.plusSeconds(60), 2));
    assertEquals(2, tasks.size());
    var running = tasks.getFirst();
    var failed = tasks.getLast();
    assertTrue(scans.failTask(failed.id(), failed.leaseToken(), "FAILED", "retry", now));
    assertEquals(2, inReadCommittedTransaction(() -> scans.enqueueSnapshotRematches(page, snapshot)));
    assertEquals(2, scans.listTasks(repo, null, 0, 10).size());
    assertEquals(running.leaseToken(), scans.findTask(running.id()).orElseThrow().leaseToken());
    var recovered = scans.findTask(failed.id()).orElseThrow();
    assertEquals(TaskStatus.PENDING, recovered.status());
    assertEquals(0, recovered.attempts());
    assertTrue(scans.retryTask(
        running.id(), running.leaseToken(), now.plusSeconds(60), "BACKOFF", "wait", now));
    assertEquals(2, inReadCommittedTransaction(() -> scans.enqueueSnapshotRematches(page, snapshot)));
    assertEquals(TaskStatus.RETRY_WAIT, scans.findTask(running.id()).orElseThrow().status());

    var newer = scans.insertSnapshotOrFindExisting(new SecurityScanDao.ScannerSnapshot(
        null, "adapter", "v1", "grype", "1", "newer", now,
        "1".repeat(64), "3".repeat(64), now, true, Map.of()));
    var replacement = new SecurityScanDao.SnapshotRematch(new SecurityScanDao.TaskDraft(
        repo, running.assetId(), SubjectKind.ASSET_BLOB, "sha256:" + "1".repeat(64),
        1, profile.id(), 1, newer.id(), ScanStage.MATCH_ONLY,
        RequestReason.VULNERABILITY_DB_CHANGED, ScanTaskPriorities.VULNERABILITY_DATABASE,
        3, "worker", "next", "snapshot:next", now), blob, run);
    assertEquals(1, inReadCommittedTransaction(() ->
        scans.enqueueSnapshotRematches(List.of(replacement), newer)));
    assertEquals(TaskStatus.CANCELLED, scans.findTask(running.id()).orElseThrow().status());
    assertEquals(TaskStatus.PENDING, scans.findTask(failed.id()).orElseThrow().status(),
        "another asset sharing this blob still needs its own rematch");
  }

  @Test
  void securityScanningPausesExhaustedRematchesForOneHour() {
    SecurityScanDao scans = stores().securityScanning();
    long repo = createRepository("rematch-pause", RepositoryFormat.MAVEN2);
    long store = stores().repositories().findById(repo).orElseThrow().blobStoreId();
    Instant now = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
    long blob = stores().assets().insertBlob(blob(store, "scan/pause.jar", "pause"));
    long asset = insertPendingScanAsset(repo, blob, "pause.jar", now);
    var profile = scans.createProfile(new SecurityScanDao.ScanProfile(
        null, "pause-profile", true, "syft", "grype", List.of("vuln"), Map.of(),
        1048576, 1000, 10485760, 1048576, 2, 60, OciPlatformPolicy.REQUIRED_SET,
        List.of(), "8".repeat(64), 1, now, now));
    var snapshot = scans.insertSnapshotOrFindExisting(new SecurityScanDao.ScannerSnapshot(
        null, "adapter", "v1", "grype", "1", "new", now.minusSeconds(10),
        "1".repeat(64), "2".repeat(64), now, true, Map.of()));
    long run = seedRematchResult(repo, store, profile.id(), now, asset);
    var rematch = new SecurityScanDao.SnapshotRematch(new SecurityScanDao.TaskDraft(
        repo, asset, SubjectKind.ASSET_BLOB, "sha256:" + "1".repeat(64),
        1, profile.id(), 1, snapshot.id(), ScanStage.MATCH_ONLY,
        RequestReason.VULNERABILITY_DB_CHANGED, ScanTaskPriorities.VULNERABILITY_DATABASE,
        3, "worker", "pause", "snapshot:pause", now), blob, run);
    Supplier<Boolean> scheduled = () -> scans.listSnapshotRematchCandidates(
        profile.id(), 1, snapshot.id(), 0, 1).getFirst().alreadyScheduled();

    for (var expected : Map.of(now, true, now.minusSeconds(7200), false).entrySet()) {
      inReadCommittedTransaction(() -> scans.enqueueSnapshotRematches(List.of(rematch), snapshot));
      var task = inTransaction(() -> scans.claimTasks("replica", now, now.plusSeconds(60), 1))
          .getFirst();
      var state = scans.findAssetState(asset, profile.id()).orElseThrow();
      scans.upsertAssetStateIfCurrent(new SecurityScanDao.AssetSecurityState(
          asset, profile.id(), 1, state.subjectIdentityHash(), run, ScanState.FAILED,
          ScanCompleteness.COMPLETE, false, Severity.UNKNOWN, Map.of(), null, null,
          PolicyDecision.ALLOW, "BROKEN", null, now, state.version()));
      assertTrue(scans.failTask(
          task.id(), task.leaseToken(), "BROKEN", "broken", expected.getKey()));
      assertEquals(expected.getValue(), scheduled.get());
    }
  }

  @Test
  void securityScanningRequeuesNpmScansCancelledForAnOldIdentity() {
    SecurityScanDao scans = stores().securityScanning();
    Instant now = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
    var profile = scans.createProfile(new SecurityScanDao.ScanProfile(
        null, "identity-profile", true, "syft", "grype", List.of("vuln"), Map.of(),
        1048576, 1000, 10485760, 1048576, 2, 60, OciPlatformPolicy.REQUIRED_SET,
        List.of(), "8".repeat(64), 1, now, now));
    Map<Long, SecurityScanDao.RepositoryScanConfig> configs = new HashMap<>();
    Map<String, Long> assets = new LinkedHashMap<>();
    for (String name : List.of("legacy", "operator", "maven")) {
      var format = name.equals("maven") ? RepositoryFormat.MAVEN2 : RepositoryFormat.NPM;
      long repo = createRepository("identity-" + name, format);
      long store = stores().repositories().findById(repo).orElseThrow().blobStoreId();
      long blob = stores().assets().insertBlob(blob(store, "identity/" + name, name));
      long asset = stores().assets().insertAsset(new AssetRecord(
          null, repo, null, blob, format, name, PersistenceHashes.pathHash(name), name,
          "tarball", "application/gzip", 42L, null, now, Map.of()));
      configs.put(asset, scans.upsertRepositoryConfig(new SecurityScanDao.RepositoryScanConfig(
          repo, true, profile.id(), true, true, EnforcementMode.ENFORCE, PolicyAction.BLOCK,
          PolicyAction.BLOCK, PolicyAction.ALLOW, null, null, 1, now, now)));
      assertEquals(1, scans.recordArtifactContentChange(asset));
      assets.put(name, asset);
    }
    Function<String, List<Long>> enqueue = key -> inTransaction(() -> {
      List<Long> ids = new ArrayList<>();
      for (var candidate : scans.claimCandidates(10)) {
        var config = configs.get(candidate.assetId());
        ids.add(scans.enqueueCandidateTask(new SecurityScanDao.TaskDraft(
            config.repositoryId(), candidate.assetId(), SubjectKind.ASSET_BLOB, key,
            candidate.contentGeneration(), profile.id(), 1, null, ScanStage.CATALOG_AND_MATCH,
            RequestReason.CONTENT_CHANGED, ScanTaskPriorities.CONTENT, 3, "system",
            UUID.randomUUID().toString(), null, now), config));
        assertTrue(scans.markCandidateEnqueued(
            candidate.assetId(), candidate.contentGeneration()));
      }
      return ids;
    });
    Supplier<Integer> reconcile = () -> inTransaction(
        () -> scans.reconcileArtifactChanges(0, now.minusSeconds(60), 10, 10)).markedAssets();

    long operatorTask = enqueue.apply("sha256:old").stream()
        .filter(id -> scans.findTask(id).orElseThrow().assetId().equals(assets.get("operator")))
        .findFirst().orElseThrow();
    assertTrue(scans.cancelTask(operatorTask, now));
    assertEquals(0, reconcile.get(), "live tasks and operator cancellations stay as they are");
    var claimed = inTransaction(() -> scans.claimTasks("upgraded", now, now.plusSeconds(60), 10));
    assertEquals(2, claimed.size());
    assertEquals(0, reconcile.get());
    claimed.forEach(task ->
        assertTrue(scans.cancelClaimedTask(task.id(), task.leaseToken(), now)));

    assertEquals(1, reconcile.get());
    assertEquals(0, reconcile.get());
    long legacy = assets.get("legacy");
    assertEquals(PolicyDecision.BLOCK_PENDING,
        scans.findAssetState(legacy, profile.id()).orElseThrow().policyDecision());
    long replacement = enqueue.apply("npm-package-v2:sha256:old").getFirst();
    assertEquals(0, reconcile.get());
    assertTrue(enqueue.apply("npm-package-v2:sha256:old").isEmpty());
    var runnable = inTransaction(
        () -> scans.claimTasks("upgraded", now, now.plusSeconds(60), 10));
    assertEquals(List.of(replacement), runnable.stream().map(SecurityScanDao.ScanTask::id).toList());
    assertEquals(legacy, runnable.getFirst().assetId());
    assertEquals(1, runnable.getFirst().contentGeneration());

    // An older replica can still cancel the replacement. If the asset then left the scan scope,
    // the recovery must not repeat on every pass.
    assertTrue(scans.cancelClaimedTask(
        replacement, runnable.getFirst().leaseToken(), now));
    assertEquals(1, reconcile.get());
    assertTrue(scans.markCandidateEnqueued(legacy, 1));
    assertEquals(0, reconcile.get());
  }

  private long seedRematchResult(
      long repositoryId, long blobStoreId, long profileId, Instant now, long... assets) {
    var scans = stores().securityScanning();
    var config = scans.upsertRepositoryConfig(new SecurityScanDao.RepositoryScanConfig(
        repositoryId, true, profileId, true, true, EnforcementMode.AUDIT, PolicyAction.ALLOW,
        PolicyAction.ALLOW, PolicyAction.ALLOW, 3600L, null, 1, now, now));
    var snapshot = scans.insertSnapshotOrFindExisting(new SecurityScanDao.ScannerSnapshot(
        null, "adapter", "v1", "grype", "1", "original", now.minusSeconds(60),
        "1".repeat(64), "4".repeat(64), now, true, Map.of()));
    long document = stores().assets().insertBlob(blob(blobStoreId, "scan/sbom", "rematch-sbom"));
    long report = stores().assets().insertBlob(blob(blobStoreId, "scan/report", "rematch-report"));
    var sbom = scans.insertSbomOrFindExisting(new SecurityScanDao.Sbom(
        null, SubjectKind.ASSET_BLOB, "sha256:" + "1".repeat(64), null,
        "syft", "1", "5".repeat(64), "6".repeat(64), document,
        "7".repeat(64), "CycloneDX", "1.6", 1, 0, true, now));
    var run = scans.insertRunOrFindExisting(new SecurityScanDao.ScanRun(
        null, null, sbom.id(), snapshot.id(), "8".repeat(64), "9".repeat(64),
        ScanState.COMPLETE, ScanCompleteness.COMPLETE, report, "a".repeat(64),
        0, 0, 0, 0, 0, 0, 0, Severity.UNKNOWN, List.of(), List.of(), now, now, now));
    for (long assetId : assets) {
      scans.upsertAssetStateIfCurrent(new SecurityScanDao.AssetSecurityState(
          assetId, profileId, 1, sbom.subjectIdentityHash(), run.id(), ScanState.COMPLETE,
          ScanCompleteness.COMPLETE, true, Severity.UNKNOWN, Map.of(), null, null,
          PolicyDecision.ALLOW, "ALLOW", null, now, 0));
      scans.upsertAssetPolicyStateIfCurrent(new SecurityScanDao.AssetPolicyState(
          assetId, profileId, repositoryId, 1, run.id(), null, null, config.configRevision(),
          PolicyDecision.ALLOW, "ALLOW", 0, null, null, now, 0, scans.waiverRevision().currentRevision()));
    }
    return run.id();
  }

  @ParameterizedTest
  @ValueSource(ints = {1, 4})
  void securityScanningRotatesAllAutomaticPrioritiesUnderBacklog(int batchSize) {
    SecurityScanDao scans = stores().securityScanning();
    long repositoryId = createRepository("scan-priority", RepositoryFormat.MAVEN2);
    Instant now = Instant.parse("2026-07-24T12:00:00Z");
    var profile = scans.createProfile(new SecurityScanDao.ScanProfile(
        null, "priority-profile", true, "syft", "grype", List.of("vuln"), Map.of(),
        1048576, 1000, 10485760, 1048576, 2, 60, OciPlatformPolicy.REQUIRED_SET,
        List.of(), "8".repeat(64), 1, now, now));
    var priorities = Map.of(
        RequestReason.CONTENT_CHANGED, ScanTaskPriorities.CONTENT,
        RequestReason.VULNERABILITY_DB_CHANGED, ScanTaskPriorities.VULNERABILITY_DATABASE,
        RequestReason.POLICY_CHANGED, ScanTaskPriorities.POLICY,
        RequestReason.MANUAL, ScanTaskPriorities.MANUAL);
    java.util.function.BiFunction<RequestReason, Integer, Long> enqueue = (reason, index) -> {
      String request = reason.name() + "-" + index;
      return scans.createTask(new SecurityScanDao.TaskDraft(
          repositoryId, null, SubjectKind.ASSET_BLOB, "sha256:" + "1".repeat(64),
          1, profile.id(), 1, null, ScanStage.CATALOG_AND_MATCH,
          reason, priorities.get(reason), 3, "contract", request, request, now));
    };

    int backlog = 3 * batchSize + 1;
    for (int i = 0; i < backlog; i++) {
      enqueue.apply(RequestReason.POLICY_CHANGED, i);
    }
    // Keep eligible POLICY work in both statuses so SQL selection and the JVM merge must
    // agree on which class has precedence, even when a batch can be filled by either status.
    var policyRetries = inTransaction(() ->
        scans.claimTasks("replica-a", now, now.plusSeconds(30), batchSize));
    assertEquals(batchSize, policyRetries.size());
    for (var attempt : policyRetries) {
      assertTrue(scans.retryTask(
          attempt.id(), attempt.leaseToken(), now, "SCANNER_IO", "retry", now));
    }
    for (int i = 0; i < backlog; i++) {
      enqueue.apply(RequestReason.CONTENT_CHANGED, i);
      enqueue.apply(RequestReason.VULNERABILITY_DB_CHANGED, i);
    }
    long manual = enqueue.apply(RequestReason.MANUAL, 0);
    assertEquals(manual, inTransaction(() ->
        scans.claimTasks("replica-a", now, now.plusSeconds(30), 1)).getFirst().id());

    var automatic = Set.of(
        RequestReason.CONTENT_CHANGED, RequestReason.VULNERABILITY_DB_CHANGED,
        RequestReason.POLICY_CHANGED);
    for (int cycle = 0; cycle < 2; cycle++) {
      var observed = new HashSet<RequestReason>();
      for (int round = 0; round < automatic.size(); round++) {
        var batch = inTransaction(() ->
            scans.claimTasks("replica-a", now, now.plusSeconds(30), batchSize));
        assertEquals(batchSize, batch.size());
        var reasons = batch.stream().map(SecurityScanDao.ScanTask::requestReason)
            .collect(Collectors.toSet());
        assertEquals(1, reasons.size(), "the preferred queue can fill a complete batch");
        observed.addAll(reasons);
      }
      assertEquals(automatic, observed, "each automatic queue must advance in every three polls");
    }
  }

  @Test
  void securityScanningUsesIdlePolicyTurnsForNewUploads() {
    SecurityScanDao scans = stores().securityScanning();
    long repositoryId = createRepository("scan-recent", RepositoryFormat.MAVEN2);
    Instant now = Instant.parse("2026-07-24T12:00:00Z");
    var profile = scans.createProfile(new SecurityScanDao.ScanProfile(
        null, "recent-profile", true, "syft", "grype", List.of("vuln"), Map.of(),
        1048576, 1000, 10485760, 1048576, 2, 60, OciPlatformPolicy.REQUIRED_SET,
        List.of(), "8".repeat(64), 1, now, now));
    java.util.function.BiFunction<RequestReason, Integer, Long> enqueue = (reason, age) -> {
      String request = reason.name() + "-" + age;
      int priority = reason == RequestReason.CONTENT_CHANGED
          ? ScanTaskPriorities.CONTENT : ScanTaskPriorities.VULNERABILITY_DATABASE;
      return scans.createTask(new SecurityScanDao.TaskDraft(
          repositoryId, null, SubjectKind.ASSET_BLOB, "sha256:" + "1".repeat(64),
          1, profile.id(), 1, null, ScanStage.CATALOG_AND_MATCH,
          reason, priority, 3, "contract", request, request, now.minusSeconds(age)));
    };
    long oldest = enqueue.apply(RequestReason.CONTENT_CHANGED, 200000);
    enqueue.apply(RequestReason.CONTENT_CHANGED, 150000);
    long rematch = enqueue.apply(RequestReason.VULNERABILITY_DB_CHANGED, 300000);
    enqueue.apply(RequestReason.VULNERABILITY_DB_CHANGED, 250000);
    long recent = enqueue.apply(RequestReason.CONTENT_CHANGED, 60);
    enqueue.apply(RequestReason.CONTENT_CHANGED, 1);
    enqueue.apply(RequestReason.CONTENT_CHANGED, -30);

    Set<Long> observed = new HashSet<>();
    for (int round = 0; round < 3; round++) {
      observed.add(inTransaction(() ->
          scans.claimTasks("replica-a", now, now.plusSeconds(30), 1)).getFirst().id());
    }
    assertEquals(Set.of(oldest, rematch, recent), observed);
  }

  @Test
  void securityScanningPrioritizesContentEventsDuringRecentBackfill() {
    var scans = stores().securityScanning();
    var assets = stores().assets();
    long repo = createRepository("scan-event-priority", RepositoryFormat.MAVEN2);
    long store = stores().repositories().findById(repo).orElseThrow().blobStoreId();
    Instant now = Instant.parse("2026-07-24T12:00:00Z");
    var profile = scans.createProfile(new SecurityScanDao.ScanProfile(
        null, "event-profile", true, "syft", "grype", List.of("vuln"), Map.of(),
        1048576, 1000, 10485760, 1048576, 2, 60, OciPlatformPolicy.REQUIRED_SET,
        List.of(), "ab".repeat(32), 1, now, now));
    var config = scans.upsertRepositoryConfig(new SecurityScanDao.RepositoryScanConfig(
        repo, true, profile.id(), true, true, EnforcementMode.AUDIT, PolicyAction.ALLOW,
        PolicyAction.ALLOW, PolicyAction.ALLOW, null, null, 1, now, now));

    long blobId = assets.insertBlob(blob(store, "history.jar", "history"));
    List<Long> history = new ArrayList<>();
    for (int i = 0; i < 8; i++) {
      String path = "history/" + i + ".jar";
      history.add(assets.insertAsset(new AssetRecord(
          null, repo, null, blobId, RepositoryFormat.MAVEN2, path, PersistenceHashes.pathHash(path),
          "history.jar", "ARTIFACT", "application/java-archive", 42L, null, now.minusSeconds(100000), Map.of())));
    }
    assertEquals(8, scans.markRepositoryAssetsForBackfill(repo, 0, 10).markedAssets());
    long upload = insertPendingScanAsset(
        repo, assets.insertBlob(blob(store, "new.jar", "upload")), "new.jar", now);
    // A second backfill must leave a pending event intact.
    assertEquals(0, scans.markRepositoryAssetsForBackfill(repo, 0, 10).markedAssets());

    List<Long> candidates = new ArrayList<>();
    for (int round = 0; round < 9; round++) {
      candidates.add(inTransaction(() -> {
        var candidate = scans.claimCandidates(1).getFirst();
        long id = candidate.assetId();
        // All tasks are in the same 24-hour window. Keep claim order independent of
        // candidate order, as with tasks enqueued at different times by multiple replicas.
        Instant requested = id == upload ? now : now.minusSeconds(3600 - history.indexOf(id));
        scans.enqueueCandidateTask(new SecurityScanDao.TaskDraft(
            repo, id, SubjectKind.ASSET_BLOB, "sha256:" + "2".repeat(64), candidate.contentGeneration(),
            profile.id(), 1, null, ScanStage.CATALOG_AND_MATCH, RequestReason.CONTENT_CHANGED,
            ScanTaskPriorities.CONTENT, 3, "system", "event-" + id, null, requested), config);
        assertTrue(scans.markCandidateEnqueued(id, candidate.contentGeneration()));
        return id;
      }));
    }
    assertEquals(Set.of(upload, history.getFirst()), Set.copyOf(candidates.subList(0, 2)));

    List<Long> claimed = new ArrayList<>();
    for (int round = 0; round < 9; round++) {
      if (round == 3) {
        // The outbox can arrive after discovery created a task for the same binding.
        long delayed = history.getLast();
        var before = scans.findCandidate(delayed);
        assertEquals(0, scans.recordArtifactContentChange(delayed));
        assertEquals(0, scans.recordArtifactContentChange(delayed));
        assertEquals(before, scans.findCandidate(delayed));
      }
      var task = inTransaction(() ->
          scans.claimTasks("worker", now, now.plusSeconds(30), 1)).getFirst();
      assertEquals(1, task.attempts());
      claimed.add(task.assetId());
    }
    assertEquals(Set.of(upload, history.get(0), history.get(1)), Set.copyOf(claimed.subList(0, 3)));
    assertEquals(Set.of(history.getLast(), history.get(2), history.get(3)), Set.copyOf(claimed.subList(3, 6)));
    assertEquals(9, new HashSet<>(claimed).size());
    assertTrue(inTransaction(() -> scans.claimCandidates(1)).isEmpty());
  }

  @Test
  void securityScanningDefersCapacityWithoutSpendingAttempts() {
    SecurityScanDao scans = stores().securityScanning();
    long repositoryId = createRepository("scan-capacity", RepositoryFormat.MAVEN2);
    Instant now = Instant.parse("2026-07-24T12:00:00Z");
    var profile = scans.createProfile(new SecurityScanDao.ScanProfile(
        null, "capacity-profile", true, "syft", "grype", List.of("vuln"), Map.of(),
        1048576, 1000, 10485760, 1048576, 2, 60, OciPlatformPolicy.REQUIRED_SET,
        List.of(), "8".repeat(64), 1, now, now));
    long taskId = scans.createTask(new SecurityScanDao.TaskDraft(
        repositoryId, null, SubjectKind.ASSET_BLOB, "sha256:" + "9".repeat(64), 1,
        profile.id(), profile.revision(), null, ScanStage.CATALOG_AND_MATCH,
        RequestReason.MANUAL, 0, 2, "contract", null, null, now));

    var first = inTransaction(() -> scans.claimTasks("replica-a", now, now.plusSeconds(30), 1))
        .getFirst();
    assertEquals(taskId, first.id());
    assertTrue(scans.retryTask(
        taskId, first.leaseToken(), now.plusSeconds(5), "SCANNER_IO", "unavailable", now));
    assertEquals(1, scans.findTask(taskId).orElseThrow().attempts());

    String capacity = "SCANNER_CAPACITY_EXHAUSTED";
    String previousLease = first.leaseToken();
    for (int rejection = 0; rejection < 6; rejection++) {
      Instant claimedAt = now.plusSeconds(5 + rejection * 17L);
      Instant retryAt = claimedAt.plusSeconds(17);
      var claimed = inTransaction(
          () -> scans.claimTasks("replica-b", claimedAt, claimedAt.plusSeconds(30), 1)).getFirst();
      assertEquals(taskId, claimed.id());
      assertEquals(2, claimed.attempts());
      assertNotEquals(previousLease, claimed.leaseToken());
      assertFalse(scans.deferTaskForCapacity(
          taskId, previousLease, retryAt, capacity, "busy", claimedAt));
      assertTrue(scans.deferTaskForCapacity(
          taskId, claimed.leaseToken(), retryAt, capacity, "busy", claimedAt));
      assertFalse(scans.deferTaskForCapacity(
          taskId, claimed.leaseToken(), retryAt, capacity, "busy", claimedAt));

      var waiting = scans.findTask(taskId).orElseThrow();
      assertEquals(TaskStatus.RETRY_WAIT, waiting.status());
      assertEquals(1, waiting.attempts());
      assertEquals(retryAt, waiting.nextAttemptAt());
      assertEquals(capacity, waiting.lastErrorCode());
      assertNull(waiting.leaseToken());
      assertTrue(inTransaction(() -> scans.claimTasks(
          "replica-a", retryAt.minusSeconds(1), retryAt.plusSeconds(30), 1)).isEmpty());
      previousLease = claimed.leaseToken();
    }

    Instant resumedAt = now.plusSeconds(5 + 6 * 17L);
    var resumed = inTransaction(
        () -> scans.claimTasks("replica-a", resumedAt, resumedAt.plusSeconds(30), 1)).getFirst();
    assertEquals(taskId, resumed.id());
    assertEquals(2, resumed.attempts());
    assertTrue(scans.completeTask(taskId, resumed.leaseToken(), resumedAt));
    assertEquals(TaskStatus.SUCCEEDED, scans.findTask(taskId).orElseThrow().status());
  }

  @Test
  void securityScanningRecoversFinalAttemptsAndCleansUnreferencedHistory() {
    SecurityScanDao scans = stores().securityScanning();
    long repositoryId =
        createRepository("scan-lifecycle", RepositoryFormat.MAVEN2);
    long blobStoreId =
        stores().repositories().findById(repositoryId).orElseThrow().blobStoreId();
    Instant fixtureTime = Instant.parse("2026-07-24T12:00:00Z");
    long artifactBlobId = stores().assets().insertBlob(
        blob(blobStoreId, "scan/lifecycle.jar", "scan-lifecycle-artifact"));
    String path = "com/acme/lifecycle/1.0/lifecycle-1.0.jar";
    long assetId = stores().assets().insertAsset(new AssetRecord(
        null,
        repositoryId,
        null,
        artifactBlobId,
        RepositoryFormat.MAVEN2,
        path,
        PersistenceHashes.pathHash(path),
        "lifecycle-1.0.jar",
        "ARTIFACT",
        "application/java-archive",
        42L,
        null,
        fixtureTime,
        Map.of()));

    ArtifactChangeDao.ArtifactChange change =
        stores().artifactChanges().listAfter(0, 10).getFirst();
    advanceCursor("artifact_change:security_scan", change.id());
    advanceCursor("artifact_change:contract", change.id());
    assertEquals(
        change.id(),
        stores()
            .maintenanceCursors()
            .minimumLastSeenId("artifact_change:")
            .orElseThrow());
    ArtifactChangeDao.EventRange retainedRange =
        stores().artifactChanges().retainedRange().orElseThrow();
    assertEquals(change.id(), retainedRange.oldestId());
    assertEquals(change.id(), retainedRange.newestId());
    assertEquals(1, retainedRange.estimatedCount());
    assertEquals(1, stores().artifactChanges().deleteThrough(change.id(), 1));
    assertTrue(stores().artifactChanges().retainedRange().isEmpty());

    SecurityScanDao.ScanProfile profile = scans.createProfile(
        new SecurityScanDao.ScanProfile(
            null,
            "lifecycle-profile",
            true,
            "syft",
            "grype",
            List.of("vuln"),
            Map.of(),
            1024 * 1024,
            1000,
            10 * 1024 * 1024,
            1024 * 1024,
            2,
            60,
            OciPlatformPolicy.REQUIRED_SET,
            List.of("linux/amd64"),
            "7".repeat(64),
            1,
            fixtureTime,
            fixtureTime));
    SecurityScanDao.ScannerSnapshot snapshot =
        scans.insertSnapshotOrFindExisting(new SecurityScanDao.ScannerSnapshot(
            null,
            "contract-adapter",
            "v1",
            "grype",
            "0.1.0",
            "lifecycle-db",
            fixtureTime.minusSeconds(60),
            "8".repeat(64),
            "9".repeat(64),
            fixtureTime,
            true,
            Map.of()));
    long taskId = scans.createTask(new SecurityScanDao.TaskDraft(
        repositoryId,
        assetId,
        SubjectKind.ASSET_BLOB,
        "sha256:" + "6".repeat(64),
        1,
        profile.id(),
        profile.revision(),
        snapshot.id(),
        ScanStage.CATALOG_AND_MATCH,
        RequestReason.MANUAL,
        0,
        1,
        "contract",
        null,
        null,
        fixtureTime));
    SecurityScanDao.ScanTask finalAttempt = inTransaction(
        () -> scans.claimTasks(
                "replica-a",
                fixtureTime,
                fixtureTime.plusSeconds(30),
                1)
            .getFirst());
    assertEquals(1, finalAttempt.attempts());
    assertTrue(inTransaction(
            () -> scans.claimExpiredExhaustedTasks(
                "replica-b",
                fixtureTime.plusSeconds(29),
                fixtureTime.plusSeconds(59),
                1))
        .isEmpty());
    SecurityScanDao.ScanTask recovered = inTransaction(
        () -> scans.claimExpiredExhaustedTasks(
                "replica-b",
                fixtureTime.plusSeconds(31),
                fixtureTime.plusSeconds(61),
                1)
            .getFirst());
    assertEquals(1, recovered.attempts());
    assertNotEquals(finalAttempt.leaseToken(), recovered.leaseToken());
    assertTrue(scans.failTask(
        taskId,
        recovered.leaseToken(),
        "SCAN_ATTEMPTS_EXHAUSTED",
        "final lease expired",
        fixtureTime.plusSeconds(32)));

    SecurityScanDao.BackfillJob backfill =
        scans.createBackfillJob(repositoryId, "contract", fixtureTime);
    SecurityScanDao.BackfillJob claimedBackfill = inTransaction(
        () -> scans.claimBackfillJobs(
                "replica-a",
                fixtureTime,
                fixtureTime.plusSeconds(30),
                1)
            .getFirst());
    assertEquals(backfill.id(), claimedBackfill.id());
    assertEquals(1, claimedBackfill.attempts());
    assertTrue(scans.requeueBackfill(
        claimedBackfill.id(),
        claimedBackfill.leaseToken(),
        assetId,
        1,
        1,
        "deadlock",
        fixtureTime.plusSeconds(10),
        fixtureTime.plusSeconds(1)));
    assertTrue(inTransaction(
            () -> scans.claimBackfillJobs(
                "replica-b",
                fixtureTime.plusSeconds(9),
                fixtureTime.plusSeconds(39),
                1))
        .isEmpty());
    SecurityScanDao.BackfillJob retriedBackfill = inTransaction(
        () -> scans.claimBackfillJobs(
                "replica-b",
                fixtureTime.plusSeconds(10),
                fixtureTime.plusSeconds(40),
                1)
            .getFirst());
    assertEquals(2, retriedBackfill.attempts());
    assertEquals(assetId, retriedBackfill.cursorAssetId());
    assertTrue(scans.updateBackfillProgress(
        retriedBackfill.id(),
        retriedBackfill.leaseToken(),
        assetId,
        1,
        1,
        com.github.klboke.kkrepo.security.scan.ScanEnums.BackfillStatus.SUCCEEDED,
        null,
        null,
        fixtureTime.plusSeconds(11)));

    long sbomBlobId = stores().assets().insertBlob(
        blob(blobStoreId, "security/lifecycle-sbom.json", "lifecycle-sbom"));
    SecurityScanDao.Sbom sbom = scans.insertSbomOrFindExisting(
        new SecurityScanDao.Sbom(
            null,
            SubjectKind.ASSET_BLOB,
            "sha256:" + "6".repeat(64),
            null,
            "syft",
            "1.0.0",
            "a".repeat(64),
            "b".repeat(64),
            sbomBlobId,
            "c".repeat(64),
            "CycloneDX",
            "1.6",
            1,
            0,
            true,
            fixtureTime));
    long reportBlobId = stores().assets().insertBlob(
        blob(blobStoreId, "security/lifecycle-report.json", "lifecycle-report"));
    SecurityScanDao.ScanRun run = scans.insertRunOrFindExisting(
        new SecurityScanDao.ScanRun(
            null,
            taskId,
            sbom.id(),
            snapshot.id(),
            "d".repeat(64),
            "e".repeat(64),
            ScanState.COMPLETE,
            ScanCompleteness.COMPLETE,
            reportBlobId,
            "f".repeat(64),
            0,
            0,
            0,
            0,
            0,
            0,
            0,
            Severity.UNKNOWN,
            fixtureTime,
            fixtureTime.plusSeconds(1),
            fixtureTime.plusSeconds(1)));
    assertTrue(stores().blobReferences().isReferenced(sbomBlobId));
    assertTrue(stores().blobReferences().isReferenced(reportBlobId));

    Instant cutoff = Instant.now().plusSeconds(60);
    SecurityScanDao.RetentionResult retained =
        scans.cleanupRetainedData(cutoff, cutoff, 50);

    assertEquals(1, retained.taskCount());
    assertEquals(1, retained.backfillJobCount());
    assertEquals(0, retained.runSubjectCount());
    assertEquals(1, retained.runCount());
    assertEquals(1, retained.sbomCount());
    assertEquals(1, retained.scannerSnapshotCount());
    assertEquals(5, retained.total());
    assertTrue(scans.findRun(run.id()).isEmpty());
    assertTrue(scans.findSbom(sbom.id()).isEmpty());
    assertTrue(scans.findScannerSnapshot(snapshot.id()).isEmpty());
    assertFalse(stores().blobReferences().isReferenced(sbomBlobId));
    assertFalse(stores().blobReferences().isReferenced(reportBlobId));
  }

  @Test
  void securityBackfillWaitsForLockedAssetsInsteadOfSkippingTheirCursor() throws Exception {
    long repositoryId = createRepository("scan-backfill-lock", RepositoryFormat.MAVEN2);
    long blobStoreId = stores().repositories().findById(repositoryId).orElseThrow().blobStoreId();
    Instant now = Instant.parse("2026-07-24T14:00:00Z");
    long blobId = stores().assets().insertBlob(
        blob(blobStoreId, "scan/locked-app.jar", "scan-locked-artifact"));
    String path = "locked/app.jar";
    long assetId = stores().assets().insertAsset(new AssetRecord(
        null,
        repositoryId,
        null,
        blobId,
        RepositoryFormat.MAVEN2,
        path,
        PersistenceHashes.pathHash(path),
        "app.jar",
        "ARTIFACT",
        "application/java-archive",
        42L,
        null,
        now,
        Map.of()));
    CountDownLatch rowLocked = new CountDownLatch(1);
    CountDownLatch releaseWriter = new CountDownLatch(1);

    try (var executor = Executors.newFixedThreadPool(2)) {
      var writer = executor.submit(() -> inTransaction(() -> {
        assertEquals(
            assetId,
            stores().assets().claimStaleAssetsByPrefix(
                repositoryId, "locked/", now.plusSeconds(1), 1).getFirst().id());
        rowLocked.countDown();
        await(releaseWriter);
        return null;
      }));
      assertTrue(rowLocked.await(30, java.util.concurrent.TimeUnit.SECONDS));

      var backfill = executor.submit(() -> inTransaction(() ->
          stores().securityScanning().markRepositoryAssetsForBackfill(repositoryId, 0, 100)));

      assertThrows(
          java.util.concurrent.TimeoutException.class,
          () -> backfill.get(250, java.util.concurrent.TimeUnit.MILLISECONDS),
          "a cursor page must wait for a locked asset rather than skip and complete past it");
      releaseWriter.countDown();
      writer.get(30, java.util.concurrent.TimeUnit.SECONDS);
      SecurityScanDao.BackfillPage page =
          backfill.get(30, java.util.concurrent.TimeUnit.SECONDS);
      assertEquals(1, page.scannedAssets());
      assertEquals(assetId, page.nextAssetId());
      assertTrue(page.complete());
      assertEquals(
          assetId,
          stores().securityScanning().findCandidate(assetId).orElseThrow().assetId());
    } finally {
      releaseWriter.countDown();
    }
  }

  @Test
  void repositoryAssetLookupReturnsTheSourceTypeAndCurrentBlob() {
    var assets = stores().assets();
    assertTrue(assets.findRepositoryAssetById(Long.MAX_VALUE).isEmpty());
    for (RepositoryType type : RepositoryType.values()) {
      long repo = createRepository("scan-source-" + type.name(), RepositoryFormat.MAVEN2, type);
      long store = stores().repositories().findById(repo).orElseThrow().blobStoreId();
      long blob = assets.insertBlob(blob(store, "source.jar", "source-content"));
      String path = "content/source.jar";
      long asset = assets.insertAsset(new AssetRecord(null, repo, null, blob, RepositoryFormat.MAVEN2,
          path, PersistenceHashes.pathHash(path), "source.jar", "ARTIFACT", "application/java-archive",
          42L, null, Instant.now(), Map.of()));
      var source = assets.findRepositoryAssetById(asset).orElseThrow();
      assertEquals(type, source.repositoryType());
      assertEquals(repo, source.content().asset().repositoryId());
      assertEquals(blob, source.content().blob().id());
    }
  }

  @Test
  void scanTaskClaimSkipsAssetLockedByCandidateFold() throws Exception {
    var scans = stores().securityScanning();
    var assets = stores().assets();
    long repository = createRepository("scan-claim-lock", RepositoryFormat.MAVEN2);
    long store = stores().repositories().findById(repository).orElseThrow().blobStoreId();
    long original = assets.insertBlob(blob(store, "scan/original", "original"));
    long replacement = assets.insertBlob(blob(store, "scan/replacement", "replacement"));
    Instant now = Instant.parse("2026-07-24T14:30:00Z");
    String path = "scan/busy.jar";
    long asset = insertPendingScanAsset(repository, original, path, now);
    long available = insertPendingScanAsset(repository, original, "scan/available.jar", now);
    var profile = scans.createProfile(new SecurityScanDao.ScanProfile(
        null, "claim-lock", true, "syft", "grype", List.of("vuln"), Map.of(),
        1048576, 1000, 10485760, 1048576, 2, 60, OciPlatformPolicy.REQUIRED_SET,
        List.of(), "4".repeat(64), 1, now, now));
    assets.updateAssetBlobBinding(asset, replacement, "application/java-archive", 42, now);

    long group = createRepository("scan-claim-group", RepositoryFormat.MAVEN2, RepositoryType.GROUP);
    var effectiveConfig = scans.upsertRepositoryConfig(new SecurityScanDao.RepositoryScanConfig(
        group, true, profile.id(), true, true, EnforcementMode.ENFORCE, PolicyAction.BLOCK,
        PolicyAction.BLOCK, PolicyAction.ALLOW, 3600L, null, 1, now, now));
    ToLongFunction<SecurityScanDao.ScanCandidate> enqueue = candidate -> {
      var draft = new SecurityScanDao.TaskDraft(
          repository, candidate.assetId(), SubjectKind.ASSET_BLOB, "sha256:" + "2".repeat(64),
          candidate.contentGeneration(), profile.id(), 1, null, ScanStage.CATALOG_AND_MATCH,
          RequestReason.CONTENT_CHANGED, ScanTaskPriorities.CONTENT, 3, "contract",
          "claim-" + candidate.assetId(), null, now);
      long task = scans.enqueueCandidateTask(draft, effectiveConfig);
      var pending = scans.findAssetState(candidate.assetId(), profile.id()).orElseThrow();
      assertEquals(PolicyDecision.BLOCK_PENDING, pending.policyDecision());
      assertEquals(1, pending.version(), "first pending projection must be written once");
      assertEquals(task, scans.enqueueCandidateTask(draft, effectiveConfig));
      assertTrue(scans.markCandidateEnqueued(candidate.assetId(), candidate.contentGeneration()));
      return task;
    };
    var invalidTask = new SecurityScanDao.TaskDraft(
        repository, asset, SubjectKind.ASSET_BLOB, "sha256:" + "2".repeat(64), 1, profile.id(), 1,
        Long.MAX_VALUE, ScanStage.CATALOG_AND_MATCH, RequestReason.CONTENT_CHANGED,
        ScanTaskPriorities.CONTENT, 3, "contract", "missing-snapshot", null, now);
    assertThrows(IllegalArgumentException.class,
        () -> inTransaction(() -> scans.enqueueCandidateTask(invalidTask, null)));
    assertThrows(DataIntegrityViolationException.class,
        () -> inTransaction(() -> scans.enqueueCandidateTask(invalidTask, effectiveConfig)));
    assertTrue(scans.findAssetState(asset, profile.id()).isEmpty(),
        "a failed task insert must roll back its pending projection");

    CountDownLatch parentLocked = new CountDownLatch(1);
    CountDownLatch claimFinished = new CountDownLatch(1);
    try (var threads = Executors.newFixedThreadPool(2)) {
      var fold = threads.submit(() -> inTransaction(() -> {
        // Pause with the same parent lock recordArtifactContentChange takes before its UPDATE.
        assets.findAssetByPathForUpdate(repository, path).orElseThrow();
        parentLocked.countDown();
        await(claimFinished);
        return scans.recordArtifactContentChange(asset);
      }));
      var worker = threads.submit(() -> inTransaction(() -> {
        await(parentLocked);
        var candidates = scans.claimCandidates(1);
        claimFinished.countDown();
        return enqueue.applyAsLong(candidates.getFirst());
      }));
      assertEquals(1, fold.get(10, java.util.concurrent.TimeUnit.SECONDS));
      long availableTask = worker.get(10, java.util.concurrent.TimeUnit.SECONDS);
      assertEquals(available, scans.findTask(availableTask).orElseThrow().assetId());
    }
    assertThrows(IllegalStateException.class, () -> inTransaction(() -> {
      var candidate = scans.claimCandidates(1).getFirst();
      var obsolete = new SecurityScanDao.TaskDraft(
          repository, candidate.assetId(), SubjectKind.ASSET_BLOB, "sha256:" + "2".repeat(64),
          candidate.contentGeneration() - 1, profile.id(), 1, null, ScanStage.CATALOG_AND_MATCH,
          RequestReason.CONTENT_CHANGED, ScanTaskPriorities.CONTENT, 3, "contract", "obsolete", null, now);
      return scans.enqueueCandidateTask(obsolete, effectiveConfig);
    }));
    assertTrue(scans.findAssetState(asset, profile.id()).isEmpty(),
        "an obsolete generation must not create the first pending projection");

    long task = inTransaction(() -> {
      var candidate = scans.claimCandidates(1).getFirst();
      assertEquals(asset, candidate.assetId());
      assertEquals(replacement, candidate.assetBlobId());
      return enqueue.applyAsLong(candidate);
    });
    assertEquals(2, scans.findTask(task).orElseThrow().contentGeneration());

    // Explicit idempotency keys can identify a retry even when it has a different dedupe key.
    java.util.function.Function<String, Long> keyedRequest = uuid -> inTransaction(() ->
        scans.enqueueCandidateTask(new SecurityScanDao.TaskDraft(repository, asset,
            SubjectKind.ASSET_BLOB, "sha256:" + "2".repeat(64), 2, profile.id(), 1, null,
            ScanStage.CATALOG_AND_MATCH, RequestReason.CONTENT_CHANGED, ScanTaskPriorities.CONTENT,
            3, "contract", uuid, "stable-key", now), effectiveConfig));
    assertEquals(keyedRequest.apply("keyed-first"), keyedRequest.apply("keyed-retry"));
  }

  private long insertPendingScanAsset(long repository, long blob, String path, Instant now) {
    long asset = stores().assets().insertAsset(new AssetRecord(
        null, repository, null, blob, RepositoryFormat.MAVEN2, path, PersistenceHashes.pathHash(path),
        path.substring(path.lastIndexOf('/') + 1), "ARTIFACT", "application/java-archive",
        42L, null, now, Map.of()));
    assertEquals(1, inTransaction(() -> stores().securityScanning().recordArtifactContentChange(asset)));
    return asset;
  }

  @Test
  void securityArtifactChangeFoldDefersInsteadOfBlockingForegroundAssetLocks()
      throws Exception {
    long repositoryId = createRepository("scan-event-lock", RepositoryFormat.MAVEN2);
    long blobStoreId = stores().repositories().findById(repositoryId).orElseThrow().blobStoreId();
    Instant now = Instant.parse("2026-07-24T14:30:00Z");
    long blobId = stores().assets().insertBlob(
        blob(blobStoreId, "scan/event-lock.jar", "scan-event-lock-artifact"));
    String path = "locked/event-lock.jar";
    long assetId = stores().assets().insertAsset(new AssetRecord(
        null,
        repositoryId,
        null,
        blobId,
        RepositoryFormat.MAVEN2,
        path,
        PersistenceHashes.pathHash(path),
        "event-lock.jar",
        "ARTIFACT",
        "application/java-archive",
        42L,
        null,
        now,
        Map.of()));
    CountDownLatch rowLocked = new CountDownLatch(1);
    CountDownLatch releaseWriter = new CountDownLatch(1);

    try (var executor = Executors.newFixedThreadPool(2)) {
      var writer = executor.submit(() -> inTransaction(() -> {
        assertEquals(
            assetId,
            stores().assets().claimStaleAssetsByPrefix(
                repositoryId, "locked/", now.plusSeconds(1), 1).getFirst().id());
        rowLocked.countDown();
        await(releaseWriter);
        return null;
      }));
      assertTrue(rowLocked.await(30, java.util.concurrent.TimeUnit.SECONDS));

      var fold = executor.submit(() ->
          inTransaction(() -> stores().securityScanning().recordArtifactContentChange(assetId)));
      ExecutionException deferred = assertThrows(
          ExecutionException.class,
          () -> fold.get(5, java.util.concurrent.TimeUnit.SECONDS),
          "artifact-change folding must defer rather than wait on a foreground asset lock");
      assertTrue(
          deferred.getCause() instanceof CannotAcquireLockException,
          () -> "unexpected contention failure: " + deferred.getCause());

      releaseWriter.countDown();
      writer.get(30, java.util.concurrent.TimeUnit.SECONDS);
      assertEquals(
          1,
          inTransaction(
              () -> stores().securityScanning().recordArtifactContentChange(assetId)));
    } finally {
      releaseWriter.countDown();
    }
  }

  @Test
  void ansibleGalaxyRegistryStateIsImmutableFencedAndSharedAcrossReplicas() {
    long repositoryId = createRepository("ansible-hosted", RepositoryFormat.ANSIBLEGALAXY);
    long proxyRepositoryId = createRepository(
        "ansible-proxy", RepositoryFormat.ANSIBLEGALAXY, RepositoryType.PROXY);
    long groupRepositoryId = createRepository(
        "ansible-group", RepositoryFormat.ANSIBLEGALAXY, RepositoryType.GROUP);
    stores().repositories().addMember(groupRepositoryId, repositoryId, 0);
    long blobStoreId = stores().repositories().findById(repositoryId).orElseThrow().blobStoreId();
    Instant now = Instant.parse("2026-07-21T08:00:00Z");

    long componentId = stores().components().upsertReturningId(component(
        repositoryId, RepositoryFormat.ANSIBLEGALAXY, "acme", "tools", "1.2.3",
        Map.of("kind", "ansible-collection"), now));
    long blobId = stores().assets().insertBlob(
        blob(blobStoreId, "ansible/acme-tools-1.2.3.tar.gz", "ansible-artifact-ref"));
    String path = "api/v3/plugin/ansible/content/published/collections/artifacts/"
        + "acme-tools-1.2.3.tar.gz";
    long assetId = stores().assets().insertAsset(new AssetRecord(
        null, repositoryId, componentId, blobId, RepositoryFormat.ANSIBLEGALAXY, path,
        PersistenceHashes.pathHash(path), "acme-tools-1.2.3.tar.gz", "collection-artifact",
        "application/octet-stream", 42L, null, now, Map.of()));

    AnsibleGalaxyRegistryDao registry = stores().ansibleGalaxyRegistry();
    AnsibleGalaxyRegistryDao.CollectionVersion fixture =
        new AnsibleGalaxyRegistryDao.CollectionVersion(
            null, repositoryId, componentId, assetId, "acme", "acme", "tools", "tools",
            "1.2.3", "1.2.3", "acme-tools-1.2.3.tar.gz", "a".repeat(64), 42L,
            Map.of("authors", List.of("kkrepo")),
            Map.of("community.general", ">=8.0.0,<9.0.0"), ">=2.16", "HOSTED",
            "11111111-1111-1111-1111-111111111111", 0L,
            AnsibleGalaxyRegistryDao.VERSION_READY, now, now, now);
    AnsibleGalaxyRegistryDao.CollectionVersion stored =
        inTransaction(() -> registry.insertVersion(fixture));
    long revision = stored.revision();

    assertNotNull(stored.id());
    assertTrue(revision > 0L);
    assertEquals("11111111-1111-1111-1111-111111111111", stored.importTaskId());
    assertEquals("1.2.3", registry.findVersion(
        repositoryId, "acme", "tools", "1.2.3").orElseThrow().versionOriginal());
    assertEquals(List.of("1.2.3"), registry.listVersions(repositoryId, "acme", "tools")
        .stream().map(AnsibleGalaxyRegistryDao.CollectionVersion::versionNormalized).toList());
    assertEquals(
        List.of("1.2.3"), registry.listVersionNames(repositoryId, "acme", "tools"));
    assertEquals(stored.artifactAssetId(),
        registry.findArtifactByVersionId(stored.id()).orElseThrow().artifactAssetId());
    assertEquals(stored.id(), registry.findArtifactByFilename(
        repositoryId, stored.artifactFilename()).orElseThrow().versionId());
    assertEquals(revision,
        registry.currentRepositoryRevisions(List.of(repositoryId, proxyRepositoryId))
            .get(repositoryId));
    assertTrue(registry.publishedArtifacts(List.of()).isEmpty());
    assertEquals(Map.of(componentId, registry.findArtifactByVersionId(stored.id()).orElseThrow()),
        registry.publishedArtifacts(List.of(componentId, Long.MAX_VALUE)));
    long revisionBeforeDuplicate = registry.currentRepositoryRevision(repositoryId);
    assertThrows(RuntimeException.class,
        () -> inTransaction(() -> registry.insertVersion(fixture)));
    assertEquals(revisionBeforeDuplicate, registry.currentRepositoryRevision(repositoryId),
        "a rejected immutable insert must roll back its speculative revision");

    AnsibleGalaxyRegistryDao.Signature signature = registry.insertSignature(
        new AnsibleGalaxyRegistryDao.Signature(
            null, stored.id(), null, "b".repeat(64), "fingerprint", "HOSTED", now));
    assertNotNull(signature.id());
    assertEquals("fingerprint", registry.listSignatures(stored.id()).getFirst().keyFingerprint());

    String taskId = "11111111-2222-3333-4444-555555555555";
    registry.createTask(new AnsibleGalaxyRegistryDao.ImportTask(
        taskId, repositoryId, "alice", AnsibleGalaxyRegistryDao.TASK_WAITING, List.of(),
        null, null, "acme", "tools", "1.2.4", "acme-tools-1.2.4.tar.gz",
        "c".repeat(64), null, assetId, 0, null, null, 0L, now, null, null, now));
    Instant leaseNow = Instant.now();
    AnsibleGalaxyRegistryDao.ImportTask claimed = registry.claimTasks(
        "replica-a", leaseNow.plusSeconds(30), leaseNow, 10).getFirst();
    assertEquals(1, claimed.attemptCount());
    assertTrue(registry.claimTask(
        taskId, "replica-b", leaseNow.plusSeconds(30), leaseNow).isEmpty());
    assertThrows(IllegalArgumentException.class, () -> registry.renewTaskLease(
        taskId, "replica-a", claimed.fencingToken(), Instant.EPOCH));
    Instant renewedUntil = Instant.now().plusSeconds(60);
    assertFalse(registry.renewTaskLease(
        taskId, "replica-a", claimed.fencingToken() + 1, renewedUntil));
    assertTrue(registry.renewTaskLease(
        taskId, "replica-a", claimed.fencingToken(), renewedUntil));
    assertFalse(registry.finishTask(
        taskId, "replica-a", claimed.fencingToken() + 1,
        AnsibleGalaxyRegistryDao.TASK_COMPLETED, List.of(), null, null,
        "acme", "tools", "1.2.4", "acme-tools-1.2.4.tar.gz", "c".repeat(64),
        now.plusSeconds(2)));
    assertTrue(registry.finishTask(
        taskId, "replica-a", claimed.fencingToken(),
        AnsibleGalaxyRegistryDao.TASK_COMPLETED,
        List.of(Map.of("level", "INFO", "message", "imported")), null, null,
        "acme", "tools", "1.2.4", "acme-tools-1.2.4.tar.gz", "c".repeat(64),
        now.plusSeconds(2)));
    assertEquals(AnsibleGalaxyRegistryDao.TASK_COMPLETED,
        registry.findTask(taskId).orElseThrow().state());

    String requestTaskId = "22222222-3333-4444-5555-666666666666";
    Instant requestClaimedAt = now.plusSeconds(10);
    AnsibleGalaxyRegistryDao.ImportTask requestClaimed = registry.createClaimedTask(
        new AnsibleGalaxyRegistryDao.ImportTask(
            requestTaskId, repositoryId, "bob", AnsibleGalaxyRegistryDao.TASK_WAITING,
            List.of(), null, null, "acme", "tools", "1.2.5",
            "acme-tools-1.2.5.tar.gz", "d".repeat(64), null, assetId, 0,
            null, null, 0L, requestClaimedAt, null, null, requestClaimedAt),
        "request-replica", requestClaimedAt.plusSeconds(30), requestClaimedAt);
    assertEquals(AnsibleGalaxyRegistryDao.TASK_RUNNING, requestClaimed.state());
    assertEquals("request-replica", requestClaimed.leaseOwner());
    assertEquals(1, requestClaimed.attemptCount());
    assertEquals(1L, requestClaimed.fencingToken());
    assertEquals(requestClaimedAt, requestClaimed.startedAt());
    assertFalse(registry.listClaimableTasks(requestClaimedAt.plusSeconds(1), 10).stream()
        .anyMatch(task -> requestTaskId.equals(task.taskId())));
    assertTrue(registry.claimTask(
        requestTaskId, "recovery-replica", requestClaimedAt.plusSeconds(40),
        requestClaimedAt.plusSeconds(1)).isEmpty());
    AnsibleGalaxyRegistryDao.ImportTask recovered = registry.claimTask(
        requestTaskId, "recovery-replica", requestClaimedAt.plusSeconds(70),
        requestClaimedAt.plusSeconds(31)).orElseThrow();
    assertEquals(2, recovered.attemptCount());
    assertEquals(2L, recovered.fencingToken());

    long firstProxyStateRevision = registry.upsertProxyState(
        new AnsibleGalaxyRegistryDao.ProxyVersionState(
            proxyRepositoryId, "acme", "tools", "1.2.3", "acme-tools-1.2.3.tar.gz",
            "https://galaxy.example/v3/collections/acme/tools/versions/1.2.3/",
            "https://cdn.example/acme-tools-1.2.3.tar.gz", "a".repeat(64), "etag-one",
            now.toString(), now.plusSeconds(60), now, null, null,
            Map.of("version", "1.2.3"), 0L, now));
    long secondProxyStateRevision = registry.upsertProxyState(
        new AnsibleGalaxyRegistryDao.ProxyVersionState(
            proxyRepositoryId, "acme", "tools", "1.2.3", "acme-tools-1.2.3.tar.gz",
            "https://galaxy.example/v3/collections/acme/tools/versions/1.2.3/",
            "https://cdn.example/acme-tools-1.2.3.tar.gz", "a".repeat(64), "etag-two",
            now.toString(), now.plusSeconds(120), now.plusSeconds(1), null, null,
            Map.of("version", "1.2.3", "signatures", List.of()), 0L, now.plusSeconds(1)));
    assertTrue(secondProxyStateRevision > firstProxyStateRevision);
    assertEquals("etag-two", registry.findProxyState(
        proxyRepositoryId, "acme", "tools", "1.2.3").orElseThrow().metadataEtag());
    assertEquals(secondProxyStateRevision, registry.findProxyState(
        proxyRepositoryId, "acme", "tools", "1.2.3").orElseThrow().revision());
    Instant revalidatedAt = now.plusSeconds(2);
    assertTrue(registry.touchProxyState(
        proxyRepositoryId, "acme", "tools", "1.2.3", "etag-three", null,
        now.plusSeconds(180), revalidatedAt));
    assertEquals("etag-three", registry.findProxyState(
        proxyRepositoryId, "acme", "tools", "1.2.3").orElseThrow().metadataEtag());
    assertEquals("1.2.3", registry.findProxyStateByArtifactFilename(
        proxyRepositoryId, "acme-tools-1.2.3.tar.gz").orElseThrow().versionNormalized());

    long inventoryRevision = registry.replaceProxyInventory(
        new AnsibleGalaxyRegistryDao.ProxyInventory(
            proxyRepositoryId, "acme", "tools", now.plusSeconds(60), now, 0L, 2, now),
        List.of("1.2.3", "2.0.0", "2.0.0"));
    assertEquals(2, registry.findProxyInventory(
        proxyRepositoryId, "acme", "tools").orElseThrow().versionCount());
    assertEquals(inventoryRevision, registry.findProxyInventory(
        proxyRepositoryId, "acme", "tools").orElseThrow().revision());
    assertEquals(List.of("1.2.3", "2.0.0"), registry.listProxyInventoryVersionNames(
        proxyRepositoryId, "acme", "tools"));
    assertTrue(registry.touchProxyInventory(
        proxyRepositoryId, "acme", "tools", now.plusSeconds(120), now.plusSeconds(1)));
    assertEquals(
        Map.of(proxyRepositoryId, now.plusSeconds(120)),
        registry.currentProxyInventoryCacheUntil(
            List.of(repositoryId, proxyRepositoryId), "acme", "tools"));
    assertTrue(registry.currentProxyInventoryCacheUntil(
        List.of(), "acme", "tools").isEmpty());

    long groupRevision = registry.nextGroupConfigRevision(groupRepositoryId);
    assertTrue(groupRevision > 0L);
    assertEquals(groupRevision, registry.currentGroupConfigRevision(groupRepositoryId));
    assertEquals(groupRevision,
        registry.currentGroupConfigRevisions(List.of(groupRepositoryId)).get(groupRepositoryId));
    assertTrue(registry.bindGroupSourceIfCurrent(new AnsibleGalaxyRegistryDao.GroupBinding(
        groupRepositoryId, "acme", "tools", "1.2.3", repositoryId, stored.id(),
        stored.artifactFilename(), revision, groupRevision, stored.artifactSha256(), now, now)));
    assertEquals(repositoryId, registry.findGroupBinding(
        groupRepositoryId, "acme", "tools", "1.2.3").orElseThrow().memberRepositoryId());
    assertEquals(stored.id(), registry.findGroupBindingByArtifactFilename(
        groupRepositoryId, stored.artifactFilename()).orElseThrow().memberVersionId());
    assertEquals(stored.artifactSha256(), registry.currentCoordinateSha256(
        groupRepositoryId, "acme", "tools", "1.2.3").orElseThrow());

    AnsibleGalaxyRegistryDao.Lease firstLease = registry.tryAcquireLease(
        "ansible:" + repositoryId + ":artifact:acme:tools:1.2.3",
        "replica-a", Instant.now().plusSeconds(30)).orElseThrow();
    assertTrue(registry.tryAcquireLease(
        firstLease.leaseKey(), "replica-b", Instant.now().plusSeconds(30)).isEmpty());
    assertTrue(registry.renewLease(
        firstLease.leaseKey(), firstLease.owner(), firstLease.fencingToken(),
        Instant.now().plusSeconds(60)));
    registry.releaseLease(
        firstLease.leaseKey(), firstLease.owner(), firstLease.fencingToken());
    AnsibleGalaxyRegistryDao.Lease secondLease = registry.tryAcquireLease(
        firstLease.leaseKey(), "replica-b", Instant.now().plusSeconds(30)).orElseThrow();
    assertTrue(secondLease.fencingToken() > firstLease.fencingToken());

    long repositoryRevisionBeforeDelete = registry.currentRepositoryRevision(repositoryId);
    long groupRevisionBeforeDelete = registry.currentRepositoryRevision(groupRepositoryId);
    assertFalse(inTransaction(() -> registry.deleteVersion(
        repositoryId, stored.id(), assetId + 1)));
    assertTrue(registry.findVersionById(stored.id()).isPresent());
    assertTrue(inTransaction(() -> registry.deleteVersion(
        repositoryId, stored.id(), assetId)));
    assertTrue(registry.findVersionById(stored.id()).isEmpty());
    assertTrue(registry.listSignatures(stored.id()).isEmpty());
    assertTrue(registry.findGroupBinding(
        groupRepositoryId, "acme", "tools", "1.2.3").isEmpty());
    assertTrue(registry.currentRepositoryRevision(repositoryId) > repositoryRevisionBeforeDelete);
    assertTrue(registry.currentRepositoryRevision(groupRepositoryId) > groupRevisionBeforeDelete);
    assertEquals(1, stores().assets().deleteAssetById(assetId));

    long proxyBlobStoreId = stores().repositories()
        .findById(proxyRepositoryId).orElseThrow().blobStoreId();
    long metadataGroupRevision = registry.currentGroupConfigRevision(groupRepositoryId);
    long proxyMetadataRevision = registry.currentRepositoryRevision(proxyRepositoryId);
    assertTrue(registry.bindGroupSourceIfCurrent(new AnsibleGalaxyRegistryDao.GroupBinding(
        groupRepositoryId, "acme", "tools", "1.2.3", proxyRepositoryId, null,
        "acme-tools-1.2.3.tar.gz", proxyMetadataRevision, metadataGroupRevision,
        "a".repeat(64), now, now)));
    AnsibleGalaxyRegistryDao.GroupBinding metadataBinding = registry.findGroupBindingByArtifactFilename(
        groupRepositoryId, "acme-tools-1.2.3.tar.gz").orElseThrow();
    assertNull(metadataBinding.memberVersionId());
    assertEquals(proxyRepositoryId, metadataBinding.memberRepositoryId());

    long proxyComponentId = stores().components().upsertReturningId(component(
        proxyRepositoryId, RepositoryFormat.ANSIBLEGALAXY, "acme", "tools", "1.2.3",
        Map.of("kind", "ansible-collection"), now));
    long proxyBlobId = stores().assets().insertBlob(
        blob(proxyBlobStoreId, "ansible/proxy-acme-tools-1.2.3.tar.gz", "ansible-proxy-ref"));
    long proxyAssetId = stores().assets().insertAsset(new AssetRecord(
        null, proxyRepositoryId, proxyComponentId, proxyBlobId,
        RepositoryFormat.ANSIBLEGALAXY, path, PersistenceHashes.pathHash(path),
        "acme-tools-1.2.3.tar.gz", "collection-artifact", "application/octet-stream",
        42L, null, now, Map.of()));
    AnsibleGalaxyRegistryDao.CollectionVersion proxyVersion = inTransaction(() ->
        registry.insertVersion(new AnsibleGalaxyRegistryDao.CollectionVersion(
            null, proxyRepositoryId, proxyComponentId, proxyAssetId,
            "acme", "acme", "tools", "tools", "1.2.3", "1.2.3",
            "acme-tools-1.2.3.tar.gz", "a".repeat(64), 42L, Map.of(), Map.of(),
            ">=2.16", "PROXY", 0L, AnsibleGalaxyRegistryDao.VERSION_READY,
            now, now, now)));
    long proxyRevision = proxyVersion.revision();
    assertTrue(registry.bindGroupSourceIfCurrent(new AnsibleGalaxyRegistryDao.GroupBinding(
        groupRepositoryId, "acme", "tools", "1.2.3", proxyRepositoryId, proxyVersion.id(),
        proxyVersion.artifactFilename(), proxyRevision, metadataGroupRevision,
        proxyVersion.artifactSha256(), now, now)));
    assertEquals(proxyVersion.id(), registry.findGroupBindingByArtifactFilename(
        groupRepositoryId, proxyVersion.artifactFilename()).orElseThrow().memberVersionId());
    assertTrue(inTransaction(() -> registry.deleteVersion(
        proxyRepositoryId, proxyVersion.id(), proxyAssetId)));
    assertTrue(registry.findProxyState(
        proxyRepositoryId, "acme", "tools", "1.2.3").isEmpty());
    assertEquals(1, stores().assets().deleteAssetById(proxyAssetId));

    registry.upsertProxyState(new AnsibleGalaxyRegistryDao.ProxyVersionState(
        proxyRepositoryId, "acme", "missing", "9.9.9", null, null, null, null,
        null, null, null, now, 404, now.plusSeconds(1), Map.of(), 1L, now));
    registry.replaceProxyInventory(new AnsibleGalaxyRegistryDao.ProxyInventory(
        proxyRepositoryId, "acme", "stale", now.minusSeconds(2), now.minusSeconds(2),
        0L, 1, now.minusSeconds(2)), List.of("1.0.0"));
    assertEquals(2, registry.deleteExpiredProxyCache(
        now.plusSeconds(2), now.minusSeconds(1), 100));
    assertTrue(registry.findProxyInventory(proxyRepositoryId, "acme", "stale").isEmpty());
    assertEquals(1, registry.deleteTerminalTasksBefore(now.plusSeconds(3), 100));
    registry.releaseLease(
        secondLease.leaseKey(), secondLease.owner(), secondLease.fencingToken());
    assertEquals(1, registry.deleteExpiredLeasesBefore(Instant.now().plusSeconds(1), 100));
  }

  @Test
  void ansibleImportCoordinatesAreReservedAcrossConcurrentReplicas() throws Exception {
    long repositoryId = createRepository(
        "ansible-reservation-hosted", RepositoryFormat.ANSIBLEGALAXY);
    AnsibleGalaxyRegistryDao registry = stores().ansibleGalaxyRegistry();
    Instant now = Instant.parse("2026-07-22T03:00:00Z");
    CyclicBarrier transactionsReady = new CyclicBarrier(2);
    List<Callable<Boolean>> attempts = List.of(
        () -> createAnsibleTaskReservation(
            registry, ansibleImportTask(
                "33333333-4444-5555-6666-777777777777", repositoryId, now),
            transactionsReady),
        () -> createAnsibleTaskReservation(
            registry, ansibleImportTask(
                "44444444-5555-6666-7777-888888888888", repositoryId, now),
            transactionsReady));

    List<Boolean> outcomes = invokeConcurrently(attempts, 2);

    assertEquals(1L, outcomes.stream().filter(Boolean::booleanValue).count());
    AnsibleGalaxyRegistryDao.ImportTask winner = registry.listClaimableTasks(
            now.plusSeconds(1), 100).stream()
        .filter(task -> task.repositoryId() == repositoryId)
        .findFirst()
        .orElseThrow();
    assertEquals(winner.taskId(), registry.findActiveTaskId(
        repositoryId, "acme", "tools", "2.0.0").orElseThrow());
    AnsibleGalaxyRegistryDao.ImportTask claimed = registry.claimTask(
        winner.taskId(), "reservation-worker", now.plusSeconds(31), now.plusSeconds(1))
        .orElseThrow();
    assertTrue(registry.finishTask(
        claimed.taskId(), "reservation-worker", claimed.fencingToken(),
        AnsibleGalaxyRegistryDao.TASK_FAILED, List.of(), "fixture.failure", "fixture failure",
        claimed.namespaceLc(), claimed.nameLc(), claimed.versionNormalized(),
        claimed.artifactFilename(), claimed.actualSha256(), now.plusSeconds(2)));
    assertTrue(registry.findActiveTaskId(
        repositoryId, "acme", "tools", "2.0.0").isEmpty());
    String retryTaskId = "55555555-6666-7777-8888-999999999999";
    assertNotNull(registry.createTask(ansibleImportTask(
        retryTaskId, repositoryId, now.plusSeconds(3))));
    assertEquals(retryTaskId, registry.findActiveTaskId(
        repositoryId, "acme", "tools", "2.0.0").orElseThrow());
  }

  @Test
  void swiftRegistryStateIsImmutableFencedAndSharedAcrossReplicas() {
    long repositoryId = createRepository("swift-hosted", RepositoryFormat.SWIFT);
    long groupRepositoryId = createRepository("swift-group", RepositoryFormat.SWIFT);
    long otherMemberId = createRepository("swift-other-member", RepositoryFormat.SWIFT);
    long blobStoreId = stores().repositories().findById(repositoryId).orElseThrow().blobStoreId();
    Instant now = Instant.parse("2026-07-16T08:00:00Z");

    long componentId = stores().components().upsertReturningId(component(
        repositoryId, RepositoryFormat.SWIFT, "acme", "fixture", "1.2.3",
        Map.of("kind", "swift-package-release"), now));
    long archiveBlobId = stores().assets().insertBlob(
        blob(blobStoreId, "swift/acme/fixture/1.2.3.zip", "swift-archive-ref"));
    String archivePath = "acme/fixture/1.2.3.zip";
    long archiveAssetId = stores().assets().insertAsset(new AssetRecord(
        null, repositoryId, componentId, archiveBlobId, RepositoryFormat.SWIFT, archivePath,
        PersistenceHashes.pathHash(archivePath), "1.2.3.zip", "source-archive",
        "application/zip", 42L, null, now, Map.of()));
    long manifestBlobId = stores().assets().insertBlob(
        blob(blobStoreId, "swift/acme/fixture/Package.swift", "swift-manifest-ref"));
    String manifestPath = "acme/fixture/1.2.3/Package.swift";
    long manifestAssetId = stores().assets().insertAsset(new AssetRecord(
        null, repositoryId, componentId, manifestBlobId, RepositoryFormat.SWIFT, manifestPath,
        PersistenceHashes.pathHash(manifestPath), "Package.swift", "manifest", "text/x-swift",
        42L, null, now, Map.of("toolsVersion", "5.9")));

    SwiftRegistryDao registry = stores().swiftRegistry();
    assertEquals(0, registry.currentRepositoryRevision(repositoryId));
    long revision = registry.nextRepositoryRevision(repositoryId);
    assertEquals(1, revision);
    SwiftRegistryDao.Release release = new SwiftRegistryDao.Release(
        null, repositoryId, componentId, "acme", "Acme", "fixture", "Fixture", "1.2.3",
        now, "{\"repositoryURLs\":[\"https://github.com/acme/fixture\"]}", "a".repeat(64),
        archiveAssetId, null, null, null, "HOSTED", revision,
        SwiftRegistryDao.RELEASE_READY, now, now);
    SwiftRegistryDao.Release stored = inTransaction(() -> registry.insertRelease(
        release,
        List.of(new SwiftRegistryDao.Manifest(
            null, "Package.swift", "", manifestAssetId, "b".repeat(64), "5.9")),
        List.of(new SwiftRegistryDao.RepositoryUrl(
            null, null, repositoryId, "acme", "fixture",
            "https://github.com/acme/fixture", "https://github.com/Acme/Fixture"))));

    assertNotNull(stored.id());
    assertEquals(1, registry.listReleases(repositoryId, "acme", "fixture").size());
    assertEquals(manifestAssetId,
        registry.findManifest(stored.id(), null).orElseThrow().assetId());
    assertEquals("5.9",
        registry.findManifest(stored.id(), null).orElseThrow().declaredToolsVersion());
    assertEquals(
        Map.of(repositoryId, revision, groupRepositoryId, 0L),
        registry.currentRepositoryRevisions(List.of(repositoryId, groupRepositoryId)));
    assertEquals("Acme", registry.findIdentities(
        repositoryId, "https://github.com/acme/fixture").getFirst().scopeDisplay());
    assertEquals(
        List.of("https://github.com/acme/fixture"),
        registry.listRepositoryUrls(repositoryId, "acme", "fixture").stream()
            .map(SwiftRegistryDao.RepositoryUrl::normalizedUrl)
            .toList());
    assertThrows(RuntimeException.class, () -> inTransaction(() -> registry.insertRelease(
        release, List.of(), List.of())));
    assertEquals(1, registry.listReleases(repositoryId, "acme", "fixture").size());

    for (String distinctVersion : List.of(
        "1.0.0-alpha", "1.0.0-ALPHA", "1.0.0+build.one", "1.0.0+build.two")) {
      insertSwiftReleaseFixture(
          registry, repositoryId, blobStoreId, distinctVersion, now.plusSeconds(10));
    }
    assertEquals(
        Set.of("1.2.3", "1.0.0-alpha", "1.0.0-ALPHA",
            "1.0.0+build.one", "1.0.0+build.two"),
        registry.listReleases(repositoryId, "acme", "fixture").stream()
            .map(SwiftRegistryDao.Release::version)
            .collect(java.util.stream.Collectors.toSet()),
        "SemVer prerelease and build identifiers must remain case-sensitive on every database");

    SwiftRegistryDao.ProxySource firstSource = registry.bindProxySource(
        new SwiftRegistryDao.ProxySource(
            repositoryId, "acme", "fixture", "1.2.3", "https://github.com/acme/fixture",
            "v1.2.3", "c".repeat(40), "github-archive-v1", null, "DISCOVERED", null,
            now, revision, 0, now));
    SwiftRegistryDao.ProxySource movedTag = registry.bindProxySource(
        new SwiftRegistryDao.ProxySource(
            repositoryId, "acme", "fixture", "1.2.3", "https://github.com/acme/fixture",
            "v1.2.3", "d".repeat(40), "github-archive-v1", null, "DISCOVERED", null,
            now.plusSeconds(1), revision, 0, now.plusSeconds(1)));
    assertEquals(firstSource.commitSha(), movedTag.commitSha());
    assertEquals(2, movedTag.observedCount());
    assertEquals(List.of("1.2.3"), registry.listProxySources(
        repositoryId, "acme", "fixture").stream()
        .map(SwiftRegistryDao.ProxySource::version)
        .toList());
    assertEquals(now.plusSeconds(1), registry.listProxySources(
        repositoryId, "acme", "fixture").getFirst().lastCheckedAt());

    List<SwiftRegistryDao.ProxySource> bulkSources = registry.bindProxySources(List.of(
        new SwiftRegistryDao.ProxySource(
            repositoryId, "acme", "fixture", "1.2.3", "https://github.com/acme/fixture",
            "v1.2.3", "e".repeat(40), "github-archive-v1", null, "DISCOVERED", null,
            now.plusSeconds(2), revision, 0, now.plusSeconds(2)),
        new SwiftRegistryDao.ProxySource(
            repositoryId, "acme", "fixture", "2.0.0", "https://github.com/acme/fixture",
            "v2.0.0", "f".repeat(40), "github-archive-v1", null, "DISCOVERED", null,
            now.plusSeconds(2), revision, 0, now.plusSeconds(2))));
    assertEquals(List.of("1.2.3", "2.0.0"), bulkSources.stream()
        .map(SwiftRegistryDao.ProxySource::version)
        .toList());
    assertEquals(firstSource.commitSha(), bulkSources.getFirst().commitSha());
    assertEquals(3, bulkSources.getFirst().observedCount());

    SwiftRegistryDao.ProxyInventory inventory = new SwiftRegistryDao.ProxyInventory(
        repositoryId,
        "acme",
        "fixture",
        revision,
        now.plusSeconds(3),
        Map.of("1", List.of(new SwiftRegistryDao.ProxyTag(
            "1.2.3", "v1.2.3", firstSource.commitSha()))),
        Map.of("1", "github-page-one"));
    registry.upsertProxyInventory(inventory);
    assertEquals(inventory,
        registry.findProxyInventory(repositoryId, "acme", "fixture").orElseThrow());

    registry.bindProxySources(List.of(
        new SwiftRegistryDao.ProxySource(
            repositoryId, "acme", "pruned", "1.0.0", "https://github.com/acme/pruned",
            "v1.0.0", "1".repeat(40), "github-archive-v1", null, "DISCOVERED", null,
            null, revision, 0, now),
        new SwiftRegistryDao.ProxySource(
            repositoryId, "acme", "pruned", "2.0.0", "https://github.com/acme/pruned",
            "v2.0.0", "2".repeat(40), "github-archive-v1", null, "DISCOVERED", null,
            null, revision, 0, now)));
    List<SwiftRegistryDao.ProxySource> replacedSources = registry.replaceProxySources(
        repositoryId,
        "acme",
        "pruned",
        List.of(new SwiftRegistryDao.ProxySource(
            repositoryId, "acme", "pruned", "2.0.0", "https://github.com/acme/pruned",
            "v2.0.0", "2".repeat(40), "github-archive-v1", null, "DISCOVERED", null,
            null, revision, 0, now.plusSeconds(1))));
    assertEquals(List.of("2.0.0"), replacedSources.stream()
        .map(SwiftRegistryDao.ProxySource::version)
        .toList());
    assertEquals(List.of("2.0.0"), registry.listProxySources(
        repositoryId, "acme", "pruned").stream()
        .map(SwiftRegistryDao.ProxySource::version)
        .toList());
    assertTrue(registry.replaceProxySources(
        repositoryId, "acme", "pruned", List.of()).isEmpty());
    assertTrue(registry.listProxySources(repositoryId, "acme", "pruned").isEmpty());

    SwiftRegistryDao.Lease lowerCasePrereleaseLease = registry.tryAcquireLease(
        "swift:acme:fixture:1.0.0-alpha", "replica-a", Instant.now().plusSeconds(30))
        .orElseThrow();
    SwiftRegistryDao.Lease upperCasePrereleaseLease = registry.tryAcquireLease(
        "swift:acme:fixture:1.0.0-ALPHA", "replica-b", Instant.now().plusSeconds(30))
        .orElseThrow();
    assertNotEquals(
        lowerCasePrereleaseLease.leaseKey(), upperCasePrereleaseLease.leaseKey(),
        "coordinate leases must preserve SemVer identifier case");
    registry.releaseLease(
        lowerCasePrereleaseLease.leaseKey(), lowerCasePrereleaseLease.owner(),
        lowerCasePrereleaseLease.fencingToken());
    registry.releaseLease(
        upperCasePrereleaseLease.leaseKey(), upperCasePrereleaseLease.owner(),
        upperCasePrereleaseLease.fencingToken());

    SwiftRegistryDao.Lease firstLease = registry.tryAcquireLease(
        "swift:acme:fixture:1.2.3", "replica-a", Instant.now().plusSeconds(30)).orElseThrow();
    assertTrue(registry.tryAcquireLease(
        "swift:acme:fixture:1.2.3", "replica-b", Instant.now().plusSeconds(30)).isEmpty());
    assertFalse(registry.completeProxySource(
        repositoryId, "acme", "fixture", "1.2.3", firstSource.commitSha(), "e".repeat(64),
        "READY", stored.id(), now, revision, firstLease.leaseKey(), firstLease.owner(),
        firstLease.fencingToken() + 1));
    assertTrue(registry.completeProxySource(
        repositoryId, "acme", "fixture", "1.2.3", firstSource.commitSha(), "e".repeat(64),
        "READY", stored.id(), now, revision, firstLease.leaseKey(), firstLease.owner(),
        firstLease.fencingToken()));
    registry.releaseLease(firstLease.leaseKey(), firstLease.owner(), firstLease.fencingToken());
    SwiftRegistryDao.Lease secondLease = registry.tryAcquireLease(
        firstLease.leaseKey(), "replica-b", Instant.now().plusSeconds(30)).orElseThrow();
    assertTrue(secondLease.fencingToken() > firstLease.fencingToken());
    assertFalse(registry.renewLease(
        firstLease.leaseKey(), firstLease.owner(), firstLease.fencingToken(),
        Instant.now().plusSeconds(60)));
    assertTrue(registry.renewLease(
        secondLease.leaseKey(), secondLease.owner(), secondLease.fencingToken(),
        Instant.now().plusSeconds(60)));

    long groupConfigRevision = registry.nextRepositoryRevision(groupRepositoryId);
    assertTrue(inTransaction(() -> registry.upsertGroupSourceBindingIfCurrent(
        new SwiftRegistryDao.GroupSourceBinding(
            groupRepositoryId, "acme", "fixture", "1.2.3", repositoryId, stored.id(),
            revision, groupConfigRevision, now))));
    assertTrue(inTransaction(() -> registry.upsertGroupSourceBindingIfCurrent(
        new SwiftRegistryDao.GroupSourceBinding(
            groupRepositoryId, "acme", "fixture", "1.2.3", otherMemberId, stored.id(),
            revision, groupConfigRevision, now.plusMillis(500)))));
    assertEquals(repositoryId, registry.findGroupSourceBinding(
        groupRepositoryId, "acme", "fixture", "1.2.3").orElseThrow().memberRepositoryId(),
        "the first binding for one configuration revision remains canonical across replicas");
    long updatedGroupConfigRevision = registry.nextRepositoryRevision(groupRepositoryId);
    assertFalse(inTransaction(() -> registry.upsertGroupSourceBindingIfCurrent(
        new SwiftRegistryDao.GroupSourceBinding(
            groupRepositoryId, "acme", "fixture", "1.2.3", otherMemberId, stored.id(),
            revision, groupConfigRevision, now.plusSeconds(1)))));
    assertEquals(repositoryId, registry.findGroupSourceBinding(
        groupRepositoryId, "acme", "fixture", "1.2.3").orElseThrow().memberRepositoryId());
    registry.deleteGroupSourceBindings(groupRepositoryId);
    assertFalse(inTransaction(() -> registry.upsertGroupSourceBindingIfCurrent(
        new SwiftRegistryDao.GroupSourceBinding(
            groupRepositoryId, "acme", "fixture", "1.2.3", repositoryId, stored.id(),
            revision, groupConfigRevision, now.plusSeconds(2)))));
    assertTrue(registry.findGroupSourceBinding(
        groupRepositoryId, "acme", "fixture", "1.2.3").isEmpty());
    assertTrue(inTransaction(() -> registry.upsertGroupSourceBindingIfCurrent(
        new SwiftRegistryDao.GroupSourceBinding(
            groupRepositoryId, "acme", "fixture", "1.2.3", otherMemberId, stored.id(),
            revision, updatedGroupConfigRevision, now.plusSeconds(3)))));
    assertEquals(otherMemberId, registry.findGroupSourceBinding(
        groupRepositoryId, "acme", "fixture", "1.2.3").orElseThrow().memberRepositoryId());

    registry.putNegativeCache(new SwiftRegistryDao.NegativeCache(
        repositoryId, "github:missing", 404, null, Instant.now().plusSeconds(30), now));
    assertEquals(404, registry.findNegativeCache(
        repositoryId, "github:missing").orElseThrow().statusCode());
    assertEquals(1, registry.deleteExpiredNegativeCache(Instant.now().plusSeconds(60)));

    long tombstoneRevision = registry.nextRepositoryRevision(repositoryId);
    registry.tombstoneRelease(new SwiftRegistryDao.Tombstone(
        repositoryId, "acme", "fixture", "1.2.3", "deleted", tombstoneRevision, now));
    assertTrue(registry.findRelease(repositoryId, "acme", "fixture", "1.2.3").isEmpty());
    assertEquals(tombstoneRevision, registry.findTombstone(
        repositoryId, "acme", "fixture", "1.2.3").orElseThrow().revision());
    assertEquals(List.of("1.2.3"), registry.listTombstones(
        repositoryId, "acme", "fixture").stream()
        .map(SwiftRegistryDao.Tombstone::version)
        .toList());

    long migrationJobId = stores().migrationJobs().create(
        "3.94.0", "/nexus-data", Map.of("scope", "swift", "dryRun", false));
    MigrationCheckpointRecord checkpoint = new MigrationCheckpointRecord(
        migrationJobId, "component", "swift-package-release", "#12:0", "swift_release",
        stored.id().toString(), "f".repeat(64), now);
    stores().migrationCheckpoints().upsert(checkpoint);
    stores().migrationCheckpoints().upsert(checkpoint);
    assertEquals(stored.id().toString(), stores().migrationCheckpoints().find(
        migrationJobId, "component", "swift-package-release", "#12:0")
        .orElseThrow().targetId());
  }

  @Test
  void swiftMemberMutationsRecursivelyInvalidateGroupBindingsInTheSameTransaction() {
    long memberRepositoryId = createRepository("swift-member", RepositoryFormat.SWIFT);
    long groupRepositoryId = createRepository(
        "swift-inner-group", RepositoryFormat.SWIFT, RepositoryType.GROUP);
    long outerGroupRepositoryId = createRepository(
        "swift-outer-group", RepositoryFormat.SWIFT, RepositoryType.GROUP);
    stores().repositories().addMember(groupRepositoryId, memberRepositoryId, 0);
    stores().repositories().addMember(outerGroupRepositoryId, groupRepositoryId, 0);
    SwiftRegistryDao registry = stores().swiftRegistry();
    long blobStoreId = stores().repositories().findById(memberRepositoryId)
        .orElseThrow().blobStoreId();
    Instant now = Instant.parse("2026-07-16T09:00:00Z");

    SwiftRegistryDao.Release first = insertSwiftReleaseFixture(
        registry, memberRepositoryId, blobStoreId, "1.0.0", now);
    long innerRevision = registry.currentRepositoryRevision(groupRepositoryId);
    long outerRevision = registry.currentRepositoryRevision(outerGroupRepositoryId);
    assertTrue(innerRevision > 0);
    assertTrue(outerRevision > 0);
    assertTrue(inTransaction(() -> registry.upsertGroupSourceBindingIfCurrent(
        new SwiftRegistryDao.GroupSourceBinding(
            groupRepositoryId, "acme", "fixture", first.version(), memberRepositoryId,
            first.id(), first.revision(), innerRevision, now))));
    assertTrue(inTransaction(() -> registry.upsertGroupSourceBindingIfCurrent(
        new SwiftRegistryDao.GroupSourceBinding(
            outerGroupRepositoryId, "acme", "fixture", first.version(), groupRepositoryId,
            first.id(), first.revision(), outerRevision, now))));

    SwiftRegistryDao.Release second = insertSwiftReleaseFixture(
        registry, memberRepositoryId, blobStoreId, "2.0.0", now.plusSeconds(1));

    long innerAfterPublish = registry.currentRepositoryRevision(groupRepositoryId);
    long outerAfterPublish = registry.currentRepositoryRevision(outerGroupRepositoryId);
    assertTrue(innerAfterPublish > innerRevision);
    assertTrue(outerAfterPublish > outerRevision);
    assertTrue(registry.findGroupSourceBinding(
        groupRepositoryId, "acme", "fixture", first.version()).isEmpty());
    assertTrue(registry.findGroupSourceBinding(
        outerGroupRepositoryId, "acme", "fixture", first.version()).isEmpty());

    assertTrue(inTransaction(() -> registry.upsertGroupSourceBindingIfCurrent(
        new SwiftRegistryDao.GroupSourceBinding(
            groupRepositoryId, "acme", "fixture", second.version(), memberRepositoryId,
            second.id(), second.revision(), innerAfterPublish, now.plusSeconds(1)))));
    assertTrue(inTransaction(() -> registry.upsertGroupSourceBindingIfCurrent(
        new SwiftRegistryDao.GroupSourceBinding(
            outerGroupRepositoryId, "acme", "fixture", second.version(), groupRepositoryId,
            second.id(), second.revision(), outerAfterPublish, now.plusSeconds(1)))));

    assertThrows(IllegalStateException.class, () -> inTransaction(() -> {
      registry.tombstoneAndDeleteReleaseState(
          memberRepositoryId, "acme", "fixture", second.version(), "rollback", now.plusSeconds(2))
          .orElseThrow();
      throw new IllegalStateException("force rollback");
    }));
    assertEquals(innerAfterPublish, registry.currentRepositoryRevision(groupRepositoryId));
    assertEquals(outerAfterPublish, registry.currentRepositoryRevision(outerGroupRepositoryId));
    assertTrue(registry.findGroupSourceBinding(
        groupRepositoryId, "acme", "fixture", second.version()).isPresent());
    assertTrue(registry.findGroupSourceBinding(
        outerGroupRepositoryId, "acme", "fixture", second.version()).isPresent());
    assertTrue(registry.findRelease(
        memberRepositoryId, "acme", "fixture", second.version()).isPresent());
    assertTrue(registry.findTombstone(
        memberRepositoryId, "acme", "fixture", second.version()).isEmpty());

    SwiftRegistryDao.DeletedRelease deleted = inTransaction(() ->
        registry.tombstoneAndDeleteReleaseState(
            memberRepositoryId, "acme", "fixture", second.version(), "deleted",
            now.plusSeconds(3)).orElseThrow());

    assertEquals(second.componentId(), deleted.componentId());
    assertTrue(registry.currentRepositoryRevision(groupRepositoryId) > innerAfterPublish);
    assertTrue(registry.currentRepositoryRevision(outerGroupRepositoryId) > outerAfterPublish);
    assertTrue(registry.findGroupSourceBinding(
        groupRepositoryId, "acme", "fixture", second.version()).isEmpty());
    assertTrue(registry.findGroupSourceBinding(
        outerGroupRepositoryId, "acme", "fixture", second.version()).isEmpty());
    assertTrue(registry.findRelease(
        memberRepositoryId, "acme", "fixture", second.version()).isEmpty());
    assertTrue(registry.findTombstone(
        memberRepositoryId, "acme", "fixture", second.version()).isPresent());
  }

  @Test
  void swiftAdministrativeDeleteSerializesWithTheCoordinatePublishFence() throws Exception {
    long repositoryId = createRepository("swift-delete-fence", RepositoryFormat.SWIFT);
    long blobStoreId = stores().repositories().findById(repositoryId)
        .orElseThrow().blobStoreId();
    SwiftRegistryDao registry = stores().swiftRegistry();
    String version = "3.0.0";
    insertSwiftReleaseFixture(
        registry, repositoryId, blobStoreId, version, Instant.parse("2026-07-16T10:00:00Z"));
    String leaseKey = "swift:" + repositoryId + ":acme:fixture:" + version;
    SwiftRegistryDao.Lease lease = registry.tryAcquireLease(
        leaseKey, "publishing-replica", Instant.now().plusSeconds(30)).orElseThrow();
    CountDownLatch publishFenceLocked = new CountDownLatch(1);
    CountDownLatch allowPublishCommit = new CountDownLatch(1);

    try (var executor = Executors.newFixedThreadPool(2)) {
      var publishing = executor.submit(() -> inTransaction(() -> {
        assertTrue(registry.renewLease(
            lease.leaseKey(), lease.owner(), lease.fencingToken(), Instant.now().plusSeconds(30)));
        publishFenceLocked.countDown();
        await(allowPublishCommit);
        assertTrue(registry.findTombstone(
            repositoryId, "acme", "fixture", version).isEmpty());
        return null;
      }));
      assertTrue(publishFenceLocked.await(30, java.util.concurrent.TimeUnit.SECONDS));

      var deleting = executor.submit(() -> inTransaction(() ->
          registry.tombstoneAndDeleteReleaseState(
              repositoryId,
              "acme",
              "fixture",
              version,
              "administrative delete",
              Instant.now()).orElseThrow()));

      assertThrows(
          java.util.concurrent.TimeoutException.class,
          () -> deleting.get(250, java.util.concurrent.TimeUnit.MILLISECONDS),
          "delete must wait for the in-transaction publication fence");
      allowPublishCommit.countDown();
      publishing.get(30, java.util.concurrent.TimeUnit.SECONDS);
      assertEquals(
          1L,
          deleting.get(30, java.util.concurrent.TimeUnit.SECONDS).assetIds().size());
    } finally {
      allowPublishCommit.countDown();
    }

    assertTrue(registry.findRelease(
        repositoryId, "acme", "fixture", version).isEmpty());
    assertTrue(registry.findTombstone(
        repositoryId, "acme", "fixture", version).isPresent());
  }

  @Test
  void searchUsesPublishedPlatformsWithTheLiveArchiveAndCurrentSigningPaths() {
    long repository = createRepository("published-provider", RepositoryFormat.TERRAFORM);
    TerraformRegistryDao registry = stores().terraformRegistry();
    Instant now = Instant.parse("2026-07-21T08:00:00Z");
    long component = stores().components().insert(new ComponentRecord(
        null, repository, RepositoryFormat.TERRAFORM, "demo", "fixture", "1.0.0", "terraform-provider",
        PersistenceHashes.sha256("terraform-provider", "demo", "fixture", "1.0.0"), Map.of(), now));
    String filename = "terraform-provider-fixture_1.0.0_linux_amd64.zip";
    String path = "v1/providers/demo/fixture/1.0.0/package/linux/" + filename;
    long store = stores().repositories().findById(repository).orElseThrow().blobStoreId();
    long blobId = stores().assets().insertBlob(blob(store, path, "platform-ref"));
    long archive = stores().assets().insertAsset(new AssetRecord(
        null, repository, component, blobId, RepositoryFormat.TERRAFORM, path,
        PersistenceHashes.pathHash(path), filename, "archive", "application/zip", 42L, null, now, Map.of()));
    List<Long> ids = List.of(component, Long.MAX_VALUE);
    assertTrue(registry.publishedPlatforms(List.of()).isEmpty());
    assertTrue(registry.publishedPlatforms(ids).isEmpty());
    registry.publishProvider(
        new TerraformRegistryDao.ProviderPlatform(repository, "demo", "fixture", "1.0.0", "linux",
            "amd64", filename, path, "2".repeat(64), "5.0", 1, now),
        new TerraformRegistryDao.ProviderState(repository, "demo", "fixture", "1.0.0", 1,
            "sums-1", "signature-1", 1, now));
    // The next revision has a platform row but its archive has not materialized.
    registry.publishProvider(
        new TerraformRegistryDao.ProviderPlatform(repository, "demo", "fixture", "1.0.0", "linux",
            "arm64", "other.zip", "other/path", "a".repeat(64), "5.0", 2, now),
        new TerraformRegistryDao.ProviderState(repository, "demo", "fixture", "1.0.0", 2,
            "sums-2", "signature-2", 1, now));
    assertEquals(List.of(new TerraformRegistryDao.PublishedPlatform(component, repository, archive, path,
        "linux", "amd64", filename, "sums-2", "signature-2")), registry.publishedPlatforms(ids));
    registry.deleteProviderVersion(repository, "demo", "fixture", "1.0.0");
    assertTrue(registry.publishedPlatforms(ids).isEmpty());
  }

  @Test
  void terraformRegistryStateIsSharedTransactionalAndReplicaSafe() {
    long repositoryId = createRepository("terraform-hosted", RepositoryFormat.TERRAFORM);
    long memberRepositoryId = createRepository("terraform-member", RepositoryFormat.TERRAFORM);
    TerraformRegistryDao registry = stores().terraformRegistry();
    Instant now = Instant.now();
    registry.insertSigningKey(new TerraformRegistryDao.SigningKey(
        repositoryId, 1, "0123456789ABCDEF", "encrypted-private", "public-key", now));

    assertEquals("0123456789ABCDEF", registry.findActiveSigningKey(repositoryId).orElseThrow().keyId());
    assertEquals(1, registry.findSigningKey(repositoryId, 1).orElseThrow().revision());

    registry.publishProvider(
        new TerraformRegistryDao.ProviderPlatform(
            repositoryId, "kkrepo", "fixture", "1.2.3", "linux", "amd64",
            "terraform-provider-fixture_1.2.3_linux_amd64.zip",
            "v1/providers/kkrepo/fixture/1.2.3/package/linux/terraform-provider-fixture-fixture.zip",
            "a".repeat(64), "5.0", 1, now),
        new TerraformRegistryDao.ProviderState(
            repositoryId, "kkrepo", "fixture", "1.2.3", 1,
            "v1/providers/kkrepo/fixture/1.2.3/terraform-provider-fixture_1.2.3_SHA256SUMS",
            "v1/providers/kkrepo/fixture/1.2.3/terraform-provider-fixture_1.2.3_SHA256SUMS.sig",
            1, now));
    assertEquals(1, registry.listProviderPlatforms(
        repositoryId, "kkrepo", "fixture", "1.2.3").size());
    assertEquals(1, registry.listProviderPlatformsForProvider(
        repositoryId, "kkrepo", "fixture").size());
    assertEquals(1, registry.findProviderState(
        repositoryId, "kkrepo", "fixture", "1.2.3").orElseThrow().revision());

    assertTrue(registry.tryAcquirePublishLease("provider:fixture", "replica-a", now.plusSeconds(30)));
    assertFalse(registry.tryAcquirePublishLease("provider:fixture", "replica-b", now.plusSeconds(30)));
    assertFalse(registry.renewPublishLease("provider:fixture", "replica-b", now.plusSeconds(60)));
    assertTrue(registry.renewPublishLease("provider:fixture", "replica-a", now.plusSeconds(60)));
    registry.releasePublishLease("provider:fixture", "replica-a");
    assertTrue(registry.tryAcquirePublishLease("provider:fixture", "replica-b", now.plusSeconds(30)));
    assertTrue(registry.tryAcquirePublishLease(
        "provider:expired", "replica-a", now.minusSeconds(1)));
    assertFalse(registry.renewPublishLease(
        "provider:expired", "replica-a", now.plusSeconds(60)));

    registry.upsertSourceBinding(new TerraformRegistryDao.SourceBinding(
        repositoryId, "asset:v1/providers/kkrepo/fixture", memberRepositoryId, 7,
        now.plusSeconds(60), now));
    assertEquals(memberRepositoryId, registry.findSourceBinding(
        repositoryId, "asset:v1/providers/kkrepo/fixture").orElseThrow().memberRepositoryId());
    registry.deleteSourceBindings(repositoryId);
    assertTrue(registry.findSourceBinding(
        repositoryId, "asset:v1/providers/kkrepo/fixture").isEmpty());
  }

  @Test
  void componentUpsertIsAtomicAndJsonValuesRoundTrip() throws Exception {
    long repositoryId = createRepository("maven-hosted", RepositoryFormat.MAVEN2);
    ComponentRecord component = component(
        repositoryId,
        RepositoryFormat.MAVEN2,
        "com.acme.platform",
        "observability-library",
        "1.2.3",
        Map.of("description", "distributed tracing", "verified", true),
        Instant.parse("2026-07-13T08:00:00Z"));

    List<Callable<Long>> writes = new ArrayList<>();
    for (int index = 0; index < 12; index++) {
      writes.add(() -> stores().components().upsertReturningId(component));
    }
    List<Long> ids;
    try (var executor = Executors.newFixedThreadPool(6)) {
      ids = executor.invokeAll(writes).stream().map(future -> {
        try {
          return future.get();
        } catch (Exception e) {
          throw new AssertionError(e);
        }
      }).toList();
    }

    assertEquals(1, new HashSet<>(ids).size());
    assertEquals(1L, stores().components().countByRepositoryId(repositoryId));
    long componentId = ids.getFirst();
    assertEquals(component.attributes(), stores().components().findById(componentId).orElseThrow().attributes());

    Map<String, Object> updated = Map.of("description", "telemetry platform", "verified", false);
    stores().components().updateAttributes(componentId, updated, Instant.parse("2026-07-13T09:00:00Z"));
    assertEquals(updated, stores().components().findById(componentId).orElseThrow().attributes());
    assertTrue(stores().components().findAttributesByIds(List.of()).isEmpty());
    assertEquals(Map.of(componentId, updated), stores().components()
        .findAttributesByIds(List.of(componentId, -1L, componentId)));
  }

  @Test
  void componentSearchPreservesAndPrefixFormatRepositoryAndStableOrderingSemantics() {
    long mavenRepository = createRepository("maven-search", RepositoryFormat.MAVEN2);
    long otherMavenRepository = createRepository("maven-other", RepositoryFormat.MAVEN2);
    long npmRepository = createRepository("npm-search", RepositoryFormat.NPM);
    long alpineRepository = createRepository("alpine-search", RepositoryFormat.ALPINE);
    String migratedAlpinePackage =
        "kkrepo-alpine-migration-app-datastore_h2_31894582966_1";

    stores().components().upsertReturningId(component(
        mavenRepository, RepositoryFormat.MAVEN2, "com.acme.platform", "observability-library",
        "2.0.0", Map.of("keywords", "telemetry tracing"), Instant.parse("2026-07-13T10:00:00Z")));
    stores().components().upsertReturningId(component(
        mavenRepository, RepositoryFormat.MAVEN2, "com.acme.platform", "observability-agent",
        "1.0.0", Map.of("keywords", "telemetry collector"), Instant.parse("2026-07-13T09:00:00Z")));
    stores().components().upsertReturningId(component(
        otherMavenRepository, RepositoryFormat.MAVEN2, "org.example", "observability-library",
        "3.0.0", Map.of("keywords", "telemetry tracing"), Instant.parse("2026-07-13T08:00:00Z")));
    stores().components().upsertReturningId(component(
        otherMavenRepository, RepositoryFormat.MAVEN2, "org.example", "unknown-update",
        "0.0.0", Map.of("keywords", "unknown timestamp"), null));
    stores().components().upsertReturningId(component(
        npmRepository, RepositoryFormat.NPM, "@acme", "observability-library",
        "4.0.0", Map.of("keywords", "telemetry tracing"), Instant.parse("2026-07-13T11:00:00Z")));
    stores().components().upsertReturningId(component(
        alpineRepository, RepositoryFormat.ALPINE, "v3.23/main/x86_64", migratedAlpinePackage,
        "1.2.3-r0", Map.of("assetPath", "v3.23/main/x86_64/" + migratedAlpinePackage + ".apk"),
        Instant.parse("2026-07-13T12:00:00Z")));

    var andSearch = stores().components().search("acme library", RepositoryFormat.MAVEN2, 20);
    assertEquals(List.of("2.0.0"), andSearch.stream().map(row -> row.version()).toList());
    assertEquals("observability-library",
        stores().components().search("observ libr", RepositoryFormat.MAVEN2, 20).getFirst().name());
    assertEquals(2,
        stores().components().search("telemetry tracing", RepositoryFormat.MAVEN2, 20).size());
    assertEquals(List.of("2.0.0"), stores().components().searchByRepositoryIds(
            List.of(mavenRepository), RepositoryFormat.MAVEN2, "telemetry tracing", 20)
        .stream().map(row -> row.version()).toList());
    assertEquals(List.of("2.0.0", "3.0.0"),
        stores().components().search("telemetry tracing", RepositoryFormat.MAVEN2, 20)
            .stream().map(row -> row.version()).toList());
    var firstScopedPage = stores().components().searchPageByRepositoryIds(
        List.of(mavenRepository, otherMavenRepository),
        RepositoryFormat.MAVEN2,
        "telemetry tracing",
        null,
        1);
    var secondScopedPage = stores().components().searchPageByRepositoryIds(
        List.of(mavenRepository, otherMavenRepository),
        RepositoryFormat.MAVEN2,
        "telemetry tracing",
        ComponentSearchCursor.after(firstScopedPage.getFirst()),
        1);
    assertEquals(List.of("2.0.0"),
        firstScopedPage.stream().map(row -> row.version()).toList());
    assertEquals(List.of("3.0.0"),
        secondScopedPage.stream().map(row -> row.version()).toList());
    var newestMavenRows = stores().components().searchPageByRepositoryIds(
        List.of(mavenRepository, otherMavenRepository), RepositoryFormat.MAVEN2, null, null, 3);
    assertEquals(List.of("2.0.0", "1.0.0", "3.0.0"),
        newestMavenRows.stream().map(row -> row.version()).toList());
    var nullTimestampPage = stores().components().searchPageByRepositoryIds(
        List.of(mavenRepository, otherMavenRepository),
        RepositoryFormat.MAVEN2,
        null,
        ComponentSearchCursor.after(newestMavenRows.getLast()),
        3);
    assertEquals(List.of("0.0.0"),
        nullTimestampPage.stream().map(row -> row.version()).toList());
    assertNull(nullTimestampPage.getFirst().lastUpdatedAt());
    assertTrue(stores().components().searchPageByRepositoryIds(
        List.of(mavenRepository, otherMavenRepository),
        RepositoryFormat.MAVEN2,
        null,
        ComponentSearchCursor.after(nullTimestampPage.getFirst()),
        3).isEmpty());
    assertEquals(List.of("4.0.0", "2.0.0"),
        stores().components().searchPageByRepositoryIds(
                List.of(mavenRepository, npmRepository), null, "telemetry tracing", null, 2)
            .stream().map(row -> row.version()).toList());
    assertFalse(stores().components().search("telemetry", RepositoryFormat.NPM, 20).isEmpty());
    assertEquals(migratedAlpinePackage,
        stores().components().search(migratedAlpinePackage, RepositoryFormat.ALPINE, 20)
            .getFirst().name());
  }

  @Test
  void repositoryScopedSearchKeepsItsKeywordMatchesWhenCoordinatesAreAdded() {
    long repository = createRepository("search-coordinates", RepositoryFormat.MAVEN2);
    long other = createRepository("search-coordinates-other", RepositoryFormat.MAVEN2);
    Instant start = Instant.parse("2026-12-01T00:00:00Z");
    List<String> names = List.of("acme-etl", "acme-etl-core", "acme-etlong", "acmename-etl", "Acme-etl", "go");
    for (int index = 0; index < names.size(); index++) {
      stores().components().insert(component(repository, RepositoryFormat.MAVEN2, "org.demo", names.get(index),
          "1." + index, Map.of(), start.minusSeconds(index)));
    }
    stores().components().insert(component(
        other, RepositoryFormat.MAVEN2, "org.demo", "golang", "1.0", Map.of(), start));
    var group = new TextCriterion("org.demo", false);
    var anyName = new TextCriterion("", true);
    var oneDot = new TextCriterion("1.", true);

    for (RepositoryFormat format : java.util.Arrays.asList(null, RepositoryFormat.MAVEN2)) {
      for (ComponentSearchFilter covering : List.of(
          ComponentSearchFilter.NONE,
          new ComponentSearchFilter(group, null, null, null),
          new ComponentSearchFilter(null, anyName, null, null),
          new ComponentSearchFilter(null, null, oneDot, null),
          new ComponentSearchFilter(group, anyName, oneDot, null))) {
        assertEquals(List.of("acme-etl", "acme-etl-core", "acme-etlong", "acmename-etl", "Acme-etl"),
            searchNames(repository, format, "acme-etl", covering));
        assertEquals(List.of("acme-etl", "acme-etl-core", "Acme-etl"),
            searchNames(repository, format, null, wholeWords(covering, "acme-etl")));
        // MySQL indexes neither short words nor stopwords.
        assertEquals(List.of("go"), searchNames(repository, format, null, wholeWords(covering, "go")));
        assertEquals(List.of(), searchNames(repository, format, null, wholeWords(covering, "--")));
      }
    }
    assertEquals(List.of("acme-etl"), searchNames(repository, null, "acme-etl",
        new ComponentSearchFilter(null, new TextCriterion("acme-etl", false), null, null)));
    assertEquals(List.of("acme-etl-core", "acme-etlong"), stores().components().searchPageByRepositoryIds(
            List.of(repository, other), null, "acme", new ComponentSearchFilter(group, null, null, null),
            new ComponentSearchCursor(start, stores().components().listByName(repository, "acme-etl").getFirst().id()),
            2, Map.of())
        .stream().map(row -> row.name()).toList());
  }

  private static ComponentSearchFilter wholeWords(ComponentSearchFilter filter, String words) {
    return new ComponentSearchFilter(
        filter.namespace(), filter.name(), filter.version(), new ComponentSearchFilter.KeywordCriterion(words));
  }

  private List<String> searchNames(
      long repository, RepositoryFormat format, String keyword, ComponentSearchFilter filter) {
    return stores().components()
        .searchPageByRepositoryIds(List.of(repository), format, keyword, filter, null, 20, Map.of())
        .stream().map(row -> row.name()).toList();
  }

  @Test
  void cacheVersionsAreMonotonicAcrossConcurrentConnections() throws Exception {
    List<Callable<Long>> bumps = new ArrayList<>();
    for (int index = 0; index < 16; index++) {
      bumps.add(() -> stores().cacheVersions().bump("security"));
    }
    List<Long> versions;
    try (var executor = Executors.newFixedThreadPool(8)) {
      versions = executor.invokeAll(bumps).stream().map(future -> {
        try {
          return future.get();
        } catch (Exception e) {
          throw new AssertionError(e);
        }
      }).sorted().toList();
    }

    assertEquals(java.util.stream.LongStream.rangeClosed(1, 16).boxed().toList(), versions);
    assertEquals(16L, stores().cacheVersions().current("security"));
  }

  @Test
  void insertIfAbsentRelationshipsAndBacklogAgeRemainIdempotent() {
    var security = stores().security();
    long userId = security.insertUser(new SecurityUserRecord(
        null, "Local", "alice", "Alice", "Example", "alice@example.com", "hash", "active",
        null, Map.of("team", "infra")));
    security.upsertRole(new SecurityRoleRecord(
        "developers", "Local", "Developers", "Developers", false, Map.of()));
    security.upsertRole(new SecurityRoleRecord(
        "readers", "Local", "Readers", "Readers", false, Map.of()));
    var privilege = new SecurityPrivilegeRecord(
        "repository-read", "Repository read", "Read repositories", "repository-view", false,
        Map.of("actions", List.of("read")));
    security.insertPrivilegeIfAbsent(privilege);
    security.insertPrivilegeIfAbsent(privilege);
    var keys = new ArrayList<>(java.util.Collections.nCopies(99,
        new ObjectKey(ObjectType.USER, "alice", "Local", null)));
    var absent = new ObjectKey(ObjectType.ROLE, "missing-role", null, null);
    var token = new ObjectKey(ObjectType.API_KEY, "alice", "Local", "npm");
    var differentSource = new ObjectKey(ObjectType.USER, "alice", "LDAP", null);
    keys.addAll(List.of(absent, new ObjectKey(ObjectType.ROLE, "developers", null, null),
        new ObjectKey(ObjectType.PRIVILEGE, "repository-read", null, null), token, differentSource, absent));
    assertEquals(List.of(absent, token, differentSource, absent), security.missingObjects(keys));
    security.assignRole(userId, "developers");
    security.assignRole(userId, "developers");
    security.grantPrivilege("developers", privilege.privilegeId());
    security.grantPrivilege("developers", privilege.privilegeId());
    security.inheritRole("developers", "readers");
    security.inheritRole("developers", "readers");

    assertEquals(List.of("developers"), security.listUserRoleIds(userId));
    assertEquals(List.of("repository-read"), security.listRolePrivilegeIds("developers"));
    assertEquals(List.of("readers"), security.listRoleChildIds("developers"));

    long repositoryId = createRepository("marker-hosted", RepositoryFormat.MAVEN2);
    stores().metadataRebuild().enqueue(repositoryId, "ga:com.acme/library");
    stores().metadataRebuild().enqueue(repositoryId, "ga:com.acme/library");
    assertEquals(1L, stores().metadataRebuild().countBacklog());
    assertTrue(stores().metadataRebuild().oldestBacklogAgeSeconds() >= 0);
    stores().repositoryIndexRebuild().enqueue(
        repositoryId, RepositoryIndexRebuildDao.HELM_INDEX, RepositoryIndexRebuildDao.ROOT_SCOPE);
    assertEquals(1L, stores().repositoryIndexRebuild().countBacklog());
    assertTrue(stores().repositoryIndexRebuild().oldestBacklogAgeSeconds() >= 0);
  }

  @Test
  void migrationJsonBindingExtractionAndBooleanUpdateUsePublicContracts() {
    long jobId = stores().migrationJobs().create(
        "3.70.1",
        "/nexus-data",
        Map.of("scope", "repository-data", "packageMigrationEnabled", false));

    assertEquals(1, stores().repositoryDataMigrations().listRepositoryDataJobs(10).size());
    stores().repositoryDataMigrations().setPackageMigrationEnabled(jobId, true);
    assertEquals(
        true,
        stores().migrationJobs().findById(jobId).orElseThrow().options().get("packageMigrationEnabled"));
    stores().migrationJobs().markFinished(jobId, "finished", Map.of("migrated", 12));
    assertEquals(
        12,
        stores().migrationJobs().findById(jobId).orElseThrow().summary().get("migrated"));
  }

  @Test
  void generatedKeysAndConcurrentBlobAndAssetNaturalKeysArePortable() throws Exception {
    long firstStoreId = stores().blobStores().insert(blobStore("keys-one"));
    long secondStoreId = stores().blobStores().insert(blobStore("keys-two"));
    assertNotEquals(firstStoreId, secondStoreId);

    AssetBlobRecord blob = blob(firstStoreId, "blobs/acme.jar", "blob-ref-acme");
    List<Callable<Long>> blobWrites = new ArrayList<>();
    for (int index = 0; index < 10; index++) {
      blobWrites.add(() -> stores().assets().insertBlobOrFindExisting(blob).id());
    }
    List<Long> blobIds = invokeConcurrently(blobWrites, 5);
    assertEquals(1, new HashSet<>(blobIds).size());
    long blobId = blobIds.getFirst();
    assertEquals(Map.of("origin", "contract"),
        stores().assets().findBlobById(blobId).orElseThrow().attributes());

    long repositoryId = insertRepository("asset-keys", RepositoryFormat.MAVEN2, firstStoreId);
    String path = "com/acme/app/1.0/app-1.0.jar";
    AssetRecord asset = new AssetRecord(
        null, repositoryId, null, blobId, RepositoryFormat.MAVEN2, path, sha256(path),
        "app-1.0.jar", "ARTIFACT", "application/java-archive", 42L, null,
        Instant.parse("2026-07-13T10:00:00Z"), Map.of("classifier", ""));
    List<Callable<Long>> assetWrites = new ArrayList<>();
    for (int index = 0; index < 10; index++) {
      assetWrites.add(() -> stores().assets().insertAsset(asset));
    }
    List<Long> assetIds = invokeConcurrently(assetWrites, 5);
    assertEquals(1, new HashSet<>(assetIds).size());
    assertEquals(path, stores().assets().findAssetById(assetIds.getFirst()).orElseThrow().path());
  }

  @Test
  void batchedAssetPathLookupUsesExactProtocolPaths() {
    long blobStoreId = stores().blobStores().insert(blobStore("asset-batch-store"));
    long repositoryId = insertRepository("asset-batch", RepositoryFormat.TERRAFORM, blobStoreId);
    long blobId = stores().assets().insertBlob(
        blob(blobStoreId, "terraform/provider.zip", "terraform-provider-ref"));
    String existingPath = "v1/providers/acme/cloud/1.2.3/package/linux/provider.zip";
    stores().assets().insertAsset(new AssetRecord(
        null, repositoryId, null, blobId, RepositoryFormat.TERRAFORM, existingPath,
        PersistenceHashes.pathHash(existingPath), "provider.zip", "provider-archive",
        "application/zip", 42L, null, Instant.parse("2026-07-13T10:00:00Z"), Map.of()));

    assertEquals(
        Set.of(existingPath),
        stores().assets().findExistingAssetPaths(
            repositoryId,
            List.of(existingPath, "v1/providers/acme/cloud/1.2.3/package/darwin/missing.zip",
                existingPath)));
  }

  @Test
  void duplicateAssetInsertKeepsProtocolWriterTransactionUsable() throws Exception {
    long blobStoreId = stores().blobStores().insert(blobStore("asset-conflict-store"));
    long repositoryId = insertRepository(
        "asset-conflict", RepositoryFormat.HELM, blobStoreId);
    long blobId = stores().assets().insertBlob(
        blob(blobStoreId, "helm/index.yaml", "helm-index-ref"));
    String path = "index.yaml";
    AssetRecord asset = new AssetRecord(
        null, repositoryId, null, blobId, RepositoryFormat.HELM, path,
        PersistenceHashes.pathHash(path),
        path, "INDEX", "text/x-yaml", 42L, null,
        Instant.parse("2026-07-13T10:00:00Z"), Map.of("generated", true));
    CyclicBarrier transactionsReady = new CyclicBarrier(2);

    List<Callable<AssetInsertResult>> writes = List.of(
        () -> insertOrFindAssetInWriterTransaction(asset, transactionsReady),
        () -> insertOrFindAssetInWriterTransaction(asset, transactionsReady));
    List<AssetInsertResult> results = invokeConcurrently(writes, 2);

    assertEquals(1, results.stream().filter(AssetInsertResult::inserted).count());
    assertEquals(1, results.stream().map(AssetInsertResult::assetId).distinct().count());
    assertEquals(path, stores().assets().findAssetByPath(repositoryId, path).orElseThrow().path());
  }

  @Test
  void pypiPrefixLookupsArePortableAcrossDatabaseCollations() {
    long pypiRepositoryId = createRepository("pypi-prefix", RepositoryFormat.PYPI);
    long pypiBlobStoreId = stores().repositories().findById(pypiRepositoryId)
        .orElseThrow().blobStoreId();
    long pypiBlobId = stores().assets().insertBlob(
        blob(pypiBlobStoreId, "pypi/portable-pkg.whl", "pypi-portable-ref"));
    String pypiPath = "packages/portable-pkg/1.0.0/portable_pkg-1.0.0-py3-none-any.whl";
    stores().assets().insertAsset(new AssetRecord(
        null, pypiRepositoryId, null, pypiBlobId, RepositoryFormat.PYPI,
        pypiPath, sha256(pypiPath), "portable_pkg-1.0.0-py3-none-any.whl", "package",
        "application/octet-stream", 42L, null, Instant.parse("2026-07-13T10:00:00Z"),
        Map.of("normalizedName", "portable-pkg", "requires_python", ">=3.8")));

    var pypiRows = stores().assets().listPypiProjectIndexRows(pypiRepositoryId, "portable-pkg");
    assertEquals(1, pypiRows.size());
    assertEquals(pypiPath, pypiRows.getFirst().path());
    assertEquals(">=3.8", pypiRows.getFirst().attributes().get("requires_python"));
    assertEquals(List.of(pypiPath), stores().assets()
        .listAssetsByPrefix(pypiRepositoryId, "packages/portable-pkg/")
        .stream().map(AssetRecord::path).toList());
  }

  @Test
  void staleAssetPrefixClaimsAreBoundedAndPortable() {
    long repositoryId = createRepository("swift-staging-cleanup", RepositoryFormat.SWIFT);
    long blobStoreId = stores().repositories().findById(repositoryId).orElseThrow().blobStoreId();
    long oldBlobId = stores().assets().insertBlob(
        blob(blobStoreId, "swift/staging/old.zip", "swift-staging-old-ref"));
    long freshBlobId = stores().assets().insertBlob(
        blob(blobStoreId, "swift/staging/fresh.zip", "swift-staging-fresh-ref"));
    long publicBlobId = stores().assets().insertBlob(
        blob(blobStoreId, "swift/releases/public.zip", "swift-release-public-ref"));
    String oldPath = ".swift/staging/old/source.zip";
    String freshPath = ".swift/staging/fresh/source.zip";
    String publicPath = "acme/demo/1.0.0.zip";
    stores().assets().insertAsset(new AssetRecord(
        null, repositoryId, null, oldBlobId, RepositoryFormat.SWIFT,
        oldPath, sha256(oldPath), "source.zip", "swift", "application/zip", 42L,
        null, Instant.parse("2026-07-13T08:00:00Z"), Map.of()));
    stores().assets().insertAsset(new AssetRecord(
        null, repositoryId, null, freshBlobId, RepositoryFormat.SWIFT,
        freshPath, sha256(freshPath), "source.zip", "swift", "application/zip", 42L,
        null, Instant.parse("2026-07-13T10:00:00Z"), Map.of()));
    stores().assets().insertAsset(new AssetRecord(
        null, repositoryId, null, publicBlobId, RepositoryFormat.SWIFT,
        publicPath, sha256(publicPath), "1.0.0.zip", "swift", "application/zip", 42L,
        null, Instant.parse("2026-07-13T08:00:00Z"), Map.of()));

    List<AssetRecord> claimed = inTransaction(() -> stores().assets()
        .claimStaleAssetsByPrefix(
            repositoryId,
            ".swift/staging/",
            Instant.parse("2026-07-13T09:00:00Z"),
            1));

    assertEquals(List.of(oldPath), claimed.stream().map(AssetRecord::path).toList());
  }

  @Test
  void dockerAuthTokenKindsRoundTripWithoutTrustingTheSubjectSource() {
    DockerAuthTokenDao tokens = stores().dockerAuthTokens();
    Instant expiresAt = Instant.parse("2036-07-13T11:00:00Z");
    List<Map<String, Object>> scopes = List.of(Map.of(
        "repository", "docker-hosted",
        "imageName", "acme/app",
        "actions", List.of("pull")));
    String userHash = "a".repeat(64);
    String scannerHash = "b".repeat(64);

    inTransaction(() -> {
      tokens.insert(
          userHash,
          "security-scanner",
          "alice",
          "realm-1",
          null,
          null,
          TokenKind.USER,
          scopes,
          expiresAt);
      tokens.insert(
          scannerHash,
          "security-scanner",
          "scanner",
          null,
          null,
          null,
          TokenKind.SECURITY_SCANNER,
          scopes,
          expiresAt);
      tokens.insertScannerResources(scannerHash, List.of(
          new ScannerTokenResource(
              ScannerResourceKind.MANIFEST, "sha256:" + "c".repeat(64)),
          new ScannerTokenResource(
              ScannerResourceKind.BLOB, "sha256:" + "d".repeat(64))));
      return null;
    });

    DockerAuthTokenDao.TokenRecord user =
        inTransaction(() -> tokens.findValid(userHash, Instant.now()).orElseThrow());
    DockerAuthTokenDao.TokenRecord scanner =
        inTransaction(() -> tokens.findValid(scannerHash, Instant.now()).orElseThrow());
    assertEquals(TokenKind.USER, user.tokenKind());
    assertEquals(TokenKind.SECURITY_SCANNER, scanner.tokenKind());
    assertNull(user.subjectApiKeyGeneration());
    assertEquals(scopes, user.scopes().get("scopes"));
    assertEquals(scopes, scanner.scopes().get("scopes"));
    assertTrue(inTransaction(() -> tokens.scannerResourceAllowed(
        scannerHash, ScannerResourceKind.MANIFEST, "sha256:" + "c".repeat(64))));
    assertTrue(inTransaction(() -> tokens.scannerResourceAllowed(
        scannerHash, ScannerResourceKind.BLOB, "sha256:" + "d".repeat(64))));
    assertFalse(inTransaction(() -> tokens.scannerResourceAllowed(
        scannerHash, ScannerResourceKind.BLOB, "sha256:" + "e".repeat(64))));
  }

  @Test
  void dockerAuthTokensIssuedFromOneApiKeyCanBeRevokedTogether() {
    DockerAuthTokenDao tokens = stores().dockerAuthTokens();
    Instant expiresAt = Instant.parse("2036-07-13T11:00:00Z");
    String rotated = "f".repeat(64);
    String other = "9".repeat(64);
    inTransaction(() -> {
      tokens.insert(rotated, "OIDC", "carol", "user-token", 41L, "1".repeat(64), TokenKind.USER,
          List.of(), expiresAt);
      tokens.insert(other, "OIDC", "carol", "api-key", 42L, "2".repeat(64), TokenKind.USER,
          List.of(), expiresAt);
      return null;
    });
    // The key's secret generation is stored with the bearer so a reset on any replica invalidates it.
    DockerAuthTokenDao.TokenRecord stored =
        inTransaction(() -> tokens.findValid(other, Instant.now()).orElseThrow());
    assertEquals(42L, stored.subjectApiKeyId());
    assertEquals("2".repeat(64), stored.subjectApiKeyGeneration());

    assertEquals(1, inTransaction(() -> tokens.deleteByApiKeyId(41L)));
    assertTrue(inTransaction(() -> tokens.findValid(rotated, Instant.now())).isEmpty());
    assertTrue(inTransaction(() -> tokens.findValid(other, Instant.now())).isPresent());
  }

  @Test
  void dockerAuthTokenCleanupIsBoundedAndPreservesUnexpiredTokens() {
    DockerAuthTokenDao tokens = stores().dockerAuthTokens();
    Instant cleanupAt = Instant.parse("2026-07-13T11:00:00Z");
    inTransaction(() -> {
      for (String tokenHash : List.of("c".repeat(64), "d".repeat(64), "e".repeat(64))) {
        tokens.insert(
            tokenHash,
            "security-scanner",
            "scanner",
            null,
            null,
            null,
            TokenKind.SECURITY_SCANNER,
            List.of(),
            cleanupAt.minusSeconds(1));
      }
      tokens.insert(
          "f".repeat(64),
          "security-scanner",
          "scanner",
          null,
          null,
          null,
          TokenKind.SECURITY_SCANNER,
          List.of(),
          cleanupAt.plusSeconds(60));
      return null;
    });

    assertEquals(0, inTransaction(() -> tokens.deleteExpired(cleanupAt, 0)));
    assertEquals(2, inTransaction(() -> tokens.deleteExpired(cleanupAt, 2)));
    assertEquals(1, inTransaction(() -> tokens.deleteExpired(cleanupAt, 2)));
    assertEquals(0, inTransaction(() -> tokens.deleteExpired(cleanupAt, 2)));
    assertTrue(inTransaction(() -> tokens.findValid("f".repeat(64), cleanupAt)).isPresent());
  }

  @Test
  void dockerDigestLookupChecksLiveBlobsInTheRequestedRepository() {
    class RollbackFixture extends RuntimeException {}
    assertThrows(RollbackFixture.class, () -> inTransaction(() -> {
      DockerManifestRecord child = dockerBrowseFixture("digest-lookup");
      long repo = child.repositoryId();
      String image = child.imageName();
      long other = createRepository("digest-lookup-other", RepositoryFormat.DOCKER);
      long store = stores().repositories().findById(repo).orElseThrow().blobStoreId();
      AssetBlobRecord blob = blob(store, "docker/layer", "digest-lookup-ref");
      long id = stores().assets().insertBlob(blob);
      String checksum = "sha256:" + blob.sha256();
      String legacyPrefix = "sha512:" + "a".repeat(191);
      String legacyDigest = legacyPrefix + "b";
      String differentDigest = legacyPrefix + "c";
      String path = "v2/acme/other/blobs/" + legacyDigest;
      stores().assets().insertAsset(new AssetRecord(
          null, repo, null, id, RepositoryFormat.DOCKER, path, sha256(path), legacyDigest,
          "BLOB", "application/octet-stream", blob.size(), null, Instant.now(),
          Map.of("docker", Map.of("digest", legacyDigest))));

      DockerRegistryDao registry = stores().dockerRegistry();
      assertTrue(registry.referencedDigestExists(repo, image, checksum));
      assertTrue(registry.referencedDigestExists(repo, image, legacyDigest));
      assertTrue(registry.referencedDigestExists(repo, image, child.digest()));
      assertFalse(registry.referencedDigestExists(other, image, checksum));
      assertFalse(registry.referencedDigestExists(other, image, legacyDigest));
      assertFalse(registry.referencedDigestExists(repo, "acme/other", child.digest()));
      assertFalse(registry.referencedDigestExists(repo, image, differentDigest));
      assertEquals(Optional.empty(), registry.findMissingReferencedDigest(repo, image, List.of()));
      var assets = stores().assets();
      assertEquals(id, assets.findDockerBlobsBySha256(repo, List.of(blob.sha256(), blob.sha256()))
          .get(blob.sha256()).id());
      assertTrue(assets.findDockerBlobsBySha256(other, List.of(blob.sha256())).isEmpty());
      assertTrue(assets.findDockerBlobsBySha256(repo, List.of()).isEmpty());
      String missing = "sha256:" + "f".repeat(64);
      assertEquals(Set.of(differentDigest, missing), registry.findMissingReferencedDigests(
          repo, image, List.of(checksum, child.digest(), legacyDigest, differentDigest, missing, missing)));
      assertEquals(Set.of(child.digest()), registry.findMissingReferencedDigests(
          repo, "acme/other", List.of(checksum, child.digest(), legacyDigest)));
      var large = java.util.stream.IntStream.range(0, 502)
          .mapToObj(i -> "sha256:%064x".formatted(i)).toList();
      assertEquals(Set.copyOf(large), registry.findMissingReferencedDigests(repo, image, large));
      assertEquals(Optional.empty(), registry.findMissingReferencedDigest(repo, image, List.of(checksum)));
      assertEquals(Optional.empty(), registry.findMissingReferencedDigest(repo, image, List.of(child.digest())));
      assertEquals(Optional.empty(), registry.findMissingReferencedDigest(
          repo, image, List.of(checksum, child.digest(), legacyDigest, checksum)));
      assertEquals(Optional.of(differentDigest), registry.findMissingReferencedDigest(
          repo, image, List.of(legacyDigest, differentDigest)));
      assertEquals(Optional.of(differentDigest), registry.findMissingReferencedDigest(
          repo, image, List.of(checksum, legacyDigest, differentDigest, "sha256:" + "f".repeat(64))));
      assertEquals(Optional.of(checksum), registry.findMissingReferencedDigest(
          other, image, List.of(checksum, legacyDigest)));

      stores().assets().markBlobDeletedById(id, "digest-lookup-test");
      assertTrue(assets.findDockerBlobsBySha256(repo, List.of(blob.sha256())).isEmpty());
      assertEquals(Set.of(checksum, legacyDigest), registry.findMissingReferencedDigests(
          repo, image, List.of(child.digest(), checksum, legacyDigest)));
      assertFalse(registry.referencedDigestExists(repo, image, checksum));
      assertFalse(registry.referencedDigestExists(repo, image, legacyDigest));
      assertEquals(Optional.of(checksum), registry.findMissingReferencedDigest(
          repo, image, List.of(child.digest(), checksum, legacyDigest)));
      registry.deleteManifest(repo, image, child.digest());
      assertFalse(registry.referencedDigestExists(repo, image, child.digest()));
      throw new RollbackFixture();
    }));
  }

  @Test
  void dockerUnreferencedBlobCleanupSqlIsPortable() {
    long dockerRepositoryId = createRepository("docker-cleanup", RepositoryFormat.DOCKER);
    long dockerBlobStoreId = stores().repositories().findById(dockerRepositoryId)
        .orElseThrow().blobStoreId();
    AssetBlobRecord dockerBlob = blob(
        dockerBlobStoreId, "docker/blobs/sha256/layer", "docker-layer-ref");
    long dockerBlobId = stores().assets().insertBlob(dockerBlob);
    String digest = "sha256:" + dockerBlob.sha256();
    String dockerPath = "v2/acme/app/blobs/" + digest;
    long dockerAssetId = stores().assets().insertAsset(new AssetRecord(
        null, dockerRepositoryId, null, dockerBlobId, RepositoryFormat.DOCKER,
        dockerPath, sha256(dockerPath), digest, "BLOB", "application/octet-stream",
        dockerBlob.size(), null, Instant.parse("2026-07-13T10:00:00Z"),
        Map.of("docker", Map.of("digest", digest))));

    assertEquals(dockerAssetId, stores().dockerRegistry()
        .findUnreferencedBlobAssetIdForCleanup(
            dockerRepositoryId, 0, 10, Instant.parse("2026-07-13T11:00:00Z"))
        .orElseThrow());
  }

  @Test
  void dockerBrowseDeletionPreservesTagsUntilTheLastReferenceAndCanBeRepushed() {
    DockerManifestRecord manifest = dockerBrowseFixture("docker-browse-delete");
    DockerRegistryDao registry = stores().dockerRegistry();
    long repo = manifest.repositoryId();
    String image = manifest.imageName();
    String digest = manifest.digest();
    assertEquals(0, inTransaction(() -> registry.deleteBrowseReference(repo, image, "missing")).deleted());
    assertThrows(IllegalStateException.class, () -> inTransaction(() -> {
      registry.deleteBrowseReference(repo, image, digest);
      throw new IllegalStateException("rollback administrative deletion");
    }));
    assertTrue(registry.findBrowseManifestByReferencePath(repo, image + "/manifests/" + digest).isPresent());

    var deleted = inTransaction(() -> registry.deleteBrowseReference(repo, image, digest));
    assertEquals(1, deleted.deleted());
    assertNull(deleted.assetId(), "tag-owned manifest content must not be released");
    assertNull(deleted.assetBlobId());
    assertFalse(registry.findManifestByDigest(repo, image, digest).orElseThrow().hasDigestReference());
    assertEquals(List.of("1.0.0", "latest"), registry.listBrowseReferences(repo, image).stream()
        .map(DockerRegistryDao.BrowseReferenceRow::reference).toList());
    assertTrue(registry.findBrowseManifestByReferencePath(repo, image + "/manifests/" + digest).isEmpty());
    assertTrue(registry.findBrowseManifestByReferencePath(repo, image + "/manifests/1.0.0").isPresent());
    assertEquals(0, inTransaction(() -> registry.deleteBrowseReference(repo, image, digest)).deleted());
    assertNull(inTransaction(() -> registry.deleteBrowseReference(repo, image, "latest")).assetId());
    assertTrue(registry.findManifestByTag(repo, image, "1.0.0").isPresent());
    var last = inTransaction(() -> registry.deleteBrowseReference(repo, image, "1.0.0"));
    assertEquals(1, last.deleted());
    assertEquals(manifest.assetId(), last.assetId());
    assertNotNull(last.assetBlobId());
    assertTrue(registry.findManifestByDigest(repo, image, digest).isEmpty());
    assertTrue(registry.listBrowseReferences(repo, image).isEmpty());

    inTransaction(() -> registry.upsertManifest(manifest));
    assertTrue(registry.findBrowseManifestByReferencePath(repo, image + "/manifests/" + digest).isPresent());
    assertEquals(List.of(digest), registry.listBrowseReferences(repo, image).stream()
        .map(DockerRegistryDao.BrowseReferenceRow::reference).toList());
    assertEquals(manifest.assetId(), inTransaction(() ->
        registry.deleteBrowseReference(repo, image, digest)).assetId(), "untagged digest can be released");
  }

  @Test
  void dockerBrowseDigestDeletionSerializesAcrossReplicas() throws Exception {
    DockerManifestRecord manifest = dockerBrowseFixture("docker-browse-concurrent");
    DockerRegistryDao registry = stores().dockerRegistry();
    CountDownLatch locked = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    try (var executor = Executors.newFixedThreadPool(2)) {
      var first = executor.submit(() -> inTransaction(() -> {
        var deleted = registry.deleteBrowseReference(
            manifest.repositoryId(), manifest.imageName(), manifest.digest());
        locked.countDown();
        await(release);
        return deleted.deleted();
      }));
      assertTrue(locked.await(30, java.util.concurrent.TimeUnit.SECONDS));
      var second = executor.submit(() -> inTransaction(() -> registry.deleteBrowseReference(
          manifest.repositoryId(), manifest.imageName(), manifest.digest()).deleted()));
      try {
        assertThrows(java.util.concurrent.TimeoutException.class,
            () -> second.get(250, java.util.concurrent.TimeUnit.MILLISECONDS));
      } finally {
        release.countDown();
      }
      assertEquals(1, first.get(30, java.util.concurrent.TimeUnit.SECONDS));
      assertEquals(0, second.get(30, java.util.concurrent.TimeUnit.SECONDS));
    } finally {
      release.countDown();
    }
    assertEquals(List.of("1.0.0", "latest"), registry.listTags(
        manifest.repositoryId(), manifest.imageName(), null, 10));
  }

  @Test
  void dockerBrowseDeleteUsesTheCurrentAssetAfterWaitingForRepublish() throws Exception {
    DockerManifestRecord manifest = dockerBrowseFixture("docker-browse-republish");
    DockerRegistryDao registry = stores().dockerRegistry();
    long repo = manifest.repositoryId();
    inTransaction(() -> {
      registry.deleteTag(repo, manifest.imageName(), "latest");
      registry.deleteTag(repo, manifest.imageName(), "1.0.0");
      return null;
    });
    AssetRecord prior = stores().assets().findAssetById(manifest.assetId()).orElseThrow();
    CountDownLatch publishing = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    try (var executor = Executors.newFixedThreadPool(2)) {
      var writer = executor.submit(() -> inTransaction(() -> {
        registry.findManifestByDigestForUpdate(repo, manifest.imageName(), manifest.digest()).orElseThrow();
        String path = prior.path() + "/replacement";
        long assetId = stores().assets().insertAsset(new AssetRecord(null, repo, null, prior.assetBlobId(),
            prior.format(), path, PersistenceHashes.pathHash(path), prior.name(), prior.kind(),
            prior.contentType(), prior.size(), null, Instant.now(), prior.attributes()));
        registry.upsertManifest(new DockerManifestRecord(manifest.id(), repo, manifest.imageName(),
            manifest.imageNameHash(), manifest.digestAlgorithm(), manifest.digest(), manifest.digestHash(),
            manifest.mediaType(), null, null, null, assetId, manifest.size(), "publisher", "127.0.0.1",
            null, Map.of(), manifest.createdAt(), Instant.now()));
        publishing.countDown();
        await(release);
        return assetId;
      }));
      assertTrue(publishing.await(30, java.util.concurrent.TimeUnit.SECONDS));
      var deleting = executor.submit(() -> inTransaction(() -> registry.deleteBrowseReference(
          repo, manifest.imageName(), manifest.digest())));
      try {
        assertThrows(java.util.concurrent.TimeoutException.class,
            () -> deleting.get(250, java.util.concurrent.TimeUnit.MILLISECONDS));
      } finally {
        release.countDown();
      }
      long publishedAsset = writer.get(30, java.util.concurrent.TimeUnit.SECONDS);
      var deleted = deleting.get(30, java.util.concurrent.TimeUnit.SECONDS);
      assertEquals(publishedAsset, deleted.assetId());
      assertEquals(prior.assetBlobId(), deleted.assetBlobId());
    } finally {
      release.countDown();
    }
  }

  private DockerManifestRecord dockerBrowseFixture(String repositoryName) {
    long repositoryId = createRepository(repositoryName, RepositoryFormat.DOCKER);
    long blobStoreId = stores().repositories().findById(repositoryId).orElseThrow().blobStoreId();
    Instant now = Instant.now();
    long blobId = stores().assets().insertBlob(
        blob(blobStoreId, "docker/manifests/acme/app/v1", repositoryName + "-manifest"));
    String image = "acme/app";
    String digest = "sha256:" + "a".repeat(64);
    String path = "docker/manifests/acme/app/sha256/" + "a".repeat(64);
    long assetId = stores().assets().insertAsset(new AssetRecord(
        null, repositoryId, null, blobId, RepositoryFormat.DOCKER,
        path, PersistenceHashes.sha256(path), "manifest.json", "MANIFEST",
        "application/vnd.oci.image.manifest.v1+json", 42L, null, now, Map.of()));
    return inTransaction(() -> {
      DockerManifestRecord manifest = stores().dockerRegistry().upsertManifest(new DockerManifestRecord(
          null, repositoryId, image, PersistenceHashes.sha256(image), "sha256", digest, PersistenceHashes.sha256(digest),
          "application/vnd.oci.image.manifest.v1+json", null, null, null, assetId, 42L,
          "contract", "127.0.0.1", null, Map.of(), now, now));
      for (String tag : List.of("latest", "1.0.0")) {
        stores().dockerRegistry().upsertTag(new DockerTagRecord(null, repositoryId, image, PersistenceHashes.sha256(image),
            tag, PersistenceHashes.sha256(tag), manifest.id(), digest, "contract", "127.0.0.1", now, now));
      }
      return manifest;
    });
  }

  @Test
  void dockerCleanupBatchReadsAndLocksArePortable() {
    long repositoryId = createRepository("docker-cleanup-batches", RepositoryFormat.DOCKER);
    long blobStoreId = stores().repositories().findById(repositoryId).orElseThrow().blobStoreId();
    Instant now = Instant.parse("2026-08-02T01:00:00Z");
    long blobId = stores().assets().insertBlob(
        blob(blobStoreId, "docker/manifests/acme/app/v1", "docker-cleanup-manifest"));
    String assetPath = "v2/acme/app/manifests/v1";
    long assetId = stores().assets().insertAsset(new AssetRecord(
        null, repositoryId, null, blobId, RepositoryFormat.DOCKER,
        assetPath, PersistenceHashes.pathHash(assetPath), "manifest.json", "MANIFEST",
        "application/vnd.oci.image.manifest.v1+json", 42L, now.minusSeconds(60), now,
        Map.of()));
    String imageName = "acme/app";
    String digest = "sha256:" + "a".repeat(64);
    DockerRegistryDao registry = stores().dockerRegistry();
    DockerManifestRecord manifest = inTransaction(() -> registry.upsertManifest(
        new DockerManifestRecord(
            null,
            repositoryId,
            imageName,
            PersistenceHashes.sha256(imageName),
            "sha256",
            digest,
            PersistenceHashes.sha256(digest),
            "application/vnd.oci.image.manifest.v1+json",
            null,
            null,
            null,
            assetId,
            42,
            "contract",
            "127.0.0.1",
            null,
            Map.of("source", "cleanup-contract"),
            now,
            now)));
    inTransaction(() -> {
      registry.upsertTag(new DockerTagRecord(
          null,
          repositoryId,
          imageName,
          PersistenceHashes.sha256(imageName),
          "latest",
          PersistenceHashes.sha256("latest"),
          manifest.id(),
          digest,
          "contract",
          "127.0.0.1",
          now,
          now));
      return null;
    });

    assertEquals(manifest.id(), inTransaction(() -> registry.findManifestByDigestForUpdate(
        repositoryId, imageName, digest)).orElseThrow().id());
    assertEquals(List.of("latest"), registry.listTagsForManifests(
        List.of(manifest.id(), manifest.id(), 999_999L)).get(manifest.id()).stream()
        .map(DockerTagRecord::tag).toList());
    List<Long> largeAssetIdBatch = new ArrayList<>();
    largeAssetIdBatch.add(assetId);
    for (long candidateId = 1_000_000; candidateId < 1_001_200; candidateId++) {
      largeAssetIdBatch.add(candidateId);
    }
    assertEquals(
        manifest.id(),
        registry.findManifestsByAssetIds(largeAssetIdBatch).get(assetId).id(),
        "large cleanup candidate sets must be read through bounded IN-query batches");
    var alias = registry.listCleanupAliases(List.of(manifest.id())).getFirst();
    assertEquals("latest", alias.tag());
    assertEquals(digest, alias.manifestDigest());
    assertEquals(alias, inTransaction(() -> registry.listCleanupAliasesForUpdate(manifest.id())).getFirst());
    var tagPage = registry.listCleanupTagPage(repositoryId, 0L, 1);
    var tagRow = tagPage.getFirst();
    assertEquals(assetId, tagRow.assetId());
    assertEquals(tagRow.tag().id(), registry.findCleanupTag(repositoryId, tagRow.tag().id()).orElseThrow().tag().id());
    assertTrue(registry.listCleanupTagPage(repositoryId, tagRow.tag().id(), 1).isEmpty());
    assertTrue(registry.listTagsForManifests(null).isEmpty());
    assertEquals("latest", inTransaction(() ->
        registry.listTagsForManifestForUpdate(manifest.id())).getFirst().tag());
    DockerRegistryDao.CleanupManifestCandidate candidate =
        registry.listManifestCleanupCandidatesPage(repositoryId, 0, 10).getFirst();
    assertEquals(assetId, candidate.assetId());
    assertEquals(now.minusSeconds(60), candidate.lastDownloadedAt());
    assertTrue(registry.listManifestCleanupCandidatesPage(repositoryId, assetId, 10).isEmpty());

    var cleanup = stores().cleanupPolicies();
    var ids = List.of(manifest.id(), manifest.id(), 999_999L);
    String key = "docker-tag:acme/app:latest";
    long otherRepo = createRepository("docker-cleanup-other", RepositoryFormat.DOCKER);
    createDockerTagHold(otherRepo, key, true, null, null, now);
    createDockerTagHold(repositoryId, "docker-tag:acme/app:Latest", true, null, null, now);
    createDockerTagHold(repositoryId, key, false, null, null, now);
    createDockerTagHold(repositoryId, key, true, now, null, now);
    createDockerTagHold(repositoryId, key, true, null, now.minusSeconds(1), now);
    assertTrue(cleanup.findDockerTagProtections(repositoryId, ids, now).isEmpty());
    long active = createDockerTagHold(repositoryId, key, true, now.plusSeconds(1), now, now);
    assertEquals(active, cleanup.findDockerTagProtections(repositoryId, ids, now).get(manifest.id()).id());
    assertTrue(cleanup.findDockerTagProtections(otherRepo, ids, now).isEmpty());
    assertTrue(cleanup.findDockerTagProtections(repositoryId, ids, now.plusSeconds(1)).isEmpty());
  }

  private long createDockerTagHold(long repositoryId, String key, boolean enabled,
      Instant expires, Instant freshUntil, Instant now) {
    return stores().cleanupPolicies().createProtection(new CleanupPolicyDao.CleanupProtection(
        null, "SUBJECT", repositoryId, "DOCKER_TAG", key, PersistenceHashes.sha256(key),
        "MANUAL", null, "tag hold", enabled, expires, freshUntil, "contract", now, now));
  }

  @Test
  void rawDirectoryBatchesRespectRepositoryParentAndSurvivingComponentReferences() {
    long repo = createRepository("browse-flat", RepositoryFormat.RAW);
    long other = createRepository("browse-other", RepositoryFormat.RAW);
    var assets = stores().assets();
    var nodes = stores().browseNodes();
    var components = stores().components();
    long shared = components.upsertReturningId(component(repo,
        RepositoryFormat.RAW, "", "shared", "1", Map.of(), Instant.EPOCH));
    var ids = new ArrayList<Long>();
    for (String path : List.of("flat/a", "flat/b", "keep/c")) {
      long id = assets.insertAsset(new AssetRecord(null, repo, shared, null, RepositoryFormat.RAW,
          path, sha256(path), path, "FILE", "text/plain", 1L, null, Instant.EPOCH, Map.of()));
      nodes.upsertPathAncestors(repo, path, id, shared);
      ids.add(id);
    }
    long directory = nodes.findNode(repo, "flat").orElseThrow().id();
    var selected = ids.subList(0, 2);
    inReadCommittedTransaction(() -> {
      assertFalse(components.lockComponentsForDeletion(other, List.of(shared)));
      assertFalse(assets.lockAssetsForDeletion(other, selected));
      assertTrue(components.lockComponentsForDeletion(repo, List.of(shared)));
      assertTrue(assets.lockAssetsForDeletion(repo, selected));
      nodes.lockPrunableAncestors(directory);
      assertFalse(nodes.deleteFlatLeaves(other, directory, selected));
      assertFalse(nodes.deleteFlatLeaves(repo, directory, ids), "one leaf belongs to another parent");
      assertEquals(2, nodes.listChildren(repo, "flat").size());
      assertTrue(nodes.deleteFlatLeaves(repo, directory, selected));
      var files = selected.stream().map(id -> assets.findAssetById(id).orElseThrow()).toList();
      assertThrows(IllegalArgumentException.class, () -> assets.deleteLockedRawAssets(other, files));
      assets.deleteLockedRawAssets(repo, files);
      components.deleteEmptyComponents(repo, List.of(shared));
      return null;
    });
    assertTrue(assets.findAssetsByIds(selected).isEmpty());
    assertTrue(nodes.findNode(repo, "flat").isEmpty());
    assertEquals(ids.getLast(), nodes.findNode(repo, "keep/c").orElseThrow().assetId());
    assertTrue(components.findById(shared).isPresent());
  }

  @Test
  void browseSubtreeFlagsSupportBooleanReactivationAndPruning() {
    long repositoryId = createRepository("browse-boolean", RepositoryFormat.MAVEN2);
    String path = "com/acme/app/1.0/app-1.0.jar";

    stores().browseNodes().upsertPathAncestors(repositoryId, path, null, null);
    var emptyRoot = stores().browseNodes().listChildren(repositoryId, "").getFirst();
    assertEquals("com", emptyRoot.path());
    assertFalse(emptyRoot.hasAssetSubtree());

    long blobStoreId = stores().repositories().findById(repositoryId).orElseThrow().blobStoreId();
    long blobId = stores().assets().insertBlob(
        blob(blobStoreId, "browse/app-1.0.jar", "browse-app-ref"));
    long assetId = stores().assets().insertAsset(new AssetRecord(
        null, repositoryId, null, blobId, RepositoryFormat.MAVEN2,
        path, sha256(path), "app-1.0.jar", "ARTIFACT", "application/java-archive",
        42L, null, Instant.parse("2026-07-13T10:00:00Z"), Map.of()));

    stores().browseNodes().upsertPathAncestors(repositoryId, path, assetId, null);
    assertTrue(stores().browseNodes().listChildren(repositoryId, "").getFirst().hasAssetSubtree());
    assertEquals(
        Map.of(assetId, path),
        stores().browseNodes().findPathsByAssetIds(List.of(assetId, assetId, 999_999L)),
        "asset lookup must return the indexed Repository Browser projection path");

    assertEquals(1, stores().browseNodes().deleteByAssetId(assetId));
    assertTrue(stores().browseNodes().listChildren(repositoryId, "").isEmpty());
  }

  @Test
  void groupMemberOrderAndReplacementAreStable() {
    long first = createRepository("member-first", RepositoryFormat.MAVEN2);
    long second = createRepository("member-second", RepositoryFormat.MAVEN2);
    long third = createRepository("member-third", RepositoryFormat.MAVEN2);
    long group = stores().repositories().insert(new RepositoryRecord(
        null, "maven-public", RepositoryFormat.MAVEN2, RepositoryType.GROUP,
        "maven2-group", true, null, null, null, null, null, null, true, Map.of()));

    stores().repositories().addMember(group, first, 20);
    stores().repositories().addMember(group, second, 10);
    assertEquals(List.of("member-second", "member-first"),
        stores().repositories().listMembers(group).stream().map(RepositoryRecord::name).toList());

    stores().repositories().replaceMembers(group, List.of(third, first, second));
    assertEquals(List.of("member-third", "member-first", "member-second"),
        stores().repositories().listMembers(group).stream().map(RepositoryRecord::name).toList());
    assertEquals(List.of("maven-public"),
        stores().repositories().listGroupsContaining(first).stream().map(RepositoryRecord::name).toList());
    var dao = stores().repositories();
    assertEquals(Map.of(first, List.of(group), second, List.of(group), third, List.of(group)),
        dao.findParentGroupIds(java.util.Arrays.asList(first, second, third, first, null)));
    assertEquals(Map.of(), dao.findParentGroupIds(List.of()));
    assertEquals(Map.of(), dao.findParentGroupIds(null));
    assertEquals(Map.of(), dao.findParentGroupIds(java.util.Arrays.asList((Long) null)));
    List<Long> batch = new ArrayList<>(java.util.stream.LongStream.rangeClosed(-600, -1).boxed().toList());
    batch.add(first);
    assertEquals(Map.of(first, List.of(group)), dao.findParentGroupIds(batch));
    dao.clearMembers(group);
    assertEquals(Map.of(), dao.findParentGroupIds(List.of(first, second, third)));

  }

  @Test
  void auditFilteringFreeTextAndPaginationHaveIdenticalSemantics() {
    var audit = stores().securityAudit();
    audit.insert(auditRecord(LocalDateTime.of(2026, 7, 13, 8, 0), "alice", "GET",
        "/repository/releases/a.jar", 200, "SUCCESS", Map.of("traceId", "trace-one")));
    audit.insert(auditRecord(LocalDateTime.of(2026, 7, 13, 9, 0), "bob", "PUT",
        "/repository/releases/b.jar", 201, "SUCCESS", Map.of("traceId", "trace-two")));
    audit.insert(auditRecord(LocalDateTime.of(2026, 7, 13, 10, 0), "alice", "DELETE",
        "/repository/releases/c.jar", 403, "DENIED", Map.of("reason", "policy")));

    var filtered = audit.search(new SecurityAuditDao.AuditLogQuery(
        null, null, " ALICE ", null, null, "/repository/releases", null,
        null, null, null, null, 0, 10));
    assertEquals(2, filtered.total());
    assertEquals(List.of("DELETE", "GET"), filtered.items().stream().map(item -> item.method()).toList());

    var freeText = audit.search(new SecurityAuditDao.AuditLogQuery(
        "trace-two", null, null, null, null, null, null, null, null,
        null, null, 0, 10));
    assertEquals(1, freeText.total());
    assertEquals("bob", freeText.items().getFirst().actorUserId());

    var firstPage = audit.search(new SecurityAuditDao.AuditLogQuery(
        null, null, null, null, null, null, null, null, null,
        null, null, 0, 1));
    var secondPage = audit.search(new SecurityAuditDao.AuditLogQuery(
        null, null, null, null, null, null, null, null, null,
        null, null, 1, 1));
    assertEquals(3, firstPage.total());
    assertNotEquals(firstPage.items().getFirst().id(), secondPage.items().getFirst().id());
  }

  @Test
  void markerClaimsPartitionConcurrentWorkersAndFailuresReenqueue() throws Exception {
    long repositoryId = createRepository("claim-markers", RepositoryFormat.MAVEN2);
    for (int index = 0; index < 8; index++) {
      stores().metadataRebuild().enqueue(repositoryId, "ga:com.acme/app-" + index);
      stores().repositoryIndexRebuild().enqueue(
          repositoryId, RepositoryIndexRebuildDao.PYPI_PROJECT, "app-" + index);
    }

    List<Callable<String>> metadataClaims = new ArrayList<>();
    List<Callable<String>> indexClaims = new ArrayList<>();
    for (int index = 0; index < 8; index++) {
      metadataClaims.add(() -> inTransaction(() ->
          stores().metadataRebuild().claim(1).getFirst().scopeKey()));
      indexClaims.add(() -> inTransaction(() ->
          stores().repositoryIndexRebuild().claim(1).getFirst().scopeKey()));
    }
    Set<String> claimedMetadata = new HashSet<>(invokeConcurrently(metadataClaims, 4));
    Set<String> claimedIndexes = new HashSet<>(invokeConcurrently(indexClaims, 4));
    assertEquals(8, claimedMetadata.size());
    assertEquals(8, claimedIndexes.size());
    assertEquals(0L, stores().metadataRebuild().countBacklog());
    assertEquals(0L, stores().repositoryIndexRebuild().countBacklog());

    var metadataFailure = new com.github.klboke.kkrepo.persistence.jdbc.api.MetadataRebuildDao.Claim(
        repositoryId, "ga:com.acme/failure", Instant.now(), 0, null);
    stores().metadataRebuild().reenqueueFailure(metadataFailure, new IllegalStateException("boom"));
    var indexFailure = new RepositoryIndexRebuildDao.Claim(
        repositoryId, RepositoryIndexRebuildDao.HELM_INDEX, "", Instant.now(), 0, null);
    stores().repositoryIndexRebuild().reenqueueFailure(indexFailure, new IllegalStateException("boom"));
    assertEquals(1L, stores().metadataRebuild().countFailures());
    assertEquals(1L, stores().repositoryIndexRebuild().countFailures());
  }

  @Test
  void yumScopesCoalesceAndFullRebuildsCannotOvertakeAnotherReplica() throws Exception {
    long first = createRepository("yum-scopes-first", RepositoryFormat.YUM);
    long second = createRepository("yum-scopes-second", RepositoryFormat.YUM);
    var queue = stores().repositoryIndexRebuild();
    queue.enqueue(first, RepositoryIndexRebuildDao.YUM_METADATA, "1:fedora-45/");
    queue.enqueue(first, RepositoryIndexRebuildDao.YUM_METADATA, "1:fedora-45/");
    queue.enqueue(first, RepositoryIndexRebuildDao.YUM_METADATA);
    queue.enqueue(second, RepositoryIndexRebuildDao.YUM_METADATA, "1:fedora-44/");
    assertEquals(3, queue.countBacklog());
    assertTrue(inTransaction(() -> queue.claim(10)).isEmpty());
    var claimed = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    var heldScope = new java.util.concurrent.atomic.AtomicReference<String>();
    try (var executor = Executors.newFixedThreadPool(2)) {
      var firstWorker = executor.submit(() -> inTransaction(() -> {
        var work = queue.claimYum(1);
        assertEquals(first, work.getFirst().repositoryId());
        heldScope.set(work.getFirst().scopeKey());
        claimed.countDown();
        try {
          assertTrue(release.await(10, java.util.concurrent.TimeUnit.SECONDS));
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
          throw new IllegalStateException(e);
        }
        return work;
      }));
      java.util.concurrent.Future<?> concurrentMutation = null;
      try {
        assertTrue(claimed.await(10, java.util.concurrent.TimeUnit.SECONDS));
        var sibling = executor.submit(() -> inTransaction(() -> queue.claimYum(10)))
            .get(10, java.util.concurrent.TimeUnit.SECONDS);
        assertEquals(List.of(second), sibling.stream().map(RepositoryIndexRebuildDao.Claim::repositoryId).toList());
        var mutationStarted = new CountDownLatch(1);
        concurrentMutation = executor.submit(() -> {
          mutationStarted.countDown();
          queue.enqueue(first, RepositoryIndexRebuildDao.YUM_METADATA, heldScope.get());
        });
        assertTrue(mutationStarted.await(10, java.util.concurrent.TimeUnit.SECONDS));
      } finally {
        release.countDown();
      }
      assertEquals(1, firstWorker.get(10, java.util.concurrent.TimeUnit.SECONDS).size());
      concurrentMutation.get(10, java.util.concurrent.TimeUnit.SECONDS);
    }
    // A rolled-back rebuild retains its outstanding work, including the other scope on this repo.
    assertThrows(IllegalStateException.class, () -> inTransaction(() -> {
      assertEquals(2, queue.claimYum(10).size());
      throw new IllegalStateException("publication failed");
    }));
    assertEquals(2, queue.countBacklog());
    queue.enqueue(first, RepositoryIndexRebuildDao.YUM_METADATA, "1:fedora-46/");
    assertEquals(3, inTransaction(() -> queue.claimYum(10)).size());
    assertEquals(0, queue.countBacklog());
    // Reversible UTF-8 hex scopes preserve case/accent-distinct roots on MySQL's shared CI key.
    var roots = List.of("Fedora-45/", "fedora-45/", "fédora-45/");
    Set<String> scopes = new HashSet<>();
    for (String root : roots) {
      String scope = "d1:" + java.util.HexFormat.of().formatHex(root.getBytes(StandardCharsets.UTF_8));
      scopes.add(scope);
      queue.enqueue(first, RepositoryIndexRebuildDao.YUM_METADATA, scope);
    }
    assertEquals(roots.size(), queue.countBacklog());
    assertEquals(scopes, new HashSet<>(inTransaction(() -> queue.claimYum(10)).stream()
        .map(RepositoryIndexRebuildDao.Claim::scopeKey).toList()));
  }

  @Test
  void repositoryIndexMarkerAcknowledgementCannotDeleteANewerRequest() {
    long repositoryId = createRepository("tracked-index-marker", RepositoryFormat.HELM);
    RepositoryIndexRebuildDao queue = stores().repositoryIndexRebuild();

    String first = queue.enqueueHelmGroupInvalidation(
        repositoryId,
        RepositoryIndexRebuildDao.HELM_GROUP_INVALIDATION);
    String second = queue.enqueueHelmGroupInvalidation(
        repositoryId,
        RepositoryIndexRebuildDao.HELM_GROUP_INVALIDATION);

    assertNotEquals(first, second);
    assertFalse(queue.acknowledgeHelmGroupInvalidationIfRequestToken(
        repositoryId,
        RepositoryIndexRebuildDao.HELM_GROUP_INVALIDATION,
        first));
    assertTrue(queue.hasPending(
        repositoryId,
        RepositoryIndexRebuildDao.HELM_GROUP_INVALIDATION,
        RepositoryIndexRebuildDao.ROOT_SCOPE));

    String cacheVersionName = "helm-group-rollback-" + repositoryId;
    assertThrows(IllegalStateException.class, () -> inTransaction(() -> {
      assertTrue(queue.acknowledgeHelmGroupInvalidationIfRequestToken(
          repositoryId,
          RepositoryIndexRebuildDao.HELM_GROUP_INVALIDATION,
          second));
      stores().cacheVersions().bump(cacheVersionName);
      throw new IllegalStateException("force marker and watermark rollback");
    }));
    assertTrue(queue.hasPending(
        repositoryId,
        RepositoryIndexRebuildDao.HELM_GROUP_INVALIDATION,
        RepositoryIndexRebuildDao.ROOT_SCOPE));
    assertEquals(0L, stores().cacheVersions().current(cacheVersionName));

    assertTrue(queue.acknowledgeHelmGroupInvalidationIfRequestToken(
        repositoryId,
        RepositoryIndexRebuildDao.HELM_GROUP_INVALIDATION,
        second));
    assertFalse(queue.hasPending(
        repositoryId,
        RepositoryIndexRebuildDao.HELM_GROUP_INVALIDATION,
        RepositoryIndexRebuildDao.ROOT_SCOPE));
  }

  @Test
  void helmGroupInvalidationsAreInvisibleToPreFeatureRepositoryIndexClaims() {
    long repositoryId = createRepository("dedicated-helm-group-marker", RepositoryFormat.HELM);
    RepositoryIndexRebuildDao queue = stores().repositoryIndexRebuild();
    queue.enqueueHelmGroupInvalidation(
        repositoryId, RepositoryIndexRebuildDao.HELM_GROUP_CONTENT_INVALIDATION);

    assertEquals(1L, queue.countBacklog());
    assertTrue(inTransaction(() -> queue.claim(1)).isEmpty());
    List<RepositoryIndexRebuildDao.Claim> claimed =
        inTransaction(() -> queue.claimHelmGroupInvalidations(1));

    assertEquals(1, claimed.size());
    assertEquals(repositoryId, claimed.getFirst().repositoryId());
    assertEquals(
        RepositoryIndexRebuildDao.HELM_GROUP_CONTENT_INVALIDATION,
        claimed.getFirst().indexKind());
    queue.reenqueueFailure(claimed.getFirst(), new IllegalStateException("watermark unavailable"));
    assertEquals(1L, queue.countFailures());
    assertEquals(1, inTransaction(() -> queue.claimHelmGroupInvalidations(1)).size());
    assertFalse(queue.hasPending(
        repositoryId,
        RepositoryIndexRebuildDao.HELM_GROUP_CONTENT_INVALIDATION,
        RepositoryIndexRebuildDao.ROOT_SCOPE));
  }

  @Test
  void dockerChunkOwnershipTransfersOnlyOnCommit() {
    var uploads = stores().dockerUploads();
    long repo = createRepository("upload-transfer", RepositoryFormat.DOCKER);
    uploads.insertSession(new DockerUploadSessionRecord(
        "transfer", repo, "acme/app", sha256("acme/app"), "STARTED", 0,
        null, null, "alice", "127.0.0.1", Instant.now().plusSeconds(600), null, null,
        Map.of("node", "one"), null, null));
    var first = inTransaction(() -> {
      uploads.lockSession("transfer").orElseThrow();
      uploads.appendChunk("transfer", 0, 0, 3, "blob://bucket/key", "key", "abcd", 4, 4);
      return uploads.listChunks("transfer").getFirst();
    });
    var attributes = uploads.findSession("transfer").orElseThrow().attributes();
    assertEquals("one", attributes.get("node"));
    assertEquals("key", attributes.get(DockerUploadDao.PROMOTABLE_CHUNK));
    assertThrows(IllegalStateException.class, () -> inTransaction(() -> {
      uploads.lockSession("transfer").orElseThrow();
      uploads.releaseChunk("transfer", first.id(), "key");
      uploads.releaseChunk("transfer", first.id(), "key");
      return null;
    }));
    assertEquals(first, uploads.listChunks("transfer").getFirst());
    inTransaction(() -> {
      uploads.lockSession("transfer").orElseThrow();
      uploads.releaseChunk("transfer", first.id(), "key");
      uploads.completeSession("transfer", "sha256:abcd", "sha256", 4);
      return null;
    });
    var published = uploads.listChunks("transfer").getFirst();
    assertNull(published.blobRef());
    assertEquals("key", published.objectKey());
    assertEquals(1, uploads.deleteSession("transfer"));
  }

  @Test
  void blobGcDockerAndPubUploadCoordinationRoundTrip() throws Exception {
    long repositoryId = createRepository("upload-coordination", RepositoryFormat.DOCKER);
    long blobStoreId = stores().repositories().findById(repositoryId).orElseThrow().blobStoreId();
    long deletedBlobId = stores().assets().insertBlob(blob(
        blobStoreId, "gc/deleted-layer", "gc-ref"));
    stores().assets().markBlobDeletedById(deletedBlobId, "contract cleanup");
    var gcClaims = inTransaction(() -> stores().assets().claimDeletedBlobsForGc(
        10, Instant.now().plusSeconds(1), Instant.EPOCH));
    assertEquals(List.of(deletedBlobId), gcClaims.stream().map(AssetBlobRecord::id).toList());
    assertEquals(1, stores().assets().releaseBlobGcClaim(deletedBlobId));

    Instant expiresAt = Instant.now().plusSeconds(600);
    stores().dockerUploads().insertSession(new DockerUploadSessionRecord(
        "docker-session", repositoryId, "acme/app", sha256("acme/app"), "STARTED", 0,
        null, null, "alice", "127.0.0.1", expiresAt, null, null,
        Map.of("node", "one"), null, null));
    List<Callable<Long>> chunkAppends = new ArrayList<>();
    for (int index = 0; index < 4; index++) {
      chunkAppends.add(() -> inTransaction(() -> {
        var session = stores().dockerUploads().lockSession("docker-session").orElseThrow();
        int chunkIndex = stores().dockerUploads().nextChunkIndex("docker-session");
        long startOffset = session.nextOffset();
        long nextOffset = startOffset + 4;
        stores().dockerUploads().appendChunk(
            "docker-session", chunkIndex, startOffset, nextOffset - 1,
            "chunk-ref-" + chunkIndex, "chunks/" + chunkIndex, "abcd", 4, nextOffset);
        return startOffset;
      }));
    }
    assertEquals(List.of(0L, 4L, 8L, 12L),
        invokeConcurrently(chunkAppends, 4).stream().sorted().toList());
    inTransaction(() -> {
      stores().dockerUploads().lockSession("docker-session").orElseThrow();
      stores().dockerUploads().completeSession("docker-session", "sha256:abcd", "sha256", 16L);
      return null;
    });
    assertEquals(16L,
        stores().dockerUploads().findSession("docker-session").orElseThrow().nextOffset());
    assertEquals(List.of(0, 1, 2, 3), stores().dockerUploads().listChunks("docker-session")
        .stream().map(chunk -> chunk.chunkIndex()).toList());
    assertEquals(1, inTransaction(() -> stores().dockerUploads().claimTerminalSessions(
        Instant.now(), "worker-one", Instant.now().plusSeconds(30), 10)).size());

    long pubId = stores().pubUploadSessions().insert(new PubUploadSessionRecord(
        null, repositoryId, "pub-session", "field-token", "alice", null,
        PubUploadSessionDao.STATUS_NEW, expiresAt, null, null, null, null, null, null, null,
        null, null, null, Map.of(), null, null, null, null));
    inTransaction(() -> {
      assertEquals(pubId, stores().pubUploadSessions().lockById(pubId).orElseThrow().id());
      stores().pubUploadSessions().markUploaded(
          pubId, blobStoreId, "pub-ref", "pub/pkg.tar.gz", "md5", "sha1", "sha256",
          "sha512", 99, "acme_pkg", "1.0.0", Map.of("name", "acme_pkg"));
      stores().pubUploadSessions().markFinalized(pubId, Instant.parse("2026-07-13T11:00:00Z"));
      return null;
    });
    var finalized = stores().pubUploadSessions().find(repositoryId, "pub-session").orElseThrow();
    assertEquals(PubUploadSessionDao.STATUS_FINALIZED, finalized.status());
    assertEquals(Map.of("name", "acme_pkg"), finalized.pubspec());
    assertNotNull(finalized.finalizedAt());
  }

  @Test
  void repositoryMigrationAssetsCanBeClaimedFailedRetriedAndCompleted() throws Exception {
    long repositoryId = createRepository("migration-target", RepositoryFormat.MAVEN2);
    long migrationJobId = createMigrationJob(true);
    long repositoryJobId = migrationRepository(migrationJobId, repositoryId, "migration-target", 8);

    Set<Long> concurrentlyClaimedIds = java.util.concurrent.ConcurrentHashMap.newKeySet();
    List<Callable<List<RepositoryDataMigrationDao.AssetClaim>>> workerClaims = new ArrayList<>();
    for (int index = 0; index < 4; index++) {
      workerClaims.add(() -> {
        List<RepositoryDataMigrationDao.AssetClaim> workerClaimsResult = new ArrayList<>();
        for (int attempt = 0; attempt < 100; attempt++) {
          if (concurrentlyClaimedIds.size() == 8) {
            return workerClaimsResult;
          }
          List<RepositoryDataMigrationDao.AssetClaim> claims = inTransaction(() ->
              stores().repositoryDataMigrations().claimAssetsForMigration(
                  migrationJobId, 2, 3, 60));
          for (RepositoryDataMigrationDao.AssetClaim claim : claims) {
            assertTrue(concurrentlyClaimedIds.add(claim.asset().id()),
                () -> "Asset was claimed by more than one worker: " + claim.asset().id());
            workerClaimsResult.add(claim);
          }
          if (claims.isEmpty()) {
            Thread.sleep(10);
          }
        }
        return workerClaimsResult;
      });
    }
    List<RepositoryDataMigrationDao.AssetClaim> claimed = invokeConcurrently(workerClaims, 4)
        .stream().flatMap(List::stream).toList();
    assertEquals(8, claimed.size());
    assertEquals(8, concurrentlyClaimedIds.size());

    var dao = stores().repositoryDataMigrations();
    List<Callable<Void>> completions = new ArrayList<>();
    for (var claim : claimed) {
      completions.add(() -> inReadCommittedTransaction(() -> {
        if (claim.equals(claimed.getFirst())) {
          dao.markAssetFailed(claim, 1, "upstream failed");
        } else {
          dao.markAssetMigrated(claim, null, null, null);
        }
        return null;
      }));
    }
    invokeConcurrently(completions, 4);
    // Check the concurrent increments before the final recount could mask a lost update.
    var batch = dao.jobProgress(migrationJobId);
    assertEquals(7, batch.migratedAssets());
    assertEquals(1, batch.failedAssets());
    assertEquals(0, batch.pendingAssets());
    dao.refreshRepositoryProgress(repositoryJobId);
    assertEquals(1, dao.retryFailedAssets(migrationJobId));

    var retried = inTransaction(() -> dao
        .claimAssetsForMigration(migrationJobId, 10, 3, -1))
        .getFirst();
    dao.markAssetMigrated(retried, null, null, null);
    dao.refreshRepositoryProgress(repositoryJobId);
    var progress = dao.jobProgress(migrationJobId);
    assertEquals(8, progress.migratedAssets());
    assertEquals(0, progress.failedAssets());
    assertFalse(progress.active());

    var ids = List.of(repositoryJobId);
    String path = claimed.getFirst().asset().sourcePath();
    // A check starts only on an active repository.
    assertEquals(Optional.empty(), dao.claimVerification(repositoryJobId, 300));
    assertTrue(dao.reopenFinishedRepository(repositoryJobId));
    assertFalse(dao.reopenFinishedRepository(repositoryJobId));
    assertEquals(Set.of(), dao.findVerifyingRepositories(List.of(), 300));
    assertEquals(Set.of(), dao.findVerifyingRepositories(ids, 300));

    // Only one of the workers that start at the same time gets the check.
    List<Callable<Optional<Instant>>> starts =
        java.util.Collections.nCopies(4, () -> inReadCommittedTransaction(
            () -> dao.claimVerification(repositoryJobId, 300)));
    var owners = invokeConcurrently(starts, 4).stream().flatMap(Optional::stream).toList();
    assertEquals(1, owners.size());
    Instant stopped = owners.getFirst();
    assertEquals(Set.of(repositoryJobId), dao.findVerifyingRepositories(List.of(repositoryJobId, -1L), 300));
    // The lease uses the database clock. An expired one is a check that stopped, and another worker can start.
    assertEquals(Set.of(), dao.findVerifyingRepositories(ids, -60));
    pauseForNextClaim();
    Instant current = dao.claimVerification(repositoryJobId, -60).orElseThrow();
    assertNotEquals(stopped, current);

    // The old check fails while the new one runs: nothing changes.
    assertEquals(Optional.empty(), dao.renewVerification(repositoryJobId, stopped));
    assertFalse(dao.endVerification(repositoryJobId, stopped, Map.of(path, "old"), "The final check was interrupted"));
    assertFalse(dao.endVerification(repositoryJobId, stopped, Map.of(path, "old"), null));
    assertEquals(Set.of(repositoryJobId), dao.findVerifyingRepositories(ids, 300));
    assertNull(dao.findRepositoryJob(repositoryJobId).orElseThrow().lastError());
    assertTrue(dao.jobProgress(migrationJobId).active());

    // The renewal replaces the claim of the owner.
    pauseForNextClaim();
    Instant renewed = dao.renewVerification(repositoryJobId, current).orElseThrow();
    assertNotEquals(current, renewed);
    assertFalse(dao.endVerification(repositoryJobId, current, Map.of(), null));
    assertTrue(dao.endVerification(repositoryJobId, renewed, Map.of(), null));

    // The old check fails after the new one finished the repository: nothing changes.
    for (Instant old : List.of(stopped, current, renewed)) {
      assertEquals(Optional.empty(), dao.renewVerification(repositoryJobId, old));
      assertFalse(dao.endVerification(repositoryJobId, old, Map.of(path, "old"), "The final check was interrupted"));
    }
    var finished = dao.findRepositoryJob(repositoryJobId).orElseThrow();
    assertEquals(RepositoryDataMigrationDao.REPOSITORY_FINISHED, finished.status());
    assertNull(finished.lastError());
    assertNull(finished.claimedAt());
    assertEquals(8, dao.jobProgress(migrationJobId).migratedAssets());
    assertFalse(dao.jobProgress(migrationJobId).active());

    // The owner fails: the repository stays active with the cause, and the next check can start immediately.
    assertTrue(dao.reopenFinishedRepository(repositoryJobId));
    Instant failing = dao.claimVerification(repositoryJobId, 300).orElseThrow();
    assertTrue(dao.endVerification(repositoryJobId, failing, Map.of(), "the check stopped"));
    assertEquals(Set.of(), dao.findVerifyingRepositories(ids, 300));
    assertEquals("the check stopped", dao.findRepositoryJob(repositoryJobId).orElseThrow().lastError());
    assertTrue(dao.jobProgress(migrationJobId).active());

    // A file that cannot be repaired is a failed asset. The first error is the error of the repository.
    pauseForNextClaim();
    Instant last = dao.claimVerification(repositoryJobId, 300).orElseThrow();
    assertTrue(dao.endVerification(repositoryJobId, last, Map.of(path, "not correct on the target"), "one more error"));
    assertEquals(1, dao.jobProgress(migrationJobId).failedAssets());
    assertEquals(7, dao.jobProgress(migrationJobId).migratedAssets());
    pauseForNextClaim();
    last = dao.claimVerification(repositoryJobId, 300).orElseThrow();
    assertTrue(dao.endVerification(repositoryJobId, last, Map.of(path, "already failed"), null));
    var failed = dao.findRepositoryJob(repositoryJobId).orElseThrow();
    assertEquals(RepositoryDataMigrationDao.REPOSITORY_FINISHED_WITH_FAILURES, failed.status());
    assertEquals(path + ": not correct on the target", failed.lastError());
    assertEquals(1, dao.jobProgress(migrationJobId).failedAssets());
    assertFalse(dao.jobProgress(migrationJobId).active());

    // A retry ends a check that runs, because the check did not see the new files.
    assertTrue(dao.reopenFinishedRepository(repositoryJobId));
    pauseForNextClaim();
    last = dao.claimVerification(repositoryJobId, 300).orElseThrow();
    assertEquals(1, dao.retryFailedAssets(migrationJobId));
    assertNull(dao.findRepositoryJob(repositoryJobId).orElseThrow().lastError());
    assertFalse(dao.endVerification(repositoryJobId, last, Map.of(), null));
    // A check cannot start before all files are imported.
    assertEquals(Optional.empty(), dao.claimVerification(repositoryJobId, 300));
    assertTrue(dao.jobProgress(migrationJobId).active());
    assertEquals(0, dao.retargetYumMavenMetadata(repositoryJobId, List.of()));
    assertEquals(0, dao.retargetYumMavenMetadata(repositoryJobId, List.of("a/maven-metadata.xml", "b/maven-metadata.xml")));
    // Only a finished repository is opened again.
    assertFalse(dao.reopenFinishedRepository(repositoryJobId));
  }

  /** A claim has a precision of one millisecond. */
  private static void pauseForNextClaim() throws InterruptedException {
    Thread.sleep(5);
  }

  @Test
  void repositoryMigrationPageReplaysAndHandoffsKeepCountsAndCursorConsistent() {
    var dao = stores().repositoryDataMigrations();
    long job = createMigrationJob(true);
    long repository = createRepository("migration-sparse", RepositoryFormat.MAVEN2);
    var targets = stores().repositories().findByNames(List.of("migration-sparse", "missing-repository"));
    assertEquals(Set.of("migration-sparse"), targets.keySet());
    assertEquals(repository, targets.get("migration-sparse").id());
    long repo = dao.createRepositoryJob(job, "sparse", "migration-sparse", repository,
        RepositoryFormat.MAVEN2, 100, Map.of());
    // A package run must not take or change a repository whose discovery is not complete.
    assertEquals(Optional.empty(), dao.claimVerification(repo, 300));
    assertEquals(RepositoryDataMigrationDao.REPOSITORY_DISCOVERING, dao.findRepositoryJob(repo).orElseThrow().status());
    var first = migrationAsset(repo, 1);
    var second = migrationAsset(repo, 2);
    assertTrue(inTransaction(() -> dao.claimRepositoryForDiscovery(job, 300)).isPresent());
    assertTrue(inTransaction(() -> dao.storeDiscoveryPage(repo, null, "one", false, false, List.of(first), Map.of())));
    assertTrue(inTransaction(() -> dao.claimRepositoryForDiscovery(job, 300)).isEmpty());
    assertFalse(inTransaction(() -> dao.storeDiscoveryPage(repo, null, "old", false, true, List.of(second), Map.of())));
    assertTrue(inTransaction(() -> dao.storeDiscoveryPage(repo, "one", "two", false, true, List.of(first), Map.of())));
    assertEquals(1, dao.jobProgress(job).discoveredAssets());
    assertEquals("two", inTransaction(() -> dao.claimRepositoryForDiscovery(job, 300)).orElseThrow().cursorPath());
    inTransaction(() -> {
      dao.markDiscoveryFailure(repo, "one", "stale");
      assertNull(dao.findRepositoryJob(repo).orElseThrow().lastError());
      dao.markDiscoveryFailure(repo, "two", "retry");
      assertEquals("retry", dao.findRepositoryJob(repo).orElseThrow().lastError());
      return null;
    });
    assertTrue(inTransaction(() -> dao.storeDiscoveryPage(repo, "two", "three", false, false, List.of(), Map.of())));
    assertTrue(inTransaction(() -> dao.storeDiscoveryPage(repo, "three", "four", true, true, List.of(second), Map.of())));
    assertFalse(inTransaction(() -> dao.storeDiscoveryPage(repo, "four", "older", true, true, List.of(first), Map.of())));
    assertEquals(2, dao.jobProgress(job).totalAssets());
    assertEquals("ready", dao.findRepositoryJob(repo).orElseThrow().status());
    assertTrue(dao.listRepositoriesForJobs(List.of()).isEmpty());
    assertEquals(1, dao.listRepositoriesForJobs(List.of(job, createMigrationJob(false))).size());
    var firstAttempt = inTransaction(() -> dao.claimAssetsForMigration(job, 2, 3, 300));
    dao.renewAssetClaims(firstAttempt);
    assertTrue(inTransaction(() -> dao.claimAssetsForMigration(job, 2, 3, 300)).isEmpty());
    var replacement = inTransaction(() -> dao.claimAssetsForMigration(job, 2, 3, -1));
    dao.renewAssetClaims(firstAttempt);
    inTransaction(() -> {
      dao.markAssetMigrated(firstAttempt.getFirst(), null, null, null);
      assertEquals(0, dao.jobProgress(job).migratedAssets());
      dao.markAssetMigrated(replacement.getFirst(), null, null, null);
      assertEquals(1, dao.jobProgress(job).migratedAssets());
      return null;
    });
  }

  @Test
  void browseUploadRecreatesAncestorsPrunedAfterItsPathLookup() throws Exception {
    long repo = createRepository("browse-parent-pruned", RepositoryFormat.RAW);
    var nodes = stores().browseNodes();
    String oldPath = "keep/rebuild/dir/old";
    String newPath = "keep/rebuild/dir/new";
    long oldAsset = stores().assets().insertAsset(new AssetRecord(null, repo, null, null, RepositoryFormat.RAW,
        oldPath, sha256(oldPath), "old", "FILE", "text/plain", 1L, null, Instant.EPOCH, Map.of()));
    long newAsset = stores().assets().insertAsset(new AssetRecord(null, repo, null, null, RepositoryFormat.RAW,
        newPath, sha256(newPath), "new", "FILE", "text/plain", 1L, null, Instant.EPOCH, Map.of()));
    String sibling = "keep/sibling";
    long kept = stores().assets().insertAsset(new AssetRecord(null, repo, null, null, RepositoryFormat.RAW,
        sibling, sha256(sibling), "sibling", "FILE", "text/plain", 1L, null, Instant.EPOCH, Map.of()));
    nodes.upsertPathAncestors(repo, sibling, kept, null);
    nodes.upsertPathAncestors(repo, oldPath, oldAsset, null);
    var pruned = new CountDownLatch(1);
    var commit = new CountDownLatch(1);
    var uploading = new CountDownLatch(1);
    try (var executor = Executors.newFixedThreadPool(2)) {
      var deletion = executor.submit(() -> inTransaction(() -> {
        int removed = nodes.deleteByAssetId(oldAsset);
        pruned.countDown();
        await(commit);
        return removed;
      }));
      await(pruned);
      var upload = executor.submit(() -> inTransaction(() -> {
        assertTrue(nodes.findNode(repo, "keep/rebuild/dir").isPresent());
        uploading.countDown();
        nodes.upsertPathAncestors(repo, newPath, newAsset, null);
        return null;
      }));
      try {
        await(uploading);
        // The directory still appears in the reader's snapshot, but the prune owns its lock.
        assertThrows(java.util.concurrent.TimeoutException.class,
            () -> upload.get(150, java.util.concurrent.TimeUnit.MILLISECONDS));
      } finally {
        commit.countDown();
      }
      assertEquals(1, deletion.get(10, java.util.concurrent.TimeUnit.SECONDS));
      upload.get(10, java.util.concurrent.TimeUnit.SECONDS);
    }
    assertTrue(nodes.findNode(repo, oldPath).isEmpty());
    assertEquals(kept, nodes.findNode(repo, sibling).orElseThrow().assetId());
    assertEquals(newAsset, nodes.findNode(repo, newPath).orElseThrow().assetId());
    assertEquals(List.of(newPath), nodes.listChildPaths(repo, "keep/rebuild/dir"));
  }

  @Test
  void repositoryMigrationCreatesOneSharedBrowseTreeAcrossConcurrentPublishers() throws Exception {
    long repo = createRepository("migration-shared-directories", RepositoryFormat.RAW);
    publishMigratedSiblings(repo, "common/parent");
    publishMigratedSiblings(repo, "common/parent/new/nested");
  }

  private void publishMigratedSiblings(long repo, String directory) throws Exception {
    var nodes = stores().browseNodes();
    var barrier = new CyclicBarrier(6);
    List<Callable<Long>> publishers = new ArrayList<>();
    for (int i = 0; i < 6; i++) {
      String path = directory + "/file-" + i;
      publishers.add(() -> {
        barrier.await(10, java.util.concurrent.TimeUnit.SECONDS);
        return inReadCommittedTransaction(() -> {
          nodes.guardRootCreation(repo, path);
          long asset = stores().assets().insertAsset(new AssetRecord(null, repo, null, null, RepositoryFormat.RAW,
              path, sha256(path), path, "FILE", "text/plain", 1L, null, Instant.EPOCH, Map.of()));
          nodes.upsertMigratedPath(repo, path, asset, null);
          return asset;
        });
      });
    }
    var ids = invokeConcurrently(publishers, 6);
    assertEquals(6, nodes.listChildren(repo, directory).size());
    var siblings = new java.util.LinkedHashMap<String, Long>();
    for (int i = 0; i < ids.size(); i++) {
      String path = directory + "/file-" + i;
      assertEquals(ids.get(i), nodes.findNode(repo, path).orElseThrow().assetId());
      siblings.put(path, ids.get(i));
    }
    inReadCommittedTransaction(() -> {
      nodes.upsertSiblingAssets(repo, siblings, null);
      return null;
    });
    assertEquals(6, nodes.listChildPaths(repo, directory).size());
  }

  @Test
  void repositoryMigrationFindsYumDocumentsAndStandaloneChecksumsOnlyInTheRequestedJob() {
    long target = createRepository("yum-index", RepositoryFormat.YUM);
    var dao = stores().repositoryDataMigrations();
    long job = dao.createRepositoryJob(createMigrationJob(true), "yum", "yum-index", target,
        RepositoryFormat.YUM, 100, Map.of("sourceType", "hosted"));
    long other = dao.createRepositoryJob(createMigrationJob(true), "yum", "yum-index", target,
        RepositoryFormat.YUM, 100, Map.of("sourceType", "hosted"));
    String document = "maven-metadata.xml";
    String checksum = "org/acme/maven-metadata.xml.sha512";
    var page = List.of(migrationAsset(job, 1, RepositoryFormat.YUM, document),
        migrationAsset(job, 2, RepositoryFormat.YUM, document + ".md5"),
        migrationAsset(job, 3, RepositoryFormat.YUM, "packages/acme-1.0.rpm"));
    dao.upsertDiscoveredAssets(job, page, Map.of());
    dao.upsertDiscoveredAssets(job, page, Map.of());
    dao.upsertDiscoveredAssets(other, List.of(migrationAsset(other, 4, RepositoryFormat.YUM, checksum)), Map.of());

    assertEquals(List.of(document, document + ".md5"), dao.listYumMavenMetadataPaths(job).stream().sorted().toList());
    assertEquals(List.of(checksum), dao.listYumMavenMetadataPaths(other));
  }

  @Test
  void repositoryMigrationMatchesMutableFilesByRepositoryPathDigestAndLength() {
    long store = stores().blobStores().insert(blobStore("mutable-store"));
    long repo = insertRepository("mutable-target", RepositoryFormat.YUM, store);
    long other = insertRepository("mutable-other", RepositoryFormat.YUM, store);
    var dao = stores().repositoryDataMigrations();
    var assets = stores().assets();
    long blob = assets.insertBlob(blob(store, "index", "index-ref"));
    String path = "repodata/repomd.xml";
    var key = ByteBuffer.wrap(PersistenceHashes.pathHash(path));
    long id = assets.insertAsset(new AssetRecord(null, repo, null, blob, RepositoryFormat.YUM,
        path, key.array(), "repomd.xml", "METADATA", "application/xml", 42L, null, Instant.EPOCH, Map.of()));
    String hash = "2".repeat(64);
    var matching = new RepositoryDataMigrationDao.ExpectedContent(hash, 42);
    var absent = ByteBuffer.wrap(PersistenceHashes.pathHash(path + ".sha256"));
    inTransaction(() -> {
      assertTrue(dao.findMatchingTargetAssets(repo, Map.of()).isEmpty());
      assertTrue(dao.findMatchingTargetAssets(other, Map.of(key, matching)).isEmpty());
      assertTrue(dao.findMatchingTargetAssets(repo, Map.of(key,
          new RepositoryDataMigrationDao.ExpectedContent(hash, 41))).isEmpty());
      assertTrue(dao.findMatchingTargetAssets(repo, Map.of(key,
          new RepositoryDataMigrationDao.ExpectedContent("3".repeat(64), 42))).isEmpty());
      assertEquals(Map.of(key, new RepositoryDataMigrationDao.TargetAssetRef(null, id, blob)),
          dao.findMatchingTargetAssets(repo, Map.of(key, matching, absent, matching)));
      return null;
    });
  }

  @Test
  void repositoryMigrationReusesOnlyLiveBlobsWithMatchingStoreDigestAndSize() {
    long store = stores().blobStores().insert(blobStore("migration-digests"));
    long other = stores().blobStores().insert(blobStore("migration-digests-other"));
    var assets = stores().assets();
    long id = assets.insertBlob(blob(store, "primary", "migrated"));
    String hash = "2".repeat(64);
    assertTrue(assets.findReusableBlobsBySha256(store, Map.of()).isEmpty());
    assertTrue(assets.findReusableBlobsBySha256(other, Map.of(hash, 42L)).isEmpty());
    assertTrue(assets.findReusableBlobsBySha256(store, Map.of(hash, 41L)).isEmpty());
    var hits = inTransaction(() -> assets.findReusableBlobsBySha256(store, Map.of(hash, 42L, "a".repeat(64), 42L)));
    assertEquals(Set.of(hash), hits.keySet());
    assertEquals(id, hits.get(hash).id());
    assets.markBlobDeletedIfUnreferenced(id, "test");
    assertTrue(assets.findReusableBlobsBySha256(store, Map.of(hash, 42L)).isEmpty());
  }

  @Test
  void repositoryMigrationExpiredFinalAttemptCanBeRetriedInsteadOfStayingInFlight() {
    var dao = stores().repositoryDataMigrations();
    long job = createMigrationJob(true);
    long repository = createRepository("migration-recovery", RepositoryFormat.MAVEN2);
    long repo = migrationRepository(job, repository, "migration-recovery", 2);
    var last = inTransaction(() -> dao.claimAssetsForMigration(job, 1, 1, 300)).getFirst();
    var next = inTransaction(() -> dao.claimAssetsForMigration(job, 1, 1, -1)).getFirst();
    assertNotEquals(last.asset().id(), next.asset().id());
    inTransaction(() -> {
      dao.markAssetMigrated(last, null, null, null);
      dao.markAssetMigrated(next, null, null, null);
      dao.refreshRepositoryProgress(repo);
      return null;
    });
    assertEquals(1, dao.jobProgress(job).failedAssets());
    assertEquals(1, dao.jobProgress(job).migratedAssets());
    assertEquals(1, inTransaction(() -> dao.retryFailedAssets(job)));
    assertEquals(last.asset().id(), inTransaction(() -> dao.claimAssetsForMigration(job, 1, 1, 300))
        .getFirst().asset().id());
  }

  @Test
  void repositoryMigrationMergesRangesAcrossRepositoriesInAssetOrder() {
    var dao = stores().repositoryDataMigrations();
    long job = createMigrationJob(true);
    long repository = createRepository("migration-ranges", RepositoryFormat.MAVEN2);
    migrationRepository(createMigrationJob(false), repository, "disabled", 2);
    List<Long> repos = new ArrayList<>();
    for (int i = 0; i < 33; i++) {
      repos.add(migrationRepository(job, repository, "repo-" + (33 - i), 1));
    }
    int leaseSeconds = 300;
    var first = inTransaction(() -> dao.claimAssetsForMigration(2, 3, leaseSeconds));
    assertEquals(repos.subList(0, 2), first.stream().map(c -> c.asset().repositoryJobId()).toList());
    var rest = inTransaction(() -> dao.claimAssetsForMigration(job, 64, 3, leaseSeconds));
    assertEquals(repos.subList(2, 33), rest.stream().map(c -> c.asset().repositoryJobId()).toList());
  }

  @Test
  void repositoryMigrationClaimsDoNotBlockJobWritesOrOtherWorkers() throws Exception {
    var dao = stores().repositoryDataMigrations();
    long job = createMigrationJob(true);
    long repository = createRepository("migration-parallel", RepositoryFormat.MAVEN2);
    long repo = migrationRepository(job, repository, "migration-parallel", 5);
    int leaseSeconds = 300;
    try (var executor = Executors.newSingleThreadExecutor()) {
      var first = inReadCommittedTransaction(() -> {
        var held = dao.claimAssetsForMigration(job, 2, 3, leaseSeconds);
        assertEquals(2, held.size());
        // The first transaction is intentionally open. Both the admin update and a
        // disjoint batch must finish before it releases its two asset locks.
        var other = executor.submit(() -> {
          dao.setPackageMigrationEnabled(job, true);
          dao.updateMigrationJobSummary(job, "running", Map.of("probe", true));
          return inReadCommittedTransaction(() -> dao.claimAssetsForMigration(job, 2, 3, leaseSeconds));
        });
        try {
          var next = other.get(10, java.util.concurrent.TimeUnit.SECONDS);
          assertEquals(2, next.size());
          assertTrue(held.getLast().asset().id() < next.getFirst().asset().id());
        } catch (Exception e) {
          throw new AssertionError("Claim locked a parent row or hid other eligible assets", e);
        }
        return held;
      });
      assertEquals(1, inReadCommittedTransaction(() -> dao.claimAssetsForMigration(job, 2, 3, leaseSeconds)).size());
      assertEquals("migrating", dao.findRepositoryJob(repo).orElseThrow().status());
      assertEquals(true, stores().migrationJobs().findById(job).orElseThrow().summary().get("probe"));
      assertEquals(0, first.getFirst().asset().attempts());
    }
  }

  @Test
  void repositoryMigrationProgressCountsOnlyCommittedCurrentAttempts() {
    var dao = stores().repositoryDataMigrations();
    long job = createMigrationJob(false);
    long repository = createRepository("migration-progress", RepositoryFormat.MAVEN2);
    long repo = migrationRepository(job, repository, "migration-progress", 2);
    int leaseSeconds = 300;
    assertTrue(inTransaction(() -> dao.claimAssetsForMigration(job, 2, 3, leaseSeconds)).isEmpty());
    dao.setPackageMigrationEnabled(job, true);
    var first = inTransaction(() -> dao.claimAssetsForMigration(job, 1, 3, leaseSeconds)).getFirst();
    // An expired lease and a pending asset must share one ID-ordered batch.
    var next = inTransaction(() -> dao.claimAssetsForMigration(job, 2, 3, -60));
    assertEquals(2, next.size());
    assertEquals(first.asset().id(), next.getFirst().asset().id());
    assertEquals(1, next.getFirst().asset().attempts());
    inTransaction(() -> {
      dao.markAssetFailed(first, 1, "stale");
      dao.markAssetMigrated(first, null, null, null);
      return null;
    });
    assertEquals(2, dao.jobProgress(job).pendingAssets());
    assertThrows(IllegalStateException.class, () -> inTransaction(() -> {
      dao.markAssetMigrated(next.getFirst(), null, null, null);
      assertEquals(1, dao.jobProgress(job).migratedAssets());
      throw new IllegalStateException("rollback");
    }));
    assertEquals(0, dao.jobProgress(job).migratedAssets());
    inTransaction(() -> {
      dao.markAssetMigrated(next.getFirst(), null, null, null);
      dao.markAssetMigrated(next.getFirst(), null, null, null);
      dao.markAssetFailed(next.getLast(), 2, "transient");
      return null;
    });
    assertEquals(1, dao.jobProgress(job).migratedAssets());
    assertEquals(0, dao.jobProgress(job).failedAssets());
    assertTrue(inTransaction(() -> dao.claimAssetsForMigration(job, 2, 3, leaseSeconds)).isEmpty());
    dao.refreshRepositoryProgress(repo);
    assertTrue(dao.jobProgress(job).active());
    var retry = inTransaction(() -> dao.claimAssetsForMigration(job, 1, 2, -60)).getFirst();
    inTransaction(() -> {
      dao.markAssetFailed(retry, 2, "terminal");
      dao.markAssetFailed(retry, 2, "duplicate");
      return null;
    });
    assertEquals(1, dao.jobProgress(job).failedAssets());
    dao.refreshRepositoryProgress(repo);
    assertTrue(dao.jobProgress(job).failedRepositories());
    assertEquals(1, inTransaction(() -> dao.retryFailedAssets(job)));
    assertEquals(0, dao.jobProgress(job).failedAssets());
    assertEquals(1, dao.jobProgress(job).pendingAssets());
    var reset = inTransaction(() -> dao.claimAssetsForMigration(job, 1, 2, leaseSeconds)).getFirst();
    // A manual retry reuses the same attempt number. A delayed result from the
    // original claim must not be accepted on behalf of the new lease.
    assertEquals(next.getLast().asset().attempts(), reset.asset().attempts());
    inTransaction(() -> {
      dao.markAssetMigrated(next.getLast(), null, null, null);
      assertEquals(1, dao.jobProgress(job).pendingAssets());
      dao.refreshRepositoryProgress(repo);
      assertTrue(dao.jobProgress(job).active());
      dao.markAssetMigrated(reset, null, null, null);
      dao.refreshRepositoryProgress(repo);
      return null;
    });
    assertEquals(2, dao.jobProgress(job).migratedAssets());
    assertFalse(dao.jobProgress(job).active());
  }

  private long createMigrationJob(boolean enabled) {
    return stores().migrationJobs().create("3.70.1", "/nexus-data",
        Map.of("scope", "repository-data", "packageMigrationEnabled", enabled));
  }

  private static RepositoryDataMigrationAssetRecord migrationAsset(long repo, int index) {
    return migrationAsset(repo, index, RepositoryFormat.MAVEN2, "com/acme/app/1.0/app-1.0-" + index + ".jar");
  }

  private static RepositoryDataMigrationAssetRecord migrationAsset(
      long repo, int index, RepositoryFormat format, String path) {
    return new RepositoryDataMigrationAssetRecord(
          null, repo, "source-asset-" + index, "source-component", path,
          com.github.klboke.kkrepo.persistence.jdbc.api.PersistenceHashes.pathHash(path),
          format, "com.acme", "app", "1.0", "ARTIFACT",
          "application/java-archive", 1024L, "default@abc-" + index,
          Instant.parse("2026-07-13T08:00:00Z"), null,
          Instant.parse("2026-07-13T08:00:00Z"), Instant.parse("2026-07-13T08:00:00Z"),
          "admin", "127.0.0.1", "pending", 0, null, null, null, null, null, null,
          Map.of("sourceRepositoryType", "hosted"), null);
  }

  private long migrationRepository(long job, long repository, String name, int count) {
    var dao = stores().repositoryDataMigrations();
    long repo = dao.createRepositoryJob(job, name, name, repository, RepositoryFormat.MAVEN2, 100,
        Map.of("sourceType", "hosted"));
    List<RepositoryDataMigrationAssetRecord> discovered = new ArrayList<>();
    for (int index = 0; index < count; index++) {
      discovered.add(migrationAsset(repo, index));
    }
    dao.upsertDiscoveredAssets(repo, discovered, Map.of());
    dao.finishDiscoveryPage(repo, null, true);
    return repo;
  }

  @Test
  void absoluteTimestampsRoundTripAcrossUtcShanghaiAndDstBoundaries() {
    long blobStoreId = stores().blobStores().insert(blobStore("time-roundtrip"));
    List<Instant> instants = List.of(
        Instant.parse("2026-07-13T08:00:00.123Z"),
        ZonedDateTime.of(2026, 7, 13, 16, 0, 0, 456_000_000,
            ZoneId.of("Asia/Shanghai")).toInstant(),
        ZonedDateTime.of(2026, 11, 1, 1, 30, 0, 789_000_000,
            ZoneId.of("America/New_York")).withLaterOffsetAtOverlap().toInstant());

    for (int index = 0; index < instants.size(); index++) {
      Instant instant = instants.get(index);
      AssetBlobRecord fixture = blob(blobStoreId, "time/" + index, "time-ref-" + index);
      long id = stores().assets().insertBlob(new AssetBlobRecord(
          fixture.id(), fixture.blobStoreId(), fixture.blobRef(), fixture.blobRefHash(),
          fixture.objectKey(), fixture.objectKeyHash(), fixture.sha1(), fixture.sha256(), fixture.md5(),
          fixture.size(), fixture.contentType(), fixture.createdBy(), fixture.createdByIp(),
          instant, instant, fixture.attributes()));
      AssetBlobRecord stored = stores().assets().findBlobById(id).orElseThrow();
      assertEquals(instant, stored.blobCreatedAt());
      assertEquals(instant, stored.blobUpdatedAt());
    }
  }

  private static CleanupPolicyDao.CleanupRun cleanupRun(
      long policyId, String mode, Instant now) {
    return new CleanupPolicyDao.CleanupRun(
        null,
        policyId,
        1,
        mode,
        "MANUAL",
        "PENDING",
        "contract",
        null,
        30_000,
        100,
        Map.of("publishedOlderThanDays", 1),
        List.of(),
        0,
        0,
        0,
        0,
        0,
        null,
        null,
        null,
        now,
        now);
  }

  private static CleanupPolicyDao.CleanupRunRepository cleanupShard(
      long runId, long repositoryId, String repositoryName, Instant now) {
    return new CleanupPolicyDao.CleanupRunRepository(
        null,
        runId,
        repositoryId,
        repositoryName,
        RepositoryFormat.RAW,
        RepositoryType.HOSTED,
        "PENDING",
        0,
        0,
        0,
        0,
        false,
        null,
        null,
        null,
        now,
        now);
  }

  private long createRepository(String name, RepositoryFormat format) {
    return createRepository(name, format, RepositoryType.HOSTED);
  }

  private long createRepository(
      String name, RepositoryFormat format, RepositoryType type) {
    long blobStoreId = stores().blobStores().insert(blobStore(name + "-store"));
    return insertRepository(name, format, type, blobStoreId);
  }

  private long insertLegacyHelmIndex(RepositoryRecord repository, String blobRef) {
    long blobId = stores().assets().insertBlob(
        blob(repository.blobStoreId(), "helm/" + blobRef + ".yaml", blobRef));
    return stores().assets().insertAsset(new AssetRecord(
        null,
        repository.id(),
        null,
        blobId,
        RepositoryFormat.HELM,
        "index.yaml",
        PersistenceHashes.pathHash("index.yaml"),
        "index.yaml",
        "INDEX",
        "text/x-yaml",
        42L,
        null,
        Instant.now(),
        Map.of("remoteUrls", Map.of())));
  }

  private SwiftRegistryDao.Release insertSwiftReleaseFixture(
      SwiftRegistryDao registry,
      long repositoryId,
      long blobStoreId,
      String version,
      Instant now) {
    long componentId = stores().components().upsertReturningId(component(
        repositoryId,
        RepositoryFormat.SWIFT,
        "acme",
        "fixture",
        version,
        Map.of("kind", "swift-package-release"),
        now));
    String token = version.replaceAll("[^A-Za-z0-9]", "-");
    long blobId = stores().assets().insertBlob(
        blob(blobStoreId, "swift/acme/fixture/" + token + ".zip", "swift-" + token));
    String path = "acme/fixture/" + version + ".zip";
    long assetId = stores().assets().insertAsset(new AssetRecord(
        null,
        repositoryId,
        componentId,
        blobId,
        RepositoryFormat.SWIFT,
        path,
        PersistenceHashes.pathHash(path),
        version + ".zip",
        "source-archive",
        "application/zip",
        42L,
        null,
        now,
        Map.of()));
    long revision = registry.nextRepositoryRevision(repositoryId);
    SwiftRegistryDao.Release fixture = new SwiftRegistryDao.Release(
        null,
        repositoryId,
        componentId,
        "acme",
        "Acme",
        "fixture",
        "Fixture",
        version,
        now,
        "{}",
        "a".repeat(64),
        assetId,
        null,
        null,
        null,
        "HOSTED",
        revision,
        SwiftRegistryDao.RELEASE_READY,
        now,
        now);
    return inTransaction(() -> registry.insertRelease(fixture, List.of(), List.of()));
  }

  private long insertRepository(String name, RepositoryFormat format, long blobStoreId) {
    return insertRepository(name, format, RepositoryType.HOSTED, blobStoreId);
  }

  private long insertRepository(
      String name, RepositoryFormat format, RepositoryType type, long blobStoreId) {
    return stores().repositories().insert(new RepositoryRecord(
        null,
        name,
        format,
        type,
        format.id() + "-" + type.name().toLowerCase(java.util.Locale.ROOT),
        true,
        blobStoreId,
        null,
        null,
        "RELEASE",
        "STRICT",
        "ALLOW_ONCE",
        true,
        Map.of("storage", Map.of("blobStoreName", name + "-store"))));
  }

  private static BlobStoreRecord blobStore(String name) {
    return new BlobStoreRecord(
        null, name, "S3", "https://s3.example", "cn-test-1", "artifacts", name,
        Map.of("pathStyleAccess", true));
  }

  private static AssetBlobRecord blob(long blobStoreId, String objectKey, String blobRef) {
    return blob(blobStoreId, objectKey, blobRef, 42);
  }

  private static AssetBlobRecord blob(long blobStoreId, String objectKey, String blobRef, long size) {
    Instant now = Instant.parse("2026-07-13T08:00:00Z");
    return new AssetBlobRecord(
        null, blobStoreId, blobRef, sha256(blobRef), objectKey, sha256(objectKey),
        "1".repeat(40), "2".repeat(64), "3".repeat(32), size,
        "application/octet-stream", "contract",
        "127.0.0.1", now, now, Map.of("origin", "contract"));
  }

  private static SecurityAuditDao.AuditLogRecord auditRecord(
      LocalDateTime occurredAt,
      String actor,
      String method,
      String path,
      int status,
      String outcome,
      Map<String, Object> details) {
    return new SecurityAuditDao.AuditLogRecord(
        occurredAt, "Local", actor, "LocalAuthenticatingRealm", null, "127.0.0.1",
        method, path, "repository-view", status, outcome, details);
  }

  private static <T> List<T> invokeConcurrently(List<Callable<T>> calls, int threads) throws Exception {
    try (var executor = Executors.newFixedThreadPool(threads)) {
      List<T> results = new ArrayList<>(calls.size());
      for (var future : executor.invokeAll(calls)) {
        results.add(future.get());
      }
      return results;
    }
  }

  private int foldArtifactChanges(String cursorName) {
    return inTransaction(() -> {
      stores().maintenanceCursors().ensureCursor(cursorName);
      var cursor = stores().maintenanceCursors().tryLockLastSeenId(cursorName);
      if (cursor.isEmpty()) {
        return 0;
      }
      List<ArtifactChangeDao.ArtifactChange> events =
          stores().artifactChanges().listAfter(cursor.getAsLong(), 1000);
      if (events.isEmpty()) {
        return 0;
      }
      events.stream()
          .map(ArtifactChangeDao.ArtifactChange::assetId)
          .distinct()
          .forEach(stores().securityScanning()::recordArtifactContentChange);
      assertEquals(
          1,
          stores().maintenanceCursors().updateLastSeenId(
              cursorName, events.getLast().id()));
      return events.size();
    });
  }

  private void advanceCursor(String cursorName, long eventId) {
    inTransaction(() -> {
      stores().maintenanceCursors().ensureCursor(cursorName);
      assertTrue(
          stores().maintenanceCursors().tryLockLastSeenId(cursorName).isPresent());
      assertEquals(
          1,
          stores().maintenanceCursors().updateLastSeenId(cursorName, eventId));
      return null;
    });
  }

  private boolean createAnsibleTaskReservation(
      AnsibleGalaxyRegistryDao registry,
      AnsibleGalaxyRegistryDao.ImportTask task,
      CyclicBarrier transactionsReady) {
    await(transactionsReady);
    try {
      inTransaction(() -> registry.createTask(task));
      return true;
    } catch (DuplicateKeyException duplicateCoordinate) {
      return false;
    }
  }

  private static AnsibleGalaxyRegistryDao.ImportTask ansibleImportTask(
      String taskId, long repositoryId, Instant now) {
    return new AnsibleGalaxyRegistryDao.ImportTask(
        taskId, repositoryId, "alice", AnsibleGalaxyRegistryDao.TASK_WAITING, List.of(),
        null, null, "acme", "tools", "2.0.0", "acme-tools-2.0.0.tar.gz",
        "e".repeat(64), "e".repeat(64), null, 0, null, null, 0L,
        now, null, null, now);
  }

  private AssetInsertResult insertOrFindAssetInWriterTransaction(
      AssetRecord asset, CyclicBarrier transactionsReady) {
    return inTransaction(() -> {
      await(transactionsReady);
      var inserted = stores().assets().tryInsertAsset(asset);
      long assetId = inserted.isPresent()
          ? inserted.getAsLong()
          : stores().assets().findAssetByPath(asset.repositoryId(), asset.path()).orElseThrow().id();
      return new AssetInsertResult(assetId, inserted.isPresent());
    });
  }

  private static void await(CyclicBarrier barrier) {
    try {
      barrier.await();
    } catch (Exception e) {
      throw new AssertionError("Failed to coordinate duplicate asset insert race", e);
    }
  }

  private static void await(CountDownLatch latch) {
    try {
      if (!latch.await(30, java.util.concurrent.TimeUnit.SECONDS)) {
        throw new IllegalStateException("Timed out waiting for concurrent transaction");
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("Interrupted while waiting for concurrent transaction", e);
    }
  }

  private record AssetInsertResult(long assetId, boolean inserted) {
  }

  private static ComponentRecord component(
      long repositoryId,
      RepositoryFormat format,
      String namespace,
      String name,
      String version,
      Map<String, Object> attributes,
      Instant updatedAt) {
    return new ComponentRecord(
        null,
        repositoryId,
        format,
        namespace,
        name,
        version,
        "release",
        sha256(namespace + '\u0000' + name + '\u0000' + version),
        attributes,
        updatedAt);
  }

  private static byte[] sha256(String value) {
    try {
      return MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }
  @Test
  void kkQualityRoundTripKeepsIssuesUniqueAcrossRepeatedAnalyses() {
    com.github.klboke.kkrepo.persistence.jdbc.api.KkQualityDao dao = stores().kkQuality();
    String suffix = java.util.UUID.randomUUID().toString().substring(0, 8);
    Instant now = Instant.now();
    String projectKey = "project-" + suffix;
    String externalId = java.util.UUID.randomUUID().toString();
    long projectId = dao.insertProject(
        externalId, projectKey, "Project", "org", "private", null, now);
    assertEquals(projectId, dao.findProjectByKey(projectKey).orElseThrow().id());
    assertEquals(projectId, dao.findProjectByExternalId(externalId).orElseThrow().id());
    assertNull(dao.findProjectByKey(projectKey).orElseThrow().repositoryId());
    assertTrue(dao.updateProject(projectId, projectKey, "Project 2", "org", "public", now));

    long mainBranch = dao.insertBranch(projectId, "main", true, now);
    long featureBranch = dao.insertBranch(projectId, "feature", false, now);
    assertTrue(dao.lockBranch(mainBranch));

    String fingerprint = "fingerprint-" + suffix;
    long analysis1 = dao.insertAnalysis(new com.github.klboke.kkrepo.persistence.jdbc.api
        .KkQualityDao.Analysis(
            0L, projectId, mainBranch, java.util.UUID.randomUUID().toString(), "RUNNING", "rev-1",
            null, 0, 0, now, now, null, null));
    long issue1 = dao.insertIssue(
        projectId, mainBranch, fingerprint, analysis1, "src/App.java", 10, 12, "semgrep",
        "rule-1", "MAJOR", "CODE_SMELL", "Avoid this", now);
    long issue2 = dao.insertIssue(
        projectId, mainBranch, "fingerprint2-" + suffix, analysis1, "src/Db.java", 41, 41,
        "semgrep", "rule-2", "BLOCKER", "VULNERABILITY", "SQL injection", now);
    dao.insertOccurrence(issue1, analysis1, 10, 12, "h1", now);
    dao.insertOccurrence(issue2, analysis1, 41, 41, "h2", now);
    assertTrue(dao.completeAnalysis(analysis1, 2, 2, "a".repeat(64), now));
    assertEquals(2, dao.countIssues(projectId, mainBranch, null));
    assertEquals(2, dao.countNewIssues(projectId, mainBranch, analysis1));

    // A second analysis of an unchanged tree must not duplicate issues nor report them as new.
    long analysis2 = dao.insertAnalysis(new com.github.klboke.kkrepo.persistence.jdbc.api
        .KkQualityDao.Analysis(
            0L, projectId, mainBranch, java.util.UUID.randomUUID().toString(), "RUNNING", "rev-2",
            null, 0, 0, now, now, null, null));
    dao.observeIssue(issue1, analysis2, "src/App.java", 11, 13, "MAJOR", "CODE_SMELL",
        "Avoid this", now);
    dao.observeIssue(issue2, analysis2, "src/Db.java", 41, 41, "BLOCKER", "VULNERABILITY",
        "SQL injection", now);
    dao.insertOccurrence(issue1, analysis2, 11, 13, "h1", now);
    dao.insertOccurrence(issue2, analysis2, 41, 41, "h2", now);
    assertTrue(dao.completeAnalysis(analysis2, 2, 0, "b".repeat(64), now));
    assertEquals(2, dao.countIssues(projectId, mainBranch, null));
    assertEquals(0, dao.countNewIssues(projectId, mainBranch, analysis2));
    assertEquals(11, dao.findIssue(projectId, mainBranch, fingerprint).orElseThrow().line());

    // The identical fingerprint on another branch is a distinct issue.
    long featureIssue = dao.insertIssue(
        projectId, featureBranch, fingerprint, analysis2, "src/App.java", 10, 12, "semgrep",
        "rule-1", "MAJOR", "CODE_SMELL", "Avoid this", now);
    dao.insertOccurrence(featureIssue, analysis2, 10, 12, "h1", now);
    assertEquals(1, dao.countIssues(projectId, featureBranch, null));
    assertEquals(3, dao.countIssues(projectId, null, null));

    // A duplicate fingerprint on the same branch is rejected by the unique constraint.
    org.junit.jupiter.api.Assertions.assertThrows(
        org.springframework.dao.DataAccessException.class,
        () -> dao.insertIssue(
            projectId, mainBranch, fingerprint, analysis1, "src/App.java", 10, 12, "semgrep",
            "rule-1", "MAJOR", "CODE_SMELL", "Avoid this", now));

    // Filters are applied in SQL, including facets.
    assertEquals(1, dao.countIssues(projectId, mainBranch, new com.github.klboke.kkrepo.persistence
        .jdbc.api.KkQualityDao.IssueFilter(
            List.of("OPEN"), null, List.of("VULNERABILITY"), null, null, null, null, null, null)));
    assertEquals(1, dao.countIssues(projectId, mainBranch, new com.github.klboke.kkrepo.persistence
        .jdbc.api.KkQualityDao.IssueFilter(
            null, null, null, null, null, null, null, null, "injection")));
    assertEquals(1, dao.countOpenIssuesByType(projectId, mainBranch).stream()
        .filter(count -> "VULNERABILITY".equals(count.key())).findFirst().orElseThrow().count());

    // An issue the next analysis does not observe is closed, then reopened when it comes back.
    long analysis3 = dao.insertAnalysis(new com.github.klboke.kkrepo.persistence.jdbc.api
        .KkQualityDao.Analysis(
            0L, projectId, mainBranch, java.util.UUID.randomUUID().toString(), "RUNNING", "rev-3",
            null, 0, 0, now, now, null, null));
    dao.observeIssue(issue2, analysis3, "src/Db.java", 41, 41, "BLOCKER", "VULNERABILITY",
        "SQL injection", now);
    dao.insertOccurrence(issue2, analysis3, 41, 41, "h2", now);
    // An independent analyzer's report reconciles nothing: an ESLint-only analysis says nothing
    // about Semgrep findings, so branch-wide closure must not fire here.
    assertEquals(0, dao.closeUnseenIssues(projectId, mainBranch, analysis3, List.of("eslint"), now));
    assertEquals("OPEN", dao.findIssue(projectId, mainBranch, fingerprint).orElseThrow().status());
    // Within the reported analyzer's scope the unseen issue is closed as removed.
    assertEquals(1, dao.closeUnseenIssues(projectId, mainBranch, analysis3, List.of("semgrep"), now));
    assertEquals("CLOSED", dao.findIssue(projectId, mainBranch, fingerprint).orElseThrow().status());
    assertEquals("REMOVED",
        dao.findIssue(projectId, mainBranch, fingerprint).orElseThrow().resolution());
    // Both rows still belong to the branch: one open, one closed.
    assertEquals(2, dao.countIssues(projectId, mainBranch, null));
    assertEquals(1, dao.countIssues(projectId, mainBranch, new com.github.klboke.kkrepo
        .persistence.jdbc.api.KkQualityDao.IssueFilter(
            List.of("OPEN"), null, null, null, null, null, null, null, null)));

    long analysis4 = dao.insertAnalysis(new com.github.klboke.kkrepo.persistence.jdbc.api
        .KkQualityDao.Analysis(
            0L, projectId, mainBranch, java.util.UUID.randomUUID().toString(), "RUNNING", "rev-4",
            null, 0, 0, now, now, null, null));
    dao.observeIssue(issue1, analysis4, "src/App.java", 10, 12, "MAJOR", "CODE_SMELL",
        "Avoid this", now);
    dao.insertOccurrence(issue1, analysis4, 10, 12, "h1", now);
    assertEquals("REOPENED",
        dao.findIssue(projectId, mainBranch, fingerprint).orElseThrow().status());
    assertNull(dao.findIssue(projectId, mainBranch, fingerprint).orElseThrow().closedAt());

    assertTrue(dao.updateIssueState(
        projectId, mainBranch, fingerprint, "FALSE_POSITIVE", "FALSE_POSITIVE", "alice", now));
    var marked = dao.findIssue(projectId, mainBranch, fingerprint).orElseThrow();
    assertEquals("FALSE_POSITIVE", marked.resolution());
    assertEquals("alice", marked.assignee());
    assertNotNull(marked.closedAt());

    // Rules are global reference data and must be idempotent.
    String engine = "semgrep-" + suffix;
    dao.upsertRule(engine, "rule-1", "Rule", "MAJOR", "java", "desc", "fix", now);
    dao.upsertRule(engine, "rule-1", "Rule renamed", "MAJOR", "java", "desc2", "fix2", now);
    dao.upsertRule(engine, "rule-2", "Python rule", "MINOR", "python", null, null, now);
    assertEquals(1, dao.countRules(engine, "rule-1", List.of()));
    assertEquals("Rule renamed", dao.findRule(engine, "rule-1").orElseThrow().name());
    // The language filter runs in SQL, so count and page agree with each other.
    assertEquals(2, dao.countRules(engine, null, List.of()));
    assertEquals(1, dao.countRules(engine, null, List.of("python")));
    assertEquals(1, dao.listRules(engine, null, List.of("python"), 10, 0).size());

    dao.replaceMeasures(analysis4, List.of(
        new com.github.klboke.kkrepo.persistence.jdbc.api.KkQualityDao.Measure(
            analysis4, "bugs", new java.math.BigDecimal("1"), null)));
    assertEquals(1, dao.listMeasures(analysis4).size());

    long gateId = dao.insertQualityGate(
        null, java.util.UUID.randomUUID().toString(), "Gate",
        List.of(Map.of("metric", "bugs", "operator", "GREATER_THAN", "value", "0")),
        true, now);
    assertTrue(dao.findDefaultQualityGate().isPresent());
    dao.clearDefaultQualityGates();
    assertTrue(dao.findDefaultQualityGate().isEmpty());
    assertTrue(dao.listQualityGates(projectId).stream().anyMatch(gate -> gate.id() == gateId));
    assertTrue(dao.deleteQualityGate(gateId));

    assertEquals(4, dao.countAnalyses(projectId));
    assertEquals(2, dao.listBranches(projectId).size());
    assertTrue(dao.deleteProject(projectId));
    assertTrue(dao.findAnalysis(analysis1).isEmpty());
    assertEquals(0, dao.countIssues(projectId, null, null));
  }

}
