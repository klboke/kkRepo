package com.github.klboke.kkrepo.staging;

import com.github.klboke.kkrepo.auth.PermissionSubject;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.AssetBlobRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.StagingItemRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.StagingSessionRecord;
import com.github.klboke.kkrepo.server.runtime.RepositoryResponse;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Staging operations shared by protocol runtimes, management modules and the staging runtime.
 *
 * <p>The implementation owns sessions, isolation, freeze, preflight, the promotion transaction and
 * blob ownership; protocol modules only see this contract so they never depend on the orchestration
 * module.
 */
public interface StagingService {
  /**
   * Request attribute carrying the session key of a session-URL request, set by the repository
   * security filter. A repository request without it is a live request; the legacy
   * {@code X-KkRepo-Staging} header is refused with 400, so a dropped header can never turn a
   * staged upload into a live publication.
   */
  String SESSION_REQUEST_ATTRIBUTE = StagingService.class.getName() + ".sessionKey";

  List<StagingSessionView> list(String state, int limit, PermissionSubject actor);

  StagingSessionView get(long sessionId, PermissionSubject actor);

  List<StagingItemView> items(long sessionId, PermissionSubject actor);

  Optional<StagedContent> findStagedContent(
      RepositoryRuntime runtime, String sessionKey, String rawPath, PermissionSubject actor);

  byte[] readStagedBody(AssetBlobRecord blob);

  StagingWriteResult putRequest(
      RepositoryRuntime runtime,
      String sessionKey,
      String rawPath,
      HttpServletRequest request,
      PermissionSubject actor,
      String remoteAddr) throws IOException;

  int deleteStaged(
      RepositoryRuntime runtime,
      String sessionKey,
      String rawPath,
      PermissionSubject actor,
      String remoteAddr);

  public record CreateSessionRequest(
      String name,
      List<String> repositories,
      Instant expiresAt,
      Integer retentionDays,
      Map<String, Object> attributes) {
  }
  public record StagingSessionView(
      StagingSessionRecord session,
      List<StagingRepositoryView> repositories,
      long itemCount) {
  }
  public record StagingRepositoryView(long repositoryId, String name, String format) {
  }
  public record StagingItemView(
      long id,
      long repositoryId,
      String format,
      String logicalPath,
      String action,
      String status,
      String contentType,
      Long size,
      String sha256,
      String sourcePath,
      Map<String, Object> attributes,
      Instant createdAt,
      Instant updatedAt) {
    public static StagingItemView of(StagingItemRecord item) {
      return new StagingItemView(
          item.id(), item.repositoryId(),
          item.format() == null ? null : item.format().id(),
          item.logicalPath(), item.action(), item.status(), item.contentType(), item.size(),
          item.sha256(), item.sourcePath(), item.attributes(), item.createdAt(),
          item.updatedAt());
    }
  }
  public record StagingReport(
      boolean successful,
      String kind,
      String manifestSha256,
      List<Map<String, Object>> items,
      String error) {
  }
  public record StagingWriteResult(
      long sessionId, long itemId, String action, String sha256, long size) {
  }
  public record StagedContent(StagingItemRecord item, AssetBlobRecord blob) {
  }
}
