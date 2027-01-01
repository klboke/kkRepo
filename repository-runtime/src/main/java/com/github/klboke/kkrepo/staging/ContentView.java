package com.github.klboke.kkrepo.staging;

import com.github.klboke.kkrepo.persistence.jdbc.api.model.StagingItemRecord;
import com.github.klboke.kkrepo.server.cache.CachedAssetMetadata;
import com.github.klboke.kkrepo.server.runtime.RepositoryRequestAttributes;
import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import java.util.Optional;

/**
 * The content one request sees: the live repository, or a staging session laid over it. Hosted read
 * paths only change how they look up a path; everything else stays the same.
 */
public interface ContentView {
  /** Asset ID of a staged file. It has no live asset, so no download policy or usage applies. */
  long NO_ASSET = 0;

  ContentView LIVE = new ContentView() {
    @Override
    public Optional<CachedAssetMetadata> find(long repositoryId, String path) {
      return Optional.empty();
    }

    @Override
    public List<StagingItemRecord> items(long repositoryId) {
      return List.of();
    }
  };

  /** Returns the staged file, or empty when the live content of this path applies. */
  Optional<CachedAssetMetadata> find(long repositoryId, String path);

  /** Every file staged in one repository. */
  List<StagingItemRecord> items(long repositoryId);

  /** A session request without its view fails, so it can never read live content by accident. */
  static ContentView of(HttpServletRequest request) {
    if (request.getAttribute(RepositoryRequestAttributes.CONTENT_VIEW) instanceof ContentView view) {
      return view;
    }
    if (request.getAttribute(RepositoryRequestAttributes.STAGING_SESSION_KEY) != null) {
      throw new IllegalStateException("A staging session request has no content view");
    }
    return LIVE;
  }
}
