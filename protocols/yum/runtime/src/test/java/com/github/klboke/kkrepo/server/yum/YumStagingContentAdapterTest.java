package com.github.klboke.kkrepo.server.yum;

import com.github.klboke.kkrepo.staging.StagingMetadataSnapshotCache;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.protocol.yum.RpmMetadata;
import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.persistence.jdbc.api.StagingDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.AssetBlobRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.StagingItemRecord;
import com.github.klboke.kkrepo.server.runtime.RepositoryResponse;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import com.github.klboke.kkrepo.server.raw.RawHostedService;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.GZIPInputStream;
import org.junit.jupiter.api.Test;

class YumStagingContentAdapterTest {
  private final RawHostedService hosted = mock(RawHostedService.class);
  private final YumService yumHosted = mock(YumService.class);
  private final StagingDao staging = mock(StagingDao.class);
  private final YumStagingContentAdapter adapter =
      new YumStagingContentAdapter(hosted, yumHosted, staging);
  private final RepositoryRuntime runtime = new RepositoryRuntime(
      1L, "yum-hosted", RepositoryFormat.YUM, RepositoryType.HOSTED, "yum-hosted", true,
      1L, "ALLOW", null, null, true, null, null, null, null, null, List.of());
  private final String path = "Packages/d/demo-1.0-1.x86_64.rpm";

  @Test
  void normalizesRepositoryPaths() {
    assertEquals(path, adapter.normalizePath("/" + path).orElseThrow());
    assertTrue(adapter.normalizePath("../etc/passwd").isEmpty());
  }

  @Test
  void promotionAndDeleteReplayTheYumWriter() {
    when(yumHosted.put(any(), any(), any(), any(), any(), any()))
        .thenReturn(RepositoryResponse.noBody(200));
    when(yumHosted.delete(any(), any())).thenReturn(RepositoryResponse.noBody(204));
    StagingItemRecord item = item();

    assertEquals("published", adapter.promote(
        runtime, item, () -> new ByteArrayInputStream(new byte[] {1}), "alice", "127.0.0.1")
        .orElseThrow());
    assertTrue(adapter.delete(runtime, path));
    verify(yumHosted).put(eq(runtime), eq(path), any(), eq("application/x-rpm"),
        eq("alice"), eq("127.0.0.1"));
    verify(yumHosted).delete(runtime, path);
  }

  @Test
  void rebuildsRepodataFromStagedRpmMetadata() throws Exception {
    RpmMetadata metadata = RpmMetadata.fallback(
        new com.github.klboke.kkrepo.protocol.yum.RpmCoordinate("demo", "1.0", "1", "x86_64"), Instant.EPOCH);
    Map<String, Object> attributes = new LinkedHashMap<>();
    attributes.put(YumStagingContentAdapter.RPM_ATTRIBUTES, metadata.toAttributes());
    when(yumHosted.liveAssets(any())).thenReturn(List.of());
    when(staging.listItems(5L)).thenReturn(List.of(item(attributes)));

    RepositoryResponse repomd = adapter.generatedMetadata(
        runtime, 5L, "repodata/repomd.xml", false).orElseThrow();
    String repomdXml = new String(repomd.body().readAllBytes(), StandardCharsets.UTF_8);

    java.util.regex.Matcher matcher = java.util.regex.Pattern
        .compile("href=\"(repodata/[^\"]+primary\\.xml\\.gz)\"")
        .matcher(repomdXml);
    assertTrue(matcher.find(), repomdXml);
    String primaryPath = matcher.group(1);

    RepositoryResponse primary = adapter.generatedMetadata(
        runtime, 5L, primaryPath, false).orElseThrow();
    String primaryXml;
    try (GZIPInputStream gzip = new GZIPInputStream(primary.body())) {
      primaryXml = new String(gzip.readAllBytes(), StandardCharsets.UTF_8);
    }
    assertTrue(primaryXml.contains("demo-1.0-1.x86_64.rpm"), primaryXml);
    assertTrue(primaryXml.contains("<package type=\"rpm\">"), primaryXml);
  }

  @Test
  void reusesOneRenderedSnapshotForRepomdFilesAndHeadRequests() throws Exception {
    RpmMetadata metadata = RpmMetadata.fallback(
        new com.github.klboke.kkrepo.protocol.yum.RpmCoordinate("demo", "1.0", "1", "x86_64"), Instant.EPOCH);
    Map<String, Object> attributes = new LinkedHashMap<>();
    attributes.put(YumStagingContentAdapter.RPM_ATTRIBUTES, metadata.toAttributes());
    when(yumHosted.liveAssets(any())).thenReturn(List.of());
    when(staging.listItems(5L)).thenReturn(List.of(item(attributes)));
    com.github.klboke.kkrepo.server.cache.AssetMetadataCache assetMetadata = mock(
        com.github.klboke.kkrepo.server.cache.AssetMetadataCache.class);
    YumStagingContentAdapter cached = new YumStagingContentAdapter(
        hosted, yumHosted, staging,
        new com.github.klboke.kkrepo.staging.StagingMetadataSnapshotCache(
            new com.github.klboke.kkrepo.server.support.InMemoryVersionWatermark(),
            assetMetadata, true, 60, 100));

    RepositoryResponse repomd = cached.generatedMetadata(
        runtime, 5L, "repodata/repomd.xml", false).orElseThrow();
    String repomdXml = new String(repomd.body().readAllBytes(), StandardCharsets.UTF_8);
    java.util.regex.Matcher matcher = java.util.regex.Pattern
        .compile("href=\"(repodata/[^\"]+primary\\.xml\\.gz)\"")
        .matcher(repomdXml);
    assertTrue(matcher.find(), repomdXml);
    RepositoryResponse head = cached.generatedMetadata(
        runtime, 5L, matcher.group(1), true).orElseThrow();

    assertTrue(head.body() == null || head.contentLength() == 0);
    // One catalog read and one render for the whole root, reused by the HEAD and payload file.
    verify(yumHosted, org.mockito.Mockito.times(1)).liveAssets(any());
    verify(staging, org.mockito.Mockito.times(1)).listItems(5L);
  }

  @Test
  void leavesLiveRepodataAloneWhenNothingIsStaged() {
    when(yumHosted.liveAssets(any())).thenReturn(List.of());
    when(staging.listItems(5L)).thenReturn(List.of());
    assertTrue(adapter.generatedMetadata(runtime, 5L, "repodata/repomd.xml", false).isEmpty());
  }

  @Test
  void nonRpmContentIsStagedWithoutRpmInspection() {
    when(hosted.storeStagedBlob(any(), any(), any(), any(), any(), any(), any()))
        .thenReturn(blob());

    var upload = adapter.stage(runtime, "repodata/repomd.xml",
        new ByteArrayInputStream("<repomd/>".getBytes(StandardCharsets.UTF_8)),
        "application/xml", "alice", "127.0.0.1");

    assertEquals("repodata/repomd.xml", upload.logicalPath());
    assertEquals(Map.of(), upload.attributes());
    verify(hosted).storeStagedBlob(eq(runtime), eq("repodata/repomd.xml"), any(), eq("application/xml"),
        any(), eq("alice"), eq("127.0.0.1"));
  }

  @Test
  void anUnparsableRpmIsRejectedWithoutStoringIt() {
    java.io.InputStream broken = new ByteArrayInputStream("not an rpm".getBytes(StandardCharsets.UTF_8));

    // The RPM reader rejects a body without a valid header before anything is stored.
    org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
        () -> adapter.stage(runtime, path, broken, "application/x-rpm", "alice", "127.0.0.1"));
    verify(hosted, org.mockito.Mockito.never())
        .storeStagedBlobFile(any(), any(), any(), any(), any(), any(), any());
  }

  @Test
  void stagedItemsOutsideTheRequestedRootDoNotLeakIntoRepodata() {
    RpmMetadata metadata = RpmMetadata.fallback(
        new com.github.klboke.kkrepo.protocol.yum.RpmCoordinate("demo", "1.0", "1", "x86_64"), Instant.EPOCH);
    Map<String, Object> attributes = new LinkedHashMap<>();
    attributes.put(YumStagingContentAdapter.RPM_ATTRIBUTES, metadata.toAttributes());
    when(yumHosted.liveAssets(any())).thenReturn(List.of());
    when(staging.listItems(5L)).thenReturn(List.of(
        // Other repository, other format, other root and an item without RPM metadata.
        item(attributes, "Packages/d/demo-1.0-1.x86_64.rpm", 2L, RepositoryFormat.YUM),
        item(attributes, "Packages/d/demo-1.0-1.x86_64.rpm", 1L, RepositoryFormat.MAVEN2),
        item(Map.of(), "Packages/d/other-1.0-1.x86_64.rpm", 1L, RepositoryFormat.YUM)));

    assertTrue(adapter.generatedMetadata(runtime, 5L, "repodata/repomd.xml", false).isEmpty());
  }

  @Test
  void unknownRepodataFilesAndNonRepodataPathsProduceNoResponse() {
    RpmMetadata metadata = RpmMetadata.fallback(
        new com.github.klboke.kkrepo.protocol.yum.RpmCoordinate("demo", "1.0", "1", "x86_64"), Instant.EPOCH);
    Map<String, Object> attributes = new LinkedHashMap<>();
    attributes.put(YumStagingContentAdapter.RPM_ATTRIBUTES, metadata.toAttributes());
    when(yumHosted.liveAssets(any())).thenReturn(List.of());
    when(staging.listItems(5L)).thenReturn(List.of(item(attributes)));

    assertTrue(adapter.generatedMetadata(runtime, 5L, "repodata/missing.xml", false).isEmpty());
    assertTrue(adapter.generatedMetadata(runtime, 5L, "Packages/d/demo-1.0-1.x86_64.rpm", false)
        .isEmpty());
    // There is no repository root to derive from this path.
    assertTrue(adapter.generatedMetadata(runtime, 5L, "repodata/", false).isEmpty());
  }

  @Test
  void stagingPathsThatEscapeOrAreEmptyAreRejected() {
    assertTrue(adapter.normalizePath("").isEmpty());
    assertTrue(adapter.normalizePath("   ").isEmpty());
    assertTrue(adapter.normalizePath("Packages/../../etc/passwd").isEmpty());
    assertEquals("Packages/d/demo.rpm", adapter.normalizePath("  /Packages/d/demo.rpm  ").orElseThrow());
  }

  @Test
  void deleteReportsTheYumWriterOutcome() {
    when(yumHosted.delete(any(), any())).thenReturn(RepositoryResponse.noBody(404));

    assertTrue(!adapter.delete(runtime, path));
  }

  private StagingItemRecord item(
      Map<String, Object> attributes, String logicalPath, long repositoryId,
      RepositoryFormat format) {
    return new StagingItemRecord(
        1L, 5L, repositoryId, format, logicalPath, new byte[32], "ADD", "STAGED",
        1L, 1L, "application/x-rpm", 1L, "2".repeat(64), "3".repeat(32), "1".repeat(40),
        logicalPath, null, null, attributes, Instant.now(), Instant.now());
  }

  private StagingItemRecord item() {
    return item(Map.of());
  }

  private StagingItemRecord item(Map<String, Object> attributes) {
    return new StagingItemRecord(
        1L, 1L, 1L, RepositoryFormat.YUM, path, new byte[32], "ADD", "STAGED",
        1L, 1L, "application/x-rpm", 1L, "2".repeat(64), "3".repeat(32), "1".repeat(40),
        path, null, null, attributes, Instant.now(), Instant.now());
  }



  private static AssetBlobRecord blob() {
    Instant now = Instant.now();
    return new AssetBlobRecord(
        1L, 1L, "blob", new byte[32], "objects/blob", new byte[32], "1".repeat(40),
        "2".repeat(64), "3".repeat(32), 1L, "application/x-rpm", "alice", "127.0.0.1",
        now, now, Map.of());
  }

  @Test
  void aStagedRpmKeepsItsHeaderAndSupersedesOrRemovesLivePackages() throws Exception {
    when(hosted.storeStagedBlobFile(any(), any(), any(), any(), any(), any(), any()))
        .thenReturn(blob());
    String staged = "packages/demo-1.2.3-4.x86_64.rpm";
    var upload = adapter.stage(runtime, "/" + staged,
        new ByteArrayInputStream(YumTestFixtures.rpmFixture()), "application/x-rpm",
        "alice", "127.0.0.1");
    assertEquals(staged, upload.logicalPath());
    when(yumHosted.liveAssets(any())).thenReturn(List.of(
        live(staged, "demo", "d"), live("packages/kept-1.0-1.x86_64.rpm", "kept", "e"),
        live("packages/gone-1.0-1.x86_64.rpm", "gone", "f")));
    when(staging.listItems(5L)).thenReturn(List.of(
        item(upload.attributes(), staged, 1L, RepositoryFormat.YUM),
        deletion("packages/gone-1.0-1.x86_64.rpm")));

    String primary = primaryXml();

    assertTrue(primary.contains("packages=\"2\""), primary);
    assertTrue(primary.contains("<description>Demo package description</description>"), primary);
    assertTrue(primary.contains("2".repeat(64)), primary);
    assertTrue(!primary.contains("d".repeat(64)), primary);
    assertTrue(primary.contains("e".repeat(64)), primary);
    assertTrue(!primary.contains("f".repeat(64)), primary);
  }

  @Test
  void aStagedDeletionAloneRegeneratesRepodata() throws Exception {
    when(yumHosted.liveAssets(any())).thenReturn(List.of(
        live("packages/gone-1.0-1.x86_64.rpm", "gone", "f")));
    when(staging.listItems(5L)).thenReturn(List.of(deletion("packages/gone-1.0-1.x86_64.rpm")));

    assertTrue(primaryXml().contains("packages=\"0\""));
  }

  @Test
  void eachRepodataRootOnlyListsItsOwnPackages() throws Exception {
    RepositoryRuntime nested = mock(RepositoryRuntime.class);
    when(nested.id()).thenReturn(1L);
    when(nested.yumRepodataDepth()).thenReturn(1);
    when(yumHosted.liveAssets(any())).thenReturn(List.of(
        live("el9/kept-1.0-1.x86_64.rpm", "kept", "e"),
        live("el8/other-1.0-1.x86_64.rpm", "other", "f")));
    Map<String, Object> attributes = Map.of(YumStagingContentAdapter.RPM_ATTRIBUTES,
        RpmMetadata.fallback(new com.github.klboke.kkrepo.protocol.yum.RpmCoordinate(
            "demo", "1.0", "1", "x86_64"), Instant.EPOCH).toAttributes());
    when(staging.listItems(5L)).thenReturn(List.of(
        item(attributes, "el9/demo-1.0-1.x86_64.rpm", 1L, RepositoryFormat.YUM),
        item(attributes, "el8/demo-1.0-1.x86_64.rpm", 1L, RepositoryFormat.YUM)));

    String primary = primaryXml(nested, "el9/");

    assertTrue(primary.contains("packages=\"2\""), primary);
    // Locations are relative to the directory holding repodata/.
    assertTrue(primary.contains("href=\"kept-1.0-1.x86_64.rpm\""), primary);
    assertTrue(primary.contains("href=\"demo-1.0-1.x86_64.rpm\""), primary);
    assertTrue(!primary.contains("other"), primary);
  }

  @Test
  void anInterruptedOrMisplacedRpmUploadStagesNothing() {
    for (Map.Entry<String, java.io.InputStream> upload : List.of(
        Map.entry("../demo.rpm", (java.io.InputStream) new ByteArrayInputStream(new byte[0])),
        Map.entry(path, brokenStream()))) {
      assertThrows(
          com.github.klboke.kkrepo.server.runtime.RepositoryExceptions.BadRequestException.class,
          () -> adapter.stage(runtime, upload.getKey(), upload.getValue(), "application/x-rpm",
              "alice", "127.0.0.1"));
    }
    org.mockito.Mockito.verifyNoInteractions(hosted);
  }

  private String primaryXml() throws Exception {
    return primaryXml(runtime, "");
  }

  private String primaryXml(RepositoryRuntime repository, String root) throws Exception {
    String repomd = new String(adapter.generatedMetadata(
        repository, 5L, root + "repodata/repomd.xml", false).orElseThrow().body().readAllBytes(),
        StandardCharsets.UTF_8);
    java.util.regex.Matcher matcher = java.util.regex.Pattern
        .compile("href=\"(repodata/[^\"]+primary\\.xml\\.gz)\"").matcher(repomd);
    assertTrue(matcher.find(), repomd);
    try (GZIPInputStream gzip = new GZIPInputStream(adapter.generatedMetadata(
        repository, 5L, root + matcher.group(1), false).orElseThrow().body())) {
      return new String(gzip.readAllBytes(), StandardCharsets.UTF_8);
    }
  }

  private static YumService.RpmAsset live(String path, String name, String digest) {
    return new YumService.RpmAsset(path, RpmMetadata.fallback(
        new com.github.klboke.kkrepo.protocol.yum.RpmCoordinate(name, "1.0", "1", "x86_64"),
        Instant.EPOCH), digest.repeat(64), 1L, Instant.EPOCH);
  }

  private static StagingItemRecord deletion(String path) {
    return new StagingItemRecord(
        3L, 5L, 1L, RepositoryFormat.YUM, path, new byte[32], "DELETE", "STAGED",
        1L, null, null, null, null, null, null, null, null, null, Map.of(),
        Instant.EPOCH, Instant.EPOCH);
  }

  /** A blob whose object-store connection breaks while the replay finishes reading it. */
  private static java.io.InputStream brokenStream() {
    return new java.io.ByteArrayInputStream(new byte[] {1}) {
      @Override
      public void close() throws java.io.IOException {
        throw new java.io.IOException("connection reset");
      }
    };
  }
}
