package com.github.klboke.kkrepo.persistence.jdbc.api.model;

import java.time.Instant;

/**
 * One frozen release: the immutable manifest of a session, written in the same transaction as the
 * freeze transition and never updated afterwards.
 *
 * <p>{@code manifest} is the canonical text form of every staged file, sorted by repository ID and
 * path. The table has no foreign key to {@code repository} or {@code staging_item}, so no cascade
 * can shorten it; promotion reads the manifest and verifies the item rows still agree.
 */
public record StagingManifestRecord(
    Long id,
    long sessionId,
    String manifestSha256,
    String manifest,
    long itemCount,
    Instant createdAt) {
}
