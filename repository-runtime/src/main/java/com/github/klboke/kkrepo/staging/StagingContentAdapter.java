package com.github.klboke.kkrepo.staging;

import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.AssetBlobRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.StagingItemRecord;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import java.io.InputStream;
import java.util.Collection;
import java.util.Optional;
import java.util.Set;

/**
 * Format-specific staged-content boundary.
 *
 * <p>The generic staging service owns sessions, freeze, the promotion transaction and blob
 * ownership. A format contributes an adapter that validates an upload like its normal writer and
 * binds the stored blob to the live path with the same code as a normal upload.
 */
public interface StagingContentAdapter {
  boolean supports(RepositoryFormat format);

  /** Returns the concrete asset path of a request path. */
  String normalizePath(String rawPath);

  /**
   * Stores an upload without publishing it. Empty means that the file was accepted and discarded,
   * because the repository generates it after promotion.
   */
  Optional<StagedUpload> stage(
      RepositoryRuntime runtime,
      String requestedPath,
      InputStream body,
      String contentType,
      String actor,
      String ip);

  /** Returns why the current policies of the repository refuse to write this path, or null. */
  String refusal(RepositoryRuntime runtime, String path, boolean exists);

  /**
   * Binds the stored blob to its live path in the caller's transaction. The payload is not read.
   * Without {@code replace}, a path that already exists is left alone and the result is false.
   */
  boolean publish(
      RepositoryRuntime runtime, StagingItemRecord item, AssetBlobRecord blob, boolean replace);

  /** Called in the promotion transaction, once per repository, after its files are bound. */
  default void published(RepositoryRuntime runtime, Collection<StagingItemRecord> items) {
  }

  /** Paths that the repository generates once these files are published. */
  default Set<String> generatedPaths(Collection<StagingItemRecord> items) {
    return Set.of();
  }

  /** Stored blob with its final path and content type. */
  record StagedUpload(AssetBlobRecord blob, String logicalPath, String contentType) {
  }
}
