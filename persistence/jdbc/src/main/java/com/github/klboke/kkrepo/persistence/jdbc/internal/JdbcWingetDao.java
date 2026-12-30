package com.github.klboke.kkrepo.persistence.jdbc.internal;

import com.github.klboke.kkrepo.persistence.jdbc.api.WingetDao;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

@Repository
public class JdbcWingetDao implements WingetDao {
  private final JdbcTemplate jdbc;

  public JdbcWingetDao(JdbcTemplate jdbc) {
    this.jdbc = jdbc;
  }

  @Override
  public void initialize(long id) {
    jdbc.update("INSERT INTO winget_source(repository_id, source_id) VALUES (?, ?)", id, "kkrepo-" + uuid());
  }

  @Override
  public Source source(long id) {
    return jdbc.queryForObject("SELECT source_id, revision FROM winget_source WHERE repository_id = ?",
        (rs, n) -> new Source(rs.getString(1), rs.getLong(2)), id);
  }

  private long lock(long id) {
    return jdbc.queryForObject("SELECT revision FROM winget_source WHERE repository_id = ? FOR UPDATE",
        Long.class, id);
  }

  @Override
  @Transactional
  public void invalidate(long id) {
    if (jdbc.update("UPDATE winget_source SET revision = revision + 1 WHERE repository_id = ?", id) > 0) {
      jdbc.update("DELETE FROM winget_response WHERE repository_id = ?", id);
    }
  }

  @Override
  public boolean hasPackages(long id) {
    return !jdbc.queryForList("SELECT 1 FROM winget_package WHERE repository_id = ? LIMIT 1", id).isEmpty();
  }

  @Override
  public Optional<String> document(long id, String key) {
    return jdbc.queryForList("SELECT document FROM winget_package WHERE repository_id = ? AND id_key = ?",
        String.class, id, key).stream().findFirst();
  }

  @Override
  public List<Row> scan(long id, String after, String exact, Term term, boolean management, int limit) {
    // Only published projections have terms. Bound the ordered key set before looking up JSON.
    // A semi-join on the full package table can sort thousands of projections for one small page.
    if (!management && exact == null && term != null) {
      String filter = term.field() == null ? "" : " AND field_name = ?";
      List<Object> args = new ArrayList<>(List.of(id, after, term.pattern()));
      if (term.field() != null) args.add(term.field());
      args.add(limit);
      args.add(id);
      return jdbc.query("""
          SELECT p.id_key, p.projection FROM winget_package p JOIN
            (SELECT DISTINCT id_key FROM winget_term
             WHERE repository_id = ? AND id_key > ? AND value_key LIKE ? ESCAPE '!' %s
             ORDER BY id_key LIMIT ?) t ON t.id_key = p.id_key
          WHERE p.repository_id = ? AND p.projection IS NOT NULL ORDER BY p.id_key
          """.formatted(filter), (rs, n) -> new Row(rs.getString(1), rs.getString(2)), args.toArray());
    }
    String sql = (management ? "SELECT id_key, identifier" : "SELECT id_key, projection")
        + " FROM winget_package WHERE repository_id = ? AND id_key " + (exact == null ? "> ?" : "= ?")
        + (management ? "" : " AND projection IS NOT NULL");
    return jdbc.query(sql + " ORDER BY id_key LIMIT ?", (rs, n) -> new Row(rs.getString(1), rs.getString(2)),
        id, exact == null ? after : exact, limit);
  }

  @Override
  @Transactional
  public void save(long id, String key, String identifier, String document, String projection,
      Map<String, Set<String>> terms) {
    if (jdbc.update("""
        UPDATE winget_package SET identifier = ?, document = ?, projection = ?
        WHERE repository_id = ? AND id_key = ?
        """, identifier, document, projection, id, key) == 0 && document(id, key).isEmpty()) {
      jdbc.update("""
          INSERT INTO winget_package(repository_id, id_key, identifier, document, projection)
          VALUES (?, ?, ?, ?, ?)
          """, id, key, identifier, document, projection);
    }
    jdbc.update("DELETE FROM winget_term WHERE repository_id = ? AND id_key = ?", id, key);
    List<Object[]> rows = new ArrayList<>();
    terms.forEach((field, values) -> values.forEach(value -> rows.add(new Object[] {id, key, field, value})));
    if (!rows.isEmpty()) {
      jdbc.batchUpdate("INSERT INTO winget_term(repository_id, id_key, field_name, value_key) VALUES (?, ?, ?, ?)", rows);
    }
    touch(id);
  }

  @Override
  @Transactional
  public void delete(long id, String key) {
    jdbc.update("DELETE FROM winget_package WHERE repository_id = ? AND id_key = ?", id, key);
    touch(id);
  }

  private void touch(long id) {
    jdbc.update("UPDATE winget_source SET revision = revision + 1 WHERE repository_id = ?", id);
  }

  @Override
  public Optional<Cached> cached(long id, String cacheKey) {
    return jdbc.query("""
        SELECT payload, validator, ttl_seconds, expires_at FROM winget_response
        WHERE repository_id = ? AND cache_key = ?
        """, (rs, n) -> new Cached(rs.getString(1), rs.getString(2), rs.getLong(3), rs.getLong(4)),
        id, cacheKey).stream().findFirst();
  }

  @Override
  @Transactional
  public void cache(long id, long revision, String cacheKey, String key, Cached value) {
    if (lock(id) != revision) return;
    // A miss also retires any broader positive representation and vice versa.
    if (value.payload() == null) {
      jdbc.update("DELETE FROM winget_response WHERE repository_id = ? AND id_key = ?", id, key);
    } else {
      jdbc.update("""
          DELETE FROM winget_response WHERE repository_id = ? AND id_key = ?
          AND (cache_key = ? OR payload IS NULL)
          """, id, key, cacheKey);
    }
    if (value.ttlSeconds() > 0) {
      jdbc.update("""
          INSERT INTO winget_response(repository_id, cache_key, id_key, payload, validator, ttl_seconds, expires_at)
          VALUES (?, ?, ?, ?, ?, ?, ?)
          """, id, cacheKey, key, value.payload(), value.validator(), value.ttlSeconds(), value.expiresAt());
    }
  }

  @Override
  public Optional<Cursor> cursor(long id, String token, long now) {
    return jdbc.query("""
        SELECT s.session_id, fingerprint, payload, position_key, remaining
        FROM winget_cursor c JOIN winget_snapshot s ON s.session_id = c.session_id
        WHERE token = ? AND repository_id = ? AND expires_at > ?
        """, (rs, n) -> new Cursor(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4),
        rs.getInt(5)), token, id, now).stream().findFirst();
  }

  @Override
  @Transactional
  public Optional<String> advance(long id, String session, String fingerprint, String snapshot,
      int bytes, String position, int remaining, long now) {
    if (session == null) {
      lock(id);
      if (jdbc.queryForObject("""
          SELECT COUNT(*) >= 256 OR COALESCE(SUM(byte_count), 0) + ? > 67108864
          FROM winget_snapshot WHERE repository_id = ? AND expires_at > ?
          """, Boolean.class, bytes, id, now)) return Optional.empty();
      session = uuid();
      jdbc.update("""
          INSERT INTO winget_snapshot(session_id, repository_id, fingerprint, payload, byte_count, expires_at)
          VALUES (?, ?, ?, ?, ?, ?)
          """, session, id, fingerprint, snapshot, bytes, now + 300000);
    } else {
      if (jdbc.queryForList("""
          SELECT session_id FROM winget_snapshot
          WHERE session_id = ? AND repository_id = ? AND fingerprint = ? AND expires_at > ? FOR UPDATE
          """, session, id, fingerprint, now).isEmpty()) return Optional.empty();
      var prior = jdbc.queryForList("""
          SELECT token FROM winget_cursor WHERE session_id = ? AND position_key = ?
          """, String.class, session, position);
      if (!prior.isEmpty()) return prior.stream().findFirst();
    }
    String token = uuid();
    jdbc.update("INSERT INTO winget_cursor(token, session_id, position_key, remaining) VALUES (?, ?, ?, ?)",
        token, session, position, remaining);
    return Optional.of(token);
  }

  @Override
  public void reap(long now) {
    for (String session : jdbc.queryForList("""
        SELECT session_id FROM winget_snapshot WHERE expires_at <= ? ORDER BY expires_at LIMIT 128
        """, String.class, now)) {
      jdbc.update("DELETE FROM winget_snapshot WHERE session_id = ?", session);
    }
    // Allow one hour for conditional revalidation. A refresh racing cleanup wins.
    long cutoff = now - 3600000;
    for (var row : jdbc.query("""
        SELECT repository_id, cache_key FROM winget_response WHERE expires_at <= ? ORDER BY expires_at LIMIT 256
        """, (rs, n) -> new Object[] {rs.getLong(1), rs.getString(2), cutoff}, cutoff)) {
      jdbc.update("DELETE FROM winget_response WHERE repository_id = ? AND cache_key = ? AND expires_at <= ?", row);
    }
  }

  private static String uuid() { return UUID.randomUUID().toString(); }
}
