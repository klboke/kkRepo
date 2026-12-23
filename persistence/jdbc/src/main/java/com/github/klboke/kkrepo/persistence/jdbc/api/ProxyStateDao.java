package com.github.klboke.kkrepo.persistence.jdbc.api;

import java.time.Instant;
import java.util.Optional;
import java.util.Set;

public interface ProxyStateDao {
  Optional<ProxyRemoteState> loadState(long repositoryId);

  boolean isBlocked(long repositoryId, Instant now);

  /** Current automatic backoffs across all proxies, without upstream errors or credentials. */
  Set<Long> blockedRepositoryIds(Instant now);

  void recordSuccess(long repositoryId, Instant now);

  ProxyRemoteState recordFailure(long repositoryId, long blockSeconds, String error, Instant now);

  void clearBackoff(long repositoryId);

  record ProxyRemoteState(
      long repositoryId,
      Instant blockedUntil,
      int failCount,
      Instant lastSuccessAt,
      Instant lastFailureAt,
      String lastError) {
  }
}
