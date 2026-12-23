package com.github.klboke.kkrepo.persistence.postgresql;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.github.klboke.kkrepo.persistence.postgresql.support.PostgreSqlIntegrationTestSupport;
import org.junit.jupiter.api.Test;

class ScanCandidateClaimPlanPostgreSqlIntegrationTest extends PostgreSqlIntegrationTestSupport {
  @Test
  void sparseQueueProbesAssetPrimaryKeys() {
    inTransaction(() -> {
      jdbc().execute("CREATE TEMP TABLE asset (id bigint PRIMARY KEY) ON COMMIT DROP");
      jdbc().execute("""
          CREATE TEMP TABLE security_scan_candidate (
            asset_id bigint PRIMARY KEY, pending boolean, changed_at timestamptz, from_content_event boolean
          ) ON COMMIT DROP
          """);
      jdbc().execute("CREATE INDEX ON security_scan_candidate (pending, changed_at, asset_id)");
      jdbc().execute("""
          CREATE INDEX candidate_event ON security_scan_candidate
          (from_content_event DESC, changed_at, asset_id) WHERE pending = TRUE
          """);
      jdbc().update("INSERT INTO asset SELECT generate_series(1, 50000)");
      jdbc().update("""
          INSERT INTO security_scan_candidate
          SELECT id, id % 100 = 0, CURRENT_TIMESTAMP, id % 200 = 0 FROM asset
          """);
      jdbc().execute("ANALYZE asset");
      jdbc().execute("ANALYZE security_scan_candidate");

      for (boolean preferEvents : new boolean[] {false, true}) {
        String plan = String.join("\n", jdbc().queryForList(
            "EXPLAIN " + dialect().security().claimScanCandidatesSql(preferEvents), String.class, 500));
        assertFalse(plan.contains("Seq Scan on asset "), plan);
        assertTrue(plan.contains("Index Cond: (id = c.asset_id)"), plan);
      }
    });
  }
}
