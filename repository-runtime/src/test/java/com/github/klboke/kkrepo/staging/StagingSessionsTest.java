package com.github.klboke.kkrepo.staging;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.persistence.jdbc.api.StagingDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.RepositoryRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.StagingSessionRecord;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/** The session-URL failure table: 404 unknown or unreadable, 409 every other refusal. */
class StagingSessionsTest {
  private final StagingDao staging = mock(StagingDao.class);
  private final RepositoryRecord raw = new RepositoryRecord(
      1L, "raw", RepositoryFormat.RAW, RepositoryType.HOSTED, "raw-hosted", true,
      1L, null, null, null, null, "ALLOW", true, Map.of());
  private final RepositoryRecord group = new RepositoryRecord(
      2L, "raw-group", RepositoryFormat.RAW, RepositoryType.GROUP, "raw-group", true,
      1L, null, null, null, null, "ALLOW", true, Map.of());
  private final RepositoryRecord docker = new RepositoryRecord(
      3L, "docker", RepositoryFormat.DOCKER, RepositoryType.HOSTED, "docker-hosted", true,
      1L, null, null, null, null, "ALLOW", true, Map.of());

  @Test
  void anUnknownSessionIs404WithoutRevealingAnything() {
    when(staging.findMembership("missing", 1L)).thenReturn(Optional.empty());

    assertEquals(HttpStatus.NOT_FOUND, assertThrows(ResponseStatusException.class,
        () -> StagingSessions.requireForRequest(
            staging, "missing", raw, "Local", "alice", false, false)).getStatusCode());
  }

  @Test
  void anotherUsersSessionIs404SoTheResponseRevealsNoStagedContent() {
    when(staging.findMembership(eq(5L), anyLong())).thenReturn(member(session(5L, "bob")));

    assertEquals(HttpStatus.NOT_FOUND, assertThrows(ResponseStatusException.class,
        () -> StagingSessions.requireForRequest(
            staging, "5", raw, "Local", "alice", false, false)).getStatusCode());
    // The owner and a staging administrator may use it.
    assertEquals(5L, StagingSessions.requireForRequest(
        staging, "5", raw, "Local", "bob", false, false).id());
    assertEquals(5L, StagingSessions.requireForRequest(
        staging, "5", raw, "Local", "alice", true, false).id());
  }

  @Test
  void groupsProxiesAndOtherFormatsAreRefusedWith409() {
    when(staging.findMembership(eq("s"), anyLong())).thenReturn(member(session(7L, "alice")));

    assertEquals(HttpStatus.CONFLICT, assertThrows(ResponseStatusException.class,
        () -> StagingSessions.requireForRequest(
            staging, "s", group, "Local", "alice", false, false)).getStatusCode());
    assertEquals(HttpStatus.CONFLICT, assertThrows(ResponseStatusException.class,
        () -> StagingSessions.requireForRequest(
            staging, "s", docker, "Local", "alice", false, false)).getStatusCode());
  }

  @Test
  void aRepositoryOutsideTheSessionIsRefusedWith409() {
    when(staging.findMembership(eq("s"), anyLong())).thenReturn(Optional.of(new StagingDao.Membership(session(7L, "alice"), false)));

    assertEquals(HttpStatus.CONFLICT, assertThrows(ResponseStatusException.class,
        () -> StagingSessions.requireForRequest(
            staging, "s", raw, "Local", "alice", false, false)).getStatusCode());
  }

  @Test
  void terminalSessionsPointBackToTheNormalUrlAndWritesNeedOpen() {
    when(staging.findMembership(eq("promoted"), anyLong())).thenReturn(member(session(8L, "alice",
        StagingDao.SESSION_PROMOTED)));
    when(staging.findMembership(eq("frozen"), anyLong())).thenReturn(member(session(9L, "alice",
        StagingDao.SESSION_FROZEN)));

    assertEquals(HttpStatus.CONFLICT, assertThrows(ResponseStatusException.class,
        () -> StagingSessions.requireForRequest(
            staging, "promoted", raw, "Local", "alice", false, false)).getStatusCode());
    // Frozen sessions still read; writes are refused.
    assertEquals(9L, StagingSessions.requireForRequest(
        staging, "frozen", raw, "Local", "alice", false, false).id());
    assertEquals(HttpStatus.CONFLICT, assertThrows(ResponseStatusException.class,
        () -> StagingSessions.requireForRequest(
            staging, "frozen", raw, "Local", "alice", false, true)).getStatusCode());
  }

  @Test
  void anExpiredSessionIsRefusedWith409() {
    StagingSessionRecord expired = session(10L, "alice");
    when(staging.findMembership(eq("old"), anyLong())).thenReturn(member(new StagingSessionRecord(
        expired.id(), expired.name(), expired.state(), expired.revision(),
        expired.ownerSource(), expired.ownerUserId(), expired.createdAt(), expired.openedAt(),
        expired.frozenAt(), expired.finishedAt(), Instant.now().minusSeconds(60),
        expired.attributes())));

    assertEquals(HttpStatus.CONFLICT, assertThrows(ResponseStatusException.class,
        () -> StagingSessions.requireForRequest(
            staging, "old", raw, "Local", "alice", false, false)).getStatusCode());
  }

  private static Optional<StagingDao.Membership> member(StagingSessionRecord session) {
    return Optional.of(new StagingDao.Membership(session, true));
  }

  private static StagingSessionRecord session(long id, String owner) {
    return session(id, owner, StagingDao.SESSION_OPEN);
  }

  private static StagingSessionRecord session(long id, String owner, String state) {
    Instant now = Instant.now();
    return new StagingSessionRecord(
        id, "session-" + id, state, 0, "Local", owner, now, now, null, null,
        now.plusSeconds(3600), Map.of());
  }
}
