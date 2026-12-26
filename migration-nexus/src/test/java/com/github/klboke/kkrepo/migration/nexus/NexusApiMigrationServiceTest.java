package com.github.klboke.kkrepo.migration.nexus;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.core.security.EncryptionSecrets;
import com.github.klboke.kkrepo.core.security.SecretCipher;
import com.github.klboke.kkrepo.core.security.TerraformSigningKeyMaterial;
import com.github.klboke.kkrepo.migration.nexus.NexusApiMigrationService.NexusMigrationPreflight;
import com.github.klboke.kkrepo.migration.nexus.NexusApiMigrationService.ConfigMigrationCounts;
import com.github.klboke.kkrepo.migration.nexus.NexusApiMigrationService.NexusMigrationRequest;
import com.github.klboke.kkrepo.migration.nexus.NexusApiMigrationService.NexusMigrationTargetBlobStore;
import com.github.klboke.kkrepo.migration.nexus.NexusMigrationPlan.SupportStatus;
import com.github.klboke.kkrepo.migration.nexus.NexusSourceProfile.MetadataEngine;
import com.github.klboke.kkrepo.migration.nexus.NexusRestClient.NexusInventory;
import com.github.klboke.kkrepo.migration.nexus.NexusRestClient.RepositoryDocument;
import com.github.klboke.kkrepo.migration.nexus.NexusRestClient.SourceProbe;
import com.github.klboke.kkrepo.migration.nexus.security.NexusSecurityExport;
import com.github.klboke.kkrepo.migration.nexus.security.NexusSecurityMigrationWriter;
import com.github.klboke.kkrepo.persistence.jdbc.api.BlobStoreDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.MigrationJobDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.RepositoryDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.RoutingRuleDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.TerraformRegistryDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.BlobStoreRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.RepositoryRecord;
import java.io.ByteArrayOutputStream;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.security.KeyPairGenerator;
import java.security.Provider;
import java.security.Security;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;
import org.bouncycastle.bcpg.ArmoredOutputStream;
import org.bouncycastle.bcpg.HashAlgorithmTags;
import org.bouncycastle.bcpg.SymmetricKeyAlgorithmTags;
import org.bouncycastle.bcpg.sig.KeyFlags;
import org.bouncycastle.jce.provider.BouncyCastleProvider;
import org.bouncycastle.openpgp.PGPKeyPair;
import org.bouncycastle.openpgp.PGPKeyRingGenerator;
import org.bouncycastle.openpgp.PGPPublicKey;
import org.bouncycastle.openpgp.PGPSignature;
import org.bouncycastle.openpgp.PGPSignatureSubpacketGenerator;
import org.bouncycastle.openpgp.operator.PGPDigestCalculator;
import org.bouncycastle.openpgp.operator.jcajce.JcaPGPDigestCalculatorProviderBuilder;
import org.bouncycastle.openpgp.operator.jcajce.JcaPGPKeyPair;
import org.bouncycastle.openpgp.operator.jcajce.JcaPGPContentSignerBuilder;
import org.bouncycastle.openpgp.operator.jcajce.JcePBESecretKeyEncryptorBuilder;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;

class NexusApiMigrationServiceTest {

  @Test
  void validationReportsMissingOrAlteredRulesAndLostRepositoryBindings() {
    var rules = new FakeRoutingRules();
    var repositories = new FakeRepositoryDao();
    var migration = new NexusRoutingRuleMigration(rules, repositories.asDao());
    var definition = new NexusRoutingRuleMigration.Definition("private", "", "BLOCK", List.of("/private/.*"));
    var plan = new NexusRoutingRuleMigration.Plan(List.of(definition),
        List.of(new NexusRoutingRuleMigration.Binding("proxy", "private")), List.of(), "checksum");
    assertEquals(List.of("Rule content mismatch: private", "Repository binding mismatch: proxy"), migration.validate(plan));
    rules.insert("private", "", "ALLOW", List.of("/private/.*"));
    assertTrue(migration.validate(plan).contains("Rule content mismatch: private"));
    rules.update(1, "private", "", "BLOCK", List.of("/private/.*"));
    assertEquals(List.of("Repository binding mismatch: proxy"), migration.validate(plan));
    assertTrue(repositories.records.isEmpty());
    assertEquals(1, rules.records.size());
  }

  @Test
  void migratesRoutingRulesAndBothBindingSpellingsIdempotently() {
    FakeBlobStoreDao stores = new FakeBlobStoreDao();
    FakeRepositoryDao repos = new FakeRepositoryDao();
    FakeRoutingRules rules = new FakeRoutingRules();
    NexusApiMigrationService service = routingService(stores, repos, rules);
    NexusInventory inventory = routingInventory(List.of(routingDefinition("BLOCK")), null);
    var before = service.preflight(inventory, null).routingRules();
    assertEquals(2, before.bindings().size());
    assertEquals(64, before.checksum().length());
    assertTrue(before.errors().isEmpty());
    var dry = new NexusMigrationRequest("https://source.example", "admin", "password", null, true, null);
    assertEquals(1, service.migrateConfig(inventory, dry).routingRules());
    assertTrue(rules.records.isEmpty());
    assertTrue(repos.records.isEmpty());
    service.migrateConfig(inventory, request("https://source.example"));
    long ruleId = rules.records.get("internal").id();
    assertEquals(ruleId, repos.required("modern").routingRuleId());
    assertEquals(ruleId, repos.required("legacy").routingRuleId());
    service.migrateConfig(inventory, request("https://source.example"));
    assertEquals(1, rules.records.size());
    assertEquals(ruleId, rules.records.get("internal").id());
    assertEquals(before.checksum(), service.preflight(inventory, null).routingRules().checksum());
    assertTrue(new NexusRoutingRuleMigration(rules, repos.asDao()).validate(before).isEmpty());
  }

  @Test
  void routingRuleConflictOrMissingInventoryPreventsAnyConfigurationWrites() {
    FakeBlobStoreDao stores = new FakeBlobStoreDao();
    FakeRepositoryDao repos = new FakeRepositoryDao();
    FakeRoutingRules rules = new FakeRoutingRules();
    rules.insert("internal", "test", "ALLOW", List.of("/private/.*"));
    var service = routingService(stores, repos, rules);
    for (NexusInventory inventory : List.of(
        routingInventory(List.of(routingDefinition("BLOCK")), null),
        routingInventory(List.of(), null),
        routingInventory(List.of(), "Routing rule API returned HTTP 403"))) {
      assertFalse(service.preflight(inventory, null).routingRules().errors().isEmpty());
      assertThrows(IllegalArgumentException.class,
          () -> service.migrateConfig(inventory, request("https://source.example")));
      assertTrue(stores.records.isEmpty());
      assertTrue(repos.records.isEmpty());
      assertEquals("ALLOW", rules.records.get("internal").mode());
    }
  }

  @Test
  void routingRuleValidationRejectsBadRegexAndRechecksConcurrentChanges() {
    FakeRoutingRules rules = new FakeRoutingRules();
    var service = routingService(new FakeBlobStoreDao(), new FakeRepositoryDao(), rules);
    Map<String, Object> invalid = new LinkedHashMap<>(routingDefinition("BLOCK"));
    invalid.put("matchers", List.of("["));
    assertFalse(service.preflight(routingInventory(List.of(invalid), null), null).routingRules().errors().isEmpty());
    rules.insert("internal", "test", "BLOCK", List.of("/private/.*"));
    var plan = service.preflight(routingInventory(List.of(routingDefinition("BLOCK")), null), null).routingRules();
    rules.update(1, "internal", "test", "ALLOW", List.of("/private/.*"));
    assertThrows(IllegalArgumentException.class, () -> new NexusRoutingRuleMigration(rules, null).apply(plan));
  }

  @Test
  void rerunDoesNotSilentlyRemoveExistingTargetRoutingPolicy() {
    FakeRepositoryDao repos = new FakeRepositoryDao();
    FakeRoutingRules rules = new FakeRoutingRules();
    var service = routingService(new FakeBlobStoreDao(), repos, rules);
    var inventory = routingInventory(List.of(routingDefinition("BLOCK")), null);
    service.migrateConfig(inventory, request("https://source.example"));
    var unbound = new NexusInventory(inventory.blobStores(), List.of(repository("modern", "raw", "proxy",
        Map.of("storage", storage("default"), "proxy", Map.of("remoteUrl", "https://example.com/")))),
        NexusSecurityExport.empty(), List.of());
    assertThrows(IllegalArgumentException.class, () -> service.migrateConfig(unbound, request("https://source.example")));
    assertNotNull(repos.required("modern").routingRuleId());
  }

  private static Map<String, Object> routingDefinition(String mode) {
    return Map.of("name", "internal", "description", "test", "mode", mode, "matchers", List.of("/private/.*"));
  }

  private static NexusInventory routingInventory(List<Map<String, Object>> rules, String error) {
    return new NexusInventory(List.of(Map.of("name", "default")), List.of(
        repository("modern", "raw", "proxy", Map.of("storage", storage("default"),
            "proxy", Map.of("remoteUrl", "https://example.com/"), "routingRuleName", "internal")),
        repository("legacy", "raw", "proxy", Map.of("storage", storage("default"),
            "proxy", Map.of("remoteUrl", "https://example.com/"), "routingRule", "internal"))),
        NexusSecurityExport.empty(), List.of(), null, rules, error);
  }

  private static NexusApiMigrationService routingService(FakeBlobStoreDao stores, FakeRepositoryDao repos, FakeRoutingRules rules) {
    return new NexusApiMigrationService(new ObjectMapper(), stores.asDao(), repos.asDao(), null,
        new FakeMigrationJobDao(), noopSecurityWriter(), null, null, rules);
  }

  private static class FakeRoutingRules implements RoutingRuleDao {
    final Map<String, Rule> records = new LinkedHashMap<>();
    public List<Rule> list() { return List.copyOf(records.values()); }
    public Optional<Rule> findById(long id) { return records.values().stream().filter(r -> r.id() == id).findFirst(); }
    public Optional<Rule> findByName(String name) { return Optional.ofNullable(records.get(name)); }
    public Optional<Rule> lockByName(String name) { return findByName(name); }
    public long insert(String name, String description, String mode, List<String> matchers) {
      long id = records.size() + 1L; records.put(name, new Rule(id, name, description, mode, matchers)); return id;
    }
    public void update(long id, String name, String description, String mode, List<String> matchers) {
      records.put(name, new Rule(id, name, description, mode, matchers));
    }
    public void delete(long id) { records.values().removeIf(r -> r.id() == id); }
    public List<String> repositoriesUsing(long id) { return List.of(); }
    public List<Binding> bindings() { return List.of(); }
  }

  @Test
  void reportsNexusProUserTokensExportedWithoutTheirSecret() {
    List<String> writtenApiKeys = new ArrayList<>();
    NexusApiMigrationService service = new NexusApiMigrationService(
        new ObjectMapper(), new FakeBlobStoreDao().asDao(), new FakeRepositoryDao().asDao(),
        presentSecurityDao(), new FakeMigrationJobDao(), recordingSecurityWriter(writtenApiKeys));
    // The source script no longer sends the raw value for this domain.
    NexusInventory inventory = proUserTokenInventory(List.of(
        apiKey("User-Token-Realm", "carol", "LdapRealm", null)));

    NexusMigrationPreflight preflight = service.preflight(inventory, request("https://old-nexus.example").targetBlobStore());
    NexusApiMigrationService.NexusMigrationResult result =
        service.migrate(inventory, request("https://old-nexus.example"));

    assertEquals(List.of(), writtenApiKeys);
    assertEquals(1, preflight.security().userTokens().tokens());
    assertEquals(List.of("LDAP/carol"), preflight.security().userTokens().owners());
    assertEquals("FAIL", userTokenCheck(result).orElseThrow().status());
  }

  @Test
  void keepsReportingNexusProUserTokensAsMissingSecurityObjects() {
    List<String> writtenApiKeys = new ArrayList<>();
    // Users, roles and format keys exist in the target; the Pro user tokens were never written.
    var securityDao = (com.github.klboke.kkrepo.persistence.jdbc.api.SecurityDao) java.lang.reflect.Proxy.newProxyInstance(
        com.github.klboke.kkrepo.persistence.jdbc.api.SecurityDao.class.getClassLoader(),
        new Class<?>[] {com.github.klboke.kkrepo.persistence.jdbc.api.SecurityDao.class},
        (proxy, method, args) -> {
          if (method.isDefault()) return java.lang.reflect.InvocationHandler.invokeDefault(proxy, method, args);
          if (!method.getName().startsWith("find")) {
            return null;
          }
          boolean proToken = "findApiKey".equals(method.getName()) && args != null && args.length == 3
              && String.valueOf(args[0]).equalsIgnoreCase("User-Token-Realm");
          return proToken ? Optional.empty() : Optional.of(new Object());
        });
    NexusApiMigrationService service = new NexusApiMigrationService(
        new ObjectMapper(), new FakeBlobStoreDao().asDao(), new FakeRepositoryDao().asDao(),
        securityDao, new FakeMigrationJobDao(), recordingSecurityWriter(writtenApiKeys));
    NexusInventory inventory = proUserTokenInventory(List.of(
        apiKey("NpmToken", "alice", "NexusAuthenticatingRealm", "npm-secret"),
        apiKey("User-Token-Realm", "alice", "NexusAuthenticatingRealm", "AliceName1:" + "p".repeat(44))));

    NexusApiMigrationService.NexusMigrationResult result =
        service.migrate(inventory, request("https://old-nexus.example"));

    NexusApiMigrationService.ValidationCheck objects = result.validation().checks().stream()
        .filter(check -> "security".equals(check.scope()) && "objects".equals(check.name()))
        .findFirst().orElseThrow();
    assertEquals("FAIL", objects.status());
    assertTrue(objects.details().contains("api-key:User-Token-Realm/Local/alice"), String.valueOf(objects.details()));
    assertEquals("FAIL", userTokenCheck(result).orElseThrow().status());
  }

  @Test
  void reportsNexusProUserTokensAsNotMigratedAndMarksTheMigrationIncomplete() throws Exception {
    String alicePair = "AliceName1:" + "p".repeat(44);
    String bobPair = "BobNameCd2:" + "q".repeat(44);
    List<String> writtenApiKeys = new ArrayList<>();
    FakeMigrationJobDao migrationJobs = new FakeMigrationJobDao();
    NexusApiMigrationService service = new NexusApiMigrationService(
        new ObjectMapper(), new FakeBlobStoreDao().asDao(), new FakeRepositoryDao().asDao(),
        // Every lookup succeeds, as if an older importer had stored the Pro tokens as ordinary API keys.
        presentSecurityDao(), migrationJobs, recordingSecurityWriter(writtenApiKeys));
    NexusInventory inventory = proUserTokenInventory(List.of(
        apiKey("NpmToken", "alice", "NexusAuthenticatingRealm", "npm-secret"),
        apiKey("NuGetApiKey", "bob", "LdapRealm", "nuget-secret"),
        apiKey("User-Token-Realm", "alice", "NexusAuthenticatingRealm", alicePair),
        apiKey("user-token-realm", "bob", "LdapRealm", bobPair)));

    NexusMigrationPreflight preflight = service.preflight(inventory, request("https://old-nexus.example").targetBlobStore());
    NexusApiMigrationService.NexusMigrationResult result =
        service.migrate(inventory, request("https://old-nexus.example"));

    assertEquals(List.of("NpmToken/Local/alice", "NuGetApiKey/LDAP/bob"), writtenApiKeys);
    assertEquals(2, preflight.security().apiKeys());
    assertEquals(2, preflight.security().userTokens().tokens());
    assertEquals(List.of("LDAP/bob", "Local/alice"), preflight.security().userTokens().owners());
    assertTrue(preflight.security().userTokens().message().contains("not migrated by this version"));
    assertTrue(preflight.warnings().stream().anyMatch(warning -> warning.contains("user tokens")));
    assertEquals("finished_with_validation_failures", result.status());
    assertEquals("finished_with_validation_failures", migrationJobs.status);
    assertTrue(result.validation().failed());
    NexusApiMigrationService.ValidationCheck check = userTokenCheck(result).orElseThrow();
    assertEquals("FAIL", check.status());
    assertEquals(List.of("userTokens=2", "user-token:LDAP/bob", "user-token:Local/alice"), check.details());
    // Only the user token check fails: the stored format keys validate as before.
    assertEquals(List.of("security/user tokens"), result.validation().checks().stream()
        .filter(candidate -> "FAIL".equals(candidate.status()))
        .map(candidate -> candidate.scope() + "/" + candidate.name())
        .toList());

    // The report shape, not time formatting, is under test: no java.time module on this classpath.
    ObjectMapper json = com.fasterxml.jackson.databind.json.JsonMapper.builder()
        .disable(com.fasterxml.jackson.databind.MapperFeature.REQUIRE_HANDLERS_FOR_JAVA8_TIMES)
        .build();
    for (String report : List.of(
        json.writeValueAsString(preflight),
        json.writeValueAsString(result),
        json.writeValueAsString(result.toSummary()),
        json.writeValueAsString(migrationJobs.summary),
        String.valueOf(preflight),
        String.valueOf(result))) {
      for (String secret : List.of(alicePair, bobPair, "AliceName1", "BobNameCd2", "p".repeat(44), "q".repeat(44))) {
        assertFalse(report.contains(secret), "report leaks " + secret);
      }
    }
  }

  @Test
  void sourceWithoutNexusProUserTokensHasNoUserTokenCheck() {
    List<String> writtenApiKeys = new ArrayList<>();
    NexusApiMigrationService service = new NexusApiMigrationService(
        new ObjectMapper(), new FakeBlobStoreDao().asDao(), new FakeRepositoryDao().asDao(),
        presentSecurityDao(), new FakeMigrationJobDao(), recordingSecurityWriter(writtenApiKeys));
    NexusInventory inventory = proUserTokenInventory(List.of(
        apiKey("NpmToken", "alice", "NexusAuthenticatingRealm", "npm-secret"),
        apiKey("NuGetApiKey", "bob", "LdapRealm", "nuget-secret")));

    NexusApiMigrationService.NexusMigrationResult result =
        service.migrate(inventory, request("https://old-nexus.example"));

    assertEquals(List.of("NpmToken/Local/alice", "NuGetApiKey/LDAP/bob"), writtenApiKeys);
    assertEquals(0, result.preflight().security().userTokens().tokens());
    assertNull(result.preflight().security().userTokens().message());
    assertTrue(userTokenCheck(result).isEmpty());
    assertFalse(result.validation().failed());
    assertEquals("finished", result.status());
  }

  @Test
  void distinguishesAnAbsentReadableAndUnreadableLegacyUserTokenTable() throws Exception {
    // Absent table (Community Edition): nothing to report, the migration finishes as before.
    NexusApiMigrationService.NexusMigrationResult absent = migrateLegacyExport("{}");
    assertFalse(absent.preflight().security().userTokens().found());
    assertTrue(userTokenCheck(absent).isEmpty());
    assertEquals("finished", absent.status());

    // Readable table: one token, its owner name matches no source user (it may be ciphertext), so it is not shown.
    NexusApiMigrationService.NexusMigrationResult readable =
        migrateLegacyExport("{\"legacyUserTokens\": {\"count\": 1, \"users\": [\"alice\"]}}");
    assertEquals(1, readable.preflight().security().userTokens().legacyTableTokens());
    assertEquals(List.of(), readable.preflight().security().userTokens().legacyTableOwners());
    assertTrue(readable.preflight().security().userTokens().legacyTableOwnersUnverified());
    assertFalse(readable.preflight().security().userTokens().legacyTableUnreadable());
    assertEquals(List.of("userTokens=0", "legacyUserTokens=1", "legacy user_token owners unverified"),
        userTokenCheck(readable).orElseThrow().details());
    assertEquals("finished_with_validation_failures", readable.status());

    // Table found but its SELECT was denied: the token count is unknown, so the migration is not complete.
    NexusApiMigrationService.NexusMigrationResult unreadable = migrateLegacyExport(
        "{\"legacyUserTokens\": {\"status\": \"unreadable\", \"table\": \"USER_TOKEN\"}}");
    var report = unreadable.preflight().security().userTokens();
    assertTrue(report.legacyTableUnreadable());
    assertEquals(0, report.legacyTableTokens());
    assertTrue(new ObjectMapper().writeValueAsString(report).contains("\"legacyTableUnreadable\":true"));
    assertTrue(unreadable.preflight().warnings().stream()
        .anyMatch(warning -> warning.contains("user_token table could not be read")), unreadable.preflight().warnings().toString());
    NexusApiMigrationService.ValidationCheck check = userTokenCheck(unreadable).orElseThrow();
    assertEquals("FAIL", check.status());
    assertTrue(check.details().contains("legacy user_token table unreadable: token count unknown"), check.details().toString());
    assertTrue(unreadable.validation().failed());
    assertEquals("finished_with_validation_failures", unreadable.status());
  }

  private static NexusApiMigrationService.NexusMigrationResult migrateLegacyExport(String exportJson) throws Exception {
    NexusSecurityExport export = new ObjectMapper().readValue(exportJson, NexusSecurityExport.class);
    NexusApiMigrationService service = new NexusApiMigrationService(
        new ObjectMapper(), new FakeBlobStoreDao().asDao(), new FakeRepositoryDao().asDao(),
        presentSecurityDao(), new FakeMigrationJobDao(), recordingSecurityWriter(new ArrayList<>()));
    return service.migrate(
        new NexusInventory(List.of(Map.of("name", "default")), List.of(), export, List.of()),
        request("https://old-nexus.example"));
  }

  private static Optional<NexusApiMigrationService.ValidationCheck> userTokenCheck(
      NexusApiMigrationService.NexusMigrationResult result) {
    return result.validation().checks().stream()
        .filter(check -> "security".equals(check.scope()) && "user tokens".equals(check.name()))
        .findFirst();
  }

  private static NexusInventory proUserTokenInventory(List<Map<String, Object>> apiKeys) {
    return new NexusInventory(
        List.of(Map.of("name", "default")),
        List.of(),
        new NexusSecurityExport(List.of(), List.of(), List.of(), List.of(), apiKeys, List.of(), List.of(),
            List.of(), Map.of()),
        List.of());
  }

  private static Map<String, Object> apiKey(String domain, String userId, String realm, String rawKey) {
    Map<String, Object> key = new java.util.LinkedHashMap<>();
    key.put("domain", domain);
    key.put("api_key", rawKey);
    key.put("primary_principal", userId);
    key.put("principals", Map.of("primaryPrincipal", userId, "realmNames", List.of(realm)));
    return key;
  }

  private static com.github.klboke.kkrepo.persistence.jdbc.api.SecurityDao presentSecurityDao() {
    return (com.github.klboke.kkrepo.persistence.jdbc.api.SecurityDao) Proxy.newProxyInstance(
        com.github.klboke.kkrepo.persistence.jdbc.api.SecurityDao.class.getClassLoader(),
        new Class<?>[] {com.github.klboke.kkrepo.persistence.jdbc.api.SecurityDao.class},
        (proxy, method, args) -> method.isDefault()
            ? java.lang.reflect.InvocationHandler.invokeDefault(proxy, method, args)
            : method.getName().startsWith("find") ? Optional.of(new Object()) : null);
  }

  private static NexusSecurityMigrationWriter recordingSecurityWriter(List<String> apiKeys) {
    return (NexusSecurityMigrationWriter) Proxy.newProxyInstance(
        NexusSecurityMigrationWriter.class.getClassLoader(),
        new Class<?>[] {NexusSecurityMigrationWriter.class},
        (proxy, method, args) -> {
          if ("upsertApiKey".equals(method.getName())) {
            var record = (com.github.klboke.kkrepo.persistence.jdbc.api.model.ApiKeyRecord) args[0];
            apiKeys.add(record.domain() + "/" + record.ownerSource() + "/" + record.ownerUserId());
          }
          return null;
        });
  }

  @Test
  void preflightAndRepeatedImportsKeepEquivalentTargetEnginesInTheirOriginalForm() {
    var inventory = new NexusInventory(List.of(Map.of("name", "legacy"), Map.of("name", "new")),
        List.of(), NexusSecurityExport.empty(), List.of());
    for (String engine : List.of("oss-native", "file")) {
      boolean file = "file".equals(engine);
      var template = new NexusMigrationTargetBlobStore("default", file ? "file" : "s3", null, null,
          null, "team", Map.of("engine", engine));
      var request = new NexusMigrationRequest("https://source.example", "admin", "secret", null, false, template);
      var stores = new FakeBlobStoreDao();
      var original = stores.upsertByName(new BlobStoreRecord(null, "legacy", template.type(),
          null, null, null, "", file ? Map.of() : Map.of("engine", "oss")));
      var service = new NexusApiMigrationService(new ObjectMapper(), stores.asDao(), new FakeRepositoryDao().asDao(),
          presentSecurityDao(), new FakeMigrationJobDao(), noopSecurityWriter(), null, null, null,
          (current, proposed) -> current.hasSameBackend(proposed)
              || current.hasSameBackend(original) && engine.equals(proposed.storedEngine()));
      var before = stores.snapshot();
      service.preflight(inventory, template);
      assertEquals(before, stores.snapshot());
      for (int run = 0; run < 2; run++) {
        service.migrate(inventory, request);
        var updated = stores.findByName("legacy").orElseThrow();
        assertEquals(original.id(), updated.id());
        assertEquals(original.type(), updated.type());
        assertEquals(original.attributes().get("engine"), updated.attributes().get("engine"));
        assertEquals(!file, updated.attributes().containsKey("engine"));
        assertEquals("team/legacy", updated.prefix());
        assertEquals(engine, stores.findByName("new").orElseThrow().storedEngine());
      }
    }
  }

  @Test
  void preflightAndImportRejectBackendChangesBeforeWritingAnyTargetStore() {
    var inventory = new NexusInventory(List.of(Map.of("name", "new"), Map.of("name", "used")),
        List.of(), NexusSecurityExport.empty(), List.of());
    var target = new NexusMigrationTargetBlobStore("default", "s3", "https://s3.example.org",
        "us-east-1", "bucket", "", Map.of("engine", "aws-s3"));
    for (String engine : List.of("file", "oss-native")) {
      var stores = new FakeBlobStoreDao();
      stores.upsertByName(new BlobStoreRecord(null, "used", "file".equals(engine) ? "file" : "s3",
          null, null, null, "", Map.of("engine", engine)));
      var before = stores.snapshot();
      var service = service(stores, new FakeRepositoryDao());
      assertTrue(assertThrows(IllegalArgumentException.class, () -> service.preflight(inventory, target))
          .getMessage().contains("'used'"));
      var request = new NexusMigrationRequest("https://source.example", "admin", "secret", null, false, target);
      assertThrows(IllegalArgumentException.class, () -> service.migrate(inventory, request));
      assertEquals(before, stores.snapshot());
    }
  }

  @Test
  void preservesNugetNtlmAuthenticationDuringMigration() {
    FakeBlobStoreDao blobStores = new FakeBlobStoreDao();
    FakeRepositoryDao repositories = new FakeRepositoryDao();
    NexusApiMigrationService service = new NexusApiMigrationService(new ObjectMapper(),
        blobStores.asDao(), repositories.asDao(), null, new FakeMigrationJobDao(), noopSecurityWriter());
    NexusInventory inventory = new NexusInventory(List.of(Map.of("name", "default")),
        List.of(repository("nuget-ntlm", "nuget", "proxy", Map.of(
            "storage", storage("default"),
            "proxy", Map.of("remoteUrl", "https://devops.example/nuget/v3/index.json"),
            "httpClient", Map.of("authentication", Map.of("type", "ntlm", "username", "User",
                "password", "Password", "ntlmDomain", "Domain", "ntlmHost", "KKREPO"))))),
        NexusSecurityExport.empty(), List.of());
    service.migrate(inventory, request("https://old-nexus.example"));
    Map<?, ?> proxy = (Map<?, ?>) repositories.required("nuget-ntlm").attributes().get("proxy");
    assertEquals("ntlm", proxy.get("remoteAuthenticationType"));
    assertEquals("Domain", proxy.get("remoteNtlmDomain"));
    assertEquals("KKREPO", proxy.get("remoteNtlmHost"));
    assertEquals("Password", proxy.get("remotePassword"));
  }

  @Test
  void preservesYumSettingsFromRestAndLegacyExportConfigurations() {
    FakeRepositoryDao repositories = new FakeRepositoryDao();
    NexusApiMigrationService service = service(new FakeBlobStoreDao(), repositories);
    NexusInventory inventory = new NexusInventory(List.of(Map.of("name", "default")), List.of(
        repository("yum-rest", "yum", "hosted", Map.of("storage", storage("default"),
            "yum", Map.of("repodataDepth", 1, "deployPolicy", "STRICT"))),
        repository("yum-export", "yum", "hosted", Map.of("storage", storage("default"),
            "attributes", Map.of("yum", Map.of("repodataDepth", 2))))),
        NexusSecurityExport.empty(), List.of());
    service.migrateConfig(inventory, request("https://old-nexus.example"));
    assertEquals(Map.of("repodataDepth", 1, "deployPolicy", "STRICT"),
        repositories.required("yum-rest").attributes().get("yum"));
    assertEquals(Map.of("repodataDepth", 2, "deployPolicy", "PERMISSIVE"),
        repositories.required("yum-export").attributes().get("yum"));
  }

  @Test
  void migratesPypiRemoteIndexPathIncludingAnExplicitEmptyValue() {
    FakeRepositoryDao repositories = new FakeRepositoryDao();
    NexusApiMigrationService service = service(new FakeBlobStoreDao(), repositories);
    NexusInventory inventory = new NexusInventory(
        List.of(Map.of("name", "default")),
        List.of(
            repository("pytorch", "pypi", "proxy", Map.of(
                "storage", storage("default"),
                "proxy", Map.of("remoteUrl", "https://download.pytorch.org/whl/cpu/"),
                "pypi", Map.of("indexPath", ""))),
            repository("pypi-default", "pypi", "proxy", Map.of(
                "storage", storage("default"),
                "proxy", Map.of("remoteUrl", "https://pypi.org/")))),
        NexusSecurityExport.empty(),
        List.of());

    service.migrateConfig(inventory, request("https://old-nexus.example"));

    Map<?, ?> rootIndex = (Map<?, ?>) repositories.required("pytorch").attributes().get("pypi");
    Map<?, ?> defaultIndex = (Map<?, ?>) repositories.required("pypi-default")
        .attributes().get("pypi");
    assertEquals("", rootIndex.get("indexPath"));
    assertEquals("/simple", defaultIndex.get("indexPath"));
  }

  @Test
  void nativeRuntimeDoesNotInstallBouncyCastleProvider() {
    Provider previousProvider = Security.getProvider(BouncyCastleProvider.PROVIDER_NAME);
    Security.removeProvider(BouncyCastleProvider.PROVIDER_NAME);
    try {
      assertNull(NexusPgpCryptoProvider.current(true));
      assertNull(Security.getProvider(BouncyCastleProvider.PROVIDER_NAME));
    } finally {
      Security.removeProvider(BouncyCastleProvider.PROVIDER_NAME);
      if (previousProvider != null) Security.addProvider(previousProvider);
    }
  }

  @Test
  void preflightIncludesMigrationPlanDetailsForResultPanel() {
    NexusApiMigrationService service = service(new FakeBlobStoreDao(), new FakeRepositoryDao());

    NexusMigrationPreflight preflight = service.preflight(new NexusInventory(
        List.of(Map.of("name", "default", "type", "File")),
        List.of(
            repository("maven-releases", "maven2", "hosted", Map.of(
                "storage", storage("default"))),
            repository("maven-central", "maven2", "proxy", Map.of(
                "storage", storage("default"),
                "proxy", Map.of("remoteUrl", "https://repo1.maven.org/maven2/"))),
            repository("maven-public", "maven2", "group", Map.of(
                "storage", storage("default"),
                "group", Map.of("memberNames", List.of("maven-releases", "maven-central")))),
            repository("go-hosted", "go", "hosted", Map.of("storage", storage("default")))),
        new NexusSecurityExport(
            List.of(Map.of(
                "id", "alice",
                "source", "default",
                "email", "alice@example.test",
                "passwordHash", "$shiro1$hash")),
            List.of(Map.of(
                "id", "nx-developer",
                "name", "Developer",
                "privileges", List.of("nx-repository-view-maven2-*-read"))),
            List.of(Map.of(
                "id", "nx-repository-view-maven2-*-read",
                "type", "repository-view",
                "properties", Map.of("repository", "*", "format", "maven2", "actions", "read"))),
            List.of(Map.of(
                "userId", "alice",
                "source", "default",
                "roles", List.of("nx-developer"))),
            List.of(
                Map.of(
                    "domain", "NpmToken",
                    "ownerSource", "default",
                    "ownerUserId", "alice",
                    "api_key", "raw-token-value"),
                // User tokens (kkRepo's, and Nexus Pro's) are never planned for import.
                Map.of(
                    "domain", "UserToken",
                    "ownerSource", "default",
                    "ownerUserId", "alice",
                    "api_key", "ABCDEFGHJK:" + "a".repeat(43)),
                Map.of(
                    "domain", "User-Token-Realm",
                    "ownerSource", "default",
                    "ownerUserId", "alice",
                    "api_key", "nameCodepassCode")),
            List.of(Map.of(
                "name", "public-maven",
                "type", "csel",
                "expression", "format == 'maven2'")),
            List.of(),
            List.of("NexusAuthenticatingRealm"),
            Map.of("enabled", true, "userId", "anonymous")),
        List.of("security internals exported through script API")),
        new NexusMigrationTargetBlobStore(
            "default",
            "s3",
            "http://s3.local",
            "us-east-1",
            "kkrepo",
            "migrated",
            Map.of()));

    assertEquals(1, preflight.blobStorePlans().size());
    assertEquals("default", preflight.blobStorePlans().get(0).sourceName());
    assertEquals("s3", preflight.blobStorePlans().get(0).targetType());
    assertEquals("migrated", preflight.blobStorePlans().get(0).targetPrefix());
    assertEquals(4, preflight.repositoriesToMigrate().size());
    assertEquals("maven2-hosted", preflight.repositoriesToMigrate().get(0).recipe());
    assertEquals("go-hosted", preflight.repositoriesToMigrate().stream()
        .filter(repository -> "go-hosted".equals(repository.name()))
        .findFirst()
        .orElseThrow()
        .recipe());
    assertEquals(0, preflight.unsupported().size());
    assertEquals(List.of("maven-releases", "maven-central"), preflight.groupRepositories().get(0).members());
    assertEquals("https://repo1.maven.org/maven2/", preflight.proxyRemoteRisks().get(0).remoteUrl());
    assertEquals(1, preflight.security().users());
    assertEquals("alice", preflight.security().userDetails().get(0).userId());
    assertTrue(preflight.security().userDetails().get(0).passwordHashPresent());
    assertEquals("nx-developer", preflight.security().roleDetails().get(0).id());
    assertEquals(1, preflight.security().privileges());
    assertEquals("alice", preflight.security().userRoleMappingDetails().get(0).userId());
    assertEquals(1, preflight.security().apiKeys());
    assertEquals(1, preflight.security().apiKeyDetails().size());
    assertEquals("NpmToken", preflight.security().apiKeyDetails().get(0).domain());
    assertTrue(preflight.security().apiKeyDetails().get(0).rawKeyPresent());
    // The Nexus Pro token is reported, not planned; kkRepo's own UserToken domain is just skipped.
    assertEquals(1, preflight.security().userTokens().tokens());
    assertEquals(List.of("Local/alice"), preflight.security().userTokens().owners());
    assertEquals("public-maven", preflight.security().contentSelectorDetails().get(0).name());
    assertEquals(List.of("NexusAuthenticatingRealm"), preflight.security().realmOrder());
    assertTrue(preflight.security().anonymous().enabled());
    assertEquals(MetadataEngine.ORIENTDB, preflight.sourceProfile().metadataEngine());
    assertEquals("OrientDbNexusAdapter", preflight.migrationPlan().adapter());
    assertEquals(
        SupportStatus.FULL,
        preflight.migrationPlan().items().stream()
            .filter(item -> "maven-releases".equals(item.name()))
            .findFirst()
            .orElseThrow()
            .status());
    assertEquals(
        SupportStatus.FULL,
        preflight.migrationPlan().items().stream()
            .filter(item -> "go-hosted".equals(item.name()))
            .findFirst()
            .orElseThrow()
            .status());
    assertEquals(64, preflight.migrationPlan().profileHash().length());
    assertEquals(64, preflight.migrationPlan().planHash().length());
  }

  @Test
  void preflightPreservesDisabledAnonymousState() {
    NexusApiMigrationService service = service(new FakeBlobStoreDao(), new FakeRepositoryDao());

    NexusMigrationPreflight preflight = service.preflight(new NexusInventory(
        List.of(),
        List.of(),
        new NexusSecurityExport(
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            Map.of(
                "enabled", false,
                "userId", "anonymous",
                "realmName", "NexusAuthorizingRealm")),
        List.of()),
        new NexusMigrationTargetBlobStore("default", "s3", null, null, null, "", Map.of()),
        null);

    assertFalse(preflight.security().anonymous().enabled());
  }

  @Test
  void datastoreSourceProfileEnablesRepositoryContentWhenSchemaFingerprintMatches() {
    NexusApiMigrationService service = service(new FakeBlobStoreDao(), new FakeRepositoryDao());
    SourceProbe probe = new SourceProbe(
        "3.77.2-02",
        true,
        true,
        true,
        "text/plain",
        "ok",
        "DATASTORE_H2",
        "H2 2.3.232",
        "jdbc:h2:file:/nexus-data/db/nexus",
        datastoreSchema(Map.of("maven2", true, "cargo", true, "terraform", true)),
        List.of());

    NexusMigrationPreflight preflight = service.preflight(new NexusInventory(
        List.of(Map.of("name", "default", "type", "File")),
        List.of(
            repository("maven-releases", "maven2", "hosted", Map.of("storage", storage("default"))),
            repository("cargo-hosted", "cargo", "hosted", Map.of("storage", storage("default"))),
            repository("terraform-hosted", "terraform", "hosted", Map.of("storage", storage("default")))),
        NexusSecurityExport.empty(),
        List.of(),
        probe),
        new NexusMigrationTargetBlobStore("default", "s3", null, null, null, "", Map.of()),
        null);

    assertEquals(MetadataEngine.DATASTORE_H2, preflight.sourceProfile().metadataEngine());
    assertEquals("DatastoreH2NexusAdapter", preflight.migrationPlan().adapter());
    assertEquals("3.77.2-02", preflight.sourceProfile().nexusVersion());
    assertTrue(preflight.warnings().stream().noneMatch(value -> value.contains("Datastore-era Nexus")));
    assertEquals(
        true,
        preflight.sourceProfile().formatCapabilities().get("maven2").contentMigration());
    assertEquals(
        true,
        preflight.sourceProfile().formatCapabilities().get("cargo").contentMigration());
    assertEquals(
        true,
        preflight.sourceProfile().formatCapabilities().get("terraform").contentMigration());
    assertTrue(preflight.warnings().stream()
        .noneMatch(value -> value.contains("Cargo migration remains configuration-only")));
    assertEquals(
        SupportStatus.FULL,
        preflight.migrationPlan().items().stream()
            .filter(item -> "maven-releases".equals(item.name()))
            .findFirst()
            .orElseThrow()
            .status());
    assertEquals(
        SupportStatus.FULL,
        preflight.migrationPlan().items().stream()
            .filter(item -> "cargo-hosted".equals(item.name()))
            .findFirst()
            .orElseThrow()
            .status());
    assertEquals(
        SupportStatus.FULL,
        preflight.migrationPlan().items().stream()
            .filter(item -> "terraform-hosted".equals(item.name()))
            .findFirst()
            .orElseThrow()
            .status());
  }

  @Test
  void postgresqlDatastoreSourceProfileEnablesCargoContentWhenSchemaFingerprintMatches() {
    NexusApiMigrationService service = service(new FakeBlobStoreDao(), new FakeRepositoryDao());
    SourceProbe probe = new SourceProbe(
        "3.77.2-02",
        true,
        true,
        true,
        "text/plain",
        "ok",
        "DATASTORE_POSTGRESQL",
        "PostgreSQL",
        "jdbc:postgresql://postgres:5432/nexus",
        datastoreSchema(Map.of("cargo", true)),
        List.of());

    NexusMigrationPreflight preflight = service.preflight(new NexusInventory(
        List.of(Map.of("name", "default", "type", "File")),
        List.of(repository("cargo-hosted", "cargo", "hosted", Map.of("storage", storage("default")))),
        NexusSecurityExport.empty(),
        List.of(),
        probe),
        new NexusMigrationTargetBlobStore("default", "s3", null, null, null, "", Map.of()),
        null);

    assertEquals(MetadataEngine.DATASTORE_POSTGRESQL, preflight.sourceProfile().metadataEngine());
    assertEquals("DatastorePostgresqlNexusAdapter", preflight.migrationPlan().adapter());
    assertTrue(preflight.sourceProfile().formatCapabilities().get("cargo").contentMigration());
    assertEquals(
        SupportStatus.FULL,
        preflight.migrationPlan().items().stream()
            .filter(item -> "cargo-hosted".equals(item.name()))
            .findFirst()
            .orElseThrow()
            .status());
  }

  @Test
  void securityPlanRequiresManualActionWhenSourceSecretsAreMissing() {
    NexusApiMigrationService service = service(new FakeBlobStoreDao(), new FakeRepositoryDao());
    SourceProbe probe = new SourceProbe(
        "3.77.2-02",
        true,
        true,
        true,
        "text/plain",
        "ok",
        "DATASTORE_H2",
        "H2 2.3.232",
        "jdbc:h2:file:/nexus-data/db/nexus",
        datastoreSchema(Map.of("maven2", true)),
        List.of());

    NexusMigrationPreflight preflight = service.preflight(new NexusInventory(
        List.of(Map.of("name", "default", "type", "File")),
        List.of(repository("maven-releases", "maven2", "hosted", Map.of("storage", storage("default")))),
        NexusSecurityExport.empty(),
        List.of("Source Nexus script API did not expose API keys"),
        probe),
        new NexusMigrationTargetBlobStore("default", "s3", null, null, null, "", Map.of()),
        null);

    NexusMigrationPlan.NexusMigrationPlanItem securityItem = preflight.migrationPlan().items().stream()
        .filter(item -> "security".equals(item.area()))
        .findFirst()
        .orElseThrow();
    assertEquals(SupportStatus.DATA_ONLY, securityItem.status());
    assertEquals("rest-and-script-manual-secrets", securityItem.readMode());
    assertTrue(preflight.migrationPlan().manualActions().contains("security:local-security"));
  }

  @Test
  void datastoreSourceProfilePlansRepositoryContentConfigOnlyWhenSchemaFingerprintIsIncomplete() {
    NexusApiMigrationService service = service(new FakeBlobStoreDao(), new FakeRepositoryDao());
    SourceProbe probe = new SourceProbe(
        "3.77.2-02",
        true,
        true,
        true,
        "text/plain",
        "ok",
        "DATASTORE_H2",
        "H2 2.3.232",
        "jdbc:h2:file:/nexus-data/db/nexus",
        datastoreSchema("maven2", false),
        List.of());

    NexusMigrationPreflight preflight = service.preflight(new NexusInventory(
        List.of(Map.of("name", "default", "type", "File")),
        List.of(repository("maven-releases", "maven2", "hosted", Map.of("storage", storage("default")))),
        NexusSecurityExport.empty(),
        List.of(),
        probe),
        new NexusMigrationTargetBlobStore("default", "s3", null, null, null, "", Map.of()),
        null);

    assertEquals(false, preflight.sourceProfile().formatCapabilities().get("maven2").contentMigration());
    assertEquals(
        SupportStatus.CONFIG_ONLY,
        preflight.migrationPlan().items().stream()
            .filter(item -> "maven-releases".equals(item.name()))
            .findFirst()
            .orElseThrow()
            .status());
  }

  @Test
  void pubDatastoreSourceProfileEnablesFullHostedContentMigrationWhenSchemaFingerprintMatches() {
    NexusApiMigrationService service = service(new FakeBlobStoreDao(), new FakeRepositoryDao());
    SourceProbe probe = new SourceProbe(
        "3.92.0-03",
        true,
        true,
        true,
        "text/plain",
        "ok",
        "DATASTORE_H2",
        "H2",
        "jdbc:h2:file:/nexus-data/db/nexus",
        datastoreSchema(Map.of("pub", true)),
        List.of());

    NexusMigrationPreflight preflight = service.preflight(new NexusInventory(
        List.of(Map.of("name", "default", "type", "File")),
        List.of(
            repository("pub-hosted", "pub", "hosted", Map.of("storage", storage("default"))),
            repository("pub-proxy", "pub", "proxy", Map.of(
                "storage", storage("default"),
                "proxy", Map.of("remoteUrl", "https://pub.dev/"))),
            repository("pub-group", "pub", "group", Map.of(
                "storage", storage("default"),
                "group", Map.of("memberNames", List.of("pub-hosted", "pub-proxy"))))),
        NexusSecurityExport.empty(),
        List.of(),
        probe),
        new NexusMigrationTargetBlobStore("default", "s3", null, null, null, "", Map.of()),
        null);

    assertEquals(3, preflight.supportedRepositories());
    assertEquals(
        List.of("pub-hosted", "pub-proxy", "pub-group"),
        preflight.repositoriesToMigrate().stream().map(NexusApiMigrationService.RepositoryMigrationPlan::name).toList());
    assertEquals("pub-hosted", preflight.repositoriesToMigrate().get(0).recipe());
    assertEquals("pub-proxy", preflight.repositoriesToMigrate().get(1).recipe());
    assertEquals("pub-group", preflight.repositoriesToMigrate().get(2).recipe());
    assertEquals(List.of("pub-hosted", "pub-proxy"), preflight.groupRepositories().get(0).members());
    assertEquals(true, preflight.sourceProfile().formatCapabilities().get("pub").contentMigration());
    assertEquals(
        "datastore-content-exporter:PUB",
        preflight.sourceProfile().formatCapabilities().get("pub").evidence());
    assertEquals(
        SupportStatus.FULL,
        preflight.migrationPlan().items().stream()
            .filter(item -> "pub-hosted".equals(item.name()))
            .findFirst()
            .orElseThrow()
            .status());
    assertEquals(
        SupportStatus.CONFIG_ONLY,
        preflight.migrationPlan().items().stream()
            .filter(item -> "pub-proxy".equals(item.name()))
            .findFirst()
            .orElseThrow()
            .status());
    NexusMigrationPlan proxyBackupPlan = new MigrationPlanBuilder().build(
        preflight.sourceProfile(),
        new MigrationPlanBuilder.MigrationScope(List.of("pub-proxy"), true, true));
    assertEquals(
        SupportStatus.FULL,
        proxyBackupPlan.items().stream()
            .filter(item -> "pub-proxy".equals(item.name()))
            .findFirst()
            .orElseThrow()
            .status());
    assertFalse(preflight.migrationPlan().manualActions().contains("repository:pub-hosted"));
  }

  @Test
  void swiftHostedContentRequiresVerifiedDatastoreProfile() {
    NexusApiMigrationService service = service(new FakeBlobStoreDao(), new FakeRepositoryDao());
    SourceProbe verified = new SourceProbe(
        "3.94.0-01", true, true, true, "text/plain", "ok",
        "DATASTORE_H2", "H2", "jdbc:h2:file:/nexus-data/db/nexus",
        datastoreSchema(Map.of("swift", true)), List.of());
    SourceProbe unknownModel = new SourceProbe(
        "3.94.0-01", true, true, true, "text/plain", "ok",
        "DATASTORE_H2", "H2", "jdbc:h2:file:/nexus-data/db/nexus",
        datastoreSchema("swift", false), List.of());
    List<RepositoryDocument> repositories = List.of(
        repository("swift-hosted", "swift", "hosted", Map.of("storage", storage("default"))),
        repository("swift-proxy", "swift", "proxy", Map.of(
            "storage", storage("default"),
            "proxy", Map.of("remoteUrl", "https://github.com/"))),
        repository("swift-group", "swift", "group", Map.of(
            "storage", storage("default"),
            "group", Map.of("memberNames", List.of("swift-hosted", "swift-proxy")))));

    NexusMigrationPreflight full = service.preflight(new NexusInventory(
        List.of(Map.of("name", "default", "type", "File")), repositories,
        NexusSecurityExport.empty(), List.of(), verified),
        new NexusMigrationTargetBlobStore("default", "s3", null, null, null, "", Map.of()), null);
    NexusMigrationPreflight manual = service.preflight(new NexusInventory(
        List.of(Map.of("name", "default", "type", "File")), repositories,
        NexusSecurityExport.empty(), List.of(), unknownModel),
        new NexusMigrationTargetBlobStore("default", "s3", null, null, null, "", Map.of()), null);

    assertEquals(3, full.supportedRepositories());
    assertTrue(
        full.sourceProfile().formatCapabilities().get("swift").contentMigration(),
        () -> String.valueOf(full.sourceProfile().formatCapabilities().get("swift")));
    assertEquals(SupportStatus.FULL, status(full, "swift-hosted"));
    assertEquals(SupportStatus.CONFIG_ONLY, status(full, "swift-proxy"));
    assertEquals(SupportStatus.CONFIG_ONLY, status(full, "swift-group"));
    assertEquals(SupportStatus.NEEDS_MANUAL_ACTION, status(manual, "swift-hosted"));
    assertTrue(manual.migrationPlan().manualActions().contains("repository:swift-hosted"));
  }

  @Test
  void migratesSupportedRepositoriesAndKeepsSourceGroupMembers() {
    FakeBlobStoreDao blobStores = new FakeBlobStoreDao();
    FakeRepositoryDao repositories = new FakeRepositoryDao();
    NexusApiMigrationService service = service(blobStores, repositories);

    ConfigMigrationCounts counts = service.migrateConfig(new NexusInventory(
        List.of(Map.of("name", "default")),
        List.of(
            repository("maven-releases", "maven2", "hosted", Map.of(
                "storage", storage("default"),
                "maven", Map.of("versionPolicy", "release", "layoutPolicy", "strict"))),
            repository("npm-hosted", "npm", "hosted", Map.of("storage", storage("default"))),
            repository("maven-central", "maven2", "proxy", Map.of(
                "storage", storage("default"),
                "proxy", Map.of("remoteUrl", "https://repo1.maven.org/maven2/"))),
            repository("maven-public", "maven2", "group", Map.of(
                "storage", storage("default"),
                "group", Map.of("memberNames", List.of("maven-releases", "maven-central"))))),
        NexusSecurityExport.empty(),
        List.of()), request("https://old-nexus.example/nexus/"));

    RepositoryRecord mavenHosted = repositories.required("maven-releases");
    assertEquals(4, counts.repositories());
    assertEquals(0, counts.unsupportedRepositories());
    assertEquals(1, counts.proxyRepositories());
    assertEquals(1, counts.groupRepositories());
    assertEquals(RepositoryFormat.MAVEN2, mavenHosted.format());
    assertEquals(RepositoryType.HOSTED, mavenHosted.type());
    assertEquals("maven2-hosted", mavenHosted.recipeName());
    assertEquals("RELEASE", mavenHosted.versionPolicy());
    assertEquals("STRICT", mavenHosted.layoutPolicy());
    assertFalse(repositories.findByName("maven-releases-source-proxy").isPresent());
    assertFalse(repositories.findByName("npm-hosted-source-proxy").isPresent());
    assertEquals(
        List.of("maven-releases", "maven-central"),
        repositories.memberNames("maven-public"));
  }

  @Test
  void migratesPubRepositoryConfigurationAndDefaultsProxyRemote() {
    FakeBlobStoreDao blobStores = new FakeBlobStoreDao();
    FakeRepositoryDao repositories = new FakeRepositoryDao();
    NexusApiMigrationService service = service(blobStores, repositories);

    ConfigMigrationCounts counts = service.migrateConfig(new NexusInventory(
        List.of(Map.of("name", "default")),
        List.of(
            repository("pub-hosted", "pub", "hosted", Map.of(
                "storage", Map.of(
                    "blobStoreName", "default",
                    "strictContentTypeValidation", true,
                    "writePolicy", "allow"))),
            repository("pub-proxy", "pub", "proxy", Map.of("storage", storage("default"))),
            repository("pub-group", "pub", "group", Map.of(
                "storage", storage("default"),
                "group", Map.of("memberNames", List.of("pub-hosted", "pub-proxy"))))),
        NexusSecurityExport.empty(),
        List.of()), request("https://old-nexus.example"));

    RepositoryRecord hosted = repositories.required("pub-hosted");
    RepositoryRecord proxy = repositories.required("pub-proxy");
    assertEquals(3, counts.repositories());
    assertEquals(1, counts.proxyRepositories());
    assertEquals(1, counts.groupRepositories());
    assertEquals(RepositoryFormat.PUB, hosted.format());
    assertEquals(RepositoryType.HOSTED, hosted.type());
    assertEquals("pub-hosted", hosted.recipeName());
    assertEquals("ALLOW", hosted.writePolicy());
    assertEquals(RepositoryType.PROXY, proxy.type());
    assertEquals("pub-proxy", proxy.recipeName());
    assertEquals("https://pub.dev/", proxy.proxyRemoteUrl());
    assertEquals("https://pub.dev/", ((Map<?, ?>) proxy.attributes().get("proxy")).get("remoteUrl"));
    assertEquals(List.of("pub-hosted", "pub-proxy"), repositories.memberNames("pub-group"));
  }

  @Test
  void migratesSwiftDefinitionsWithCanonicalGithubRemoteAndOrderedMembers() {
    FakeBlobStoreDao blobStores = new FakeBlobStoreDao();
    FakeRepositoryDao repositories = new FakeRepositoryDao();
    NexusApiMigrationService service = service(blobStores, repositories);
    NexusInventory inventory = new NexusInventory(
        List.of(Map.of("name", "default")),
        List.of(
            repository("swift-hosted", "swift", "hosted", Map.of("storage", storage("default"))),
            repository("swift-proxy", "swift", "proxy", Map.of(
                "storage", storage("default"),
                "proxy", Map.of("remoteUrl", "https://GITHUB.com:443"))),
            repository("swift-group", "swift", "group", Map.of(
                "storage", storage("default"),
                "group", Map.of("memberNames", List.of("swift-proxy", "swift-hosted"))))),
        NexusSecurityExport.empty(),
        List.of());

    ConfigMigrationCounts counts = service.migrateConfig(inventory, request("https://old-nexus.example"));

    assertEquals(3, counts.repositories());
    assertEquals(RepositoryFormat.SWIFT, repositories.required("swift-hosted").format());
    assertEquals("swift-hosted", repositories.required("swift-hosted").recipeName());
    assertEquals("https://github.com/", repositories.required("swift-proxy").proxyRemoteUrl());
    assertEquals(List.of("swift-proxy", "swift-hosted"), repositories.memberNames("swift-group"));
  }

  @Test
  void migratesCondaDefinitionsWithChannelRemoteAndOrderedMembers() {
    FakeBlobStoreDao blobStores = new FakeBlobStoreDao();
    FakeRepositoryDao repositories = new FakeRepositoryDao();
    NexusApiMigrationService service = service(blobStores, repositories);
    NexusInventory inventory = new NexusInventory(
        List.of(Map.of("name", "default")),
        List.of(
            repository("conda-hosted", "conda", "hosted", Map.of(
                "storage", Map.of(
                    "blobStoreName", "default",
                    "writePolicy", "allow_once"))),
            repository("conda-proxy", "conda", "proxy", Map.of(
                "storage", storage("default"),
                "proxy", Map.of("remoteUrl", "https://repo.anaconda.com/pkgs/main"))),
            repository("conda-group", "conda", "group", Map.of(
                "storage", storage("default"),
                "group", Map.of("memberNames", List.of("conda-hosted", "conda-proxy"))))),
        NexusSecurityExport.empty(),
        List.of());

    ConfigMigrationCounts counts = service.migrateConfig(
        inventory, request("https://old-nexus.example"));

    assertEquals(3, counts.repositories());
    assertEquals(RepositoryFormat.CONDA, repositories.required("conda-hosted").format());
    assertEquals("conda-hosted", repositories.required("conda-hosted").recipeName());
    assertEquals("ALLOW_ONCE", repositories.required("conda-hosted").writePolicy());
    assertEquals(
        "https://repo.anaconda.com/pkgs/main",
        repositories.required("conda-proxy").proxyRemoteUrl());
    assertEquals(
        List.of("conda-hosted", "conda-proxy"),
        repositories.memberNames("conda-group"));
  }

  @Test
  void migratesManualBlockSeparatelyFromAutomaticBlocking() {
    var repositories = new FakeRepositoryDao();
    var service = service(new FakeBlobStoreDao(), repositories);
    var inventory = new NexusInventory(List.of(Map.of("name", "default")),
        List.of(
            repository("maven-proxy", "maven2", "proxy", Map.of(
                "storage", storage("default"), "proxy", Map.of("remoteUrl", "https://repo.maven.apache.org/maven2/"),
                "httpClient", Map.of("blocked", true, "autoBlock", false))),
            repository("npm-proxy", "npm", "proxy", Map.of(
                "storage", storage("default"), "proxy", Map.of("remoteUrl", "https://registry.npmjs.org/"),
                "httpClient", Map.of("blocked", true, "autoBlock", false)))),
        NexusSecurityExport.empty(), List.of());
    assertEquals(2, service.migrateConfig(inventory, request("https://old-nexus.example")).repositories());
    for (String name : List.of("maven-proxy", "npm-proxy")) {
      var proxy = (Map<?, ?>) repositories.required(name).attributes().get("proxy");
      assertEquals(true, proxy.get("blockOutboundConnections"));
      assertEquals(false, proxy.get("autoBlock"));
    }
  }

  @Test
  void migratesRDefinitionsWithProxyCachePolicyAndOrderedMembers() {
    FakeBlobStoreDao blobStores = new FakeBlobStoreDao();
    FakeRepositoryDao repositories = new FakeRepositoryDao();
    NexusApiMigrationService service = service(blobStores, repositories);
    NexusInventory inventory = new NexusInventory(
        List.of(Map.of("name", "default")),
        List.of(
            repository("r-hosted", "r", "hosted", Map.of(
                "storage", Map.of(
                    "blobStoreName", "default",
                    "strictContentTypeValidation", true,
                    "writePolicy", "allow"))),
            repository("r-proxy", "r", "proxy", Map.of(
                "storage", storage("default"),
                "proxy", Map.of(
                    "remoteUrl", "https://cran.example.test/",
                    "contentMaxAge", 37,
                    "metadataMaxAge", 19),
                "negativeCache", Map.of("enabled", true, "timeToLive", 11),
                "httpClient", Map.of("autoBlock", false))),
            repository("r-group", "r", "group", Map.of(
                "storage", storage("default"),
                "group", Map.of("memberNames", List.of("r-hosted", "r-proxy"))))),
        NexusSecurityExport.empty(),
        List.of());

    ConfigMigrationCounts counts = service.migrateConfig(
        inventory, request("https://old-nexus.example"));

    assertEquals(3, counts.repositories());
    RepositoryRecord hosted = repositories.required("r-hosted");
    RepositoryRecord proxy = repositories.required("r-proxy");
    assertEquals(RepositoryFormat.R, hosted.format());
    assertEquals("r-hosted", hosted.recipeName());
    assertEquals("ALLOW", hosted.writePolicy());
    assertEquals("https://cran.example.test/", proxy.proxyRemoteUrl());
    Map<?, ?> proxyAttributes = (Map<?, ?>) proxy.attributes().get("proxy");
    assertEquals(37, proxyAttributes.get("contentMaxAgeMinutes"));
    assertEquals(19, proxyAttributes.get("metadataMaxAgeMinutes"));
    assertEquals(false, proxyAttributes.get("autoBlock"));
    assertEquals(
        Map.of("enabled", true, "timeToLive", 11),
        proxyAttributes.get("negativeCache"));
    assertEquals(List.of("r-hosted", "r-proxy"), repositories.memberNames("r-group"));
  }

  @Test
  void migratesSwiftProxyAuthenticationAndTtlsWithoutKeepingNestedSecrets() {
    FakeRepositoryDao repositories = new FakeRepositoryDao();
    NexusApiMigrationService service = service(new FakeBlobStoreDao(), repositories);
    NexusInventory inventory = new NexusInventory(
        List.of(Map.of("name", "default")),
        List.of(
            repository("swift-basic", "swift", "proxy", Map.of(
                "storage", storage("default"),
                "proxy", Map.of(
                    "remoteUrl", "https://github.com/",
                    "contentMaxAge", 17,
                    "metadataMaxAge", "23"),
                "httpClient", Map.of(
                    "autoBlock", false,
                    "authentication", Map.of(
                        "type", "username",
                        "username", "github-bot",
                        "password", "basic-secret")))),
            repository("swift-bearer", "swift", "proxy", Map.of(
                "storage", storage("default"),
                "proxy", Map.of("remoteUrl", "https://github.com/"),
                "httpClient", Map.of(
                    "autoBlock", true,
                    "authentication", Map.of(
                        "type", "bearerToken",
                        "token", "github-token"))))),
        NexusSecurityExport.empty(),
        List.of());

    service.migrateConfig(inventory, request("https://old-nexus.example"));

    RepositoryRecord basic = repositories.required("swift-basic");
    Map<?, ?> basicProxy = (Map<?, ?>) basic.attributes().get("proxy");
    assertEquals(17, basicProxy.get("contentMaxAgeMinutes"));
    assertEquals(23, basicProxy.get("metadataMaxAgeMinutes"));
    assertEquals(false, basicProxy.get("autoBlock"));
    assertEquals("github-bot", basicProxy.get("remoteUsername"));
    assertEquals("basic-secret", basicProxy.get("remotePassword"));
    assertFalse(basicProxy.containsKey("httpClient"));

    Map<?, ?> sourceRepository = (Map<?, ?>) basic.attributes().get("sourceRepository");
    Map<?, ?> sourceHttpClient = (Map<?, ?>) sourceRepository.get("httpClient");
    Map<?, ?> sourceAuthentication = (Map<?, ?>) sourceHttpClient.get("authentication");
    assertEquals("github-bot", sourceAuthentication.get("username"));
    assertEquals("<redacted>", sourceAuthentication.get("password"));

    RepositoryRecord bearer = repositories.required("swift-bearer");
    Map<?, ?> bearerProxy = (Map<?, ?>) bearer.attributes().get("proxy");
    assertEquals(true, bearerProxy.get("autoBlock"));
    assertEquals("github-token", bearerProxy.get("remoteBearerToken"));
    assertFalse(bearerProxy.containsKey("httpClient"));
    Map<?, ?> bearerSource = (Map<?, ?>) bearer.attributes().get("sourceRepository");
    Map<?, ?> bearerHttpClient = (Map<?, ?>) bearerSource.get("httpClient");
    Map<?, ?> bearerAuthentication = (Map<?, ?>) bearerHttpClient.get("authentication");
    assertEquals("<redacted>", bearerAuthentication.get("token"));
  }

  @Test
  void reportsMissingOrMaskedProxyCredentialsAndMigratesAffectedRepositoriesOffline() {
    FakeBlobStoreDao blobStores = new FakeBlobStoreDao();
    FakeRepositoryDao repositories = new FakeRepositoryDao();
    FakeMigrationJobDao migrationJobs = new FakeMigrationJobDao();
    NexusApiMigrationService service = new NexusApiMigrationService(
        new ObjectMapper(),
        blobStores.asDao(),
        repositories.asDao(),
        null,
        migrationJobs,
        noopSecurityWriter());
    NexusInventory inventory = new NexusInventory(
        List.of(Map.of("name", "default")),
        List.of(
            repository("swift-masked", "swift", "proxy", Map.of(
                "storage", storage("default"),
                "proxy", Map.of("remoteUrl", "https://github.com/"),
                "httpClient", Map.of("authentication", Map.of(
                    "type", "username",
                    "username", "github-bot",
                    "password", "********")))),
            repository("swift-missing", "swift", "proxy", Map.of(
                "storage", storage("default"),
                "proxy", Map.of("remoteUrl", "https://github.com/"),
                "httpClient", Map.of("authentication", Map.of(
                    "type", "bearerToken"))))),
        NexusSecurityExport.empty(),
        List.of());

    NexusMigrationPreflight preflight = service.preflight(
        inventory,
        request("https://old-nexus.example").targetBlobStore());
    NexusApiMigrationService.NexusMigrationResult result = service.migrate(
        inventory,
        request("https://old-nexus.example"));

    assertEquals(SupportStatus.NEEDS_MANUAL_ACTION, status(preflight, "swift-masked"));
    assertEquals(SupportStatus.NEEDS_MANUAL_ACTION, status(preflight, "swift-missing"));
    assertTrue(preflight.migrationPlan().manualActions().contains("repository:swift-masked"));
    assertTrue(preflight.migrationPlan().manualActions().contains("repository:swift-missing"));
    assertEquals(
        List.of("masked_proxy_credential_secret", "missing_proxy_credential_secret"),
        preflight.proxyRemoteRisks().stream()
            .map(NexusApiMigrationService.ProxyRemoteRisk::status)
            .toList());
    assertEquals("finished_with_manual_actions", result.status());
    assertTrue(result.validation().manualActions().contains("repository/proxy credentials"));
    assertEquals("finished_with_manual_actions", migrationJobs.status);
    assertFalse(repositories.required("swift-masked").online());
    assertFalse(repositories.required("swift-missing").online());
    Map<?, ?> maskedProxy = (Map<?, ?>) repositories.required("swift-masked").attributes().get("proxy");
    Map<?, ?> missingProxy = (Map<?, ?>) repositories.required("swift-missing").attributes().get("proxy");
    assertEquals("github-bot", maskedProxy.get("remoteUsername"));
    assertFalse(maskedProxy.containsKey("remotePassword"));
    assertFalse(missingProxy.containsKey("remoteBearerToken"));
  }

  @Test
  void aptHostedWildcardSurvivesMigrationOfflineWithAnActionableWarning() {
    var repositories = new FakeRepositoryDao();
    var service = service(new FakeBlobStoreDao(), repositories);
    var inventory = new NexusInventory(List.of(Map.of("name", "default")),
        List.of(repository("legacy", "apt", "hosted", Map.of(
            "storage", storage("default"), "apt", Map.of("distribution", "*")))),
        NexusSecurityExport.empty(), List.of());
    var request = request("https://old-nexus.example");

    var preflight = service.preflight(inventory, request.targetBlobStore());
    assertTrue(preflight.warnings().stream().anyMatch(warning ->
        warning.contains("legacy") && warning.contains("named distribution")));
    service.migrateConfig(inventory, request);

    var migrated = repositories.required("legacy");
    assertFalse(migrated.online());
    var apt = (Map<?, ?>) migrated.attributes().get("apt");
    assertEquals("*", apt.get("distribution"));
    assertEquals(true, apt.get("enforceDistribution"));
  }

  @Test
  void aptProxyWildcardDoesNotImplyEnforcementWhenTheSourceOmitsTheFlag() {
    var repositories = new FakeRepositoryDao();
    var service = service(new FakeBlobStoreDao(), repositories);
    var proxy = Map.of("remoteUrl", "https://deb.example.invalid/");
    var inventory = new NexusInventory(List.of(Map.of("name", "default")),
        List.of(
            repository("multi", "apt", "proxy", Map.of(
                "storage", storage("default"), "proxy", proxy,
                "attributes", Map.of("apt", Map.of("distribution", "*")))),
            repository("enforced", "apt", "proxy", Map.of(
                "storage", storage("default"), "proxy", proxy,
                "apt", Map.of("distribution", "*", "enforceDistribution", true))),
            repository("single", "apt", "proxy", Map.of(
                "storage", storage("default"), "proxy", proxy,
                "apt", Map.of("distribution", "stable")))),
        NexusSecurityExport.empty(), List.of());

    service.migrateConfig(inventory, request("https://old-nexus.example"));

    var multi = (Map<?, ?>) repositories.required("multi").attributes().get("apt");
    assertEquals("*", multi.get("distribution"));
    assertEquals(false, multi.get("enforceDistribution"));
    for (String name : List.of("enforced", "single")) {
      var apt = (Map<?, ?>) repositories.required(name).attributes().get("apt");
      assertEquals(true, apt.get("enforceDistribution"));
    }
  }

  @Test
  void requiresExplicitAptSigningKeyImportAndKeepsAffectedRepositoriesOffline() {
    FakeBlobStoreDao blobStores = new FakeBlobStoreDao();
    FakeRepositoryDao repositories = new FakeRepositoryDao();
    FakeMigrationJobDao migrationJobs = new FakeMigrationJobDao();
    NexusApiMigrationService service = new NexusApiMigrationService(
        new ObjectMapper(),
        blobStores.asDao(),
        repositories.asDao(),
        null,
        migrationJobs,
        noopSecurityWriter());
    String privateKey = "-----BEGIN PGP PRIVATE KEY BLOCK-----\nfixture\n"
        + "-----END PGP PRIVATE KEY BLOCK-----";
    NexusInventory inventory = new NexusInventory(
        List.of(Map.of("name", "default")),
        List.of(
            repository("apt-hosted", "apt", "hosted", Map.of(
                "storage", storage("default"),
                "apt", Map.of("distribution", "stable"),
                "aptSigning", Map.of("keypair", privateKey))),
            repository("apt-resign", "apt", "proxy", Map.of(
                "storage", storage("default"),
                "apt", Map.of("distribution", "stable", "flat", false),
                "aptSigning", Map.of("keypair", privateKey),
                "proxy", Map.of("remoteUrl", "https://deb.example.invalid/"),
                "httpClient", Map.of("authentication", Map.of(
                    "type", "username", "username", "mirror", "password", "********")))),
            repository("apt-passthrough", "apt", "proxy", Map.of(
                "storage", storage("default"),
                "apt", Map.of("distribution", "stable", "flat", false),
                "proxy", Map.of("remoteUrl", "https://deb.example.invalid/")))),
        NexusSecurityExport.empty(),
        List.of());

    NexusMigrationPreflight preflight = service.preflight(
        inventory,
        request("https://old-nexus.example").targetBlobStore());
    NexusApiMigrationService.NexusMigrationResult result = service.migrate(
        inventory,
        request("https://old-nexus.example"));

    assertEquals(SupportStatus.NEEDS_MANUAL_ACTION, status(preflight, "apt-hosted"));
    assertEquals(SupportStatus.NEEDS_MANUAL_ACTION, status(preflight, "apt-resign"));
    assertTrue(preflight.migrationPlan().manualActions().contains("repository:apt-hosted"));
    assertTrue(preflight.migrationPlan().manualActions().contains("repository:apt-resign"));
    assertTrue(preflight.warnings().stream().anyMatch(warning ->
        warning.contains("Proxy repository apt-resign requires manual upstream credential")));
    assertTrue(preflight.warnings().stream().anyMatch(warning ->
        warning.contains("APT repository apt-resign requires manual signing-key import")));
    assertFalse(preflight.repositoriesToMigrate().stream()
        .filter(repository -> repository.name().equals("apt-hosted")
            || repository.name().equals("apt-resign"))
        .anyMatch(NexusApiMigrationService.RepositoryMigrationPlan::online));
    assertTrue(preflight.repositoriesToMigrate().stream()
        .filter(repository -> repository.name().equals("apt-passthrough"))
        .allMatch(NexusApiMigrationService.RepositoryMigrationPlan::online));
    assertEquals("finished_with_manual_actions", result.status());
    assertTrue(result.validation().manualActions().contains("repository/APT signing keys"));
    assertTrue(result.validation().manualActions().contains("repository/proxy credentials"));
    assertFalse(repositories.required("apt-hosted").online());
    assertFalse(repositories.required("apt-resign").online());
    assertTrue(repositories.required("apt-passthrough").online());
    assertEquals("RESIGN", ((Map<?, ?>) repositories.required("apt-hosted")
        .attributes().get("apt")).get("metadataMode"));
    assertEquals("RESIGN", ((Map<?, ?>) repositories.required("apt-resign")
        .attributes().get("apt")).get("metadataMode"));
    assertEquals("PASSTHROUGH", ((Map<?, ?>) repositories.required("apt-passthrough")
        .attributes().get("apt")).get("metadataMode"));
    Map<?, ?> source = (Map<?, ?>) repositories.required("apt-hosted")
        .attributes().get("sourceRepository");
    assertEquals("<redacted>", ((Map<?, ?>) source.get("aptSigning")).get("keypair"));
  }

  @Test
  void requiresExplicitAlpineRsaKeyImportAndKeepsLocalSignersOffline() {
    FakeBlobStoreDao blobStores = new FakeBlobStoreDao();
    FakeRepositoryDao repositories = new FakeRepositoryDao();
    FakeMigrationJobDao migrationJobs = new FakeMigrationJobDao();
    NexusApiMigrationService service = new NexusApiMigrationService(
        new ObjectMapper(),
        blobStores.asDao(),
        repositories.asDao(),
        null,
        migrationJobs,
        noopSecurityWriter());
    String privateKey = "-----BEGIN PRIVATE KEY-----\nfixture\n-----END PRIVATE KEY-----";
    NexusInventory inventory = new NexusInventory(
        List.of(Map.of("name", "default")),
        List.of(
            repository("alpine-hosted", "alpine", "hosted", Map.of(
                "storage", storage("default"),
                "alpine", Map.of(
                    "distributions", List.of("v3.23"),
                    "channels", List.of("main"),
                    "architectures", List.of("x86_64")),
                "alpineSigning", Map.of(
                    "keypair", privateKey, "keyFilename", "source.rsa.pub"))),
            repository("alpine-resign", "alpine", "proxy", Map.of(
                "storage", storage("default"),
                "alpineSigning", Map.of("keypair", privateKey),
                "proxy", Map.of("remoteUrl", "https://apk.example.invalid/alpine/"))),
            repository("alpine-passthrough", "alpine", "proxy", Map.of(
                "storage", storage("default"),
                "proxy", Map.of("remoteUrl", "https://apk.example.invalid/alpine/"))),
            repository("alpine-group", "alpine", "group", Map.of(
                "storage", storage("default"),
                "alpineSigning", Map.of("keypair", privateKey),
                "group", Map.of("memberNames", List.of("alpine-hosted"))))),
        NexusSecurityExport.empty(),
        List.of());

    NexusMigrationPreflight preflight = service.preflight(
        inventory,
        request("https://old-nexus.example").targetBlobStore());
    NexusApiMigrationService.NexusMigrationResult result = service.migrate(
        inventory,
        request("https://old-nexus.example"));

    for (String name : List.of("alpine-hosted", "alpine-resign", "alpine-group")) {
      assertEquals(SupportStatus.NEEDS_MANUAL_ACTION, status(preflight, name));
      assertTrue(preflight.migrationPlan().manualActions().contains("repository:" + name));
      assertFalse(repositories.required(name).online());
    }
    assertTrue(repositories.required("alpine-passthrough").online());
    assertEquals("finished_with_manual_actions", result.status());
    assertTrue(result.validation().manualActions().contains("repository/Alpine signing keys"));
    assertEquals("RESIGN", ((Map<?, ?>) repositories.required("alpine-hosted")
        .attributes().get("alpine")).get("metadataMode"));
    assertEquals("RESIGN", ((Map<?, ?>) repositories.required("alpine-resign")
        .attributes().get("alpine")).get("metadataMode"));
    assertEquals("PASSTHROUGH", ((Map<?, ?>) repositories.required("alpine-passthrough")
        .attributes().get("alpine")).get("metadataMode"));
    Map<?, ?> migrated = (Map<?, ?>) repositories.required("alpine-hosted")
        .attributes().get("alpine");
    assertEquals(List.of("v3.23"), migrated.get("distributions"));
    assertEquals("source.rsa.pub", migrated.get("keyFilename"));
    assertEquals(true, migrated.get("verifyUpstreamSignatures"));
    Map<?, ?> source = (Map<?, ?>) repositories.required("alpine-hosted")
        .attributes().get("sourceRepository");
    assertEquals("<redacted>", ((Map<?, ?>) source.get("alpineSigning")).get("keypair"));
  }

  @Test
  void rollsBackRepositoryAndGroupDefinitionWritesButKeepsFailedJobSummary() {
    FakeBlobStoreDao blobStores = new FakeBlobStoreDao();
    FakeRepositoryDao repositories = new FakeRepositoryDao();
    repositories.failGroupReplacement = true;
    FakeMigrationJobDao migrationJobs = new FakeMigrationJobDao();
    SnapshotTransactionManager transactions = new SnapshotTransactionManager(blobStores, repositories);
    NexusApiMigrationService service = new NexusApiMigrationService(
        new ObjectMapper(),
        blobStores.asDao(),
        repositories.asDao(),
        null,
        migrationJobs,
        null,
        null,
        transactions);
    NexusInventory inventory = new NexusInventory(
        List.of(Map.of("name", "default")),
        List.of(
            repository("swift-hosted", "swift", "hosted", Map.of("storage", storage("default"))),
            repository("swift-group", "swift", "group", Map.of(
                "storage", storage("default"),
                "group", Map.of("memberNames", List.of("swift-hosted"))))),
        NexusSecurityExport.empty(),
        List.of());

    IllegalStateException thrown = assertThrows(
        IllegalStateException.class,
        () -> service.migrate(inventory, request("https://old-nexus.example")));

    assertEquals("simulated group member insert failure", thrown.getMessage());
    assertTrue(blobStores.records.isEmpty());
    assertTrue(repositories.records.isEmpty());
    assertTrue(repositories.members.isEmpty());
    assertEquals("failed", migrationJobs.status);
    assertEquals("failed", migrationJobs.summary.get("status"));
    assertEquals("simulated group member insert failure", migrationJobs.summary.get("error"));
    assertEquals(
        List.of(
            TransactionDefinition.PROPAGATION_REQUIRES_NEW,
            TransactionDefinition.PROPAGATION_REQUIRED,
            TransactionDefinition.PROPAGATION_REQUIRES_NEW),
        transactions.propagations);
  }

  @Test
  void skipsNonGithubSwiftProxyAsManualActionWithoutAbortingMigration() {
    FakeRepositoryDao repositories = new FakeRepositoryDao();
    FakeMigrationJobDao migrationJobs = new FakeMigrationJobDao();
    NexusApiMigrationService service = new NexusApiMigrationService(
        new ObjectMapper(),
        new FakeBlobStoreDao().asDao(),
        repositories.asDao(),
        null,
        migrationJobs,
        noopSecurityWriter());
    NexusInventory inventory = new NexusInventory(
        List.of(Map.of("name", "default")),
        List.of(
            repository("swift-hosted", "swift", "hosted", Map.of(
                "storage", storage("default"))),
            repository("swift-proxy", "swift", "proxy", Map.of(
                "storage", storage("default"),
                "proxy", Map.of("remoteUrl", "https://gitlab.com/"))),
            repository("swift-group", "swift", "group", Map.of(
                "storage", storage("default"),
                "group", Map.of("memberNames", List.of("swift-proxy", "swift-hosted"))))),
        NexusSecurityExport.empty(),
        List.of());

    NexusMigrationPreflight preflight = service.preflight(
        inventory,
        request("https://old-nexus.example").targetBlobStore());
    NexusApiMigrationService.NexusMigrationResult result = service.migrate(
        inventory,
        request("https://old-nexus.example"));

    assertEquals(2, preflight.supportedRepositories());
    assertEquals(1, preflight.unsupportedRepositories());
    assertEquals("unsupported_swift_remote", preflight.unsupported().getFirst().reason());
    assertEquals("unsupported_swift_remote", preflight.proxyRemoteRisks().getFirst().status());
    assertFalse(preflight.repositoriesToMigrate().stream()
        .anyMatch(repository -> "swift-proxy".equals(repository.name())));
    assertEquals(List.of("swift-hosted"), preflight.groupRepositories().getFirst().members());
    assertEquals(SupportStatus.NEEDS_MANUAL_ACTION, status(preflight, "swift-proxy"));
    assertTrue(preflight.migrationPlan().manualActions().contains("repository:swift-proxy"));
    assertEquals("finished_with_manual_actions", result.status());
    assertEquals("finished_with_manual_actions", migrationJobs.status);
    assertTrue(repositories.findByName("swift-proxy").isEmpty());
    assertEquals(List.of("swift-hosted"), repositories.memberNames("swift-group"));
  }

  @Test
  void migratesGoHostedRepositoryAndKeepsItInGroup() {
    FakeBlobStoreDao blobStores = new FakeBlobStoreDao();
    FakeRepositoryDao repositories = new FakeRepositoryDao();
    NexusApiMigrationService service = service(blobStores, repositories);

    ConfigMigrationCounts counts = service.migrateConfig(new NexusInventory(
        List.of(Map.of("name", "default")),
        List.of(
            repository("go-hosted", "go", "hosted", Map.of("storage", storage("default"))),
            repository("go-public", "go", "group", Map.of(
                "storage", storage("default"),
                "group", Map.of("memberNames", List.of("go-hosted"))))),
        NexusSecurityExport.empty(),
        List.of()), request("https://old-nexus.example"));

    assertEquals(0, counts.unsupportedRepositories());
    assertEquals(2, counts.repositories());
    assertEquals(1, counts.groupRepositories());
    assertTrue(repositories.findByName("go-hosted").isPresent());
    assertTrue(repositories.findByName("go-public").isPresent());
    assertFalse(repositories.findByName("go-hosted-source-proxy").isPresent());
    assertEquals(List.of("go-hosted"), repositories.memberNames("go-public"));
  }

  @Test
  void migratesDockerConnectorPortFromSourceHttpPort() {
    FakeBlobStoreDao blobStores = new FakeBlobStoreDao();
    FakeRepositoryDao repositories = new FakeRepositoryDao();
    NexusApiMigrationService service = service(blobStores, repositories);

    ConfigMigrationCounts counts = service.migrateConfig(new NexusInventory(
        List.of(Map.of("name", "default")),
        List.of(repository("docker-hosted", "docker", "hosted", Map.of(
            "storage", storage("default"),
            "docker", Map.of("httpPort", 18183, "forceBasicAuth", true)))),
        NexusSecurityExport.empty(),
        List.of()), request("https://old-nexus.example"));

    RepositoryRecord record = repositories.required("docker-hosted");
    assertEquals(1, counts.repositories());
    assertEquals("docker-hosted", record.recipeName());
    assertEquals(
        Map.of("connectorEnabled", true, "connectorPort", 18183),
        record.attributes().get("docker"));
  }

  @Test
  void importsTerraformSigningKeyAndRedactsSourceSecrets() throws Exception {
    EncryptionSecrets.configure("terraform-migration-test-secret", null);
    FakeBlobStoreDao blobStores = new FakeBlobStoreDao();
    FakeRepositoryDao repositories = new FakeRepositoryDao();
    FakeTerraformRegistryDao terraformRegistry = new FakeTerraformRegistryDao();
    NexusApiMigrationService service = new NexusApiMigrationService(
        new ObjectMapper(), blobStores.asDao(), repositories.asDao(), null, null, null,
        terraformRegistry.asDao());
    String passphrase = "source-key-passphrase";
    String privateKey = signingKey(passphrase);
    Provider previousProvider = Security.getProvider(BouncyCastleProvider.PROVIDER_NAME);
    Security.removeProvider(BouncyCastleProvider.PROVIDER_NAME);
    NexusInventory inventory = new NexusInventory(
        List.of(Map.of("name", "default")),
        List.of(repository("terraform-hosted", "terraform", "hosted", Map.of(
            "storage", storage("default"),
            "terraformSigning", Map.of("keypair", privateKey, "passphrase", passphrase)))),
        NexusSecurityExport.empty(),
        List.of());

    try {
      service.migrateConfig(inventory, request("https://old-nexus.example"));
      assertNotNull(Security.getProvider(BouncyCastleProvider.PROVIDER_NAME));
      RepositoryRecord repository = repositories.required("terraform-hosted");
      TerraformRegistryDao.SigningKey imported = terraformRegistry.key;
      assertNotNull(imported);
      assertEquals(repository.id().longValue(), imported.repositoryId());
      assertTrue(imported.publicKey().contains("BEGIN PGP PUBLIC KEY BLOCK"));
      TerraformSigningKeyMaterial.Material keyMaterial = TerraformSigningKeyMaterial.decode(
          new SecretCipher(EncryptionSecrets.credentialSecret()).decrypt(imported.encryptedPrivateKey()));
      assertEquals(privateKey.strip(), keyMaterial.privateKeyArmor().strip());
      assertEquals(passphrase, keyMaterial.passphrase());
      @SuppressWarnings("unchecked")
      Map<String, Object> source = (Map<String, Object>) repository.attributes().get("sourceRepository");
      @SuppressWarnings("unchecked")
      Map<String, Object> signing = (Map<String, Object>) source.get("terraformSigning");
      assertEquals("<redacted>", signing.get("keypair"));
      assertEquals("<redacted>", signing.get("passphrase"));

      service.migrateConfig(inventory, request("https://old-nexus.example"));
      assertEquals(1, terraformRegistry.inserts);
    } finally {
      Security.removeProvider(BouncyCastleProvider.PROVIDER_NAME);
      if (previousProvider != null) Security.addProvider(previousProvider);
    }
  }

  private static NexusApiMigrationService service(
      FakeBlobStoreDao blobStores,
      FakeRepositoryDao repositories) {
    return new NexusApiMigrationService(
        new ObjectMapper(),
        blobStores.asDao(),
        repositories.asDao(),
        null,
        null,
        null);
  }

  private static NexusSecurityMigrationWriter noopSecurityWriter() {
    return (NexusSecurityMigrationWriter) Proxy.newProxyInstance(
        NexusSecurityMigrationWriter.class.getClassLoader(),
        new Class<?>[] {NexusSecurityMigrationWriter.class},
        (proxy, method, args) -> null);
  }

  private static SupportStatus status(NexusMigrationPreflight preflight, String repositoryName) {
    return preflight.migrationPlan().items().stream()
        .filter(item -> repositoryName.equals(item.name()))
        .findFirst()
        .orElseThrow()
        .status();
  }

  private static String signingKey(String passphrase) throws Exception {
    Provider provider = new BouncyCastleProvider();
    KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA", provider);
    generator.initialize(2048);
    PGPKeyPair pair = new JcaPGPKeyPair(PGPPublicKey.RSA_SIGN, generator.generateKeyPair(), new Date());
    PGPDigestCalculator sha1 = new JcaPGPDigestCalculatorProviderBuilder()
        .setProvider(provider).build().get(HashAlgorithmTags.SHA1);
    PGPSignatureSubpacketGenerator certification = new PGPSignatureSubpacketGenerator();
    certification.setKeyFlags(false, KeyFlags.CERTIFY_OTHER | KeyFlags.SIGN_DATA);
    PGPKeyRingGenerator rings = new PGPKeyRingGenerator(
        PGPSignature.POSITIVE_CERTIFICATION,
        pair,
        "Terraform migration test <terraform-migration@kkrepo.test>",
        sha1,
        certification.generate(),
        null,
        new JcaPGPContentSignerBuilder(pair.getPublicKey().getAlgorithm(), HashAlgorithmTags.SHA256)
            .setProvider(provider),
        new JcePBESecretKeyEncryptorBuilder(SymmetricKeyAlgorithmTags.CAST5, sha1)
            .setProvider(provider).build(passphrase.toCharArray()));
    ByteArrayOutputStream armored = new ByteArrayOutputStream();
    try (ArmoredOutputStream output = new ArmoredOutputStream(armored)) {
      rings.generateSecretKeyRing().encode(output);
    }
    return armored.toString(StandardCharsets.UTF_8);
  }

  private static NexusMigrationRequest request(String sourceBaseUrl) {
    return new NexusMigrationRequest(
        sourceBaseUrl,
        "admin",
        "secret",
        "3.29.2-02",
        false,
        new NexusMigrationTargetBlobStore("default", "s3", null, null, null, "", Map.of()));
  }

  private static RepositoryDocument repository(
      String name,
      String format,
      String type,
      Map<String, Object> detail) {
    LinkedHashMap<String, Object> source = new LinkedHashMap<>();
    source.put("name", name);
    source.put("format", format);
    source.put("type", type);
    source.put("online", true);
    source.putAll(detail);
    return new RepositoryDocument(
        Map.of("name", name, "format", format, "type", type),
        source);
  }

  private static Map<String, Object> storage(String blobStoreName) {
    return Map.of(
        "blobStoreName", blobStoreName,
        "strictContentTypeValidation", true,
        "writePolicy", "allow_once");
  }

  private static Map<String, Object> datastoreSchema(String format, boolean complete) {
    return datastoreSchema(Map.of(format, complete));
  }

  private static Map<String, Object> datastoreSchema(Map<String, Boolean> formats) {
    Map<String, Object> models = new LinkedHashMap<>();
    formats.forEach((format, complete) -> {
      String prefix = "maven2".equals(format) ? "MAVEN2" : format.toUpperCase(java.util.Locale.ROOT);
      models.put(format, Map.of(
          "prefix", prefix,
          "tablesPresent", true,
          "requiredColumnsPresent", complete,
          "tables", Map.of(
              "contentRepository", prefix + "_CONTENT_REPOSITORY",
              "asset", prefix + "_ASSET",
              "assetBlob", prefix + "_ASSET_BLOB",
              "component", prefix + "_COMPONENT"),
          "columns", Map.of(),
          "formatShape", "swift".equals(format) && complete
              ? Map.of(
                  "archiveAssetPath", true,
                  "manifestShape", true,
                  "swiftAssetAttributes", true,
                  "signatureAttributes", true,
                  "sha256Checksum", true)
              : Map.of()));
    });
    return Map.of(
        "columns", List.of("ID", "NAME", "RECIPE_NAME", "ATTRIBUTES"),
        "datastoreContentModels", models);
  }

  private static final class FakeBlobStoreDao {
    private final AtomicLong ids = new AtomicLong(100);
    private final Map<String, BlobStoreRecord> records = new LinkedHashMap<>();

    public BlobStoreRecord upsertByName(BlobStoreRecord record) {
      Long id = Optional.ofNullable(records.get(record.name()))
          .map(BlobStoreRecord::id)
          .orElseGet(ids::incrementAndGet);
      BlobStoreRecord stored = new BlobStoreRecord(
          id,
          record.name(),
          record.type(),
          record.endpoint(),
          record.region(),
          record.bucket(),
          record.prefix(),
          record.attributes());
      records.put(stored.name(), stored);
      return stored;
    }

    public Optional<BlobStoreRecord> findByName(String name) {
      return Optional.ofNullable(records.get(name));
    }

    private Map<String, BlobStoreRecord> snapshot() {
      return new LinkedHashMap<>(records);
    }

    private void restore(Map<String, BlobStoreRecord> snapshot) {
      records.clear();
      records.putAll(snapshot);
    }

    private BlobStoreDao asDao() {
      return (BlobStoreDao) Proxy.newProxyInstance(
          BlobStoreDao.class.getClassLoader(),
          new Class<?>[] {BlobStoreDao.class},
          (proxy, method, args) -> switch (method.getName()) {
            case "upsertByName" -> upsertByName((BlobStoreRecord) args[0]);
            case "findByName" -> findByName((String) args[0]);
            default -> throw new UnsupportedOperationException(method.getName());
          });
    }
  }

  private static final class FakeRepositoryDao {
    private final AtomicLong ids = new AtomicLong(200);
    private final Map<String, RepositoryRecord> records = new LinkedHashMap<>();
    private final Map<Long, List<Long>> members = new LinkedHashMap<>();
    private boolean failGroupReplacement;

    public RepositoryRecord upsertByName(RepositoryRecord record) {
      Long id = Optional.ofNullable(records.get(record.name()))
          .map(RepositoryRecord::id)
          .orElseGet(ids::incrementAndGet);
      RepositoryRecord stored = new RepositoryRecord(
          id,
          record.name(),
          record.format(),
          record.type(),
          record.recipeName(),
          record.online(),
          record.blobStoreId(),
          record.routingRuleId(),
          record.proxyRemoteUrl(),
          record.versionPolicy(),
          record.layoutPolicy(),
          record.writePolicy(),
          record.strictContentTypeValidation(),
          record.attributes());
      records.put(stored.name(), stored);
      return stored;
    }

    public Optional<RepositoryRecord> findByName(String name) {
      return Optional.ofNullable(records.get(name));
    }

    public void replaceMembers(long groupRepositoryId, List<Long> memberRepositoryIds) {
      if (failGroupReplacement) {
        members.put(
            groupRepositoryId,
            memberRepositoryIds.isEmpty() ? List.of() : List.of(memberRepositoryIds.getFirst()));
        throw new IllegalStateException("simulated group member insert failure");
      }
      members.put(groupRepositoryId, List.copyOf(memberRepositoryIds));
    }

    public List<RepositoryRecord> listMembers(long groupRepositoryId) {
      return members.getOrDefault(groupRepositoryId, List.of()).stream()
          .map(this::requiredById)
          .toList();
    }

    private RepositoryDao asDao() {
      return (RepositoryDao) Proxy.newProxyInstance(
          RepositoryDao.class.getClassLoader(),
          new Class<?>[] {RepositoryDao.class},
          (proxy, method, args) -> switch (method.getName()) {
            case "insert" -> {
              RepositoryRecord value = (RepositoryRecord) args[0];
              if (records.containsKey(value.name())) throw new IllegalStateException("Duplicate repository");
              yield upsertByName(value).id();
            }
            case "findById" -> Optional.ofNullable(requiredById((Long) args[0]));
            case "upsertByName" -> upsertByName((RepositoryRecord) args[0]);
            case "findByName", "lockByName" -> findByName((String) args[0]);
            case "replaceMembers" -> {
              @SuppressWarnings("unchecked")
              List<Long> memberIds = (List<Long>) args[1];
              replaceMembers((Long) args[0], memberIds);
              yield null;
            }
            case "listMembers" -> listMembers((Long) args[0]);
            case "findByNames" -> java.lang.reflect.InvocationHandler.invokeDefault(proxy, method, args);
            case "listAllGroupMembers" -> members.keySet().stream().collect(java.util.stream.Collectors.toMap(
                id -> id, id -> listMembers(id).stream().map(RepositoryRecord::name).toList()));
            default -> throw new UnsupportedOperationException(method.getName());
          });
    }

    private RepositoryRecord required(String name) {
      return findByName(name).orElseThrow();
    }

    private List<String> memberNames(String groupName) {
      return listMembers(required(groupName).id()).stream()
          .map(RepositoryRecord::name)
          .toList();
    }

    private RepositoryRecord requiredById(Long id) {
      return records.values().stream()
          .filter(record -> record.id().equals(id))
          .findFirst()
          .orElseThrow();
    }

    private RepositorySnapshot snapshot() {
      LinkedHashMap<Long, List<Long>> memberSnapshot = new LinkedHashMap<>();
      members.forEach((group, values) -> memberSnapshot.put(group, List.copyOf(values)));
      return new RepositorySnapshot(new LinkedHashMap<>(records), memberSnapshot);
    }

    private void restore(RepositorySnapshot snapshot) {
      records.clear();
      records.putAll(snapshot.records());
      members.clear();
      members.putAll(snapshot.members());
    }

    private record RepositorySnapshot(
        Map<String, RepositoryRecord> records,
        Map<Long, List<Long>> members) {
    }
  }

  private static final class FakeMigrationJobDao implements MigrationJobDao {
    private long id;
    private String status;
    private Map<String, Object> summary = Map.of();

    @Override
    public long create(String sourceNexusVersion, String sourceDataPath, Map<String, Object> options) {
      id++;
      status = "running";
      summary = Map.of();
      return id;
    }

    @Override
    public Optional<com.github.klboke.kkrepo.persistence.jdbc.api.model.MigrationJobRecord> findById(long id) {
      return Optional.empty();
    }

    @Override
    public void markFinished(long id, String status, Map<String, Object> summary) {
      this.status = status;
      this.summary = java.util.Collections.unmodifiableMap(new LinkedHashMap<>(summary));
    }
  }

  private static final class SnapshotTransactionManager implements PlatformTransactionManager {
    private final FakeBlobStoreDao blobStores;
    private final FakeRepositoryDao repositories;
    private final List<Integer> propagations = new ArrayList<>();

    private SnapshotTransactionManager(
        FakeBlobStoreDao blobStores,
        FakeRepositoryDao repositories) {
      this.blobStores = blobStores;
      this.repositories = repositories;
    }

    @Override
    public TransactionStatus getTransaction(TransactionDefinition definition) {
      propagations.add(definition.getPropagationBehavior());
      return new SnapshotTransactionStatus(blobStores.snapshot(), repositories.snapshot());
    }

    @Override
    public void commit(TransactionStatus status) {
    }

    @Override
    public void rollback(TransactionStatus status) {
      SnapshotTransactionStatus snapshot = (SnapshotTransactionStatus) status;
      blobStores.restore(snapshot.blobStores);
      repositories.restore(snapshot.repositories);
    }

    private static final class SnapshotTransactionStatus extends SimpleTransactionStatus {
      private final Map<String, BlobStoreRecord> blobStores;
      private final FakeRepositoryDao.RepositorySnapshot repositories;

      private SnapshotTransactionStatus(
          Map<String, BlobStoreRecord> blobStores,
          FakeRepositoryDao.RepositorySnapshot repositories) {
        this.blobStores = blobStores;
        this.repositories = repositories;
      }
    }
  }

  private static final class FakeTerraformRegistryDao {
    private TerraformRegistryDao.SigningKey key;
    private int inserts;

    private TerraformRegistryDao asDao() {
      return (TerraformRegistryDao) Proxy.newProxyInstance(
          TerraformRegistryDao.class.getClassLoader(),
          new Class<?>[] {TerraformRegistryDao.class},
          (proxy, method, args) -> switch (method.getName()) {
            case "findActiveSigningKey" -> key == null || key.repositoryId() != (Long) args[0]
                ? Optional.empty() : Optional.of(key);
            case "insertSigningKey" -> {
              key = (TerraformRegistryDao.SigningKey) args[0];
              inserts++;
              yield null;
            }
            default -> throw new UnsupportedOperationException(method.getName());
          });
    }
  }
}
