package com.github.klboke.kkrepo.server.maven;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.persistence.jdbc.api.AssetDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.ComponentDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.MetadataRebuildDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.ComponentRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.StagingItemRecord;
import com.github.klboke.kkrepo.protocol.maven.path.MavenPathParser;
import com.github.klboke.kkrepo.server.cache.AssetMetadataCache;
import com.github.klboke.kkrepo.server.cache.CachedAssetMetadata;
import com.github.klboke.kkrepo.server.runtime.BlobStorageRegistry;
import com.github.klboke.kkrepo.server.runtime.RepositoryExceptions;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import com.github.klboke.kkrepo.staging.ContentView;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/** The version list that a staging session serves before promotion. */
class MavenStagingMetadataTest {
  private static final String METADATA = "com/acme/demo/maven-metadata.xml";

  private final ComponentDao components = mock(ComponentDao.class);
  private final AssetMetadataCache cache = mock(AssetMetadataCache.class);
  private final MavenHostedService hosted = new MavenHostedService(
      mock(AssetDao.class), mock(BlobStorageRegistry.class), mock(MavenAssetWriter.class),
      new MavenMetadataService(components, mock(AssetDao.class), mock(MavenAssetWriter.class)),
      mock(MetadataRebuildDao.class), cache, false);
  private final RepositoryRuntime runtime = new RepositoryRuntime(
      1L, "maven-hosted", RepositoryFormat.MAVEN2, RepositoryType.HOSTED, "maven-hosted",
      true, 1L, "ALLOW", "RELEASE", "STRICT", true, null, null, null, null, null, List.of());

  @Test
  void mergesLiveAndStagedVersionsInMavenOrder() throws Exception {
    when(components.listByGa(1L, "com.acme", "demo")).thenReturn(List.of(
        new ComponentRecord(1L, 1L, RepositoryFormat.MAVEN2, "com.acme", "demo", "1.9",
            "jar", new byte[32], Map.of(), Instant.parse("2026-01-02T03:04:05Z"))));
    ContentView view = view(
        "com/acme/demo/1.10/demo-1.10.jar", "com/acme/demo/2.0/demo-2.0.jar.sha1",
        "com/acme/other/9.0/other-9.0.jar", "org/acme/demo/8.0/demo-8.0.jar");

    String xml = read(METADATA, view);

    assertTrue(xml.contains("<release>1.10</release>"), xml);
    assertTrue(xml.indexOf("<version>1.9</version>") < xml.indexOf("<version>1.10</version>"), xml);
    assertTrue(xml.contains("<lastUpdated>20260102030405</lastUpdated>"), xml);
    for (String foreign : List.of(">2.0<", ">9.0<", ">8.0<")) assertFalse(xml.contains(foreign), xml);
    assertEquals(sha1(xml), read(METADATA + ".sha1", view).trim());
    var head = hosted.get(runtime, new MavenPathParser().parsePath(METADATA), true, view);
    assertFalse(head.hasBody());
    assertEquals(xml.length(), head.contentLength());
  }

  @Test
  void anArtifactWithoutStagedFilesUsesTheLiveList() {
    when(cache.find(anyLong(), anyString(), any())).thenReturn(Optional.empty());
    ContentView view = view("com/acme/other/9.0/other-9.0.jar");
    for (String path : List.of(METADATA, "com/acme/demo/1.0-SNAPSHOT/maven-metadata.xml")) {
      assertThrows(RepositoryExceptions.NotFoundException.class, () -> read(path, view));
    }
  }

  private String read(String path, ContentView view) throws Exception {
    try (var body = hosted.get(
        runtime, new MavenPathParser().parsePath(path), false, view).body()) {
      return new String(body.readAllBytes(), StandardCharsets.UTF_8);
    }
  }

  private static String sha1(String content) throws Exception {
    return HexFormat.of().formatHex(
        MessageDigest.getInstance("SHA-1").digest(content.getBytes(StandardCharsets.UTF_8)));
  }

  private static ContentView view(String... paths) {
    return new ContentView() {
      @Override
      public Optional<CachedAssetMetadata> find(long repositoryId, String path) {
        return Optional.empty();
      }

      @Override
      public List<StagingItemRecord> items(long repositoryId) {
        return Arrays.stream(paths).map(path -> new StagingItemRecord(
            2L, 7L, repositoryId, RepositoryFormat.MAVEN2, path, new byte[32], "ADD", "STAGED",
            1L, 1L, "application/java-archive", 1L, "2".repeat(64), "3".repeat(32), "1".repeat(40),
            path, null, null, Map.of(), Instant.EPOCH, Instant.EPOCH)).toList();
      }
    };
  }
}
