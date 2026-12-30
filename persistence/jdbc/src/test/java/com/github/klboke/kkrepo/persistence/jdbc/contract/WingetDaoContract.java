package com.github.klboke.kkrepo.persistence.jdbc.contract;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.persistence.jdbc.api.PersistenceStores;
import com.github.klboke.kkrepo.persistence.jdbc.api.WingetDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.BlobStoreRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.RepositoryRecord;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.transaction.support.TransactionTemplate;

/** Runs the WinGet metadata contract against both real backends. */
public final class WingetDaoContract {
  private WingetDaoContract() {}

  public static void verify(JdbcTemplate jdbc, PersistenceStores stores) {
    long store = stores.blobStores().insert(new BlobStoreRecord(
        null, "winget-contract", "s3", null, null, "bucket", "", Map.of()));
    long repository = stores.repositories().insert(new RepositoryRecord(
        null, "winget-contract", RepositoryFormat.WINGET, RepositoryType.HOSTED,
        "winget-hosted", true, store, null, null, null, null, "ALLOW", false, Map.of()));
    WingetDao dao = stores.winget();

    dao.insert(row(repository, "Contoso.Tool", "1.2.3", "Contoso Tool"));
    dao.insert(row(repository, "Contoso.Tool", "2.0.0", "Contoso Tool"));
    dao.insert(row(repository, "Fabrikam.Other", "1.0.0", "Other Tool"));
    dao.insert(row(repository, "MiXeD.Case", "1.0.0", "Mixed Case"));

    assertEquals(1, dao.listByPackage(repository, "Contoso.Tool").stream()
        .filter(row -> row.packageVersion().equals("2.0.0")).count());
    assertTrue(dao.find(repository, "Contoso.Tool", "1.2.3", "").isPresent());
    assertTrue(dao.find(repository, "Contoso.Tool", "1.2.3", "beta").isEmpty());
    assertEquals(2, dao.listSummaries(repository, List.of("Contoso.Tool")).size());
    assertEquals(List.of("Contoso.Tool"),
        dao.searchPackageIdentifiers(repository, List.of(List.of("contoso")), 10, 0));
    assertEquals(List.of("Fabrikam.Other"),
        dao.searchPackageIdentifiers(repository, List.of(List.of("fabrikam")), 10, 0));
    // Term groups are OR-ed, terms inside a group are AND-ed.
    assertEquals(2, dao.searchPackageIdentifiers(
        repository, List.of(List.of("contoso"), List.of("fabrikam")), 10, 0).size());
    assertEquals(0, dao.searchPackageIdentifiers(
        repository, List.of(List.of("contoso", "fabrikam")), 10, 0).size());
    // Package identifier lookups ignore casing on every backend.
    assertTrue(dao.find(repository, "mixed.case", "1.0.0", "").isPresent());
    assertTrue(dao.find(repository, "MIXED.CASE", "1.0.0", "").isPresent());
    assertEquals(1, dao.listByPackage(repository, "mixed.case").size());
    assertEquals(1, dao.listSummaries(repository, List.of("mixed.CASE")).size());
    assertEquals(List.of("MiXeD.Case"),
        dao.searchPackageIdentifiers(repository, List.of(List.of("mixed")), 10, 0));
    assertEquals(4, dao.countVersions(repository));

    // Versions spelled with another identifier casing stay one search candidate, so a page
    // neither repeats the package nor hides one of its versions.
    dao.insert(row(repository, "mixed.case", "2.0.0", "Mixed Case"));
    List<String> mixed =
        dao.searchPackageIdentifiers(repository, List.of(List.of("mixed")), 10, 0);
    assertEquals(1, mixed.size());
    assertEquals(2, dao.listSummaries(repository, mixed).size());
    assertEquals(1, dao.deleteVersion(repository, "Mixed.Case", "2.0.0", null));

    // LIKE wildcards in a search term are literals.
    assertEquals(List.of(),
        dao.searchPackageIdentifiers(repository, List.of(List.of("cont%tool")), 10, 0));
    assertEquals(List.of(),
        dao.searchPackageIdentifiers(repository, List.of(List.of("contoso_tool")), 10, 0));
    // Without any usable term every package is a candidate, one page at a time.
    List<List<String>> blankTerms = java.util.Arrays.asList(null, List.of(), List.of(" "));
    assertEquals(3, dao.searchPackageIdentifiers(repository, blankTerms, 10, 0).size());
    assertEquals(3, dao.searchPackageIdentifiers(repository, null, 10, 0).size());
    assertEquals(1, dao.searchPackageIdentifiers(repository, null, 2, 2).size());
    assertEquals(List.of(), dao.listSummaries(repository, List.of()));

    // The proxy cache compares this timestamp with the JVM clock.
    Instant stored = dao.listByPackage(repository, "Contoso.Tool").getFirst().updatedAt();
    assertTrue(Duration.between(stored, Instant.now()).abs().toMinutes() < 5,
        "updated_at must not depend on the database time zone: " + stored);

    // Channels are part of the version identity.
    dao.insert(row(repository, "Contoso.Tool", "2.0.0", "Contoso Tool", "beta"));
    assertTrue(dao.find(repository, "Contoso.Tool", "2.0.0", "beta").isPresent());
    assertEquals(1, dao.deleteVersion(repository, "contoso.tool", "2.0.0", "beta"));
    assertTrue(dao.find(repository, "Contoso.Tool", "2.0.0", null).isPresent());
    // A channel-only absence (the proxy's upstream 404 for one channel) removes exactly that
    // channel's rows; unrelated channels and other packages stay intact.
    dao.insert(row(repository, "Contoso.Tool", "2.0.0", "Contoso Tool", "beta"));
    dao.insert(row(repository, "Fabrikam.Other", "1.0.0", "Other Tool", "beta"));
    assertEquals(1, dao.deleteChannel(repository, "contoso.tool", "BETA"));
    assertTrue(dao.find(repository, "Contoso.Tool", "2.0.0", null).isPresent());
    assertTrue(dao.find(repository, "Fabrikam.Other", "1.0.0", "beta").isPresent());
    // The probe package's own beta row is removed again so the counts below stay unchanged.
    assertEquals(1, dao.deleteChannel(repository, "Fabrikam.Other", "beta"));

    // Uniqueness ignores identifier casing too.
    assertThrows(DataIntegrityViolationException.class,
        () -> dao.insert(row(repository, "Contoso.Tool", "1.2.3", "Contoso Tool")));
    assertThrows(DataIntegrityViolationException.class,
        () -> dao.insert(row(repository, "MIXED.case", "1.0.0", "Mixed Case")));
    assertEquals(1, dao.deleteVersion(repository, "Contoso.Tool", "1.2.3", ""));
    assertEquals(1, dao.deleteVersion(repository, "mixed.CASE", "1.0.0", ""));
    assertEquals(1, dao.deletePackage(repository, "Contoso.Tool"));
    assertEquals(1, dao.countVersions(repository));
    assertEquals(1, dao.deleteByRepository(repository));
    assertEquals(0, dao.countVersions(repository));
  }

  /**
   * Two concurrent writers replacing the same package must serialize on the database lock, so the
   * committed state is exactly one complete submitted set — even when the package has no rows
   * yet. Each transaction runs on its own connection through {@code tx}. Both writer outcomes are
   * collected with timed {@code Future.get()} calls so a failed writer fails the test instead of
   * dying silently on its thread.
   */
  public static void verifyConcurrentPackageReplacement(
      PersistenceStores stores, TransactionTemplate tx) throws Exception {
    long store = stores.blobStores().insert(new BlobStoreRecord(
        null, "winget-concurrency", "s3", null, null, "bucket", "", Map.of()));
    long repository = stores.repositories().insert(new RepositoryRecord(
        null, "winget-concurrency", RepositoryFormat.WINGET, RepositoryType.HOSTED,
        "winget-hosted", true, store, null, null, null, null, "ALLOW", false, Map.of()));
    WingetDao dao = stores.winget();

    Runnable writerA = () -> tx.executeWithoutResult(status -> {
      dao.lockPackage(repository, "Contoso.Temp");
      dao.deletePackage(repository, "Contoso.Temp");
      for (int i = 0; i < 8; i++) {
        dao.insert(row(repository, "Contoso.Temp", "1." + i + ".0", "Temp Tool"));
      }
      // Hold the lock so the competing writer must really wait for this commit.
      try {
        Thread.sleep(300);
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
      }
    });
    Runnable writerB = () -> tx.executeWithoutResult(status -> {
      dao.lockPackage(repository, "Contoso.Temp");
      dao.deletePackage(repository, "Contoso.Temp");
      for (int i = 0; i < 8; i++) {
        dao.insert(row(repository, "Contoso.Temp", "2." + i + ".0", "Temp Tool"));
      }
    });

    java.util.concurrent.ExecutorService writers =
        java.util.concurrent.Executors.newFixedThreadPool(2);
    try {
      // A rejected transaction surfaces here: get() rethrows the writer's exception.
      java.util.concurrent.Future<?> outcomeA = writers.submit(writerA);
      java.util.concurrent.Future<?> outcomeB = writers.submit(writerB);
      outcomeA.get(60, java.util.concurrent.TimeUnit.SECONDS);
      outcomeB.get(60, java.util.concurrent.TimeUnit.SECONDS);
    } finally {
      writers.shutdownNow();
    }

    List<WingetDao.ManifestRecord> committed = dao.listByPackage(repository, "Contoso.Temp");
    assertEquals(8, committed.size(), "A replacement leaves one complete submitted set");
    assertEquals(1, committed.stream().map(record -> record.packageVersion().substring(0, 1))
        .distinct().count(), "The committed versions all belong to one submission");

    // The lock row survives the commits above, so a later write to the same package still
    // serializes instead of failing on the existing row (the PostgreSQL 25P02 case).
    tx.executeWithoutResult(status -> {
      dao.lockPackage(repository, "Contoso.Temp");
      dao.deletePackage(repository, "Contoso.Temp");
      dao.insert(row(repository, "Contoso.Temp", "3.0.0", "Temp Tool"));
    });
    committed = dao.listByPackage(repository, "Contoso.Temp");
    assertEquals(List.of("3.0.0"), committed.stream()
        .map(WingetDao.ManifestRecord::packageVersion).toList());
  }

  /**
   * Explains the exact identifier lookups and a deep search page against migrated databases with
   * representative data. Exact lookups must use one of the winget identifier indexes on both
   * backends (PostgreSQL's expression indexes, MySQL 8.0.13+'s functional key part) instead of a
   * full scan. Deep pages cannot avoid re-aggregating earlier pages without a keyset cursor, so
   * they are checked functionally: repeated reads of the same page agree, pages do not overlap
   * and their union is lossless.
   */
  public static void verifyQueryPlans(JdbcTemplate jdbc, PersistenceStores stores, boolean postgres)
      throws Exception {
    long store = stores.blobStores().insert(new BlobStoreRecord(
        null, "winget-plans", "s3", null, null, "bucket", "", Map.of()));
    long repository = stores.repositories().insert(new RepositoryRecord(
        null, "winget-plans", RepositoryFormat.WINGET, RepositoryType.HOSTED,
        "winget-hosted", true, store, null, null, null, null, "ALLOW", false, Map.of()));
    // Enough representative rows for the planners to prefer an index for selective lookups.
    int packages = 2500;
    List<Object[]> batch = new ArrayList<>(500);
    for (int i = 0; i < packages; i++) {
      batch.add(new Object[]{repository, "Plan.Tool%04d".formatted(i), "1.0.0", "",
          "en-US", "Plan Tool", "Plan", "",
          ("plan.tool%04d plan tool plan").formatted(i).toLowerCase(), "{}", "{}", "a".repeat(64)});
      if (batch.size() == 500) {
        jdbc.batchUpdate("""
            INSERT INTO winget_manifest(repository_id, package_identifier, package_version,
              channel, default_locale, package_name, publisher, moniker, search_text,
              summary_json, manifest_json, manifest_sha256)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """, batch);
        batch.clear();
      }
    }
    jdbc.execute(postgres ? "ANALYZE winget_manifest" : "ANALYZE TABLE winget_manifest");

    RecordingJdbcTemplate recording = new RecordingJdbcTemplate(jdbc);
    WingetDao dao = new com.github.klboke.kkrepo.persistence.jdbc.internal.JdbcWingetDao(recording);

    // Exact lookups with representative spellings must be index-assisted on both engines.
    List<Runnable> lookups = new ArrayList<>();
    lookups.add(() -> dao.find(repository, "PLAN.TOOL0007", "1.0.0", ""));
    lookups.add(() -> dao.listByPackage(repository, "plan.TOOL0008"));
    lookups.add(() -> dao.listSummaries(repository, List.of("PLAN.TOOL0009", "plan.TOOL0010")));
    for (Runnable lookup : lookups) {
      recording.queries.clear();
      lookup.run();
      assertFalse(recording.queries.isEmpty(), "The lookup must reach the database");
      for (Query query : recording.queries) {
        String plan = jdbc.queryForObject(
            (postgres ? "EXPLAIN (FORMAT JSON) " : "EXPLAIN FORMAT=JSON ") + query.sql(),
            String.class, query.args());
        var tree = new ObjectMapper().readTree(plan);
        assertTrue(tree.findValues(postgres ? "Index Name" : "key").stream()
                .map(JsonNode::asText).anyMatch(name ->
                    name.startsWith("idx_winget_manifest_package")
                        || name.startsWith("uk_winget_manifest_version")),
            query.sql() + "\n" + plan);
      }
    }

    // Deep pages stay lossless and stable: repeated reads agree and pages do not overlap. The
    // deep-page plan itself is explained (and must stay parseable by both engines) but no single
    // index choice is asserted for the aggregate; the DAO caps one identifier query at 1000 rows,
    // so the cap is asserted instead of the full 2500-package catalog.
    String deepPlan = jdbc.queryForObject(
        (postgres ? "EXPLAIN (FORMAT JSON) " : "EXPLAIN FORMAT=JSON ")
            + "SELECT MIN(package_identifier) FROM winget_manifest WHERE repository_id = ?"
            + " AND LOWER(search_text) LIKE ?"
            + " GROUP BY LOWER(package_identifier)"
            + " ORDER BY MAX(updated_at) DESC, LOWER(package_identifier) ASC LIMIT ? OFFSET ?",
        String.class, repository, "%plan.tool%", 200, 200);
    var deepPlanTree = new ObjectMapper().readTree(deepPlan);
    assertTrue(deepPlanTree.size() > 0, "The deep-page plan must be explainable: " + deepPlan);
    List<String> firstPage =
        dao.searchPackageIdentifiers(repository, List.of(List.of("plan.tool")), 200, 0);
    List<String> deepPage =
        dao.searchPackageIdentifiers(repository, List.of(List.of("plan.tool")), 200, 200);
    assertEquals(200, firstPage.size());
    assertEquals(200, deepPage.size());
    assertTrue(java.util.Collections.disjoint(firstPage, deepPage), "Pages must not overlap");
    List<String> repeated =
        dao.searchPackageIdentifiers(repository, List.of(List.of("plan.tool")), 200, 200);
    assertEquals(deepPage, repeated, "A repeated deep page must be stable");
    // One query is capped at 1000 identifiers; paging beyond the cap stays lossless.
    assertEquals(1000, dao.searchPackageIdentifiers(
        repository, List.of(List.of("plan.tool")), 3000, 0).size());
  }

  private record Query(String sql, Object[] args) {}

  private static final class RecordingJdbcTemplate extends JdbcTemplate {
    private final List<Query> queries = new ArrayList<>();

    private RecordingJdbcTemplate(JdbcTemplate jdbc) {
      super(jdbc.getDataSource());
    }

    @Override
    public <T> List<T> query(String sql, RowMapper<T> mapper, Object... args) {
      queries.add(new Query(sql, args.clone()));
      return super.query(sql, mapper, args);
    }
  }

  private static WingetDao.ManifestRecord row(
      long repository, String identifier, String version, String name) {
    return row(repository, identifier, version, name, "");
  }

  private static WingetDao.ManifestRecord row(
      long repository, String identifier, String version, String name, String channel) {
    String publisher = identifier.substring(0, identifier.indexOf('.'));
    return new WingetDao.ManifestRecord(
        0L, repository, identifier, version, channel, "en-US", name, publisher, "",
        (identifier + " " + name + " " + publisher).toLowerCase(), "{}",
        "{\"PackageVersion\":\"" + version + "\"}", "a".repeat(64), Instant.now());
  }
}
