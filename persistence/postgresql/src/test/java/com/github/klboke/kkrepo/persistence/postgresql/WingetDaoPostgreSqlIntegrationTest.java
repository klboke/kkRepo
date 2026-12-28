package com.github.klboke.kkrepo.persistence.postgresql;

import com.github.klboke.kkrepo.persistence.jdbc.contract.WingetDaoContract;
import com.github.klboke.kkrepo.persistence.postgresql.support.PostgreSqlIntegrationTestSupport;
import org.junit.jupiter.api.Test;

class WingetDaoPostgreSqlIntegrationTest extends PostgreSqlIntegrationTestSupport {
  @Test
  void manifestLifecycleAndSearch() {
    WingetDaoContract.verify(jdbc(), stores());
  }

  @Test
  void concurrentReplacementsSerializePerPackage() throws Exception {
    WingetDaoContract.verifyConcurrentPackageReplacement(stores(), transactions());
  }

  @Test
  void exactLookupsAndDeepPagesUseThePlannedIndexes() throws Exception {
    WingetDaoContract.verifyQueryPlans(jdbc(), stores(), true);
  }
}
