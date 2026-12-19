package com.github.klboke.kkrepo.server.maven;

import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.persistence.jdbc.api.AssetMutationObserver;
import com.github.klboke.kkrepo.persistence.jdbc.api.RepositoryDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.AssetRecord;
import com.github.klboke.kkrepo.protocol.maven.MavenConstants;
import com.github.klboke.kkrepo.protocol.maven.path.HashType;
import com.github.klboke.kkrepo.protocol.maven.path.MavenPathParser;
import com.github.klboke.kkrepo.server.cache.CacheInvalidation;
import com.github.klboke.kkrepo.server.cache.GroupCacheAssets;
import com.github.klboke.kkrepo.server.cache.GroupCachePolicy;
import java.util.HashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.springframework.stereotype.Component;

/** Covers Browse, snapshot cleanup and direct writer deletes and replacements alike. */
@Component
public class MavenGroupCacheCleanup implements AssetMutationObserver, GroupCachePolicy {
  private final RepositoryDao repositories;
  private final GroupCacheAssets caches;
  private final MavenPathParser parser = new MavenPathParser();

  public MavenGroupCacheCleanup(RepositoryDao repositories, GroupCacheAssets caches) {
    this.repositories = repositories;
    this.caches = caches;
  }

  @Override
  public RepositoryFormat format() {
    return RepositoryFormat.MAVEN2;
  }

  @Override
  public boolean supports(AssetRecord asset) {
    // Inserts have no prior ID. Derived references point to the leaf even for nested groups.
    return asset.id() != null && asset.format() == format() && !reference(asset)
        && !parser.parsePath(asset.path()).isSubordinate();
  }

  @Override
  public void beforeMutation(AssetRecord asset) {}

  @Override
  public void stored(AssetRecord asset) {
    invalidate(asset);
  }

  @Override
  public void deleted(AssetRecord asset) {
    invalidate(asset);
  }

  private void invalidate(AssetRecord source) {
    CacheInvalidation.beforeCommit(new Changed(source.id()),
        () -> invalidate(source, source.repositoryId(), new HashSet<>()));
  }

  private void invalidate(AssetRecord source, long member, Set<Long> visited) {
    boolean metadata = MavenConstants.METADATA_FILENAME.equals(parser.parsePath(source.path()).fileName());
    for (var group : repositories.listGroupsContaining(member)) {
      if (group.format() != format() || !visited.add(group.id())) continue;
      if (metadata) {
        caches.evict(group, source.path(), row -> true);
        for (var hash : HashType.values()) {
          caches.evict(group, source.path() + "." + hash.ext(), row -> true);
        }
      } else {
        caches.evict(group, source.path(), row -> reference(row)
            && Objects.equals(source.repositoryId(), sourceRepository(row)));
      }
      invalidate(source, group.id(), visited);
    }
  }

  @Override
  public String memberPath(AssetRecord cache) {
    if (reference(cache)) return cache.path();
    var path = parser.parsePath(cache.path());
    return parser.isRepositoryMetadata(path) ? path.main().path() : null;
  }

  @Override
  public boolean matchesMember(AssetRecord cache, AssetRecord member) {
    return !reference(cache) || matches(member, cache.attributes(), cache.assetBlobId());
  }

  private static boolean reference(AssetRecord row) {
    return row.attributes() != null && Boolean.TRUE.equals(row.attributes().get("mavenGroupCache"));
  }

  private static Long sourceRepository(AssetRecord row) {
    return MavenAssetWriter.positiveLong(row.attributes().get("sourceRepositoryId"));
  }

  static boolean matches(AssetRecord source, Map<String, Object> attrs, Long blobId) {
    Long sourceId = MavenAssetWriter.positiveLong(attrs.get("sourceAssetId"));
    return source.format() == RepositoryFormat.MAVEN2
        && Objects.equals(source.repositoryId(), MavenAssetWriter.positiveLong(attrs.get("sourceRepositoryId")))
        && source.path().equals(attrs.get("sourcePath"))
        && (sourceId == null || source.id().equals(sourceId))
        && blobId != null && blobId.equals(source.assetBlobId());
  }

  private record Changed(long assetId) {}
}
