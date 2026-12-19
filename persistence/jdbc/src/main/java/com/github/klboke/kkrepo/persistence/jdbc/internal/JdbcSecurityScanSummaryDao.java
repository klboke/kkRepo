package com.github.klboke.kkrepo.persistence.jdbc.internal;

import static com.github.klboke.kkrepo.persistence.jdbc.internal.support.JdbcRows.nullableInstant;
import static com.github.klboke.kkrepo.persistence.jdbc.internal.support.JdbcRows.nullableTimestamp;

import com.github.klboke.kkrepo.persistence.jdbc.api.SecurityScanDao.ScanMetricSummary;
import com.github.klboke.kkrepo.persistence.jdbc.api.SecurityScanDao.ScanSummary;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;

/** Read-only aggregate and metric queries for security-scan observability. */
final class JdbcSecurityScanSummaryDao {
  private final JdbcTemplate jdbc;
  private final JdbcSecurityScanRepositoryScope scope;

  JdbcSecurityScanSummaryDao(
      JdbcTemplate jdbc, JdbcSecurityScanRepositoryScope scope) {
    this.jdbc = jdbc;
    this.scope = scope;
  }

  ScanSummary summary() {
    return summary(jdbc.queryForList("SELECT id FROM repository", Long.class));
  }

  ScanSummary summary(long repositoryId) {
    return summary(List.of(repositoryId));
  }

  ScanSummary summary(List<Long> repositoryIds) {
    List<Long> ids = scope.distinctLongs(repositoryIds);
    if (ids.isEmpty()) {
      return new ScanSummary(0, 0, 0, 0, 0, 0, 0, 0, 0, 0);
    }
    Object repositoryScope = scope.parameter(ids);
    long candidates = count(scope.taskRepositoryScopeCte() + """
        SELECT COUNT(*)
        FROM security_scan_candidate candidate
        JOIN asset asset ON asset.id = candidate.asset_id
        WHERE candidate.pending = TRUE
          AND EXISTS (
            SELECT 1
            FROM task_repository_scope scope
            JOIN repository source_repository
              ON source_repository.id = scope.source_repository_id
            WHERE scope.source_repository_id = asset.repository_id
              AND (
                scope.directly_visible = TRUE
                OR (
                  (
                    source_repository.type = 'hosted'
                    AND scope.scan_hosted_content = TRUE
                  )
                  OR (
                    source_repository.type = 'proxy'
                    AND scope.scan_proxy_content = TRUE
                  )
                )
              )
          )
        """, repositoryScope);
    Map<String, Object> tasks = jdbc.queryForMap(scope.taskRepositoryScopeCte() + """
        SELECT
          COALESCE(SUM(CASE
            WHEN task.status IN ('PENDING', 'RETRY_WAIT') THEN 1 ELSE 0 END), 0)
            AS pending_tasks,
          COALESCE(SUM(CASE
            WHEN task.status = 'RUNNING' THEN 1 ELSE 0 END), 0)
            AS running_tasks,
          COALESCE(SUM(CASE
            WHEN task.status = 'FAILED' THEN 1 ELSE 0 END), 0)
            AS failed_tasks
        FROM security_scan_task task
        WHERE task.status IN ('PENDING', 'RETRY_WAIT', 'RUNNING', 'FAILED')
          AND EXISTS (
            SELECT 1
            FROM task_repository_scope scope
            JOIN repository source_repository
              ON source_repository.id = scope.source_repository_id
            WHERE scope.source_repository_id = task.repository_id
              AND (
                scope.directly_visible = TRUE
                OR (
                  scope.profile_id = task.profile_id
                  AND (
                    (
                      source_repository.type = 'hosted'
                      AND scope.scan_hosted_content = TRUE
                    )
                    OR (
                      source_repository.type = 'proxy'
                      AND scope.scan_proxy_content = TRUE
                    )
                  )
                )
              )
          )
        """, repositoryScope);
    Instant summaryAt = Instant.now();
    // Resolve each asset once per eligible profile. Fallback actions can be folded across
    // contexts, but authoritative decisions for current scans are still context-specific.
    Map<String, Object> states = jdbc.queryForMap(
        scope.recursiveRepositoryScopeCte() + """
        ,
        policy_context_source(context_repository_id, source_repository_id) AS (
          SELECT config.repository_id, config.repository_id
          FROM repository_security_scan_config config
          JOIN visible_repository visible
            ON visible.repository_id = config.repository_id
          WHERE config.enabled = TRUE
          UNION
          SELECT context.context_repository_id, member.member_repository_id
          FROM policy_context_source context
          JOIN repository_member member
            ON member.repository_id = context.source_repository_id
        ),
        eligible_policy_context AS (
          SELECT scope.context_repository_id, scope.source_repository_id,
                 config.profile_id, config.config_revision, config.policy_id,
                 config.pending_action, config.failure_action
          FROM policy_context_source scope
          JOIN repository_security_scan_config config
            ON config.repository_id = scope.context_repository_id
           AND config.enabled = TRUE
          JOIN repository source_repository ON source_repository.id = scope.source_repository_id
          WHERE (source_repository.type = 'hosted' AND config.scan_hosted_content = TRUE)
             OR (source_repository.type = 'proxy' AND config.scan_proxy_content = TRUE)
        ),
        source_profile_scope AS (
          SELECT source_repository_id, profile_id,
                 MAX(CASE WHEN pending_action = 'BLOCK' THEN 1 ELSE 0 END) AS pending_blocks,
                 MAX(CASE WHEN failure_action = 'BLOCK' THEN 1 ELSE 0 END) AS failure_blocks
          FROM eligible_policy_context
          GROUP BY source_repository_id, profile_id
        ),
        policy_source AS (
          SELECT DISTINCT source_repository_id FROM eligible_policy_context
        ),
        policy_subject(source_repository_id, asset_id, candidate_content_generation) AS (
          SELECT state.repository_id, state.asset_id, candidate.content_generation
          FROM policy_source source
          JOIN asset_security_state state ON state.repository_id = source.source_repository_id
          LEFT JOIN security_scan_candidate candidate ON candidate.asset_id = state.asset_id
          UNION
          SELECT asset.repository_id, candidate.asset_id, candidate.content_generation
          FROM policy_source source
          JOIN asset asset ON asset.repository_id = source.source_repository_id
          JOIN security_scan_candidate candidate ON candidate.asset_id = asset.id
        ),
        policy_snapshot AS (
          SELECT
            subject.asset_id,
            subject.candidate_content_generation,
            state.content_generation AS state_content_generation,
            state.scan_state,
            CASE
              WHEN profile.id IS NULL OR profile.enabled = FALSE
                THEN profile_scope.failure_blocks
              WHEN state.asset_id IS NULL
                OR subject.candidate_content_generation IS NULL
                OR state.content_generation <> subject.candidate_content_generation
                THEN profile_scope.pending_blocks
              WHEN state.scan_state IN ('PENDING', 'RUNNING', 'STALE')
                THEN profile_scope.pending_blocks
              WHEN state.scan_state IN ('FAILED', 'CANCELLED')
                THEN profile_scope.failure_blocks
              WHEN state.scan_state IN ('PARTIAL', 'COMPLETE')
                THEN CASE WHEN EXISTS (
                  SELECT 1
                  FROM eligible_policy_context context
                  LEFT JOIN security_scan_policy current_policy
                    ON current_policy.id = context.policy_id
                  LEFT JOIN asset_security_policy_state policy_state
                    ON policy_state.asset_id = subject.asset_id
                   AND policy_state.profile_id = context.profile_id
                   AND policy_state.repository_id = context.context_repository_id
                   AND policy_state.content_generation = subject.candidate_content_generation
                   AND (
                     policy_state.latest_scan_run_id = state.latest_scan_run_id
                     OR (
                       policy_state.latest_scan_run_id IS NULL
                       AND state.latest_scan_run_id IS NULL
                     )
                   )
                   AND policy_state.config_revision = context.config_revision
                   AND policy_state.waiver_revision
                       >= waiver_revision.global_invalidation_revision
                   AND (
                     (
                       context.policy_id IS NULL
                       AND policy_state.policy_id IS NULL
                       AND policy_state.policy_revision IS NULL
                     )
                     OR (
                       context.policy_id IS NOT NULL
                       AND current_policy.id IS NOT NULL
                       AND policy_state.policy_id = current_policy.id
                       AND policy_state.policy_revision = current_policy.revision
                     )
                   )
                   AND (policy_state.stale_at IS NULL OR policy_state.stale_at > ?)
                   AND (policy_state.next_waiver_expiry IS NULL OR policy_state.next_waiver_expiry > ?)
                  WHERE context.source_repository_id = subject.source_repository_id
                    AND context.profile_id = profile_scope.profile_id
                    AND (
                      policy_state.policy_decision <> 'ALLOW'
                      OR (policy_state.asset_id IS NULL AND context.pending_action = 'BLOCK')
                    )
                ) THEN 1 ELSE 0 END
              ELSE 0
            END AS blocked_asset
          FROM policy_subject subject
          JOIN source_profile_scope profile_scope
            ON profile_scope.source_repository_id = subject.source_repository_id
          JOIN security_scan_waiver_revision waiver_revision
            ON waiver_revision.singleton_id = 1
          LEFT JOIN asset_security_state state
            ON state.asset_id = subject.asset_id
           AND state.profile_id = profile_scope.profile_id
          LEFT JOIN security_scan_profile profile
            ON profile.id = profile_scope.profile_id
          WHERE NOT COALESCE(
            profile.enabled = TRUE
              AND state.scan_state = 'NOT_APPLICABLE'
              AND state.content_generation = subject.candidate_content_generation,
            FALSE
          )
        ),
        asset_flags AS (
          SELECT asset_id,
            MAX(CASE
              WHEN scan_state = 'COMPLETE'
               AND state_content_generation = candidate_content_generation THEN 1 ELSE 0 END)
              AS complete_asset,
            MAX(CASE
              WHEN scan_state = 'PARTIAL'
               AND state_content_generation = candidate_content_generation THEN 1 ELSE 0 END)
              AS partial_asset,
            MAX(CASE
              WHEN scan_state = 'STALE'
               AND state_content_generation = candidate_content_generation THEN 1 ELSE 0 END)
              AS stale_asset,
            MAX(blocked_asset) AS blocked_asset
          FROM policy_snapshot
          GROUP BY asset_id
        )
        SELECT
          COALESCE(SUM(complete_asset), 0) AS complete_assets,
          COALESCE(SUM(partial_asset), 0) AS partial_assets,
          COALESCE(SUM(stale_asset), 0) AS stale_assets,
          COALESCE(SUM(blocked_asset), 0) AS blocked_assets
        FROM asset_flags
        """,
        repositoryScope,
        nullableTimestamp(summaryAt),
        nullableTimestamp(summaryAt));
    Map<String, Object> findings = jdbc.queryForMap(scope.repositoryScopeCte() + """
        , current_run AS (
          SELECT DISTINCT subject.scan_run_id
          FROM security_scan_run_subject subject
          JOIN visible_repository visible
            ON visible.repository_id = subject.repository_id
          WHERE %s
        )
        SELECT
          COALESCE(SUM(CASE WHEN finding.severity = 'CRITICAL' THEN 1 ELSE 0 END), 0)
            AS critical_findings,
          COALESCE(SUM(CASE WHEN finding.severity = 'HIGH' THEN 1 ELSE 0 END), 0)
            AS high_findings
        FROM current_run
        JOIN security_scan_finding finding
          ON finding.scan_run_id = current_run.scan_run_id
        WHERE finding.severity IN ('CRITICAL', 'HIGH')
        """.formatted(scope.currentFindingSubjectPredicate("subject")), repositoryScope);
    return new ScanSummary(
        candidates,
        number(tasks, "pending_tasks"),
        number(tasks, "running_tasks"),
        number(tasks, "failed_tasks"),
        number(states, "complete_assets"),
        number(states, "partial_assets"),
        number(states, "stale_assets"),
        number(states, "blocked_assets"),
        number(findings, "critical_findings"),
        number(findings, "high_findings"));
  }

  ScanMetricSummary metricSummary(int maxCount) {
    int limit = Math.max(1, Math.min(1_000_000, maxCount));
    return new ScanMetricSummary(
        boundedCount("""
            SELECT id FROM security_scan_task
            WHERE status IN ('PENDING', 'RETRY_WAIT')
            """, limit),
        boundedCount("""
            SELECT id FROM security_scan_task
            WHERE status = 'RUNNING'
            """, limit),
        boundedCount("""
            SELECT id FROM security_scan_task
            WHERE status = 'FAILED'
            """, limit),
        boundedCount("""
            SELECT state.asset_id
            FROM asset_security_state state
            JOIN security_scan_candidate candidate
              ON candidate.asset_id = state.asset_id
             AND candidate.content_generation = state.content_generation
            WHERE state.scan_state = 'PARTIAL'
            """, limit),
        boundedCount("""
            SELECT finding.id
            FROM (
              SELECT DISTINCT state.latest_scan_run_id AS scan_run_id
              FROM asset_security_state state
              JOIN security_scan_candidate candidate
                ON candidate.asset_id = state.asset_id
               AND candidate.content_generation = state.content_generation
              WHERE state.latest_scan_run_id IS NOT NULL
            ) current_run
            JOIN security_scan_finding finding
              ON finding.scan_run_id = current_run.scan_run_id
             AND finding.severity IN ('CRITICAL', 'HIGH')
            """, limit));
  }

  Optional<Instant> oldestPendingTaskCreatedAt() {
    List<Instant> values = jdbc.query("""
        SELECT created_at AS oldest_created_at
        FROM security_scan_task
        WHERE status IN ('PENDING','RETRY_WAIT')
        ORDER BY created_at, id
        LIMIT 1
        """, (rs, rowNum) -> nullableInstant(rs, "oldest_created_at"));
    return values.isEmpty() ? Optional.empty() : Optional.ofNullable(values.getFirst());
  }

  private long count(String sql, Object... args) {
    Long value = jdbc.queryForObject(sql, Long.class, args);
    return value == null ? 0 : value;
  }

  private long boundedCount(String selectionSql, int limit) {
    return count(
        "SELECT COUNT(*) FROM (" + selectionSql + " LIMIT ?) bounded_count",
        limit);
  }

  private static long number(Map<String, Object> row, String column) {
    return ((Number) row.get(column)).longValue();
  }
}
