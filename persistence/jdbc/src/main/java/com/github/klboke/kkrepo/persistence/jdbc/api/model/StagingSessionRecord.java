package com.github.klboke.kkrepo.persistence.jdbc.api.model;

import java.time.Instant;
import java.util.Map;

/**
 * One multi-repository staging session.
 *
 * <p>A session collects staged files for several hosted repositories and publishes all of them or
 * none. State, revision, items and reports live only in the shared database, so every replica
 * observes the same session. {@code revision} is bumped by every lifecycle transition and lets a
 * request detect that another replica changed the session while it was reading.
 */
public record StagingSessionRecord(
    Long id,
    String name,
    String state,
    long revision,
    String ownerSource,
    String ownerUserId,
    Instant createdAt,
    Instant openedAt,
    Instant frozenAt,
    Instant finishedAt,
    Instant expiresAt,
    Map<String, Object> attributes) {
}
