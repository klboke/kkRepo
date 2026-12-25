package com.github.klboke.kkrepo.persistence.postgresql;

import com.github.klboke.kkrepo.persistence.jdbc.contract.RepositoryRenameDaoContract;
import com.github.klboke.kkrepo.persistence.postgresql.support.PostgreSqlIntegrationTestSupport;
import org.junit.jupiter.api.Test;

class RepositoryRenameDaoPostgreSqlIntegrationTest extends PostgreSqlIntegrationTestSupport {
  @Test void namesAndAliasesShareOneNamespaceAcrossConnections() throws Exception {
    RepositoryRenameDaoContract.verify(jdbc(), stores());
  }
}
