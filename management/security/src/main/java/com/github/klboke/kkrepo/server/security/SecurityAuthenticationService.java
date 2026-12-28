package com.github.klboke.kkrepo.server.security;

import com.github.klboke.kkrepo.staging.StagingSessionLookup;

import com.github.klboke.kkrepo.server.runtime.security.OutboundRequestPolicy;
import com.github.klboke.kkrepo.server.runtime.security.SecurityValidationException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.klboke.kkrepo.auth.PermissionSubject;
import com.github.klboke.kkrepo.cache.SharedCache;
import com.github.klboke.kkrepo.core.http.OutboundTlsTrust;
import com.github.klboke.kkrepo.persistence.jdbc.api.SecurityDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.ApiKeyRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.SecurityAnonymousConfigRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.SecurityRealmRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.SecurityUserRecord;
import com.github.klboke.kkrepo.server.config.RepositoryUrlPrefix;
import com.github.klboke.kkrepo.server.runtime.proxy.ProxiedHttpClientFactory;
import com.github.klboke.kkrepo.server.runtime.proxy.ProxiedHttpClientFactory.ProxiedResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpSession;
import java.io.IOException;
import java.io.Serializable;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.AlgorithmParameters;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.ECParameterSpec;
import java.security.spec.ECPoint;
import java.security.spec.ECPublicKeySpec;
import java.security.spec.RSAPublicKeySpec;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.HashMap;
import java.util.Hashtable;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;
import javax.naming.AuthenticationException;
import javax.naming.Context;
import javax.naming.NamingEnumeration;
import javax.naming.NamingException;
import javax.naming.directory.Attribute;
import javax.naming.directory.Attributes;
import javax.naming.directory.SearchControls;
import javax.naming.directory.SearchResult;
import javax.naming.ldap.InitialLdapContext;
import javax.net.SocketFactory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.session.FindByIndexNameSessionRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class SecurityAuthenticationService implements OhpmAuthentication, RepositorySessionAuthentication, com.github.klboke.kkrepo.staging.StagingSessionLookup {
  private static final Logger log = LoggerFactory.getLogger(SecurityAuthenticationService.class);
  private static final String DEFAULT_SOURCE = "Local";
  private static final String DEFAULT_ANONYMOUS_USER_ID = "anonymous";
  private static final String DEFAULT_ANONYMOUS_REALM_NAME = "NexusAuthorizingRealm";
  private static final String DEFAULT_AUTHENTICATED_ROLE_ID = "nx-anonymous";
  static final String BASIC_AUTH_SUPPRESSED_ATTRIBUTE =
      SecurityAuthenticationService.class.getName() + ".BASIC_AUTH_SUPPRESSED";
  private static final String STATUS_ACTIVE = "ACTIVE";
  private static final String STATUS_CHANGE_PASSWORD = "CHANGEPASSWORD";
  private static final String JWKS_CACHE_NAMESPACE = "oidc-jwks";
  private static final String DOCKER_API_PREFIX = "/v2/";
  private static final String DOCKER_TOKEN_PATH = "/service/rest/v1/docker/token";
  private static final long OIDC_HTTP_TIMEOUT_MILLIS = 30_000L;
  private static final TypeReference<Map<String, Object>> JSON_MAP = new TypeReference<>() {
  };

  private final SecurityDao securityDao;
  private final String tokenHeader;
  private final ObjectMapper objectMapper;
  private final OutboundRequestPolicy outboundPolicy;
  private final ProxiedHttpClientFactory transportFactory;
  private final String defaultAuthenticatedRoleId;
  private final SharedCache sharedCache;
  private final ApiKeyAuthCache apiKeyAuthCache;
  private final BasicAuthCache basicAuthCache;
  private final SecurityCatalogCache securityCatalogCache;
  private final TransactionTemplate authenticationTransactions;
  private OhpmLoginTokenPolicy ohpmLoginTokens;
  private OutboundTlsTrust ldapsTrust;
  private volatile SocketFactory ldapsSocketFactory;

  @Autowired
  void configureOhpmLoginTokens(OhpmLoginTokenPolicy policy) {
    this.ohpmLoginTokens = policy;
  }

  @Autowired(required = false)
  void configureOutboundTlsTrust(OutboundTlsTrust trust) {
    ldapsTrust = trust.configured() ? trust : null;
    ldapsSocketFactory = null;
  }

  public SecurityAuthenticationService(
      SecurityDao securityDao,
      ObjectMapper objectMapper,
      @Value("${kkrepo.security.token-header:X-Nexus-Plus-Token}") String tokenHeader,
      @Value("${kkrepo.security.default-authenticated-role-id:nx-anonymous}") String defaultAuthenticatedRoleId,
      SharedCache sharedCache,
      OutboundRequestPolicy outboundPolicy,
      ProxiedHttpClientFactory transportFactory,
      ApiKeyAuthCache apiKeyAuthCache,
      BasicAuthCache basicAuthCache,
      SecurityCatalogCache securityCatalogCache) {
    this(
        securityDao,
        objectMapper,
        tokenHeader,
        defaultAuthenticatedRoleId,
        sharedCache,
        outboundPolicy,
        transportFactory,
        apiKeyAuthCache,
        basicAuthCache,
        securityCatalogCache,
        null);
  }

  @Autowired
  public SecurityAuthenticationService(
      SecurityDao securityDao,
      ObjectMapper objectMapper,
      @Value("${kkrepo.security.token-header:X-Nexus-Plus-Token}") String tokenHeader,
      @Value("${kkrepo.security.default-authenticated-role-id:nx-anonymous}") String defaultAuthenticatedRoleId,
      SharedCache sharedCache,
      OutboundRequestPolicy outboundPolicy,
      ProxiedHttpClientFactory transportFactory,
      ApiKeyAuthCache apiKeyAuthCache,
      BasicAuthCache basicAuthCache,
      SecurityCatalogCache securityCatalogCache,
      PlatformTransactionManager transactionManager) {
    this.securityDao = securityDao;
    this.objectMapper = objectMapper;
    this.tokenHeader = tokenHeader;
    this.defaultAuthenticatedRoleId = optionalText(defaultAuthenticatedRoleId);
    this.sharedCache = sharedCache;
    this.outboundPolicy = outboundPolicy;
    this.transportFactory = java.util.Objects.requireNonNull(
        transportFactory, "transportFactory");
    this.apiKeyAuthCache = apiKeyAuthCache;
    this.basicAuthCache = basicAuthCache;
    this.securityCatalogCache = securityCatalogCache;
    this.authenticationTransactions = transactionManager == null
        ? null : new TransactionTemplate(transactionManager);
  }

  public SecurityAuthenticationService(
      SecurityDao securityDao,
      ObjectMapper objectMapper,
      @Value("${kkrepo.security.token-header:X-Nexus-Plus-Token}") String tokenHeader) {
    this(
        securityDao,
        objectMapper,
        tokenHeader,
        DEFAULT_AUTHENTICATED_ROLE_ID,
        null);
  }

  SecurityAuthenticationService(
      SecurityDao securityDao,
      ObjectMapper objectMapper,
      String tokenHeader,
      String defaultAuthenticatedRoleId,
      SecurityCatalogCache securityCatalogCache) {
    this.securityDao = securityDao;
    this.objectMapper = objectMapper;
    this.tokenHeader = tokenHeader;
    this.defaultAuthenticatedRoleId = optionalText(defaultAuthenticatedRoleId);
    this.sharedCache = null;
    this.outboundPolicy = OutboundRequestPolicy.allowPrivateForTests();
    this.transportFactory = null;
    this.apiKeyAuthCache = null;
    this.basicAuthCache = null;
    this.securityCatalogCache = securityCatalogCache;
    this.authenticationTransactions = null;
  }

  @Override
  public Optional<AuthenticatedSubject> authenticate(HttpServletRequest request) {
    // Anonymous repository reads do not carry credentials or a session. Avoid opening a JDBC
    // transaction before that inexpensive fact is known; credential-bearing requests retain the
    // previous transaction boundary through the programmatic transaction below.
    if (!hasPresentedCredentials(request) && request.getSession(false) == null) {
      return Optional.empty();
    }
    return inAuthenticationTransaction(() -> authenticatePresented(request, false));
  }

  /** Reload credentials and assigned roles for operations that must observe cross-replica revocation. */
  @Override
  public Optional<AuthenticatedSubject> authenticateFresh(HttpServletRequest request) {
    if (!hasPresentedCredentials(request) && request.getSession(false) == null) {
      return Optional.empty();
    }
    return inAuthenticationTransaction(() -> authenticatePresented(request, true));
  }

  @Override
  public Optional<AuthenticatedSubject> authenticateOhpmFresh(HttpServletRequest request) {
    String token = request.getHeader("Authorization");
    if (token == null || token.isBlank()) return authenticateFresh(request);
    return inAuthenticationTransaction(() -> resolveApiKey(ApiKeyTokenCandidate.fromPresentedToken(token), true));
  }

  private Optional<AuthenticatedSubject> authenticatePresented(HttpServletRequest request, boolean fresh) {
    Optional<AuthenticatedSubject> apiKey = authenticateApiKey(request, fresh);
    if (apiKey.isPresent()) {
      return apiKey;
    }
    Optional<AuthenticatedSubject> oidc = authenticateOidc(request);
    if (oidc.isPresent()) {
      return oidc;
    }
    Optional<AuthenticatedSubject> session = authenticateSession(request);
    if (session.isPresent()) {
      return session;
    }
    boolean explicitLogin = isBasicLoginRequest(request);
    if (basicAuthSuppressed(request) && !explicitLogin) {
      return Optional.empty();
    }
    return basicCredentials(request).flatMap(credentials -> {
      // A valid CLI user token is resolved before any realm, so it never reaches an LDAP bind.
      // Like Nexus user tokens, it serves clients but never opens a UI session.
      if (!explicitLogin) {
        Optional<AuthenticatedSubject> token =
            authenticateUserToken(credentials.username(), credentials.password(), fresh);
        if (token.isPresent()) {
          return token;
        }
      }
      return fresh || explicitLogin ? authenticateBasicUncached(credentials.username(), credentials.password())
          : authenticateBasic(credentials.username(), credentials.password());
    });
  }

  private Optional<AuthenticatedSubject> authenticateUserToken(
      String userCode, String passCode, boolean fresh) {
    if (!UserTokens.matches(userCode, passCode)) {
      return Optional.empty();
    }
    String material = userCode + ":" + passCode;
    Supplier<Optional<AuthenticatedSubject>> loader = () -> securityDao
        .findApiKeyByDomainAndHash(UserTokens.DOMAIN, SecurityHashing.sha256(material))
        // The database may match other spellings (MySQL utf8mb4_unicode_ci); only the canonical one counts.
        .filter(token -> UserTokens.DOMAIN.equals(token.domain()))
        .flatMap(token -> apiKeySubject(token, false, "user-token"));
    return fresh || apiKeyAuthCache == null
        ? loader.get()
        : apiKeyAuthCache.find("user-token:" + material, loader);
  }

  private <T> T inAuthenticationTransaction(Supplier<T> callback) {
    if (authenticationTransactions == null
        || TransactionSynchronizationManager.isActualTransactionActive()) {
      return callback.get();
    }
    return authenticationTransactions.execute(ignored -> callback.get());
  }

  @Transactional
  public Optional<AuthenticatedSubject> authenticateCargo(HttpServletRequest request) {
    Optional<AuthenticatedSubject> apiKey = authenticateCargoApiKey(request);
    if (apiKey.isPresent()) {
      return apiKey;
    }
    return authenticate(request);
  }

  @Transactional
  public Optional<AuthenticatedSubject> authenticatePub(HttpServletRequest request) {
    Optional<AuthenticatedSubject> apiKey = authenticatePubApiKey(request);
    if (apiKey.isPresent()) {
      return apiKey;
    }
    return authenticate(request);
  }

  /**
   * Open VSX clients present the personal access token as a query parameter ({@code ?token=}) or
   * as a Bearer credential, depending on the CLI version. Normal kkrepo credentials remain
   * available for interactive/browser use.
   */
  @Transactional
  public Optional<AuthenticatedSubject> authenticateOpenVsx(HttpServletRequest request) {
    Optional<AuthenticatedSubject> apiKey = authenticateOpenVsxApiKey(request);
    if (apiKey.isPresent()) {
      return apiKey;
    }
    return authenticate(request);
  }

  @Transactional
  public Optional<AuthenticatedSubject> authenticateRubygems(HttpServletRequest request) {
    Optional<AuthenticatedSubject> apiKey = authenticateRubygemsApiKey(request);
    if (apiKey.isPresent()) {
      return apiKey;
    }
    return authenticate(request);
  }

  /**
   * Uses normal kkrepo credentials first, then the Ansible/Nexus token conventions. Current
   * ansible-core sends {@code Bearer}; Ansible 2.9 sends {@code Token}. Both may carry a normal
   * kkrepo API key or strict Base64(username:password). The repository filter invokes this method
   * only for Ansible Galaxy routes, so these legacy schemes do not become site-wide credentials.
   */
  @Transactional
  public Optional<AuthenticatedSubject> authenticateAnsibleGalaxy(HttpServletRequest request) {
    Optional<AuthenticatedSubject> standard = authenticate(request);
    if (standard.isPresent()) {
      return standard;
    }
    String token = ansibleGalaxyToken(request);
    if (token == null || token.length() > 4096 || token.indexOf('\r') >= 0
        || token.indexOf('\n') >= 0) {
      return Optional.empty();
    }
    Optional<AuthenticatedSubject> apiKey = apiKeyAuthCache == null
        ? resolveApiKey(ApiKeyTokenCandidate.fromPresentedToken(token))
        : apiKeyAuthCache.find("ansible:" + token,
            () -> resolveApiKey(ApiKeyTokenCandidate.fromPresentedToken(token)));
    if (apiKey.isPresent()) {
      return apiKey;
    }
    try {
      byte[] decodedBytes = Base64.getDecoder().decode(token);
      String decoded = StandardCharsets.UTF_8.newDecoder()
          .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
          .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
          .decode(java.nio.ByteBuffer.wrap(decodedBytes))
          .toString();
      int separator = decoded.indexOf(':');
      String username = separator < 0 ? "" : decoded.substring(0, separator);
      String password = separator < 0 ? "" : decoded.substring(separator + 1);
      if (separator <= 0 || username.isBlank() || password.isBlank()
          || containsControl(username) || containsControl(password)) {
        return Optional.empty();
      }
      return authenticateBasic(username, password);
    } catch (IllegalArgumentException | java.nio.charset.CharacterCodingException e) {
      return Optional.empty();
    }
  }

  private static boolean containsControl(String value) {
    return value.chars().anyMatch(ch -> ch <= 0x1f || ch == 0x7f);
  }

  /**
   * Returns whether the request explicitly presented a credential understood by repository
   * authentication. An invalid explicit credential must never silently downgrade to anonymous
   * access, even when anonymous reads are enabled for the repository.
   */
  @Override
  public boolean hasPresentedCredentials(HttpServletRequest request) {
    if (request == null) {
      return false;
    }
    String authorization = request.getHeader("Authorization");
    return (authorization != null && !authorization.isBlank())
        || headerValue(request, tokenHeader) != null
        || headerValue(request, "X-Nexus-Plus-Api-Key") != null
        || headerValue(request, "X-NuGet-ApiKey") != null;
  }

  /** Authenticates the single decoded credential segment used by Nexus Terraform repository URLs. */
  @Transactional
  public Optional<AuthenticatedSubject> authenticateTerraformUrlToken(String token) {
    if (token == null || token.isBlank()) return Optional.empty();
    Optional<AuthenticatedSubject> apiKey = apiKeyAuthCache == null
        ? resolveApiKey(ApiKeyTokenCandidate.fromPresentedToken(token))
        : apiKeyAuthCache.find("terraform:" + token,
            () -> resolveApiKey(ApiKeyTokenCandidate.fromPresentedToken(token)));
    if (apiKey.isPresent()) return apiKey;
    try {
      String decoded = new String(java.util.Base64.getDecoder().decode(token), StandardCharsets.UTF_8);
      int colon = decoded.indexOf(':');
      if (colon > 0) return basicOrUserToken(decoded.substring(0, colon), decoded.substring(colon + 1));
    } catch (IllegalArgumentException ignored) {
      // GenericToken/API-key URL tokens are not necessarily base64 Basic credentials.
    }
    return Optional.empty();
  }

  /**
   * Returns a credential from this request only when it can be replayed through the Terraform URL
   * token authentication path as the already-authenticated subject. Session and OIDC credentials
   * intentionally do not qualify because standalone archive downloads cannot replay them safely.
   */
  @Transactional
  public Optional<String> replayableTerraformUrlToken(
      HttpServletRequest request, AuthenticatedSubject authenticated) {
    if (request == null || authenticated == null) return Optional.empty();
    String apiKeyToken = authenticated.apiKeyId() == null ? null : apiKeyToken(request);
    if (apiKeyToken != null) {
      return boundedTerraformToken(apiKeyToken);
    }
    String authorization = request.getHeader("Authorization");
    if (authorization == null || !authorization.regionMatches(true, 0, "Basic ", 0, 6)) {
      return Optional.empty();
    }
    // A Basic user token replays like a password; apiKeyId must match so only that credential qualifies.
    Optional<AuthenticatedSubject> basic = basicCredentials(request).flatMap(credentials ->
        basicOrUserToken(credentials.username(), credentials.password()));
    if (basic.isEmpty()
        || !java.util.Objects.equals(basic.get().source(), authenticated.source())
        || !java.util.Objects.equals(basic.get().userId(), authenticated.userId())
        || !java.util.Objects.equals(basic.get().apiKeyId(), authenticated.apiKeyId())) {
      return Optional.empty();
    }
    return boundedTerraformToken(authorization.substring(6).trim());
  }

  /** Basic credentials as the Basic header path resolves them: user token first, then realms. */
  private Optional<AuthenticatedSubject> basicOrUserToken(String username, String password) {
    Optional<AuthenticatedSubject> token = authenticateUserToken(username, password, false);
    return token.isPresent() ? token : authenticateBasic(username, password);
  }

  private static Optional<String> boundedTerraformToken(String token) {
    if (token == null || token.isBlank() || token.length() > 4096
        || token.indexOf('\r') >= 0 || token.indexOf('\n') >= 0) {
      return Optional.empty();
    }
    return Optional.of(token);
  }

  @Transactional
  public Optional<AuthenticatedSubject> authenticateCredentials(String username, String password) {
    if (username == null || username.isBlank() || password == null) {
      return Optional.empty();
    }
    // Interactive sign-ins must capture current LDAP group membership, even with a warm Basic auth cache.
    return authenticateBasicUncached(username, password);
  }

  /**
   * Restores the subject of a stored bearer. A bearer issued from an API key or user token stops
   * working once that key is revoked, expires or is reset: the shared database must still hold the
   * secret generation the bearer was issued from, whatever a replica's node-local cache returned.
   */
  @Override
  @Transactional(readOnly = true)
  public Optional<AuthenticatedSubject> authenticateStoredSubject(
      String source, String userId, String realmId, Long apiKeyId, String apiKeyGeneration) {
    if (source == null || source.isBlank() || userId == null || userId.isBlank()) {
      return Optional.empty();
    }
    // Legacy rows without a generation are rejected; they expire within the bearer TTL anyway.
    if (apiKeyId != null && (apiKeyGeneration == null || securityDao.findApiKey(apiKeyId)
        .filter(apiKey -> source.equals(apiKey.ownerSource()) && userId.equals(apiKey.ownerUserId()))
        .filter(this::activeApiKey)
        .filter(apiKey -> apiKeyGeneration.equals(apiKeyGeneration(apiKey)))
        .isEmpty())) {
      return Optional.empty();
    }
    return securityDao.findUser(source, userId)
        .filter(this::activeUser)
        .map(user -> toSubject(user, realmId, storedExternalRoles(user), apiKeyId)
            .withApiKeyGeneration(apiKeyId == null ? null : apiKeyGeneration));
  }

  /**
   * Returns the staging session a credential subject is bound to, if any.
   *
   * <p>Used by boundaries that persist a derived credential (Docker bearer tokens) and must freeze
   * the restriction at issuance. The cached classification is authoritative; a subject written
   * before that classification existed is resolved once against the shared API-key row.
   */
  @Override
  public Optional<String> stagingSessionOf(AuthenticatedSubject subject) {
    if (subject == null || subject.apiKeyId() == null) {
      return Optional.empty();
    }
    if (subject.isStagingToken()) {
      String session = subject.stagingSession();
      return Optional.of(session == null || session.isBlank()
          ? StagingCredentialService.INVALID_SESSION : session);
    }
    if (subject.hasStagingClassification()) {
      return Optional.empty();
    }
    Optional<ApiKeyRecord> key = securityDao.findApiKey(subject.apiKeyId());
    if (key.isEmpty() || !StagingScopes.isStagingToken(key.get())) {
      return Optional.empty();
    }
    return Optional.of(StagingScopes.sessionId(key.get()).map(String::valueOf)
        .orElse(StagingCredentialService.INVALID_SESSION));
  }

  /** Changes exactly when the key's secret is reset; the stored hash itself never leaves this class. */
  private static String apiKeyGeneration(ApiKeyRecord apiKey) {
    return apiKey.apiKeyHash() == null ? null : SecurityHashing.sha256("generation:" + apiKey.apiKeyHash());
  }

  @Override
  public Optional<AuthenticatedSubject> authenticateAnonymous(HttpServletRequest request) {
    return authenticateAnonymous(request, false);
  }

  /** Source rules follow catalog refresh. Public actions still recheck account and role revocation. */
  @Override
  public Optional<AuthenticatedSubject> authenticateAnonymousFresh(HttpServletRequest request) {
    return authenticateAnonymous(request, true);
  }

  private Optional<AuthenticatedSubject> authenticateAnonymous(HttpServletRequest request, boolean fresh) {
    var catalog = securityCatalogCache == null ? null : securityCatalogCache.current().orElse(null);
    SecurityAnonymousConfigRecord config = catalog == null ? null : catalog.anonymousConfig();
    // A sibling can enable anonymous access before our next refresh. Fresh operations must
    // read the enabled account together with its source restrictions in that case.
    if (fresh && (config == null || !config.enabled())) {
      return inAuthenticationTransaction(() -> authenticateAnonymousFromDatabase(request));
    }
    if (catalog == null) return authenticateAnonymousFromDatabase(request);
    if (config == null || !config.enabled() || !catalog.anonymousSources().allows(request)) {
      return Optional.empty();
    }
    String realmName = defaultString(config.realmName(), DEFAULT_ANONYMOUS_REALM_NAME);
    String userId = defaultString(config.userId(), DEFAULT_ANONYMOUS_USER_ID);
    if (fresh) {
      return inAuthenticationTransaction(() -> securityDao.findUserForAnonymousAccount(DEFAULT_SOURCE, userId, config)
          .filter(this::activeUser)
          .map(user -> toSubject(user, realmName, null, null, false)));
    }
    SecurityUserRecord user = catalog.anonymousUser();
    if (user == null || !userId.equals(user.userId()) || !activeUser(user)) {
      return Optional.empty();
    }
    return Optional.of(toSubject(
        user,
        realmName,
        null,
        null,
        false,
        catalog.userRoleIds(DEFAULT_SOURCE, userId)));
  }

  private Optional<AuthenticatedSubject> authenticateAnonymousFromDatabase(HttpServletRequest request) {
    return securityDao.findAnonymousConfig()
        .filter(SecurityAnonymousConfigRecord::enabled)
        .filter(config -> AnonymousSources.compile(config).allows(request))
        .flatMap(config -> {
          String realmName = defaultString(config.realmName(), DEFAULT_ANONYMOUS_REALM_NAME);
          String userId = defaultString(config.userId(), DEFAULT_ANONYMOUS_USER_ID);
          return securityDao.findUser(DEFAULT_SOURCE, userId)
              .filter(this::activeUser)
              .map(user -> toSubject(user, realmName, null, null, false));
        });
  }

  @Transactional(readOnly = true)
  public Optional<SecurityRealmRecord> activeOidcRealm() {
    return activeRealms().stream()
        .filter(realm -> isRealm(realm, "oidc"))
        .findFirst();
  }

  @Transactional(readOnly = true)
  public Optional<SecurityRealmRecord> activeLdapRealm() {
    return activeRealms().stream()
        .filter(realm -> isRealm(realm, "ldap"))
        .findFirst();
  }

  @Transactional
  public Optional<AuthenticatedSubject> authenticateOidcToken(String token) {
    if (token == null || token.split("\\.", -1).length != 3) {
      return Optional.empty();
    }
    for (SecurityRealmRecord realm : activeRealms()) {
      if (!isRealm(realm, "oidc")) {
        continue;
      }
      Optional<OidcProfile> profile = validateOidcToken(realm, token);
      if (profile.isPresent()) {
        return Optional.of(oidcSubject(realm, profile.get()));
      }
    }
    return Optional.empty();
  }

  public void storeSessionSubject(HttpServletRequest request, AuthenticatedSubject subject) {
    // Sessions do not keep apiKeyId, so a key-backed session would outlive the key's revocation.
    if (subject.apiKeyId() != null) {
      throw new IllegalArgumentException("API keys and user tokens cannot open a session");
    }
    HttpSession session = request.getSession(true);
    session.removeAttribute(BASIC_AUTH_SUPPRESSED_ATTRIBUTE);
    session.setAttribute(FindByIndexNameSessionRepository.PRINCIPAL_NAME_INDEX_NAME, principalName(subject));
    session.setAttribute(AuthenticatedSubject.SESSION_ATTRIBUTE, newSessionSubject(subject));
  }

  public void clearSessionSubject(HttpServletRequest request) {
    HttpSession session = request.getSession(false);
    if (session != null) {
      session.invalidate();
    }
    request.getSession(true).setAttribute(BASIC_AUTH_SUPPRESSED_ATTRIBUTE, Boolean.TRUE);
  }

  private boolean basicAuthSuppressed(HttpServletRequest request) {
    HttpSession session = request.getSession(false);
    return session != null && Boolean.TRUE.equals(session.getAttribute(BASIC_AUTH_SUPPRESSED_ATTRIBUTE));
  }

  private boolean isBasicLoginRequest(HttpServletRequest request) {
    return "/internal/security/basic/login".equals(SecurityRequestPath.matchingPath(request));
  }

  private Optional<AuthenticatedSubject> authenticateApiKey(HttpServletRequest request, boolean fresh) {
    String token = apiKeyToken(request);
    if (token == null) {
      return Optional.empty();
    }
    Optional<AuthenticatedSubject> subject = fresh || apiKeyAuthCache == null
        ? resolveApiKey(ApiKeyTokenCandidate.fromPresentedToken(token))
        : apiKeyAuthCache.find("header:" + token,
            () -> resolveApiKey(ApiKeyTokenCandidate.fromPresentedToken(token)));
    if (subject.isPresent() && subject.get().isStagingToken()) {
      subject = revalidateStagingCredential(token, subject.get());
    }
    return rejectStagingTokenOutsideRepositoryContent(request, subject);
  }

  /**
   * A staging credential is a short-lived capability. Even when the auth cache still holds its
   * subject, the shared {@code api_key} row is authoritative: a cancel, close or rotation on
   * another replica deletes that row, and losing it must never widen the cached subject into an
   * ordinary credential of the same owner.
   */
  private Optional<AuthenticatedSubject> revalidateStagingCredential(
      String presentedToken, AuthenticatedSubject subject) {
    Optional<ApiKeyRecord> key = subject.apiKeyId() == null
        ? Optional.empty()
        : securityDao.findApiKey(subject.apiKeyId());
    if (key.isEmpty() || !StagingScopes.isStagingToken(key.get())) {
      if (apiKeyAuthCache != null) {
        apiKeyAuthCache.evict("header:" + presentedToken);
      }
      return Optional.empty();
    }
    return Optional.of(classifyApiKey(subject, key.get()));
  }

  /**
   * A {@code StagingToken} only authorizes repository content. Its session scope is interpreted by
   * the staging resolver, never by the management API, so a staging credential must not be able to
   * create an ordinary API key (or change users, roles, settings, ...) through a management path.
   *
   * <p>The credential class is carried by the cached subject ({@link
   * AuthenticatedSubject#stagingToken()}), so a cache hit keeps the restriction even after the
   * shared {@code api_key} row has been deleted by a cancel or rotation on another replica. Cached
   * subjects written before that field existed are classified from the shared row; a subject that
   * references a missing key fails closed instead of falling back to its owner's ordinary rights.
   */
  private Optional<AuthenticatedSubject> rejectStagingTokenOutsideRepositoryContent(
      HttpServletRequest request, Optional<AuthenticatedSubject> subject) {
    if (subject.isEmpty() || subject.get().apiKeyId() == null) {
      return subject;
    }
    if (isRepositoryContentPath(request)) {
      return subject;
    }
    if (subject.get().isStagingToken()) {
      return Optional.empty();
    }
    if (subject.get().hasStagingClassification()) {
      return subject;
    }
    // Legacy cache entry: the domain was not stored with the subject, re-read it.
    Optional<ApiKeyRecord> key = securityDao.findApiKey(subject.get().apiKeyId());
    if (key.isEmpty() || StagingCredentialService.DOMAIN.equals(key.get().domain())) {
      return Optional.empty();
    }
    return subject.map(AuthenticatedSubject::asOrdinaryApiKey);
  }

  private static boolean isRepositoryContentPath(HttpServletRequest request) {
    String path = SecurityRequestPath.matchingPath(request);
    if (path.startsWith(RepositoryUrlPrefix.path(request))
        || path.startsWith(DOCKER_API_PREFIX)) {
      return true;
    }
    // Docker clients authenticate once against the token endpoint before pushing content to /v2/.
    return DOCKER_TOKEN_PATH.equals(path);
  }

  private Optional<AuthenticatedSubject> authenticateCargoApiKey(HttpServletRequest request) {
    for (String token : cargoApiKeyTokens(request)) {
      Optional<AuthenticatedSubject> resolved = apiKeyAuthCache == null
          ? resolveApiKey(ApiKeyTokenCandidate.fromPresentedCargoToken(token))
          : apiKeyAuthCache.find("cargo:" + token,
              () -> resolveApiKey(ApiKeyTokenCandidate.fromPresentedCargoToken(token)));
      if (resolved.isPresent()) {
        return resolved;
      }
    }
    return Optional.empty();
  }

  private Optional<AuthenticatedSubject> authenticatePubApiKey(HttpServletRequest request) {
    String token = bearerToken(request);
    if (token == null) {
      return Optional.empty();
    }
    return apiKeyAuthCache == null
        ? resolveApiKey(ApiKeyTokenCandidate.fromPresentedPubToken(token))
        : apiKeyAuthCache.find("pub:" + token,
            () -> resolveApiKey(ApiKeyTokenCandidate.fromPresentedPubToken(token)));
  }

  private Optional<AuthenticatedSubject> authenticateOpenVsxApiKey(HttpServletRequest request) {
    String token = request.getParameter("token");
    if (token == null || token.isBlank()) {
      token = bearerToken(request);
    }
    if (token == null || token.isBlank()) {
      String apiKey = request.getHeader("X-API-Key");
      token = apiKey == null || apiKey.isBlank() ? null : apiKey;
    }
    if (token == null || token.isBlank() || token.length() > 4096
        || token.indexOf('\r') >= 0 || token.indexOf('\n') >= 0) {
      return Optional.empty();
    }
    String presented = token;
    return apiKeyAuthCache == null
        ? resolveApiKey(ApiKeyTokenCandidate.fromPresentedOpenVsxToken(presented))
        : apiKeyAuthCache.find("openvsx:" + presented,
            () -> resolveApiKey(ApiKeyTokenCandidate.fromPresentedOpenVsxToken(presented)));
  }

  private Optional<AuthenticatedSubject> authenticateRubygemsApiKey(HttpServletRequest request) {
    String authorization = request.getHeader("Authorization");
    if (authorization == null || authorization.isBlank()
        || authorization.regionMatches(true, 0, "Basic ", 0, 6)
        || authorization.regionMatches(true, 0, "Bearer ", 0, 7)) {
      return Optional.empty();
    }
    String token = authorization.trim();
    return apiKeyAuthCache == null
        ? resolveApiKey(ApiKeyTokenCandidate.fromPresentedRubygemsToken(token))
        : apiKeyAuthCache.find("rubygems:" + token,
            () -> resolveApiKey(ApiKeyTokenCandidate.fromPresentedRubygemsToken(token)));
  }

  private Optional<AuthenticatedSubject> resolveApiKey(List<ApiKeyTokenCandidate> candidates) {
    return resolveApiKey(candidates, false);
  }

  private Optional<AuthenticatedSubject> resolveApiKey(List<ApiKeyTokenCandidate> candidates, boolean ohpm) {
    return findApiKey(candidates)
        // User tokens are Basic credentials only, never bearer or header API keys.
        .filter(apiKey -> !UserTokens.isUserTokenDomain(apiKey.domain()))
        .flatMap(apiKey -> apiKeySubject(apiKey, ohpm, "api-key"));
  }

  private Optional<AuthenticatedSubject> apiKeySubject(ApiKeyRecord apiKey, boolean ohpm, String realmId) {
    if (OhpmLoginTokenPolicy.DOMAIN.equalsIgnoreCase(apiKey.domain())) {
      if (!ohpm || ohpmLoginTokens == null || !ohpmLoginTokens.valid(apiKey)) return Optional.empty();
    } else if (!activeApiKey(apiKey)) return Optional.empty();
    Optional<SecurityUserRecord> owner = securityDao.findUser(apiKey.ownerSource(), apiKey.ownerUserId())
        .filter(this::activeUser);
    if (owner.isEmpty()) {
      securityDao.deleteApiKeysForOwner(apiKey.ownerSource(), apiKey.ownerUserId());
      return Optional.empty();
    }
    securityDao.markApiKeyUsed(apiKey.id(), LocalDateTime.now());
    return Optional.of(classifyApiKey(
        toSubject(owner.get(), realmId, storedExternalRoles(owner.get()), apiKey.id())
            .withApiKeyGeneration(apiKeyGeneration(apiKey)),
        apiKey));
  }

  /**
   * Records the credential class on the subject before it can be cached. A staging token keeps the
   * session id it is scoped to; an unreadable scope is bound to {@value
   * StagingCredentialService#INVALID_SESSION} so it fails closed instead of becoming live.
   */
  private static AuthenticatedSubject classifyApiKey(
      AuthenticatedSubject subject, ApiKeyRecord apiKey) {
    if (!StagingScopes.isStagingToken(apiKey)) {
      return subject.asOrdinaryApiKey();
    }
    return subject.withStagingSession(
        StagingScopes.sessionId(apiKey).map(String::valueOf)
            .orElse(StagingCredentialService.INVALID_SESSION));
  }

  /**
   * The external group names the OIDC/LDAP realm verified at the user's last sign-in (attributes.groups,
   * shared by every replica), resolved through that provider's current role mappings and same-name
   * setting, so API keys and stored bearer tokens follow mapping changes like a browser session.
   * Raw IdP claims are deliberately ignored. Users who last signed in before the provider was recorded
   * are resolved through the only enabled provider of their source, if exactly one exists.
   */
  private Set<String> storedExternalRoles(SecurityUserRecord user) {
    if (DEFAULT_SOURCE.equals(user.source()) || user.attributes() == null
        || !(user.attributes().get("groups") instanceof Collection<?> groups)) {
      return null;
    }
    Set<String> names = new LinkedHashSet<>(ExternalRoleMappings.names(groups));
    Optional<SecurityRealmRecord> realm;
    if (user.attributes().get(ExternalRoleMappings.USER_REALM) instanceof String realmId) {
      realm = externalRealm(realmId, user.source());
    } else {
      // LDAP and OIDC may share a source: only an unambiguous provider may judge these names.
      // Otherwise no external roles apply until the next sign-in records the provider.
      List<SecurityRealmRecord> candidates = ExternalRoleMappings.REALMS.stream()
          .flatMap(realmId -> externalRealm(realmId, user.source()).stream())
          .toList();
      realm = candidates.size() == 1 ? Optional.of(candidates.get(0)) : Optional.empty();
    }
    return realm.map(provider -> ExternalRoleMappings.resolve(provider, names)).orElse(Set.of());
  }

  private Optional<ApiKeyRecord> findApiKey(List<ApiKeyTokenCandidate> candidates) {
    for (ApiKeyTokenCandidate candidate : candidates) {
      String hash = SecurityHashing.sha256(candidate.tokenMaterial());
      Optional<ApiKeyRecord> match = candidate.domainScoped()
          ? securityDao.findApiKeyByDomainAndHash(candidate.domain(), hash)
          : securityDao.findApiKeyByHash(hash);
      if (match.isPresent()) {
        return match;
      }
    }
    return Optional.empty();
  }

  private Optional<AuthenticatedSubject> authenticateOidc(HttpServletRequest request) {
    String token = bearerToken(request);
    return authenticateOidcToken(token);
  }

  private Optional<AuthenticatedSubject> authenticateSession(HttpServletRequest request) {
    HttpSession session = request.getSession(false);
    if (session == null) {
      return Optional.empty();
    }
    Object value = session.getAttribute(AuthenticatedSubject.SESSION_ATTRIBUTE);
    SessionSubject subject = sessionSubject(value);
    if (subject == null || subject.source() == null || subject.userId() == null || subject.userId().isBlank()) {
      return Optional.empty();
    }
    Optional<SecurityUserRecord> user = securityDao.findUser(subject.source(), subject.userId())
        .filter(this::activeUser);
    if (user.isEmpty()) {
      session.removeAttribute(FindByIndexNameSessionRepository.PRINCIPAL_NAME_INDEX_NAME);
      session.removeAttribute(AuthenticatedSubject.SESSION_ATTRIBUTE);
      return Optional.empty();
    }
    if (subject.realmId() != null && ExternalRoleMappings.REALMS.contains(subject.realmId())) {
      // Session names are the verified claims. Resolve permissions against the current provider config.
      return externalRealm(subject.realmId(), subject.source()).map(realm -> {
        Set<String> names = subject.externalRoleIds() == null ? Set.of() : subject.externalRoleIds();
        if (subject.rawExternalRoleNames()) {
          return toExternalSubject(user.get(), realm, names);
        }
        Set<String> legacyRoles = ExternalRoleMappings.legacyMatching(realm) ? names : Set.of();
        return toSubject(user.get(), realm.realmId(), legacyRoles, null);
      });
    }
    Set<String> roleIds = new LinkedHashSet<>();
    if (subject.externalRoleIds() != null) {
      roleIds.addAll(subject.externalRoleIds());
    }
    roleIds.addAll(securityDao.listUserRoleIds(user.get().id()));
    addDefaultAuthenticatedRole(roleIds);
    PermissionSubject permissionSubject = new PermissionSubject(
        user.get().source(),
        user.get().userId(),
        roleIds,
        null);
    return Optional.of(new AuthenticatedSubject(
        user.get().source(),
        user.get().userId(),
        subject.realmId(),
        null,
        permissionSubject));
  }

  private SessionSubject sessionSubject(Object value) {
    if (value instanceof SessionSubject subject) {
      return subject;
    }
    if (value instanceof AuthenticatedSubject legacy) {
      return SessionSubject.from(legacy);
    }
    return null;
  }

  private SessionSubject newSessionSubject(AuthenticatedSubject subject) {
    if (subject.externalRoleNames() != null) {
      return new SessionSubject(subject.source(), subject.userId(), subject.realmId(),
          new LinkedHashSet<>(subject.externalRoleNames()), true);
    }
    Set<String> externalRoleIds = new LinkedHashSet<>();
    if (subject.permissionSubject() != null && subject.permissionSubject().groupIds() != null) {
      externalRoleIds.addAll(subject.permissionSubject().groupIds());
    }
    if (subject.source() != null && subject.userId() != null && !subject.userId().isBlank()) {
      externalRoleIds.removeAll(securityDao.listUserRoleIds(subject.source(), subject.userId()));
    }
    if (defaultAuthenticatedRoleId != null) {
      externalRoleIds.remove(defaultAuthenticatedRoleId);
    }
    return new SessionSubject(subject.source(), subject.userId(), subject.realmId(), externalRoleIds, false);
  }

  private String principalName(AuthenticatedSubject subject) {
    return defaultString(subject.source(), DEFAULT_SOURCE) + "/" + subject.userId();
  }

  record SessionSubject(
      String source,
      String userId,
      String realmId,
      Set<String> externalRoleIds,
      boolean rawExternalRoleNames) implements Serializable {
    SessionSubject(String source, String userId, String realmId, Set<String> externalRoleIds) {
      this(source, userId, realmId, externalRoleIds, false);
    }

    static SessionSubject from(AuthenticatedSubject subject) {
      Set<String> externalRoleIds = Set.of();
      if (subject.permissionSubject() != null && subject.permissionSubject().groupIds() != null) {
        externalRoleIds = new LinkedHashSet<>(subject.permissionSubject().groupIds());
      }
      return new SessionSubject(subject.source(), subject.userId(), subject.realmId(), externalRoleIds, false);
    }
  }

  private AuthenticatedSubject oidcSubject(SecurityRealmRecord realm, OidcProfile profile) {
    String source = sourceForRealm(realm);
    SecurityUserRecord user = upsertExternalUser(
        source,
        profile.userId(),
        profile.firstName(),
        profile.lastName(),
        profile.email(),
        profile.externalId(),
        Map.of("claims", profile.claims(), "groups", profile.roles(),
            ExternalRoleMappings.USER_REALM, realm.realmId()));
    return toExternalSubject(user, realm, profile.roles());
  }

  private Optional<AuthenticatedSubject> authenticateBasic(String username, String password) {
    if (basicAuthCache == null) {
      return authenticateBasicUncached(username, password);
    }
    return basicAuthCache.find(username, password, () -> authenticateBasicUncached(username, password))
        .flatMap(subject -> {
          if (subject.externalRoleNames() == null) {
            // A cached LDAP subject from before role mapping support has no verified group names.
            return "ldap".equals(subject.realmId()) ? authenticateBasicUncached(username, password)
                : Optional.of(subject);
          }
          return externalRealm(subject.realmId(), subject.source()).flatMap(realm ->
              securityDao.findUser(subject.source(), subject.userId()).filter(this::activeUser)
                  .map(user -> toExternalSubject(user, realm, subject.externalRoleNames())));
        });
  }

  private Optional<AuthenticatedSubject> authenticateBasicUncached(String username, String password) {
    LoginName login = LoginName.parse(username);
    if (DEFAULT_ANONYMOUS_USER_ID.equals(login.userId())) {
      return Optional.empty();
    }
    for (SecurityRealmRecord realm : activeRealms()) {
      if (login.source() != null && !login.source().equals(sourceForRealm(realm))) {
        continue;
      }
      Optional<AuthenticatedSubject> authenticated = Optional.empty();
      if (isRealm(realm, "local")) {
        authenticated = authenticateLocal(realm, login, password);
      } else if (isRealm(realm, "ldap")) {
        authenticated = authenticateLdap(realm, login, password);
      }
      if (authenticated.isPresent()) {
        return authenticated;
      }
      if (login.source() != null && (isRealm(realm, "local") || isRealm(realm, "ldap"))) {
        return Optional.empty();
      }
    }
    return Optional.empty();
  }

  private Optional<AuthenticatedSubject> authenticateLocal(
      SecurityRealmRecord realm,
      LoginName login,
      String password) {
    String source = sourceForRealm(realm);
    Optional<SecurityUserRecord> user = securityDao.findUser(source, login.userId()).filter(this::activeUser);
    if (user.isPresent() && SecurityHashing.verifyPassword(user.get().passwordHash(), password)) {
      if (SecurityHashing.needsRehash(user.get().passwordHash())) {
        securityDao.updatePasswordHash(source, login.userId(), SecurityHashing.hashPassword(password));
      }
      return Optional.of(toSubject(user.get(), realm.realmId(), null, null));
    }
    return Optional.empty();
  }

  private Optional<AuthenticatedSubject> authenticateLdap(
      SecurityRealmRecord realm,
      LoginName login,
      String password) {
    if (password == null || password.isBlank()) {
      return Optional.empty();
    }
    Map<String, Object> config = attributes(realm);
    String source = sourceForRealm(realm);
    String url = required(config, "url", "providerUrl");
    int timeoutMs = intConfig(config, 5000, "timeoutMs", "connectTimeoutMs");
    InitialLdapContext lookupContext = null;
    InitialLdapContext userContext = null;
    try {
      if (usesLdapsTrust(url)) {
        LdapsSocketFactory.use(ldapsSocketFactory());
      }
      lookupContext = lookupContext(url, config, timeoutMs);
      LdapProfile profile = resolveLdapProfile(lookupContext, config, login.userId());
      userContext = ldapContext(url, profile.dn(), password, timeoutMs);
      Set<String> externalRoles = ldapGroupRoles(lookupContext, config, login.userId(), profile.dn());
      SecurityUserRecord user = upsertExternalUser(
          source,
          login.userId(),
          profile.firstName(),
          profile.lastName(),
          profile.email(),
          profile.externalId(),
          Map.of("dn", profile.dn(), "groups", externalRoles,
              ExternalRoleMappings.USER_REALM, realm.realmId()));
      return Optional.of(toExternalSubject(user, realm, externalRoles));
    } catch (AuthenticationException e) {
      return Optional.empty();
    } catch (NamingException e) {
      throw new SecurityValidationException("LDAP authentication failed for realm " + realm.realmId() + ": " + e.getMessage(), e);
    } finally {
      closeQuietly(userContext);
      closeQuietly(lookupContext);
      LdapsSocketFactory.clear();
    }
  }

  private SocketFactory ldapsSocketFactory() {
    SocketFactory factory = ldapsSocketFactory;
    if (factory == null) {
      try {
        factory = LdapsSocketFactory.create(ldapsTrust);
      } catch (GeneralSecurityException | IOException e) {
        throw new SecurityValidationException("Cannot load the javax.net.ssl.keyStore client certificate for LDAPS", e);
      }
      ldapsSocketFactory = factory;
    }
    return factory;
  }

  private boolean usesLdapsTrust(String url) {
    return ldapsTrust != null && isLdapsOnly(url);
  }

  private LdapProfile resolveLdapProfile(
      InitialLdapContext context,
      Map<String, Object> config,
      String userId) throws NamingException {
    String template = stringConfig(config, "userDnTemplate", "userDnPattern");
    if (template != null) {
      return new LdapProfile(template.replace("{0}", userId).replace("{username}", userId), userId, null, null, null, userId);
    }
    String searchBase = required(config, "userSearchBase", "searchBase");
    String searchFilter = defaultString(
        stringConfig(config, "userSearchFilter", "searchFilter"),
        "(uid={0})").replace("{0}", escapeLdapFilter(userId)).replace("{username}", escapeLdapFilter(userId));
    SearchControls controls = new SearchControls();
    controls.setSearchScope(SearchControls.SUBTREE_SCOPE);
    String firstNameAttribute = attributeName(config, "givenName", "firstNameAttribute", "givenNameAttribute");
    String lastNameAttribute = attributeName(config, "sn", "lastNameAttribute", "snAttribute");
    String emailAttribute = attributeName(config, "mail", "emailAttribute", "mailAttribute");
    String externalIdAttribute = attributeName(config, "uid", "externalIdAttribute", "uidAttribute");
    controls.setReturningAttributes(new String[] {
        firstNameAttribute,
        lastNameAttribute,
        emailAttribute,
        externalIdAttribute
    });
    NamingEnumeration<SearchResult> results = context.search(searchBase, searchFilter, controls);
    try {
      if (!results.hasMore()) {
        throw new AuthenticationException("LDAP user not found: " + userId);
      }
      SearchResult result = results.next();
      Attributes attrs = result.getAttributes();
      return new LdapProfile(
          result.getNameInNamespace(),
          userId,
          attribute(attrs, firstNameAttribute),
          attribute(attrs, lastNameAttribute),
          attribute(attrs, emailAttribute),
          defaultString(attribute(attrs, externalIdAttribute), userId));
    } finally {
      results.close();
    }
  }

  private Set<String> ldapGroupRoles(
      InitialLdapContext context,
      Map<String, Object> config,
      String userId,
      String userDn) throws NamingException {
    String groupBase = stringConfig(config, "groupSearchBase");
    if (groupBase == null) {
      return Set.of();
    }
    String groupFilter = defaultString(stringConfig(config, "groupSearchFilter"), "(member={1})")
        .replace("{0}", escapeLdapFilter(userId))
        .replace("{username}", escapeLdapFilter(userId))
        .replace("{1}", escapeLdapFilter(userDn))
        .replace("{userDn}", escapeLdapFilter(userDn));
    String groupNameAttribute = defaultString(stringConfig(config, "groupNameAttribute"), "cn");
    SearchControls controls = new SearchControls();
    controls.setSearchScope(SearchControls.SUBTREE_SCOPE);
    controls.setReturningAttributes(new String[] {groupNameAttribute});
    NamingEnumeration<SearchResult> results = context.search(groupBase, groupFilter, controls);
    try {
      Set<String> roles = new LinkedHashSet<>();
      while (results.hasMore()) {
        SearchResult result = results.next();
        Attribute attribute = result.getAttributes().get(groupNameAttribute);
        if (attribute == null) {
          continue;
        }
        for (int i = 0; i < attribute.size(); i++) {
          Object value = attribute.get(i);
          if (value != null && !String.valueOf(value).isBlank()) {
            roles.add(String.valueOf(value).trim());
          }
        }
      }
      return roles;
    } finally {
      results.close();
    }
  }

  private InitialLdapContext lookupContext(
      String url,
      Map<String, Object> config,
      int timeoutMs) throws NamingException {
    String managerDn = stringConfig(config, "managerDn", "systemUsername", "bindDn");
    String managerPassword = stringConfig(config, "managerPassword", "systemPassword", "bindPassword");
    return ldapContext(url, managerDn, managerPassword, timeoutMs);
  }

  private InitialLdapContext ldapContext(
      String url,
      String principal,
      String credential,
      int timeoutMs) throws NamingException {
    Hashtable<String, String> env = new Hashtable<>();
    env.put(Context.INITIAL_CONTEXT_FACTORY, "com.sun.jndi.ldap.LdapCtxFactory");
    env.put(Context.PROVIDER_URL, url);
    env.put("com.sun.jndi.ldap.connect.timeout", String.valueOf(timeoutMs));
    env.put("com.sun.jndi.ldap.read.timeout", String.valueOf(timeoutMs));
    if (usesLdapsTrust(url)) {
      env.put("java.naming.ldap.factory.socket", LdapsSocketFactory.class.getName());
    }
    if (principal == null || principal.isBlank()) {
      env.put(Context.SECURITY_AUTHENTICATION, "none");
    } else {
      env.put(Context.SECURITY_AUTHENTICATION, "simple");
      env.put(Context.SECURITY_PRINCIPAL, principal);
      env.put(Context.SECURITY_CREDENTIALS, credential == null ? "" : credential);
    }
    return new InitialLdapContext(env, null);
  }

  private static boolean isLdapsOnly(String url) {
    return java.util.Arrays.stream(url.trim().split("\\s+"))
        .allMatch(value -> value.regionMatches(true, 0, "ldaps://", 0, 8));
  }

  private Optional<OidcProfile> validateOidcToken(SecurityRealmRecord realm, String token) {
    String alg = null;
    String kid = null;
    try {
      String[] parts = token.split("\\.", -1);
      Map<String, Object> header = readJwtJson(parts[0]);
      Map<String, Object> claims = readJwtJson(parts[1]);
      alg = asString(header.get("alg"));
      kid = asString(header.get("kid"));
      if (alg == null || "none".equalsIgnoreCase(alg)) {
        log.debug(
            "OIDC token validation rejected: realm={} alg={} kid={} reason=missing or unsigned algorithm",
            realm.realmId(), oidcLogValue(alg), oidcLogValue(kid));
        return Optional.empty();
      }
      Map<String, Object> config = attributes(realm);
      PublicKey key = oidcSigningKey(config, kid, alg);
      if (!verifyJwt(parts, alg, key)) {
        log.debug(
            "OIDC token validation rejected: realm={} alg={} kid={} reason=signature verification failed",
            realm.realmId(), oidcLogValue(alg), oidcLogValue(kid));
        return Optional.empty();
      }
      if (!validClaims(config, claims)) {
        log.debug(
            "OIDC token validation rejected: realm={} alg={} kid={} reason=claims validation failed",
            realm.realmId(), oidcLogValue(alg), oidcLogValue(kid));
        return Optional.empty();
      }
      String userId = claimString(claims, defaultString(stringConfig(config, "userIdClaim", "usernameClaim"), "preferred_username"));
      if (userId == null) {
        userId = claimString(claims, "sub");
      }
      if (userId == null) {
        log.debug(
            "OIDC token validation rejected: realm={} alg={} kid={} reason=user identifier claim is missing",
            realm.realmId(), oidcLogValue(alg), oidcLogValue(kid));
        return Optional.empty();
      }
      Set<String> roles = new LinkedHashSet<>();
      roles.addAll(claimStrings(claims.get(defaultString(stringConfig(config, "groupsClaim"), "groups"))));
      roles.addAll(claimStrings(claims.get(defaultString(stringConfig(config, "rolesClaim"), "roles"))));
      Object realmAccess = claims.get("realm_access");
      if (realmAccess instanceof Map<?, ?> realmAccessMap) {
        roles.addAll(claimStrings(realmAccessMap.get("roles")));
      }
      return Optional.of(new OidcProfile(
          userId,
          claimString(claims, defaultString(stringConfig(config, "firstNameClaim"), "given_name")),
          claimString(claims, defaultString(stringConfig(config, "lastNameClaim"), "family_name")),
          claimString(claims, defaultString(stringConfig(config, "emailClaim"), "email")),
          claimString(claims, "sub"),
          roles,
          claims));
    } catch (SecurityValidationException e) {
      log.debug(
          "OIDC token validation rejected: realm={} alg={} kid={} reason={}",
          realm.realmId(), oidcLogValue(alg), oidcLogValue(kid), oidcLogValue(e.getMessage()));
      return Optional.empty();
    } catch (Exception e) {
      log.debug(
          "OIDC token validation failed: realm={} alg={} kid={} cause={} reason={}",
          realm.realmId(),
          oidcLogValue(alg),
          oidcLogValue(kid),
          e.getClass().getSimpleName(),
          oidcLogValue(e.getMessage()));
      return Optional.empty();
    }
  }

  private Map<String, Object> readJwtJson(String base64Url) throws java.io.IOException {
    byte[] decoded = Base64.getUrlDecoder().decode(base64Url);
    return objectMapper.readValue(decoded, JSON_MAP);
  }

  private boolean verifyJwt(String[] parts, String alg, PublicKey key) throws Exception {
    byte[] signature = Base64.getUrlDecoder().decode(parts[2]);
    if ("ES256".equals(alg) && signature.length != 64) {
      return false;
    }
    Signature verifier = Signature.getInstance(signatureAlgorithm(alg));
    verifier.initVerify(key);
    verifier.update((parts[0] + "." + parts[1]).getBytes(StandardCharsets.US_ASCII));
    return verifier.verify(signature);
  }

  private String signatureAlgorithm(String alg) {
    return switch (alg) {
      case "RS256" -> "SHA256withRSA";
      case "RS384" -> "SHA384withRSA";
      case "RS512" -> "SHA512withRSA";
      case "ES256" -> "SHA256withECDSAinP1363Format";
      default -> throw new SecurityValidationException("Unsupported OIDC JWT alg: " + alg);
    };
  }

  @SuppressWarnings("unchecked")
  private PublicKey oidcSigningKey(Map<String, Object> config, String kid, String alg) throws Exception {
    String expectedKeyType = expectedJwkKeyType(alg);
    String expectedCurve = expectedJwkCurve(alg);
    String jwksUri = required(config, "jwksUri", "jwks_url", "jwkSetUri");
    long cacheSeconds = intConfig(config, 300, "jwksCacheSeconds");
    Map<String, Object> jwks = sharedCache == null
        ? null
        : sharedCache.getJson(JWKS_CACHE_NAMESPACE, jwksUri, JSON_MAP).orElse(null);
    if (jwks == null) {
      OutboundRequestPolicy.ResolvedHttpTarget target =
          outboundPolicy.resolveHttpTarget(jwksUri, "OIDC JWKS");
      try (ProxiedResponse response = transportFactory.execute(
          "security:oidc-jwks",
          null,
          "GET",
          target,
          Map.of(),
          OIDC_HTTP_TIMEOUT_MILLIS)) {
        if (response.status() < 200 || response.status() >= 300) {
          throw new SecurityValidationException("JWKS endpoint returned " + response.status());
        }
        jwks = objectMapper.readValue(response.body(), JSON_MAP);
      }
      if (sharedCache != null) {
        sharedCache.putJson(JWKS_CACHE_NAMESPACE, jwksUri, jwks, java.time.Duration.ofSeconds(cacheSeconds));
      }
    }
    Object keysValue = jwks.get("keys");
    if (!(keysValue instanceof Collection<?> keys)) {
      throw new SecurityValidationException("JWKS does not contain keys");
    }
    for (Object value : keys) {
      if (!(value instanceof Map<?, ?> rawKey)) {
        continue;
      }
      Map<String, Object> key = (Map<String, Object>) rawKey;
      if (!expectedKeyType.equals(asString(key.get("kty")))) {
        continue;
      }
      String keyId = asString(key.get("kid"));
      if (kid != null && !kid.equals(keyId)) {
        continue;
      }
      String keyAlgorithm = asString(key.get("alg"));
      if (keyAlgorithm != null && !alg.equals(keyAlgorithm)) {
        continue;
      }
      String use = asString(key.get("use"));
      if (use != null && !"sig".equals(use)) {
        continue;
      }
      if (expectedCurve != null && !expectedCurve.equals(asString(key.get("crv")))) {
        continue;
      }
      try {
        return "RSA".equals(expectedKeyType)
            ? rsaPublicKey(key)
            : ecPublicKey(key, alg);
      } catch (Exception e) {
        throw new SecurityValidationException(
            "OIDC signing key is invalid for kid: " + kid, e);
      }
    }
    throw new SecurityValidationException(
        "OIDC signing key not found for kid " + kid + " and alg " + alg);
  }

  private PublicKey rsaPublicKey(Map<String, Object> key) throws Exception {
    BigInteger modulus = unsignedJwkInteger(key, "n");
    BigInteger exponent = unsignedJwkInteger(key, "e");
    return KeyFactory.getInstance("RSA").generatePublic(new RSAPublicKeySpec(modulus, exponent));
  }

  private PublicKey ecPublicKey(Map<String, Object> key, String alg) throws Exception {
    AlgorithmParameters parameters = AlgorithmParameters.getInstance("EC");
    parameters.init(new ECGenParameterSpec(jcaCurveName(alg)));
    ECParameterSpec curve = parameters.getParameterSpec(ECParameterSpec.class);
    ECPoint point = new ECPoint(unsignedJwkInteger(key, "x"), unsignedJwkInteger(key, "y"));
    return KeyFactory.getInstance("EC").generatePublic(new ECPublicKeySpec(point, curve));
  }

  private BigInteger unsignedJwkInteger(Map<String, Object> key, String name) {
    String encoded = asString(key.get(name));
    if (encoded == null || encoded.isBlank()) {
      throw new SecurityValidationException("OIDC JWK is missing " + name);
    }
    return new BigInteger(1, Base64.getUrlDecoder().decode(encoded));
  }

  private String expectedJwkKeyType(String alg) {
    return switch (alg) {
      case "RS256", "RS384", "RS512" -> "RSA";
      case "ES256" -> "EC";
      default -> throw new SecurityValidationException("Unsupported OIDC JWT alg: " + alg);
    };
  }

  private String expectedJwkCurve(String alg) {
    return switch (alg) {
      case "RS256", "RS384", "RS512" -> null;
      case "ES256" -> "P-256";
      default -> throw new SecurityValidationException("Unsupported OIDC JWT alg: " + alg);
    };
  }

  private String jcaCurveName(String alg) {
    return switch (alg) {
      case "ES256" -> "secp256r1";
      default -> throw new SecurityValidationException("Unsupported OIDC EC JWT alg: " + alg);
    };
  }

  private static String oidcLogValue(String value) {
    if (value == null || value.isBlank()) return "-";
    String normalized = value.replaceAll("[\\p{Cntrl}]", " ");
    return normalized.length() <= 256 ? normalized : normalized.substring(0, 256);
  }

  private boolean validClaims(Map<String, Object> config, Map<String, Object> claims) {
    long now = Instant.now().getEpochSecond();
    long skew = intConfig(config, 60, "clockSkewSeconds");
    Long exp = asLong(claims.get("exp"));
    if (exp == null || exp + skew < now) {
      return false;
    }
    Long nbf = asLong(claims.get("nbf"));
    if (nbf != null && nbf - skew > now) {
      return false;
    }
    String issuer = stringConfig(config, "issuer", "issuerUri");
    if (issuer != null && !issuer.equals(asString(claims.get("iss")))) {
      return false;
    }
    Set<String> acceptedAudiences = new LinkedHashSet<>();
    acceptedAudiences.addAll(configStrings(config.get("audiences")));
    acceptedAudiences.addAll(configStrings(config.get("allowedAudiences")));
    String audience = stringConfig(config, "audience", "clientId");
    if (audience != null) {
      acceptedAudiences.add(audience);
    }
    if (!acceptedAudiences.isEmpty()) {
      Set<String> tokenAudiences = claimStrings(claims.get("aud"));
      if (tokenAudiences.stream().noneMatch(acceptedAudiences::contains)) {
        return false;
      }
    }
    return true;
  }

  private AuthenticatedSubject toSubject(
      SecurityUserRecord user,
      String realmId,
      Set<String> externalRoleIds,
      Long apiKeyId) {
    return toSubject(user, realmId, externalRoleIds, apiKeyId, true);
  }

  private AuthenticatedSubject toSubject(
      SecurityUserRecord user,
      String realmId,
      Set<String> externalRoleIds,
      Long apiKeyId,
      boolean grantDefaultAuthenticatedRole) {
    return toSubject(
        user,
        realmId,
        externalRoleIds,
        apiKeyId,
        grantDefaultAuthenticatedRole,
        securityDao.listUserRoleIds(user.id()));
  }

  private AuthenticatedSubject toSubject(
      SecurityUserRecord user,
      String realmId,
      Set<String> externalRoleIds,
      Long apiKeyId,
      boolean grantDefaultAuthenticatedRole,
      Collection<String> assignedRoleIds) {
    Set<String> roleIds = new LinkedHashSet<>();
    if (externalRoleIds != null) {
      roleIds.addAll(externalRoleIds);
    }
    if (assignedRoleIds != null) {
      roleIds.addAll(assignedRoleIds);
    }
    if (grantDefaultAuthenticatedRole) {
      addDefaultAuthenticatedRole(roleIds);
    }
    PermissionSubject permissionSubject = new PermissionSubject(
        user.source(),
        user.userId(),
        roleIds,
        apiKeyId == null ? null : String.valueOf(apiKeyId));
    return new AuthenticatedSubject(
        user.source(),
        user.userId(),
        realmId,
        apiKeyId,
        permissionSubject,
        null,
        null,
        // A subject without an API key is provably not a staging credential; one that carries an
        // id must be classified from the shared row (or from the restored bearer record).
        apiKeyId == null ? Boolean.FALSE : null,
        null);
  }

  private void addDefaultAuthenticatedRole(Set<String> roleIds) {
    if (defaultAuthenticatedRoleId != null) {
      roleIds.add(defaultAuthenticatedRoleId);
    }
  }

  private SecurityUserRecord upsertExternalUser(
      String source,
      String userId,
      String firstName,
      String lastName,
      String email,
      String externalId,
      Map<String, Object> attributes) {
    SecurityUserRecord existing = securityDao.findUser(source, userId).orElse(null);
    Map<String, Object> mergedAttributes = new LinkedHashMap<>();
    if (existing != null && existing.attributes() != null) {
      mergedAttributes.putAll(existing.attributes());
    }
    if (attributes != null) {
      mergedAttributes.putAll(attributes);
    }
    SecurityUserRecord record = new SecurityUserRecord(
        existing == null ? null : existing.id(),
        source,
        userId,
        defaultString(firstName, existing == null ? null : existing.firstName()),
        defaultString(lastName, existing == null ? null : existing.lastName()),
        defaultString(email, existing == null ? null : existing.email()),
        existing == null ? null : existing.passwordHash(),
        STATUS_ACTIVE,
        defaultString(externalId, existing == null ? userId : existing.externalId()),
        mergedAttributes);
    if (existing == null) {
      long id = securityDao.insertUser(record);
      return securityDao.findUser(source, userId).orElseThrow();
    }
    securityDao.updateUser(record);
    return securityDao.findUser(source, userId).orElseThrow();
  }

  private Optional<SecurityRealmRecord> externalRealm(String realmId, String source) {
    return securityDao.findRealm(realmId)
        .filter(realm -> realm.enabled() && sourceForRealm(realm).equals(source));
  }

  private AuthenticatedSubject toExternalSubject(SecurityUserRecord user,
      SecurityRealmRecord realm, Set<String> names) {
    return toSubject(user, realm.realmId(), ExternalRoleMappings.resolve(realm, names), null)
        .withExternalRoleNames(Set.copyOf(names));
  }

  private List<SecurityRealmRecord> activeRealms() {
    return securityDao.listRealms().stream()
        .filter(SecurityRealmRecord::enabled)
        .sorted((left, right) -> Integer.compare(left.priority(), right.priority()))
        .toList();
  }

  private boolean isRealm(SecurityRealmRecord realm, String expected) {
    return expected.equalsIgnoreCase(realm.realmId()) || expected.equalsIgnoreCase(realm.type());
  }

  private String sourceForRealm(SecurityRealmRecord realm) {
    Object source = realm.attributes() == null ? null : realm.attributes().get("source");
    if (source == null || String.valueOf(source).isBlank()) {
      if (isRealm(realm, "local")) {
        return DEFAULT_SOURCE;
      }
      if (isRealm(realm, "ldap")) {
        return "LDAP";
      }
      if (isRealm(realm, "oidc")) {
        return "OIDC";
      }
      return normalizeSource(realm.realmId());
    }
    return normalizeSource(String.valueOf(source));
  }

  private static String normalizeSource(String source) {
    String normalized = source == null ? null : source.trim();
    if (normalized == null || normalized.isBlank()) {
      return DEFAULT_SOURCE;
    }
    String lower = normalized.toLowerCase(Locale.ROOT);
    if (lower.equals("nexus")
        || lower.equals("local")
        || lower.equals("default")
        || lower.equals("nexusauthenticatingrealm")
        || lower.equals("nexusauthorizingrealm")) {
      return DEFAULT_SOURCE;
    }
    if (lower.equals("ldap") || lower.equals("ldaprealm")) {
      return "LDAP";
    }
    if (lower.equals("oidc") || lower.equals("oidcrealm")) {
      return "OIDC";
    }
    return normalized;
  }

  private Optional<BasicCredentials> basicCredentials(HttpServletRequest request) {
    String authorization = request.getHeader("Authorization");
    if (authorization == null || !authorization.regionMatches(true, 0, "Basic ", 0, 6)) {
      return Optional.empty();
    }
    try {
      String decoded = new String(Base64.getDecoder().decode(authorization.substring(6).trim()), StandardCharsets.UTF_8);
      int separator = decoded.indexOf(':');
      if (separator < 0) {
        return Optional.empty();
      }
      String username = decoded.substring(0, separator);
      String password = decoded.substring(separator + 1);
      if (username.isBlank()) {
        return Optional.empty();
      }
      return Optional.of(new BasicCredentials(username, password));
    } catch (IllegalArgumentException e) {
      return Optional.empty();
    }
  }

  private String apiKeyToken(HttpServletRequest request) {
    String fromConfiguredHeader = headerValue(request, tokenHeader);
    if (fromConfiguredHeader != null) {
      return fromConfiguredHeader;
    }
    String fromKkRepoApiKey = headerValue(request, "X-Nexus-Plus-Api-Key");
    if (fromKkRepoApiKey != null) {
      return fromKkRepoApiKey;
    }
    String fromNuGetApiKey = headerValue(request, "X-NuGet-ApiKey");
    if (fromNuGetApiKey != null) {
      return domainScopedApiKey("NuGetApiKey", fromNuGetApiKey);
    }
    String bearer = bearerToken(request);
    if (bearer != null) {
      return bearer;
    }
    return null;
  }

  private List<String> cargoApiKeyTokens(HttpServletRequest request) {
    List<String> tokens = new ArrayList<>();
    addToken(tokens, headerValue(request, tokenHeader));
    addToken(tokens, headerValue(request, "X-Nexus-Plus-Api-Key"));
    addToken(tokens, bearerToken(request));
    String authorization = request.getHeader("Authorization");
    if (authorization != null && !authorization.isBlank()) {
      String trimmed = authorization.trim();
      addToken(tokens, trimmed);
      if (trimmed.regionMatches(true, 0, "Basic ", 0, 6)) {
        addToken(tokens, trimmed.substring(6).trim());
      } else if (trimmed.regionMatches(true, 0, "Bearer ", 0, 7)) {
        addToken(tokens, trimmed.substring(7).trim());
      }
    }
    return List.copyOf(tokens);
  }

  private static void addToken(List<String> tokens, String token) {
    if (token == null || token.isBlank()) {
      return;
    }
    String normalized = token.trim();
    if (!tokens.contains(normalized)) {
      tokens.add(normalized);
    }
  }

  private static String domainScopedApiKey(String domain, String token) {
    if (token.regionMatches(true, 0, domain + ".", 0, domain.length() + 1)) {
      return token;
    }
    return domain + "." + token;
  }

  private String bearerToken(HttpServletRequest request) {
    String authorization = request.getHeader("Authorization");
    if (authorization != null && authorization.regionMatches(true, 0, "Bearer ", 0, 7)) {
      String token = authorization.substring(7).trim();
      return token.isBlank() ? null : token;
    }
    return null;
  }

  private static String ansibleGalaxyToken(HttpServletRequest request) {
    String authorization = request.getHeader("Authorization");
    if (authorization == null) {
      return null;
    }
    int prefixLength;
    if (authorization.regionMatches(true, 0, "Bearer ", 0, 7)) {
      prefixLength = 7;
    } else if (authorization.regionMatches(true, 0, "Token ", 0, 6)) {
      prefixLength = 6;
    } else {
      return null;
    }
    String token = authorization.substring(prefixLength).trim();
    return token.isBlank() ? null : token;
  }

  private static String headerValue(HttpServletRequest request, String headerName) {
    if (headerName == null || headerName.isBlank()) {
      return null;
    }
    String value = request.getHeader(headerName);
    return value == null || value.isBlank() ? null : value.trim();
  }

  private boolean activeUser(SecurityUserRecord user) {
    if (user.status() == null) {
      return true;
    }
    String status = user.status().trim().toUpperCase(Locale.ROOT);
    return STATUS_ACTIVE.equals(status) || STATUS_CHANGE_PASSWORD.equals(status);
  }

  private boolean activeApiKey(ApiKeyRecord apiKey) {
    if (apiKey.status() != null && !STATUS_ACTIVE.equalsIgnoreCase(apiKey.status())) {
      return false;
    }
    return apiKey.expiresAt() == null || apiKey.expiresAt().isAfter(LocalDateTime.now());
  }

  private Map<String, Object> attributes(SecurityRealmRecord realm) {
    return realm.attributes() == null ? Map.of() : realm.attributes();
  }

  private static String required(Map<String, Object> config, String... keys) {
    String value = stringConfig(config, keys);
    if (value == null) {
      throw new SecurityValidationException("Missing realm attribute: " + String.join("/", keys));
    }
    return value;
  }

  private static String stringConfig(Map<String, Object> config, String... keys) {
    for (String key : keys) {
      Object value = config.get(key);
      if (value != null && !String.valueOf(value).isBlank()) {
        return String.valueOf(value).trim();
      }
    }
    return null;
  }

  private static String attributeName(Map<String, Object> config, String fallback, String... keys) {
    return defaultString(stringConfig(config, keys), fallback);
  }

  private static int intConfig(Map<String, Object> config, int fallback, String... keys) {
    String value = stringConfig(config, keys);
    if (value == null) {
      return fallback;
    }
    return Integer.parseInt(value);
  }

  private static String attribute(Attributes attributes, String name) throws NamingException {
    if (name == null) {
      return null;
    }
    Attribute attribute = attributes.get(name);
    if (attribute == null) {
      return null;
    }
    Object value = attribute.get();
    return value == null ? null : String.valueOf(value);
  }

  private static String escapeLdapFilter(String value) {
    StringBuilder escaped = new StringBuilder();
    for (char c : value.toCharArray()) {
      switch (c) {
        case '\\' -> escaped.append("\\5c");
        case '*' -> escaped.append("\\2a");
        case '(' -> escaped.append("\\28");
        case ')' -> escaped.append("\\29");
        case '\u0000' -> escaped.append("\\00");
        default -> escaped.append(c);
      }
    }
    return escaped.toString();
  }

  private static void closeQuietly(InitialLdapContext context) {
    if (context == null) {
      return;
    }
    try {
      context.close();
    } catch (NamingException ignored) {
      // best effort cleanup
    }
  }

  private static Long asLong(Object value) {
    if (value instanceof Number number) {
      return number.longValue();
    }
    if (value instanceof String text && !text.isBlank()) {
      return Long.parseLong(text);
    }
    return null;
  }

  private static String claimString(Map<String, Object> claims, String name) {
    return asString(claims.get(name));
  }

  private static String asString(Object value) {
    if (value == null) {
      return null;
    }
    if (value instanceof Collection<?> collection) {
      return collection.stream().findFirst().map(String::valueOf).orElse(null);
    }
    String text = String.valueOf(value).trim();
    return text.isBlank() ? null : text;
  }

  private static Set<String> claimStrings(Object value) {
    return configStrings(value);
  }

  private static Set<String> configStrings(Object value) {
    if (value == null) {
      return Set.of();
    }
    Set<String> values = new LinkedHashSet<>();
    if (value instanceof Collection<?> collection) {
      for (Object item : collection) {
        if (item != null && !String.valueOf(item).isBlank()) {
          values.add(String.valueOf(item).trim());
        }
      }
      return values;
    }
    for (String item : String.valueOf(value).split(",")) {
      if (!item.isBlank()) {
        values.add(item.trim());
      }
    }
    return values;
  }

  private static String defaultString(String value, String fallback) {
    return value == null || value.isBlank() ? fallback : value;
  }

  private static String optionalText(String value) {
    return value == null || value.isBlank() ? null : value.trim();
  }

  private record BasicCredentials(String username, String password) {
  }

  private record LoginName(String source, String userId) {
    private static LoginName parse(String value) {
      int separator = value.indexOf('/');
      if (separator > 0 && separator < value.length() - 1) {
        return new LoginName(normalizeSource(value.substring(0, separator)), value.substring(separator + 1));
      }
      return new LoginName(null, value);
    }
  }

  private record LdapProfile(
      String dn,
      String userId,
      String firstName,
      String lastName,
      String email,
      String externalId) {
  }

  private record OidcProfile(
      String userId,
      String firstName,
      String lastName,
      String email,
      String externalId,
      Set<String> roles,
      Map<String, Object> claims) {
  }

}
