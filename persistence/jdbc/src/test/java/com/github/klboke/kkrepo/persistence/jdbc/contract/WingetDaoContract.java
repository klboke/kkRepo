package com.github.klboke.kkrepo.persistence.jdbc.contract;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.persistence.jdbc.api.PersistenceStores;
import com.github.klboke.kkrepo.persistence.jdbc.api.WingetDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.BlobStoreRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.RepositoryRecord;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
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
   * yet. Each transaction runs on its own connection through {@code tx}.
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

    Thread threadA = new Thread(writerA, "winget-writer-a");
    Thread threadB = new Thread(writerB, "winget-writer-b");
    threadA.start();
    threadB.start();
    threadA.join(30_000);
    threadB.join(30_000);
    assertTrue(!threadA.isAlive() && !threadB.isAlive(), "Both writers must finish");

    List<WingetDao.ManifestRecord> committed = dao.listByPackage(repository, "Contoso.Temp");
    assertEquals(8, committed.size(), "A replacement leaves one complete submitted set");
    assertEquals(1, committed.stream().map(record -> record.packageVersion().substring(0, 1))
        .distinct().count(), "The committed versions all belong to one submission");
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
