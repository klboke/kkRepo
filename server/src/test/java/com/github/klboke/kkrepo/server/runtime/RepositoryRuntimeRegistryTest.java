package com.github.klboke.kkrepo.server.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.klboke.kkrepo.cache.InMemorySharedCache;
import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.persistence.jdbc.api.RepositoryDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.RepositoryRecord;
import com.github.klboke.kkrepo.server.runtime.proxy.OutboundProxyConfig;
import com.github.klboke.kkrepo.server.runtime.proxy.OutboundProxySettings;
import com.github.klboke.kkrepo.server.support.dao.RepositoryDaoAdapter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.BiFunction;
import org.junit.jupiter.api.Test;

class RepositoryRuntimeRegistryTest {
  @Test
  void twoReplicasLoadCurrentSystemConfigurationThroughCachedRepositoryLookups() {
    var dao = new FakeRepositoryDao();
    var mapper = new ObjectMapper();
    var shared = new InMemorySharedCache(mapper, 1000, null);
    var first = new RepositoryRuntimeRegistry(dao, shared, mapper, (CatalogCacheBroadcaster) null, 300);
    var second = new RepositoryRuntimeRegistry(dao, shared, mapper, (CatalogCacheBroadcaster) null, 300);
    var settings = mock(OutboundProxySettings.class);
    first.setOutboundProxySettings(settings);
    second.setOutboundProxySettings(settings);
    var record = new RepositoryRecord(42L, "system-proxy", RepositoryFormat.MAVEN2, RepositoryType.PROXY,
        "maven2-proxy", true, 1L, null, "http://packages.example.org", null, null, null, true,
        Map.of("proxy", Map.of("outboundProxyMode", "INHERIT")));
    dao.add(record, List.of());
    var type = OutboundProxyConfig.Type.HTTP;
    var disabled = new OutboundProxyConfig(type, "", 0, null, null,
        java.util.Set.of(), 0L);
    var enabled = new OutboundProxyConfig(type, "proxy.example.org", 3128,
        "service", "secret", java.util.Set.of(), 1L);
    when(settings.runtimeProxy()).thenReturn(disabled);
    assertEquals(disabled, first.resolve("system-proxy").orElseThrow().outboundProxy());
    assertEquals(disabled, second.resolve("system-proxy").orElseThrow().outboundProxy());
    when(settings.runtimeProxy()).thenReturn(enabled);
    assertEquals(enabled, first.resolve("system-proxy").orElseThrow().outboundProxy());
    assertEquals(enabled, second.resolve("system-proxy").orElseThrow().outboundProxy());
    assertEquals(2, dao.findByNameCalls);
    assertTrue(shared.getString("repository-runtime", record.name()).isEmpty());
  }

  @Test
  void nestedGroupReusesMembershipButLoadsOneCurrentProxyPerResolution() {
    var dao = new FakeRepositoryDao();
    var root = repo(1, "root", RepositoryType.GROUP);
    var nested = repo(2, "nested", RepositoryType.GROUP);
    var first = mavenProxyRepo(3, "first", Map.of("outboundProxyMode", "INHERIT"));
    var second = mavenProxyRepo(4, "second", Map.of("outboundProxyMode", "INHERIT"));
    var direct = mavenProxyRepo(5, "direct", Map.of("outboundProxyMode", "DIRECT"));
    var own = mavenProxyRepo(6, "own", Map.of("outboundProxyType", "HTTP",
        "outboundProxyHost", "own.example", "outboundProxyPort", 8080));
    dao.add(root, List.of(first, nested));
    dao.add(nested, List.of(direct, second, own));
    var mapper = new ObjectMapper();
    var shared = new InMemorySharedCache(mapper, 1000, null);
    var broadcast = new InMemoryBroadcaster();
    var registry = new RepositoryRuntimeRegistry(dao, shared, mapper, broadcast, 300);
    registry.subscribeToCatalogBroadcast();
    var settings = mock(OutboundProxySettings.class);
    registry.setOutboundProxySettings(settings);
    var enabled = new OutboundProxyConfig(OutboundProxyConfig.Type.HTTP, "proxy.example", 3128,
        "user", "old", Set.of("*.internal"), 1L);
    var rotated = new OutboundProxyConfig(OutboundProxyConfig.Type.HTTP, "proxy.example", 3128,
        "user", "new", Set.of("*.other"), 2L);
    var disabled = new OutboundProxyConfig(OutboundProxyConfig.Type.HTTP, "", 0, null, null, Set.of(), 3L);
    when(settings.runtimeProxy()).thenReturn(enabled, rotated, disabled);

    var initial = registry.resolve(root).orElseThrow();
    assertEquals(enabled, initial.members().getFirst().outboundProxy());
    assertEquals(enabled, initial.members().getLast().members().get(1).outboundProxy());
    var warm = registry.resolve("root").orElseThrow();
    assertEquals(rotated, warm.members().getFirst().outboundProxy());
    assertEquals(rotated, warm.members().getLast().members().get(1).outboundProxy());
    assertNull(warm.members().getLast().members().getFirst().outboundProxy());
    assertEquals("own.example", warm.members().getLast().members().getLast().outboundProxy().host());
    assertEquals(disabled, registry.resolveById(1).orElseThrow().members().getFirst().outboundProxy());
    verify(settings, times(3)).runtimeProxy();
    assertEquals(2, dao.listMembersCalls);
    assertTrue(shared.getString("repository-runtime", root.name()).isEmpty());

    dao.add(root, List.of(direct));
    assertNull(registry.resolveFreshById(1).orElseThrow().members().getFirst().outboundProxy());
    broadcast.publishRefresh("repository");
    assertEquals(List.of("direct"), registry.resolve(root).orElseThrow().members().stream()
        .map(RepositoryRuntime::name).toList());
    verify(settings, times(3)).runtimeProxy();
  }

  @Test
  void credentialsOnASiblingStillPreventCachingAnInheritedGroup() {
    var dao = new FakeRepositoryDao();
    var group = repo(1, "root", RepositoryType.GROUP);
    var inherited = mavenProxyRepo(2, "first", Map.of("outboundProxyMode", "INHERIT"));
    var secret = mavenProxyRepo(3, "private", Map.of("remotePassword", "test"));
    dao.add(group, List.of(inherited, secret));
    var mapper = new ObjectMapper();
    var shared = new InMemorySharedCache(mapper, 1000, null);
    var registry = new RepositoryRuntimeRegistry(dao, shared, mapper, (CatalogCacheBroadcaster) null, 300);
    var settings = mock(OutboundProxySettings.class);
    registry.setOutboundProxySettings(settings);
    when(settings.runtimeProxy()).thenReturn(
        new OutboundProxyConfig(OutboundProxyConfig.Type.HTTP, "proxy.example", 3128, null, null));
    registry.resolve("root").orElseThrow();
    registry.resolve("root").orElseThrow();
    assertEquals(2, dao.listMembersCalls);
    assertTrue(shared.getString("repository-runtime", "root").isEmpty());
  }

  @Test
  void conanOverridesUseCachedSnapshotsAndRefreshOnBothReplicas() throws Exception {
    FakeRepositoryDao dao = new FakeRepositoryDao();
    var broadcaster = new InMemoryBroadcaster();
    var mapper = new ObjectMapper().configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
    var first = new RepositoryRuntimeRegistry(dao, new InMemorySharedCache(mapper, 1000, null),
        mapper, broadcaster, 300);
    var second = new RepositoryRuntimeRegistry(dao, new InMemorySharedCache(mapper, 1000, null),
        mapper, broadcaster, 300);
    first.subscribeToCatalogBroadcast();
    second.subscribeToCatalogBroadcast();
    var policy = new com.github.klboke.kkrepo.server.conan.ConanManifestPolicy(4096, 1048576);
    dao.add(conanRepo(Map.of()), List.of());
    RepositoryRuntime initial = first.resolve("conan-sdk").orElseThrow();
    assertNull(initial.conanManifestMaxEntries());
    second.resolve("conan-sdk").orElseThrow();
    int queries = dao.findByNameCalls;
    dao.add(conanRepo(Map.of("conan", Map.of("manifestMaxEntries", 7922))), List.of());
    assertEquals(4096, policy.forRepository(first.resolve("conan-sdk").orElseThrow()).maxEntries());
    assertEquals(4096, policy.forRepository(second.resolve("conan-sdk").orElseThrow()).maxEntries());
    assertEquals(queries, dao.findByNameCalls);
    first.invalidate("conan-sdk");
    assertEquals(7922, policy.forRepository(first.resolve("conan-sdk").orElseThrow()).maxEntries());
    broadcaster.publishRefresh("repository");
    RepositoryRuntime updated = second.resolve("conan-sdk").orElseThrow();
    assertEquals(7922, policy.forRepository(updated).maxEntries());
    assertEquals(1048576, policy.forRepository(updated).maxBytes());
    RepositoryRuntime restored = mapper.readValue(mapper.writeValueAsBytes(updated), RepositoryRuntime.class);
    assertEquals(updated.conanManifestMaxEntries(), restored.conanManifestMaxEntries());
    // Older cached snapshots have no additive Conan fields and inherit the server defaults.
    var legacy = mapper.valueToTree(updated);
    ((com.fasterxml.jackson.databind.node.ObjectNode) legacy).remove(
        List.of("conanManifestMaxEntries", "conanManifestMaxBytes"));
    assertEquals(4096, policy.forRepository(mapper.treeToValue(legacy, RepositoryRuntime.class)).maxEntries());
    dao.add(conanRepo(Map.of("conan", Map.of())), List.of());
    broadcaster.publishRefresh("repository");
    assertEquals(4096, policy.forRepository(first.resolve("conan-sdk").orElseThrow()).maxEntries());
    assertEquals(4096, policy.forRepository(second.resolve("conan-sdk").orElseThrow()).maxEntries());
  }

  private static RepositoryRecord conanRepo(Map<String, Object> attributes) {
    return new RepositoryRecord(8L, "conan-sdk", RepositoryFormat.CONAN, RepositoryType.HOSTED,
        "conan-hosted", true, 1L, null, null, null, null, "ALLOW", true, attributes);
  }

  @Test
  void resolvesYumDepthFromActiveSettingsAndAlreadyMigratedSourceSnapshots() {
    for (Map<String, Object> attrs : List.<Map<String, Object>>of(
        Map.of("yum", Map.of("repodataDepth", 2)),
        Map.of("sourceRepository", Map.of("yum", Map.of("repodataDepth", 2))),
        Map.of("sourceRepository", Map.of("attributes", Map.of("yum", Map.of("repodataDepth", "2")))))) {
      FakeRepositoryDao dao = new FakeRepositoryDao();
      dao.add(new RepositoryRecord(1L, "yum-import", RepositoryFormat.YUM, RepositoryType.HOSTED,
          "yum-hosted", true, 1L, null, null, null, null, "ALLOW", true, attrs), List.of());
      assertEquals(2, new RepositoryRuntimeRegistry(dao, 0).resolve("yum-import")
          .orElseThrow().yumRepodataDepth());
    }
  }

  @Test
  void yumLayoutPolicyComesFromTheHostedCatalog() {
    FakeRepositoryDao dao = new FakeRepositoryDao();
    dao.add(new RepositoryRecord(1L, "packages", RepositoryFormat.YUM, RepositoryType.HOSTED,
        "yum-hosted", true, 1L, null, null, null, null, "ALLOW", true,
        Map.of("yum", Map.of("deployPolicy", "STRICT"))), List.of());
    assertEquals("STRICT", new RepositoryRuntimeRegistry(dao, 0).resolve("packages")
        .orElseThrow().layoutPolicy());
  }

  @Test
  void resolveTruncatesRecursiveGroupMembers() {
    FakeRepositoryDao dao = new FakeRepositoryDao();
    RepositoryRecord root = repo(1, "root", RepositoryType.GROUP);
    RepositoryRecord nested = repo(2, "nested", RepositoryType.GROUP);
    RepositoryRecord hosted = repo(3, "hosted", RepositoryType.HOSTED);
    dao.add(root, List.of(nested));
    dao.add(nested, List.of(root, hosted));
    dao.add(hosted, List.of());

    RepositoryRuntime runtime = new RepositoryRuntimeRegistry(dao, 0).resolve("root").orElseThrow();

    RepositoryRuntime nestedRuntime = runtime.members().get(0);
    assertEquals("nested", nestedRuntime.name());
    assertEquals("root", nestedRuntime.members().get(0).name());
    assertTrue(nestedRuntime.members().get(0).members().isEmpty());
    assertEquals("hosted", nestedRuntime.members().get(1).name());
  }

  @Test
  void catalogBroadcastFlushesCachedRuntimes() {
    FakeRepositoryDao dao = new FakeRepositoryDao();
    dao.add(repo(1, "hosted", RepositoryType.HOSTED), List.of());
    InMemoryBroadcaster broadcaster = new InMemoryBroadcaster();
    // Match Spring Boot's ObjectMapper, which ignores RepositoryRuntime's is-getter properties
    // (hosted/proxy/group) on read-back instead of failing.
    ObjectMapper mapper = new ObjectMapper()
        .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
    RepositoryRuntimeRegistry registry = new RepositoryRuntimeRegistry(
        dao, new InMemorySharedCache(mapper, 1000, null), mapper, broadcaster, 300);
    registry.subscribeToCatalogBroadcast();

    registry.resolve("hosted").orElseThrow();
    registry.resolve("hosted").orElseThrow();
    assertEquals(1, dao.findByNameCalls); // second read served from the cached runtime

    broadcaster.publishRefresh("repository");

    registry.resolve("hosted").orElseThrow();
    assertEquals(2, dao.findByNameCalls); // broadcast flushed the cache → reloaded from MySQL
  }

  @Test
  void filterRecordIsReusedByRuntimeResolutionWithoutSecondRepositorySelect() {
    FakeRepositoryDao dao = new FakeRepositoryDao();
    RepositoryRecord record = repo(1, "hosted", RepositoryType.HOSTED);
    dao.add(record, List.of());
    ObjectMapper mapper = new ObjectMapper()
        .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
    RepositoryRuntimeRegistry registry = new RepositoryRuntimeRegistry(
        dao, new InMemorySharedCache(mapper, 1000, null), mapper,
        (CatalogCacheBroadcaster) null, 300);

    RepositoryRecord filtered = registry.findRecordByName("hosted").orElseThrow();
    assertEquals("hosted", registry.resolve(filtered).orElseThrow().name());
    assertEquals("hosted", registry.resolve(filtered).orElseThrow().name());
    assertEquals("hosted", registry.resolve("hosted").orElseThrow().name());

    assertEquals(1, dao.findByNameCalls);
  }

  @Test
  void sharedRuntimeSeedsTheTypedLocalTierOnAnotherReplica() {
    FakeRepositoryDao dao = new FakeRepositoryDao();
    dao.add(repo(1, "hosted", RepositoryType.HOSTED), List.of());
    ObjectMapper mapper = new ObjectMapper()
        .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
    InMemorySharedCache shared = new InMemorySharedCache(mapper, 1000, null);
    RepositoryRuntimeRegistry writer = new RepositoryRuntimeRegistry(
        dao, shared, mapper, (CatalogCacheBroadcaster) null, 300);
    RepositoryRuntimeRegistry reader = new RepositoryRuntimeRegistry(
        dao, shared, mapper, (CatalogCacheBroadcaster) null, 300);

    assertEquals("hosted", writer.resolve("hosted").orElseThrow().name());
    assertEquals("hosted", reader.resolve("hosted").orElseThrow().name());
    assertEquals("hosted", reader.resolve("hosted").orElseThrow().name());

    assertEquals(1, dao.findByNameCalls);
  }

  @Test
  void freshIdResolutionBypassesCachedMemberOrder() {
    FakeRepositoryDao dao = new FakeRepositoryDao();
    RepositoryRecord root = repo(1, "root", RepositoryType.GROUP);
    RepositoryRecord first = repo(2, "first", RepositoryType.HOSTED);
    RepositoryRecord second = repo(3, "second", RepositoryType.HOSTED);
    dao.add(root, List.of(first, second));
    dao.add(first, List.of());
    dao.add(second, List.of());
    ObjectMapper mapper = new ObjectMapper()
        .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
    RepositoryRuntimeRegistry registry = new RepositoryRuntimeRegistry(
        dao, new InMemorySharedCache(mapper, 1000, null), mapper,
        (CatalogCacheBroadcaster) null, 300);

    assertEquals(
        List.of("first", "second"),
        registry.resolve("root").orElseThrow().members().stream()
            .map(RepositoryRuntime::name)
            .toList());
    dao.add(root, List.of(second, first));

    assertEquals(
        List.of("first", "second"),
        registry.resolve("root").orElseThrow().members().stream()
            .map(RepositoryRuntime::name)
            .toList());
    assertEquals(
        List.of("second", "first"),
        registry.resolveFreshById(root.id()).orElseThrow().members().stream()
            .map(RepositoryRuntime::name)
            .toList());
  }

  @Test
  void missingRepositoryRecordIsNegativeCachedLocally() {
    FakeRepositoryDao dao = new FakeRepositoryDao();
    RepositoryRuntimeRegistry registry = new RepositoryRuntimeRegistry(dao, 300);

    assertTrue(registry.findRecordByName("missing").isEmpty());
    assertTrue(registry.findRecordByName("missing").isEmpty());

    assertEquals(1, dao.findByNameCalls);
  }

  @Test
  void repositoryRecordCacheIsFlushedWithCatalogBroadcast() {
    FakeRepositoryDao dao = new FakeRepositoryDao();
    dao.add(repo(1, "hosted", RepositoryType.HOSTED), List.of());
    InMemoryBroadcaster broadcaster = new InMemoryBroadcaster();
    ObjectMapper mapper = new ObjectMapper()
        .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
    RepositoryRuntimeRegistry registry = new RepositoryRuntimeRegistry(
        dao, new InMemorySharedCache(mapper, 1000, null), mapper, broadcaster, 300);
    registry.subscribeToCatalogBroadcast();

    registry.findRecordByName("hosted").orElseThrow();
    registry.findRecordByName("hosted").orElseThrow();
    assertEquals(1, dao.findByNameCalls);

    broadcaster.publishRefresh("repository");
    registry.findRecordByName("hosted").orElseThrow();
    assertEquals(2, dao.findByNameCalls);
  }

  @Test
  void resolveReadsCargoRequireAuthenticationHintForProxyRepositories() {
    FakeRepositoryDao dao = new FakeRepositoryDao();
    dao.add(cargoRepo(4, "cargo-private", true), List.of());

    RepositoryRuntime runtime = new RepositoryRuntimeRegistry(dao, 0)
        .resolve("cargo-private")
        .orElseThrow();

    assertTrue(runtime.cargoRequireAuthenticationOrDefault());
  }

  @Test
  void resolveReadsProxyRemoteBearerTokenAttribute() {
    FakeRepositoryDao dao = new FakeRepositoryDao();
    dao.add(cargoProxyRepo(5, "cargo-proxy", "upstream-token"), List.of());

    RepositoryRuntime runtime = new RepositoryRuntimeRegistry(dao, 0)
        .resolve("cargo-proxy")
        .orElseThrow();

    assertEquals("upstream-token", runtime.proxyRemoteBearerToken());
  }

  @Test
  void resolveReadsNpmMinimumReleaseAge() {
    FakeRepositoryDao dao = new FakeRepositoryDao();
    dao.add(new RepositoryRecord(
        10L,
        "npm-proxy",
        RepositoryFormat.NPM,
        RepositoryType.PROXY,
        "npm-proxy",
        true,
        1L,
        null,
        "https://registry.npmjs.org/",
        null,
        null,
        "ALLOW",
        true,
        Map.of("proxy", Map.of(
            "remoteUrl", "https://registry.npmjs.org/",
            "minimumReleaseAgeMinutes", 120))), List.of());

    RepositoryRuntime runtime = new RepositoryRuntimeRegistry(dao, 0)
        .resolve("npm-proxy")
        .orElseThrow();

    assertEquals(120, runtime.minimumReleaseAgeMinutesOrDefault());
    assertTrue(runtime.minimumReleaseAgeEnabled());
  }

  @Test
  void resolveReadsConfiguredProxyRedirectHosts() {
    FakeRepositoryDao dao = new FakeRepositoryDao();
    dao.add(mavenProxyRepo(11, "gradle-plugins", Map.of(
        "remoteUrl", "https://plugins.gradle.org/m2/",
        "allowedRedirectHosts", List.of(
            "plugins-artifacts.gradle.org",
            "CDN.EXAMPLE.ORG.",
            "bad*rule"))), List.of());

    RepositoryRuntime runtime = new RepositoryRuntimeRegistry(dao, 0)
        .resolve("gradle-plugins")
        .orElseThrow();

    assertEquals(
        java.util.Set.of("plugins-artifacts.gradle.org", "cdn.example.org"),
        runtime.allowedRedirectHosts());
  }

  @Test
  void runtimeWithProxyBearerTokenIsNotWrittenToSharedCache() {
    FakeRepositoryDao dao = new FakeRepositoryDao();
    dao.add(cargoProxyRepo(6, "cargo-private-proxy", "upstream-token"), List.of());
    ObjectMapper mapper = new ObjectMapper()
        .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
    RepositoryRuntimeRegistry registry = new RepositoryRuntimeRegistry(
        dao, new InMemorySharedCache(mapper, 1000, null), mapper, (CatalogCacheBroadcaster) null, 300);

    registry.resolve("cargo-private-proxy").orElseThrow();
    registry.resolve("cargo-private-proxy").orElseThrow();

    assertEquals(2, dao.findByNameCalls);
  }

  @Test
  void resolveReadsOutboundProxyAttributes() {
    FakeRepositoryDao dao = new FakeRepositoryDao();
    dao.add(mavenProxyRepo(7, "maven-proxy", Map.of(
        "remoteUrl", "https://repo.maven.apache.org/maven2/",
        "outboundProxyType", "SOCKS",
        "outboundProxyHost", "192.168.1.10",
        "outboundProxyPort", 7891,
        "outboundProxyUsername", "clash-user",
        "outboundProxyPassword", "clash-pass")), List.of());

    RepositoryRuntime runtime = new RepositoryRuntimeRegistry(dao, 0)
        .resolve("maven-proxy")
        .orElseThrow();

    assertEquals(
        com.github.klboke.kkrepo.server.runtime.proxy.OutboundProxyConfig.Type.SOCKS,
        runtime.outboundProxy().type());
    assertEquals("192.168.1.10", runtime.outboundProxy().host());
    assertEquals(7891, runtime.outboundProxy().port());
    assertEquals("clash-user", runtime.outboundProxy().username());
    assertEquals("clash-pass", runtime.outboundProxy().password());
    assertTrue(runtime.outboundProxy().enabled());
  }

  @Test
  void resolveReturnsNullOutboundProxyWhenHostOrPortIsMissing() {
    FakeRepositoryDao dao = new FakeRepositoryDao();
    dao.add(mavenProxyRepo(8, "maven-proxy", Map.of(
        "remoteUrl", "https://repo.maven.apache.org/maven2/",
        "outboundProxyType", "HTTP",
        "outboundProxyPort", 7890)), List.of());

    RepositoryRuntime runtime = new RepositoryRuntimeRegistry(dao, 0)
        .resolve("maven-proxy")
        .orElseThrow();

    assertNull(runtime.outboundProxy());
  }

  @Test
  void runtimeWithOutboundProxyPasswordIsNotWrittenToSharedCache() {
    FakeRepositoryDao dao = new FakeRepositoryDao();
    dao.add(mavenProxyRepo(9, "maven-proxied-proxy", Map.of(
        "remoteUrl", "https://repo.maven.apache.org/maven2/",
        "outboundProxyType", "HTTP",
        "outboundProxyHost", "192.168.1.10",
        "outboundProxyPort", 7890,
        "outboundProxyUsername", "clash-user",
        "outboundProxyPassword", "clash-pass")), List.of());
    ObjectMapper mapper = new ObjectMapper()
        .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
    RepositoryRuntimeRegistry registry = new RepositoryRuntimeRegistry(
        dao, new InMemorySharedCache(mapper, 1000, null), mapper, (CatalogCacheBroadcaster) null, 300);

    registry.resolve("maven-proxied-proxy").orElseThrow();
    registry.resolve("maven-proxied-proxy").orElseThrow();

    assertEquals(2, dao.findByNameCalls);
  }

  @Test
  void formerNamesResolveToTheCurrentRepositoryAndAreFlushedByTheBroadcast() {
    for (int ttl : new int[] {0, 300}) {
      FakeRepositoryDao dao = new FakeRepositoryDao();
      dao.add(repo(1, "old", RepositoryType.HOSTED), List.of());
      InMemoryBroadcaster broadcaster = new InMemoryBroadcaster();
      ObjectMapper mapper = new ObjectMapper()
          .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
      RepositoryRuntimeRegistry replica = new RepositoryRuntimeRegistry(
          dao, new InMemorySharedCache(mapper, 1000, null), mapper, broadcaster, ttl);
      replica.subscribeToCatalogBroadcast();
      assertEquals("old", replica.resolve("old").orElseThrow().name());
      assertTrue(replica.resolve("new").isEmpty()); // Negative entry for the future name.
      assertTrue(replica.findRecordByName("new").isEmpty());

      // Another replica commits the rename, then broadcasts.
      dao.byName.remove("old");
      RepositoryRecord renamed = repo(1, "new", RepositoryType.HOSTED);
      dao.add(renamed, List.of());
      dao.aliases.put("old", 1L);
      broadcaster.publishRefresh("repository");

      for (String name : List.of("old", "new", "old")) {
        assertEquals("new", replica.resolve(name).orElseThrow().name());
        assertEquals("new", replica.findRecordByName(name).orElseThrow().name());
      }
      assertTrue(replica.isAlias("old", renamed));
      assertFalse(replica.isAlias("new", renamed));
      assertFalse(replica.isAlias("unknown", renamed));
      assertFalse(replica.isAlias("old", repo(2, "other", RepositoryType.HOSTED)));

      // The exact name always wins over an alias.
      dao.add(repo(2, "old", RepositoryType.HOSTED), List.of());
      dao.aliases.clear();
      broadcaster.publishRefresh("repository");
      assertEquals(2L, replica.resolve("old").orElseThrow().id());
      assertEquals(2L, replica.findRecordByName("old").orElseThrow().id());
    }
  }

  /** Under traffic, a request reads the old name, then the rename commits and flushes the caches. */
  @Test
  void aLookupInProgressDuringARenameDoesNotRestoreTheFormerName() {
    List<BiFunction<RepositoryRuntimeRegistry, String, Optional<String>>> lookups = List.of(
        (registry, name) -> registry.resolve(name).map(RepositoryRuntime::name),
        (registry, name) -> registry.findRecordByName(name).map(RepositoryRecord::name),
        (registry, name) -> registry.findRecordByName(name).flatMap(registry::resolve).map(RepositoryRuntime::name));
    for (var lookup : lookups) {
      FakeRepositoryDao dao = new FakeRepositoryDao();
      dao.add(repo(1, "old", RepositoryType.HOSTED), List.of());
      RepositoryRuntimeRegistry registry = cachingRegistry(dao);

      dao.afterFindByName = () -> dao.rename("old", "new", registry);
      lookup.apply(registry, "old");
      assertEquals(Optional.of("new"), lookup.apply(registry, "old"));
      assertEquals(Optional.of("new"), lookup.apply(registry, "new"));

      // The former name becomes the current one again.
      registry.invalidateAll();
      dao.afterFindByName = () -> dao.rename("new", "old", registry);
      lookup.apply(registry, "old");
      assertEquals(Optional.of("old"), lookup.apply(registry, "old"));
      assertEquals(Optional.of("old"), lookup.apply(registry, "new"));
    }
  }

  @Test
  void aRecordReadBeforeARenameIsNotCachedAgainByItsRequest() {
    FakeRepositoryDao dao = new FakeRepositoryDao();
    dao.add(repo(1, "old", RepositoryType.HOSTED), List.of());
    RepositoryRuntimeRegistry registry = cachingRegistry(dao);

    RepositoryRecord filtered = registry.findRecordByName("old").orElseThrow();
    dao.rename("old", "new", registry);
    registry.resolve(filtered);

    assertEquals("new", registry.resolve("old").orElseThrow().name());
    assertEquals("new", registry.findRecordByName("old").orElseThrow().name());
    assertEquals("new", registry.findRecordById(1).orElseThrow().name());
  }

  /** The caches are cleared one after the other. A request can run between two of them. */
  @Test
  void aLookupDuringTheFlushOfARenameDoesNotRestoreTheFormerAnswer() {
    FakeRepositoryDao dao = new FakeRepositoryDao();
    dao.add(repo(1, "new", RepositoryType.HOSTED), List.of());
    dao.aliases.put("old", 1L);
    ObjectMapper mapper = new ObjectMapper()
        .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
    var duringFlush = new ArrayList<Runnable>();
    var shared = new InMemorySharedCache(mapper, 1000, null) {
      @Override
      public void evictByPrefix(String namespace, String prefix) {
        duringFlush.forEach(Runnable::run);
        super.evictByPrefix(namespace, prefix);
      }
    };
    var registry = new RepositoryRuntimeRegistry(dao, shared, mapper, (CatalogCacheBroadcaster) null, 300);
    assertEquals("new", registry.resolve("old").orElseThrow().name()); // Caches that no name is "old".

    duringFlush.add(() -> registry.resolve("old"));
    dao.rename("new", "old", registry);

    assertEquals("old", registry.resolve("old").orElseThrow().name());
    assertEquals("old", registry.resolve("new").orElseThrow().name());
  }

  private static RepositoryRuntimeRegistry cachingRegistry(FakeRepositoryDao dao) {
    ObjectMapper mapper = new ObjectMapper()
        .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
    return new RepositoryRuntimeRegistry(
        dao, new InMemorySharedCache(mapper, 1000, null), mapper, (CatalogCacheBroadcaster) null, 300);
  }

  private static RepositoryRecord mavenProxyRepo(long id, String name, Map<String, Object> proxy) {
    return new RepositoryRecord(
        id,
        name,
        RepositoryFormat.MAVEN2,
        RepositoryType.PROXY,
        "maven2-proxy",
        true,
        1L,
        null,
        "https://repo.maven.apache.org/maven2/",
        null,
        null,
        "ALLOW",
        true,
        Map.of("proxy", proxy));
  }

  private static RepositoryRecord repo(long id, String name, RepositoryType type) {    return new RepositoryRecord(
        id,
        name,
        RepositoryFormat.MAVEN2,
        type,
        type == RepositoryType.GROUP ? "maven2-group" : "maven2-hosted",
        true,
        1L,
        null,
        null,
        "MIXED",
        "PERMISSIVE",
        "ALLOW",
        true,
        Map.of());
  }

  private static RepositoryRecord cargoRepo(long id, String name, boolean requireAuthentication) {
    return new RepositoryRecord(
        id,
        name,
        RepositoryFormat.CARGO,
        RepositoryType.PROXY,
        "cargo-proxy",
        true,
        1L,
        null,
        "https://index.crates.io/",
        null,
        null,
        "ALLOW",
        true,
        Map.of("cargo", Map.of("requireAuthentication", requireAuthentication)));
  }

  private static RepositoryRecord cargoProxyRepo(long id, String name, String bearerToken) {
    return new RepositoryRecord(
        id,
        name,
        RepositoryFormat.CARGO,
        RepositoryType.PROXY,
        "cargo-proxy",
        true,
        1L,
        null,
        "https://index.crates.io/",
        null,
        null,
        "ALLOW",
        true,
        Map.of("proxy", Map.of(
            "remoteUrl", "https://index.crates.io/",
            "remoteBearerToken", bearerToken)));
  }

  private static class FakeRepositoryDao extends RepositoryDaoAdapter {
    private final Map<Long, RepositoryRecord> byId = new HashMap<>();
    private final Map<String, RepositoryRecord> byName = new HashMap<>();
    private final Map<Long, List<RepositoryRecord>> members = new HashMap<>();
    private final Map<String, Long> aliases = new HashMap<>();
    private int findByNameCalls;
    private int listMembersCalls;
    /** Runs once, after the row is read and before the caller receives it. */
    private Runnable afterFindByName;

    FakeRepositoryDao() {
      super(null, null);
    }

    void add(RepositoryRecord record, List<RepositoryRecord> memberRecords) {
      byId.put(record.id(), record);
      byName.put(record.name(), record);
      members.put(record.id(), memberRecords);
    }

    @Override
    public Optional<RepositoryRecord> findById(long id) {
      return Optional.ofNullable(byId.get(id));
    }

    @Override
    public Optional<RepositoryRecord> findByName(String name) {
      findByNameCalls++;
      Optional<RepositoryRecord> read = Optional.ofNullable(byName.get(name));
      Runnable concurrent = afterFindByName;
      afterFindByName = null;
      if (concurrent != null) concurrent.run();
      return read;
    }

    void rename(String from, String to, RepositoryRuntimeRegistry registry) {
      long id = byName.remove(from).id();
      aliases.remove(to);
      aliases.put(from, id);
      add(repo(id, to, RepositoryType.HOSTED), List.of());
      registry.invalidateAll();
    }

    @Override
    public Optional<RepositoryRecord> findByAlias(String alias) {
      return Optional.ofNullable(aliases.get(alias)).map(byId::get);
    }

    @Override
    public List<RepositoryRecord> listMembers(long groupRepositoryId) {
      listMembersCalls++;
      return members.getOrDefault(groupRepositoryId, List.of());
    }
  }

  private static final class InMemoryBroadcaster implements CatalogCacheBroadcaster {
    private final Map<String, List<Runnable>> listeners = new LinkedHashMap<>();

    @Override
    public void subscribe(String catalogName, Runnable refreshListener) {
      listeners.computeIfAbsent(catalogName, ignored -> new ArrayList<>()).add(refreshListener);
    }

    @Override
    public void publishRefresh(String catalogName) {
      List.copyOf(listeners.getOrDefault(catalogName, List.of())).forEach(Runnable::run);
    }
  }
}
