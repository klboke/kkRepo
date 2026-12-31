package com.github.klboke.kkrepo.persistence.jdbc.api;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

/** Durable WinGet manifest metadata. Manifests are small JSON documents, not blob payloads. */
public interface WingetDao {
  Optional<ManifestRecord> find(
      long repositoryId, String packageIdentifier, String packageVersion, String channel);

  List<ManifestRecord> listByPackage(long repositoryId, String packageIdentifier);

  /** Loads search rows without the potentially large manifest JSON. */
  List<ManifestRecord> listSummaries(long repositoryId, List<String> packageIdentifiers);

  /**
   * Lists candidate package identifiers for a search prefilter.
   *
   * <p>{@code termGroups} is OR-ed: each group is a conjunction of LIKE terms against the
   * normalized search text, and a candidate qualifies when it satisfies every term of at least one
   * group. An empty list means no narrowing. This mirrors the union of {@code Query} and
   * {@code Inclusions} the in-memory predicate applies.
   */
  List<String> searchPackageIdentifiers(
      long repositoryId, List<List<String>> termGroups, int limit, int offset);

  void insert(ManifestRecord record);

  /**
   * Takes a database-coordinated write lock for one package, keyed by repository and the
   * case-normalized identifier, including when the package has no rows yet. Competing mutations
   * (publish, replace, delete and proxy cache replacement) serialize on it until their
   * transaction commits.
   */
  void lockPackage(long repositoryId, String packageIdentifier);

  int deleteVersion(
      long repositoryId, String packageIdentifier, String packageVersion, String channel);

  /**
   * Removes every cached row of one channel for a package while unrelated channels stay intact,
   * used when the upstream explicitly reports a channel absent.
   */
  int deleteChannel(long repositoryId, String packageIdentifier, String channel);

  int deletePackage(long repositoryId, String packageIdentifier);

  int deleteByRepository(long repositoryId);

  long countVersions(long repositoryId);

  record ManifestRecord(
      long id,
      long repositoryId,
      String packageIdentifier,
      String packageVersion,
      String channel,
      String defaultLocale,
      String packageName,
      String publisher,
      String moniker,
      String searchText,
      String summaryJson,
      String manifestJson,
      String manifestSha256,
      Instant updatedAt) {}
}
