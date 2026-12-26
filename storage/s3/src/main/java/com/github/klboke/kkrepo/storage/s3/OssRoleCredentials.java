package com.github.klboke.kkrepo.storage.s3;

import com.aliyun.credentials.provider.EcsRamRoleCredentialProvider;
import com.aliyun.credentials.provider.OIDCRoleArnCredentialProvider;
import com.aliyun.credentials.provider.SessionCredentialsProvider;
import com.aliyun.sdk.service.oss2.credentials.Credentials;
import com.aliyun.sdk.service.oss2.credentials.CredentialsProvider;
import com.github.klboke.kkrepo.cache.LocalCache;
import com.github.klboke.kkrepo.cache.LocalCacheFactory;
import java.time.Duration;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.LongSupplier;

/**
 * Each replica has one deployment identity per role source, shared across OSS connection pools.
 * Use the SDK's refresh result and deadlines directly. Its default cache logs raw upstream failures
 * and retries every caller on a cold failure. Only the caller refreshing a role needs to do I/O.
 */
final class OssRoleCredentials implements AutoCloseable {
  private static final long RETRY_DELAY_MS = 5_000;
  private final LocalCache<S3CredentialSource, Session> sessions = LocalCacheFactory.standard()
      .<S3CredentialSource, Session>builder("oss-role-sessions")
      .maximumSize(2).expireAfterAccess(Duration.ofHours(1)).build();
  private final LongSupplier now;
  private Role ecs;
  private Role oidc;

  OssRoleCredentials() {
    this(System::currentTimeMillis);
  }

  OssRoleCredentials(LongSupplier now) {
    this.now = now;
  }

  // Only taken during OSS client construction. Neither builder fetches credentials or starts a timer.
  synchronized CredentialsProvider provider(S3CredentialSource source) {
    return switch (source) {
      case ECS_RAM_ROLE -> {
        if (ecs == null) {
          ecs = new Role(source, EcsRamRoleCredentialProvider.builder().asyncCredentialUpdateEnabled(false).build());
        }
        yield ecs;
      }
      case OIDC_ROLE_ARN -> {
        if (oidc == null) {
          oidc = new Role(source, OIDCRoleArnCredentialProvider.builder().asyncCredentialUpdateEnabled(false).build());
        }
        yield oidc;
      }
      default -> throw new IllegalArgumentException("Unsupported OSS role " + source.id());
    };
  }

  private final class Role implements CredentialsProvider {
    private final S3CredentialSource source;
    private final SessionCredentialsProvider provider;
    private final ReentrantLock refreshLock = new ReentrantLock();

    Role(S3CredentialSource source, SessionCredentialsProvider provider) {
      this.source = source;
      this.provider = provider;
    }

    @Override
    public Credentials getCredentials() {
      Session session = sessions.getIfPresent(source);
      long time = now.getAsLong();
      if (session == null || time >= session.refreshAt()) {
        // Only cold or expired callers need to wait for a slow IMDS/STS exchange.
        if (session != null && session.credentials() != null && time < session.expiresAt()) {
          if (!refreshLock.tryLock()) return session.credentials();
        } else {
          refreshLock.lock();
        }
        try {
          session = sessions.getIfPresent(source);
          if (session == null || now.getAsLong() >= session.refreshAt()) {
            session = refresh(provider, session);
            sessions.put(source, session);
          }
          time = now.getAsLong();
        } finally {
          refreshLock.unlock();
        }
      }
      if (session.credentials() == null || time >= session.expiresAt()) {
        throw new IllegalStateException("Could not obtain OSS credentials for " + source.id());
      }
      return session.credentials();
    }
  }

  private Session refresh(SessionCredentialsProvider provider, Session previous) {
    try {
      var result = provider.refreshCredentials();
      var value = result.value();
      long time = now.getAsLong();
      long expiresAt = value.getExpiration();
      var credentials = new Credentials(value.getAccessKeyId(), value.getAccessKeySecret(), value.getSecurityToken());
      if (expiresAt > time && credentials.hasKeys()
          && credentials.securityToken() != null && !credentials.securityToken().isBlank()) {
        long refreshAt = Math.min(expiresAt, Math.min(result.prefetchTime(), result.staleTime()));
        // A short STS session can start inside the SDK's 15-minute refresh window.
        if (refreshAt <= time) refreshAt = time + (expiresAt - time) / 2;
        return new Session(credentials, refreshAt, expiresAt);
      }
    } catch (RuntimeException ignored) {
      // An IMDS/STS exception can contain the entire credential response.
    }
    long time = now.getAsLong();
    long retryAt = time + RETRY_DELAY_MS;
    if (previous != null && previous.expiresAt() > time) {
      return new Session(previous.credentials(), Math.min(retryAt, previous.expiresAt()), previous.expiresAt());
    }
    return new Session(null, retryAt, time);
  }

  @Override
  public synchronized void close() {
    if (ecs != null) ecs.provider.close();
    if (oidc != null) oidc.provider.close();
    sessions.invalidateAll();
  }

  private record Session(Credentials credentials, long refreshAt, long expiresAt) {}
}
