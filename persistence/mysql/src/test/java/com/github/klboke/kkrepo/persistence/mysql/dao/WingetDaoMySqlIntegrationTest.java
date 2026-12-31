package com.github.klboke.kkrepo.persistence.mysql.dao;

import com.github.klboke.kkrepo.persistence.jdbc.contract.WingetDaoContract;
import com.github.klboke.kkrepo.persistence.mysql.support.MySqlIntegrationTestSupport;
import org.junit.jupiter.api.Test;

class WingetDaoMySqlIntegrationTest extends MySqlIntegrationTestSupport {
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
    WingetDaoContract.verifyQueryPlans(jdbc(), stores(), false);
  }
}
