package com.github.klboke.kkrepo.server.maven;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.persistence.jdbc.api.AssetDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.BrowseNodeDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.ComponentDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.RepositoryDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.AssetRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.RepositoryRecord;
import com.github.klboke.kkrepo.server.cache.AssetMetadataCache;
import com.github.klboke.kkrepo.server.cache.GroupCacheAssets;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class MavenGroupCacheCleanupTest {
  private static final String JAR = "org/example/demo/1/demo-1.jar";
  private final RepositoryDao repositories = mock(RepositoryDao.class);
  private final AssetDao assets = mock(AssetDao.class);
  private final MavenGroupCacheCleanup cleanup = new MavenGroupCacheCleanup(repositories,
      new GroupCacheAssets(assets, mock(BrowseNodeDao.class), mock(ComponentDao.class),
          mock(AssetMetadataCache.class)));

  @Test
  void replacingTheWinnerEvictsFlattenedAncestorsButPreservesAnotherWinnerAtTheSamePath() {
    when(repositories.listGroupsContaining(1L)).thenReturn(List.of(group(2), group(4)));
    when(repositories.listGroupsContaining(2L)).thenReturn(List.of(group(3)));
    when(repositories.listGroupsContaining(3L)).thenReturn(List.of(group(2)));
    for (long id : List.of(2L, 3L, 4L)) {
      var cached = asset(id, JAR, 100L, Map.of("mavenGroupCache", true,
          "sourceRepositoryId", id == 4 ? 5 : 1, "sourcePath", JAR));
      when(assets.findAssetByPathForUpdate(id, JAR)).thenReturn(Optional.of(cached));
      assertFalse(cleanup.supports(cached));
      assertFalse(cleanup.matchesMember(cached, asset(1, JAR, 101L, Map.of())));
    }
    var updated = asset(1, JAR, 101L, Map.of());
    assertTrue(cleanup.supports(updated));
    cleanup.stored(updated);

    verify(assets).deleteAssetById(2L);
    verify(assets).deleteAssetById(3L);
    verify(assets, never()).deleteAssetById(4L);
  }

  @Test
  void deletingMemberMetadataUnlinksTheMergeAndItsGeneratedChecksums() {
    when(repositories.listGroupsContaining(1L)).thenReturn(List.of(group(2)));
    String metadata = "org/example/demo/maven-metadata.xml";
    var paths = List.of("", ".sha1", ".sha256", ".sha512", ".md5");
    for (int i = 0; i < paths.size(); i++) {
      String path = metadata + paths.get(i);
      var row = new AssetRecord(200L + i, 2L, null, 100L + i, RepositoryFormat.MAVEN2,
          path, null, path, i == 0 ? "metadata" : "checksum", null, 1L, null, null, Map.of());
      when(assets.findAssetByPathForUpdate(2L, path)).thenReturn(Optional.of(row));
    }

    cleanup.deleted(asset(1, metadata, 101L, Map.of()));

    for (int i = 0; i < paths.size(); i++) verify(assets).deleteAssetById(200L + i);
  }

  private static RepositoryRecord group(long id) {
    return new RepositoryRecord(id, "group-" + id, RepositoryFormat.MAVEN2, RepositoryType.GROUP,
        "maven2-group", true, 1L, null, null, null, null, "ALLOW", false, Map.of());
  }

  private static AssetRecord asset(long repository, String path, long blob, Map<String, Object> attrs) {
    return new AssetRecord(repository, repository, null, blob, RepositoryFormat.MAVEN2,
        path, null, path, "artifact", null, 1L, null, null, attrs);
  }
}
