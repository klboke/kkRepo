package com.github.klboke.kkrepo.persistence.jdbc.api;

import java.time.Instant;
import java.util.Optional;

/** Cross-replica leases scoped by repository and a protocol-specific fetch key. */
public interface ProxyFetchLeaseDao {
  Optional<FetchLease> tryAcquireLease(
      long repositoryId, String fetchKey, String owner, Instant expiresAt);

  boolean renewLease(
      long repositoryId, String fetchKey, String owner, long fencingToken, Instant expiresAt);

  void releaseLease(long repositoryId, String fetchKey, String owner, long fencingToken);

  record FetchLease(
      long repositoryId,
      String fetchKey,
      String owner,
      long fencingToken,
      Instant expiresAt,
      Instant updatedAt) {
  }
}
