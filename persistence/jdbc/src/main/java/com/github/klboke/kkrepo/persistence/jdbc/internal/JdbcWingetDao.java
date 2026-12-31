package com.github.klboke.kkrepo.persistence.jdbc.internal;

import com.github.klboke.kkrepo.persistence.jdbc.api.WingetDao;
import com.github.klboke.kkrepo.persistence.jdbc.internal.support.JdbcInserts;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** MySQL/PostgreSQL implementation of the WinGet manifest metadata store. */
@Repository
public class JdbcWingetDao implements WingetDao {
  private static final String COLUMNS = """
      id, repository_id, package_identifier, package_version, channel, default_locale,
      package_name, publisher, moniker, search_text, summary_json, manifest_json,
      manifest_sha256, updated_at
      """;
  private static final String SUMMARY_COLUMNS = """
      id, repository_id, package_identifier, package_version, channel, default_locale,
      package_name, publisher, moniker, search_text, summary_json,
      NULL AS manifest_json, manifest_sha256, updated_at
      """;

  private final JdbcTemplate jdbc;

  public JdbcWingetDao(JdbcTemplate jdbc) {
    this.jdbc = jdbc;
  }

  @Override
  public Optional<ManifestRecord> find(
      long repositoryId, String packageIdentifier, String packageVersion, String channel) {
    return jdbc.query("""
        SELECT %s FROM winget_manifest
        WHERE repository_id = ? AND LOWER(package_identifier) = LOWER(?)
          AND package_version = ? AND channel = ?
        """.formatted(COLUMNS), this::map, repositoryId, packageIdentifier, packageVersion,
        channel == null ? "" : channel).stream().findFirst();
  }

  @Override
  public List<ManifestRecord> listByPackage(long repositoryId, String packageIdentifier) {
    return jdbc.query("""
        SELECT %s FROM winget_manifest
        WHERE repository_id = ? AND LOWER(package_identifier) = LOWER(?)
        ORDER BY package_version, channel
        """.formatted(COLUMNS), this::map, repositoryId, packageIdentifier);
  }

  @Override
  public List<ManifestRecord> listSummaries(
      long repositoryId, List<String> packageIdentifiers) {
    if (packageIdentifiers == null || packageIdentifiers.isEmpty()) {
      return List.of();
    }
    // Package identifiers are matched case-insensitively on every backend; WinGet identifiers
    // do not distinguish casing between the published form and a client's spelling.
    String placeholders = String.join(",", java.util.Collections.nCopies(packageIdentifiers.size(), "?"));
    List<Object> args = new ArrayList<>(packageIdentifiers.size() + 1);
    args.add(repositoryId);
    for (String identifier : packageIdentifiers) {
      args.add(identifier == null ? null : identifier.toLowerCase(java.util.Locale.ROOT));
    }
    return jdbc.query("""
        SELECT %s FROM winget_manifest
        WHERE repository_id = ? AND LOWER(package_identifier) IN (%s)
        ORDER BY package_identifier, package_version, channel
        """.formatted(SUMMARY_COLUMNS, placeholders), this::map, args.toArray());
  }

  @Override
  public List<String> searchPackageIdentifiers(
      long repositoryId, List<List<String>> termGroups, int limit, int offset) {
    StringBuilder sql = new StringBuilder("""
        SELECT MIN(package_identifier) FROM winget_manifest WHERE repository_id = ?
        """);
    List<Object> args = new ArrayList<>();
    args.add(repositoryId);
    List<List<String>> groups = normalizedGroups(termGroups);
    if (!groups.isEmpty()) {
      sql.append(" AND (");
      for (int group = 0; group < groups.size(); group++) {
        if (group > 0) {
          sql.append(" OR ");
        }
        sql.append("(");
        List<String> terms = groups.get(group);
        for (int term = 0; term < terms.size(); term++) {
          if (term > 0) {
            sql.append(" AND ");
          }
          sql.append("LOWER(search_text) LIKE ?");
          args.add("%" + escapeLike(terms.get(term)) + "%");
        }
        sql.append(")");
      }
      sql.append(")");
    }
    // One row per case-insensitive identifier on both backends; PostgreSQL would otherwise split a
    // package whose versions were published with different casings.
    sql.append(" GROUP BY LOWER(package_identifier)"
        + " ORDER BY MAX(updated_at) DESC, LOWER(package_identifier) ASC LIMIT ? OFFSET ?");
    args.add(Math.max(1, Math.min(limit, 1000)));
    args.add(Math.max(0, offset));
    return jdbc.queryForList(sql.toString(), String.class, args.toArray());
  }

  /** Lowercases the LIKE terms and drops blank terms and empty groups. */
  private static List<List<String>> normalizedGroups(List<List<String>> termGroups) {
    if (termGroups == null || termGroups.isEmpty()) {
      return List.of();
    }
    List<List<String>> groups = new ArrayList<>();
    for (List<String> terms : termGroups) {
      if (terms == null || terms.isEmpty()) {
        continue;
      }
      List<String> normalized = new ArrayList<>();
      for (String term : terms) {
        if (term != null && !term.isBlank()) {
          normalized.add(term.toLowerCase(java.util.Locale.ROOT));
        }
      }
      if (!normalized.isEmpty()) {
        groups.add(normalized);
      }
    }
    return groups;
  }

  /**
   * Serializes package mutations on a per-package row of {@code winget_package_lock}: a writer
   * that finds no row yet inserts one and therefore holds the primary-key lock until it commits,
   * a writer that finds the row already present waits on that row with {@code FOR UPDATE}. The
   * rows are kept after the transaction so the same key can be locked again. The duplicate-key
   * recovery is wrapped in a savepoint ({@link JdbcInserts#tryUpdate}): PostgreSQL aborts the
   * whole transaction on a plain duplicate error, which would fail the follow-up locking query
   * with SQLSTATE 25P02. Other integrity errors still propagate.
   *
   * <p>The committed row is probed with a plain (non-locking) read before any insert is
   * attempted. Skipping the insert when the row exists matters for MySQL: a duplicate insert
   * takes a shared lock on the existing record, and two writers that both upgrade that shared
   * lock with {@code SELECT … FOR UPDATE} deadlock — one of them died with 500 in every round
   * of the concurrent-replacement reproduction. Taking the row lock directly (both writers) is
   * deadlock-free: the second writer simply waits for the first transaction to commit.
   */
  @Override
  public void lockPackage(long repositoryId, String packageIdentifier) {
    String key = packageIdentifier == null ? "" : packageIdentifier.toLowerCase(Locale.ROOT);
    if (!jdbc.queryForList(
        "SELECT package_key FROM winget_package_lock"
            + " WHERE repository_id = ? AND package_key = ?",
        String.class, repositoryId, key).isEmpty()) {
      // The lock row already exists (committed): exercising it with FOR UPDATE serializes this
      // writer behind the current holder without any lock upgrade.
      lockRow(repositoryId, key);
      return;
    }
    boolean inserted = JdbcInserts.tryUpdate(jdbc,
        "INSERT INTO winget_package_lock(repository_id, package_key) VALUES (?, ?)",
        statement -> {
          statement.setLong(1, repositoryId);
          statement.setString(2, key);
        });
    if (!inserted) {
      // A concurrent writer created the row between the read and the insert (or holds it
      // uncommitted and this insert just failed on its committed twin): taking its row lock
      // serializes this writer behind the winner of the insert.
      lockRow(repositoryId, key);
    }
  }

  private void lockRow(long repositoryId, String key) {
    jdbc.queryForList(
        "SELECT package_key FROM winget_package_lock"
            + " WHERE repository_id = ? AND package_key = ? FOR UPDATE",
        String.class, repositoryId, key);
  }

  @Override
  public void insert(ManifestRecord record) {
    jdbc.update("""
        INSERT INTO winget_manifest(
          repository_id, package_identifier, package_version, channel, default_locale,
          package_name, publisher, moniker, search_text, summary_json, manifest_json,
          manifest_sha256)
        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
        """, record.repositoryId(), record.packageIdentifier(), record.packageVersion(),
        record.channel() == null ? "" : record.channel(), record.defaultLocale(),
        record.packageName(), record.publisher(), record.moniker(), record.searchText(),
        record.summaryJson(), record.manifestJson(), record.manifestSha256());
  }

  @Override
  public int deleteVersion(
      long repositoryId, String packageIdentifier, String packageVersion, String channel) {
    if (channel == null || channel.isBlank()) {
      return jdbc.update("""
          DELETE FROM winget_manifest
          WHERE repository_id = ? AND LOWER(package_identifier) = LOWER(?) AND package_version = ?
          """, repositoryId, packageIdentifier, packageVersion);
    }
    return jdbc.update("""
        DELETE FROM winget_manifest
        WHERE repository_id = ? AND LOWER(package_identifier) = LOWER(?) AND package_version = ?
          AND channel = ?
        """, repositoryId, packageIdentifier, packageVersion, channel);
  }

  @Override
  public int deleteChannel(long repositoryId, String packageIdentifier, String channel) {
    // Channels are matched case-insensitively like the manifest read path: a client may spell the
    // absent channel differently from the stored rows.
    return jdbc.update("""
        DELETE FROM winget_manifest
        WHERE repository_id = ? AND LOWER(package_identifier) = LOWER(?)
          AND LOWER(channel) = LOWER(?)
        """, repositoryId, packageIdentifier, channel);
  }

  @Override
  public int deletePackage(long repositoryId, String packageIdentifier) {
    return jdbc.update("""
        DELETE FROM winget_manifest WHERE repository_id = ? AND LOWER(package_identifier) = LOWER(?)
        """, repositoryId, packageIdentifier);
  }

  @Override
  public int deleteByRepository(long repositoryId) {
    return jdbc.update("DELETE FROM winget_manifest WHERE repository_id = ?", repositoryId);
  }

  @Override
  public long countVersions(long repositoryId) {
    Long count = jdbc.queryForObject(
        "SELECT COUNT(*) FROM winget_manifest WHERE repository_id = ?", Long.class, repositoryId);
    return count == null ? 0 : count;
  }

  private ManifestRecord map(ResultSet rs, int rowNum) throws SQLException {
    Timestamp updated = rs.getTimestamp("updated_at");
    Instant updatedAt = updated == null ? Instant.EPOCH : updated.toInstant();
    return new ManifestRecord(
        rs.getLong("id"),
        rs.getLong("repository_id"),
        rs.getString("package_identifier"),
        rs.getString("package_version"),
        rs.getString("channel"),
        rs.getString("default_locale"),
        rs.getString("package_name"),
        rs.getString("publisher"),
        rs.getString("moniker"),
        rs.getString("search_text"),
        rs.getString("summary_json"),
        rs.getString("manifest_json"),
        rs.getString("manifest_sha256"),
        updatedAt);
  }

  private static String escapeLike(String value) {
    return value.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
  }
}
