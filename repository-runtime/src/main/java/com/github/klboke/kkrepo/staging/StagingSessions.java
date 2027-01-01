package com.github.klboke.kkrepo.staging;

import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.persistence.jdbc.api.StagingDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.StagingSessionRecord;
import java.util.Optional;
import java.util.Set;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/**
 * Session-URL resolution shared by the security filter and the staging content controller.
 *
 * <p>A session URL request is {@code /staging/<session>/repository/<repository>/<path>}. The
 * failure table of the design is applied here exactly once per request, before any content is
 * touched:
 *
 * <ul>
 *   <li>unknown session, or a session this user cannot read → 404;</li>
 *   <li>repository not part of the session, a group or proxy repository, an unsupported format,
 *       a promoted, cancelled or expired session → 409;</li>
 *   <li>writes additionally require an OPEN session.</li>
 * </ul>
 *
 * <p>A request can therefore never fall back silently to live content: every refusal happens
 * before the protocol route runs.
 */
public final class StagingSessions {
  /** Fixed prefix of the session URL, recognized by the filter and the content controller. */
  public static final String SESSION_URL_PREFIX = "/staging";
  /**
   * The legacy staging selector header, no longer accepted on repository content requests. A
   * request that still sends it is refused with 400 so a dropped header can never turn a staged
   * upload into a live publication.
   */
  public static final String LEGACY_HEADER = "X-KkRepo-Staging";
  /** Permission that allows seeing and operating every staging session. */
  public static final String ADMIN_PERMISSION = "nexus:staging:admin";

  private static final Set<String> READABLE_STATES =
      Set.of(StagingDao.SESSION_OPEN, StagingDao.SESSION_FROZEN);

  private StagingSessions() {
  }

  /** Resolves a session by numeric id or name, with the membership of one repository. */
  private static Optional<StagingDao.Membership> findByKey(
      StagingDao staging, String key, long repositoryId) {
    if (key == null || key.isBlank()) {
      return Optional.empty();
    }
    String value = key.trim();
    try {
      return staging.findMembership(Long.parseLong(value), repositoryId);
    } catch (NumberFormatException ignored) {
      return staging.findMembership(value, repositoryId);
    }
  }

  /**
   * Applies the session-URL rules for one request and returns the resolved session.
   *
   * @throws ResponseStatusException with the status of the failure table on any refusal
   */
  public static StagingSessionRecord requireForRequest(
      StagingDao staging,
      String sessionKey,
      com.github.klboke.kkrepo.persistence.jdbc.api.model.RepositoryRecord repository,
      String actorSource,
      String actorUserId,
      boolean admin,
      boolean forWrite) {
    StagingDao.Membership membership = findByKey(staging, sessionKey, repository.id())
        .orElseThrow(() -> new ResponseStatusException(
            HttpStatus.NOT_FOUND, "Staging session not found"));
    StagingSessionRecord session = membership.session();
    boolean owner = actorSource != null && actorUserId != null
        && java.util.Objects.equals(session.ownerSource(), actorSource)
        && java.util.Objects.equals(session.ownerUserId(), actorUserId);
    if (!owner && !admin) {
      // 404, not 403: the response must not reveal that another user's session exists.
      throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Staging session not found");
    }
    if (session.expiresAt() != null && !session.expiresAt().isAfter(java.time.Instant.now())) {
      throw new ResponseStatusException(HttpStatus.CONFLICT, "Staging session has expired");
    }
    if (forWrite) {
      if (!StagingDao.SESSION_OPEN.equals(session.state())) {
        throw new ResponseStatusException(
            HttpStatus.CONFLICT, "Staging session is not OPEN; current state is " + session.state());
      }
    } else if (!READABLE_STATES.contains(session.state())) {
      throw new ResponseStatusException(HttpStatus.CONFLICT,
          "Staging session is " + session.state() + "; use the normal repository URL");
    }
    if (repository.type() != RepositoryType.HOSTED) {
      throw new ResponseStatusException(HttpStatus.CONFLICT,
          "Staging session URLs only serve hosted repositories");
    }
    boolean supportedFormat = repository.format() == RepositoryFormat.RAW
        || repository.format() == RepositoryFormat.MAVEN2;
    if (!supportedFormat) {
      throw new ResponseStatusException(HttpStatus.CONFLICT,
          "Staging does not support " + repository.format().id() + " repositories");
    }
    if (!membership.member()) {
      throw new ResponseStatusException(
          HttpStatus.CONFLICT, "Repository is not part of this staging session");
    }
    return session;
  }
}
