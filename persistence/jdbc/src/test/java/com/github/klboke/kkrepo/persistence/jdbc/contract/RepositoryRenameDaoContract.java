package com.github.klboke.kkrepo.persistence.jdbc.contract;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.persistence.jdbc.api.PersistenceStores;
import com.github.klboke.kkrepo.persistence.jdbc.api.RepositoryDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.RepositoryDao.RepositoryAlias;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.RepositoryRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.SecurityPrivilegeRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.SecurityRoleRecord;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.springframework.dao.ConcurrencyFailureException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/** Names and aliases share one namespace, arbitrated by the database on MySQL and PostgreSQL. */
public final class RepositoryRenameDaoContract {
  private final JdbcTemplate jdbc;
  private final PersistenceStores stores;
  private final RepositoryDao repositories;
  /** The isolation used by the rename service. */
  private final TransactionTemplate readCommitted;
  /** The isolation used by repository creation: REPEATABLE READ on MySQL. */
  private final TransactionTemplate defaults;

  private RepositoryRenameDaoContract(JdbcTemplate jdbc, PersistenceStores stores) {
    this.jdbc = jdbc;
    this.stores = stores;
    this.repositories = stores.repositories();
    var manager = new DataSourceTransactionManager(jdbc.getDataSource());
    this.defaults = new TransactionTemplate(manager);
    this.readCommitted = new TransactionTemplate(manager);
    this.readCommitted.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
  }

  public static void verify(JdbcTemplate jdbc, PersistenceStores stores) throws Exception {
    var contract = new RepositoryRenameDaoContract(jdbc, stores);
    contract.chainsPointToTheCurrentName();
    contract.returningToAFormerNameConsumesItsAlias();
    contract.droppingTheOldNameFreesIt();
    contract.collisionsAreRejectedAndRolledBack();
    contract.caseOnlyRenamesKeepOneRepository();
    contract.pendingMigrationsFollowTheTarget();
    contract.privilegesMoveWithTheirRoleGrants();
    contract.concurrentRenamesToOneNameHaveOneWinner();
    contract.concurrentCreationAndRenameToOneNameHaveOneWinner();
    contract.creationWaitingForAFreedNameSeesItsNewAlias();
  }

  private void chainsPointToTheCurrentName() {
    long id = create("chain-a");
    assertTrue(rename(id, "chain-a", "chain-b", true));
    assertTrue(rename(id, "chain-b", "chain-c", true));
    assertEquals("chain-c", repositories.findById(id).orElseThrow().name());
    assertTrue(repositories.findByName("chain-a").isEmpty());
    for (String former : List.of("chain-a", "chain-b")) {
      var resolved = repositories.findByAlias(former).orElseThrow();
      assertEquals(id, resolved.id());
      assertEquals("chain-c", resolved.name());
    }
    assertTrue(repositories.findByAlias("chain-c").isEmpty());
    assertEquals(List.of("chain-a", "chain-b"), aliases(id));
    assertNotNull(repositories.listAliases(id).getFirst().createdAt());
    // A stale caller must not rename whatever repository has the id now.
    assertFalse(rename(id, "chain-a", "chain-d", true));
    assertFalse(rename(id + 100_000, "chain-c", "chain-d", true));
    assertEquals(0, repositories.deleteAlias(id + 100_000, "chain-a"));
    assertEquals(1, repositories.deleteAlias(id, "chain-a"));
    assertTrue(repositories.findByAlias("chain-a").isEmpty());
    repositories.deleteById(id);
    assertEquals(0, count("SELECT COUNT(*) FROM repository_alias"));
  }

  private void returningToAFormerNameConsumesItsAlias() {
    long id = create("return-a");
    rename(id, "return-a", "return-b", true);
    rename(id, "return-b", "return-a", true);
    assertEquals("return-a", repositories.findById(id).orElseThrow().name());
    assertEquals(List.of("return-b"), aliases(id));
    repositories.deleteById(id);
  }

  private void droppingTheOldNameFreesIt() {
    long id = create("drop-a");
    rename(id, "drop-a", "drop-b", false);
    assertTrue(repositories.findByAlias("drop-a").isEmpty());
    long successor = create("drop-a");
    assertEquals(successor, repositories.findByName("drop-a").orElseThrow().id());
    repositories.deleteById(successor);
    repositories.deleteById(id);
  }

  private void collisionsAreRejectedAndRolledBack() {
    long first = create("collide-a");
    long second = create("collide-b");
    rename(first, "collide-a", "collide-c", true);
    assertThrows(DuplicateKeyException.class, () -> create("collide-a"));
    assertThrows(DuplicateKeyException.class, () -> defaults.execute(status ->
        repositories.upsertByName(record("collide-a"))));
    assertThrows(DuplicateKeyException.class, () -> rename(second, "collide-b", "collide-a", true));
    assertThrows(DuplicateKeyException.class, () -> rename(second, "collide-b", "collide-c", true));
    assertTrue(repositories.findByName("collide-a").isEmpty());
    assertEquals("collide-b", repositories.findById(second).orElseThrow().name());
    assertEquals(List.of(), aliases(second));
    assertEquals(List.of("collide-a"), aliases(first));
    repositories.deleteById(first);
    repositories.deleteById(second);
  }

  private void caseOnlyRenamesKeepOneRepository() {
    long id = create("Case-A");
    assertTrue(rename(id, "Case-A", "case-a", true));
    assertEquals("case-a", repositories.findByName("case-a").orElseThrow().name());
    assertEquals(id, repositories.findByAlias("Case-A").orElseThrow().id());
    assertTrue(rename(id, "case-a", "case-b", true));
    assertEquals(id, repositories.findByAlias("case-a").orElseThrow().id());
    assertEquals(id, repositories.findByAlias("Case-A").orElseThrow().id());
    repositories.deleteById(id);
  }

  private void pendingMigrationsFollowTheTarget() {
    long id = create("migrate-a");
    long job = stores.migrationJobs().create("3.0", "/nexus", Map.of());
    stores.repositoryDataMigrations().createRepositoryJob(
        job, "source", "migrate-a", id, RepositoryFormat.RAW, 10, Map.of());
    rename(id, "migrate-a", "migrate-b", true);
    var migrated = stores.repositoryDataMigrations().listRepositories(job).getFirst();
    assertEquals("migrate-b", migrated.targetRepositoryName());
    assertEquals("source", migrated.sourceRepositoryName());
    jdbc.update("DELETE FROM repository_data_migration_repository WHERE migration_job_id = ?", job);
    repositories.deleteById(id);
  }

  private void privilegesMoveWithTheirRoleGrants() {
    var security = stores.security();
    security.upsertPrivilege(privilege("rename-Old"));
    security.upsertPrivilege(privilege("rename-other"));
    for (String role : List.of("rename-reader", "rename-writer")) {
      security.upsertRole(new SecurityRoleRecord(role, "Local", role, null, false, Map.of()));
      security.grantPrivilege(role, "rename-Old");
    }
    security.grantPrivilege("rename-reader", "rename-other");
    readCommitted.execute(status -> {
      security.replacePrivilege("rename-Old", privilege("rename-new"));
      security.replacePrivilege("rename-missing", privilege("rename-ghost"));
      return null;
    });
    assertTrue(security.findPrivilege("rename-Old").isEmpty());
    assertTrue(security.findPrivilege("rename-ghost").isEmpty());
    assertEquals(List.of("rename-new", "rename-other"), security.listRolePrivilegeIds("rename-reader"));
    assertEquals(List.of("rename-new"), security.listRolePrivilegeIds("rename-writer"));
    // The new identifier may already exist, or differ from the old one only by case.
    readCommitted.execute(status -> {
      security.replacePrivilege("rename-new", privilege("rename-other"));
      security.replacePrivilege("rename-other", privilege("Rename-Other"));
      return null;
    });
    assertEquals("Rename-Other", security.findPrivilege("Rename-Other").orElseThrow().privilegeId());
    for (String role : List.of("rename-reader", "rename-writer")) {
      assertEquals(List.of("Rename-Other"), security.listRolePrivilegeIds(role));
      security.deleteRole(role);
    }
    security.deletePrivilege("Rename-Other");
  }

  private void concurrentRenamesToOneNameHaveOneWinner() throws Exception {
    for (int round = 0; round < 20; round++) {
      long first = create("race-a");
      long second = create("race-b");
      Runnable start = startTogether();
      assertEquals(1, winners(
          () -> { start.run(); return rename(first, "race-a", "race-x", true); },
          () -> { start.run(); return rename(second, "race-b", "race-x", true); }));
      long winner = repositories.findByName("race-x").orElseThrow().id();
      long loser = winner == first ? second : first;
      assertEquals(1, aliases(winner).size());
      assertEquals(List.of(), aliases(loser));
      repositories.deleteById(first);
      repositories.deleteById(second);
    }
  }

  private void concurrentCreationAndRenameToOneNameHaveOneWinner() throws Exception {
    for (int round = 0; round < 20; round++) {
      long id = create("mixed-a");
      Runnable start = startTogether();
      assertEquals(1, winners(
          () -> { start.run(); return rename(id, "mixed-a", "mixed-x", true); },
          () -> { start.run(); create("mixed-x"); return true; }));
      repositories.deleteById(repositories.findByName("mixed-x").orElseThrow().id());
      repositories.deleteById(id);
    }
  }

  /** The dangerous interleaving: the name is free on the unique index, but only as an alias. */
  private void creationWaitingForAFreedNameSeesItsNewAlias() throws Exception {
    long id = create("freed-a");
    var renamed = new CountDownLatch(1);
    var snapshot = new CountDownLatch(1);
    var commit = new CountDownLatch(1);
    try (var executor = Executors.newFixedThreadPool(2)) {
      var creator = executor.submit(() -> defaults.execute(status -> {
        assertTrue(repositories.findByAlias("freed-a").isEmpty()); // Establish the RR snapshot.
        snapshot.countDown();
        await(renamed);
        return repositories.insert(record("freed-a"));
      }));
      await(snapshot);
      var renamer = executor.submit(() -> readCommitted.execute(status -> {
        boolean done = repositories.rename(id, "freed-a", "freed-b", true);
        renamed.countDown();
        await(commit);
        return done;
      }));
      await(renamed);
      // The creation waits on the uncommitted name instead of deciding from its snapshot.
      assertThrows(TimeoutException.class, () -> creator.get(500, TimeUnit.MILLISECONDS));
      commit.countDown();
      assertEquals(true, renamer.get(10, TimeUnit.SECONDS));
      var failure = assertThrows(ExecutionException.class, () -> creator.get(10, TimeUnit.SECONDS));
      assertInstanceOf(DuplicateKeyException.class, failure.getCause());
    } finally {
      renamed.countDown();
      commit.countDown();
    }
    assertTrue(repositories.findByName("freed-a").isEmpty());
    assertEquals(id, repositories.findByAlias("freed-a").orElseThrow().id());
    repositories.deleteById(id);
  }

  @SafeVarargs
  private static int winners(Callable<Boolean>... actions) throws Exception {
    int winners = 0;
    try (var executor = Executors.newFixedThreadPool(actions.length)) {
      var retried = List.of(actions).stream().map(RepositoryRenameDaoContract::retryingDeadlocks).toList();
      for (Future<Boolean> result : executor.invokeAll(retried)) {
        try {
          if (result.get()) winners++;
        } catch (ExecutionException lost) {
          assertInstanceOf(DuplicateKeyException.class, lost.getCause());
        }
      }
    }
    return winners;
  }

  /** Lines up the first attempts of two contenders. A replay continues at once. */
  private static Runnable startTogether() {
    var ready = new CountDownLatch(2);
    return () -> {
      ready.countDown();
      await(ready);
    };
  }

  /** InnoDB may pick one contender as a deadlock victim. The API replays it, like any transaction. */
  private static Callable<Boolean> retryingDeadlocks(Callable<Boolean> action) {
    return () -> {
      for (int attempt = 1; ; attempt++) {
        try {
          return action.call();
        } catch (ConcurrencyFailureException deadlock) {
          if (attempt == 5) throw deadlock;
        }
      }
    };
  }

  private static void await(CountDownLatch latch) {
    try {
      assertTrue(latch.await(10, TimeUnit.SECONDS));
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(e);
    }
  }

  private long create(String name) {
    return defaults.execute(status -> repositories.insert(record(name)));
  }

  private boolean rename(long id, String from, String to, boolean keepAlias) {
    return readCommitted.execute(status -> repositories.rename(id, from, to, keepAlias));
  }

  private List<String> aliases(long id) {
    return repositories.listAliases(id).stream().map(RepositoryAlias::alias).toList();
  }

  private int count(String sql) {
    return jdbc.queryForObject(sql, Integer.class);
  }

  private static SecurityPrivilegeRecord privilege(String id) {
    return new SecurityPrivilegeRecord(id, id, "", "repository-view", false, Map.of("repository", id));
  }

  private static RepositoryRecord record(String name) {
    return new RepositoryRecord(null, name, RepositoryFormat.RAW, RepositoryType.HOSTED, "raw-hosted",
        true, null, null, null, null, null, "ALLOW", true, Map.of());
  }
}
