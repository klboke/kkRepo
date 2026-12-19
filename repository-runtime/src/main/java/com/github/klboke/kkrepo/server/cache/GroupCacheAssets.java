package com.github.klboke.kkrepo.server.cache;

import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.persistence.jdbc.api.AssetDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.BrowseNodeDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.ComponentDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.AssetRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.RepositoryRecord;
import java.util.function.Predicate;
import org.springframework.stereotype.Service;

/** Unlinks derived rows in the caller's transaction. Only blob GC removes storage objects. */
@Service
public class GroupCacheAssets {
  private final AssetDao assets;
  private final BrowseNodeDao browse;
  private final ComponentDao components;
  private final AssetMetadataCache metadata;

  public GroupCacheAssets(
      AssetDao assets, BrowseNodeDao browse, ComponentDao components, AssetMetadataCache metadata) {
    this.assets = assets;
    this.browse = browse;
    this.components = components;
    this.metadata = metadata;
  }

  public boolean evict(RepositoryRecord group, String path, Predicate<AssetRecord> obsolete) {
    if (group.type() != RepositoryType.GROUP) return false;
    AssetRecord row = assets.findAssetByPathForUpdate(group.id(), path).orElse(null);
    if (row == null || row.repositoryId() != group.id() || row.format() != group.format()
        || !path.equals(row.path()) || !obsolete.test(row)) {
      return false;
    }
    browse.deleteByAssetId(row.id());
    assets.deleteAssetById(row.id());
    if (row.componentId() != null) components.deleteIfNoAssets(row.componentId());
    if (row.assetBlobId() != null) {
      assets.markBlobDeletedIfUnreferenced(row.assetBlobId(), "group cache evicted");
    }
    metadata.evictAfterCommit(group.id(), path);
    return true;
  }
}
