package com.github.klboke.kkrepo.persistence.jdbc.api.model;

import java.time.Instant;
import java.util.Map;

/**
 * One preflight or promotion outcome for a session.
 *
 * <p>Preflight stores a report and changes no state; a failed promotion records its error report
 * while the session stays FROZEN, so a temporary failure can be retried. Each row keeps the content
 * before and after every changed path, which later phases (compensation) build on.
 */
public record StagingReportRecord(
    Long id,
    long sessionId,
    String kind,
    boolean successful,
    String manifestSha256,
    Map<String, Object> report,
    Instant createdAt) {
}
