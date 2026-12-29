package com.github.klboke.kkrepo.server.security;

import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.asn1.x509.BasicConstraints;
import org.bouncycastle.asn1.x509.Extension;
import org.bouncycastle.asn1.x509.GeneralName;
import org.bouncycastle.asn1.x509.GeneralNames;
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import com.github.klboke.kkrepo.core.http.OutboundTlsTrust;
import com.github.klboke.kkrepo.server.runtime.security.SecurityValidationException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.PublicKey;
import java.security.cert.X509Certificate;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import java.util.HashMap;
import javax.net.ssl.TrustManagerFactory;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.github.klboke.kkrepo.server.runtime.security.LoopbackPolicy;
import com.github.klboke.kkrepo.server.runtime.security.OutboundRequestPolicy;
import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.klboke.kkrepo.persistence.jdbc.api.SecurityDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.OhpmLoginDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.ApiKeyRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.SecurityAnonymousConfigRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.SecurityRealmRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.SecurityUserRecord;
import com.github.klboke.kkrepo.server.runtime.proxy.ProxiedHttpClientFactory;
import com.github.klboke.kkrepo.server.support.dao.SecurityDaoAdapter;
import com.sun.net.httpserver.HttpServer;
import com.unboundid.ldap.listener.InMemoryDirectoryServer;
import com.unboundid.ldap.listener.InMemoryDirectoryServerConfig;
import com.unboundid.ldap.listener.InMemoryListenerConfig;
import jakarta.servlet.http.HttpServletRequest;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.math.BigInteger;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.security.interfaces.ECPublicKey;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.session.FindByIndexNameSessionRepository;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.mock.web.MockHttpServletRequest;

class SecurityAuthenticationServiceTest {

  private static final String NEXUS_SHIRO1_ADMIN123 = "$shiro1$SHA-512$1024$zjU1u+Zg9UNwuB+HEawvtA==$"
      + "IzF/OWzJxrqvB5FCe/2+UcZhhZYM2pTu0TEz7Ybnk65AbbEdUk9ntdtBzkN8P3gZby2qz6MHKqAe8Cjai9c4Gg==";
  private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();
  private final ProxiedHttpClientFactory transportFactory =
      new ProxiedHttpClientFactory(60_000, 10_000);

  @AfterEach
  void closeTransportFactory() {
    transportFactory.close();
  }

  @Test
  void exposesOnlyReplayableTerraformCredentialsForTheAuthenticatedSubject() {
    FakeSecurityDao dao = new FakeSecurityDao();
    dao.realm(new SecurityRealmRecord(1L, "local", "LOCAL", "Local", true, 0, Map.of("source", "Local")));
    dao.user(user(1L, "Local", "admin", NEXUS_SHIRO1_ADMIN123));
    SecurityAuthenticationService service = service(dao);
    String basic = basic("admin", "admin123");
    AuthenticatedSubject local = new AuthenticatedSubject(
        "Local", "admin", "local", null,
        new com.github.klboke.kkrepo.auth.PermissionSubject("Local", "admin", Set.of(), null));
    AuthenticatedSubject apiKey = new AuthenticatedSubject(
        "Local", "admin", "api-key", 10L, local.permissionSubject());

    assertEquals(basic.substring(6), service.replayableTerraformUrlToken(
        request(Map.of("Authorization", basic)), local).orElseThrow());
    AuthenticatedSubject anotherUser = new AuthenticatedSubject(
        "Local", "other", "local", null,
        new com.github.klboke.kkrepo.auth.PermissionSubject("Local", "other", Set.of(), null));
    assertTrue(service.replayableTerraformUrlToken(
        request(Map.of("Authorization", basic)), anotherUser).isEmpty());
    assertEquals("GenericToken.secret", service.replayableTerraformUrlToken(
        request(Map.of("X-Nexus-Plus-Token", "GenericToken.secret")), apiKey).orElseThrow());
    assertTrue(service.replayableTerraformUrlToken(request(Map.of()), local).isEmpty());
  }

  @Test
  void credentialFreeRequestDoesNotOpenAuthenticationTransaction() {
    FakeSecurityDao dao = new FakeSecurityDao();
    PlatformTransactionManager transactions = mock(PlatformTransactionManager.class);
    SecurityAuthenticationService service = new SecurityAuthenticationService(
        dao,
        new ObjectMapper(),
        "X-Nexus-Plus-Token",
        "nx-anonymous",
        null,
        OutboundRequestPolicy.allowPrivateForTests(),
        transportFactory,
        null,
        null,
        null,
        transactions);

    assertTrue(service.authenticate(request(Map.of())).isEmpty());
    verifyNoInteractions(transactions);
  }

  @Test
  void authenticatesLocalUserWithNexusPasswordHashAndAssignedRoles() {
    FakeSecurityDao dao = new FakeSecurityDao();
    dao.realm(new SecurityRealmRecord(1L, "local", "LOCAL", "Local", true, 0, Map.of("source", "Local")));
    dao.user(user(1L, "Local", "admin", NEXUS_SHIRO1_ADMIN123));
    dao.roles(1L, "nx-admin");
    SecurityAuthenticationService service = service(dao);

    Optional<AuthenticatedSubject> authenticated = service.authenticate(request(Map.of(
        "Authorization", basic("admin", "admin123"))));

    assertTrue(authenticated.isPresent());
    assertEquals("Local", authenticated.get().source());
    assertEquals("admin", authenticated.get().userId());
    assertEquals("local", authenticated.get().realmId());
    assertTrue(authenticated.get().permissionSubject().groupIds().contains("nx-admin"));
    assertTrue(dao.findUser("Local", "admin").orElseThrow().passwordHash()
        .startsWith("{PBKDF2WithHmacSHA256}"));
  }

  @Test
  void basicAuthenticationRejectsAnonymousUserLikeNexus() {
    FakeSecurityDao dao = new FakeSecurityDao();
    dao.realm(new SecurityRealmRecord(1L, "local", "LOCAL", "Local", true, 0, Map.of("source", "Local")));
    dao.user(user(1L, "Local", "anonymous", NEXUS_SHIRO1_ADMIN123));
    dao.roles(1L, "nx-anonymous");
    SecurityAuthenticationService service = service(dao);

    assertFalse(service.authenticate(request(Map.of(
        "Authorization", basic("anonymous", "admin123")))).isPresent());
    assertFalse(service.authenticate(request(Map.of(
        "Authorization", basic("Nexus/anonymous", "admin123")))).isPresent());
  }

  @Test
  void ansibleGalaxyAcceptsCurrentBearerAndAnsible29TokenCredentials() {
    FakeSecurityDao dao = new FakeSecurityDao();
    dao.realm(new SecurityRealmRecord(
        1L, "local", "LOCAL", "Local", true, 0, Map.of("source", "Local")));
    dao.user(user(1L, "Local", "admin", NEXUS_SHIRO1_ADMIN123));
    SecurityAuthenticationService service = service(dao);

    String valid = Base64.getEncoder()
        .encodeToString("admin:admin123".getBytes(StandardCharsets.UTF_8));
    for (String scheme : List.of("Bearer ", "Token ")) {
      Optional<AuthenticatedSubject> authenticated = service.authenticateAnsibleGalaxy(
          request(Map.of("Authorization", scheme + valid)));
      assertTrue(authenticated.isPresent(), scheme);
      assertEquals("admin", authenticated.get().userId());
    }
    for (String decoded : List.of("admin:", ":admin123", "admin:\nadmin123", "admin\0:admin123")) {
      String encoded = Base64.getEncoder().encodeToString(decoded.getBytes(StandardCharsets.UTF_8));
      assertTrue(service.authenticateAnsibleGalaxy(
          request(Map.of("Authorization", "Bearer " + encoded))).isEmpty(), decoded);
    }
    assertTrue(service.authenticateAnsibleGalaxy(
        request(Map.of("Authorization", "Bearer not-base64***"))).isEmpty());
  }

  @Test
  void localBasicAuthenticationUsesRealmPriority() {
    FakeSecurityDao dao = new FakeSecurityDao();
    dao.realm(new SecurityRealmRecord(1L, "secondary-local", "LOCAL", "Secondary local", true, 0, Map.of("source", "secondary")));
    dao.realm(new SecurityRealmRecord(2L, "local", "LOCAL", "Local", true, 10, Map.of("source", "Local")));
    dao.user(user(1L, "Local", "admin", NEXUS_SHIRO1_ADMIN123));
    dao.user(user(2L, "secondary", "admin", NEXUS_SHIRO1_ADMIN123));
    dao.roles(1L, "default-role");
    dao.roles(2L, "secondary-role");
    SecurityAuthenticationService service = service(dao);

    Optional<AuthenticatedSubject> authenticated = service.authenticate(request(Map.of(
        "Authorization", basic("admin", "admin123"))));

    assertTrue(authenticated.isPresent());
    assertEquals("secondary", authenticated.get().source());
    assertEquals("secondary-local", authenticated.get().realmId());
    assertTrue(authenticated.get().permissionSubject().groupIds().contains("secondary-role"));
  }

  @Test
  void basicAuthenticationUsesLdapRealmPriorityWithRealBindSearchAndGroupMapping() throws Exception {
    InMemoryDirectoryServer ldap = ldapServer();
    ldap.startListening();
    try {
      FakeSecurityDao dao = new FakeSecurityDao();
      dao.realm(new SecurityRealmRecord(
          1L,
          "ldap",
          "LDAP",
          "Corporate LDAP",
          true,
          0,
          Map.of(
              "source", "LDAP",
              "url", "ldap://127.0.0.1:" + ldap.getListenPort(),
              "managerDn", "cn=Manager,dc=example,dc=com",
              "managerPassword", "manager-secret",
              "userSearchBase", "ou=people,dc=example,dc=com",
              "userSearchFilter", "(uid={0})",
              "groupSearchBase", "ou=groups,dc=example,dc=com",
              "groupSearchFilter", "(member={1})",
              "groupNameAttribute", "cn")));
      dao.realm(new SecurityRealmRecord(2L, "local", "LOCAL", "Local", true, 10, Map.of("source", "Local")));
      dao.user(user(1L, "Local", "alice", NEXUS_SHIRO1_ADMIN123));
      dao.roles(1L, "local-role");
      var shared = new com.github.klboke.kkrepo.server.support.InMemorySharedCache();
      var ldapCache = new BasicAuthCache(shared, true, 60, 5);
      var service = new SecurityAuthenticationService(dao, OBJECT_MAPPER,
          "X-Nexus-Plus-Token", "nx-anonymous", shared, OutboundRequestPolicy.allowPrivateForTests(),
          transportFactory, null, ldapCache, null);

      Optional<AuthenticatedSubject> ldapSubject = service.authenticate(request(Map.of(
          "Authorization", basic("alice", "ldap-secret"))));
      Optional<AuthenticatedSubject> localFallback = service.authenticate(request(Map.of(
          "Authorization", basic("alice", "admin123"))));

      assertTrue(ldapSubject.isPresent());
      assertEquals("LDAP", ldapSubject.get().source());
      assertEquals("alice", ldapSubject.get().userId());
      assertEquals("ldap", ldapSubject.get().realmId());
      assertTrue(ldapSubject.get().permissionSubject().groupIds().contains("nx-ldap-team"));
      assertEquals("Alice", dao.findUser("LDAP", "alice").orElseThrow().firstName());
      assertTrue(localFallback.isPresent());
      assertEquals("Local", localFallback.get().source());
      assertTrue(localFallback.get().permissionSubject().groupIds().contains("local-role"));

      SecurityRealmRecord realm = dao.findRealm("ldap").orElseThrow();
      Map<String, Object> strict = new LinkedHashMap<>(realm.attributes());
      strict.put(ExternalRoleMappings.LEGACY_MATCHING, false);
      strict.put(ExternalRoleMappings.MAPPINGS, Map.of("mapped-reader", List.of("nx-ldap-team")));
      dao.realms.set(0, new SecurityRealmRecord(1L, "ldap", "LDAP", "Corporate LDAP", true, 0, strict));
      var legacySubject = new AuthenticatedSubject("LDAP", "alice", "ldap", null,
          ldapSubject.orElseThrow().permissionSubject());
      ldapCache.find("LDAP/alice", "ldap-secret", () -> Optional.of(legacySubject));
      var sibling = new SecurityAuthenticationService(dao, OBJECT_MAPPER,
          "X-Nexus-Plus-Token", "nx-anonymous", shared, OutboundRequestPolicy.allowPrivateForTests(),
          transportFactory, null, new BasicAuthCache(shared, true, 60, 5), null);
      var legacyCredentials = request(Map.of("Authorization", basic("LDAP/alice", "ldap-secret")));
      assertEquals(Set.of("mapped-reader", "nx-anonymous"),
          sibling.authenticate(legacyCredentials).orElseThrow().permissionSubject().groupIds());

      ldap.delete("cn=nx-ldap-team,ou=groups,dc=example,dc=com");
      assertEquals(Set.of("nx-anonymous"), service.authenticateCredentials("alice", "ldap-secret")
          .orElseThrow().permissionSubject().groupIds());
      var explicitBasicLogin = request(Map.of("Authorization", basic("alice", "ldap-secret")),
          Map.of(), "/internal/security/basic/login");
      assertEquals(Set.of("nx-anonymous"),
          sibling.authenticate(explicitBasicLogin).orElseThrow().permissionSubject().groupIds());
      assertEquals(Set.of(), dao.findUser("LDAP", "alice").orElseThrow().attributes().get("groups"));

      ldap.shutDown(true);
      var credentials = request(Map.of("Authorization", basic("alice", "ldap-secret")));
      assertEquals(Set.of("mapped-reader", "nx-anonymous"),
          sibling.authenticate(credentials).orElseThrow().permissionSubject().groupIds());

      Map<String, Object> revoked = new LinkedHashMap<>(strict);
      revoked.remove(ExternalRoleMappings.MAPPINGS);
      dao.realms.set(0, new SecurityRealmRecord(1L, "ldap", "LDAP", "Corporate LDAP", true, 0, revoked));
      assertEquals(Set.of("nx-anonymous"),
          sibling.authenticate(credentials).orElseThrow().permissionSubject().groupIds());
    } finally {
      ldap.shutDown(true);
    }
  }

  @Test
  void basicAuthenticationNormalizesNexusLocalSourceAliases() {
    FakeSecurityDao dao = new FakeSecurityDao();
    dao.realm(new SecurityRealmRecord(1L, "local", "LOCAL", "Local", true, 0, Map.of("source", "NexusAuthenticatingRealm")));
    dao.user(user(1L, "Local", "admin", NEXUS_SHIRO1_ADMIN123));
    dao.roles(1L, "nx-admin");
    SecurityAuthenticationService service = service(dao);

    Optional<AuthenticatedSubject> nexusSource = service.authenticate(request(Map.of(
        "Authorization", basic("Nexus/admin", "admin123"))));
    Optional<AuthenticatedSubject> localSource = service.authenticate(request(Map.of(
        "Authorization", basic("local/admin", "admin123"))));

    assertTrue(nexusSource.isPresent());
    assertEquals("Local", nexusSource.get().source());
    assertTrue(localSource.isPresent());
    assertEquals("Local", localSource.get().source());
  }

  @Test
  void authenticatesDomainScopedApiKeyBeforeBasicCredentials() {
    FakeSecurityDao dao = new FakeSecurityDao();
    dao.realm(new SecurityRealmRecord(1L, "local", "LOCAL", "Local", true, 0, Map.of("source", "Local")));
    dao.user(user(1L, "Local", "alice", NEXUS_SHIRO1_ADMIN123));
    dao.user(user(2L, "Local", "bob", NEXUS_SHIRO1_ADMIN123));
    dao.roles(1L, "api-role");
    dao.roles(2L, "basic-role");
    dao.apiKey(new ApiKeyRecord(
        10L,
        "nexus",
        "Local",
        "alice",
        "Alice API key",
        "ACTIVE",
        SecurityHashing.sha256("api-secret"),
        "nexus.api-se",
        Map.of("values", List.of()),
        "{}",
        null,
        null,
        LocalDateTime.now().plusDays(1),
        null));
    SecurityAuthenticationService service = service(dao);

    Optional<AuthenticatedSubject> authenticated = service.authenticate(request(Map.of(
        "X-Nexus-Plus-Token", "nexus.api-secret",
        "Authorization", basic("bob", "admin123"))));

    assertTrue(authenticated.isPresent());
    assertEquals("alice", authenticated.get().userId());
    assertEquals("api-key", authenticated.get().realmId());
    assertEquals(10L, authenticated.get().apiKeyId());
    assertTrue(authenticated.get().permissionSubject().groupIds().contains("api-role"));
    assertTrue(authenticated.get().permissionSubject().groupIds().contains("nx-anonymous"));
    assertEquals(10L, dao.lastUsedApiKeyId);
  }

  @Test
  void freshAuthenticationObservesRevocationEvenWithWarmCredentialCaches() {
    FakeSecurityDao dao = new FakeSecurityDao();
    dao.realm(new SecurityRealmRecord(1L, "local", "LOCAL", "Local", true, 0, Map.of("source", "Local")));
    dao.user(user(1L, "Local", "ci-bot", NEXUS_SHIRO1_ADMIN123));
    dao.apiKey(new ApiKeyRecord(20L, "GenericToken", "Local", "ci-bot", "CI", "ACTIVE",
        SecurityHashing.sha256("generic-secret"), "GenericToken", Map.of(), "{}",
        null, null, LocalDateTime.now().plusDays(1), null));
    var cache = new com.github.klboke.kkrepo.server.support.InMemorySharedCache();
    SecurityAuthenticationService service = new SecurityAuthenticationService(dao, OBJECT_MAPPER,
        "X-Nexus-Plus-Token", "nx-anonymous", cache, OutboundRequestPolicy.allowPrivateForTests(),
        transportFactory, new ApiKeyAuthCache(cache, true, 60, 5),
        new BasicAuthCache(cache, true, 60, 5), null);
    var token = request(Map.of("Authorization", "Bearer GenericToken.generic-secret"));
    var password = request(Map.of("Authorization", basic("ci-bot", "admin123")));
    assertTrue(service.authenticate(token).isPresent());
    assertTrue(service.authenticate(password).isPresent());
    dao.deleteApiKeysForOwner("Local", "ci-bot");
    dao.user(user(1L, "Local", "ci-bot", SecurityHashing.hashPassword("replacement")));
    // Another pod has not received cache invalidation yet.
    assertTrue(service.authenticate(token).isPresent());
    assertTrue(service.authenticate(password).isPresent());
    assertTrue(service.authenticateFresh(token).isEmpty());
    assertTrue(service.authenticateFresh(password).isEmpty());
  }

  @Test
  void signedLoginTokensAreFreshOhpmOnlyAndCannotPopulateGenericAuthenticationCache() {
    FakeSecurityDao dao = new FakeSecurityDao();
    dao.user(user(1L, "Local", "publisher", NEXUS_SHIRO1_ADMIN123));
    var keys = mock(OhpmLoginDao.class);
    var binding = new OhpmLoginDao.Key("publisher-id", 1L, "Local", "publisher", "ACTIVE",
        "public-key", "fingerprint", true, Instant.now());
    when(keys.findKey("publisher-id")).thenReturn(Optional.of(binding));
    var cache = new com.github.klboke.kkrepo.server.support.InMemorySharedCache();
    var service = new SecurityAuthenticationService(dao, OBJECT_MAPPER,
        "X-Nexus-Plus-Token", "nx-anonymous", cache, OutboundRequestPolicy.allowPrivateForTests(),
        transportFactory, new ApiKeyAuthCache(cache, true, 60, 5),
        new BasicAuthCache(cache, true, 60, 5), null);
    service.configureOhpmLoginTokens(new OhpmLoginTokenPolicy(keys, true));
    var token = new ApiKeyRecord(20L, OhpmLoginTokenPolicy.DOMAIN, "Local", "publisher", "Signed login", "ACTIVE",
        SecurityHashing.sha256("login-material"), OhpmLoginTokenPolicy.DOMAIN,
        Map.of("ohpmPublishId", "publisher-id", "ohpmFingerprint", "fingerprint"), "{}",
        null, null, LocalDateTime.now(ZoneOffset.UTC).plusMinutes(5), null);
    dao.apiKey(token);
    var raw = request(Map.of("Authorization", "OhpmLogin.login-material"));
    var bearer = request(Map.of("Authorization", "Bearer OhpmLogin.login-material"));
    assertTrue(service.authenticateOhpmFresh(raw).isPresent());
    assertTrue(service.authenticate(bearer).isEmpty());
    assertTrue(service.authenticateFresh(bearer).isEmpty());
    assertTrue(service.authenticate(request(Map.of("X-Nexus-Plus-Token", "OhpmLogin.login-material"))).isEmpty());
    assertTrue(service.authenticate(request(Map.of("Authorization", "Bearer login-material"))).isEmpty());

    when(keys.findKey("publisher-id")).thenReturn(Optional.of(new OhpmLoginDao.Key(
        binding.publishId(), 1L, "Local", "publisher", "ACTIVE", "public-key", "fingerprint", false, Instant.now())));
    assertTrue(service.authenticateOhpmFresh(raw).isEmpty());
    when(keys.findKey("publisher-id")).thenReturn(Optional.of(binding));
    assertTrue(service.authenticateOhpmFresh(raw).isPresent());
    service.configureOhpmLoginTokens(new OhpmLoginTokenPolicy(keys, false));
    assertTrue(service.authenticateOhpmFresh(raw).isEmpty());
    service.configureOhpmLoginTokens(new OhpmLoginTokenPolicy(keys, true));
    dao.apiKey(new ApiKeyRecord(token.id(), token.domain(), token.ownerSource(), token.ownerUserId(), token.displayName(),
        token.status(), token.apiKeyHash(), token.tokenPrefix(), token.scopes(), token.encryptedPayload(),
        token.createdAt(), token.updatedAt(), LocalDateTime.now(ZoneOffset.UTC).minusSeconds(1), token.lastUsedAt()));
    assertTrue(service.authenticateOhpmFresh(raw).isEmpty());
    assertTrue(service.authenticate(bearer).isEmpty());
    for (String domain : List.of("ohpmlogin", "OHPmLogin")) {
      dao.apiKey(new ApiKeyRecord(21L, domain, "Local", "publisher", "Signed login", "ACTIVE",
          SecurityHashing.sha256(domain), domain, token.scopes(), "{}",
          null, null, LocalDateTime.now(ZoneOffset.UTC).plusMinutes(5), null));
      assertTrue(service.authenticateOhpmFresh(request(Map.of("Authorization", domain + "." + domain))).isEmpty());
      assertTrue(service.authenticate(request(Map.of("Authorization", "Bearer " + domain + "." + domain))).isEmpty());
    }
  }

  @Test
  void authenticatesGenericTokenWithDomainPrefixedBearerToken() {
    FakeSecurityDao dao = new FakeSecurityDao();
    dao.user(user(1L, "Local", "ci-bot", NEXUS_SHIRO1_ADMIN123));
    dao.roles(1L, "repo-ci");
    dao.apiKey(new ApiKeyRecord(
        20L,
        "GenericToken",
        "Local",
        "ci-bot",
        "CI token",
        "ACTIVE",
        SecurityHashing.sha256("generic-secret"),
        "GenericToken",
        Map.of("values", List.of("read", "write")),
        "{}",
        null,
        null,
        LocalDateTime.now().plusDays(1),
        null));
    SecurityAuthenticationService service = service(dao);

    Optional<AuthenticatedSubject> authenticated = service.authenticate(request(Map.of(
        "Authorization", "Bearer GenericToken.generic-secret")));

    assertTrue(authenticated.isPresent());
    assertEquals("ci-bot", authenticated.get().userId());
    assertEquals("api-key", authenticated.get().realmId());
    assertEquals(20L, authenticated.get().apiKeyId());
    assertTrue(authenticated.get().permissionSubject().groupIds().contains("repo-ci"));
    assertEquals(20L, dao.lastUsedApiKeyId);

    Optional<AuthenticatedSubject> ansible29 = service.authenticateAnsibleGalaxy(request(Map.of(
        "Authorization", "Token GenericToken.generic-secret")));
    assertTrue(ansible29.isPresent());
    assertEquals("ci-bot", ansible29.get().userId());
    assertEquals(20L, ansible29.get().apiKeyId());

    Optional<AuthenticatedSubject> ohpm = service.authenticateOhpmFresh(request(Map.of(
        "Authorization", "GenericToken.generic-secret")));
    assertTrue(ohpm.isPresent());
    assertEquals("ci-bot", ohpm.get().userId());
    assertEquals(20L, ohpm.get().apiKeyId());
    assertTrue(service.authenticateOhpmFresh(request(Map.of(
        "Authorization", "GenericToken.invalid"))).isEmpty());
  }

  @Test
  void authenticatedUsersReceiveConfiguredDefaultRoleWithoutPersistedUserRole() {
    FakeSecurityDao dao = new FakeSecurityDao();
    dao.realm(new SecurityRealmRecord(1L, "local", "LOCAL", "Local", true, 0, Map.of("source", "Local")));
    dao.user(user(1L, "Local", "alice", NEXUS_SHIRO1_ADMIN123));
    SecurityAuthenticationService service = service(dao, "nx-anonymous");

    Optional<AuthenticatedSubject> authenticated = service.authenticate(request(Map.of(
        "Authorization", basic("alice", "admin123"))));

    assertTrue(authenticated.isPresent());
    assertTrue(authenticated.get().permissionSubject().groupIds().contains("nx-anonymous"));
    assertEquals(List.of(), dao.listUserRoleIds(1L));
  }

  @Test
  void authenticatesMigratedNexusNpmApiKeyWithDomainTokenAndBareBearerToken() {
    FakeSecurityDao dao = new FakeSecurityDao();
    dao.user(user(1L, "Local", "alice", NEXUS_SHIRO1_ADMIN123));
    dao.roles(1L, "npm-publisher");
    dao.apiKey(new ApiKeyRecord(
        10L,
        "NpmToken",
        "Local",
        "alice",
        "Migrated npm token",
        "ACTIVE",
        SecurityHashing.sha256("raw-secret"),
        "NpmToken.raw",
        Map.of("source", "nexus-orient", "values", List.of()),
        "{migrated-nexus-raw-sha256}",
        null,
        null,
        null,
        null));
    SecurityAuthenticationService service = service(dao);

    Optional<AuthenticatedSubject> domainToken = service.authenticate(request(Map.of(
        "Authorization", "Bearer NpmToken.raw-secret")));
    Optional<AuthenticatedSubject> bareToken = service.authenticate(request(Map.of(
        "Authorization", "Bearer raw-secret")));

    assertTrue(domainToken.isPresent());
    assertEquals("alice", domainToken.get().userId());
    assertEquals("api-key", domainToken.get().realmId());
    assertTrue(domainToken.get().permissionSubject().groupIds().contains("npm-publisher"));
    assertTrue(bareToken.isPresent());
    assertEquals("alice", bareToken.get().userId());
    assertEquals("api-key", bareToken.get().realmId());
  }

  @Test
  void authenticatesNuGetApiKeyHeader() {
    FakeSecurityDao dao = new FakeSecurityDao();
    dao.user(user(1L, "Local", "alice", NEXUS_SHIRO1_ADMIN123));
    dao.roles(1L, "nuget-publisher");
    dao.apiKey(new ApiKeyRecord(
        10L,
        "NuGetApiKey",
        "Local",
        "alice",
        "NuGet API key",
        "ACTIVE",
        SecurityHashing.sha256("nuget-secret"),
        "NuGetApiKey.",
        Map.of("values", List.of()),
        "{}",
        null,
        null,
        null,
        null));
    SecurityAuthenticationService service = service(dao);

    Optional<AuthenticatedSubject> authenticated = service.authenticate(request(Map.of(
        "X-NuGet-ApiKey", "nuget-secret")));

    assertTrue(authenticated.isPresent());
    assertEquals("alice", authenticated.get().userId());
    assertEquals("api-key", authenticated.get().realmId());
    assertTrue(authenticated.get().permissionSubject().groupIds().contains("nuget-publisher"));
  }

  @Test
  void cargoAuthenticationAcceptsRawAuthorizationTokenWithoutChangingNormalAuth() {
    FakeSecurityDao dao = new FakeSecurityDao();
    dao.user(user(1L, "Local", "alice", NEXUS_SHIRO1_ADMIN123));
    dao.roles(1L, "cargo-publisher");
    dao.apiKey(new ApiKeyRecord(
        11L,
        "CargoToken",
        "Local",
        "alice",
        "Migrated Cargo token",
        "ACTIVE",
        SecurityHashing.sha256("cargo-secret"),
        "CargoToken.raw",
        Map.of("source", "nexus-postgres", "values", List.of()),
        "{migrated-nexus-cargo-raw-sha256}",
        null,
        null,
        null,
        null));
    SecurityAuthenticationService service = service(dao);

    Optional<AuthenticatedSubject> authenticated = service.authenticateCargo(request(Map.of(
        "Authorization", "cargo-secret")));
    Optional<AuthenticatedSubject> normalAuthenticated = service.authenticate(request(Map.of(
        "Authorization", "cargo-secret")));

    assertTrue(authenticated.isPresent());
    assertEquals("alice", authenticated.get().userId());
    assertEquals("api-key", authenticated.get().realmId());
    assertTrue(authenticated.get().permissionSubject().groupIds().contains("cargo-publisher"));
    assertTrue(normalAuthenticated.isEmpty());
    assertEquals(11L, dao.lastUsedApiKeyId);
  }

  @Test
  void rubygemsAuthenticationAcceptsRawAuthorizationTokenWithoutChangingNormalAuth() {
    FakeSecurityDao dao = new FakeSecurityDao();
    dao.user(user(1L, "Local", "alice", NEXUS_SHIRO1_ADMIN123));
    dao.roles(1L, "rubygems-publisher");
    dao.apiKey(new ApiKeyRecord(
        13L,
        "RubyGemsApiKey",
        "Local",
        "alice",
        "RubyGems API key",
        "ACTIVE",
        SecurityHashing.sha256("rubygems-secret"),
        "RubyGemsApi",
        Map.of("values", List.of()),
        "{}",
        null,
        null,
        null,
        null));
    SecurityAuthenticationService service = service(dao);

    Optional<AuthenticatedSubject> authenticated = service.authenticateRubygems(request(Map.of(
        "Authorization", "rubygems-secret")));
    Optional<AuthenticatedSubject> normalAuthenticated = service.authenticate(request(Map.of(
        "Authorization", "rubygems-secret")));

    assertTrue(authenticated.isPresent());
    assertEquals("alice", authenticated.get().userId());
    assertEquals("api-key", authenticated.get().realmId());
    assertTrue(authenticated.get().permissionSubject().groupIds().contains("rubygems-publisher"));
    assertTrue(normalAuthenticated.isEmpty());
    assertEquals(13L, dao.lastUsedApiKeyId);
  }

  @Test
  void cargoAuthenticationPrefersCargoDomainWhenBareTokenCollides() {
    FakeSecurityDao dao = new FakeSecurityDao();
    dao.user(user(1L, "Local", "npm-user", NEXUS_SHIRO1_ADMIN123));
    dao.user(user(2L, "Local", "cargo-user", NEXUS_SHIRO1_ADMIN123));
    dao.roles(1L, "npm-publisher");
    dao.roles(2L, "cargo-publisher");
    String hash = SecurityHashing.sha256("shared-secret");
    dao.apiKey(new ApiKeyRecord(
        21L,
        "NpmToken",
        "Local",
        "npm-user",
        "NPM token",
        "ACTIVE",
        hash,
        "NpmToken.raw",
        Map.of(),
        "{}",
        null,
        null,
        null,
        null));
    dao.apiKey(new ApiKeyRecord(
        22L,
        "CargoToken",
        "Local",
        "cargo-user",
        "Cargo token",
        "ACTIVE",
        hash,
        "CargoToken.raw",
        Map.of(),
        "{}",
        null,
        null,
        null,
        null));
    SecurityAuthenticationService service = service(dao);

    Optional<AuthenticatedSubject> cargoAuthenticated = service.authenticateCargo(request(Map.of(
        "Authorization", "shared-secret")));
    Optional<AuthenticatedSubject> normalAuthenticated = service.authenticate(request(Map.of(
        "Authorization", "Bearer shared-secret")));

    assertTrue(cargoAuthenticated.isPresent());
    assertEquals("cargo-user", cargoAuthenticated.get().userId());
    assertTrue(normalAuthenticated.isPresent());
    assertEquals("npm-user", normalAuthenticated.get().userId());
  }

  @Test
  void cargoAuthenticationAcceptsCompleteBasicAuthorizationHeaderAsToken() {
    String cargoHeaderToken = "Basic " + Base64.getEncoder()
        .encodeToString("nexus-user-token".getBytes(StandardCharsets.UTF_8));
    FakeSecurityDao dao = new FakeSecurityDao();
    dao.user(user(1L, "Local", "alice", NEXUS_SHIRO1_ADMIN123));
    dao.roles(1L, "cargo-publisher");
    dao.apiKey(new ApiKeyRecord(
        12L,
        "CargoToken",
        "Local",
        "alice",
        "Migrated Cargo Basic user token",
        "ACTIVE",
        SecurityHashing.sha256(cargoHeaderToken),
        "Basic token",
        Map.of("source", "nexus-3.77-user-token", "values", List.of()),
        "{migrated-nexus-cargo-basic-sha256}",
        null,
        null,
        null,
        null));
    SecurityAuthenticationService service = service(dao);

    Optional<AuthenticatedSubject> cargoAuthenticated = service.authenticateCargo(request(Map.of(
        "Authorization", cargoHeaderToken)));
    Optional<AuthenticatedSubject> normalAuthenticated = service.authenticate(request(Map.of(
        "Authorization", cargoHeaderToken)));

    assertTrue(cargoAuthenticated.isPresent());
    assertEquals("alice", cargoAuthenticated.get().userId());
    assertEquals("api-key", cargoAuthenticated.get().realmId());
    assertTrue(cargoAuthenticated.get().permissionSubject().groupIds().contains("cargo-publisher"));
    assertFalse(normalAuthenticated.isPresent());
  }

  @Test
  void cargoAuthenticationFallsBackToNormalBasicCredentials() {
    FakeSecurityDao dao = new FakeSecurityDao();
    dao.realm(new SecurityRealmRecord(1L, "local", "LOCAL", "Local", true, 0, Map.of("source", "Local")));
    dao.user(user(1L, "Local", "admin", NEXUS_SHIRO1_ADMIN123));
    dao.roles(1L, "nx-admin");
    SecurityAuthenticationService service = service(dao);

    Optional<AuthenticatedSubject> authenticated = service.authenticateCargo(request(Map.of(
        "Authorization", basic("admin", "admin123"))));

    assertTrue(authenticated.isPresent());
    assertEquals("admin", authenticated.get().userId());
    assertEquals("local", authenticated.get().realmId());
  }

  @Test
  void stagingTokenCannotAuthenticateManagementEndpoints() {
    FakeSecurityDao dao = stagingTokenDao();
    SecurityAuthenticationService service = service(dao);

    Optional<AuthenticatedSubject> authenticated = service.authenticate(request(
        Map.of("Authorization", "Bearer StagingToken.secret"),
        null,
        "/internal/security/api-keys/current"));

    // A staging credential must never reach an endpoint that mints an ordinary API key.
    assertFalse(authenticated.isPresent());
  }

  @Test
  void stagingTokenFromTheAuthCacheStillCannotReachManagementEndpoints() {
    FakeSecurityDao dao = stagingTokenDao();
    ApiKeyAuthCache cache = mock(ApiKeyAuthCache.class);
    com.github.klboke.kkrepo.auth.PermissionSubject permissions =
        new com.github.klboke.kkrepo.auth.PermissionSubject("Local", "alice", Set.of(), null);
    when(cache.find(anyString(), any())).thenReturn(
        Optional.of(new AuthenticatedSubject("Local", "alice", "api-key", 9L, permissions)));
    SecurityAuthenticationService service = new SecurityAuthenticationService(
        dao,
        new ObjectMapper(),
        "X-Nexus-Plus-Token",
        null,
        null,
        OutboundRequestPolicy.allowPrivateForTests(),
        transportFactory,
        cache,
        null,
        null);

    Optional<AuthenticatedSubject> management = service.authenticate(request(
        Map.of("Authorization", "Bearer StagingToken.secret"),
        null,
        "/internal/security/api-keys/current"));
    Optional<AuthenticatedSubject> content = service.authenticate(request(
        Map.of("Authorization", "Bearer StagingToken.secret"),
        null,
        "/repository/raw-hosted/docs/a.txt"));

    // The cache stores the subject, not the API-key domain: the restriction must run after a hit.
    assertFalse(management.isPresent());
    assertEquals(9L, content.orElseThrow().apiKeyId());
  }

  @Test
  void stagingTokenStillAuthenticatesRepositoryContent() {
    FakeSecurityDao dao = stagingTokenDao();
    SecurityAuthenticationService service = service(dao);

    Optional<AuthenticatedSubject> repository = service.authenticate(request(
        Map.of("Authorization", "Bearer StagingToken.secret"),
        null,
        "/repository/raw-hosted/docs/a.txt"));
    Optional<AuthenticatedSubject> docker = service.authenticate(request(
        Map.of("Authorization", "Bearer StagingToken.secret"),
        null,
        "/v2/docker-hosted/library/alpine/manifests/latest"));
    Optional<AuthenticatedSubject> dockerToken = service.authenticate(request(
        Map.of("Authorization", "Bearer StagingToken.secret"),
        null,
        "/service/rest/v1/docker/token"));

    assertEquals(9L, repository.orElseThrow().apiKeyId());
    assertEquals(9L, docker.orElseThrow().apiKeyId());
    assertEquals(9L, dockerToken.orElseThrow().apiKeyId());
    // The subject carries the session scope so a cache hit binds it even without the shared row.
    assertTrue(repository.orElseThrow().isStagingToken());
    assertEquals("7", repository.orElseThrow().stagingSession());
  }

  @Test
  void deletedStagingKeyFromAStaleReplicaCacheCannotAuthenticateManagementEndpoints() {
    FakeSecurityDao dao = stagingTokenDao();
    dao.removeApiKey(9L); // cancel/rotation on replica A deleted the shared row
    ApiKeyAuthCache cache = mock(ApiKeyAuthCache.class);
    com.github.klboke.kkrepo.auth.PermissionSubject permissions =
        new com.github.klboke.kkrepo.auth.PermissionSubject("Local", "alice", Set.of(), null);
    // Replica B cached the resolved subject before the row was deleted; the entry predates the
    // staging classification and therefore only carries the owner identity and the key id.
    when(cache.find(anyString(), any())).thenReturn(
        Optional.of(new AuthenticatedSubject("Local", "alice", "api-key", 9L, permissions)));
    SecurityAuthenticationService service = new SecurityAuthenticationService(
        dao, new ObjectMapper(), "X-Nexus-Plus-Token", null, null,
        OutboundRequestPolicy.allowPrivateForTests(), transportFactory, cache, null, null);

    Optional<AuthenticatedSubject> management = service.authenticate(request(
        Map.of("Authorization", "Bearer StagingToken.secret"),
        null,
        "/internal/security/api-keys/current"));

    // Losing the shared row must never widen a cached subject into the owner's ordinary rights.
    assertFalse(management.isPresent());
  }

  @Test
  void cachedStagingCredentialFailsClosedOnceItsSharedRowIsGone() {
    FakeSecurityDao dao = stagingTokenDao();
    dao.removeApiKey(9L);
    ApiKeyAuthCache cache = mock(ApiKeyAuthCache.class);
    com.github.klboke.kkrepo.auth.PermissionSubject permissions =
        new com.github.klboke.kkrepo.auth.PermissionSubject("Local", "alice", Set.of(), null);
    when(cache.find(anyString(), any())).thenReturn(Optional.of(new AuthenticatedSubject(
        "Local", "alice", "api-key", 9L, permissions, Boolean.TRUE, "7", null)));
    SecurityAuthenticationService service = new SecurityAuthenticationService(
        dao, new ObjectMapper(), "X-Nexus-Plus-Token", null, null,
        OutboundRequestPolicy.allowPrivateForTests(), transportFactory, cache, null, null);

    Optional<AuthenticatedSubject> content = service.authenticate(request(
        Map.of("Authorization", "Bearer StagingToken.secret"),
        null,
        "/repository/raw-hosted/docs/a.txt"));

    // A staging subject hit in the cache is revalidated against the shared row before it acts,
    // so revocation on another replica is effective on every replica, not only on the one that
    // performed the eviction.
    assertFalse(content.isPresent());
    verify(cache).evict("header:StagingToken.secret");
  }

  @Test
  void ordinaryApiKeysStillAuthenticateManagementEndpoints() {
    FakeSecurityDao dao = new FakeSecurityDao();
    dao.realm(new SecurityRealmRecord(1L, "local", "LOCAL", "Local", true, 0, Map.of("source", "Local")));
    dao.user(user(1L, "Local", "alice", null));
    dao.apiKey(apiKey(9L, "GenericToken", "GenericToken.secret", "staging:session:7"));
    SecurityAuthenticationService service = service(dao);

    Optional<AuthenticatedSubject> authenticated = service.authenticate(request(
        Map.of("Authorization", "Bearer GenericToken.secret"),
        null,
        "/internal/security/api-keys/current"));

    assertEquals(9L, authenticated.orElseThrow().apiKeyId());
  }

  @Test
  void staleApiKeyOwnerDeletesOwnerApiKeys() {
    FakeSecurityDao dao = new FakeSecurityDao();
    dao.apiKey(new ApiKeyRecord(
        10L,
        "nexus",
        "Local",
        "missing",
        "stale key",
        "ACTIVE",
        SecurityHashing.sha256("api-secret"),
        "nexus.api-se",
        Map.of("values", List.of()),
        "{}",
        null,
        null,
        LocalDateTime.now().plusDays(1),
        null));
    SecurityAuthenticationService service = service(dao);

    Optional<AuthenticatedSubject> authenticated = service.authenticate(request(Map.of(
        "X-Nexus-Plus-Token", "nexus.api-secret")));

    assertFalse(authenticated.isPresent());
    assertEquals(1, dao.deletedApiKeysForOwner);
    assertFalse(dao.findApiKeyByDomainAndHash("nexus", SecurityHashing.sha256("api-secret")).isPresent());
  }

  @Test
  void invalidOidcBearerTokenDoesNotAbortAuthenticationFlow() {
    FakeSecurityDao dao = new FakeSecurityDao();
    dao.realm(new SecurityRealmRecord(1L, "oidc", "OIDC", "OIDC", true, 0, Map.of("source", "OIDC")));
    SecurityAuthenticationService service = service(dao);

    Optional<AuthenticatedSubject> authenticated = service.authenticate(request(Map.of(
        "Authorization", "Bearer " + jwt(
            "{\"alg\":\"RS256\",\"kid\":\"missing\"}",
            "{\"sub\":\"alice\",\"exp\":4102444800}",
            "signature"))));

    assertFalse(authenticated.isPresent());
  }

  @Test
  void rejectsOidcBearerTokenWhenJwksEndpointIsNotSuccessful() throws Exception {
    HttpServer jwks = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    jwks.createContext("/jwks", exchange -> {
      exchange.sendResponseHeaders(503, -1);
      exchange.close();
    });
    jwks.start();
    try {
      FakeSecurityDao dao = new FakeSecurityDao();
      dao.realm(new SecurityRealmRecord(
          1L,
          "oidc",
          "OIDC",
          "OIDC",
          true,
          0,
          Map.of(
              "source", "OIDC",
              "jwksUri", "http://127.0.0.1:" + jwks.getAddress().getPort() + "/jwks")));
      SecurityAuthenticationService service = service(dao);

      Optional<AuthenticatedSubject> authenticated = service.authenticate(request(Map.of(
          "Authorization", "Bearer " + jwt(
              "{\"alg\":\"RS256\",\"kid\":\"missing\"}",
              "{\"sub\":\"alice\",\"exp\":4102444800}",
              "signature"))));

      assertFalse(authenticated.isPresent());
    } finally {
      jwks.stop(0);
    }
  }

  @Test
  void authenticatesOidcBearerJwtAgainstLiveJwksAndMapsClaimsToExternalRoles() throws Exception {
    KeyPair keyPair = rsaKeyPair();
    String kid = "test-key";
    HttpServer jwks = jwksServer(jwksJson(keyPair, kid));
    jwks.start();
    try {
      FakeSecurityDao dao = new FakeSecurityDao();
      dao.realm(new SecurityRealmRecord(
          1L,
          "oidc",
          "OIDC",
          "OIDC",
          true,
          0,
          Map.of(
              "source", "OIDC",
              "issuer", "https://issuer.example.com",
              "audience", "kkrepo",
              "jwksUri", "http://jwks.rebind.invalid:" + jwks.getAddress().getPort() + "/jwks",
              "userIdClaim", "preferred_username",
              "groupsClaim", "groups",
              "rolesClaim", "roles")));
      OutboundRequestPolicy pinnedPolicy = LoopbackPolicy.pinned();
      SecurityAuthenticationService service = service(dao, "nx-anonymous", pinnedPolicy);
      String token = signedJwt(
          keyPair,
          kid,
          Map.of(
              "iss", "https://issuer.example.com",
              "aud", List.of("kkrepo"),
              "sub", "subject-123",
              "preferred_username", "alice",
              "given_name", "Alice",
              "family_name", "OIDC",
              "email", "alice@example.com",
              "groups", List.of("nx-oidc-team"),
              "roles", List.of("nx-deploy"),
              "exp", Instant.now().plusSeconds(300).getEpochSecond()));

      Optional<AuthenticatedSubject> authenticated = service.authenticate(request(Map.of(
          "Authorization", "Bearer " + token)));

      assertTrue(authenticated.isPresent());
      assertEquals("OIDC", authenticated.get().source());
      assertEquals("alice", authenticated.get().userId());
      assertEquals("oidc", authenticated.get().realmId());
      assertTrue(authenticated.get().permissionSubject().groupIds().contains("nx-oidc-team"));
      assertTrue(authenticated.get().permissionSubject().groupIds().contains("nx-deploy"));
      assertTrue(authenticated.get().permissionSubject().groupIds().contains("nx-anonymous"));
      SecurityUserRecord stored = dao.findUser("OIDC", "alice").orElseThrow();
      assertEquals("Alice", stored.firstName());
      assertEquals("OIDC", stored.lastName());
      assertEquals("subject-123", stored.externalId());

      // Existing browser sessions carry verified claim names and resolve the shared policy anew.
      Map<String, Object> session = new LinkedHashMap<>();
      service.storeSessionSubject(request(Map.of(), session), authenticated.orElseThrow());
      dao.roles(stored.id(), "local-role");
      SecurityRealmRecord oidc = dao.findRealm("oidc").orElseThrow();
      Map<String, Object> strict = new LinkedHashMap<>(oidc.attributes());
      strict.put(ExternalRoleMappings.LEGACY_MATCHING, false);
      strict.put(ExternalRoleMappings.MAPPINGS, Map.of("mapped-reader", List.of("nx-oidc-team")));
      dao.realms.set(0, new SecurityRealmRecord(1L, "oidc", "OIDC", "OIDC", true, 0, strict));

      var mapped = service.authenticate(request(Map.of(), session)).orElseThrow();
      assertEquals(Set.of("mapped-reader", "local-role", "nx-anonymous"), mapped.permissionSubject().groupIds());
      assertEquals(Set.of("mapped-reader", "local-role", "nx-anonymous"),
          service.authenticateOidcToken(token).orElseThrow().permissionSubject().groupIds());

      var legacySubject = new AuthenticatedSubject("OIDC", "alice", "oidc", null,
          new com.github.klboke.kkrepo.auth.PermissionSubject("OIDC", "alice", Set.of("nx-admin"), null));
      var legacySession = request(Map.of(), Map.of(AuthenticatedSubject.SESSION_ATTRIBUTE, legacySubject));
      assertEquals(Set.of("local-role", "nx-anonymous"),
          service.authenticate(legacySession).orElseThrow().permissionSubject().groupIds());

      Map<String, Object> revoked = new LinkedHashMap<>(strict);
      revoked.remove(ExternalRoleMappings.MAPPINGS);
      dao.realms.set(0, new SecurityRealmRecord(1L, "oidc", "OIDC", "OIDC", true, 0, revoked));
      assertEquals(Set.of("local-role", "nx-anonymous"),
          service.authenticate(request(Map.of(), session)).orElseThrow().permissionSubject().groupIds());
    } finally {
      jwks.stop(0);
    }
  }

  @Test
  void authenticatesEs256OidcBearerJwtAgainstMatchingEcJwkAlongsideRsaKey() throws Exception {
    KeyPair rsaKeyPair = rsaKeyPair();
    KeyPair ecKeyPair = ecKeyPair("secp256r1");
    String ecKid = "authelia-es256";
    HttpServer jwks = jwksServer(mixedRsaAndEcJwksJson(
        rsaKeyPair, "authelia-rsa256", ecKeyPair, ecKid));
    jwks.start();
    try {
      FakeSecurityDao dao = new FakeSecurityDao();
      dao.realm(new SecurityRealmRecord(
          1L,
          "oidc",
          "OIDC",
          "OIDC",
          true,
          0,
          Map.of(
              "source", "OIDC",
              "issuer", "https://issuer.example.com",
              "audience", "kkrepo",
              "jwksUri", "http://jwks.rebind.invalid:" + jwks.getAddress().getPort() + "/jwks",
              "userIdClaim", "preferred_username",
              "groupsClaim", "groups")));
      OutboundRequestPolicy pinnedPolicy = LoopbackPolicy.pinned();
      SecurityAuthenticationService service = service(dao, "nx-anonymous", pinnedPolicy);
      String token = signedJwt(
          ecKeyPair,
          ecKid,
          "ES256",
          "SHA256withECDSAinP1363Format",
          Map.of(
              "iss", "https://issuer.example.com",
              "aud", List.of("kkrepo"),
              "sub", "subject-es256",
              "preferred_username", "alice-es256",
              "groups", List.of("admins"),
              "exp", Instant.now().plusSeconds(300).getEpochSecond()));

      Optional<AuthenticatedSubject> authenticated = service.authenticate(request(Map.of(
          "Authorization", "Bearer " + token)));

      assertTrue(authenticated.isPresent());
      assertEquals("alice-es256", authenticated.get().userId());
      assertTrue(authenticated.get().permissionSubject().groupIds().contains("admins"));
      assertEquals(
          "subject-es256",
          dao.findUser("OIDC", "alice-es256").orElseThrow().externalId());

      String derEncodedSignatureToken = signedJwt(
          ecKeyPair,
          ecKid,
          "ES256",
          "SHA256withECDSA",
          Map.of(
              "iss", "https://issuer.example.com",
              "aud", List.of("kkrepo"),
              "sub", "subject-invalid-signature-encoding",
              "preferred_username", "invalid-signature-encoding",
              "exp", Instant.now().plusSeconds(300).getEpochSecond()));
      assertFalse(service.authenticate(request(Map.of(
          "Authorization", "Bearer " + derEncodedSignatureToken))).isPresent());
    } finally {
      jwks.stop(0);
    }
  }

  @Test
  void logsOidcRejectionReasonsForUnsignedInvalidClaimsMissingUserAndMalformedTokens()
      throws Exception {
    KeyPair keyPair = rsaKeyPair();
    String kid = "validation-key";
    HttpServer jwks = jwksServer(jwksJson(keyPair, kid));
    jwks.start();
    try {
      FakeSecurityDao dao = new FakeSecurityDao();
      dao.realm(new SecurityRealmRecord(
          1L,
          "oidc",
          "OIDC",
          "OIDC",
          true,
          0,
          Map.of(
              "source", "OIDC",
              "issuer", "https://issuer.example.com",
              "audience", "kkrepo",
              "jwksUri", "http://127.0.0.1:" + jwks.getAddress().getPort() + "/jwks")));
      SecurityAuthenticationService service = service(dao);
      String unsigned = jwt(
          "{\"alg\":\"none\",\"kid\":\"unsigned-key\"}",
          "{\"sub\":\"sensitive-unsigned-user\"}",
          "sensitive-unsigned-signature");
      String expired = signedJwt(
          keyPair,
          kid,
          Map.of(
              "iss", "https://issuer.example.com",
              "aud", List.of("kkrepo"),
              "sub", "expired-user",
              "exp", 1));
      String missingUser = signedJwt(
          keyPair,
          kid,
          Map.of(
              "iss", "https://issuer.example.com",
              "aud", List.of("kkrepo"),
              "exp", Instant.now().plusSeconds(300).getEpochSecond()));
      LogCapture capture = attachAuthenticationAppender();

      try {
        assertFalse(service.authenticate(request(Map.of(
            "Authorization", "Bearer " + unsigned))).isPresent());
        assertFalse(service.authenticate(request(Map.of(
            "Authorization", "Bearer " + expired))).isPresent());
        assertFalse(service.authenticate(request(Map.of(
            "Authorization", "Bearer " + missingUser))).isPresent());
        assertFalse(service.authenticate(request(Map.of(
            "Authorization", "Bearer not-a-jwt.payload.signature"))).isPresent());
      } finally {
        detachAuthenticationAppender(capture);
      }

      List<String> messages = capture.appender().list.stream()
          .map(ILoggingEvent::getFormattedMessage)
          .toList();
      assertEquals(4, messages.size());
      assertTrue(messages.stream().anyMatch(message ->
          message.contains("reason=missing or unsigned algorithm")));
      assertTrue(messages.stream().anyMatch(message ->
          message.contains("reason=claims validation failed")));
      assertTrue(messages.stream().anyMatch(message ->
          message.contains("reason=user identifier claim is missing")));
      assertTrue(messages.stream().anyMatch(message ->
          message.contains("OIDC token validation failed")
              && message.contains("cause=")));
      assertFalse(String.join("\n", messages).contains("sensitive-unsigned-user"));
      assertFalse(String.join("\n", messages).contains("sensitive-unsigned-signature"));
    } finally {
      jwks.stop(0);
    }
  }

  @Test
  void rejectsMatchingEcJwkWhenRequiredCoordinateIsMissing() throws Exception {
    String kid = "broken-ec";
    String body = OBJECT_MAPPER.writeValueAsString(Map.of(
        "keys",
        List.of(Map.of(
            "kty", "EC",
            "kid", kid,
            "alg", "ES256",
            "use", "sig",
            "crv", "P-256",
            "y", "AQ"))));
    HttpServer jwks = jwksServer(body);
    jwks.start();
    try {
      FakeSecurityDao dao = new FakeSecurityDao();
      dao.realm(new SecurityRealmRecord(
          1L,
          "oidc",
          "OIDC",
          "OIDC",
          true,
          0,
          Map.of(
              "source", "OIDC",
              "jwksUri", "http://127.0.0.1:" + jwks.getAddress().getPort() + "/jwks")));
      SecurityAuthenticationService service = service(dao);
      String token = jwt(
          "{\"alg\":\"ES256\",\"kid\":\"broken-ec\"}",
          "{\"sub\":\"alice\",\"exp\":4102444800}",
          "signature");

      assertFalse(service.authenticate(request(Map.of(
          "Authorization", "Bearer " + token))).isPresent());
    } finally {
      jwks.stop(0);
    }
  }

  @Test
  void logsUnsupportedOidcAlgorithmWithoutTokenOrClaims() {
    FakeSecurityDao dao = new FakeSecurityDao();
    dao.realm(new SecurityRealmRecord(
        1L, "oidc", "OIDC", "OIDC", true, 0, Map.of("source", "OIDC")));
    SecurityAuthenticationService service = service(dao);
    String token = jwt(
        "{\"alg\":\"HS256\",\"kid\":\"unsupported-key\"}",
        "{\"sub\":\"sensitive-user\",\"exp\":4102444800}",
        "sensitive-signature");
    LogCapture capture = attachAuthenticationAppender();

    try {
      assertFalse(service.authenticate(request(Map.of(
          "Authorization", "Bearer " + token))).isPresent());
    } finally {
      detachAuthenticationAppender(capture);
    }

    assertEquals(1, capture.appender().list.size());
    assertEquals(Level.DEBUG, capture.appender().list.get(0).getLevel());
    String message = capture.appender().list.get(0).getFormattedMessage();
    assertTrue(message.contains("alg=HS256"));
    assertTrue(message.contains("kid=unsupported-key"));
    assertTrue(message.contains("Unsupported OIDC JWT alg: HS256"));
    assertFalse(message.contains("sensitive-user"));
    assertFalse(message.contains("sensitive-signature"));
  }

  @Test
  void authenticatesAnonymousUserThroughConfiguredRealmAndAssignedRoles() {
    FakeSecurityDao dao = new FakeSecurityDao();
    dao.anonymous(new SecurityAnonymousConfigRecord(
        true,
        "Local",
        "anonymous",
        "NexusAuthorizingRealm"));
    dao.user(user(3L, "Local", "anonymous", null));
    dao.roles(3L, "nx-anonymous");
    SecurityAuthenticationService service = service(dao);

    Optional<AuthenticatedSubject> authenticated = service.authenticateAnonymous(new MockHttpServletRequest());

    assertTrue(authenticated.isPresent());
    assertEquals("Local", authenticated.get().source());
    assertEquals("anonymous", authenticated.get().userId());
    assertEquals("NexusAuthorizingRealm", authenticated.get().realmId());
    assertTrue(authenticated.get().permissionSubject().groupIds().contains("nx-anonymous"));
  }

  @Test
  void freshAnonymousReadsObserveDisabledAccessAndRoleRevocationDespiteAWarmCatalog() {
    FakeSecurityDao dao = new FakeSecurityDao();
    var enabled = new SecurityAnonymousConfigRecord(true, "Local", "anonymous", "NexusAuthorizingRealm");
    var user = user(3L, "Local", "anonymous", null);
    dao.anonymous(enabled);
    dao.user(user);
    dao.roles(3L, "nx-anonymous");
    var catalog = mock(SecurityCatalogCache.SecurityCatalog.class);
    org.mockito.Mockito.when(catalog.anonymousConfig()).thenReturn(enabled);
    org.mockito.Mockito.when(catalog.anonymousSources()).thenReturn(AnonymousSources.compile(enabled));
    org.mockito.Mockito.when(catalog.anonymousUser()).thenReturn(user);
    org.mockito.Mockito.when(catalog.userRoleIds("Local", "anonymous")).thenReturn(List.of("nx-anonymous"));
    var cache = mock(SecurityCatalogCache.class);
    org.mockito.Mockito.when(cache.current()).thenReturn(Optional.of(catalog));
    var service = new SecurityAuthenticationService(dao, OBJECT_MAPPER,
        "X-Nexus-Plus-Token", "nx-anonymous", cache);
    assertTrue(service.authenticateAnonymous(new MockHttpServletRequest()).isPresent());
    assertTrue(service.authenticateAnonymousFresh(new MockHttpServletRequest()).isPresent());
    dao.anonymous(new SecurityAnonymousConfigRecord(false, "Local", "anonymous", "NexusAuthorizingRealm"));
    assertTrue(service.authenticateAnonymous(new MockHttpServletRequest()).isPresent(), "Cached replica still has its previous public settings");
    assertTrue(service.authenticateAnonymousFresh(new MockHttpServletRequest()).isEmpty());
    dao.anonymous(enabled);
    dao.roles(3L);
    assertFalse(service.authenticateAnonymousFresh(new MockHttpServletRequest()).orElseThrow().permissionSubject().groupIds().contains("nx-anonymous"));
  }

  @Test
  void anonymousUsersDoNotReceiveAuthenticatedDefaultRole() {
    FakeSecurityDao dao = new FakeSecurityDao();
    dao.anonymous(new SecurityAnonymousConfigRecord(
        true,
        "Local",
        "anonymous",
        "NexusAuthorizingRealm"));
    dao.user(user(3L, "Local", "anonymous", null));
    SecurityAuthenticationService service = service(dao, "authenticated-default");

    Optional<AuthenticatedSubject> authenticated = service.authenticateAnonymous(new MockHttpServletRequest());

    assertTrue(authenticated.isPresent());
    assertFalse(authenticated.get().permissionSubject().groupIds().contains("authenticated-default"));
  }

  @Test
  void anonymousAuthenticationAlwaysUsesLocalSource() {
    FakeSecurityDao dao = new FakeSecurityDao();
    dao.anonymous(new SecurityAnonymousConfigRecord(
        true,
        "LDAP",
        "anonymous",
        "LdapRealm"));
    dao.user(user(3L, "Local", "anonymous", null));
    dao.roles(3L, "nx-anonymous");
    dao.user(user(4L, "LDAP", "anonymous", null));
    dao.roles(4L, "directory-reader");
    SecurityAuthenticationService service = service(dao);

    Optional<AuthenticatedSubject> authenticated = service.authenticateAnonymous(new MockHttpServletRequest());

    assertTrue(authenticated.isPresent());
    assertEquals("Local", authenticated.get().source());
    assertEquals("anonymous", authenticated.get().userId());
    assertEquals("LdapRealm", authenticated.get().realmId());
    assertTrue(authenticated.get().permissionSubject().groupIds().contains("nx-anonymous"));
    assertFalse(authenticated.get().permissionSubject().groupIds().contains("directory-reader"));
  }

  @Test
  void authenticatesBrowserSessionSubjectBeforeBasicCredentials() {
    FakeSecurityDao dao = new FakeSecurityDao();
    dao.realm(new SecurityRealmRecord(1L, "local", "LOCAL", "Local", true, 0, Map.of("source", "Local")));
    dao.realm(new SecurityRealmRecord(2L, "oidc", "OIDC", "OIDC", true, 20, Map.of("source", "Local")));
    dao.user(user(1L, "Local", "alice", NEXUS_SHIRO1_ADMIN123));
    dao.user(user(2L, "Local", "bob", NEXUS_SHIRO1_ADMIN123));
    dao.roles(1L, "session-role");
    dao.roles(2L, "basic-role");
    SecurityAuthenticationService service = service(dao);
    SecurityAuthenticationService.SessionSubject sessionSubject = new SecurityAuthenticationService.SessionSubject(
        "Local",
        "alice",
        "oidc",
        Set.of("oidc-team"));

    Optional<AuthenticatedSubject> authenticated = service.authenticate(request(
        Map.of("Authorization", basic("bob", "admin123")),
        Map.of(AuthenticatedSubject.SESSION_ATTRIBUTE, sessionSubject)));

    assertTrue(authenticated.isPresent());
    assertEquals("alice", authenticated.get().userId());
    assertEquals("oidc", authenticated.get().realmId());
    assertTrue(authenticated.get().permissionSubject().groupIds().contains("oidc-team"));
    assertTrue(authenticated.get().permissionSubject().groupIds().contains("session-role"));
  }

  @Test
  void storeSessionSubjectWritesLightweightPrincipalIndexForSessionRepository() {
    FakeSecurityDao dao = new FakeSecurityDao();
    dao.user(user(1L, "Local", "admin", NEXUS_SHIRO1_ADMIN123));
    dao.roles(1L, "nx-admin");
    SecurityAuthenticationService service = service(dao);
    Map<String, Object> sessionAttributes = new LinkedHashMap<>();
    sessionAttributes.put(SecurityAuthenticationService.BASIC_AUTH_SUPPRESSED_ATTRIBUTE, Boolean.TRUE);
    AuthenticatedSubject subject = new AuthenticatedSubject(
        "Local",
        "admin",
        "local",
        null,
        new com.github.klboke.kkrepo.auth.PermissionSubject("Local", "admin", Set.of("nx-admin"), null));

    service.storeSessionSubject(request(Map.of(), sessionAttributes), subject);

    assertEquals(
        new SecurityAuthenticationService.SessionSubject("Local", "admin", "local", Set.of()),
        sessionAttributes.get(AuthenticatedSubject.SESSION_ATTRIBUTE));
    assertEquals(
        "Local/admin",
        sessionAttributes.get(FindByIndexNameSessionRepository.PRINCIPAL_NAME_INDEX_NAME));
    assertFalse(sessionAttributes.containsKey(SecurityAuthenticationService.BASIC_AUTH_SUPPRESSED_ATTRIBUTE));
  }

  @Test
  void explicitLogoutSuppressesCachedBasicCredentialsForSessionChecks() {
    FakeSecurityDao dao = new FakeSecurityDao();
    dao.realm(new SecurityRealmRecord(1L, "local", "LOCAL", "Local", true, 0, Map.of("source", "Local")));
    dao.user(user(1L, "Local", "admin", NEXUS_SHIRO1_ADMIN123));
    SecurityAuthenticationService service = service(dao);

    Optional<AuthenticatedSubject> authenticated = service.authenticate(request(
        Map.of("Authorization", basic("admin", "admin123")),
        Map.of(SecurityAuthenticationService.BASIC_AUTH_SUPPRESSED_ATTRIBUTE, Boolean.TRUE),
        "/internal/security/session"));

    assertFalse(authenticated.isPresent());
  }

  @Test
  void apiKeysAndStoredSubjectsResolveExternalGroupsThroughCurrentProviderMappings() {
    FakeSecurityDao dao = new FakeSecurityDao();
    // Explicit mode: "nx-admin" is an unmapped group that shares a local role ID.
    dao.realm(oidcRealm(false, Map.of("docker-pusher", List.of("engineering"))));
    dao.user(new SecurityUserRecord(4L, "OIDC", "carol", null, null, "carol@example.com", null,
        "ACTIVE", "carol", Map.of(
            "groups", List.of("engineering", "nx-admin"),
            ExternalRoleMappings.USER_REALM, "oidc",
            "claims", Map.of("realm_access", Map.of("roles", List.of("nx-admin"))))));
    dao.roles(4L, "local-role");
    dao.user(new SecurityUserRecord(5L, "Local", "dave", null, null, "dave@example.com", null,
        "ACTIVE", "dave", Map.of("groups", List.of("nx-admin"))));
    dao.apiKey(new ApiKeyRecord(
        14L, "nexus", "OIDC", "carol", "Carol docker key", "ACTIVE",
        SecurityHashing.sha256("carol-secret"), "nexus.carol", Map.of("values", List.of()), "{}",
        null, null, LocalDateTime.now().plusDays(1), null));
    SecurityAuthenticationService service = service(dao);

    AuthenticatedSubject apiKey = service.authenticate(request(Map.of(
        "X-Nexus-Plus-Token", "nexus.carol-secret"))).orElseThrow();
    assertEquals("api-key", apiKey.realmId());
    assertEquals(Set.of("docker-pusher", "local-role", "nx-anonymous"),
        apiKey.permissionSubject().groupIds());
    assertEquals(Set.of("docker-pusher", "local-role", "nx-anonymous"), storedRoles(service, "OIDC", "carol"));
    assertFalse(storedRoles(service, "Local", "dave").contains("nx-admin"));

    // Same-name compatibility follows the provider setting.
    dao.realm(oidcRealm(true, Map.of("docker-pusher", List.of("engineering"))));
    assertEquals(Set.of("docker-pusher", "engineering", "nx-admin", "local-role", "nx-anonymous"),
        storedRoles(service, "OIDC", "carol"));

    // A removed mapping, or a disabled provider, stops granting the role to issued credentials.
    dao.realm(oidcRealm(false, Map.of()));
    assertEquals(Set.of("local-role", "nx-anonymous"), storedRoles(service, "OIDC", "carol"));
    dao.realm(new SecurityRealmRecord(2L, "oidc", "OIDC", "OIDC", false, 20, Map.of(
        ExternalRoleMappings.LEGACY_MATCHING, false,
        ExternalRoleMappings.MAPPINGS, Map.of("docker-pusher", List.of("engineering")))));
    assertEquals(Set.of("local-role", "nx-anonymous"), storedRoles(service, "OIDC", "carol"));

    // Users who last signed in before the provider was recorded resolve through their source's provider.
    dao.realm(oidcRealm(false, Map.of("docker-pusher", List.of("engineering"))));
    dao.user(new SecurityUserRecord(4L, "OIDC", "carol", null, null, "carol@example.com", null,
        "ACTIVE", "carol", Map.of("groups", List.of("engineering", "nx-admin"))));
    assertEquals(Set.of("docker-pusher", "local-role", "nx-anonymous"), storedRoles(service, "OIDC", "carol"));

    // If LDAP shares that source, the provider is ambiguous: no external roles until the next sign-in.
    dao.realm(new SecurityRealmRecord(1L, "ldap", "LDAP", "LDAP", true, 10, Map.of(
        "source", "OIDC",
        ExternalRoleMappings.LEGACY_MATCHING, true,
        ExternalRoleMappings.MAPPINGS, Map.of("ldap-admins", List.of("nx-admin")))));
    assertEquals(Set.of("local-role", "nx-anonymous"), storedRoles(service, "OIDC", "carol"));
    // A recorded provider is never ambiguous.
    dao.user(new SecurityUserRecord(4L, "OIDC", "carol", null, null, "carol@example.com", null,
        "ACTIVE", "carol", Map.of("groups", List.of("engineering", "nx-admin"), ExternalRoleMappings.USER_REALM, "oidc")));
    assertEquals(Set.of("docker-pusher", "local-role", "nx-anonymous"), storedRoles(service, "OIDC", "carol"));

    // The next IdP sign-in rewrites attributes.groups; the same credentials then lose the role.
    dao.user(new SecurityUserRecord(4L, "OIDC", "carol", null, null, "carol@example.com", null,
        "ACTIVE", "carol", Map.of("groups", List.of("nx-admin"), ExternalRoleMappings.USER_REALM, "oidc")));
    assertEquals(Set.of("local-role", "nx-anonymous"), storedRoles(service, "OIDC", "carol"));
  }

  private static SecurityRealmRecord oidcRealm(boolean legacyMatching, Map<String, List<String>> mappings) {
    return new SecurityRealmRecord(2L, "oidc", "OIDC", "OIDC", true, 20, Map.of(
        ExternalRoleMappings.LEGACY_MATCHING, legacyMatching,
        ExternalRoleMappings.MAPPINGS, mappings));
  }

  private static Set<String> storedRoles(SecurityAuthenticationService service, String source, String userId) {
    return service.authenticateStoredSubject(source, userId, source, null, null).orElseThrow()
        .permissionSubject().groupIds();
  }

  @Test
  void userTokenIsBasicOnlyResolvedBeforeLdapBindAndNeverOpensUiSession() throws Exception {
    java.util.concurrent.atomic.AtomicInteger binds = new java.util.concurrent.atomic.AtomicInteger();
    InMemoryDirectoryServer ldap = ldapServer(binds);
    ldap.startListening();
    try {
      FakeSecurityDao dao = new FakeSecurityDao();
      dao.realm(new SecurityRealmRecord(1L, "ldap", "LDAP", "Corporate LDAP", true, 0, Map.of(
          "source", "LDAP",
          "url", "ldap://127.0.0.1:" + ldap.getListenPort(),
          "managerDn", "cn=Manager,dc=example,dc=com",
          "managerPassword", "manager-secret",
          "userSearchBase", "ou=people,dc=example,dc=com",
          "userSearchFilter", "(uid={0})",
          "groupSearchBase", "ou=groups,dc=example,dc=com",
          "groupSearchFilter", "(member={1})",
          "groupNameAttribute", "cn")));
      dao.user(new SecurityUserRecord(4L, "OIDC", "carol", null, null, "carol@example.com", null,
          "ACTIVE", "carol", Map.of("groups", List.of("docker-push"))));
      dao.realm(oidcRealm(true, Map.of()));
      String token = UserTokens.generate();
      String userCode = UserTokens.userCode(token);
      String passCode = token.substring(userCode.length() + 1);
      dao.apiKey(new ApiKeyRecord(30L, UserTokens.DOMAIN, "OIDC", "carol", "CLI", "ACTIVE",
          SecurityHashing.sha256(token), userCode, Map.of("values", List.of()), "{}",
          null, null, null, null));
      SecurityAuthenticationService service = service(dao);

      AuthenticatedSubject subject = service.authenticate(request(Map.of(
          "Authorization", basic(userCode, passCode)))).orElseThrow();
      assertEquals("carol", subject.userId());
      assertEquals("user-token", subject.realmId());
      assertEquals(30L, subject.apiKeyId());
      assertTrue(subject.permissionSubject().groupIds().contains("docker-push"));
      assertEquals(0, binds.get());

      assertFalse(service.authenticate(request(
          Map.of("Authorization", basic(userCode, passCode)), null,
          "/internal/security/basic/login")).isPresent());
      assertFalse(service.authenticateCredentials(userCode, passCode).isPresent());
      assertFalse(service.authenticate(request(Map.of(
          "Authorization", "Bearer " + UserTokens.DOMAIN + "." + token))).isPresent());
      assertFalse(service.authenticate(request(Map.of("X-Nexus-Plus-Token", token))).isPresent());
      assertFalse(service.authenticate(request(Map.of(
          "Authorization", basic(userCode, "A".repeat(43))))).isPresent());

      String generation = subject.apiKeyGeneration();
      assertEquals(SecurityHashing.sha256("generation:" + SecurityHashing.sha256(token)), generation);
      assertFalse(subject.toString().contains(SecurityHashing.sha256(token)));
      assertEquals(generation, service.authenticateStoredSubject("OIDC", "carol", "user-token", 30L, generation)
          .orElseThrow().apiKeyGeneration());
      // A bearer row from before the generation column, or from another secret, is not restored.
      assertFalse(service.authenticateStoredSubject("OIDC", "carol", "user-token", 30L, null).isPresent());
      assertFalse(service.authenticateStoredSubject("OIDC", "carol", "user-token", 30L, "stale").isPresent());
      dao.deleteApiKeysForOwner("OIDC", "carol");
      assertFalse(service.authenticateStoredSubject("OIDC", "carol", "user-token", 30L, generation).isPresent());
    } finally {
      ldap.shutDown(true);
    }
  }

  @Test
  void cachedUserTokenStaysBasicOnlyAndCannotAnswerOtherCredentialTypes() {
    FakeSecurityDao dao = new FakeSecurityDao();
    dao.user(new SecurityUserRecord(4L, "OIDC", "carol", null, null, "carol@example.com", null,
        "ACTIVE", "carol", Map.of("groups", List.of("docker-push"))));
    String token = UserTokens.generate();
    String userCode = UserTokens.userCode(token);
    String passCode = token.substring(userCode.length() + 1);
    dao.apiKey(new ApiKeyRecord(30L, UserTokens.DOMAIN, "OIDC", "carol", "CLI", "ACTIVE",
        SecurityHashing.sha256(token), userCode, Map.of("values", List.of()), "{}",
        null, null, null, null));
    var cache = new com.github.klboke.kkrepo.server.support.InMemorySharedCache();
    SecurityAuthenticationService service = new SecurityAuthenticationService(dao, OBJECT_MAPPER,
        "X-Nexus-Plus-Token", "nx-anonymous", cache, OutboundRequestPolicy.allowPrivateForTests(),
        transportFactory, new ApiKeyAuthCache(cache, true, 60, 5),
        new BasicAuthCache(cache, true, 60, 5), null);

    // Warm the production cache through the Basic path first.
    assertEquals(30L, service.authenticate(request(Map.of(
        "Authorization", basic(userCode, passCode)))).orElseThrow().apiKeyId());

    // Header and bearer values spelling the Basic path's cache input must not hit its entry.
    for (String presented : List.of("user-token:" + token, token, UserTokens.DOMAIN + "." + token)) {
      assertFalse(service.authenticate(request(Map.of("X-Nexus-Plus-Token", presented))).isPresent(),
          presented);
      assertFalse(service.authenticate(request(Map.of("Authorization", "Bearer " + presented)))
          .isPresent(), presented);
    }
    assertFalse(service.authenticate(request(
        Map.of("Authorization", basic(userCode, passCode)), null,
        "/internal/security/basic/login")).isPresent());
    // And the Basic path still answers from the cache afterwards.
    assertEquals(30L, service.authenticate(request(Map.of(
        "Authorization", basic(userCode, passCode)))).orElseThrow().apiKeyId());
  }

  @Test
  void basicUserTokenIsReplayableForTerraformDownloadsAsItself() {
    FakeSecurityDao dao = new FakeSecurityDao();
    dao.user(new SecurityUserRecord(4L, "OIDC", "carol", null, null, "carol@example.com", null,
        "ACTIVE", "carol", Map.of("groups", List.of("terraform-read"))));
    dao.realm(oidcRealm(true, Map.of()));
    String token = UserTokens.generate();
    String userCode = UserTokens.userCode(token);
    String passCode = token.substring(userCode.length() + 1);
    dao.apiKey(new ApiKeyRecord(30L, UserTokens.DOMAIN, "OIDC", "carol", "CLI", "ACTIVE",
        SecurityHashing.sha256(token), userCode, Map.of("values", List.of()), "{}",
        null, null, null, null));
    SecurityAuthenticationService service = service(dao);
    String basic = basic(userCode, passCode);
    AuthenticatedSubject subject = service.authenticate(request(Map.of("Authorization", basic)))
        .orElseThrow();

    String replayable = service.replayableTerraformUrlToken(
        request(Map.of("Authorization", basic)), subject).orElseThrow();
    assertEquals(basic.substring(6), replayable);
    AuthenticatedSubject replayed = service.authenticateTerraformUrlToken(replayable).orElseThrow();
    assertEquals("carol", replayed.userId());
    assertEquals(30L, replayed.apiKeyId());
    assertTrue(replayed.permissionSubject().groupIds().contains("terraform-read"));

    // The Basic pair must be the very credential the request was authenticated with.
    AuthenticatedSubject otherKey = new AuthenticatedSubject(
        "OIDC", "carol", "api-key", 31L, subject.permissionSubject());
    assertTrue(service.replayableTerraformUrlToken(
        request(Map.of("Authorization", basic)), otherKey).isEmpty());
    dao.deleteApiKeysForOwner("OIDC", "carol");
    assertTrue(service.authenticateTerraformUrlToken(replayable).isEmpty());
  }

  @Test
  void keyBackedSubjectsCannotBeStoredAsASession() {
    SecurityAuthenticationService service = service(new FakeSecurityDao());
    Map<String, Object> sessionAttributes = new LinkedHashMap<>();
    AuthenticatedSubject userToken = new AuthenticatedSubject("Local", "admin", "user-token", 30L,
        new com.github.klboke.kkrepo.auth.PermissionSubject("Local", "admin", Set.of("nx-admin"), null));

    assertThrows(IllegalArgumentException.class, () ->
        service.storeSessionSubject(request(Map.of(), sessionAttributes), userToken));
    assertFalse(sessionAttributes.containsKey(AuthenticatedSubject.SESSION_ATTRIBUTE));
  }

  @Test
  void explicitBasicLoginStillAcceptsCachedBasicCredentialsAfterLogout() {
    FakeSecurityDao dao = new FakeSecurityDao();
    dao.realm(new SecurityRealmRecord(1L, "local", "LOCAL", "Local", true, 0, Map.of("source", "Local")));
    dao.user(user(1L, "Local", "admin", NEXUS_SHIRO1_ADMIN123));
    SecurityAuthenticationService service = service(dao);

    Optional<AuthenticatedSubject> authenticated = service.authenticate(request(
        Map.of("Authorization", basic("admin", "admin123")),
        Map.of(SecurityAuthenticationService.BASIC_AUTH_SUPPRESSED_ATTRIBUTE, Boolean.TRUE),
        "/internal/security/basic/login"));

    assertTrue(authenticated.isPresent());
    assertEquals("admin", authenticated.get().userId());
  }

  @Test
  void anonymousAuthenticationHonorsDisabledConfig() {
    FakeSecurityDao dao = new FakeSecurityDao();
    dao.anonymous(new SecurityAnonymousConfigRecord(
        false,
        "Local",
        "anonymous",
        "NexusAuthorizingRealm"));
    dao.user(user(3L, "Local", "anonymous", null));
    SecurityAuthenticationService service = service(dao);

    assertFalse(service.authenticateAnonymous(new MockHttpServletRequest()).isPresent());
  }

  @Test
  void anonymousAuthenticationIsDisabledWhenConfigIsMissing() {
    FakeSecurityDao dao = new FakeSecurityDao();
    dao.user(user(3L, "Local", "anonymous", null));
    dao.roles(3L, "nx-anonymous");
    SecurityAuthenticationService service = service(dao);

    assertFalse(service.authenticateAnonymous(new MockHttpServletRequest()).isPresent());
  }

  @Test
  void nonLocalRealmsInferDistinctSourceWhenSourceAttributeIsMissing() throws Exception {
    SecurityAuthenticationService service = service(new FakeSecurityDao());
    Method sourceForRealm = SecurityAuthenticationService.class
        .getDeclaredMethod("sourceForRealm", SecurityRealmRecord.class);
    sourceForRealm.setAccessible(true);

    assertEquals("Local", sourceForRealm.invoke(service,
        new SecurityRealmRecord(1L, "local", "LOCAL", "Local", true, 0, Map.of())));
    assertEquals("LDAP", sourceForRealm.invoke(service,
        new SecurityRealmRecord(2L, "ldap", "LDAP", "LDAP", true, 10, Map.of())));
    assertEquals("OIDC", sourceForRealm.invoke(service,
        new SecurityRealmRecord(3L, "oidc", "OIDC", "OIDC", true, 20, Map.of())));
  }

  private SecurityAuthenticationService service(FakeSecurityDao dao) {
    return service(dao, "nx-anonymous");
  }

  private SecurityAuthenticationService service(
      FakeSecurityDao dao, String defaultAuthenticatedRoleId) {
    return service(
        dao, defaultAuthenticatedRoleId, OutboundRequestPolicy.allowPrivateForTests());
  }

  private SecurityAuthenticationService service(
      FakeSecurityDao dao,
      String defaultAuthenticatedRoleId,
      OutboundRequestPolicy outboundPolicy) {
    return new SecurityAuthenticationService(
        dao,
        new ObjectMapper(),
        "X-Nexus-Plus-Token",
        defaultAuthenticatedRoleId,
        null,
        outboundPolicy,
        transportFactory,
        null,
        null,
        null);
  }

  private static FakeSecurityDao stagingTokenDao() {
    FakeSecurityDao dao = new FakeSecurityDao();
    dao.realm(new SecurityRealmRecord(1L, "local", "LOCAL", "Local", true, 0, Map.of("source", "Local")));
    dao.user(user(1L, "Local", "alice", null));
    dao.apiKey(apiKey(9L, "StagingToken", "StagingToken.secret", "staging:session:7"));
    return dao;
  }

  private static ApiKeyRecord apiKey(long id, String domain, String secret, String... scopes) {
    return new ApiKeyRecord(
        id,
        domain,
        "Local",
        "alice",
        "key " + id,
        "ACTIVE",
        SecurityHashing.sha256(secret),
        secret.substring(0, 10),
        Map.of("values", List.of(scopes)),
        "{}",
        LocalDateTime.now(),
        LocalDateTime.now(),
        LocalDateTime.now().plusDays(1),
        null);
  }

  private static SecurityUserRecord user(Long id, String source, String userId, String passwordHash) {
    return new SecurityUserRecord(
        id,
        source,
        userId,
        null,
        null,
        userId + "@example.com",
        passwordHash,
        "ACTIVE",
        userId,
        Map.of());
  }

  private static String basic(String username, String password) {
    String token = Base64.getEncoder().encodeToString((username + ":" + password).getBytes(StandardCharsets.UTF_8));
    return "Basic " + token;
  }

  private static String jwt(String header, String payload, String signature) {
    Base64.Encoder encoder = Base64.getUrlEncoder().withoutPadding();
    return encoder.encodeToString(header.getBytes(StandardCharsets.UTF_8))
        + "."
        + encoder.encodeToString(payload.getBytes(StandardCharsets.UTF_8))
        + "."
        + encoder.encodeToString(signature.getBytes(StandardCharsets.UTF_8));
  }

  @ParameterizedTest
  @CsvSource({
      "true, 127.0.0.1, true",
      "false, 127.0.0.1, false",
      "true, localhost, false"
  })
  void ldapsBindTrustsTheConfiguredCaAndStillVerifiesTheHostName(
      boolean configured, String urlHost, boolean succeeds, @TempDir Path directory) throws Exception {
    KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
    generator.initialize(2048);
    KeyPair caKeys = generator.generateKeyPair();
    KeyPair serverKeys = generator.generateKeyPair();
    X500Name ca = new X500Name("CN=ldap-test-ca");
    X509Certificate caCertificate = certificate(ca, ca, caKeys.getPublic(), caKeys, true);
    X509Certificate serverCertificate = certificate(
        ca, new X500Name("CN=ldap-test-server"), serverKeys.getPublic(), caKeys, false);
    KeyStore keys = KeyStore.getInstance("PKCS12");
    keys.load(null, null);
    keys.setKeyEntry("server", serverKeys.getPrivate(), "test".toCharArray(),
        new java.security.cert.Certificate[] {serverCertificate, caCertificate});
    KeyManagerFactory managers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
    managers.init(keys, "test".toCharArray());
    SSLContext serverContext = SSLContext.getInstance("TLS");
    serverContext.init(managers.getKeyManagers(), null, null);
    Path bundle = Files.writeString(directory.resolve("ca.pem"), "-----BEGIN CERTIFICATE-----\n"
        + Base64.getMimeEncoder().encodeToString(caCertificate.getEncoded())
        + "\n-----END CERTIFICATE-----\n");

    InMemoryDirectoryServerConfig config = new InMemoryDirectoryServerConfig("dc=example,dc=com");
    config.addAdditionalBindCredentials("cn=alice,dc=example,dc=com", "ldap-secret");
    config.setListenerConfigs(InMemoryListenerConfig.createLDAPSConfig(
        "ldaps", InetAddress.getByName("127.0.0.1"), 0, serverContext.getServerSocketFactory(), null));
    InMemoryDirectoryServer ldap = new InMemoryDirectoryServer(config);
    ldap.startListening();
    try {
      FakeSecurityDao dao = new FakeSecurityDao();
      dao.realm(new SecurityRealmRecord(1L, "ldap", "LDAP", "Corporate LDAP", true, 0, Map.of(
          "source", "LDAP",
          "url", "ldaps://" + urlHost + ":" + ldap.getListenPort(),
          "managerDn", "cn=alice,dc=example,dc=com",
          "managerPassword", "ldap-secret",
          "userDnTemplate", "cn={0},dc=example,dc=com")));
      SecurityAuthenticationService service = service(dao);
      service.configureOutboundTlsTrust(
          configured ? OutboundTlsTrust.fromPemBundle(bundle.toString()) : OutboundTlsTrust.defaults());
      var credentials = request(Map.of("Authorization", basic("alice", "ldap-secret")));

      if (succeeds) {
        assertEquals("alice", service.authenticate(credentials).orElseThrow().userId());
      } else {
        assertThrows(SecurityValidationException.class, () -> service.authenticate(credentials));
      }
    } finally {
      ldap.shutDown(true);
    }
  }

  @ParameterizedTest
  @CsvSource({"true", "false"})
  void ldapsBindKeepsTheJsseClientCertificateWithACaBundle(
      boolean clientKeyStore, @TempDir Path directory) throws Exception {
    KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
    generator.initialize(2048);
    KeyPair caKeys = generator.generateKeyPair();
    KeyPair serverKeys = generator.generateKeyPair();
    KeyPair clientKeys = generator.generateKeyPair();
    KeyPair otherKeys = generator.generateKeyPair();
    X500Name ca = new X500Name("CN=ldap-test-ca");
    X500Name other = new X500Name("CN=unrelated-ca");
    X509Certificate caCertificate = certificate(ca, ca, caKeys.getPublic(), caKeys, true);
    X509Certificate serverCertificate = certificate(
        ca, new X500Name("CN=ldap-test-server"), serverKeys.getPublic(), caKeys, false);
    X509Certificate clientCertificate = certificate(
        ca, new X500Name("CN=ldap-test-client"), clientKeys.getPublic(), caKeys, false);
    X509Certificate otherCertificate = certificate(other, other, otherKeys.getPublic(), otherKeys, true);
    char[] password = "test".toCharArray();

    KeyStore trusted = KeyStore.getInstance("PKCS12");
    trusted.load(null, null);
    trusted.setCertificateEntry("ca", caCertificate);
    Path trustStore = directory.resolve("trust.p12");
    try (var output = Files.newOutputStream(trustStore)) {
      trusted.store(output, password);
    }
    KeyStore client = KeyStore.getInstance("PKCS12");
    client.load(null, null);
    client.setKeyEntry("client", clientKeys.getPrivate(), password,
        new java.security.cert.Certificate[] {clientCertificate, caCertificate});
    Path keyStore = directory.resolve("client.p12");
    try (var output = Files.newOutputStream(keyStore)) {
      client.store(output, password);
    }
    KeyStore server = KeyStore.getInstance("PKCS12");
    server.load(null, null);
    server.setKeyEntry("server", serverKeys.getPrivate(), password,
        new java.security.cert.Certificate[] {serverCertificate, caCertificate});
    KeyManagerFactory keyManagers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
    keyManagers.init(server, password);
    TrustManagerFactory trustManagers = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
    trustManagers.init(trusted);
    SSLContext serverContext = SSLContext.getInstance("TLS");
    serverContext.init(keyManagers.getKeyManagers(), trustManagers.getTrustManagers(), null);

    Map<String, String> properties = new HashMap<>();
    properties.put("javax.net.ssl.trustStore", trustStore.toString());
    properties.put("javax.net.ssl.trustStorePassword", "test");
    properties.put("javax.net.ssl.trustStoreType", "PKCS12");
    properties.put("javax.net.ssl.keyStore", clientKeyStore ? keyStore.toString() : null);
    properties.put("javax.net.ssl.keyStorePassword", clientKeyStore ? "test" : null);
    properties.put("javax.net.ssl.keyStoreType", clientKeyStore ? "PKCS12" : null);
    Map<String, String> previous = new HashMap<>();
    properties.keySet().forEach(name -> previous.put(name, System.getProperty(name)));
    InMemoryDirectoryServer ldap = null;
    try {
      properties.forEach(SecurityAuthenticationServiceTest::setProperty);
      ldap = ldapsServer(serverContext.getServerSocketFactory(), true);
      SecurityAuthenticationService service = service(ldapsDao("127.0.0.1", ldap.getListenPort()));
      service.configureOutboundTlsTrust(OutboundTlsTrust.fromPemBundle(
          pemBundle(directory.resolve("other.pem"), otherCertificate).toString()));
      var credentials = request(Map.of("Authorization", basic("alice", "ldap-secret")));

      if (clientKeyStore) {
        assertEquals("alice", service.authenticate(credentials).orElseThrow().userId());
      } else {
        assertThrows(SecurityValidationException.class, () -> service.authenticate(credentials));
      }
    } finally {
      previous.forEach(SecurityAuthenticationServiceTest::setProperty);
      if (ldap != null) {
        ldap.shutDown(true);
      }
    }
  }

  @Test
  void ldapsTrustOfOneServiceIsNotReplacedByAnother(@TempDir Path directory) throws Exception {
    KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
    generator.initialize(2048);
    KeyPair caKeys = generator.generateKeyPair();
    KeyPair serverKeys = generator.generateKeyPair();
    KeyPair otherKeys = generator.generateKeyPair();
    X500Name ca = new X500Name("CN=ldap-test-ca");
    X500Name other = new X500Name("CN=unrelated-ca");
    X509Certificate caCertificate = certificate(ca, ca, caKeys.getPublic(), caKeys, true);
    X509Certificate serverCertificate = certificate(
        ca, new X500Name("CN=ldap-test-server"), serverKeys.getPublic(), caKeys, false);
    X509Certificate otherCertificate = certificate(other, other, otherKeys.getPublic(), otherKeys, true);
    KeyStore server = KeyStore.getInstance("PKCS12");
    server.load(null, null);
    server.setKeyEntry("server", serverKeys.getPrivate(), "test".toCharArray(),
        new java.security.cert.Certificate[] {serverCertificate, caCertificate});
    KeyManagerFactory keyManagers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
    keyManagers.init(server, "test".toCharArray());
    SSLContext serverContext = SSLContext.getInstance("TLS");
    serverContext.init(keyManagers.getKeyManagers(), null, null);

    InMemoryDirectoryServer ldap = ldapsServer(serverContext.getServerSocketFactory(), false);
    try {
      SecurityAuthenticationService first = service(ldapsDao("127.0.0.1", ldap.getListenPort()));
      first.configureOutboundTlsTrust(OutboundTlsTrust.fromPemBundle(
          pemBundle(directory.resolve("ca.pem"), caCertificate).toString()));
      SecurityAuthenticationService second = service(ldapsDao("127.0.0.1", ldap.getListenPort()));
      second.configureOutboundTlsTrust(OutboundTlsTrust.fromPemBundle(
          pemBundle(directory.resolve("other.pem"), otherCertificate).toString()));

      assertEquals("alice", first.authenticate(
          request(Map.of("Authorization", basic("alice", "ldap-secret")))).orElseThrow().userId());
    } finally {
      ldap.shutDown(true);
    }
  }

  private static void setProperty(String name, String value) {
    if (value == null) {
      System.clearProperty(name);
    } else {
      System.setProperty(name, value);
    }
  }

  private static Path pemBundle(Path path, X509Certificate certificate) throws Exception {
    return Files.writeString(path, "-----BEGIN CERTIFICATE-----\n"
        + Base64.getMimeEncoder().encodeToString(certificate.getEncoded())
        + "\n-----END CERTIFICATE-----\n");
  }

  private static InMemoryDirectoryServer ldapsServer(
      javax.net.ServerSocketFactory sockets, boolean requireClientCertificate) throws Exception {
    InMemoryDirectoryServerConfig config = new InMemoryDirectoryServerConfig("dc=example,dc=com");
    config.addAdditionalBindCredentials("cn=alice,dc=example,dc=com", "ldap-secret");
    config.setListenerConfigs(new InMemoryListenerConfig("ldaps", InetAddress.getByName("127.0.0.1"), 0,
        sockets, null, null, requireClientCertificate, requireClientCertificate));
    InMemoryDirectoryServer ldap = new InMemoryDirectoryServer(config);
    ldap.startListening();
    return ldap;
  }

  private static FakeSecurityDao ldapsDao(String host, int port) {
    FakeSecurityDao dao = new FakeSecurityDao();
    dao.realm(new SecurityRealmRecord(1L, "ldap", "LDAP", "Corporate LDAP", true, 0, Map.of(
        "source", "LDAP",
        "url", "ldaps://" + host + ":" + port,
        "managerDn", "cn=alice,dc=example,dc=com",
        "managerPassword", "ldap-secret",
        "userDnTemplate", "cn={0},dc=example,dc=com")));
    return dao;
  }

  private static X509Certificate certificate(
      X500Name issuer, X500Name subject, PublicKey publicKey, KeyPair issuerKeys, boolean authority)
      throws Exception {
    Instant now = Instant.now();
    var builder = new JcaX509v3CertificateBuilder(
        issuer,
        new BigInteger(120, new java.security.SecureRandom()),
        java.util.Date.from(now.minusSeconds(3600)),
        java.util.Date.from(now.plusSeconds(3600)),
        subject,
        publicKey);
    builder.addExtension(Extension.basicConstraints, true, new BasicConstraints(authority));
    if (!authority) {
      builder.addExtension(Extension.subjectAlternativeName, false,
          new GeneralNames(new GeneralName(GeneralName.iPAddress, "127.0.0.1")));
    }
    return new JcaX509CertificateConverter().getCertificate(builder.build(
        new JcaContentSignerBuilder("SHA256withRSA").build(issuerKeys.getPrivate())));
  }

  private static InMemoryDirectoryServer ldapServer() throws Exception {
    return ldapServer(new java.util.concurrent.atomic.AtomicInteger());
  }

  private static InMemoryDirectoryServer ldapServer(
      java.util.concurrent.atomic.AtomicInteger binds) throws Exception {
    InMemoryDirectoryServerConfig config = new InMemoryDirectoryServerConfig("dc=example,dc=com");
    config.addAdditionalBindCredentials("cn=Manager,dc=example,dc=com", "manager-secret");
    config.addInMemoryOperationInterceptor(
        new com.unboundid.ldap.listener.interceptor.InMemoryOperationInterceptor() {
          @Override
          public void processSimpleBindRequest(
              com.unboundid.ldap.listener.interceptor.InMemoryInterceptedSimpleBindRequest request) {
            binds.incrementAndGet();
          }
        });
    config.setListenerConfigs(InMemoryListenerConfig.createLDAPConfig(
        "ldap",
        InetAddress.getByName("127.0.0.1"),
        0,
        null));
    InMemoryDirectoryServer server = new InMemoryDirectoryServer(config);
    server.add(
        "dn: dc=example,dc=com",
        "objectClass: top",
        "objectClass: domain",
        "dc: example");
    server.add(
        "dn: ou=people,dc=example,dc=com",
        "objectClass: top",
        "objectClass: organizationalUnit",
        "ou: people");
    server.add(
        "dn: ou=groups,dc=example,dc=com",
        "objectClass: top",
        "objectClass: organizationalUnit",
        "ou: groups");
    server.add(
        "dn: uid=alice,ou=people,dc=example,dc=com",
        "objectClass: top",
        "objectClass: person",
        "objectClass: organizationalPerson",
        "objectClass: inetOrgPerson",
        "uid: alice",
        "cn: Alice LDAP",
        "sn: LDAP",
        "givenName: Alice",
        "mail: alice@example.com",
        "userPassword: ldap-secret");
    server.add(
        "dn: cn=nx-ldap-team,ou=groups,dc=example,dc=com",
        "objectClass: top",
        "objectClass: groupOfNames",
        "cn: nx-ldap-team",
        "member: uid=alice,ou=people,dc=example,dc=com");
    return server;
  }

  private static KeyPair rsaKeyPair() throws Exception {
    KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
    generator.initialize(2048);
    return generator.generateKeyPair();
  }

  private static KeyPair ecKeyPair(String curve) throws Exception {
    KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
    generator.initialize(new ECGenParameterSpec(curve));
    return generator.generateKeyPair();
  }

  private static HttpServer jwksServer(String jwksJson) throws Exception {
    HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext("/jwks", exchange -> {
      byte[] body = jwksJson.getBytes(StandardCharsets.UTF_8);
      exchange.getResponseHeaders().add("Content-Type", "application/json");
      exchange.sendResponseHeaders(200, body.length);
      exchange.getResponseBody().write(body);
      exchange.close();
    });
    return server;
  }

  private static String jwksJson(KeyPair keyPair, String kid) throws Exception {
    RSAPublicKey publicKey = (RSAPublicKey) keyPair.getPublic();
    return OBJECT_MAPPER.writeValueAsString(Map.of(
        "keys",
        List.of(Map.of(
            "kty", "RSA",
            "kid", kid,
            "alg", "RS256",
            "use", "sig",
            "n", base64UrlUnsigned(publicKey.getModulus()),
            "e", base64UrlUnsigned(publicKey.getPublicExponent())))));
  }

  private static String mixedRsaAndEcJwksJson(
      KeyPair rsaKeyPair, String rsaKid, KeyPair ecKeyPair, String ecKid) throws Exception {
    RSAPublicKey rsaPublicKey = (RSAPublicKey) rsaKeyPair.getPublic();
    ECPublicKey ecPublicKey = (ECPublicKey) ecKeyPair.getPublic();
    return OBJECT_MAPPER.writeValueAsString(Map.of(
        "keys",
        List.of(
            Map.of(
                "kty", "RSA",
                "kid", rsaKid,
                "alg", "RS256",
                "use", "sig",
                "n", base64UrlUnsigned(rsaPublicKey.getModulus()),
                "e", base64UrlUnsigned(rsaPublicKey.getPublicExponent())),
            Map.of(
                "kty", "EC",
                "kid", ecKid,
                "alg", "RS256"),
            Map.of(
                "kty", "EC",
                "kid", ecKid,
                "alg", "ES256",
                "use", "enc"),
            Map.of(
                "kty", "EC",
                "kid", ecKid,
                "alg", "ES256",
                "use", "sig",
                "crv", "P-384"),
            Map.of(
                "kty", "EC",
                "kid", ecKid,
                "alg", "ES256",
                "use", "sig",
                "crv", "P-256",
                "x", base64UrlUnsigned(ecPublicKey.getW().getAffineX(), 32),
                "y", base64UrlUnsigned(ecPublicKey.getW().getAffineY(), 32)))));
  }

  private static String signedJwt(KeyPair keyPair, String kid, Map<String, Object> claims) throws Exception {
    return signedJwt(keyPair, kid, "RS256", "SHA256withRSA", claims);
  }

  private static String signedJwt(
      KeyPair keyPair,
      String kid,
      String algorithm,
      String signatureAlgorithm,
      Map<String, Object> claims) throws Exception {
    String header = base64UrlJson(Map.of("alg", algorithm, "kid", kid, "typ", "JWT"));
    String payload = base64UrlJson(claims);
    Signature signature = Signature.getInstance(signatureAlgorithm);
    signature.initSign(keyPair.getPrivate());
    signature.update((header + "." + payload).getBytes(StandardCharsets.US_ASCII));
    return header + "." + payload + "." + base64Url(signature.sign());
  }

  private static String base64UrlJson(Map<String, Object> value) throws Exception {
    return base64Url(OBJECT_MAPPER.writeValueAsBytes(value));
  }

  private static String base64UrlUnsigned(BigInteger value) {
    byte[] bytes = value.toByteArray();
    if (bytes.length > 1 && bytes[0] == 0) {
      bytes = Arrays.copyOfRange(bytes, 1, bytes.length);
    }
    return base64Url(bytes);
  }

  private static String base64UrlUnsigned(BigInteger value, int length) {
    byte[] bytes = value.toByteArray();
    byte[] fixed = new byte[length];
    int sourceOffset = Math.max(0, bytes.length - length);
    int copied = Math.min(bytes.length, length);
    System.arraycopy(bytes, sourceOffset, fixed, length - copied, copied);
    return base64Url(fixed);
  }

  private static LogCapture attachAuthenticationAppender() {
    Logger logger = (Logger) LoggerFactory.getLogger(SecurityAuthenticationService.class);
    Level priorLevel = logger.getLevel();
    logger.setLevel(Level.DEBUG);
    ListAppender<ILoggingEvent> appender = new ListAppender<>();
    appender.start();
    logger.addAppender(appender);
    return new LogCapture(logger, priorLevel, appender);
  }

  private static void detachAuthenticationAppender(LogCapture capture) {
    capture.logger().detachAppender(capture.appender());
    capture.logger().setLevel(capture.priorLevel());
  }

  private record LogCapture(Logger logger, Level priorLevel, ListAppender<ILoggingEvent> appender) {}

  private static String base64Url(byte[] bytes) {
    return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
  }

  private static HttpServletRequest request(Map<String, String> headers) {
    return request(headers, null);
  }

  private static HttpServletRequest request(Map<String, String> headers, Map<String, Object> sessionAttributes) {
    return request(headers, sessionAttributes, "/repository/maven-public/");
  }

  private static HttpServletRequest request(
      Map<String, String> headers,
      Map<String, Object> sessionAttributes,
      String requestUri) {
    Map<String, String> normalized = new LinkedHashMap<>();
    headers.forEach((key, value) -> normalized.put(key.toLowerCase(Locale.ROOT), value));
    return (HttpServletRequest) Proxy.newProxyInstance(
        SecurityAuthenticationServiceTest.class.getClassLoader(),
        new Class<?>[] {HttpServletRequest.class},
        (proxy, method, args) -> {
          if ("getHeader".equals(method.getName()) && args != null && args.length == 1) {
            return normalized.get(String.valueOf(args[0]).toLowerCase(Locale.ROOT));
          }
          if ("getSession".equals(method.getName())) {
            if (sessionAttributes == null) {
              return null;
            }
            if (args != null && args.length == 1 && !Boolean.TRUE.equals(args[0])) {
              return session(sessionAttributes);
            }
            return session(sessionAttributes);
          }
          if ("getRequestURI".equals(method.getName())) {
            return requestUri;
          }
          if ("getContextPath".equals(method.getName())) {
            return "";
          }
          if ("toString".equals(method.getName())) {
            return "FakeHttpServletRequest" + normalized.keySet();
          }
          if (method.getReturnType().isPrimitive()) {
            return primitiveDefault(method.getReturnType());
          }
          return null;
        });
  }

  private static jakarta.servlet.http.HttpSession session(Map<String, Object> attributes) {
    return (jakarta.servlet.http.HttpSession) Proxy.newProxyInstance(
        SecurityAuthenticationServiceTest.class.getClassLoader(),
        new Class<?>[] {jakarta.servlet.http.HttpSession.class},
        (proxy, method, args) -> switch (method.getName()) {
          case "getAttribute" -> attributes.get(String.valueOf(args[0]));
          case "setAttribute" -> {
            attributes.put(String.valueOf(args[0]), args[1]);
            yield null;
          }
          case "removeAttribute" -> {
            attributes.remove(String.valueOf(args[0]));
            yield null;
          }
          case "invalidate" -> {
            attributes.clear();
            yield null;
          }
          case "toString" -> "FakeHttpSession";
          default -> primitiveDefault(method.getReturnType());
        });
  }

  private static Object primitiveDefault(Class<?> type) {
    if (boolean.class.equals(type)) {
      return false;
    }
    if (char.class.equals(type)) {
      return '\0';
    }
    return 0;
  }

  private static class FakeSecurityDao extends SecurityDaoAdapter {
    private final List<SecurityRealmRecord> realms = new ArrayList<>();
    private final Map<String, SecurityUserRecord> users = new LinkedHashMap<>();
    private final Map<Long, List<String>> roles = new LinkedHashMap<>();
    private final Map<String, ApiKeyRecord> apiKeysByDomainAndHash = new LinkedHashMap<>();
    private final Map<String, ApiKeyRecord> apiKeysByHash = new LinkedHashMap<>();
    private SecurityAnonymousConfigRecord anonymousConfig;
    private long nextUserId = 1L;
    private Long lastUsedApiKeyId;
    private int deletedApiKeysForOwner;

    private FakeSecurityDao() {
      super(null, null);
    }

    private void realm(SecurityRealmRecord realm) {
      realms.removeIf(existing -> existing.realmId().equals(realm.realmId()));
      realms.add(realm);
    }

    private void user(SecurityUserRecord user) {
      users.put(user.source() + "/" + user.userId(), user);
      if (user.id() != null) {
        nextUserId = Math.max(nextUserId, user.id() + 1);
      }
    }

    private void roles(long userId, String... roleIds) {
      roles.put(userId, List.of(roleIds));
    }

    private void apiKey(ApiKeyRecord apiKey) {
      apiKeysByHash.put(apiKey.apiKeyHash(), apiKey);
      apiKeysByDomainAndHash.put(apiKey.domain() + "/" + apiKey.apiKeyHash(), apiKey);
    }

    /** Simulates a cancel/rotation on another replica deleting the shared row. */
    private void removeApiKey(long id) {
      apiKeysByHash.values().stream().filter(key -> key.id() == id).toList().forEach(key -> {
        apiKeysByHash.remove(key.apiKeyHash());
        apiKeysByDomainAndHash.remove(key.domain() + "/" + key.apiKeyHash());
      });
    }

    private void anonymous(SecurityAnonymousConfigRecord config) {
      anonymousConfig = config;
    }

    @Override
    public List<SecurityRealmRecord> listRealms() {
      return realms;
    }

    @Override
    public Optional<SecurityRealmRecord> findRealm(String realmId) {
      return realms.stream().filter(realm -> realm.realmId().equals(realmId)).findFirst();
    }

    @Override
    public Optional<SecurityUserRecord> findUser(String source, String userId) {
      return Optional.ofNullable(users.get(source + "/" + userId));
    }

    @Override
    public long insertUser(SecurityUserRecord record) {
      long id = record.id() == null ? nextUserId++ : record.id();
      user(new SecurityUserRecord(
          id,
          record.source(),
          record.userId(),
          record.firstName(),
          record.lastName(),
          record.email(),
          record.passwordHash(),
          record.status(),
          record.externalId(),
          record.attributes()));
      return id;
    }

    @Override
    public void updateUser(SecurityUserRecord record) {
      SecurityUserRecord existing = findUser(record.source(), record.userId()).orElse(null);
      Long id = record.id() == null && existing != null ? existing.id() : record.id();
      user(new SecurityUserRecord(
          id == null ? nextUserId++ : id,
          record.source(),
          record.userId(),
          record.firstName(),
          record.lastName(),
          record.email(),
          record.passwordHash(),
          record.status(),
          record.externalId(),
          record.attributes()));
    }

    @Override
    public void updatePasswordHash(String source, String userId, String passwordHash) {
      SecurityUserRecord existing = findUser(source, userId).orElseThrow();
      user(new SecurityUserRecord(
          existing.id(),
          existing.source(),
          existing.userId(),
          existing.firstName(),
          existing.lastName(),
          existing.email(),
          passwordHash,
          existing.status(),
          existing.externalId(),
          existing.attributes()));
    }

    @Override
    public List<String> listUserRoleIds(long userNumericId) {
      return roles.getOrDefault(userNumericId, List.of());
    }

    @Override
    public List<String> listUserRoleIds(String source, String userId) {
      return findUser(source, userId)
          .map(SecurityUserRecord::id)
          .map(this::listUserRoleIds)
          .orElse(List.of());
    }

    @Override
    public Optional<SecurityAnonymousConfigRecord> findAnonymousConfig() {
      return Optional.ofNullable(anonymousConfig);
    }

    @Override
    public Optional<ApiKeyRecord> findApiKeyByHash(String apiKeyHash) {
      return Optional.ofNullable(apiKeysByHash.get(apiKeyHash));
    }

    @Override
    public Optional<ApiKeyRecord> findApiKey(long id) {
      return apiKeysByHash.values().stream().filter(key -> key.id() == id).findFirst();
    }

    @Override
    public Optional<ApiKeyRecord> findApiKeyByDomainAndHash(String domain, String apiKeyHash) {
      return Optional.ofNullable(apiKeysByDomainAndHash.get(domain + "/" + apiKeyHash));
    }

    @Override
    public void markApiKeyUsed(long id, LocalDateTime usedAt) {
      lastUsedApiKeyId = id;
    }

    @Override
    public int deleteApiKeysForOwner(String ownerSource, String ownerUserId) {
      List<ApiKeyRecord> matches = apiKeysByHash.values().stream()
          .filter(apiKey -> ownerSource.equals(apiKey.ownerSource()))
          .filter(apiKey -> ownerUserId.equals(apiKey.ownerUserId()))
          .toList();
      matches.forEach(apiKey -> {
        apiKeysByHash.remove(apiKey.apiKeyHash());
        apiKeysByDomainAndHash.remove(apiKey.domain() + "/" + apiKey.apiKeyHash());
      });
      deletedApiKeysForOwner += matches.size();
      return matches.size();
    }
  }

  @Test
  void derivedCredentialsInheritTheStagingSessionOfTheirApiKey() {
    FakeSecurityDao dao = stagingTokenDao();
    dao.apiKey(apiKey(10L, "GenericToken", "GenericToken.secret"));
    dao.apiKey(apiKey(11L, "StagingToken", "StagingToken.other", "staging:session:none"));
    SecurityAuthenticationService service = service(dao);

    assertEquals(Optional.empty(), service.stagingSessionOf(null));
    assertEquals(Optional.of("7"), service.stagingSessionOf(classified(9L, true, "7")));
    // A staging credential without a usable session must not become an unrestricted one.
    assertEquals(Optional.of(StagingCredentialService.INVALID_SESSION),
        service.stagingSessionOf(classified(9L, true, " ")));
    assertEquals(Optional.empty(), service.stagingSessionOf(classified(9L, false, null)));
    // Subjects cached before the classification existed are resolved from the shared row.
    assertEquals(Optional.of("7"), service.stagingSessionOf(classified(9L, null, null)));
    assertEquals(Optional.empty(), service.stagingSessionOf(classified(10L, null, null)));
    assertEquals(Optional.of(StagingCredentialService.INVALID_SESSION),
        service.stagingSessionOf(classified(11L, null, null)));
  }

  private static AuthenticatedSubject classified(long keyId, Boolean staging, String session) {
    return new AuthenticatedSubject("Local", "alice", "api-key", keyId,
        new com.github.klboke.kkrepo.auth.PermissionSubject("Local", "alice", Set.of(), null),
        staging, session, null);
  }
}
