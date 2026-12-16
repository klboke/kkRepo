package com.github.klboke.kkrepo.server.browse;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.RepositoryRecord;
import java.util.Map;
import org.junit.jupiter.api.Test;

class BrowseDownloadUrlsTest {
  @Test
  void composerGroupUsesSameNexusCompatibleDistPathAsMember() {
    RepositoryRecord group = repository(1L, "composer-group", RepositoryType.GROUP);
    String path = "company/example/1.0.0/company-example-1.0.0.zip";

    String url = BrowseDownloadUrls.asset(group, path);

    assertEquals("/repository/composer-group/" + path, url);
  }

  @Test
  void onlyMavenPathsAreUriEncoded() {
    String stored = "com/acme/app/1.0/app-1.0-a%2Bb#c?d+e.jar";

    assertEquals("/repository/maven/com/acme/app/1.0/app-1.0-a%252Bb%23c%3Fd+e.jar",
        BrowseDownloadUrls.asset(
            repository(2L, "maven", RepositoryFormat.MAVEN2, RepositoryType.HOSTED), stored));
    // Other formats store and request the same spelling, so their links must not change.
    assertEquals("/repository/raw/" + stored, BrowseDownloadUrls.asset(
        repository(3L, "raw", RepositoryFormat.RAW, RepositoryType.HOSTED), stored));
  }

  private static RepositoryRecord repository(long id, String name, RepositoryType type) {
    return repository(id, name, RepositoryFormat.COMPOSER, type);
  }

  private static RepositoryRecord repository(
      long id, String name, RepositoryFormat format, RepositoryType type) {
    return new RepositoryRecord(
        id, name, format, type, format.id() + "-" + type.name().toLowerCase(),
        true, 1L, null, null, null, null, null, true, Map.of());
  }
}
