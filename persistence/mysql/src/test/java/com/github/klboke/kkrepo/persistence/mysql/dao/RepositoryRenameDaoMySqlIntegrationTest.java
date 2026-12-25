package com.github.klboke.kkrepo.persistence.mysql.dao;

import com.github.klboke.kkrepo.persistence.jdbc.contract.RepositoryRenameDaoContract;
import com.github.klboke.kkrepo.persistence.mysql.support.MySqlIntegrationTestSupport;
import org.junit.jupiter.api.Test;

class RepositoryRenameDaoMySqlIntegrationTest extends MySqlIntegrationTestSupport {
  @Test void namesAndAliasesShareOneNamespaceAcrossConnections() throws Exception {
    RepositoryRenameDaoContract.verify(jdbc(), stores());
  }
}
