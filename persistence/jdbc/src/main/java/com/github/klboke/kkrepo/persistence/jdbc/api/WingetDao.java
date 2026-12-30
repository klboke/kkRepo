package com.github.klboke.kkrepo.persistence.jdbc.api;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.Optional;

/** Package mutations run under the repository row lock. Cache and cursor commits lock source state. */
public interface WingetDao {
  record Source(String identifier, long revision) {}
  record Term(String field, String pattern) {}
  record Row(String key, String json) {}
  record Cached(String payload, String validator, long ttlSeconds, long expiresAt) {}
  record Cursor(String session, String fingerprint, String snapshot, String position, int remaining) {}

  void initialize(long repositoryId);
  Source source(long repositoryId);
  void invalidate(long repositoryId);
  boolean hasPackages(long repositoryId);
  Optional<String> document(long repositoryId, String key);
  List<Row> scan(long repositoryId, String after, String exact, Term term, boolean management, int limit);
  void save(long repositoryId, String key, String identifier, String document, String projection,
      Map<String, Set<String>> terms);
  void delete(long repositoryId, String key);
  Optional<Cached> cached(long repositoryId, String cacheKey);
  void cache(long repositoryId, long revision, String cacheKey, String key, Cached value);
  Optional<Cursor> cursor(long repositoryId, String token, long now);
  Optional<String> advance(long repositoryId, String session, String fingerprint, String snapshot,
      int bytes, String position, int remaining, long now);
  void reap(long now);
}
