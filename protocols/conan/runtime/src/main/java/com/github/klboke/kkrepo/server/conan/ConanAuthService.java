package com.github.klboke.kkrepo.server.conan;

import com.github.klboke.kkrepo.cache.SharedCache;
import com.github.klboke.kkrepo.persistence.jdbc.api.ConanRegistryDao;
import com.github.klboke.kkrepo.server.security.ApiKeyRotatedEvent;
import com.github.klboke.kkrepo.server.security.AuthenticatedSubject;
import com.github.klboke.kkrepo.server.security.ConanBearerAuthentication;
import com.github.klboke.kkrepo.server.security.StoredSubjectAuthenticator;
import jakarta.servlet.http.HttpServletRequest;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Optional;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;

/** Repository-scoped Conan bearer exchange backed by durable, hashed tokens. */
@Service
public class ConanAuthService implements ConanBearerAuthentication {
  private static final String PREFIX = "kkrepo_conan_";
  private final ConanRegistryDao registry;
  private final StoredSubjectAuthenticator authentication;
  private final SecureRandom random = new SecureRandom();
  private final Duration ttl;
  private static final String PULL_TOKENS = "replica-conan-tokens";
  private SharedCache pullTokens;

  @org.springframework.beans.factory.annotation.Autowired
  void configureReplicaTokens(@Value("${kkrepo.read-only:false}") boolean readOnly, SharedCache cache) {
    pullTokens = readOnly ? cache : null;
  }

  public ConanAuthService(
      ConanRegistryDao registry,
      StoredSubjectAuthenticator authentication,
      @Value("${kkrepo.conan.auth-token-ttl-minutes:60}") long ttlMinutes) {
    this.registry = registry;
    this.authentication = authentication;
    this.ttl = Duration.ofMinutes(Math.max(1, Math.min(1440, ttlMinutes)));
  }

  public String issue(long repositoryId, AuthenticatedSubject subject) {
    if (subject == null || subject.userId() == null || subject.userId().isBlank()) {
      throw new ConanExceptions.Unauthorized("Logged user needed!");
    }
    byte[] entropy = new byte[32];
    random.nextBytes(entropy);
    String token = PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(entropy);
    Instant now = Instant.now();
    Duration lifetime = pullTokens == null ? ttl : Duration.ofSeconds(60);
    var row = new ConanRegistryDao.AuthToken(
        hash(token), repositoryId, subject.source(), subject.userId(), subject.realmId(),
        subject.apiKeyId(), subject.apiKeyGeneration(), now.plus(lifetime), null, now);
    if (pullTokens == null) {
      registry.insertAuthToken(row);
    } else {
      pullTokens.putJson(PULL_TOKENS, row.tokenHash(), row, lifetime);
    }
    return token;
  }

  /** Auth tokens issued from a key that was reset must not outlive the old secret. */
  @EventListener
  public void revokeTokensOf(ApiKeyRotatedEvent event) {
    if (pullTokens == null) registry.deleteAuthTokensByApiKeyId(event.apiKeyId());
  }

  @Override
  public boolean hasConanBearer(HttpServletRequest request) {
    return token(request).isPresent();
  }

  @Override
  public Optional<AuthenticatedSubject> authenticate(HttpServletRequest request, long repositoryId) {
    Optional<String> token = token(request);
    if (token.isEmpty()) return Optional.empty();
    Instant now = Instant.now();
    String key = hash(token.orElseThrow());
    var stored = pullTokens == null ? registry.findValidAuthToken(key, repositoryId, now)
        : pullTokens.getJson(PULL_TOKENS, key, ConanRegistryDao.AuthToken.class)
            .filter(row -> row.repositoryId() == repositoryId && row.expiresAt().isAfter(now));
    return stored
        .flatMap(row -> authentication.authenticateStoredSubject(
                row.subjectSource(), row.subjectUserId(), row.realmId(), row.apiKeyId(),
                row.apiKeyGeneration())
            .map(subject -> {
              if (pullTokens == null) registry.touchAuthToken(row.tokenHash(), now);
              return subject;
            }));
  }

  private static Optional<String> token(HttpServletRequest request) {
    if (request == null) return Optional.empty();
    String authorization = request.getHeader("Authorization");
    if (authorization == null || !authorization.regionMatches(true, 0, "Bearer ", 0, 7)) {
      return Optional.empty();
    }
    String token = authorization.substring(7).trim();
    if (!token.startsWith(PREFIX) || token.length() > 256
        || token.indexOf('\r') >= 0 || token.indexOf('\n') >= 0) {
      return Optional.empty();
    }
    return Optional.of(token);
  }

  private static String hash(String token) {
    try {
      return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
          .digest(token.getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException impossible) {
      throw new IllegalStateException("SHA-256 is unavailable", impossible);
    }
  }
}
