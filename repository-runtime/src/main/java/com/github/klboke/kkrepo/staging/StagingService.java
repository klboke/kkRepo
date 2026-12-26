package com.github.klboke.kkrepo.staging;

import com.github.klboke.kkrepo.auth.PermissionSubject;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.AssetBlobRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.StagingGroupChangeRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.StagingItemRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.StagingPromotionRecord;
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
 * <p>The implementation owns sessions, isolation, preflight, promotion transactions and blob
 * ownership; protocol modules only see this contract so they never depend on the orchestration
 * module.
 */
public interface StagingService {
  /** Request/response header selecting or reporting the staging session. */
  String HEADER = "X-KkRepo-Staging";

  StagingSessionView getByKey(String sessionKey, PermissionSubject actor);

  List<StagingItemView> itemsByKey(String sessionKey, PermissionSubject actor);

  Optional<StagingItemView> itemByKey(String sessionKey, long itemId, PermissionSubject actor);

  int deleteItemByKey(String sessionKey, long itemId, PermissionSubject actor, String remoteAddr);

  List<String> stagedDockerTags(
      RepositoryRuntime runtime, String sessionKey, String imageName, PermissionSubject actor);

  Optional<StagedContent> findStagedContent(
      RepositoryRuntime runtime, String sessionKey, String rawPath, PermissionSubject actor);

  /**
   * Effective ordered members of a group under a staging session: live members plus the session's
   * staged membership changes. {@code membershipStaged} is true when at least one staged change
   * touches this group.
   */
  StagedGroup stagedGroup(RepositoryRuntime group, String sessionKey, PermissionSubject actor);

  /** Reads live content from a hosted raw group member, for staged group reads. */
  Optional<RepositoryResponse> liveGroupMemberRead(
      RepositoryRuntime member, String rawPath, boolean headOnly);

  /** Effective members of one group in a staging session. */
  record StagedGroup(List<RepositoryRuntime> members, boolean membershipStaged) {
  }

  byte[] readStagedBody(AssetBlobRecord blob);

  StagingWriteResult putRequest(
      RepositoryRuntime runtime,
      String sessionKey,
      String rawPath,
      HttpServletRequest request,
      PermissionSubject actor,
      String remoteAddr) throws IOException;

  StagingWriteResult stageExternalBlob(
      RepositoryRuntime runtime,
      String sessionKey,
      String logicalPath,
      long blobId,
      String contentType,
      Map<String, Object> attributes,
      PermissionSubject actor,
      String remoteAddr);

  StagingWriteResult stageDockerBlob(
      RepositoryRuntime runtime,
      String sessionKey,
      String digest,
      long blobId,
      PermissionSubject actor,
      String remoteAddr);

  int deleteRaw(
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
      Map<String, Object> attributes,
      Boolean approvalRequired) {
  }
  public record UpdateSessionRequest(Instant expiresAt, Map<String, Object> attributes) {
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
          item.sha256(), item.sourcePath(), item.attributes(), item.createdAt(), item.updatedAt());
    }
  }
  public record StagingReport(
      boolean promotable,
      String manifestSha256,
      String state,
      List<Map<String, Object>> items,
      String error) {
    public static StagingReport fromRecord(StagingPromotionRecord record) {
      Map<String, Object> report = record.report() == null ? Map.of() : record.report();
      Object promotable = report.get("promotable");
      Object error = report.get("error");
      Object items = report.get("items");
      List<Map<String, Object>> rows = items instanceof List<?> list
          ? list.stream()
              .filter(Map.class::isInstance)
              .map(row -> (Map<String, Object>) row)
              .toList()
          : List.of();
      return new StagingReport(
          Boolean.TRUE.equals(promotable),
          record.manifestSha256(),
          record.state(),
          rows,
          error == null ? null : String.valueOf(error));
    }
  }
  public record StagingWriteResult(
      long sessionId, long itemId, String action, String sha256, long size) {
  }
  public record StagedContent(StagingItemRecord item, AssetBlobRecord blob) {
  }
  public record CreateResult(StagingSessionView session, String token) {
  }
  public record StagingMetrics(
      Map<String, Long> sessionsByState,
      Map<String, Long> itemsByStatus,
      Map<String, Long> groupChangesByStatus,
      Instant observedAt) {
  }
  public record GroupChangeView(
      long id,
      long groupRepositoryId,
      String groupRepository,
      long memberRepositoryId,
      String memberRepository,
      String action,
      Integer position,
      String status,
      Instant createdAt,
      Instant updatedAt) {
    public static GroupChangeView from(
        StagingGroupChangeRecord record, String group, String member) {
      return new GroupChangeView(
          record.id(), record.groupRepositoryId(), group, record.memberRepositoryId(), member,
          record.action(), record.position(), record.status(), record.createdAt(),
          record.updatedAt());
    }
  }
}
