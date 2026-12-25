package com.github.klboke.kkrepo.server.browse;

import com.github.klboke.kkrepo.persistence.jdbc.api.model.AssetRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.RepositoryRecord;
import java.util.List;

/** Application-level repository deletion entry point shared by admin and background workflows. */
public interface RepositoryContentDeletionService {
  int deleteForCleanup(
      String repository,
      String subjectKind,
      long subjectId,
      String path,
      String actorId);

  /**
   * Deletes the version that owns exactly this stored asset. The result is 0 when the path has a
   * newer asset, so that an old ID cannot remove content that was published after it.
   */
  default int deleteAsset(String repository, long assetId, String path, String actorId) {
    return deleteForCleanup(repository, "ASSET", assetId, path, actorId);
  }

  /** Called after the preview and exact asset identities have been revalidated under lock. */
  default boolean deleteFlatRawDirectory(RepositoryRecord repository, long directoryId,
      List<AssetRecord> files, List<Long> componentIds) {
    return false;
  }

  /** Deletes one bounded protocol family while allowing metadata to be repaired once. */
  default List<Integer> deleteBatchForCleanup(
      String repository, List<CleanupDeleteSubject> subjects, String actorId) {
    if (subjects == null || subjects.isEmpty()) return List.of();
    return subjects.stream()
        .map(subject -> deleteForCleanup(
            repository,
            subject.subjectKind(),
            subject.subjectId(),
            subject.path(),
            actorId))
        .toList();
  }

  record CleanupDeleteSubject(String subjectKind, long subjectId, String path) {
  }
}
