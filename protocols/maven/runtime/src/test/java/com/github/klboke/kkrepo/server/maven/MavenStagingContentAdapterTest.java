package com.github.klboke.kkrepo.server.maven;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.persistence.jdbc.api.AssetDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.MetadataRebuildDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.AssetBlobRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.StagingItemRecord;
import com.github.klboke.kkrepo.server.cache.AssetMetadataCache;
import com.github.klboke.kkrepo.server.raw.RawHostedService;
import com.github.klboke.kkrepo.server.runtime.BlobStorageRegistry;
import com.github.klboke.kkrepo.server.runtime.RepositoryExceptions;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

class MavenStagingContentAdapterTest {
  private static final String JAR = "com/acme/demo/1.0/demo-1.0.jar";
  private static final String METADATA = "com/acme/demo/maven-metadata.xml";

  private final RawHostedService blobs = mock(RawHostedService.class);
  private final MavenAssetWriter writer = mock(MavenAssetWriter.class);
  private final MetadataRebuildDao rebuilds = mock(MetadataRebuildDao.class);
  private final MavenStagingContentAdapter adapter = new MavenStagingContentAdapter(
      blobs, new MavenHostedService(mock(AssetDao.class), mock(BlobStorageRegistry.class), writer,
          mock(MavenMetadataService.class), rebuilds, mock(AssetMetadataCache.class), false));

  @Test
  void stagesTheUploadedBytesAtTheCanonicalMavenPath() {
    AssetBlobRecord blob = blob();
    when(blobs.storeStagedBlob(
        any(), eq(JAR), any(), eq("application/java-archive"), eq("alice"), eq("127.0.0.1")))
        .thenReturn(blob);

    var upload = stage("/" + JAR, "jar").orElseThrow();

    assertEquals(JAR, upload.logicalPath());
    assertEquals(blob, upload.blob());
    assertEquals("application/java-archive", upload.contentType());
    assertThrows(RepositoryExceptions.NotFoundException.class, () -> adapter.normalizePath(""));
  }

  @Test
  void artifactMetadataAndItsChecksumsAreAcceptedAndDiscarded() {
    assertTrue(stage(METADATA, "<metadata><groupId>com.acme</groupId><artifactId>demo</artifactId>"
        + "</metadata>").isEmpty());
    assertTrue(stage(METADATA + ".sha1", "0".repeat(40)).isEmpty());
    verifyNoInteractions(blobs);
  }

  @Test
  void metadataThatTheServerCannotRebuildIsRefused() {
    String plugins = "<metadata><plugins><plugin><name>x</name><prefix>x</prefix>"
        + "<artifactId>x-maven-plugin</artifactId></plugin></plugins></metadata>";
    // The second path has a single segment, so it cannot belong to an artifact.
    for (String path : List.of("com/acme/maven-metadata.xml", "acme/maven-metadata.xml")) {
      assertEquals(HttpStatus.CONFLICT, assertThrows(ResponseStatusException.class,
          () -> stage(path, plugins)).getStatusCode());
    }
    assertThrows(RepositoryExceptions.BadRequestException.class, () -> stage(METADATA, "not xml"));
    assertThrows(RepositoryExceptions.BadRequestException.class,
        () -> stage(METADATA, " ".repeat(4 * 1024 * 1024 + 1)));
    InputStream broken = new InputStream() {
      @Override
      public int read() throws IOException {
        throw new IOException("connection reset");
      }
    };
    assertThrows(UncheckedIOException.class,
        () -> adapter.stage(runtime("ALLOW"), METADATA, broken, null, "alice", null));
    verifyNoInteractions(blobs);
  }

  @Test
  void currentPoliciesOfTheRepositoryRefuseAPath() {
    assertNull(adapter.refusal(runtime("ALLOW"), JAR, true));
    assertNull(adapter.refusal(runtime("ALLOW_ONCE"), JAR, false));
    assertTrue(adapter.refusal(runtime("ALLOW_ONCE"), JAR, true).contains("ALLOW_ONCE"));
    assertTrue(adapter.refusal(runtime("DENY"), JAR, false).contains(JAR));
    assertNotNull(adapter.refusal(runtime("ALLOW"), "not-a-layout.txt", false));
    assertNotNull(adapter.refusal(runtime("ALLOW"),
        "com/acme/demo/1.0-SNAPSHOT/demo-1.0-SNAPSHOT.jar", false));
  }

  @Test
  void promotionBindsTheBlobAndRequestsOneVersionListPerArtifact() {
    RepositoryRuntime runtime = runtime("ALLOW");
    AssetBlobRecord blob = blob();
    when(writer.linkBlob(eq(runtime), any(), eq(1L), argThat(path -> JAR.equals(path.path())),
        eq(blob), eq("application/java-archive"), eq(true))).thenReturn(true);

    assertTrue(adapter.publish(runtime, item(JAR), blob, true));
    List<StagingItemRecord> files =
        List.of(item(JAR + ".sha1"), item(JAR), item(JAR.replace(".jar", ".pom")));
    adapter.published(runtime, files);

    verify(rebuilds).enqueue(1L, MetadataRebuildScope.ga("com.acme", "demo"));
    verifyNoMoreInteractions(rebuilds);
    assertEquals(Set.of(METADATA), adapter.generatedPaths(files));
    assertEquals(Set.of(), adapter.generatedPaths(List.of(item(JAR + ".sha1"))));
  }

  private Optional<MavenStagingContentAdapter.StagedUpload> stage(String path, String body) {
    return adapter.stage(runtime("ALLOW"), path,
        new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8)), null, "alice", "127.0.0.1");
  }

  private static RepositoryRuntime runtime(String writePolicy) {
    return new RepositoryRuntime(
        1L, "maven-hosted", RepositoryFormat.MAVEN2, RepositoryType.HOSTED, "maven-hosted",
        true, 1L, writePolicy, "RELEASE", "STRICT", true, null, null, null, null, null, List.of());
  }

  private static StagingItemRecord item(String path) {
    return new StagingItemRecord(
        1L, 1L, 1L, RepositoryFormat.MAVEN2, path, new byte[32], "ADD", "STAGED",
        1L, 1L, "application/java-archive", 1L, "2".repeat(64), "3".repeat(32),
        "1".repeat(40), path, null, null, Map.of(), Instant.now(), Instant.now());
  }

  private static AssetBlobRecord blob() {
    return new AssetBlobRecord(
        1L, 1L, "blob", null, "objects/blob", null, "1".repeat(40),
        "2".repeat(64), "3".repeat(32), 1L, "application/java-archive", "alice",
        "127.0.0.1", Instant.EPOCH, Instant.EPOCH, Map.of());
  }
}
