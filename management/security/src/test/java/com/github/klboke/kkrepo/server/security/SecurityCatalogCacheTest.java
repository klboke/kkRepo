package com.github.klboke.kkrepo.server.security;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.klboke.kkrepo.auth.PermissionSubject;
import com.github.klboke.kkrepo.persistence.jdbc.api.SecurityDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.SecurityAnonymousConfigRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.SecurityPrivilegeRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.SecurityRepositoryTargetRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.SecurityRoleRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.SecurityUserRecord;
import com.github.klboke.kkrepo.server.runtime.CatalogCacheBroadcaster;
import com.github.klboke.kkrepo.server.security.SecurityPayloads.AnonymousSettingsCommand;
import com.github.klboke.kkrepo.server.support.dao.SecurityDaoAdapter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.transaction.PlatformTransactionManager;

class SecurityCatalogCacheTest {

  @Test
  void serviceUsesInMemoryCatalogForPermissionChecks() {
    FakeSecurityDao dao = new FakeSecurityDao();
    dao.user(1L, "Local", "alice", List.of("nx-parent"));
    dao.role("nx-parent");
    dao.role("nx-child");
    dao.inherit("nx-parent", "nx-child");
    dao.grant("nx-child", privilege("nx-users-read", "wildcard", Map.of("pattern", "nexus:users:read")));
    SecurityCatalogCache catalogCache = new SecurityCatalogCache(dao, true);
    SecurityManagementService service = new SecurityManagementService(dao, null, null, catalogCache);

    assertTrue(service.decide(subject("alice"), "nexus:users:read").allowed());
    assertTrue(service.listEffectivePermissions(subject("alice")).contains("nexus:users:read"));
    assertEquals(0, dao.listPrivilegesForRolesCalls);
  }

  @Test
  void cachedEffectivePermissionsExposeEachCombinedActionWithScopedAuthorization() {
    FakeSecurityDao dao = new FakeSecurityDao();
    dao.user(1L, "Local", "editor", List.of("scan-editor"));
    dao.user(2L, "Local", "reader", List.of("scan-reader"));
    dao.role("scan-editor");
    dao.role("scan-reader");
    dao.grant("scan-editor", privilege("nx-security-scanning-update", "application",
        Map.of("domain", "security-scanning", "actions", "update,read")));
    dao.grant("scan-reader", privilege("nx-security-scanning-read", "application",
        Map.of("domain", "security-scanning", "actions", "read")));
    SecurityCatalogCache catalogCache = new SecurityCatalogCache(dao, true);
    SecurityManagementService service = new SecurityManagementService(dao, null, null, catalogCache);

    assertEquals(List.of("nexus:security-scanning:read", "nexus:security-scanning:update"),
        service.listEffectivePermissions(subject("editor")));
    assertEquals(List.of("nexus:security-scanning:read"),
        service.listEffectivePermissions(subject("reader")));
    assertEquals(0, dao.listPrivilegesForRolesCalls);
  }

  @Test
  void permissionChecksDoNotOpenTransactionsWhenCatalogIsWarm() {
    FakeSecurityDao dao = new FakeSecurityDao();
    dao.user(1L, "Local", "alice", List.of("nx-reader"));
    dao.role("nx-reader");
    dao.grant("nx-reader", privilege(
        "nx-users-read", "wildcard", Map.of("pattern", "nexus:users:read")));
    SecurityCatalogCache catalogCache = new SecurityCatalogCache(dao, true);
    PlatformTransactionManager transactions = mock(PlatformTransactionManager.class);
    SecurityManagementService service = new SecurityManagementService(
        dao, null, null, null, catalogCache, transactions);

    assertTrue(service.decide(subject("alice"), "nexus:users:read").allowed());
    verifyNoInteractions(transactions);
  }

  @Test
  void scheduledSyncRefreshesDatabaseChangesIntoMemory() {
    FakeSecurityDao dao = new FakeSecurityDao();
    dao.user(1L, "Local", "alice", List.of("nx-reader"));
    dao.role("nx-reader");
    dao.grant("nx-reader", privilege("nx-users-read", "wildcard", Map.of("pattern", "nexus:users:read")));
    SecurityCatalogCache catalogCache = new SecurityCatalogCache(dao, true);
    SecurityManagementService service = new SecurityManagementService(dao, null, null, catalogCache);

    assertTrue(service.decide(subject("alice"), "nexus:users:read").allowed());
    dao.grant("nx-reader", privilege("nx-roles-read", "wildcard", Map.of("pattern", "nexus:roles:read")));

    assertFalse(service.decide(subject("alice"), "nexus:roles:read").allowed());

    catalogCache.syncDatabaseToMemory();

    assertTrue(service.decide(subject("alice"), "nexus:roles:read").allowed());
  }

  @Test
  void adminBootstrapStatusChecksDatabaseAfterStaleNegativeCatalogResult() {
    FakeSecurityDao dao = new FakeSecurityDao();
    dao.role("nx-admin");
    dao.grant("nx-admin", privilege("nx-all", "wildcard", Map.of("pattern", "nexus:*")));
    SecurityCatalogCache catalogCache = new SecurityCatalogCache(dao, true);
    SecurityManagementService service = new SecurityManagementService(dao, null, null, catalogCache);

    assertTrue(service.adminBootstrapStatus().required());

    dao.user(1L, "Local", "admin", List.of("nx-admin"));

    assertFalse(service.adminBootstrapStatus().required());
  }

  @Test
  void mutationBroadcastRefreshesSiblingCatalogImmediately() {
    FakeSecurityDao dao = new FakeSecurityDao();
    dao.user(1L, "Local", "alice", List.of("nx-reader"));
    dao.role("nx-reader");
    dao.grant("nx-reader", privilege("nx-users-read", "wildcard", Map.of("pattern", "nexus:users:read")));
    InMemoryBroadcaster broadcaster = new InMemoryBroadcaster();
    SecurityCatalogCache writerCatalog = new SecurityCatalogCache(dao, true, broadcaster);
    SecurityCatalogCache siblingCatalog = new SecurityCatalogCache(dao, true, broadcaster);
    SecurityManagementService siblingService = new SecurityManagementService(dao, null, null, siblingCatalog);

    writerCatalog.warmUp();
    siblingCatalog.warmUp();
    assertTrue(siblingService.decide(subject("alice"), "nexus:users:read").allowed());

    dao.grant("nx-reader", privilege("nx-roles-read", "wildcard", Map.of("pattern", "nexus:roles:read")));
    assertFalse(siblingService.decide(subject("alice"), "nexus:roles:read").allowed());

    writerCatalog.refreshAfterCommit();

    assertTrue(siblingService.decide(subject("alice"), "nexus:roles:read").allowed());
    assertEquals(1, broadcaster.publishCalls);
  }

  @Test
  void anonymousAuthenticationUsesCatalogWithoutPerRequestDaoReads() {
    FakeSecurityDao dao = new FakeSecurityDao();
    dao.anonymous(true);
    dao.user(1L, "Local", "anonymous", List.of("nx-anonymous"));
    SecurityCatalogCache catalogCache = new SecurityCatalogCache(dao, true);
    SecurityAuthenticationService service = authenticationService(dao, catalogCache);

    Optional<AuthenticatedSubject> first = service.authenticateAnonymous(new MockHttpServletRequest());
    Optional<AuthenticatedSubject> second = service.authenticateAnonymous(new MockHttpServletRequest());

    assertTrue(first.isPresent());
    assertTrue(second.isPresent());
    assertEquals("Local", first.orElseThrow().source());
    assertEquals(Set.of("nx-anonymous"), first.orElseThrow().permissionSubject().groupIds());
    assertEquals(1, dao.findAnonymousConfigCalls);
    assertEquals(1, dao.listUsersCalls);
    assertEquals(1, dao.listUserRoleIdsCalls);
    assertEquals(0, dao.findUserCalls);
  }

  @Test
  void anonymousAuthenticationFallsBackToDaoWhenCatalogIsDisabled() {
    FakeSecurityDao dao = new FakeSecurityDao();
    dao.anonymous(true);
    dao.user(1L, "Local", "anonymous", List.of("nx-anonymous"));
    SecurityCatalogCache catalogCache = new SecurityCatalogCache(dao, false);
    SecurityAuthenticationService service = authenticationService(dao, catalogCache);

    assertTrue(service.authenticateAnonymous(new MockHttpServletRequest()).isPresent());
    assertEquals(1, dao.findAnonymousConfigCalls);
    assertEquals(1, dao.findUserCalls);
    assertEquals(1, dao.listUserRoleIdsCalls);
    assertEquals(0, dao.listUsersCalls);
  }

  @Test
  void uncachedCatalogStillRechecksEveryAnonymousRequestAgainstCurrentRules() throws Exception {
    var dao = new FakeSecurityDao();
    dao.user(1L, "Local", "anonymous", List.of("mirror-reader"));
    var service = authenticationService(dao, new SecurityCatalogCache(dao, false));
    var client = AnonymousSourcesTest.request("192.0.2.7", "");
    dao.upsertAnonymousConfig(new SecurityAnonymousConfigRecord(
        true, "Local", "anonymous", "local", List.of("192.0.2.0/24")));
    assertTrue(service.authenticateAnonymous(client).isPresent());
    assertTrue(service.authenticateAnonymousFresh(client).isPresent());
    dao.upsertAnonymousConfig(new SecurityAnonymousConfigRecord(
        true, "Local", "anonymous", "local", List.of("192.0.3.0/24")));
    assertTrue(service.authenticateAnonymous(client).isEmpty());
    assertTrue(service.authenticateAnonymousFresh(client).isEmpty());
    assertEquals(4, dao.findAnonymousConfigCalls);
    assertEquals(2, dao.findUserCalls);
  }

  @Test
  void freshAnonymousReadsObserveRemoteEnablementWithItsSourceRestrictionsBeforeRefresh() throws Exception {
    var dao = new FakeSecurityDao();
    dao.anonymous(false);
    dao.user(1L, "Local", "anonymous", List.of("mirror-reader"));
    var stale = new SecurityCatalogCache(dao, true);
    stale.warmUp();
    var auth = authenticationService(dao, stale);
    var inside = AnonymousSourcesTest.request("192.0.2.7", "");
    var outside = AnonymousSourcesTest.request("198.51.100.1", "");
    assertTrue(auth.authenticateAnonymousFresh(inside).isEmpty());
    dao.upsertAnonymousConfig(new SecurityAnonymousConfigRecord(
        true, "Local", "anonymous", "local", List.of("192.0.2.0/24")));
    assertTrue(auth.authenticateAnonymous(inside).isEmpty());
    assertTrue(auth.authenticateAnonymousFresh(inside).isPresent());
    assertTrue(auth.authenticateAnonymousFresh(outside).isEmpty());
    stale.syncDatabaseToMemory();
    assertTrue(auth.authenticateAnonymous(inside).isPresent());
    assertTrue(auth.authenticateAnonymous(outside).isEmpty());
  }

  @Test
  void anonymousSettingMutationRefreshesSiblingAuthenticationCatalog() {
    FakeSecurityDao dao = new FakeSecurityDao();
    dao.anonymous(false);
    dao.user(1L, "Local", "anonymous", List.of("nx-anonymous"));
    InMemoryBroadcaster broadcaster = new InMemoryBroadcaster();
    SecurityCatalogCache writerCatalog = new SecurityCatalogCache(dao, true, broadcaster);
    SecurityCatalogCache siblingCatalog = new SecurityCatalogCache(dao, true, broadcaster);
    SecurityManagementService writerService =
        new SecurityManagementService(dao, null, null, writerCatalog);
    SecurityAuthenticationService siblingAuthentication =
        authenticationService(dao, siblingCatalog);

    writerCatalog.warmUp();
    siblingCatalog.warmUp();
    assertFalse(siblingAuthentication.authenticateAnonymous(new MockHttpServletRequest()).isPresent());

    writerService.saveAnonymousSettings(new AnonymousSettingsCommand(
        true,
        "Local",
        "anonymous",
        "NexusAuthorizingRealm"));

    assertTrue(siblingAuthentication.authenticateAnonymous(new MockHttpServletRequest()).isPresent());
    assertEquals(1, broadcaster.publishCalls);
  }

  @Test
  void anonymousRequestsRecheckSourceAcrossReplicaChangesAndFreshRestoration() throws Exception {
    FakeSecurityDao dao = new FakeSecurityDao();
    dao.anonymous(true);
    dao.user(1L, "Local", "anonymous", List.of("mirror-reader"));
    var broadcaster = new InMemoryBroadcaster();
    var writer = new SecurityCatalogCache(dao, true, broadcaster);
    var sibling = new SecurityCatalogCache(dao, true, broadcaster);
    var settings = new SecurityManagementService(dao, null, null, writer);
    var auth = authenticationService(dao, sibling);
    writer.warmUp();
    sibling.warmUp();
    var inside = AnonymousSourcesTest.request("192.0.2.7", "");
    var outside = AnonymousSourcesTest.request("198.51.100.1", "");
    assertTrue(auth.authenticateAnonymous(outside).isPresent());

    var saved = settings.saveAnonymousSettings(new AnonymousSettingsCommand(
        true, "Local", "anonymous", "NexusAuthorizingRealm", List.of("192.0.2.0/24")));
    assertEquals(List.of("192.0.2.0/24"), saved.allowedSources());
    int reads = dao.findAnonymousConfigCalls;
    assertEquals(Set.of("mirror-reader"),
        auth.authenticateAnonymous(inside).orElseThrow().permissionSubject().groupIds());
    assertTrue(auth.authenticateAnonymous(outside).isEmpty());
    assertEquals(reads, dao.findAnonymousConfigCalls);
    assertTrue(auth.authenticateAnonymousFresh(inside).isPresent());
    assertTrue(auth.authenticateAnonymousFresh(outside).isEmpty());

    // A network-only edit takes effect for regular requests and tokens on the same refresh.
    dao.upsertAnonymousConfig(new SecurityAnonymousConfigRecord(
        true, "Local", "anonymous", "NexusAuthorizingRealm", List.of("198.51.100.1")));
    assertTrue(auth.authenticateAnonymousFresh(inside).isPresent());
    assertTrue(auth.authenticateAnonymousFresh(outside).isEmpty());
    assertEquals(reads, dao.findAnonymousConfigCalls);
    sibling.syncDatabaseToMemory();
    assertTrue(auth.authenticateAnonymous(inside).isEmpty());
    assertTrue(auth.authenticateAnonymous(outside).isPresent());
    assertTrue(auth.authenticateAnonymousFresh(inside).isEmpty());
    assertTrue(auth.authenticateAnonymousFresh(outside).isPresent());
    assertEquals(reads + 1, dao.findAnonymousConfigCalls);
    settings.saveAnonymousSettings(new AnonymousSettingsCommand(
        true, "Local", "anonymous", "NexusAuthorizingRealm", List.of()));
    assertTrue(auth.authenticateAnonymous(inside).isPresent());
  }

  private static SecurityAuthenticationService authenticationService(
      SecurityDao dao,
      SecurityCatalogCache catalogCache) {
    return new SecurityAuthenticationService(
        dao,
        new ObjectMapper(),
        "X-Nexus-Plus-Token",
        "nx-anonymous",
        catalogCache);
  }

  private static PermissionSubject subject(String userId) {
    return new PermissionSubject("Local", userId, Set.of(), null);
  }

  private static SecurityPrivilegeRecord privilege(
      String privilegeId,
      String type,
      Map<String, Object> properties) {
    return new SecurityPrivilegeRecord(privilegeId, privilegeId, null, type, false, properties);
  }

  private static class FakeSecurityDao extends SecurityDaoAdapter {
    private final List<SecurityUserRecord> users = new ArrayList<>();
    private final Map<Long, List<String>> userRoles = new LinkedHashMap<>();
    private final Map<String, SecurityRoleRecord> roles = new LinkedHashMap<>();
    private final Map<String, List<String>> childRoles = new LinkedHashMap<>();
    private final Map<String, List<String>> rolePrivileges = new LinkedHashMap<>();
    private final Map<String, SecurityPrivilegeRecord> privileges = new LinkedHashMap<>();
    private SecurityAnonymousConfigRecord anonymousConfig;
    int listPrivilegesForRolesCalls;
    int findAnonymousConfigCalls;
    int listUsersCalls;
    int findUserCalls;
    int listUserRoleIdsCalls;

    private FakeSecurityDao() {
      super(null, null);
    }

    private void user(long id, String source, String userId, List<String> roleIds) {
      users.add(new SecurityUserRecord(
          id,
          source,
          userId,
          userId,
          null,
          userId + "@example.invalid",
          "hash",
          "ACTIVE",
          null,
          Map.of()));
      userRoles.put(id, new ArrayList<>(roleIds));
    }

    private void anonymous(boolean enabled) {
      anonymousConfig = new SecurityAnonymousConfigRecord(
          enabled,
          "LDAP",
          "anonymous",
          "NexusAuthorizingRealm");
    }

    private void role(String roleId) {
      roles.put(roleId, new SecurityRoleRecord(roleId, "Local", roleId, null, false, Map.of()));
    }

    private void inherit(String roleId, String childRoleId) {
      childRoles.computeIfAbsent(roleId, ignored -> new ArrayList<>()).add(childRoleId);
    }

    private void grant(String roleId, SecurityPrivilegeRecord privilege) {
      privileges.put(privilege.privilegeId(), privilege);
      rolePrivileges.computeIfAbsent(roleId, ignored -> new ArrayList<>()).add(privilege.privilegeId());
    }

    @Override
    public List<SecurityUserRecord> listUsers() {
      listUsersCalls++;
      return List.copyOf(users);
    }

    @Override
    public Optional<SecurityUserRecord> findUser(String source, String userId) {
      findUserCalls++;
      return users.stream()
          .filter(user -> source.equals(user.source()) && userId.equals(user.userId()))
          .findFirst();
    }

    @Override
    public List<String> listUserRoleIds(long userNumericId) {
      listUserRoleIdsCalls++;
      return userRoles.getOrDefault(userNumericId, List.of());
    }

    @Override
    public Optional<SecurityUserRecord> findUserForAnonymousAccount(
        String source, String userId, SecurityAnonymousConfigRecord expected) {
      if (anonymousConfig == null || !anonymousConfig.enabled() || !expected.matchesEnabledAccount(
          anonymousConfig.userSource(), anonymousConfig.userId(), anonymousConfig.realmName())) {
        return Optional.empty();
      }
      return findUser(source, userId);
    }

    @Override
    public Optional<SecurityAnonymousConfigRecord> findAnonymousConfig() {
      findAnonymousConfigCalls++;
      return Optional.ofNullable(anonymousConfig);
    }

    @Override
    public void upsertAnonymousConfig(SecurityAnonymousConfigRecord record) {
      anonymousConfig = record;
    }

    @Override
    public List<SecurityRoleRecord> listRoles() {
      return new ArrayList<>(roles.values());
    }

    @Override
    public List<String> listRoleChildIds(String roleId) {
      return childRoles.getOrDefault(roleId, List.of());
    }

    @Override
    public List<String> listRolePrivilegeIds(String roleId) {
      return rolePrivileges.getOrDefault(roleId, List.of());
    }

    @Override
    public List<SecurityPrivilegeRecord> listPrivileges() {
      return new ArrayList<>(privileges.values());
    }

    @Override
    public List<SecurityPrivilegeRecord> listPrivilegesForRoles(List<String> roleIds) {
      listPrivilegesForRolesCalls++;
      return roleIds.stream()
          .flatMap(roleId -> rolePrivileges.getOrDefault(roleId, List.of()).stream())
          .distinct()
          .map(privileges::get)
          .toList();
    }

    @Override
    public List<SecurityRepositoryTargetRecord> listRepositoryTargets() {
      return List.of();
    }
  }

  private static final class InMemoryBroadcaster implements CatalogCacheBroadcaster {
    private final Map<String, List<Runnable>> listeners = new LinkedHashMap<>();
    private int publishCalls;

    @Override
    public void subscribe(String catalogName, Runnable refreshListener) {
      listeners.computeIfAbsent(catalogName, ignored -> new ArrayList<>()).add(refreshListener);
    }

    @Override
    public void publishRefresh(String catalogName) {
      publishCalls++;
      List.copyOf(listeners.getOrDefault(catalogName, List.of())).forEach(Runnable::run);
    }
  }
}
