package com.github.klboke.kkrepo.server.repositories;

import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.persistence.jdbc.api.AlpineRegistryDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.AptRegistryDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.AnsibleGalaxyRegistryDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.ConanRegistryDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.CondaRegistryDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.CleanupPolicyDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.BlobReferenceDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.StagingDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.ProxyStateDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.RoutingRuleDao;
import com.github.klboke.kkrepo.server.catalog.RepositoryCommands;
import com.github.klboke.kkrepo.server.catalog.RepositoryNotFoundException;
import com.github.klboke.kkrepo.server.catalog.RepositoryView;
import com.github.klboke.kkrepo.server.routingrules.RoutingRuleService;
import com.github.klboke.kkrepo.persistence.jdbc.api.RRegistryDao;
import com.github.klboke.kkrepo.server.runtime.RepositoryValidationException;
import java.time.Instant;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.BlobStoreRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.RepositoryRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.SecurityPrivilegeRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.StagingItemRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.StagingSessionRecord;
import com.github.klboke.kkrepo.server.cache.NexusLikeCacheController;
import com.github.klboke.kkrepo.server.helm.HelmGroupIndexCache;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntimeRegistry;
import com.github.klboke.kkrepo.server.runtime.proxy.OutboundProxyConfig;
import com.github.klboke.kkrepo.server.runtime.proxy.OutboundProxyConfig.Mode;
import com.github.klboke.kkrepo.server.runtime.proxy.OutboundProxySettings;
import com.github.klboke.kkrepo.server.runtime.proxy.ProxiedHttpClientFactory;
import com.github.klboke.kkrepo.server.catalog.RepositoryCommands.CargoSettings;
import com.github.klboke.kkrepo.server.catalog.RepositoryCommands.AlpineSettings;
import com.github.klboke.kkrepo.server.catalog.RepositoryCommands.AptSettings;
import com.github.klboke.kkrepo.server.catalog.RepositoryCommands.CreateCommand;
import com.github.klboke.kkrepo.server.catalog.RepositoryCommands.DockerSettings;
import com.github.klboke.kkrepo.server.catalog.RepositoryCommands.HostedSettings;
import com.github.klboke.kkrepo.server.catalog.RepositoryCommands.GroupSettings;
import com.github.klboke.kkrepo.server.catalog.RepositoryCommands.OutboundProxyCommand;
import com.github.klboke.kkrepo.server.catalog.RepositoryCommands.ProxySettings;
import com.github.klboke.kkrepo.server.catalog.RepositoryCommands.PypiSettings;
import com.github.klboke.kkrepo.server.catalog.RepositoryCommands.YumSettings;
import com.github.klboke.kkrepo.persistence.jdbc.api.RepositoryIndexRebuildDao;
import com.github.klboke.kkrepo.server.catalog.RepositoryCommands.UpdateCommand;
import com.github.klboke.kkrepo.server.support.InMemoryVersionWatermark;
import com.github.klboke.kkrepo.server.support.dao.BlobStoreDaoAdapter;
import com.github.klboke.kkrepo.server.support.dao.RepositoryDaoAdapter;
import com.github.klboke.kkrepo.server.support.dao.SecurityDaoAdapter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

class RepositoryServiceTest {
  @Test
  void deletingARepositoryReferencedByAnActiveStagingSessionIsRejected() {
    var repositories = new StubRepositoryDao(repository(1L));
    RepositoryService service = service(repositories);
    StagingDao staging = mock(StagingDao.class);
    BlobReferenceDao blobReferences = mock(BlobReferenceDao.class);
    service.setStagingDao(staging);
    service.setBlobReferenceDao(blobReferences);
    // A closed (FROZEN) release still depends on the repository: deleting it would silently
    // shrink the frozen manifest and cascade the item rows away.
    StagingSessionRecord frozen = new StagingSessionRecord(
        1L, "release", StagingDao.SESSION_FROZEN, 0, "LOCAL", "alice",
        Instant.EPOCH, Instant.EPOCH, null, null, Instant.now().plusSeconds(3600), null, Map.of());
    when(staging.listSessionsByRepository(10L)).thenReturn(List.of(frozen));

    assertThrows(RepositoryValidationException.class, () -> service.delete("maven-releases"));
    verify(blobReferences, never()).releaseOwner(any(), anyLong());
    assertEquals(10L, repositories.findById(10L).orElseThrow().id());
  }

  @Test
  void deletingARepositoryReleasesBlobOwnershipOfTerminalStagingItems() {
    var repositories = new StubRepositoryDao(repository(1L));
    RepositoryService service = service(repositories);
    StagingDao staging = mock(StagingDao.class);
    BlobReferenceDao blobReferences = mock(BlobReferenceDao.class);
    service.setStagingDao(staging);
    service.setBlobReferenceDao(blobReferences);
    StagingSessionRecord failed = new StagingSessionRecord(
        1L, "failed-release", StagingDao.SESSION_FAILED, 3, "LOCAL", "alice",
        Instant.EPOCH, Instant.EPOCH, null, null, Instant.now().plusSeconds(3600), null, Map.of());
    when(staging.listSessionsByRepository(10L)).thenReturn(List.of(failed));
    // One item of this repository and one of another repository in the same terminal session.
    StagingItemRecord own = stagingItem(5L, 10L, "docs/a.txt");
    StagingItemRecord other = stagingItem(6L, 11L, "docs/b.txt");
    when(staging.listItems(1L)).thenReturn(List.of(own, other));

    service.delete("maven-releases");

    verify(blobReferences).releaseOwner(StagingDao.ITEM_BLOB_OWNER_TYPE, 5L);
    verify(blobReferences, never()).releaseOwner(StagingDao.ITEM_BLOB_OWNER_TYPE, 6L);
    assertTrue(repositories.findById(10L).isEmpty());
  }

  @Test
  void deletingARepositoryWithoutStagingMembershipsStillWorks() {
    var repositories = new StubRepositoryDao(repository(1L));
    RepositoryService service = service(repositories);
    StagingDao staging = mock(StagingDao.class);
    service.setStagingDao(staging);
    when(staging.listSessionsByRepository(10L)).thenReturn(List.of());

    service.delete("maven-releases");

    assertTrue(repositories.findById(10L).isEmpty());
    verify(staging, never()).listItems(org.mockito.ArgumentMatchers.anyLong());
  }

  private static StagingItemRecord stagingItem(long id, long repositoryId, String path) {
    Instant now = Instant.now();
    return new StagingItemRecord(
        id, 1L, repositoryId, com.github.klboke.kkrepo.core.RepositoryFormat.RAW,
        path, com.github.klboke.kkrepo.persistence.jdbc.api.PersistenceHashes.pathHash(path),
        StagingDao.ITEM_ADD, StagingDao.ITEM_STAGED, 1L, 20L, "text/plain", 3L,
        "a".repeat(64), null, null, path, null, null, Map.of(), now, now);
  }

  @Test
  void streamingSettingDefaultsOffAndSurvivesUpdatesAndReplicaReload() throws Exception {
    var repositories = new StubRepositoryDao(repository(1L));
    var service = service(repositories);
    var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
    var settings = mapper.readValue("""
        {"remoteUrl":"https://registry.npmjs.org", "streamingEnabled":true}
        """, ProxySettings.class);
    var created = service.create(new CreateCommand("streaming", "npm-proxy", true,
        "default", true, null, settings, null, null, null, null));
    assertTrue(created.proxy().streamingEnabled());
    var registry = new RepositoryRuntimeRegistry(repositories, 0);
    assertTrue(registry.resolve("streaming").orElseThrow().streamingEnabled());
    var kept = service.update("streaming", new UpdateCommand(true, null, null, null,
        new ProxySettings(null, null, null, null), null, null, null, null));
    assertTrue(kept.proxy().streamingEnabled());
    var disabled = service.update("streaming", new UpdateCommand(true, null, null, null,
        mapper.readValue("{\"streamingEnabled\":false}", ProxySettings.class), null, null, null, null));
    assertFalse(disabled.proxy().streamingEnabled());
    assertFalse(new RepositoryRuntimeRegistry(repositories, 0).resolve("streaming").orElseThrow().streamingEnabled());
    var legacy = service.create(new CreateCommand("legacy-streaming", "raw-proxy", true,
        "default", true, null, new ProxySettings("https://example.org", null, null, null),
        null, null, null, null));
    assertFalse(legacy.proxy().streamingEnabled());
  }

  @Test
  void partialUpdatesPreserveTheBindingFromTheLockedRepositoryVersion() {
    for (boolean concurrentAssignment : List.of(true, false)) {
      RepositoryRecord base = mavenProxyWithOutboundProxy("old-pass");
      RepositoryRecord observed = withRoutingRule(base, concurrentAssignment ? null : 19L);
      RepositoryRecord committed = withRoutingRule(base, concurrentAssignment ? 19L : null);
      StubRepositoryDao repositories = spy(new StubRepositoryDao(observed));
      doReturn(Optional.of(committed)).when(repositories).lockByName(base.name());
      RepositoryService service = service(repositories);
      service.setRoutingRules(new RoutingRuleService(
          mock(RoutingRuleDao.class)));
      service.update(base.name(), new UpdateCommand(false, null, null, null, null, null, null, null, null));
      assertEquals(committed.routingRuleId(), repositories.updated.routingRuleId());
      assertFalse(repositories.updated.online());
    }
  }

  private static RepositoryRecord withRoutingRule(RepositoryRecord row, Long ruleId) {
    return new RepositoryRecord(row.id(), row.name(), row.format(), row.type(), row.recipeName(),
        row.online(), row.blobStoreId(), ruleId, row.proxyRemoteUrl(), row.versionPolicy(),
        row.layoutPolicy(), row.writePolicy(), row.strictContentTypeValidation(), row.attributes());
  }

  @Test
  void explicitRoutingAssignmentsLockTheRuleBeforeTheRepository() {
    RepositoryRecord base = mavenProxyWithOutboundProxy("old-pass");
    StubRepositoryDao repositories = spy(new StubRepositoryDao(base));
    var rules = mock(RoutingRuleDao.class);
    var rule = new RoutingRuleDao.Rule(
        19, "private", "", "BLOCK", List.of("/private/.*"));
    when(rules.lockByName("private")).thenReturn(Optional.of(rule));
    RepositoryService service = service(repositories);
    service.setRoutingRules(new RoutingRuleService(rules));
    service.update(base.name(), new UpdateCommand(null, null, null, null, null, null, null,
        null, null, null, null, null, null, null, "private"));
    var locks = inOrder(rules, repositories);
    locks.verify(rules).lockByName("private");
    locks.verify(repositories).lockByName(base.name());
    assertEquals(19L, repositories.updated.routingRuleId());
  }


  @Test
  void standaloneStarRoundTripsAcrossReplicasAndPartialUpdatesAndCanBeRemoved() throws Exception {
    var repositories = new StubRepositoryDao(repository(1L));
    var service = service(repositories);
    var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
    var settings = mapper.readValue("""
        {"remoteUrl":"https://registry.npmjs.org","allowedRedirectHosts":["*","cdn.example.org","*.example.net"]}
        """, ProxySettings.class);
    var created = service.create(new CreateCommand("public-https", "npm-proxy", true,
        "default", true, null, settings, null, null, null, null));
    assertEquals(List.of("*", "cdn.example.org", "*.example.net"), created.proxy().allowedRedirectHosts());
    assertFalse(mapper.writeValueAsString(created.proxy()).contains("redirectPolicy"));
    var runtime = new RepositoryRuntimeRegistry(repositories, 0).resolve("public-https").orElseThrow();
    assertEquals(com.github.klboke.kkrepo.server.runtime.security.ProxyRedirectPolicy.PUBLIC_HTTPS, runtime.contentRedirectPolicy());
    var runtimeMapper = new com.fasterxml.jackson.databind.ObjectMapper()
        .configure(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
    String snapshot = runtimeMapper.writeValueAsString(runtime);
    assertFalse(snapshot.contains("redirectPolicy"));
    assertEquals(runtime.contentRedirectPolicy(), runtimeMapper.readValue(snapshot,
        com.github.klboke.kkrepo.server.runtime.RepositoryRuntime.class).contentRedirectPolicy());
    var anotherReplica = new RepositoryRuntimeRegistry(repositories, 0);
    assertEquals(runtime.contentRedirectPolicy(), anotherReplica.resolve("public-https").orElseThrow().contentRedirectPolicy());
    var preserved = service.update("public-https", new UpdateCommand(true, null, null, null,
        new ProxySettings(null, null, null, null), null, null, null, null));
    assertEquals(created.proxy().allowedRedirectHosts(), preserved.proxy().allowedRedirectHosts());
    var disabled = service.update("public-https", new UpdateCommand(true, null, null, null,
        mapper.readValue("{\"allowedRedirectHosts\":[\"cdn.example.org\"]}", ProxySettings.class), null, null, null, null));
    assertEquals(List.of("cdn.example.org"), disabled.proxy().allowedRedirectHosts());
    assertEquals(com.github.klboke.kkrepo.server.runtime.security.ProxyRedirectPolicy.ALLOWLIST,
        anotherReplica.resolve("public-https").orElseThrow().contentRedirectPolicy());
  }

  @Test
  void standaloneStarRejectsHttpAndDnsResolvingProxies() throws Exception {
    var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
    for (String settings : List.of(
        "{\"remoteUrl\":\"http://127.0.0.1\",\"allowedRedirectHosts\":[\"*\"]}",
        "{\"remoteUrl\":\"https://registry.npmjs.org\",\"allowedRedirectHosts\":[\"*\"],"
            + "\"outboundProxyType\":\"HTTP\",\"outboundProxyHost\":\"proxy.example\",\"outboundProxyPort\":3128}")) {
      var service = service(new StubRepositoryDao(repository(1L)));
      var proxy = mapper.readValue(settings, ProxySettings.class);
      assertThrows(RepositoryValidationException.class, () -> service.create(new CreateCommand(
          "invalid", "npm-proxy", true, "default", true, null, proxy, null, null, null, null)));
    }
  }

  @Test
  void nugetNtlmSettingsRoundTripPreservePasswordAndReachRuntime() throws Exception {
    StubRepositoryDao repositories = new StubRepositoryDao(repository(1L));
    ProxiedHttpClientFactory factory = mock(ProxiedHttpClientFactory.class);
    RepositoryService service = service(repositories, factory);
    var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
    ProxySettings settings = mapper.readValue("""
        {"remoteUrl":"https://api.nuget.org/v3/index.json", "remoteAuthenticationType":"ntlm",
         "remoteUsername":"User", "remotePassword":"Password", "remoteNtlmDomain":"Domain",
         "remoteNtlmHost":"KKREPO"}
        """, ProxySettings.class);
    RepositoryView created = service.create(new CreateCommand("ntlm-feed", "nuget-proxy", true,
        "default", false, null, settings, null, null, null, null));
    assertEquals("ntlm", created.proxy().remoteAuthenticationType());
    assertEquals("Domain", created.proxy().remoteNtlmDomain());
    assertEquals("KKREPO", created.proxy().remoteNtlmHost());
    assertNull(created.proxy().remotePassword());
    assertEquals(true, created.proxy().remotePasswordConfigured());
    var runtime = new RepositoryRuntimeRegistry(repositories, 0).resolve("ntlm-feed").orElseThrow();
    assertEquals("Password", runtime.ntlmCredentials().password());
    var request = com.github.klboke.kkrepo.server.runtime.proxy.HttpRemoteFetcher.Request
        .get("https://api.nuget.org/v3-flatcontainer/test/index.json").withRepository(runtime);
    assertEquals(runtime.ntlmCredentials(), request.ntlmCredentials());
    assertNull(request.authorizationHeader(), "NTLM must not preemptively transmit a Basic password");
    assertEquals(runtime.ntlmCredentials(), request.withAccept("application/json")
        .withConditional("etag", null).withTimeoutProfile(
            com.github.klboke.kkrepo.server.runtime.proxy.HttpRemoteFetcher.TimeoutProfile.METADATA).ntlmCredentials());
    assertNull(com.github.klboke.kkrepo.server.runtime.proxy.HttpRemoteFetcher.Request
        .get("https://other.example/index.json").withRepository(runtime).ntlmCredentials());
    assertNull(com.github.klboke.kkrepo.server.runtime.proxy.HttpRemoteFetcher.Request
        .get(runtime.proxyRemoteUrl()).withRepository(runtime, false).ntlmCredentials());
    RepositoryView updated = service.update("ntlm-feed", new UpdateCommand(true, null, null,
        null, new ProxySettings(null, null, null, null), null, null, null, null));
    assertEquals("ntlm", updated.proxy().remoteAuthenticationType());
    assertEquals("Domain", updated.proxy().remoteNtlmDomain());
    assertEquals(true, updated.proxy().remotePasswordConfigured());
    ProxySettings clear = mapper.readValue("""
        {"remoteAuthenticationType":"auto", "remoteNtlmDomain":"", "remoteNtlmHost":"",
         "remotePasswordConfigured":false}
        """, ProxySettings.class);
    RepositoryView cleared = service.update("ntlm-feed", new UpdateCommand(true, null, null,
        null, clear, null, null, null, null));
    assertEquals("auto", cleared.proxy().remoteAuthenticationType());
    assertNull(cleared.proxy().remoteNtlmDomain());
    assertEquals(false, cleared.proxy().remotePasswordConfigured());
    verify(factory).invalidateNtlm("ntlm-feed");
  }

  @Test
  void rejectsUnsupportedOrIncompleteNtlmAuthentication() throws Exception {
    var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
    for (String extra : List.of(
        "\"remoteAuthenticationType\":\"kerberos\"",
        "\"remoteAuthenticationType\":\"ntlm\"",
        "\"remoteAuthenticationType\":\"ntlm\",\"remoteUsername\":\"User\"",
        "\"remoteAuthenticationType\":\"ntlm\",\"remoteUsername\":\"User\",\"remotePassword\":\"secret\",\"remoteBearerToken\":\"token\"")) {
      ProxySettings settings = mapper.readValue("{\"remoteUrl\":\"https://api.nuget.org/v3/index.json\"," + extra + "}",
          ProxySettings.class);
      RepositoryService service = service(new StubRepositoryDao(repository(1L)));
      assertThrows(RepositoryValidationException.class, () -> service.create(new CreateCommand(
          "ntlm-feed", "nuget-proxy", true, "default", false, null, settings, null, null, null, null)));
    }
  }

  @Test
  void helmGroupAcceptsOrderedHostedAndNestedGroupMembers() {
    RepositoryRecord hosted = helmRepository(61L, "helm-private", RepositoryType.HOSTED);
    RepositoryRecord nested = helmRepository(62L, "helm-upstreams", RepositoryType.GROUP);
    StubRepositoryDao repositories = new StubRepositoryDao(hosted, nested);
    repositories.replaceMembers(62L, List.of(61L));
    RepositoryService service = service(repositories);

    RepositoryView created = service.create(new CreateCommand(
        "helm-all", "helm-group", true, "default", true,
        null, null, null, null, null,
        new GroupSettings(List.of("helm-private", "helm-upstreams"))));

    assertEquals(RepositoryFormat.HELM, created.format());
    assertEquals(RepositoryType.GROUP, created.type());
    assertEquals(List.of("helm-private", "helm-upstreams"), created.group().memberNames());
    assertEquals(List.of(61L, 62L), repositories.membersByGroupId.get(100L));
  }

  @Test
  void helmMemberAndGroupConfigurationChangesUseDurableGroupInvalidation() {
    RepositoryRecord hosted = helmRepository(61L, "helm-private", RepositoryType.HOSTED);
    RepositoryRecord group = helmRepository(62L, "helm-all", RepositoryType.GROUP);
    StubRepositoryDao repositories = new StubRepositoryDao(hosted, group);
    repositories.replaceMembers(62L, List.of(61L));
    HelmGroupIndexCache helmGroupIndexCache = mock(HelmGroupIndexCache.class);
    RepositoryService service = service(repositories);
    service.setHelmGroupIndexCache(helmGroupIndexCache);

    service.update("helm-private", new UpdateCommand(
        false, null, null, null, null, null, null, null, null, null, null, null));
    service.update("helm-all", new UpdateCommand(
        false, null, null, null, null, null, null, null, null, null, null, null));
    service.replaceMembers("helm-all", List.of("helm-private"));

    verify(helmGroupIndexCache).invalidateMemberAfterCommit(61L);
    verify(helmGroupIndexCache, org.mockito.Mockito.times(2)).invalidateGroupAfterCommit(62L);
  }

  @Test
  void conanManifestOverridesPersistRoundTripPreserveAndResetWithoutRestart() throws Exception {
    StubRepositoryDao repositories = new StubRepositoryDao(repository(1L));
    RepositoryService service = service(repositories);
    var json = new com.fasterxml.jackson.databind.ObjectMapper();
    RepositoryView created = service.create(json.readValue("""
        {"name":"conan-sdk","recipe":"conan-hosted","blobStoreName":"default",
         "hosted":{"writePolicy":"ALLOW"},
         "conan":{"manifestMaxEntries":7922,"manifestMaxBytes":16777216}}
        """, CreateCommand.class));
    assertEquals(7922, created.conan().manifestMaxEntries());
    assertEquals(16777216, created.conan().manifestMaxBytes());
    assertEquals(created.conan(), service.update("conan-sdk",
        json.readValue("{\"online\":false}", UpdateCommand.class)).conan());
    RepositoryView inheritedBytes = service.update("conan-sdk", json.readValue("""
        {"conan":{"manifestMaxEntries":9000,"manifestMaxBytes":null}}
        """, UpdateCommand.class));
    assertEquals(9000, inheritedBytes.conan().manifestMaxEntries());
    assertNull(inheritedBytes.conan().manifestMaxBytes());
    RepositoryView cleared = service.update("conan-sdk",
        json.readValue("{\"conan\":{}}", UpdateCommand.class));
    assertNull(cleared.conan().manifestMaxEntries());
    assertNull(cleared.conan().manifestMaxBytes());
    // Another service sees the persisted reset, rather than a process-local settings map.
    assertEquals(cleared.conan(), service(repositories).get("conan-sdk").conan());
    for (String invalid : List.of(
        "{\"conan\":{\"manifestMaxEntries\":0}}",
        "{\"conan\":{\"manifestMaxEntries\":-1}}",
        "{\"conan\":{\"manifestMaxBytes\":0}}",
        "{\"conan\":{\"manifestMaxBytes\":2147483647}}")) {
      UpdateCommand command = json.readValue(invalid, UpdateCommand.class);
      assertThrows(RepositoryValidationException.class, () -> service.update("conan-sdk", command));
    }
    assertThrows(RepositoryValidationException.class, () -> service.create(json.readValue("""
        {"name":"conan-all","recipe":"conan-group","blobStoreName":"default",
         "conan":{"manifestMaxEntries":9000}}
        """, CreateCommand.class)));
  }

  @Test
  void yumDepthChangesEnqueueRebuildButOrdinarySavesDoNot() {
    StubRepositoryDao repositories = new StubRepositoryDao(repository(1L));
    RepositoryService service = service(repositories);
    RepositoryIndexRebuildDao queue = mock(RepositoryIndexRebuildDao.class);
    service.setIndexRebuildDao(queue);
    RepositoryView defaulted = service.create(new CreateCommand(
        "yum-default", "yum-hosted", true, "default", true,
        new HostedSettings("ALLOW", null, null), null, null, null, null, null));
    assertEquals(0, defaulted.yum().repodataDepth());
    assertEquals("PERMISSIVE", defaulted.yum().deployPolicy());
    RepositoryView nested = service.create(new CreateCommand(
        "yum-nested", "yum-hosted", true, "default", true,
        new HostedSettings("ALLOW", null, null), null, null, null, null, null, null, null, null,
        new YumSettings(1)));
    assertEquals(1, nested.yum().repodataDepth());
    RepositoryView strict = service.update("yum-nested", new UpdateCommand(
        null, null, null, null, null, null, null, null, null, null, null, null, new YumSettings(null, "strict")));
    assertEquals(new YumSettings(1, "STRICT"), strict.yum());
    service.update("yum-default", new UpdateCommand(
        false, null, null, new HostedSettings("ALLOW_ONCE", null, null), null, null, null, null, null));
    org.mockito.Mockito.verifyNoInteractions(queue);
    RepositoryView updated = service.update("yum-nested", new UpdateCommand(
        null, null, null, null, null, null, null, null, null, null, null, null, new YumSettings(2)));
    assertEquals(new YumSettings(2, "STRICT"), updated.yum());
    RepositoryView preserved = service.update("yum-nested", new UpdateCommand(
        null, null, null, null, null, null, null, null, null));
    assertEquals(2, preserved.yum().repodataDepth());
    service.update("yum-nested", new UpdateCommand(
        false, null, null, new HostedSettings("ALLOW_ONCE", null, null), null, null, null, null,
        null, null, null, null, new YumSettings(2)));
    assertThrows(RepositoryValidationException.class, () -> service.update("yum-nested", new UpdateCommand(
        null, null, null, null, null, null, null, null, null, null, null, null, new YumSettings(-1))));
    verify(queue).enqueue(nested.id(), RepositoryIndexRebuildDao.YUM_METADATA);
    org.mockito.Mockito.verifyNoMoreInteractions(queue);
  }

  @Test
  void legacyYumSettingsAreInitializedAndRebuiltOnlyOnFirstSave() {
    for (Map<String, Object> attributes : List.<Map<String, Object>>of(
        Map.of(), Map.of("sourceRepository", Map.of("yum", Map.of("repodataDepth", 1))))) {
      var legacy = new RepositoryRecord(71L, "yum-legacy", RepositoryFormat.YUM,
          RepositoryType.HOSTED, "yum-hosted", true, 1L, null, null, null, null, "ALLOW", true,
          attributes);
      var repositories = new StubRepositoryDao(legacy);
      RepositoryService service = service(repositories);
      RepositoryIndexRebuildDao queue = mock(RepositoryIndexRebuildDao.class);
      service.setIndexRebuildDao(queue);
      var unchanged = new UpdateCommand(null, null, null, null, null, null, null, null, null);

      int expectedDepth = attributes.isEmpty() ? 0 : 1;
      assertEquals(expectedDepth, service.update("yum-legacy", unchanged).yum().repodataDepth());
      assertEquals(Map.of("repodataDepth", expectedDepth, "deployPolicy", "PERMISSIVE"),
          repositories.findByName("yum-legacy").orElseThrow().attributes().get("yum"));
      // A second service represents another replica reading the persisted initialization.
      RepositoryService sibling = service(repositories);
      sibling.setIndexRebuildDao(queue);
      assertEquals(expectedDepth, sibling.update("yum-legacy", unchanged).yum().repodataDepth());
      service.update("yum-legacy", unchanged);
      verify(queue).enqueue(legacy.id(), RepositoryIndexRebuildDao.YUM_METADATA);
      org.mockito.Mockito.verifyNoMoreInteractions(queue);
    }
  }

  @Test
  void pypiProxyRemoteIndexPathDefaultsPreservesEmptyAndRoundTripsUpdates() {
    StubRepositoryDao repositories = new StubRepositoryDao(repository(1L));
    RepositoryService service = service(repositories);

    RepositoryView defaulted = service.create(new CreateCommand(
        "pypi-default", "pypi-proxy", true, "default", true, null,
        new ProxySettings("https://pypi.org/", 60, 30, true),
        null, null, null, null, null, null, null));
    assertEquals("/simple", defaulted.pypi().indexPath());

    RepositoryView rootIndex = service.create(new CreateCommand(
        "pypi-root", "pypi-proxy", true, "default", true, null,
        new ProxySettings("https://download.pytorch.org/whl/cpu/", 60, 30, true),
        null, null, null, null, null, null, new PypiSettings("")));
    assertEquals("", rootIndex.pypi().indexPath());
    assertEquals("", ((Map<?, ?>) repositories.findByName("pypi-root").orElseThrow().attributes()
        .get("pypi")).get("indexPath"));

    RepositoryView updated = service.update("pypi-root", new UpdateCommand(
        true, null, null, null, null, null, null, null, null, null, null,
        new PypiSettings(" custom/simple/ ")));
    assertEquals("/custom/simple", updated.pypi().indexPath());

    assertThrows(RepositoryValidationException.class, () -> service.update(
        "pypi-root", new UpdateCommand(
            true, null, null, null, null, null, null, null, null, null, null,
            new PypiSettings("/../private"))));
  }

  @Test
  void rHostedLifecycleInitializesNamespaceAndDeletesProtocolState() {
    StubRepositoryDao repositories = new StubRepositoryDao(repository(1L));
    RRegistryDao registry = mock(RRegistryDao.class);
    RepositoryService service = service(repositories);
    service.setRRegistry(registry);

    RepositoryView created = service.create(new CreateCommand(
        "cran-hosted", "r-hosted", true, "default", true,
        new HostedSettings("ALLOW", null, null), null, null, null, null, null));

    assertEquals(RepositoryFormat.R, created.format());
    verify(registry).ensureSuite(
        org.mockito.ArgumentMatchers.eq(100L),
        org.mockito.ArgumentMatchers.eq("src/contrib"),
        org.mockito.ArgumentMatchers.any());

    service.delete("cran-hosted");
    verify(registry).deleteRepositoryState(100L);
    assertTrue(repositories.findByName("cran-hosted").isEmpty());
  }

  @Test
  void rGroupCreationIsLazyAndMemberReplacementDirtiesDurableSnapshot() {
    StubRepositoryDao repositories = new StubRepositoryDao(
        rHostedRepository(71L, "cran-first"),
        rHostedRepository(72L, "cran-second"));
    RRegistryDao registry = mock(RRegistryDao.class);
    RepositoryService service = service(repositories);
    service.setRRegistry(registry);

    RepositoryView created = service.create(new CreateCommand(
        "cran-root", "r-group", true, "default", true,
        null, null, null, null, null,
        new GroupSettings(List.of("cran-first", "cran-second"))));

    assertEquals(List.of("cran-first", "cran-second"), created.group().memberNames());
    assertEquals(List.of(71L, 72L), repositories.membersByGroupId.get(100L));
    verify(registry).ensureSuite(
        org.mockito.ArgumentMatchers.eq(100L),
        org.mockito.ArgumentMatchers.eq("src/contrib"),
        org.mockito.ArgumentMatchers.any());
    verify(registry, org.mockito.Mockito.never()).markSuiteDirty(
        org.mockito.ArgumentMatchers.anyLong(),
        org.mockito.ArgumentMatchers.anyString(),
        org.mockito.ArgumentMatchers.any());

    List<String> namespaces = List.of("src/contrib", "bin/windows/contrib/4.5",
        "bin/macosx/big-sur-arm64/contrib/4.5",
        "bin/linux/noble-x86_64/4.5/src/contrib");
    when(registry.listSuites(100L)).thenReturn(namespaces.stream()
        .map(namespace -> new RRegistryDao.SuiteState(
            100L, namespace, 1L, Instant.EPOCH, 1L, 1, Instant.EPOCH, null, null, Instant.EPOCH))
        .toList());
    RepositoryView updated = service.replaceMembers(
        "cran-root", List.of("cran-second", "cran-first"));
    assertEquals(List.of("cran-second", "cran-first"), updated.group().memberNames());
    assertEquals(List.of(72L, 71L), repositories.membersByGroupId.get(100L));
    for (String namespace : namespaces) {
      verify(registry).markSuiteDirty(
          org.mockito.ArgumentMatchers.eq(100L),
          org.mockito.ArgumentMatchers.eq(namespace),
          org.mockito.ArgumentMatchers.any());
    }
  }

  @Test
  void updatingRMemberInvalidatesEveryContainingGroupTransitively() {
    StubRepositoryDao repositories = new StubRepositoryDao(
        rHostedRepository(81L, "cran-hosted"),
        rGroupRepository(82L, "cran-nested"),
        rGroupRepository(83L, "cran-root"));
    repositories.replaceMembers(82L, List.of(81L));
    repositories.replaceMembers(83L, List.of(82L));
    RRegistryDao registry = mock(RRegistryDao.class);
    String binaryNamespace = "bin/windows/contrib/4.5";
    for (long repositoryId : List.of(81L, 82L, 83L)) {
      when(registry.listSuites(repositoryId)).thenReturn(List.of(new RRegistryDao.SuiteState(
          repositoryId, binaryNamespace, 1L, Instant.EPOCH, 1L, 1,
          Instant.EPOCH, null, null, Instant.EPOCH)));
    }
    RepositoryService service = service(repositories);
    service.setRRegistry(registry);

    service.update("cran-hosted",
        new UpdateCommand(false, null, null, null, null, null, null, null, null));

    for (long repositoryId : List.of(81L, 82L, 83L)) {
      verify(registry, org.mockito.Mockito.atLeastOnce()).markSuiteDirty(
          org.mockito.ArgumentMatchers.eq(repositoryId),
          org.mockito.ArgumentMatchers.eq(binaryNamespace),
          org.mockito.ArgumentMatchers.any());
    }

    verify(registry, org.mockito.Mockito.atLeastOnce()).markSuiteDirty(
        org.mockito.ArgumentMatchers.eq(81L),
        org.mockito.ArgumentMatchers.eq("src/contrib"),
        org.mockito.ArgumentMatchers.any());
    verify(registry).markSuiteDirty(
        org.mockito.ArgumentMatchers.eq(82L),
        org.mockito.ArgumentMatchers.eq("src/contrib"),
        org.mockito.ArgumentMatchers.any());
    verify(registry).markSuiteDirty(
        org.mockito.ArgumentMatchers.eq(83L),
        org.mockito.ArgumentMatchers.eq("src/contrib"),
        org.mockito.ArgumentMatchers.any());
  }

  @Test
  void alpineHostedDefaultsRoundTripAndInitializeEveryNamespace() {
    StubRepositoryDao repositories = new StubRepositoryDao(repository(1L));
    AlpineRegistryDao registry = mock(AlpineRegistryDao.class);
    RepositoryService service = service(repositories);
    service.setAlpineRegistry(registry);

    RepositoryView created = service.create(new CreateCommand(
        "alpine-hosted", "alpine-hosted", null, "default", null,
        new HostedSettings("ALLOW", null, null), null, null, null, null, null, null, null));

    assertEquals(List.of("v3.23"), created.alpine().distributions());
    assertEquals(List.of("main"), created.alpine().channels());
    assertEquals(List.of("x86_64", "aarch64"), created.alpine().architectures());
    assertEquals("RESIGN", created.alpine().metadataMode());
    assertEquals(true, created.alpine().verifyUpstreamSignatures());
    assertEquals(true, created.alpine().staleIfError());
    assertEquals("alpine-hosted.rsa.pub", created.alpine().keyFilename());
    assertEquals("RSA", created.alpine().signatureType());
    assertEquals("kkRepo Alpine repository", created.alpine().description());
    verify(registry).ensureSuite(
        org.mockito.ArgumentMatchers.eq(100L),
        org.mockito.ArgumentMatchers.eq("v3.23/main/x86_64"),
        org.mockito.ArgumentMatchers.any());
    verify(registry).ensureSuite(
        org.mockito.ArgumentMatchers.eq(100L),
        org.mockito.ArgumentMatchers.eq("v3.23/main/aarch64"),
        org.mockito.ArgumentMatchers.any());
  }

  @Test
  void alpineProxyNormalizesCustomSettingsAndStoredFallbacks() {
    StubRepositoryDao repositories = new StubRepositoryDao(repository(1L));
    RepositoryService service = service(repositories);
    ArrayList<String> keys = new ArrayList<>();
    keys.add(" public-one ");
    keys.add(null);
    keys.add(" ");
    keys.add("public-one");

    RepositoryView custom = service.create(new CreateCommand(
        "alpine-proxy", "alpine-proxy", true, "default", true, null,
        new ProxySettings("https://dl-cdn.alpinelinux.org/alpine/", 60, 30, true),
        null, null, null, null, null,
        new AlpineSettings(
            List.of(" V3.23 ", "v3.23"), List.of(" Community "),
            List.of(" AARCH64 ", "aarch64"), " passthrough ", false, null,
            " custom.rsa.pub ", " rsa256 ", " Mirror ", keys)));

    assertEquals(List.of("v3.23"), custom.alpine().distributions());
    assertEquals(List.of("community"), custom.alpine().channels());
    assertEquals(List.of("aarch64"), custom.alpine().architectures());
    assertEquals("PASSTHROUGH", custom.alpine().metadataMode());
    assertEquals(false, custom.alpine().verifyUpstreamSignatures());
    assertEquals(true, custom.alpine().staleIfError());
    assertEquals("custom.rsa.pub", custom.alpine().keyFilename());
    assertEquals("RSA256", custom.alpine().signatureType());
    assertEquals("Mirror", custom.alpine().description());
    assertEquals(List.of("public-one"), custom.alpine().upstreamPublicKeys());

    Map<String, Object> attributes = new LinkedHashMap<>();
    attributes.put("recipe", "alpine-hosted");
    attributes.put("alpine", Map.of(
        "distributions", "not-a-list",
        "channels", 42,
        "architectures", true));
    String longName = "a".repeat(170);
    RepositoryRecord malformedStored = new RepositoryRecord(
        91L, longName, RepositoryFormat.ALPINE, RepositoryType.HOSTED, "alpine-hosted",
        true, 1L, null, null, null, null, "ALLOW", true, attributes);
    RepositoryView fallback = service(new StubRepositoryDao(malformedStored)).get(longName);
    assertEquals(List.of("v3.23"), fallback.alpine().distributions());
    assertEquals(List.of("main"), fallback.alpine().channels());
    assertEquals(List.of("x86_64", "aarch64"), fallback.alpine().architectures());
    assertEquals("a".repeat(160) + ".rsa.pub", fallback.alpine().keyFilename());
  }

  @Test
  void alpineSettingsRejectUnsafeAndIncompatibleConfigurations() {
    AlpineSettings valid = alpineSettings("RESIGN", true, List.of());
    assertInvalidAlpine(RepositoryType.HOSTED, true,
        alpineSettings("PASSTHROUGH", true, List.of()));
    assertInvalidAlpine(RepositoryType.PROXY, true,
        alpineSettings("OTHER", true, List.of("key")));
    assertInvalidAlpine(RepositoryType.HOSTED, true,
        new AlpineSettings(valid.distributions(), valid.channels(), valid.architectures(),
            "RESIGN", false, true, valid.keyFilename(), valid.signatureType(),
            valid.description(), List.of()));
    assertInvalidAlpine(RepositoryType.HOSTED, true,
        new AlpineSettings(valid.distributions(), valid.channels(), valid.architectures(),
            "RESIGN", true, true, "../bad.rsa.pub", "RSA", "fixture", List.of()));
    assertInvalidAlpine(RepositoryType.HOSTED, true,
        new AlpineSettings(valid.distributions(), valid.channels(), valid.architectures(),
            "RESIGN", true, true, "key.rsa.pub", "DSA", "fixture", List.of()));
    assertInvalidAlpine(RepositoryType.HOSTED, true,
        new AlpineSettings(valid.distributions(), valid.channels(), valid.architectures(),
            "RESIGN", true, true, "key.rsa.pub", "unknown", "fixture", List.of()));
    assertInvalidAlpine(RepositoryType.HOSTED, true,
        new AlpineSettings(valid.distributions(), valid.channels(), valid.architectures(),
            "RESIGN", true, true, "key.rsa.pub", "RSA", "bad\ndescription", List.of()));
    assertInvalidAlpine(RepositoryType.HOSTED, true,
        new AlpineSettings(valid.distributions(), valid.channels(), valid.architectures(),
            "RESIGN", true, true, "key.rsa.pub", "RSA", "x".repeat(256), List.of()));
    assertInvalidAlpine(RepositoryType.HOSTED, true,
        new AlpineSettings(valid.distributions(), valid.channels(), valid.architectures(),
            "RESIGN", true, true, "key.rsa.pub", "RSA", "fixture", List.of("public")));
    assertInvalidAlpine(RepositoryType.PROXY, true,
        new AlpineSettings(valid.distributions(), valid.channels(), valid.architectures(),
            "PASSTHROUGH", false, true, "key.rsa.pub", "RSA", "fixture",
            List.of("x".repeat(65_537))));
    assertInvalidAlpine(RepositoryType.HOSTED, true,
        new AlpineSettings(List.of("bad/name"), valid.channels(), valid.architectures(),
            "RESIGN", true, true, "key.rsa.pub", "RSA", "fixture", List.of()));
    assertInvalidAlpine(RepositoryType.HOSTED, true,
        new AlpineSettings(valid.distributions(), List.of("bad/name"), valid.architectures(),
            "RESIGN", true, true, "key.rsa.pub", "RSA", "fixture", List.of()));
    assertInvalidAlpine(RepositoryType.HOSTED, true,
        new AlpineSettings(valid.distributions(), valid.channels(), List.of("bad/name"),
            "RESIGN", true, true, "key.rsa.pub", "RSA", "fixture", List.of()));
    ArrayList<String> withNull = new ArrayList<>();
    withNull.add(null);
    assertInvalidAlpine(RepositoryType.HOSTED, true,
        new AlpineSettings(withNull, valid.channels(), valid.architectures(),
            "RESIGN", true, true, "key.rsa.pub", "RSA", "fixture", List.of()));
    List<String> tooMany = java.util.stream.IntStream.range(0, 65)
        .mapToObj(value -> "v" + value).toList();
    assertInvalidAlpine(RepositoryType.HOSTED, true,
        new AlpineSettings(tooMany, valid.channels(), valid.architectures(),
            "RESIGN", true, true, "key.rsa.pub", "RSA", "fixture", List.of()));
    assertInvalidAlpine(RepositoryType.PROXY, true,
        alpineSettings("RESIGN", true, List.of()));
    assertInvalidAlpine(RepositoryType.PROXY, true,
        alpineSettings("RESIGN", false, List.of("public")));
  }

  @Test
  void alpineUpdatesAndGroupMembershipInvalidateNestedSnapshots() {
    RepositoryRecord hosted = alpineRepository(
        70L, "alpine-hosted", RepositoryType.HOSTED, List.of());
    RepositoryRecord group = alpineRepository(
        71L, "alpine-group", RepositoryType.GROUP, List.of());
    RepositoryRecord parent = alpineRepository(
        72L, "alpine-parent", RepositoryType.GROUP, List.of());
    StubRepositoryDao repositories = new StubRepositoryDao(hosted, group, parent);
    repositories.membersByGroupId.put(group.id(), List.of(hosted.id()));
    repositories.membersByGroupId.put(parent.id(), List.of(group.id()));
    AlpineRegistryDao registry = mock(AlpineRegistryDao.class);
    when(registry.listSuites(70L)).thenReturn(List.of(suite(70L)));
    when(registry.listSuites(71L)).thenReturn(List.of(suite(71L)));
    when(registry.listSuites(72L)).thenReturn(List.of(suite(72L)));
    RepositoryService service = service(repositories);
    service.setAlpineRegistry(registry);

    RepositoryView updated = service.update("alpine-hosted", new UpdateCommand(
        false, null, null, null, null, null, null, null, null, null,
        new AlpineSettings(null, List.of("community"), null, null, null, null,
            null, null, "updated", null)));
    assertEquals(List.of("v3.23"), updated.alpine().distributions());
    assertEquals(List.of("community"), updated.alpine().channels());
    assertEquals(List.of("x86_64"), updated.alpine().architectures());
    assertEquals("updated", updated.alpine().description());
    verify(registry, org.mockito.Mockito.atLeastOnce()).markSuiteDirty(
        org.mockito.ArgumentMatchers.eq(70L),
        org.mockito.ArgumentMatchers.eq("v3.23/main/x86_64"),
        org.mockito.ArgumentMatchers.any());
    verify(registry, org.mockito.Mockito.atLeastOnce()).markSuiteDirty(
        org.mockito.ArgumentMatchers.eq(71L),
        org.mockito.ArgumentMatchers.eq("v3.23/main/x86_64"),
        org.mockito.ArgumentMatchers.any());
    verify(registry, org.mockito.Mockito.atLeastOnce()).markSuiteDirty(
        org.mockito.ArgumentMatchers.eq(72L),
        org.mockito.ArgumentMatchers.eq("v3.23/main/x86_64"),
        org.mockito.ArgumentMatchers.any());

    RepositoryView replaced = service.replaceMembers(
        "alpine-group", List.of("alpine-hosted"));
    assertEquals(List.of("alpine-hosted"), replaced.group().memberNames());
  }

  @Test
  void alpineRepositoryDeletionRemovesDurableProtocolState() {
    StubRepositoryDao repositories = new StubRepositoryDao(
        alpineRepository(73L, "alpine-hosted", RepositoryType.HOSTED, List.of()));
    AlpineRegistryDao registry = mock(AlpineRegistryDao.class);
    RepositoryService service = service(repositories);
    service.setAlpineRegistry(registry);

    service.delete("alpine-hosted");

    verify(registry).deleteRepositoryState(73L);
  }

  @Test
  void alpineResignProxyCanStayOfflineUntilUpstreamTrustIsConfigured() {
    StubRepositoryDao repositories = new StubRepositoryDao(repository(1L));
    RepositoryService service = service(repositories);
    AlpineSettings staged = new AlpineSettings(
        List.of("v3.23"), List.of("main"), List.of("x86_64"),
        "RESIGN", true, true, "alpine-proxy.rsa.pub", "RSA", "Migrated", List.of());

    RepositoryView created = service.create(new CreateCommand(
        "alpine-proxy", "alpine-proxy", false, "default", true,
        null, new ProxySettings("https://dl-cdn.alpinelinux.org/alpine/", 60, 30, true),
        null, null, null, null, null, staged));

    assertEquals(false, created.online());
    assertEquals("RESIGN", created.alpine().metadataMode());
    assertEquals(List.of(), created.alpine().upstreamPublicKeys());
    assertThrows(RepositoryValidationException.class, () -> service.update(
        "alpine-proxy",
        new UpdateCommand(true, null, null, null, null, null, null, null, null, null, null)));

    RepositoryView activated = service.update("alpine-proxy", new UpdateCommand(
        true, null, null, null, null, null, null, null, null, null,
        new AlpineSettings(null, null, null, null, null, null, null, null, null,
            List.of("-----BEGIN PUBLIC KEY-----\nfixture\n-----END PUBLIC KEY-----"))));
    assertEquals(true, activated.online());
    assertEquals(1, activated.alpine().upstreamPublicKeys().size());
  }

  @Test
  void aptHostedDefaultsRoundTripAndInitializeDurableSuite() {
    StubRepositoryDao repositories = new StubRepositoryDao(repository(1L));
    AptRegistryDao aptRegistry = mock(AptRegistryDao.class);
    RepositoryService service = service(repositories);
    service.setAptRegistry(aptRegistry);

    RepositoryView created = service.create(new CreateCommand(
        "apt-hosted", "apt-hosted", null, "default", null,
        new HostedSettings("ALLOW", null, null), null, null, null, null, null, null));

    assertEquals("stable", created.apt().distribution());
    assertEquals("main", created.apt().component());
    assertEquals(List.of("amd64"), created.apt().architectures());
    assertEquals(false, created.apt().flat());
    assertEquals(true, created.apt().enforceDistribution());
    assertEquals("RESIGN", created.apt().metadataMode());
    assertEquals(30, created.apt().validUntilDays());
    assertEquals("kkRepo", created.apt().origin());
    verify(aptRegistry).ensureSuite(org.mockito.ArgumentMatchers.eq(100L),
        org.mockito.ArgumentMatchers.eq("stable"), org.mockito.ArgumentMatchers.any());
  }

  @Test
  void aptProxyNormalizesCustomSettingsAndOmitsBlankDistributionByDefault() {
    StubRepositoryDao repositories = new StubRepositoryDao(repository(1L));
    RepositoryService service = service(repositories);
    RepositoryView custom = service.create(new CreateCommand(
        "apt-proxy", "apt-proxy", true, "default", true, null,
        new ProxySettings("https://deb.debian.org/debian/", 60, 30, true),
        null, null, null, null,
        new AptSettings(" bookworm ", " contrib ", List.of(" AMD64 ", "all", "amd64"),
            true, false, " passthrough ", null, " Debian ", " Mirror ")));
    assertEquals("bookworm", custom.apt().distribution());
    assertEquals("contrib", custom.apt().component());
    assertEquals(List.of("amd64", "all"), custom.apt().architectures());
    assertEquals("PASSTHROUGH", custom.apt().metadataMode());
    assertNull(custom.apt().validUntilDays());
    assertEquals("Debian", custom.apt().origin());
    assertEquals("Mirror", custom.apt().label());

    StubRepositoryDao defaults = new StubRepositoryDao(repository(1L));
    RepositoryView defaulted = service(defaults).create(new CreateCommand(
        "apt-proxy-default", "apt-proxy", true, "default", true, null,
        new ProxySettings("https://deb.debian.org/debian/", 60, 30, true),
        null, null, null, null, null));
    assertEquals("", defaulted.apt().distribution());
    assertEquals(false, defaulted.apt().enforceDistribution());
    assertEquals("PASSTHROUGH", defaulted.apt().metadataMode());
  }

  @Test
  void aptProxyWildcardSurvivesListingAndUpdatesWithoutRegisteringALiteralSuite() {
    StubRepositoryDao repositories = new StubRepositoryDao(repository(1L));
    AptRegistryDao registry = mock(AptRegistryDao.class);
    RepositoryService service = service(repositories);
    service.setAptRegistry(registry);
    RepositoryView created = service.create(new CreateCommand(
        "apt-proxy", "apt-proxy", true, "default", true, null,
        new ProxySettings("https://deb.debian.org/debian/", 60, 30, true),
        null, null, null, null,
        new AptSettings(" * ", null, null, false, null, null, null, null, null)));
    assertEquals("*", created.apt().distribution());
    assertFalse(created.apt().enforceDistribution());

    RepositoryService replica = service(repositories);
    replica.setAptRegistry(registry);
    assertEquals(2, replica.list().size());
    assertEquals(2, replica.settings().size());
    assertEquals(created.apt(), replica.get("apt-proxy").apt());
    RepositoryView updated = replica.update("apt-proxy", new UpdateCommand(
        true, null, null, null, null, null, null, null, null,
        new AptSettings(null, null, null, null, true, "RESIGN", null, null, null)));
    assertEquals("*", updated.apt().distribution());
    assertTrue(updated.apt().enforceDistribution());
    org.mockito.Mockito.verifyNoInteractions(registry);
  }

  @Test
  void migratedHostedWildcardStaysVisibleAndCanBeRepairedWithoutCreatingAStarSuite() {
    StubRepositoryDao repositories = new StubRepositoryDao(repository(1L), importedAptHosted("*"));
    AptRegistryDao registry = mock(AptRegistryDao.class);
    RepositoryService service = service(repositories);
    service.setAptRegistry(registry);

    assertEquals(2, service.list().size());
    assertEquals(2, service.summaries().size());
    assertEquals(2, service.settings().size());
    assertFalse(service.get("imported").online());
    assertEquals("*", service.get("imported").apt().distribution());
    RepositoryView saved = service.update("imported", new UpdateCommand(
        false, null, null, null, null, null, null, null, null,
        new AptSettings("*", null, null, null, null, null, null, "archive", null)));
    assertEquals("archive", saved.apt().origin());
    assertEquals("*", service(repositories).get("imported").apt().distribution());
    org.mockito.Mockito.verifyNoInteractions(registry);

    service.update("imported", aptDistribution("bookworm"));
    assertEquals("bookworm", service(repositories).get("imported").apt().distribution());
    verify(registry).ensureSuite(eq(63L), eq("bookworm"), any());
    verify(registry).markSuiteDirty(eq(63L), eq("bookworm"), any());
    assertThrows(RepositoryValidationException.class, () -> service.update("imported", aptDistribution("*")));
  }

  @Test
  void invalidImportedDistributionDoesNotBlockOtherRepositoriesOrBypassWriteValidation() {
    RepositoryService service = service(new StubRepositoryDao(repository(1L), importedAptHosted("bad/suite")));
    assertEquals(2, service.list().size());
    assertEquals("bad/suite", service.get("imported").apt().distribution());
    assertThrows(RepositoryValidationException.class, () -> service.update("imported", aptDistribution(null)));
    assertThrows(RepositoryValidationException.class, () -> service.update("imported", aptDistribution("book*")));
    assertEquals("stable", service.update("imported", aptDistribution("stable")).apt().distribution());
  }

  private static RepositoryRecord importedAptHosted(String distribution) {
    return new RepositoryRecord(
        63L, "imported", RepositoryFormat.APT, RepositoryType.HOSTED, "apt-hosted",
        false, 1L, null, null, null, null, "ALLOW", true,
        Map.of("apt", Map.of("distribution", distribution, "enforceDistribution", true)));
  }

  private static UpdateCommand aptDistribution(String distribution) {
    return new UpdateCommand(false, null, null, null, null, null, null, null, null,
        new AptSettings(distribution, null, null, null, null, null, null, null, null));
  }

  @Test
  void aptUpdatesMergeSettingsAndMarkOnlyLocallySignedSuitesDirty() {
    StubRepositoryDao hostedRepositories = new StubRepositoryDao(
        aptRepository(60L, "apt-hosted", RepositoryType.HOSTED, "RESIGN", true));
    AptRegistryDao hostedRegistry = mock(AptRegistryDao.class);
    RepositoryService hosted = service(hostedRepositories);
    hosted.setAptRegistry(hostedRegistry);
    RepositoryView updated = hosted.update("apt-hosted", new UpdateCommand(
        false, null, null, null, null, null, null, null, null,
        new AptSettings(null, "updates", null, null, null, null, null, null, null)));
    assertEquals("stable", updated.apt().distribution());
    assertEquals("updates", updated.apt().component());
    assertEquals(List.of("amd64", "arm64"), updated.apt().architectures());
    verify(hostedRegistry).ensureSuite(org.mockito.ArgumentMatchers.eq(60L),
        org.mockito.ArgumentMatchers.eq("stable"), org.mockito.ArgumentMatchers.any());
    verify(hostedRegistry).markSuiteDirty(org.mockito.ArgumentMatchers.eq(60L),
        org.mockito.ArgumentMatchers.eq("stable"), org.mockito.ArgumentMatchers.any());

    StubRepositoryDao proxyRepositories = new StubRepositoryDao(
        aptRepository(61L, "apt-proxy", RepositoryType.PROXY, "PASSTHROUGH", false));
    AptRegistryDao proxyRegistry = mock(AptRegistryDao.class);
    RepositoryService proxy = service(proxyRepositories);
    proxy.setAptRegistry(proxyRegistry);
    proxy.update("apt-proxy", new UpdateCommand(
        true, null, null, null, null, null, null, null, null, null));
    verify(proxyRegistry).ensureSuite(org.mockito.ArgumentMatchers.eq(61L),
        org.mockito.ArgumentMatchers.eq("stable"), org.mockito.ArgumentMatchers.any());
    verify(proxyRegistry, org.mockito.Mockito.never()).markSuiteDirty(
        org.mockito.ArgumentMatchers.anyLong(), org.mockito.ArgumentMatchers.anyString(),
        org.mockito.ArgumentMatchers.any());

    proxy.update("apt-proxy", new UpdateCommand(
        true, null, null, null, null, null, null, null, null,
        new AptSettings(null, null, null, null, null, "RESIGN", null, null, null)));
    verify(proxyRegistry).markSuiteDirty(org.mockito.ArgumentMatchers.eq(61L),
        org.mockito.ArgumentMatchers.eq("stable"), org.mockito.ArgumentMatchers.any());
  }

  @Test
  void aptSettingsRejectUnsafeOrIncompatibleConfigurations() {
    assertInvalidApt(RepositoryType.HOSTED,
        new AptSettings("*", "main", List.of("amd64"), false, true, "RESIGN", 1, "o", "l"));
    assertInvalidApt(RepositoryType.PROXY,
        new AptSettings("book*", "main", List.of("amd64"), false, false, null, null, "o", "l"));
    assertInvalidApt(RepositoryType.PROXY,
        new AptSettings("*", "*", List.of("amd64"), false, false, null, null, "o", "l"));
    assertInvalidApt(RepositoryType.HOSTED,
        new AptSettings(" ", "main", List.of("amd64"), false, true, "RESIGN", 1, "o", "l"));
    assertInvalidApt(RepositoryType.PROXY,
        new AptSettings("", "main", List.of("amd64"), false, true, "PASSTHROUGH", null, "o", "l"));
    assertInvalidApt(RepositoryType.HOSTED,
        new AptSettings("stable", "main", List.of("amd64"), true, true, "RESIGN", 1, "o", "l"));
    assertInvalidApt(RepositoryType.PROXY,
        new AptSettings("stable", "main", List.of("amd64"), true, true, "RESIGN", 1, "o", "l"));
    assertInvalidApt(RepositoryType.HOSTED,
        new AptSettings("stable", "main", List.of("amd64"), false, true, "PASSTHROUGH", 1, "o", "l"));
    assertInvalidApt(RepositoryType.PROXY,
        new AptSettings("stable", "main", List.of("amd64"), false, true, "OTHER", 1, "o", "l"));
    assertInvalidApt(RepositoryType.HOSTED,
        new AptSettings("stable", "main", List.of("amd64"), false, true, "RESIGN", -1, "o", "l"));
    assertInvalidApt(RepositoryType.HOSTED,
        new AptSettings("stable", "main", List.of(""), false, true, "RESIGN", 1, "o", "l"));
    assertInvalidApt(RepositoryType.HOSTED,
        new AptSettings("bad/name", "main", List.of("amd64"), false, true, "RESIGN", 1, "o", "l"));
    assertInvalidApt(RepositoryType.HOSTED,
        new AptSettings("stable", "bad/name", List.of("amd64"), false, true, "RESIGN", 1, "o", "l"));
    assertInvalidApt(RepositoryType.HOSTED,
        new AptSettings("stable", "main", List.of("amd64"), false, true, "RESIGN", 1,
            "bad\norigin", "l"));
    assertInvalidApt(RepositoryType.HOSTED,
        new AptSettings("stable", "main", List.of("amd64"), false, true, "RESIGN", 1,
            "o", "x".repeat(129)));
  }

  @Test
  void aptRepositoryDeletionRemovesDurableProtocolState() {
    StubRepositoryDao repositories = new StubRepositoryDao(
        aptRepository(62L, "apt-hosted", RepositoryType.HOSTED, "RESIGN", true));
    AptRegistryDao registry = mock(AptRegistryDao.class);
    RepositoryService service = service(repositories);
    service.setAptRegistry(registry);
    service.delete("apt-hosted");
    verify(registry).deleteRepositoryState(62L);
  }

  @Test
  void updateRejectsBlobStoreChange() {
    StubRepositoryDao repositories = new StubRepositoryDao(repository(1L));
    RepositoryService service = service(repositories);

    RepositoryValidationException thrown = assertThrows(RepositoryValidationException.class,
        () -> service.update("maven-releases",
            new UpdateCommand(true, "v2", null, null, null, null, null, null, null)));

    assertEquals("blobStoreName cannot be changed after repository creation", thrown.getMessage());
    assertNull(repositories.updated);
  }

  @Test
  void updateAllowsSameBlobStoreNameForExistingClients() {
    StubRepositoryDao repositories = new StubRepositoryDao(repository(1L));
    RepositoryService service = service(repositories);

    RepositoryView updated = service.update("maven-releases",
        new UpdateCommand(false, "default", null, null, null, null, null, null, null));

    assertEquals("default", updated.blobStoreName());
    assertEquals(1L, repositories.updated.blobStoreId());
    assertEquals(false, repositories.updated.online());
  }

  @Test
  void updateKeepsBlobStoreWhenPayloadOmitsIt() {
    StubRepositoryDao repositories = new StubRepositoryDao(repository(1L));
    RepositoryService service = service(repositories);

    RepositoryView updated = service.update("maven-releases",
        new UpdateCommand(false, null, null, null, null, null, null, null, null));

    assertEquals("default", updated.blobStoreName());
    assertEquals(1L, repositories.updated.blobStoreId());
  }

  @Test
  void invalidatingAGroupReachesNestedAndSharedProxiesOnceWithoutFlushingUnrelatedMembers() {
    var repositories = new StubRepositoryDao(
        helmRepository(61L, "local", RepositoryType.HOSTED),
        helmRepository(62L, "shared", RepositoryType.PROXY),
        helmRepository(63L, "nested", RepositoryType.GROUP),
        helmRepository(64L, "all", RepositoryType.GROUP),
        helmRepository(65L, "other", RepositoryType.GROUP),
        helmRepository(66L, "unrelated", RepositoryType.PROXY),
        helmRepository(67L, "nested-only", RepositoryType.PROXY));
    repositories.replaceMembers(63L, List.of(61L, 62L, 67L));
    repositories.replaceMembers(64L, List.of(63L, 62L));
    repositories.replaceMembers(65L, List.of(62L, 66L));
    var watermark = new InMemoryVersionWatermark();
    var service = new RepositoryService(repositories, new StubBlobStoreDao(), null,
        new RepositoryRuntimeRegistry(repositories, 0), new NexusLikeCacheController(watermark, 60), "/repository");

    service.invalidateCache(service.get("all"));

    for (String type : List.of("CONTENT", "METADATA")) {
      for (long id : List.of(62L, 63L, 64L, 65L, 67L)) {
        assertEquals(1, watermark.current("repo:" + id + ":" + type), "repository " + id);
      }
      assertEquals(0, watermark.current("repo:61:" + type));
      assertEquals(0, watermark.current("repo:66:" + type));
    }
  }

  @Test
  void updateBumpsRepositoryCacheTokens() {
    StubRepositoryDao repositories = new StubRepositoryDao(repository(1L));
    InMemoryVersionWatermark watermark = new InMemoryVersionWatermark();
    RepositoryService service = new RepositoryService(
        repositories,
        new StubBlobStoreDao(),
        null,
        new RepositoryRuntimeRegistry(repositories, 0),
        new NexusLikeCacheController(watermark, 60),
        "/repository");

    service.update("maven-releases",
        new UpdateCommand(false, null, null, null, null, null, null, null, null));

    assertEquals(1, watermark.current("repo:10:CONTENT"));
    assertEquals(1, watermark.current("repo:10:METADATA"));
  }

  @Test
  void httpsSettingsRoundTripAndLegacyUpdatesPreserveThem() {
    StubRepositoryDao repositories = new StubRepositoryDao(repository(1L));
    RepositoryService service = service(repositories);
    var created = service.create(new CreateCommand("docker-tls", "docker-hosted", true,
        "default", true, new HostedSettings("ALLOW", null, null), null, null,
        new DockerSettings(true, 15000, null, true, 15443, "registry"), null, null));
    assertEquals(15443, created.docker().httpsConnectorPort());
    assertEquals("registry", created.docker().tlsBundle());
    // Exercise partial merge directly through an existing record, as older API clients do.
    repositories = new StubRepositoryDao(new RepositoryRecord(20L, "docker-tls", RepositoryFormat.DOCKER,
        RepositoryType.HOSTED, "docker-hosted", true, 1L, null, null, null, null, "ALLOW", true,
        Map.of("docker", Map.of("connectorEnabled", true, "connectorPort", 15000,
            "httpsConnectorEnabled", true, "httpsConnectorPort", 15443, "tlsBundle", "registry"))));
    service = service(repositories);
    var updated = service.update("docker-tls", new UpdateCommand(null, null, null, null, null, null,
        new DockerSettings(false, null, null), null, null));
    assertEquals(false, updated.docker().connectorEnabled());
    assertEquals(true, updated.docker().httpsConnectorEnabled());
    assertEquals(15443, updated.docker().httpsConnectorPort());
    assertEquals("registry", updated.docker().tlsBundle());
  }

  @Test
  void httpsRejectsMissingSameAndCrossProtocolPorts() {
    RepositoryService service = service(new StubRepositoryDao(dockerRepository(20L, "docker-http", 15000)));
    for (DockerSettings settings : List.of(
        new DockerSettings(false, null, null, true, null, null),
        new DockerSettings(true, 15443, null, true, 15443, null),
        new DockerSettings(false, null, null, true, 15000, null),
        new DockerSettings(false, null, null, true, 70000, null))) {
      assertThrows(RepositoryValidationException.class, () -> service.create(new CreateCommand(
          "docker-tls", "docker-hosted", true, "default", true,
          new HostedSettings("ALLOW", null, null), null, null, settings, null, null)));
    }
  }

  @Test
  void dockerWritesRequireExplicitFirstHostedMemberAndNeverFollowReordering() {
    var repositories = new StubRepositoryDao(
        dockerRepository(11L, "one", 15001), dockerRepository(12L, "two", 15002),
        new RepositoryRecord(13L, "upstream", RepositoryFormat.DOCKER, RepositoryType.PROXY,
            "docker-proxy", true, 1L, null, "https://example.org", null, null, null, true, Map.of()));
    var service = service(repositories);
    var runtimes = new RepositoryRuntimeRegistry(repositories, 0);
    var members = List.of("one", "two", "upstream");
    var created = service.create(new CreateCommand("images", "docker-group", true, "default", true,
        null, null, null, null, null, new GroupSettings(members)));
    assertNull(created.group().writableMember());
    assertNull(runtimes.resolve("images").orElseThrow().dockerWritableMember());

    var configured = service.update("images", new UpdateCommand(null, null, null, null, null, null,
        null, null, new GroupSettings(members, "one")));
    assertEquals("one", configured.group().writableMember());
    var fresh = runtimes.resolveFreshById(created.id()).orElseThrow();
    assertEquals("one", fresh.dockerWritableMember());
    assertEquals("one", fresh.withMembers(fresh.members()).dockerWritableMember());
    assertThrows(RepositoryValidationException.class,
        () -> service.replaceMembers("images", List.of("two", "one")));
    assertThrows(RepositoryValidationException.class,
        () -> service.replaceMembers("images", List.of("two")));
    assertEquals("one", service.replaceMembers("images", List.of("one", "two")).group().writableMember());
    assertEquals("one", service.update("images",
        new UpdateCommand(true, null, null, null, null, null, null, null, null)).group().writableMember());
    assertNull(service.update("images", new UpdateCommand(null, null, null, null, null, null,
        null, null, new GroupSettings(List.of("two", "one"), ""))).group().writableMember());
    assertNull(runtimes.resolveFreshById(created.id()).orElseThrow().dockerWritableMember());
  }

  @Test
  void rejectsInvalidDockerDeploymentTargets() {
    for (var settings : List.of(
        new GroupSettings(List.of(), "one"),
        new GroupSettings(List.of("proxy", "one"), "proxy"),
        new GroupSettings(List.of("proxy", "one"), "one"),
        new GroupSettings(List.of("one"), "missing"))) {
      var service = service(new StubRepositoryDao(dockerRepository(11L, "one", 15001),
          new RepositoryRecord(12L, "proxy", RepositoryFormat.DOCKER, RepositoryType.PROXY,
              "docker-proxy", true, 1L, null, "https://example.org", null, null, null, true, Map.of())));
      assertThrows(RepositoryValidationException.class, () -> service.create(new CreateCommand(
          "images", "docker-group", true, "default", true, null, null, null, null, null, settings)));
    }
    var service = service(new StubRepositoryDao(helmRepository(15L, "helm", RepositoryType.HOSTED)));
    assertThrows(RepositoryValidationException.class, () -> service.create(new CreateCommand(
        "charts", "helm-group", true, "default", true, null, null, null, null, null,
        new GroupSettings(List.of("helm"), "helm"))));
  }

  @Test
  void createRejectsDuplicateDockerConnectorPort() {
    StubRepositoryDao repositories = new StubRepositoryDao(dockerRepository(20L, "docker-hosted-a", 5000));
    RepositoryService service = service(repositories);

    RepositoryValidationException thrown = assertThrows(RepositoryValidationException.class,
        () -> service.create(new CreateCommand(
            "docker-hosted-b",
            "docker-hosted",
            true,
            "default",
            true,
            new HostedSettings("ALLOW", null, null),
            null,
            null,
            new DockerSettings(true, 5000, null),
            null,
            null)));

    assertEquals(
        "docker.connector.port 5000 is already used by repository docker-hosted-a",
        thrown.getMessage());
  }

  @Test
  void createRejectsEnabledDockerConnectorWithoutPort() {
    StubRepositoryDao repositories = new StubRepositoryDao(repository(1L));
    RepositoryService service = service(repositories);

    RepositoryValidationException thrown = assertThrows(RepositoryValidationException.class,
        () -> service.create(new CreateCommand(
            "docker-hosted",
            "docker-hosted",
            true,
            "default",
            true,
            new HostedSettings("ALLOW", null, null),
            null,
            null,
            new DockerSettings(true, null, null),
            null,
            null)));

    assertEquals("docker.connector.port is required when connector is enabled", thrown.getMessage());
  }

  @Test
  void createAllowsDockerRepositoryWithoutConnectorPortWhenConnectorIsDisabled() {
    StubRepositoryDao repositories = new StubRepositoryDao(repository(1L));
    RepositoryService service = service(repositories);

    RepositoryView created = service.create(new CreateCommand(
        "docker-hosted",
        "docker-hosted",
        true,
        "default",
        true,
        new HostedSettings("ALLOW", null, null),
            null,
            null,
            new DockerSettings(false, null, null),
            null,
            null));

    assertEquals("docker-hosted", created.name());
    assertEquals(false, created.docker().connectorEnabled());
    assertNull(created.docker().connectorPort());
    Map<?, ?> docker = (Map<?, ?>) repositories.repository.attributes().get("docker");
    assertEquals(false, docker.get("connectorEnabled"));
    assertNull(docker.get("connectorPort"));
  }

  @Test
  void createRejectsDockerConnectorPortThatConflictsWithServerPort() {
    StubRepositoryDao repositories = new StubRepositoryDao(repository(1L));
    RepositoryService service = service(repositories, 18090, 18091);

    RepositoryValidationException thrown = assertThrows(RepositoryValidationException.class,
        () -> service.create(new CreateCommand(
            "docker-hosted",
            "docker-hosted",
            true,
            "default",
            true,
            new HostedSettings("ALLOW", null, null),
            null,
            null,
            new DockerSettings(true, 18090, null),
            null,
            null)));

    assertEquals("docker.connector.port 18090 conflicts with server.port", thrown.getMessage());
  }

  @Test
  void createRejectsDockerConnectorPortThatConflictsWithManagementPort() {
    StubRepositoryDao repositories = new StubRepositoryDao(repository(1L));
    RepositoryService service = service(repositories, 18090, 18091);

    RepositoryValidationException thrown = assertThrows(RepositoryValidationException.class,
        () -> service.create(new CreateCommand(
            "docker-hosted",
            "docker-hosted",
            true,
            "default",
            true,
            new HostedSettings("ALLOW", null, null),
            null,
            null,
            new DockerSettings(true, 18091, null),
            null,
            null)));

    assertEquals("docker.connector.port 18091 conflicts with management.server.port", thrown.getMessage());
  }

  @Test
  void updateDisablingDockerConnectorClearsPort() {
    StubRepositoryDao repositories = new StubRepositoryDao(dockerRepository(20L, "docker-hosted", 5000));
    RepositoryService service = service(repositories);

    RepositoryView updated = service.update("docker-hosted",
        new UpdateCommand(true, null, null, null, null, null,
            new DockerSettings(false, null, null), null, null));

    assertEquals(false, updated.docker().connectorEnabled());
    assertNull(updated.docker().connectorPort());
    Map<?, ?> docker = (Map<?, ?>) repositories.updated.attributes().get("docker");
    assertEquals(false, docker.get("connectorEnabled"));
    assertNull(docker.get("connectorPort"));
  }

  @Test
  void createCargoHostedRepositoryDoesNotExposeRequireAuthenticationHint() {
    StubRepositoryDao repositories = new StubRepositoryDao(repository(1L));
    RepositoryService service = service(repositories);

    RepositoryView created = service.create(new CreateCommand(
        "cargo-hosted",
        "cargo-hosted",
        true,
        "default",
        true,
        new HostedSettings("ALLOW", null, null),
        null,
        null,
        null,
        new CargoSettings(true),
        null));

    assertEquals("cargo-hosted", created.name());
    assertNull(created.cargo());
    assertNull(repositories.repository.attributes().get("cargo"));
  }

  @Test
  void createCargoProxyRepositoryStoresRequireAuthenticationHint() {
    StubRepositoryDao repositories = new StubRepositoryDao(repository(1L));
    RepositoryService service = service(repositories);

    RepositoryView created = service.create(new CreateCommand(
        "cargo-proxy",
        "cargo-proxy",
        true,
        "default",
        true,
        null,
        new ProxySettings("https://index.crates.io/", 1440, 1440, true),
        null,
        null,
        new CargoSettings(true),
        null));

    assertEquals("cargo-proxy", created.name());
    assertEquals(true, created.cargo().requireAuthentication());
    Map<?, ?> cargo = (Map<?, ?>) repositories.repository.attributes().get("cargo");
    assertEquals(true, cargo.get("requireAuthentication"));
  }

  @Test
  void npmProxyMinimumReleaseAgeRoundTripsAndDefaultsToZero() {
    StubRepositoryDao repositories = new StubRepositoryDao(repository(1L));
    RepositoryService service = service(repositories);

    RepositoryView created = service.create(new CreateCommand(
        "npm-proxy",
        "npm-proxy",
        true,
        "default",
        true,
        null,
        new ProxySettings("https://registry.npmjs.org/", 1440, 1440, true, 60),
        null, null, null, null));

    assertEquals(60, created.proxy().minimumReleaseAgeMinutes());
    Map<?, ?> proxy = (Map<?, ?>) repositories.repository.attributes().get("proxy");
    assertEquals(60, proxy.get("minimumReleaseAgeMinutes"));

    StubRepositoryDao defaultRepositories = new StubRepositoryDao(repository(1L));
    RepositoryView defaulted = service(defaultRepositories).create(new CreateCommand(
        "npm-proxy-default",
        "npm-proxy",
        true,
        "default",
        true,
        null,
        new ProxySettings("https://registry.npmjs.org/", 1440, 1440, true),
        null, null, null, null));
    assertEquals(0, defaulted.proxy().minimumReleaseAgeMinutes());
  }

  @Test
  void proxyRedirectHostsRoundTripNormalizePreserveAndClear() {
    StubRepositoryDao repositories = new StubRepositoryDao(repository(1L));
    RepositoryService service = service(repositories);

    RepositoryView created = service.create(new CreateCommand(
        "gradle-plugins",
        "maven2-proxy",
        true,
        "default",
        true,
        null,
        proxyWithRedirectHosts(
            "http://127.0.0.1/m2/",
            List.of(
                " Plugins-Artifacts.Gradle.org. ",
                "cdn.example.org",
                " *.Quay.IO. ",
                "plugins-artifacts.gradle.org")),
        null,
        null,
        null,
        null));

    assertEquals(
        List.of("plugins-artifacts.gradle.org", "cdn.example.org", "*.quay.io"),
        created.proxy().allowedRedirectHosts());
    Map<?, ?> storedProxy = (Map<?, ?>) repositories.repository.attributes().get("proxy");
    assertEquals(created.proxy().allowedRedirectHosts(), storedProxy.get("allowedRedirectHosts"));
    assertEquals(
        Set.of("plugins-artifacts.gradle.org", "cdn.example.org", "*.quay.io"),
        new RepositoryRuntimeRegistry(repositories, 0)
            .resolve("gradle-plugins")
            .orElseThrow()
            .allowedRedirectHosts());

    RepositoryView preserved = service.update(
        "gradle-plugins",
        new UpdateCommand(
            true,
            null,
            null,
            null,
            new ProxySettings(null, null, null, null),
            null,
            null,
            null,
            null));
    assertEquals(created.proxy().allowedRedirectHosts(), preserved.proxy().allowedRedirectHosts());

    RepositoryView cleared = service.update(
        "gradle-plugins",
        new UpdateCommand(
            true,
            null,
            null,
            null,
            proxyWithRedirectHosts(null, List.of()),
            null,
            null,
            null,
            null));
    assertEquals(List.of(), cleared.proxy().allowedRedirectHosts());
    Map<?, ?> clearedProxy = (Map<?, ?>) repositories.updated.attributes().get("proxy");
    assertEquals(false, clearedProxy.containsKey("allowedRedirectHosts"));
  }

  @Test
  void proxyRedirectHostsRejectUrlsPortsPathsAndUnboundedWildcards() {
    RepositoryService service = service(new StubRepositoryDao(repository(1L)));

    for (String invalid : List.of(
        "https://plugins-artifacts.gradle.org",
        "plugins-artifacts.gradle.org:443",
        "plugins-artifacts.gradle.org/files",
        "cdn*.quay.io", "*.*.quay.io", "*.io", "*.127.0.0.1")) {
      RepositoryValidationException error = assertThrows(
          RepositoryValidationException.class,
          () -> service.create(new CreateCommand(
              "gradle-plugins",
              "maven2-proxy",
              true,
              "default",
              true,
              null,
              proxyWithRedirectHosts("http://127.0.0.1/m2/", List.of(invalid)),
              null,
              null,
              null,
              null)));
      assertEquals(
          "proxy.allowedRedirectHosts entries must be standalone *, exact host names or *.example.com patterns without a scheme, port, or path",
          error.getMessage());
    }
  }

  @Test
  void proxyRedirectHostsRejectBlankNullAndExcessEntries() {
    RepositoryService service = service(new StubRepositoryDao(repository(1L)));
    List<String> nullHost = new ArrayList<>();
    nullHost.add(null);

    for (List<String> invalidHosts : List.of(List.of(" "), nullHost)) {
      RepositoryValidationException error = assertThrows(
          RepositoryValidationException.class,
          () -> service.create(new CreateCommand(
              "gradle-plugins",
              "maven2-proxy",
              true,
              "default",
              true,
              null,
              proxyWithRedirectHosts("http://127.0.0.1/m2/", invalidHosts),
              null,
              null,
              null,
              null)));
      assertEquals(
          "proxy.allowedRedirectHosts entries must be standalone *, exact host names or *.example.com patterns without a scheme, port, or path",
          error.getMessage());
    }

    List<String> tooManyHosts = new ArrayList<>();
    for (int i = 0; i < 65; i++) {
      tooManyHosts.add("cdn-" + i + ".example.org");
    }
    RepositoryValidationException error = assertThrows(
        RepositoryValidationException.class,
        () -> service.create(new CreateCommand(
            "gradle-plugins",
            "maven2-proxy",
            true,
            "default",
            true,
            null,
            proxyWithRedirectHosts("http://127.0.0.1/m2/", tooManyHosts),
            null,
            null,
            null,
            null)));
    assertEquals("proxy.allowedRedirectHosts supports at most 64 hosts", error.getMessage());
  }

  @Test
  void minimumReleaseAgeRejectsNegativeAndNonNpmValues() {
    RepositoryService service = service(new StubRepositoryDao(repository(1L)));

    RepositoryValidationException negative = assertThrows(
        RepositoryValidationException.class,
        () -> service.create(new CreateCommand(
            "npm-proxy", "npm-proxy", true, "default", true, null,
            new ProxySettings("https://registry.npmjs.org/", 1440, 1440, true, -1),
            null, null, null, null)));
    assertEquals("proxy.minimumReleaseAgeMinutes must be at least 0", negative.getMessage());

    RepositoryValidationException wrongFormat = assertThrows(
        RepositoryValidationException.class,
        () -> service.create(new CreateCommand(
            "nuget-feed", "nuget-proxy", true, "default", true, null,
            new ProxySettings("https://api.nuget.org/v3/index.json", 1440, 1440, true, 60),
            null, null, null, null)));
    assertEquals(
        "proxy.minimumReleaseAgeMinutes is only supported for npm, Go, Maven and PyPI proxy repositories",
        wrongFormat.getMessage());
  }

  @Test
  void proxyRemotePasswordIsStoredButMaskedInRepositoryView() {
    StubRepositoryDao repositories = new StubRepositoryDao(dockerProxyRepository());
    RepositoryService service = service(repositories);

    RepositoryView updated = service.update("docker-proxy",
        new UpdateCommand(true, null, null, null,
            new ProxySettings("http://127.0.0.1:5000", 60, 30, true, "robot", "secret", null),
            null, null, null, null));

    assertEquals("robot", updated.proxy().remoteUsername());
    assertNull(updated.proxy().remotePassword());
    assertEquals(true, updated.proxy().remotePasswordConfigured());
    Map<?, ?> proxy = (Map<?, ?>) repositories.updated.attributes().get("proxy");
    assertEquals("secret", proxy.get("remotePassword"));
  }

  @Test
  void proxyRemotePasswordCanBeClearedWithoutSendingPlaintext() {
    Map<String, Object> proxy = new LinkedHashMap<>();
    proxy.put("remoteUrl", "http://127.0.0.1:5000");
    proxy.put("remoteUsername", "robot");
    proxy.put("remotePassword", "secret");
    Map<String, Object> attributes = new LinkedHashMap<>();
    attributes.put("recipe", "docker-proxy");
    attributes.put("proxy", proxy);
    StubRepositoryDao repositories = new StubRepositoryDao(new RepositoryRecord(
        30L,
        "docker-proxy",
        RepositoryFormat.DOCKER,
        RepositoryType.PROXY,
        "docker-proxy",
        true,
        1L,
        null,
        "http://127.0.0.1:5000",
        null,
        null,
        null,
        true,
        attributes));
    RepositoryService service = service(repositories);

    RepositoryView updated = service.update("docker-proxy",
        new UpdateCommand(true, null, null, null,
            new ProxySettings(null, null, null, null, null, null, false),
            null, null, null, null));

    assertEquals(false, updated.proxy().remotePasswordConfigured());
    Map<?, ?> storedProxy = (Map<?, ?>) repositories.updated.attributes().get("proxy");
    assertNull(storedProxy.get("remotePassword"));
  }

  @Test
  void proxyRemoteBearerTokenIsStoredButMaskedInRepositoryView() {
    StubRepositoryDao repositories = new StubRepositoryDao(dockerProxyRepository());
    RepositoryService service = service(repositories);

    RepositoryView updated = service.update("docker-proxy",
        new UpdateCommand(true, null, null, null,
            new ProxySettings("http://127.0.0.1:5000", 60, 30, true,
                null, null, null, "bearer-secret", null),
            null, null, null, null));

    assertNull(updated.proxy().remoteBearerToken());
    assertEquals(true, updated.proxy().remoteBearerTokenConfigured());
    Map<?, ?> proxy = (Map<?, ?>) repositories.updated.attributes().get("proxy");
    assertEquals("bearer-secret", proxy.get("remoteBearerToken"));
  }

  @Test
  void proxyRemoteBearerTokenCanBeClearedWithoutSendingPlaintext() {
    Map<String, Object> proxy = new LinkedHashMap<>();
    proxy.put("remoteUrl", "http://127.0.0.1:5000");
    proxy.put("remoteBearerToken", "bearer-secret");
    Map<String, Object> attributes = new LinkedHashMap<>();
    attributes.put("recipe", "docker-proxy");
    attributes.put("proxy", proxy);
    StubRepositoryDao repositories = new StubRepositoryDao(new RepositoryRecord(
        30L,
        "docker-proxy",
        RepositoryFormat.DOCKER,
        RepositoryType.PROXY,
        "docker-proxy",
        true,
        1L,
        null,
        "http://127.0.0.1:5000",
        null,
        null,
        null,
        true,
        attributes));
    RepositoryService service = service(repositories);

    RepositoryView updated = service.update("docker-proxy",
        new UpdateCommand(true, null, null, null,
            new ProxySettings(null, null, null, null,
                null, null, null, null, false),
            null, null, null, null));

    assertEquals(false, updated.proxy().remoteBearerTokenConfigured());
    Map<?, ?> storedProxy = (Map<?, ?>) repositories.updated.attributes().get("proxy");
    assertNull(storedProxy.get("remoteBearerToken"));
  }

  @Test
  void outboundProxyRoundTripStoresAndMasksPassword() {
    StubRepositoryDao repositories = new StubRepositoryDao(repository(1L));
    RepositoryService service = service(repositories);

    RepositoryView created = service.create(new CreateCommand(
        "maven-proxy",
        "maven2-proxy",
        true,
        "default",
        true,
        null,
        new ProxySettings(
            "https://repo.maven.apache.org/maven2/",
            1440, 1440, true,
            null, null, null,
            null, null,
            "HTTP", "192.168.1.10", 7890,
            "clash-user", "clash-pass",
            null),
        null, null, null, null));

    assertEquals("HTTP", created.proxy().outboundProxyType());
    assertEquals("192.168.1.10", created.proxy().outboundProxyHost());
    assertEquals(7890, created.proxy().outboundProxyPort());
    assertEquals("clash-user", created.proxy().outboundProxyUsername());
    assertNull(created.proxy().outboundProxyPassword());
    assertEquals(true, created.proxy().outboundProxyPasswordConfigured());

    Map<?, ?> proxy = (Map<?, ?>) repositories.repository.attributes().get("proxy");
    assertEquals("HTTP", proxy.get("outboundProxyType"));
    assertEquals("192.168.1.10", proxy.get("outboundProxyHost"));
    assertEquals(7890, proxy.get("outboundProxyPort"));
    assertEquals("clash-user", proxy.get("outboundProxyUsername"));
    assertEquals("clash-pass", proxy.get("outboundProxyPassword"));
  }

  @Test
  void manualBlockPersistsThroughPartialAndOutboundProxyEdits() throws Exception {
    var repositories = new StubRepositoryDao(repository(1L));
    var service = service(repositories);
    var json = new com.fasterxml.jackson.databind.ObjectMapper();
    var created = service.create(new CreateCommand("blocked-proxy", "maven2-proxy", true,
        "default", true, null, new ProxySettings("https://repo.maven.apache.org/maven2/", 0, 0, false),
        null, null, null, null));
    assertEquals(false, created.proxy().blockOutboundConnections());

    var block = json.readValue("{\"blockOutboundConnections\":true}", ProxySettings.class);
    var blocked = service.update("blocked-proxy", new UpdateCommand(null, null, null, null,
        block, null, null, null, null));
    assertEquals(true, blocked.proxy().blockOutboundConnections());
    assertEquals(false, blocked.proxy().autoBlock());
    assertEquals(true, ((Map<?, ?>) repositories.updated.attributes().get("proxy"))
        .get("blockOutboundConnections"));
    service.updateOutboundProxy("blocked-proxy", new OutboundProxyCommand(
        Mode.DIRECT, null, null, null, null, null, false, Mode.DIRECT));
    assertEquals(true, service.get("blocked-proxy").proxy().blockOutboundConnections());

    var unblock = json.readValue("{\"blockOutboundConnections\":false}", ProxySettings.class);
    assertEquals(false, service.update("blocked-proxy", new UpdateCommand(null, null, null, null,
        unblock, null, null, null, null)).proxy().blockOutboundConnections());
  }

  @Test
  void proxyBackoffIsReadOncePerListAndNeverCopiedOntoHostedRepositories() {
    var first = new RepositoryRecord(11L, "first", RepositoryFormat.RAW, RepositoryType.PROXY,
        "raw-proxy", true, 1L, null, "https://example.org", null, null, null, true, Map.of());
    var second = new RepositoryRecord(12L, "second", RepositoryFormat.RAW, RepositoryType.PROXY,
        "raw-proxy", true, 1L, null, "https://example.com", null, null, null, true, Map.of());
    var service = service(new StubRepositoryDao(repository(1L), first, second));
    var states = mock(ProxyStateDao.class);
    service.setOutboundProxySettings(mock(OutboundProxySettings.class), states);
    when(states.blockedRepositoryIds(any())).thenReturn(Set.of(10L, 11L));
    assertEquals(List.of("first"), service.list().stream()
        .filter(RepositoryView::remoteAutoBlocked).map(RepositoryView::name).toList());
    verify(states).blockedRepositoryIds(any());
    verify(states, never()).isBlocked(anyLong(), any());
    when(states.isBlocked(eq(11L), any())).thenReturn(true);
    assertTrue(service.get("first").remoteAutoBlocked());
    when(states.blockedRepositoryIds(any())).thenReturn(Set.of());
    assertFalse(service.list().stream().anyMatch(RepositoryView::remoteAutoBlocked));
  }

  @Test
  void npmProxyCanBeCreatedWithManualBlock() throws Exception {
    var service = service(new StubRepositoryDao(repository(1L)));
    var block = new com.fasterxml.jackson.databind.ObjectMapper().readValue("""
        {"remoteUrl":"https://registry.npmjs.org","blockOutboundConnections":true}
        """, ProxySettings.class);
    var created = service.create(new CreateCommand("blocked-npm", "npm-proxy", true,
        "default", true, null, block, null, null, null, null));
    assertEquals(true, created.proxy().blockOutboundConnections());
  }

  @Test
  void scopedProxyUpdatesPreserveUpstreamAndDormantRepositorySettings() throws Exception {
    var repositories = new StubRepositoryDao(repository(1L));
    var service = service(repositories);
    var settings = mock(OutboundProxySettings.class);
    var backoff = mock(ProxyStateDao.class);
    when(settings.runtimeProxy()).thenReturn(new OutboundProxyConfig(
        OutboundProxyConfig.Type.HTTP, "shared-proxy.example", 3128, null, null));
    service.setOutboundProxySettings(settings, backoff);
    var config = new com.fasterxml.jackson.databind.ObjectMapper().readValue("""
        {"remoteUrl":"https://repo.maven.apache.org/maven2/","metadataMaxAgeMinutes":61,
         "outboundProxyType":"SOCKS","outboundProxyHost":"repository-proxy.example","outboundProxyPort":1080,
         "outboundProxyUsername":"proxy-user","outboundProxyPassword":"secret"}
        """, ProxySettings.class);
    var created = service.create(new CreateCommand("maven-proxy", "maven2-proxy", true,
        "default", true, null, config, null, null, null, null));
    assertEquals(Mode.OVERRIDE, created.proxy().outboundProxyMode());

    service.inheritOutboundProxy(Map.of("maven-proxy", Mode.OVERRIDE));

    var inherited = service.get("maven-proxy").proxy();
    assertEquals(Mode.INHERIT, inherited.outboundProxyMode());
    assertEquals(config.remoteUrl(), inherited.remoteUrl());
    assertEquals(61, inherited.metadataMaxAgeMinutes());
    assertEquals("SOCKS", inherited.outboundProxyType());
    assertEquals("repository-proxy.example", inherited.outboundProxyHost());
    assertTrue(inherited.outboundProxyPasswordConfigured());
    verify(backoff).clearBackoff(created.id());

    var stale = assertThrows(ResponseStatusException.class,
        () -> service.inheritOutboundProxy(Map.of("maven-proxy", Mode.OVERRIDE)));
    assertEquals(HttpStatus.CONFLICT, stale.getStatusCode());
    service.updateOutboundProxy("maven-proxy", new OutboundProxyCommand(
        Mode.OVERRIDE, null, null, null, null, null, false, Mode.INHERIT));
    assertEquals(Mode.OVERRIDE, service.get("maven-proxy").proxy().outboundProxyMode());
  }

  @Test
  void internalProxyCreationKeepsLegacyRoutesIncludingPublicHttpsRedirects() throws Exception {
    var service = service(new StubRepositoryDao(repository(1L)));
    var settings = mock(OutboundProxySettings.class);
    service.setOutboundProxySettings(settings, mock(ProxyStateDao.class));
    var json = new com.fasterxml.jackson.databind.ObjectMapper();
    String remote = "\"remoteUrl\":\"https://repo.maven.apache.org/maven2/\"";
    var enabled = new OutboundProxyConfig(OutboundProxyConfig.Type.HTTP, "shared-proxy.example", 3128, null, null);
    var disabled = new OutboundProxyConfig(OutboundProxyConfig.Type.HTTP, "shared-proxy.example", 0, null, null);
    record Case(OutboundProxyConfig system, String extra, Mode expected) {}
    int index = 0;
    for (var test : List.of(
        new Case(enabled, "", Mode.DIRECT),
        new Case(enabled, ",\"allowedRedirectHosts\":[\"*\"]", Mode.DIRECT),
        new Case(enabled, ",\"outboundProxyMode\":\"INHERIT\"", Mode.INHERIT),
        new Case(enabled, ",\"outboundProxyMode\":\"DIRECT\"", Mode.DIRECT),
        new Case(enabled, ",\"outboundProxyType\":\"HTTP\",\"outboundProxyHost\":\"own.example\",\"outboundProxyPort\":3128",
            Mode.OVERRIDE),
        new Case(disabled, "", Mode.DIRECT))) {
      when(settings.runtimeProxy()).thenReturn(test.system());
      var created = service.create(new CreateCommand("route-" + index++, "maven2-proxy", true, "default",
          true, null, json.readValue("{" + remote + test.extra() + "}", ProxySettings.class),
          null, null, null, null));
      assertEquals(test.expected(), created.proxy().outboundProxyMode(), test.toString());
    }
    verify(settings).runtimeProxy();
  }

  @Test
  void explicitInheritanceCannotBypassTheStandaloneStarRestriction() throws Exception {
    var service = service(new StubRepositoryDao(repository(1L)));
    var settings = mock(OutboundProxySettings.class);
    service.setOutboundProxySettings(settings, mock(ProxyStateDao.class));
    when(settings.runtimeProxy()).thenReturn(new OutboundProxyConfig(
        OutboundProxyConfig.Type.HTTP, "shared-proxy.example", 3128, null, null));
    var proxy = new com.fasterxml.jackson.databind.ObjectMapper().readValue("""
        {"remoteUrl":"https://registry.npmjs.org","outboundProxyMode":"INHERIT","allowedRedirectHosts":["*"]}
        """, ProxySettings.class);
    var failure = assertThrows(RepositoryValidationException.class, () -> service.create(
        new CreateCommand("conflict", "npm-proxy", true, "default", true, null, proxy, null, null, null, null)));
    assertEquals("Standalone * requires direct outbound transport", failure.getMessage());
  }

  @Test
  void scopedProxyUpdateRejectsMissingModesAndNonProxyRepositories() {
    var service = service(new StubRepositoryDao(repository(1L)));
    var direct = new OutboundProxyCommand(Mode.DIRECT, null, null, null, null, null, false, null);
    assertThrows(RepositoryValidationException.class, () -> service.updateOutboundProxy("maven-releases", null));
    assertThrows(RepositoryNotFoundException.class, () -> service.updateOutboundProxy("missing", direct));
    assertThrows(RepositoryValidationException.class, () -> service.updateOutboundProxy("maven-releases", direct));
  }

  @Test
  void outboundProxyAllowsRemoteHostThatOnlyTheProxyCanResolve() {
    StubRepositoryDao repositories = new StubRepositoryDao(repository(1L));
    RepositoryService service = service(repositories);

    RepositoryView created = service.create(new CreateCommand(
        "maven-proxy",
        "maven2-proxy",
        true,
        "default",
        true,
        null,
        new ProxySettings(
            "https://packages.invalid/maven2/",
            1440, 1440, true,
            null, null, null,
            null, null,
            "HTTP", "192.168.1.10", 7890,
            null, null,
            null),
        null, null, null, null));

    assertEquals("https://packages.invalid/maven2/", created.proxy().remoteUrl());
    assertEquals("HTTP", created.proxy().outboundProxyType());
  }

  @Test
  void outboundProxyTypeAliasIsStoredAsCanonicalType() {
    StubRepositoryDao repositories = new StubRepositoryDao(repository(1L));
    RepositoryService service = service(repositories);

    RepositoryView created = service.create(new CreateCommand(
        "maven-proxy",
        "maven2-proxy",
        true,
        "default",
        true,
        null,
        new ProxySettings(
            "https://repo.maven.apache.org/maven2/",
            1440, 1440, true,
            null, null, null,
            null, null,
            "socks5", "192.168.1.10", 7890,
            null, null,
            null),
        null, null, null, null));

    assertEquals("SOCKS", created.proxy().outboundProxyType());
    Map<?, ?> proxy = (Map<?, ?>) repositories.repository.attributes().get("proxy");
    assertEquals("SOCKS", proxy.get("outboundProxyType"));
  }

  @Test
  void outboundProxyLowercaseHttpIsStoredAsCanonicalType() {
    StubRepositoryDao repositories = new StubRepositoryDao(repository(1L));
    RepositoryService service = service(repositories);

    RepositoryView created = service.create(new CreateCommand(
        "maven-proxy",
        "maven2-proxy",
        true,
        "default",
        true,
        null,
        new ProxySettings(
            "https://repo.maven.apache.org/maven2/",
            1440, 1440, true,
            null, null, null,
            null, null,
            "http", "192.168.1.10", 7890,
            null, null,
            null),
        null, null, null, null));

    assertEquals("HTTP", created.proxy().outboundProxyType());
    Map<?, ?> proxy = (Map<?, ?>) repositories.repository.attributes().get("proxy");
    assertEquals("HTTP", proxy.get("outboundProxyType"));
  }

  @Test
  void outboundProxyPasswordCanBeClearedWithoutSendingPlaintext() {
    Map<String, Object> proxy = new LinkedHashMap<>();
    proxy.put("remoteUrl", "https://repo.maven.apache.org/maven2/");
    proxy.put("outboundProxyType", "SOCKS");
    proxy.put("outboundProxyHost", "192.168.1.10");
    proxy.put("outboundProxyPort", 7891);
    proxy.put("outboundProxyUsername", "clash-user");
    proxy.put("outboundProxyPassword", "clash-pass");
    Map<String, Object> attributes = new LinkedHashMap<>();
    attributes.put("recipe", "maven2-proxy");
    attributes.put("proxy", proxy);
    StubRepositoryDao repositories = new StubRepositoryDao(new RepositoryRecord(
        1L,
        "maven-proxy",
        RepositoryFormat.MAVEN2,
        RepositoryType.PROXY,
        "maven2-proxy",
        true,
        1L,
        null,
        "https://repo.maven.apache.org/maven2/",
        null,
        null,
        null,
        true,
        attributes));
    RepositoryService service = service(repositories);

    RepositoryView updated = service.update("maven-proxy",
        new UpdateCommand(true, null, null, null,
            new ProxySettings(
                "https://repo.maven.apache.org/maven2/", 1440, 1440, true,
                null, null, null, null, null,
                "SOCKS", "192.168.1.10", 7891, "clash-user", null, false),
            null, null, null, null));

    assertEquals(false, updated.proxy().outboundProxyPasswordConfigured());
    Map<?, ?> storedProxy = (Map<?, ?>) repositories.updated.attributes().get("proxy");
    assertNull(storedProxy.get("outboundProxyPassword"));
    assertEquals("clash-user", storedProxy.get("outboundProxyUsername"));
  }

  @Test
  void outboundProxyCanBeClearedBySelectingDirect() {
    Map<String, Object> proxy = new LinkedHashMap<>();
    proxy.put("remoteUrl", "https://repo.maven.apache.org/maven2/");
    proxy.put("outboundProxyType", "SOCKS");
    proxy.put("outboundProxyHost", "192.168.1.10");
    proxy.put("outboundProxyPort", 7891);
    proxy.put("outboundProxyUsername", "clash-user");
    proxy.put("outboundProxyPassword", "clash-pass");
    Map<String, Object> attributes = new LinkedHashMap<>();
    attributes.put("recipe", "maven2-proxy");
    attributes.put("proxy", proxy);
    StubRepositoryDao repositories = new StubRepositoryDao(new RepositoryRecord(
        1L,
        "maven-proxy",
        RepositoryFormat.MAVEN2,
        RepositoryType.PROXY,
        "maven2-proxy",
        true,
        1L,
        null,
        "https://repo.maven.apache.org/maven2/",
        null,
        null,
        null,
        true,
        attributes));
    RepositoryService service = service(repositories);

    // The admin form sends "" for the "Direct (no proxy)" option and null for the other
    // outbound fields; the merge must clear the whole block instead of preserving the old values.
    RepositoryView updated = service.update("maven-proxy",
        new UpdateCommand(true, null, null, null,
            new ProxySettings(
                "https://repo.maven.apache.org/maven2/", 1440, 1440, true,
                null, null, null, null, null,
                "", null, null, null, null, null),
            null, null, null, null));

    assertNull(updated.proxy().outboundProxyType());
    assertNull(updated.proxy().outboundProxyHost());
    assertNull(updated.proxy().outboundProxyPort());
    assertNull(updated.proxy().outboundProxyUsername());
    assertNull(updated.proxy().outboundProxyPassword());
    Map<?, ?> storedProxy = (Map<?, ?>) repositories.updated.attributes().get("proxy");
    assertNull(storedProxy.get("outboundProxyType"));
    assertNull(storedProxy.get("outboundProxyHost"));
    assertNull(storedProxy.get("outboundProxyPort"));
    assertNull(storedProxy.get("outboundProxyUsername"));
    assertNull(storedProxy.get("outboundProxyPassword"));
  }

  @Test
  void outboundProxyUnchangedWhenTypeFieldOmitted() {
    Map<String, Object> proxy = new LinkedHashMap<>();
    proxy.put("remoteUrl", "https://repo.maven.apache.org/maven2/");
    proxy.put("outboundProxyType", "SOCKS");
    proxy.put("outboundProxyHost", "192.168.1.10");
    proxy.put("outboundProxyPort", 7891);
    proxy.put("outboundProxyUsername", "clash-user");
    proxy.put("outboundProxyPassword", "clash-pass");
    Map<String, Object> attributes = new LinkedHashMap<>();
    attributes.put("recipe", "maven2-proxy");
    attributes.put("proxy", proxy);
    StubRepositoryDao repositories = new StubRepositoryDao(new RepositoryRecord(
        1L,
        "maven-proxy",
        RepositoryFormat.MAVEN2,
        RepositoryType.PROXY,
        "maven2-proxy",
        true,
        1L,
        null,
        "https://repo.maven.apache.org/maven2/",
        null,
        null,
        null,
        true,
        attributes));
    RepositoryService service = service(repositories);

    // A null outboundProxyType means "block not touched"; the saved proxy must survive.
    RepositoryView updated = service.update("maven-proxy",
        new UpdateCommand(true, null, null, null,
            new ProxySettings(
                "https://repo.maven.apache.org/maven2/", 1440, 1440, true,
                null, null, null, null, null,
                null, null, null, null, null, null),
            null, null, null, null));

    assertEquals("SOCKS", updated.proxy().outboundProxyType());
    assertEquals("192.168.1.10", updated.proxy().outboundProxyHost());
    assertEquals(7891, updated.proxy().outboundProxyPort());
    assertEquals("clash-user", updated.proxy().outboundProxyUsername());
  }

  @Test
  void outboundProxyWithoutHostIsRejected() {
    StubRepositoryDao repositories = new StubRepositoryDao(repository(1L));
    RepositoryService service = service(repositories);

    RepositoryValidationException ex = assertThrows(RepositoryValidationException.class, () -> service.create(
        new CreateCommand(
            "maven-proxy",
            "maven2-proxy",
            true,
            "default",
            true,
            null,
            new ProxySettings(
                "https://repo.maven.apache.org/maven2/", 1440, 1440, true,
                null, null, null, null, null,
                "HTTP", null, 7890, null, null, null),
            null, null, null, null)));
    assertTrue(ex.getMessage().contains("outboundProxyHost"));
  }

  @Test
  void outboundProxyWithInvalidPortIsRejected() {
    StubRepositoryDao repositories = new StubRepositoryDao(repository(1L));
    RepositoryService service = service(repositories);

    RepositoryValidationException ex = assertThrows(RepositoryValidationException.class, () -> service.create(
        new CreateCommand(
            "maven-proxy",
            "maven2-proxy",
            true,
            "default",
            true,
            null,
            new ProxySettings(
                "https://repo.maven.apache.org/maven2/", 1440, 1440, true,
                null, null, null, null, null,
                "HTTP", "192.168.1.10", 70000, null, null, null),
            null, null, null, null)));
    assertTrue(ex.getMessage().contains("outboundProxyPort"));
  }

  @Test
  void outboundProxyWithUnknownTypeIsRejected() {
    StubRepositoryDao repositories = new StubRepositoryDao(repository(1L));
    RepositoryService service = service(repositories);

    RepositoryValidationException ex = assertThrows(RepositoryValidationException.class, () -> service.create(
        new CreateCommand(
            "maven-proxy",
            "maven2-proxy",
            true,
            "default",
            true,
            null,
            new ProxySettings(
                "https://repo.maven.apache.org/maven2/", 1440, 1440, true,
                null, null, null, null, null,
                "GOPHER", "192.168.1.10", 7890, null, null, null),
            null, null, null, null)));
    assertTrue(ex.getMessage().contains("outboundProxyType"));
  }

  @Test
  void outboundProxyPasswordWithoutUsernameIsRejected() {
    StubRepositoryDao repositories = new StubRepositoryDao(repository(1L));
    RepositoryService service = service(repositories);

    RepositoryValidationException ex = assertThrows(RepositoryValidationException.class, () -> service.create(
        new CreateCommand(
            "maven-proxy",
            "maven2-proxy",
            true,
            "default",
            true,
            null,
            new ProxySettings(
                "https://repo.maven.apache.org/maven2/", 1440, 1440, true,
                null, null, null, null, null,
                "HTTP", "192.168.1.10", 7890, null, "clash-pass", null),
            null, null, null, null)));
    assertTrue(ex.getMessage().contains("outboundProxyUsername"));
  }

  @Test
  void createTerraformProxyDefaultsRemoteUrlWhenProxySettingsAreMissing() {
    StubRepositoryDao repositories = new StubRepositoryDao(repository(1L));
    RepositoryService service = service(repositories);

    RepositoryView created = service.create(new CreateCommand(
        "terraform-proxy",
        "terraform-proxy",
        true,
        "default",
        true,
        null,
        null,
        null,
        null,
        null,
        null));

    assertEquals("https://registry.terraform.io/", created.proxy().remoteUrl());
    assertEquals("https://registry.terraform.io/", repositories.repository.proxyRemoteUrl());
    Map<?, ?> proxy = (Map<?, ?>) repositories.repository.attributes().get("proxy");
    assertEquals("https://registry.terraform.io/", proxy.get("remoteUrl"));
  }

  @Test
  void createAnsibleGalaxyProxyDefaultsAndNormalizesRemoteUrl() {
    StubRepositoryDao repositories = new StubRepositoryDao(repository(1L));
    RepositoryService service = service(repositories);

    RepositoryView defaulted = service.create(new CreateCommand(
        "ansible-default", "ansiblegalaxy-proxy", true, "default", true,
        null, null, null, null, null, null));
    assertEquals("https://galaxy.ansible.com/", defaulted.proxy().remoteUrl());

    StubRepositoryDao customRepositories = new StubRepositoryDao(repository(1L));
    RepositoryView custom = service(customRepositories).create(new CreateCommand(
        "ansible-custom", "ansiblegalaxy-proxy", true, "default", true,
        null, new ProxySettings("https://galaxy.ansible.com/api", 60, 30, true),
        null, null, null, null));
    assertEquals("https://galaxy.ansible.com/api/", custom.proxy().remoteUrl());
    assertEquals("https://galaxy.ansible.com/api/", customRepositories.repository.proxyRemoteUrl());
  }

  @Test
  void createComposerProxyWithBlankRemoteKeepsOutboundProxyWhenDefaultingRemoteUrl() {
    StubRepositoryDao repositories = new StubRepositoryDao(repository(1L));
    RepositoryService service = service(repositories);

    RepositoryView created = service.create(new CreateCommand(
        "composer-proxy",
        "composer-proxy",
        true,
        "default",
        true,
        null,
        new ProxySettings("", 60, 30, true,
            null, null, null, null, null,
            "HTTP", "192.168.1.30", 7890, null, null, null),
        null,
        null,
        null,
        null));

    assertEquals("https://repo.packagist.org/", created.proxy().remoteUrl());
    assertEquals("HTTP", created.proxy().outboundProxyType());
    assertEquals("192.168.1.30", created.proxy().outboundProxyHost());
    assertEquals(7890, created.proxy().outboundProxyPort());
    Map<?, ?> proxy = (Map<?, ?>) repositories.repository.attributes().get("proxy");
    assertEquals("192.168.1.30", proxy.get("outboundProxyHost"));
  }

  @Test
  void createPubProxyDefaultsRemoteUrlWhenProxySettingsAreMissing() {
    StubRepositoryDao repositories = new StubRepositoryDao(repository(1L));
    RepositoryService service = service(repositories);

    RepositoryView created = service.create(new CreateCommand(
        "pub-proxy",
        "pub-proxy",
        true,
        "default",
        true,
        null,
        null,
        null,
        null,
        null,
        null));

    assertEquals("https://pub.dev/", created.proxy().remoteUrl());
    assertEquals("https://pub.dev/", repositories.repository.proxyRemoteUrl());
    Map<?, ?> proxy = (Map<?, ?>) repositories.repository.attributes().get("proxy");
    assertEquals("https://pub.dev/", proxy.get("remoteUrl"));
  }

  @Test
  void createPubProxyDefaultsRemoteUrlWhenProxyRemoteIsBlank() {
    StubRepositoryDao repositories = new StubRepositoryDao(repository(1L));
    RepositoryService service = service(repositories);

    RepositoryView created = service.create(new CreateCommand(
        "pub-proxy",
        "pub-proxy",
        true,
        "default",
        true,
        null,
        new ProxySettings("  ", 60, 30, true),
        null,
        null,
        null,
        null));

    assertEquals("https://pub.dev/", created.proxy().remoteUrl());
    assertEquals(60, created.proxy().contentMaxAgeMinutes());
    assertEquals(30, created.proxy().metadataMaxAgeMinutes());
  }

  @Test
  void createPubProxyWithBlankRemoteKeepsOutboundProxyWhenDefaultingRemoteUrl() {
    StubRepositoryDao repositories = new StubRepositoryDao(repository(1L));
    RepositoryService service = service(repositories);

    RepositoryView created = service.create(new CreateCommand(
        "pub-proxy",
        "pub-proxy",
        true,
        "default",
        true,
        null,
        new ProxySettings("  ", 60, 30, true,
            null, null, null, null, null,
            "HTTP", "192.168.1.10", 7890, "clash-user", "clash-pass", null),
        null,
        null,
        null,
        null));

    assertEquals("https://pub.dev/", created.proxy().remoteUrl());
    assertEquals("HTTP", created.proxy().outboundProxyType());
    assertEquals("192.168.1.10", created.proxy().outboundProxyHost());
    assertEquals(7890, created.proxy().outboundProxyPort());
    assertEquals("clash-user", created.proxy().outboundProxyUsername());
    Map<?, ?> proxy = (Map<?, ?>) repositories.repository.attributes().get("proxy");
    assertEquals("https://pub.dev/", proxy.get("remoteUrl"));
    assertEquals("192.168.1.10", proxy.get("outboundProxyHost"));
    assertEquals("clash-pass", proxy.get("outboundProxyPassword"));
  }

  @Test
  void createTerraformProxyWithBlankRemoteKeepsOutboundProxyWhenDefaultingRemoteUrl() {
    StubRepositoryDao repositories = new StubRepositoryDao(repository(1L));
    RepositoryService service = service(repositories);

    RepositoryView created = service.create(new CreateCommand(
        "terraform-proxy",
        "terraform-proxy",
        true,
        "default",
        true,
        null,
        new ProxySettings(null, null, null, null,
            null, null, null, null, null,
            "SOCKS", "192.168.1.20", 7891, null, null, null),
        null,
        null,
        null,
        null));

    assertEquals("https://registry.terraform.io/", created.proxy().remoteUrl());
    assertEquals("SOCKS", created.proxy().outboundProxyType());
    assertEquals("192.168.1.20", created.proxy().outboundProxyHost());
    assertEquals(7891, created.proxy().outboundProxyPort());
  }

  @Test
  void createComposerProxyDefaultsToPackagistWhenProxySettingsAreMissing() {
    StubRepositoryDao repositories = new StubRepositoryDao(repository(1L));
    RepositoryService service = service(repositories);

    RepositoryView created = service.create(new CreateCommand(
        "composer-proxy",
        "composer-proxy",
        true,
        "default",
        true,
        null,
        null,
        null,
        null,
        null,
        null));

    assertEquals("https://repo.packagist.org/", created.proxy().remoteUrl());
    assertEquals("https://repo.packagist.org/", repositories.repository.proxyRemoteUrl());
  }

  @Test
  void createSwiftProxyDefaultsAndNormalizesRemoteToGitHubRoot() {
    StubRepositoryDao repositories = new StubRepositoryDao(repository(1L));
    RepositoryService service = service(repositories);

    RepositoryView created = service.create(new CreateCommand(
        "swift-proxy",
        "swift-proxy",
        true,
        "default",
        true,
        null,
        new ProxySettings("https://GITHUB.com:443", 60, 30, true),
        null,
        null,
        null,
        null));

    assertEquals("https://github.com/", created.proxy().remoteUrl());
    assertEquals("https://github.com/", repositories.repository.proxyRemoteUrl());
  }

  @Test
  void createSwiftProxyRejectsRepositorySpecificOrNonGithubRemote() {
    StubRepositoryDao repositories = new StubRepositoryDao(repository(1L));
    RepositoryService service = service(repositories);

    RepositoryValidationException repositoryPath = assertThrows(
        RepositoryValidationException.class,
        () -> service.create(new CreateCommand(
            "swift-proxy",
            "swift-proxy",
            true,
            "default",
            true,
            null,
            new ProxySettings("https://github.com/apple/swift-nio", 60, 30, true),
            null,
            null,
            null,
            null)));
    RepositoryValidationException wrongHost = assertThrows(
        RepositoryValidationException.class,
        () -> service.create(new CreateCommand(
            "swift-proxy-2",
            "swift-proxy",
            true,
            "default",
            true,
            null,
            new ProxySettings("https://gitlab.com/", 60, 30, true),
            null,
            null,
            null,
            null)));

    assertEquals(
        "Swift proxy.remoteUrl must be the GitHub base URL https://github.com/",
        repositoryPath.getMessage());
    assertEquals(repositoryPath.getMessage(), wrongHost.getMessage());
  }

  @Test
  void swiftProxyRoundTripKeepsOutboundProxyThroughToRuntime() {
    // The Swift remote-URL normalization used to rebuild ProxySettings through the compatibility
    // constructor, silently nulling every outbound proxy field on both create and update.
    StubRepositoryDao repositories = new StubRepositoryDao(repository(1L));
    RepositoryRuntimeRegistry runtimes = new RepositoryRuntimeRegistry(repositories, 0);
    RepositoryService service = new RepositoryService(
        repositories,
        new StubBlobStoreDao(),
        new StubSecurityDao(),
        runtimes,
        "/repository");

    RepositoryView created = service.create(new CreateCommand(
        "swift-proxy",
        "swift-proxy",
        true,
        "default",
        true,
        null,
        new ProxySettings("https://github.com", 60, 30, true,
            null, null, null, null, null,
            "HTTP", "192.168.1.40", 7890, "clash-user", "clash-pass", null),
        null,
        null,
        null,
        null));

    assertEquals("https://github.com/", created.proxy().remoteUrl());
    assertEquals("HTTP", created.proxy().outboundProxyType());
    assertEquals("192.168.1.40", created.proxy().outboundProxyHost());
    assertEquals(7890, created.proxy().outboundProxyPort());
    assertEquals("clash-user", created.proxy().outboundProxyUsername());
    assertEquals(true, created.proxy().outboundProxyPasswordConfigured());
    Map<?, ?> storedProxy = (Map<?, ?>) repositories.repository.attributes().get("proxy");
    assertEquals("192.168.1.40", storedProxy.get("outboundProxyHost"));
    assertEquals("clash-pass", storedProxy.get("outboundProxyPassword"));

    OutboundProxyConfig runtimeProxy =
        runtimes.resolve("swift-proxy").orElseThrow().outboundProxy();
    assertEquals(OutboundProxyConfig.Type.HTTP, runtimeProxy.type());
    assertEquals("192.168.1.40", runtimeProxy.host());
    assertEquals(7890, runtimeProxy.port());
    assertEquals("clash-user", runtimeProxy.username());
    assertEquals("clash-pass", runtimeProxy.password());

    RepositoryView updated = service.update("swift-proxy",
        new UpdateCommand(true, null, null, null,
            new ProxySettings("https://GITHUB.com:443/", 120, 60, true,
                null, null, null, null, null,
                "SOCKS", "192.168.1.41", 7891, "socks-user", "socks-pass", null),
            null, null, null, null));

    assertEquals("https://github.com/", updated.proxy().remoteUrl());
    assertEquals("SOCKS", updated.proxy().outboundProxyType());
    assertEquals("192.168.1.41", updated.proxy().outboundProxyHost());
    assertEquals(7891, updated.proxy().outboundProxyPort());
    OutboundProxyConfig updatedRuntimeProxy =
        runtimes.resolve("swift-proxy").orElseThrow().outboundProxy();
    assertEquals(OutboundProxyConfig.Type.SOCKS, updatedRuntimeProxy.type());
    assertEquals("192.168.1.41", updatedRuntimeProxy.host());
    assertEquals(7891, updatedRuntimeProxy.port());
    assertEquals("socks-user", updatedRuntimeProxy.username());
    assertEquals("socks-pass", updatedRuntimeProxy.password());
  }

  @Test
  void replaceMembersAllowsNestedPubGroupMembers() {
    StubRepositoryDao repositories = new StubRepositoryDao(
        pubGroupRepository(10L, "pub-root"),
        pubHostedRepository(11L, "pub-hosted"),
        pubGroupRepository(12L, "pub-nested"));
    RepositoryService service = service(repositories);

    RepositoryView updated = service.replaceMembers("pub-root", List.of("pub-hosted", "pub-nested"));

    assertEquals(List.of("pub-hosted", "pub-nested"), updated.group().memberNames());
    assertEquals(List.of(11L, 12L), repositories.membersByGroupId.get(10L));
  }

  @Test
  void replaceMembersAllowsNestedComposerGroupMembers() {
    StubRepositoryDao repositories = new StubRepositoryDao(
        composerGroupRepository(30L, "composer-root"),
        composerHostedRepository(31L, "composer-hosted"),
        composerGroupRepository(32L, "composer-nested"));
    RepositoryService service = service(repositories);

    RepositoryView updated = service.replaceMembers(
        "composer-root", List.of("composer-hosted", "composer-nested"));

    assertEquals(List.of("composer-hosted", "composer-nested"), updated.group().memberNames());
    assertEquals(List.of(31L, 32L), repositories.membersByGroupId.get(30L));
  }

  @Test
  void replaceMembersAllowsOrderedNestedSwiftGroups() {
    StubRepositoryDao repositories = new StubRepositoryDao(
        swiftGroupRepository(40L, "swift-root"),
        swiftHostedRepository(41L, "swift-hosted"),
        swiftGroupRepository(42L, "swift-nested"));
    RepositoryService service = service(repositories);

    RepositoryView updated = service.replaceMembers(
        "swift-root", List.of("swift-nested", "swift-hosted"));

    assertEquals(List.of("swift-nested", "swift-hosted"), updated.group().memberNames());
    assertEquals(List.of(42L, 41L), repositories.membersByGroupId.get(40L));
  }

  @Test
  void replaceMembersAllowsOrderedNestedAnsibleGalaxyGroups() {
    StubRepositoryDao repositories = new StubRepositoryDao(
        ansibleGroupRepository(50L, "ansible-root"),
        ansibleHostedRepository(51L, "ansible-hosted"),
        ansibleGroupRepository(52L, "ansible-nested"));
    RepositoryService service = service(repositories);

    RepositoryView updated = service.replaceMembers(
        "ansible-root", List.of("ansible-nested", "ansible-hosted"));

    assertEquals(List.of("ansible-nested", "ansible-hosted"), updated.group().memberNames());
    assertEquals(List.of(52L, 51L), repositories.membersByGroupId.get(50L));
  }

  @Test
  void replacingAnsibleMembersInvalidatesDurableGroupBindings() {
    StubRepositoryDao repositories = new StubRepositoryDao(
        ansibleGroupRepository(50L, "ansible-root"),
        ansibleHostedRepository(51L, "ansible-hosted"));
    AnsibleGalaxyRegistryDao ansible = mock(AnsibleGalaxyRegistryDao.class);
    RepositoryService service = service(repositories);
    service.setAnsibleGalaxyRegistry(ansible);

    service.replaceMembers("ansible-root", List.of("ansible-hosted"));

    verify(ansible).nextGroupConfigRevision(50L);
    verify(ansible).deleteGroupBindings(50L);
  }

  @Test
  void updatingAnsibleMemberInvalidatesEveryContainingGroupTransitively() {
    StubRepositoryDao repositories = new StubRepositoryDao(
        ansibleHostedRepository(51L, "ansible-hosted"),
        ansibleGroupRepository(52L, "ansible-nested"),
        ansibleGroupRepository(50L, "ansible-root"));
    repositories.replaceMembers(52L, List.of(51L));
    repositories.replaceMembers(50L, List.of(52L));
    AnsibleGalaxyRegistryDao ansible = mock(AnsibleGalaxyRegistryDao.class);
    RepositoryService service = service(repositories);
    service.setAnsibleGalaxyRegistry(ansible);

    service.update("ansible-hosted",
        new UpdateCommand(false, null, null, null, null, null, null, null, null));

    verify(ansible).nextGroupConfigRevision(52L);
    verify(ansible).deleteGroupBindings(52L);
    verify(ansible).nextGroupConfigRevision(50L);
    verify(ansible).deleteGroupBindings(50L);
  }

  @Test
  void deletingAnsibleRepositoryDeletesProtocolMetadataBeforeRepositoryRow() {
    StubRepositoryDao repositories = new StubRepositoryDao(
        ansibleHostedRepository(51L, "ansible-hosted"));
    AnsibleGalaxyRegistryDao ansible = mock(AnsibleGalaxyRegistryDao.class);
    RepositoryService service = service(repositories);
    service.setAnsibleGalaxyRegistry(ansible);

    service.delete("ansible-hosted");

    verify(ansible).deleteRepositoryState(51L);
    assertTrue(repositories.findByName("ansible-hosted").isEmpty());
  }

  @Test
  void createsAndReplacesNestedCondaGroupsWithDurableRevisionInvalidation() {
    StubRepositoryDao repositories = new StubRepositoryDao(
        condaHostedRepository(61L, "conda-hosted"),
        condaGroupRepository(62L, "conda-nested"));
    CondaRegistryDao conda = mock(CondaRegistryDao.class);
    RepositoryService service = service(repositories);
    service.setCondaRegistry(conda);

    RepositoryView created = service.create(new CreateCommand(
        "conda-root", "conda-group", true, "default", true,
        null, null, null, null, null,
        new GroupSettings(List.of("conda-nested", "conda-hosted"))));

    assertEquals(List.of("conda-nested", "conda-hosted"), created.group().memberNames());
    verify(conda).nextRepositoryRevision(100L);

    RepositoryView updated = service.replaceMembers(
        "conda-root", List.of("conda-hosted", "conda-nested"));
    assertEquals(List.of("conda-hosted", "conda-nested"), updated.group().memberNames());
    verify(conda, org.mockito.Mockito.times(2)).nextRepositoryRevision(100L);
    verify(conda).deleteGroupSourceBindings(100L);
  }

  @Test
  void updatingCondaMemberInvalidatesEveryContainingGroupTransitively() {
    StubRepositoryDao repositories = new StubRepositoryDao(
        condaHostedRepository(61L, "conda-hosted"),
        condaGroupRepository(62L, "conda-nested"),
        condaGroupRepository(63L, "conda-root"));
    repositories.replaceMembers(62L, List.of(61L));
    repositories.replaceMembers(63L, List.of(62L));
    CondaRegistryDao conda = mock(CondaRegistryDao.class);
    RepositoryService service = service(repositories);
    service.setCondaRegistry(conda);

    service.update("conda-hosted",
        new UpdateCommand(false, null, null, null, null, null, null, null, null));

    verify(conda).nextRepositoryRevision(61L);
    verify(conda).nextRepositoryRevision(62L);
    verify(conda).deleteGroupSourceBindings(62L);
    verify(conda).nextRepositoryRevision(63L);
    verify(conda).deleteGroupSourceBindings(63L);
  }

  @Test
  void deletingCondaRepositoryDeletesProtocolState() {
    StubRepositoryDao repositories = new StubRepositoryDao(
        condaHostedRepository(61L, "conda-hosted"));
    CondaRegistryDao conda = mock(CondaRegistryDao.class);
    RepositoryService service = service(repositories);
    service.setCondaRegistry(conda);

    service.delete("conda-hosted");

    verify(conda).deleteRepositoryState(61L);
    assertTrue(repositories.findByName("conda-hosted").isEmpty());
  }

  @Test
  void createsAndReplacesConanGroupsWithDurableRevisionInvalidation() {
    StubRepositoryDao repositories = new StubRepositoryDao(
        conanHostedRepository(71L, "conan-hosted"),
        conanHostedRepository(72L, "conan-second"));
    ConanRegistryDao conan = mock(ConanRegistryDao.class);
    RepositoryService service = service(repositories);
    service.setConanRegistry(conan);

    RepositoryView created = service.create(new CreateCommand(
        "conan-root", "conan-group", true, "default", true,
        null, null, null, null, null,
        new GroupSettings(List.of("conan-second", "conan-hosted"))));

    assertEquals(List.of("conan-second", "conan-hosted"), created.group().memberNames());
    verify(conan).nextRepositoryRevision(100L);

    RepositoryView updated = service.replaceMembers(
        "conan-root", List.of("conan-hosted", "conan-second"));
    assertEquals(List.of("conan-hosted", "conan-second"), updated.group().memberNames());
    verify(conan, org.mockito.Mockito.times(2)).nextRepositoryRevision(100L);
    verify(conan).deleteGroupBindings(100L);
  }

  @Test
  void updatingConanMemberInvalidatesEveryContainingGroupTransitively() {
    StubRepositoryDao repositories = new StubRepositoryDao(
        conanHostedRepository(71L, "conan-hosted"),
        conanGroupRepository(72L, "conan-nested"),
        conanGroupRepository(73L, "conan-root"));
    repositories.replaceMembers(72L, List.of(71L, 73L));
    repositories.replaceMembers(73L, List.of(72L));
    ConanRegistryDao conan = mock(ConanRegistryDao.class);
    RepositoryService service = service(repositories);
    service.setConanRegistry(conan);

    service.update("conan-hosted",
        new UpdateCommand(false, null, null, null, null, null, null, null, null));

    verify(conan).nextRepositoryRevision(71L);
    verify(conan).nextRepositoryRevision(72L);
    verify(conan).deleteGroupBindings(72L);
    verify(conan).nextRepositoryRevision(73L);
    verify(conan).deleteGroupBindings(73L);
  }

  @Test
  void deletingConanRepositoryDeletesProtocolState() {
    StubRepositoryDao repositories = new StubRepositoryDao(
        conanHostedRepository(71L, "conan-hosted"));
    ConanRegistryDao conan = mock(ConanRegistryDao.class);
    RepositoryService service = service(repositories);
    service.setConanRegistry(conan);

    service.delete("conan-hosted");

    verify(conan).deleteRepositoryState(71L);
    assertTrue(repositories.findByName("conan-hosted").isEmpty());
  }

  @Test
  void createConanProxyDefaultsTheOfficialConanCenterRemote() {
    StubRepositoryDao repositories = new StubRepositoryDao(repository(1L));
    RepositoryView created = service(repositories).create(new CreateCommand(
        "conan-proxy", "conan-proxy", true, "default", true,
        null, null, null, null, null, null));

    assertEquals("https://center2.conan.io/", created.proxy().remoteUrl());
  }

  @Test
  void deleteRejectsRepositoryReferencedByCleanupPolicyOrActiveRun() {
    StubRepositoryDao repositories = new StubRepositoryDao(repository(1L));
    CleanupPolicyDao cleanupPolicies = mock(CleanupPolicyDao.class);
    org.mockito.Mockito.when(cleanupPolicies.hasRepositoryReferences(10L)).thenReturn(true);
    RepositoryService service = service(repositories);
    service.setCleanupPolicyDao(cleanupPolicies);

    RepositoryValidationException failure = assertThrows(
        RepositoryValidationException.class,
        () -> service.delete("maven-releases"));

    assertTrue(failure.getMessage().contains("cleanup policy or active cleanup run"));
    assertTrue(repositories.findByName("maven-releases").isPresent());
  }

  @Test
  void replaceMembersRejectsSwiftGroupCycles() {
    StubRepositoryDao repositories = new StubRepositoryDao(
        swiftGroupRepository(40L, "swift-root"),
        swiftGroupRepository(42L, "swift-nested"));
    repositories.replaceMembers(42L, List.of(40L));
    RepositoryService service = service(repositories);

    RepositoryValidationException thrown = assertThrows(
        RepositoryValidationException.class,
        () -> service.replaceMembers("swift-root", List.of("swift-nested")));

    assertTrue(thrown.getMessage().contains("cyclic-groups=[swift-nested]"));
  }

  @Test
  void replaceMembersStillRejectsNestedGroupsForOtherFormats() {
    StubRepositoryDao repositories = new StubRepositoryDao(
        mavenGroupRepository(20L, "maven-public"),
        mavenGroupRepository(21L, "maven-nested"));
    RepositoryService service = service(repositories);

    RepositoryValidationException thrown = assertThrows(RepositoryValidationException.class,
        () -> service.replaceMembers("maven-public", List.of("maven-nested")));

    assertTrue(thrown.getMessage().contains("nested-groups=[maven-nested]"));
  }

  @Test
  void replaceMembersRejectsPubGroupCycles() {
    StubRepositoryDao repositories = new StubRepositoryDao(
        pubGroupRepository(10L, "pub-root"),
        pubGroupRepository(12L, "pub-nested"));
    repositories.replaceMembers(12L, List.of(10L));
    RepositoryService service = service(repositories);

    RepositoryValidationException thrown = assertThrows(RepositoryValidationException.class,
        () -> service.replaceMembers("pub-root", List.of("pub-nested")));

    assertTrue(thrown.getMessage().contains("cyclic-groups=[pub-nested]"));
  }

  @Test
  void scopedUpdatePreservesDormantCredentialsAndAllOtherRepositorySettings() {
    RepositoryRecord original = mavenProxyWithOutboundProxy("saved-secret");
    var repositories = new StubRepositoryDao(original);
    var service = service(repositories);
    assertEquals(OutboundProxyConfig.Mode.OVERRIDE, service.get(original.name()).proxy().outboundProxyMode());
    service.updateOutboundProxy(original.name(), new RepositoryCommands.OutboundProxyCommand(
        OutboundProxyConfig.Mode.DIRECT, null, null, null, null, null, false, OutboundProxyConfig.Mode.OVERRIDE));
    RepositoryRecord updated = repositories.findByName(original.name()).orElseThrow();
    var expected = new java.util.LinkedHashMap<>(original.attributes());
    var storedProxy = new java.util.LinkedHashMap<>((Map<?, ?>) expected.get("proxy"));
    @SuppressWarnings("unchecked")
    var newProxy = (Map<String, Object>) (Map<?, ?>) storedProxy;
    newProxy.put("outboundProxyMode", "DIRECT");
    expected.put("proxy", newProxy);
    assertEquals(expected, updated.attributes());
    assertEquals(original.proxyRemoteUrl(), updated.proxyRemoteUrl());
    assertEquals(original.online(), updated.online());
    assertEquals(OutboundProxyConfig.Mode.DIRECT, service.get(original.name()).proxy().outboundProxyMode());
    assertTrue(service.get(original.name()).proxy().outboundProxyPasswordConfigured());
    assertNull(service.get(original.name()).proxy().outboundProxyPassword());
  }

  @Test
  void updateEvictsCachedProxyClientWhenOutboundCredentialsRotate() throws Exception {
    StubRepositoryDao repositories = new StubRepositoryDao(mavenProxyWithOutboundProxy("old-pass"));
    try (ProxiedHttpClientFactory factory = new ProxiedHttpClientFactory(60000, 10000)) {
      RepositoryService service = service(repositories, factory);
      OutboundProxyConfig oldConfig = new OutboundProxyConfig(
          OutboundProxyConfig.Type.HTTP, "192.168.1.10", 7890, "clash-user", "old-pass");
      Object staleClient = factory.clientFor("maven-proxy", oldConfig);

      service.update("maven-proxy",
          new UpdateCommand(true, null, null, null,
              new ProxySettings(
                  "https://repo.maven.apache.org/maven2/", 1440, 1440, true,
                  null, null, null, null, null,
                  "HTTP", "192.168.1.10", 7890, "clash-user", "new-pass", null),
              null, null, null, null));

      assertNotSame(staleClient, factory.clientFor("maven-proxy", oldConfig),
          "a credential rotation must evict the stale pooled client immediately");
    }
  }

  @Test
  void updateKeepsCachedProxyClientWhenOutboundProxyIsUntouched() throws Exception {
    StubRepositoryDao repositories = new StubRepositoryDao(mavenProxyWithOutboundProxy("clash-pass"));
    try (ProxiedHttpClientFactory factory = new ProxiedHttpClientFactory(60000, 10000)) {
      RepositoryService service = service(repositories, factory);
      OutboundProxyConfig config = new OutboundProxyConfig(
          OutboundProxyConfig.Type.HTTP, "192.168.1.10", 7890, "clash-user", "clash-pass");
      Object cachedClient = factory.clientFor("maven-proxy", config);

      service.update("maven-proxy",
          new UpdateCommand(false, null, null, null, null, null, null, null, null));

      assertSame(cachedClient, factory.clientFor("maven-proxy", config),
          "an update that does not touch the outbound proxy must keep the pooled client");
    }
  }

  @Test
  void updateEvictsCachedProxyClientWhenOutboundProxyIsCleared() throws Exception {
    StubRepositoryDao repositories = new StubRepositoryDao(mavenProxyWithOutboundProxy("clash-pass"));
    try (ProxiedHttpClientFactory factory = new ProxiedHttpClientFactory(60000, 10000)) {
      RepositoryService service = service(repositories, factory);
      OutboundProxyConfig oldConfig = new OutboundProxyConfig(
          OutboundProxyConfig.Type.HTTP, "192.168.1.10", 7890, "clash-user", "clash-pass");
      Object staleClient = factory.clientFor("maven-proxy", oldConfig);

      service.update("maven-proxy",
          new UpdateCommand(true, null, null, null,
              new ProxySettings(
                  "https://repo.maven.apache.org/maven2/", 1440, 1440, true,
                  null, null, null, null, null,
                  "", null, null, null, null, null),
              null, null, null, null));

      assertNotSame(staleClient, factory.clientFor("maven-proxy", oldConfig),
          "clearing the proxy must evict the stale pooled client immediately");
    }
  }

  @Test
  void deleteEvictsCachedOutboundProxyClient() throws Exception {
    StubRepositoryDao repositories = new StubRepositoryDao(mavenProxyWithOutboundProxy("clash-pass"));
    try (ProxiedHttpClientFactory factory = new ProxiedHttpClientFactory(60000, 10000)) {
      RepositoryService service = service(repositories, factory);
      OutboundProxyConfig config = new OutboundProxyConfig(
          OutboundProxyConfig.Type.HTTP, "192.168.1.10", 7890, "clash-user", "clash-pass");
      Object staleClient = factory.clientFor("maven-proxy", config);

      service.delete("maven-proxy");

      assertNotSame(staleClient, factory.clientFor("maven-proxy", config),
          "deleting the repository must evict its pooled proxy client immediately");
    }
  }

  @Test
  void updateKeepsOtherRepositoryClientWhenProxyConfigsAreIdentical() throws Exception {
    StubRepositoryDao repositories = new StubRepositoryDao(
        mavenProxyWithOutboundProxy("clash-pass"),
        mavenProxyWithOutboundProxy(2L, "maven-proxy-two", "clash-pass"));
    try (ProxiedHttpClientFactory factory = new ProxiedHttpClientFactory(60000, 10000)) {
      RepositoryService service = service(repositories, factory);
      OutboundProxyConfig shared = new OutboundProxyConfig(
          OutboundProxyConfig.Type.HTTP, "192.168.1.10", 7890, "clash-user", "clash-pass");
      Object otherClient = factory.clientFor("maven-proxy-two", shared);

      service.update("maven-proxy",
          new UpdateCommand(true, null, null, null,
              new ProxySettings(
                  "https://repo.maven.apache.org/maven2/", 1440, 1440, true,
                  null, null, null, null, null,
                  "HTTP", "192.168.1.10", 7890, "clash-user", "rotated-pass", null),
              null, null, null, null));

      assertSame(otherClient, factory.clientFor("maven-proxy-two", shared),
          "updating one repository must not close the other repository's pooled client, "
              + "even when both share identical proxy settings");
    }
  }

  @Test
  void deleteKeepsOtherRepositoryClientWhenProxyConfigsAreIdentical() throws Exception {
    StubRepositoryDao repositories = new StubRepositoryDao(
        mavenProxyWithOutboundProxy("clash-pass"),
        mavenProxyWithOutboundProxy(2L, "maven-proxy-two", "clash-pass"));
    try (ProxiedHttpClientFactory factory = new ProxiedHttpClientFactory(60000, 10000)) {
      RepositoryService service = service(repositories, factory);
      OutboundProxyConfig shared = new OutboundProxyConfig(
          OutboundProxyConfig.Type.HTTP, "192.168.1.10", 7890, "clash-user", "clash-pass");
      Object otherClient = factory.clientFor("maven-proxy-two", shared);

      service.delete("maven-proxy");

      assertSame(otherClient, factory.clientFor("maven-proxy-two", shared),
          "deleting one repository must not close the other repository's pooled client, "
              + "even when both share identical proxy settings");
    }
  }

  private static RepositoryRecord mavenProxyWithOutboundProxy(String outboundPassword) {
    return mavenProxyWithOutboundProxy(1L, "maven-proxy", outboundPassword);
  }

  private static ProxySettings proxyWithRedirectHosts(
      String remoteUrl, List<String> allowedRedirectHosts) {
    return new ProxySettings(
        remoteUrl,
        1440,
        1440,
        true,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        allowedRedirectHosts);
  }

  private static RepositoryRecord mavenProxyWithOutboundProxy(
      long id, String name, String outboundPassword) {
    Map<String, Object> proxy = new LinkedHashMap<>();
    proxy.put("remoteUrl", "https://repo.maven.apache.org/maven2/");
    proxy.put("outboundProxyType", "HTTP");
    proxy.put("outboundProxyHost", "192.168.1.10");
    proxy.put("outboundProxyPort", 7890);
    proxy.put("outboundProxyUsername", "clash-user");
    proxy.put("outboundProxyPassword", outboundPassword);
    Map<String, Object> attributes = new LinkedHashMap<>();
    attributes.put("recipe", "maven2-proxy");
    attributes.put("proxy", proxy);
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
        null,
        true,
        attributes);
  }

  static RepositoryService emptyService() {
    return service(new StubRepositoryDao());
  }

  private static RepositoryService service(StubRepositoryDao repositories) {
    return new RepositoryService(
        repositories,
        new StubBlobStoreDao(),
        new StubSecurityDao(),
        new RepositoryRuntimeRegistry(repositories, 0),
        "/repository");
  }

  private static void assertInvalidApt(RepositoryType type, AptSettings settings) {
    RepositoryService service = service(new StubRepositoryDao(repository(1L)));
    String recipe = type == RepositoryType.HOSTED ? "apt-hosted" : "apt-proxy";
    HostedSettings hosted = type == RepositoryType.HOSTED
        ? new HostedSettings("ALLOW", null, null) : null;
    ProxySettings proxy = type == RepositoryType.PROXY
        ? new ProxySettings("https://deb.debian.org/debian/", 60, 30, true) : null;
    assertThrows(RepositoryValidationException.class, () -> service.create(new CreateCommand(
        "invalid-apt-" + System.nanoTime(), recipe, true, "default", true,
        hosted, proxy, null, null, null, null, settings)));
  }

  private static void assertInvalidAlpine(
      RepositoryType type, boolean online, AlpineSettings settings) {
    RepositoryService service = service(new StubRepositoryDao(repository(1L)));
    String recipe = type == RepositoryType.HOSTED ? "alpine-hosted" : "alpine-proxy";
    HostedSettings hosted = type == RepositoryType.HOSTED
        ? new HostedSettings("ALLOW", null, null) : null;
    ProxySettings proxy = type == RepositoryType.PROXY
        ? new ProxySettings("https://dl-cdn.alpinelinux.org/alpine/", 60, 30, true) : null;
    assertThrows(RepositoryValidationException.class, () -> service.create(new CreateCommand(
        "invalid-alpine", recipe, online, "default", true,
        hosted, proxy, null, null, null, null, null, settings)));
  }

  private static AlpineSettings alpineSettings(
      String metadataMode, boolean verify, List<String> upstreamKeys) {
    return new AlpineSettings(
        List.of("v3.23"), List.of("main"), List.of("x86_64"), metadataMode,
        verify, true, "key.rsa.pub", "RSA", "fixture", upstreamKeys);
  }

  private static AlpineRegistryDao.SuiteState suite(long repositoryId) {
    return new AlpineRegistryDao.SuiteState(
        repositoryId, "v3.23/main/x86_64", 2L, java.time.Instant.EPOCH, 1L, 1,
        java.time.Instant.EPOCH, null, null, java.time.Instant.EPOCH);
  }

  private static RepositoryRecord alpineRepository(
      long id, String name, RepositoryType type, List<String> memberNames) {
    AlpineSettings settings = alpineSettings("RESIGN", true, List.of());
    Map<String, Object> alpine = new LinkedHashMap<>();
    alpine.put("distributions", settings.distributions());
    alpine.put("channels", settings.channels());
    alpine.put("architectures", settings.architectures());
    alpine.put("metadataMode", settings.metadataMode());
    alpine.put("verifyUpstreamSignatures", settings.verifyUpstreamSignatures());
    alpine.put("staleIfError", settings.staleIfError());
    alpine.put("keyFilename", settings.keyFilename());
    alpine.put("signatureType", settings.signatureType());
    alpine.put("description", settings.description());
    alpine.put("upstreamPublicKeys", settings.upstreamPublicKeys());
    Map<String, Object> attributes = new LinkedHashMap<>();
    attributes.put("recipe", "alpine-" + type.name().toLowerCase());
    attributes.put("alpine", alpine);
    if (type == RepositoryType.GROUP) {
      attributes.put("group", Map.of());
    }
    return new RepositoryRecord(
        id, name, RepositoryFormat.ALPINE, type,
        "alpine-" + type.name().toLowerCase(), true, 1L, null, null,
        null, null, type == RepositoryType.HOSTED ? "ALLOW" : null, true, attributes);
  }

  private static RepositoryRecord aptRepository(
      long id, String name, RepositoryType type, String metadataMode, boolean withNullArchitecture) {
    ArrayList<String> architectures = new ArrayList<>();
    architectures.add("amd64");
    if (withNullArchitecture) architectures.add(null);
    architectures.add("arm64");
    Map<String, Object> apt = new LinkedHashMap<>();
    apt.put("distribution", "stable");
    apt.put("component", "main");
    apt.put("architectures", architectures);
    apt.put("flat", false);
    apt.put("enforceDistribution", true);
    apt.put("metadataMode", metadataMode);
    apt.put("validUntilDays", 30);
    apt.put("origin", "kkRepo");
    apt.put("label", "kkRepo");
    Map<String, Object> attributes = new LinkedHashMap<>();
    attributes.put("recipe", type == RepositoryType.HOSTED ? "apt-hosted" : "apt-proxy");
    attributes.put("apt", apt);
    if (type == RepositoryType.PROXY) {
      attributes.put("proxy", Map.of(
          "remoteUrl", "https://deb.debian.org/debian/",
          "contentMaxAgeMinutes", 60,
          "metadataMaxAgeMinutes", 30,
          "autoBlock", true));
    }
    return new RepositoryRecord(
        id, name, RepositoryFormat.APT, type,
        type == RepositoryType.HOSTED ? "apt-hosted" : "apt-proxy",
        true, 1L, null,
        type == RepositoryType.PROXY ? "https://deb.debian.org/debian/" : null,
        null, null, type == RepositoryType.HOSTED ? "ALLOW" : null,
        true, attributes);
  }

  private static RepositoryService service(StubRepositoryDao repositories, ProxiedHttpClientFactory factory) {
    return new RepositoryService(
        repositories,
        new StubBlobStoreDao(),
        new StubSecurityDao(),
        new RepositoryRuntimeRegistry(repositories, 0),
        factory,
        "/repository");
  }

  private static RepositoryService service(StubRepositoryDao repositories, int serverPort, int managementPort) {
    return new RepositoryService(
        repositories,
        new StubBlobStoreDao(),
        new StubSecurityDao(),
        new RepositoryRuntimeRegistry(repositories, 0),
        "/repository",
        serverPort,
        managementPort);
  }

  private static RepositoryRecord repository(long blobStoreId) {
    Map<String, Object> attributes = new LinkedHashMap<>();
    attributes.put("recipe", "maven2-hosted");
    return new RepositoryRecord(
        10L,
        "maven-releases",
        RepositoryFormat.MAVEN2,
        RepositoryType.HOSTED,
        "maven2-hosted",
        true,
        blobStoreId,
        null,
        null,
        "RELEASE",
        "STRICT",
        "ALLOW_ONCE",
        true,
        attributes);
  }

  private static RepositoryRecord helmRepository(long id, String name, RepositoryType type) {
    String recipe = "helm-" + type.name().toLowerCase(java.util.Locale.ROOT);
    return new RepositoryRecord(
        id,
        name,
        RepositoryFormat.HELM,
        type,
        recipe,
        true,
        1L,
        null,
        null,
        null,
        null,
        type == RepositoryType.HOSTED ? "ALLOW" : null,
        true,
        Map.of("recipe", recipe));
  }

  private static RepositoryRecord dockerRepository(long id, String name, int connectorPort) {
    Map<String, Object> docker = new LinkedHashMap<>();
    docker.put("connectorEnabled", true);
    docker.put("connectorPort", connectorPort);
    Map<String, Object> attributes = new LinkedHashMap<>();
    attributes.put("recipe", "docker-hosted");
    attributes.put("docker", docker);
    return new RepositoryRecord(
        id,
        name,
        RepositoryFormat.DOCKER,
        RepositoryType.HOSTED,
        "docker-hosted",
        true,
        1L,
        null,
        null,
        null,
        null,
        "ALLOW",
        true,
        attributes);
  }

  private static RepositoryRecord dockerProxyRepository() {
    Map<String, Object> proxy = new LinkedHashMap<>();
    proxy.put("remoteUrl", "http://127.0.0.1:5000");
    Map<String, Object> attributes = new LinkedHashMap<>();
    attributes.put("recipe", "docker-proxy");
    attributes.put("proxy", proxy);
    return new RepositoryRecord(
        30L,
        "docker-proxy",
        RepositoryFormat.DOCKER,
        RepositoryType.PROXY,
        "docker-proxy",
        true,
        1L,
        null,
        "http://127.0.0.1:5000",
        null,
        null,
        null,
        true,
        attributes);
  }

  private static RepositoryRecord pubHostedRepository(long id, String name) {
    Map<String, Object> attributes = new LinkedHashMap<>();
    attributes.put("recipe", "pub-hosted");
    return new RepositoryRecord(
        id,
        name,
        RepositoryFormat.PUB,
        RepositoryType.HOSTED,
        "pub-hosted",
        true,
        1L,
        null,
        null,
        null,
        null,
        "ALLOW",
        true,
        attributes);
  }

  private static RepositoryRecord pubGroupRepository(long id, String name) {
    Map<String, Object> attributes = new LinkedHashMap<>();
    attributes.put("recipe", "pub-group");
    attributes.put("group", Map.of());
    return new RepositoryRecord(
        id,
        name,
        RepositoryFormat.PUB,
        RepositoryType.GROUP,
        "pub-group",
        true,
        1L,
        null,
        null,
        null,
        null,
        null,
        true,
        attributes);
  }

  private static RepositoryRecord composerHostedRepository(long id, String name) {
    Map<String, Object> attributes = new LinkedHashMap<>();
    attributes.put("recipe", "composer-hosted");
    return new RepositoryRecord(
        id,
        name,
        RepositoryFormat.COMPOSER,
        RepositoryType.HOSTED,
        "composer-hosted",
        true,
        1L,
        null,
        null,
        null,
        null,
        "ALLOW",
        true,
        attributes);
  }

  private static RepositoryRecord swiftHostedRepository(long id, String name) {
    Map<String, Object> attributes = new LinkedHashMap<>();
    attributes.put("recipe", "swift-hosted");
    return new RepositoryRecord(
        id,
        name,
        RepositoryFormat.SWIFT,
        RepositoryType.HOSTED,
        "swift-hosted",
        true,
        1L,
        null,
        null,
        null,
        null,
        "ALLOW_ONCE",
        true,
        attributes);
  }

  private static RepositoryRecord swiftGroupRepository(long id, String name) {
    Map<String, Object> attributes = new LinkedHashMap<>();
    attributes.put("recipe", "swift-group");
    attributes.put("group", Map.of());
    return new RepositoryRecord(
        id,
        name,
        RepositoryFormat.SWIFT,
        RepositoryType.GROUP,
        "swift-group",
        true,
        1L,
        null,
        null,
        null,
        null,
        null,
        true,
        attributes);
  }

  private static RepositoryRecord ansibleHostedRepository(long id, String name) {
    Map<String, Object> attributes = new LinkedHashMap<>();
    attributes.put("recipe", "ansiblegalaxy-hosted");
    return new RepositoryRecord(
        id, name, RepositoryFormat.ANSIBLEGALAXY, RepositoryType.HOSTED,
        "ansiblegalaxy-hosted", true, 1L, null, null, null, null,
        "ALLOW_ONCE", true, attributes);
  }

  private static RepositoryRecord ansibleGroupRepository(long id, String name) {
    Map<String, Object> attributes = new LinkedHashMap<>();
    attributes.put("recipe", "ansiblegalaxy-group");
    attributes.put("group", Map.of());
    return new RepositoryRecord(
        id, name, RepositoryFormat.ANSIBLEGALAXY, RepositoryType.GROUP,
        "ansiblegalaxy-group", true, 1L, null, null, null, null,
        null, true, attributes);
  }

  private static RepositoryRecord condaHostedRepository(long id, String name) {
    Map<String, Object> attributes = new LinkedHashMap<>();
    attributes.put("recipe", "conda-hosted");
    return new RepositoryRecord(
        id, name, RepositoryFormat.CONDA, RepositoryType.HOSTED,
        "conda-hosted", true, 1L, null, null, null, null,
        "ALLOW_ONCE", true, attributes);
  }

  private static RepositoryRecord condaGroupRepository(long id, String name) {
    Map<String, Object> attributes = new LinkedHashMap<>();
    attributes.put("recipe", "conda-group");
    attributes.put("group", Map.of());
    return new RepositoryRecord(
        id, name, RepositoryFormat.CONDA, RepositoryType.GROUP,
        "conda-group", true, 1L, null, null, null, null,
        null, true, attributes);
  }

  private static RepositoryRecord conanHostedRepository(long id, String name) {
    Map<String, Object> attributes = new LinkedHashMap<>();
    attributes.put("recipe", "conan-hosted");
    return new RepositoryRecord(
        id, name, RepositoryFormat.CONAN, RepositoryType.HOSTED,
        "conan-hosted", true, 1L, null, null, null, null,
        "ALLOW_ONCE", true, attributes);
  }

  private static RepositoryRecord conanGroupRepository(long id, String name) {
    Map<String, Object> attributes = new LinkedHashMap<>();
    attributes.put("recipe", "conan-group");
    attributes.put("group", Map.of());
    return new RepositoryRecord(
        id, name, RepositoryFormat.CONAN, RepositoryType.GROUP,
        "conan-group", true, 1L, null, null, null, null,
        null, true, attributes);
  }

  private static RepositoryRecord rHostedRepository(long id, String name) {
    Map<String, Object> attributes = new LinkedHashMap<>();
    attributes.put("recipe", "r-hosted");
    return new RepositoryRecord(
        id, name, RepositoryFormat.R, RepositoryType.HOSTED,
        "r-hosted", true, 1L, null, null, null, null,
        "ALLOW", true, attributes);
  }

  private static RepositoryRecord rGroupRepository(long id, String name) {
    Map<String, Object> attributes = new LinkedHashMap<>();
    attributes.put("recipe", "r-group");
    attributes.put("group", Map.of());
    return new RepositoryRecord(
        id, name, RepositoryFormat.R, RepositoryType.GROUP,
        "r-group", true, 1L, null, null, null, null,
        null, true, attributes);
  }

  private static RepositoryRecord composerGroupRepository(long id, String name) {
    Map<String, Object> attributes = new LinkedHashMap<>();
    attributes.put("recipe", "composer-group");
    attributes.put("group", Map.of());
    return new RepositoryRecord(
        id,
        name,
        RepositoryFormat.COMPOSER,
        RepositoryType.GROUP,
        "composer-group",
        true,
        1L,
        null,
        null,
        null,
        null,
        null,
        true,
        attributes);
  }

  private static RepositoryRecord mavenGroupRepository(long id, String name) {
    Map<String, Object> attributes = new LinkedHashMap<>();
    attributes.put("recipe", "maven2-group");
    attributes.put("group", Map.of());
    return new RepositoryRecord(
        id,
        name,
        RepositoryFormat.MAVEN2,
        RepositoryType.GROUP,
        "maven2-group",
        true,
        1L,
        null,
        null,
        null,
        null,
        null,
        true,
        attributes);
  }

  private static final class StubRepositoryDao extends RepositoryDaoAdapter {
    private final List<RepositoryRecord> repositories = new ArrayList<>();
    private final Map<Long, List<Long>> membersByGroupId = new LinkedHashMap<>();
    private RepositoryRecord repository;
    private RepositoryRecord updated;
    private long nextId = 100L;

    private StubRepositoryDao(RepositoryRecord... repositories) {
      super(null, null);
      for (RepositoryRecord record : repositories) {
        this.repositories.add(record);
      }
      this.repository = repositories.length == 0 ? null : repositories[0];
    }

    @Override
    public Optional<RepositoryRecord> findByName(String name) {
      return repositories.stream()
          .filter(row -> row.name().equals(name))
          .findFirst();
    }

    @Override
    public Optional<RepositoryRecord> findById(long id) {
      return repositories.stream()
          .filter(row -> row.id().equals(id))
          .findFirst();
    }

    @Override
    public boolean existsByName(String name) {
      return repositories.stream().anyMatch(row -> row.name().equals(name));
    }

    @Override
    public List<RepositoryRecord> list() {
      return List.copyOf(repositories);
    }

    @Override
    public long insert(RepositoryRecord record) {
      long id = nextId++;
      RepositoryRecord inserted = new RepositoryRecord(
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
      repositories.add(inserted);
      repository = inserted;
      return id;
    }

    @Override
    public List<RepositoryRecord> listGroupsContaining(long memberRepositoryId) {
      return membersByGroupId.entrySet().stream()
          .filter(entry -> entry.getValue().contains(memberRepositoryId))
          .map(entry -> findById(entry.getKey()).orElse(null))
          .filter(row -> row != null)
          .toList();
    }

    @Override
    public List<RepositoryRecord> listMembers(long groupRepositoryId) {
      return membersByGroupId.getOrDefault(groupRepositoryId, List.of()).stream()
          .map(id -> findById(id).orElse(null))
          .filter(row -> row != null)
          .toList();
    }

    @Override
    public Map<Long, List<String>> listAllGroupMembers() {
      Map<Long, List<String>> result = new LinkedHashMap<>();
      for (Map.Entry<Long, List<Long>> entry : membersByGroupId.entrySet()) {
        result.put(entry.getKey(), entry.getValue().stream()
            .map(id -> findById(id).map(RepositoryRecord::name).orElse(null))
            .filter(name -> name != null)
            .toList());
      }
      return result;
    }

    @Override
    public void clearMembers(long groupRepositoryId) {
      membersByGroupId.remove(groupRepositoryId);
    }

    @Override
    public void replaceMembers(long groupRepositoryId, List<Long> memberRepositoryIds) {
      membersByGroupId.put(groupRepositoryId, List.copyOf(memberRepositoryIds));
    }

    @Override
    public boolean hasComponents(long repositoryId) {
      return false;
    }

    @Override
    public int deleteById(long id) {
      boolean removed = repositories.removeIf(row -> row.id().equals(id));
      return removed ? 1 : 0;
    }

    @Override
    public void update(RepositoryRecord record) {
      updated = record;
      repositories.removeIf(row -> row.id().equals(record.id()));
      repositories.add(record);
      repository = record;
    }
  }

  private static final class StubBlobStoreDao extends BlobStoreDaoAdapter {
    private final List<BlobStoreRecord> stores = List.of(
        blobStore(1L, "default"),
        blobStore(2L, "v2"));

    private StubBlobStoreDao() {
      super(null, null);
    }

    @Override
    public Optional<BlobStoreRecord> findByName(String name) {
      return stores.stream()
          .filter(store -> store.name().equals(name))
          .findFirst();
    }

    @Override
    public List<BlobStoreRecord> list() {
      return stores;
    }
  }

  private static final class StubSecurityDao extends SecurityDaoAdapter {
    private final List<SecurityPrivilegeRecord> privileges = new ArrayList<>();

    private StubSecurityDao() {
      super(null, null);
    }

    @Override
    public void insertPrivilegeIfAbsent(SecurityPrivilegeRecord record) {
      if (privileges.stream().noneMatch(existing -> existing.privilegeId().equals(record.privilegeId()))) {
        privileges.add(record);
      }
    }

    @Override
    public void removePrivilegeReferences(String privilegeId) {
    }

    @Override
    public int deletePrivilege(String privilegeId) {
      boolean removed = privileges.removeIf(record -> record.privilegeId().equals(privilegeId));
      return removed ? 1 : 0;
    }
  }

  private static BlobStoreRecord blobStore(long id, String name) {
    return new BlobStoreRecord(id, name, "s3", null, null, "bucket", null, Map.of());
  }

  @Test
  void aGroupWriteTargetMustBeAHostedMemberOfTheSameFormat() {
    StubRepositoryDao repositories = new StubRepositoryDao(
        helmRepository(61L, "helm-private", RepositoryType.HOSTED),
        helmRepository(62L, "helm-other", RepositoryType.HOSTED),
        helmRepository(63L, "helm-nested", RepositoryType.GROUP),
        rHostedRepository(71L, "cran"));
    RepositoryService service = service(repositories);

    RepositoryView created = service.create(helmGroup("helm-all", " helm-private "));
    assertEquals("helm-private", created.group().writeRepository());
    assertNull(service.create(helmGroup("helm-read-only", " ")).group().writeRepository());

    for (Map.Entry<String, String> invalid : Map.of(
        "helm-bad", "the group itself", "missing", "not a repository",
        "cran", "different format", "helm-nested", "must be a hosted",
        "helm-other", "must be a group member").entrySet()) {
      RepositoryValidationException error = assertThrows(RepositoryValidationException.class,
          () -> service.create(helmGroup("helm-bad", invalid.getKey())));
      assertTrue(error.getMessage().contains(invalid.getValue()), error.getMessage());
    }
  }

  private static CreateCommand helmGroup(String name, String writeRepository) {
    return new CreateCommand(name, "helm-group", true, "default", true,
        null, null, null, null, null,
        new GroupSettings(List.of("helm-private", "helm-nested"), writeRepository, null));
  }
}
