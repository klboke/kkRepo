package com.github.klboke.kkrepo.server.r;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.persistence.jdbc.api.RRegistryDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.StagingDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.AssetBlobRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.StagingItemRecord;
import com.github.klboke.kkrepo.protocol.r.RPackageIndex;
import com.github.klboke.kkrepo.protocol.r.RPathParser;
import com.github.klboke.kkrepo.server.raw.RawHostedService;
import com.github.klboke.kkrepo.server.runtime.RepositoryExceptions;
import com.github.klboke.kkrepo.server.runtime.RepositoryResponse;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntimeRegistry;
import com.github.klboke.kkrepo.staging.StagingContentAdapter.StagedUpload;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.zip.GZIPInputStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Stages real source packages and reads the PACKAGES.gz an R client would download. */
class RStagingPublicationTest {
  private static final String INDEX = "src/contrib/PACKAGES.gz";

  private final RRegistryDao registry = mock(RRegistryDao.class);
  private final RawHostedService hosted = mock(RawHostedService.class);
  private final StagingDao staging = mock(StagingDao.class);
  private final RIndexBuilder indexBuilder = new RIndexBuilder(registry, mock(RAssetSupport.class));
  private final RepositoryRuntime runtime = new RepositoryRuntime(
      1L, "r-hosted", RepositoryFormat.R, RepositoryType.HOSTED, "r-hosted", true,
      1L, "ALLOW", null, null, true, null, 60, 60, true, null, List.of());
  private RService service;
  private RStagingContentAdapter adapter;

  @BeforeEach
  void setUp() {
    service = new RService(
        registry, mock(RPublishedSnapshotCache.class), new RSourcePackageInspector(),
        new RComponentFactory(), mock(RAssetSupport.class), indexBuilder,
        mock(RLeaseManager.class), mock(RProxyProjectionService.class),
        mock(RepositoryRuntimeRegistry.class), repositoryId -> false);
    adapter = new RStagingContentAdapter(hosted, service, new RSourcePackageInspector(), staging);
    when(hosted.storeStagedBlobFile(any(), anyString(), any(), any(), any(), any(), any()))
        .thenReturn(blob());
  }

  @Test
  void theStagedIndexListsOneEntryPerPackageAndPrefersTheNewestVersion() throws Exception {
    RRegistryDao.PackageRecord removed = live("gone", "1.0.0");
    // The live projection is streamed in package-name order.
    livePackages(List.of(live("demo", "1.0.0"), removed, live("zoo", "1.8.0")));
    StagedUpload newer = stage("demo", "2.0.0");
    StagedUpload brandNew = stage("fresh", "0.1.0");
    when(staging.listItems(4L)).thenReturn(List.of(
        item(1L, newer.logicalPath(), StagingDao.ITEM_ADD, newer.attributes()),
        item(2L, brandNew.logicalPath(), StagingDao.ITEM_ADD, brandNew.attributes()),
        item(3L, removed.path(), StagingDao.ITEM_DELETE, Map.of())));

    List<String> packages = index();

    // PACKAGES.gz is latest-only: publishing demo 2.0.0 must supersede demo 1.0.0.
    assertEquals(Set.of("demo 2.0.0", "fresh 0.1.0", "zoo 1.8.0"), Set.copyOf(packages));
    assertEquals(3, packages.size(), packages.toString());
    RepositoryResponse head = adapter.generatedMetadata(runtime, 4L, INDEX, true).orElseThrow();
    assertFalse(head.hasBody());
    assertTrue(head.contentLength() > 0);
  }

  @Test
  void anOlderStagedVersionDoesNotHideTheLiveRelease() throws Exception {
    livePackages(List.of(live("demo", "3.0.0"), live("zoo", "1.8.0")));
    StagedUpload older = stage("demo", "2.0.0");
    when(staging.listItems(4L)).thenReturn(List.of(
        item(1L, older.logicalPath(), StagingDao.ITEM_ADD, older.attributes())));

    assertEquals(List.of("demo 3.0.0", "zoo 1.8.0"), index());
  }

  @Test
  void onlyTheSourceIndexCanBeRenderedFromAStagingSession() {
    assertThrows(RepositoryExceptions.NotFoundException.class, () -> service.stagedPackagesIndex(
        runtime, null, List.of(), Set.of(), false));
    assertThrows(RepositoryExceptions.NotFoundException.class, () -> service.stagedPackagesIndex(
        runtime, new RPathParser().parse("src/contrib/demo_1.0.0.tar.gz"),
        List.of(), Set.of(), false));
  }

  @Test
  void aFailingPackageSourceIsReportedAsAnIndexBuildFailure() {
    IllegalStateException error = assertThrows(IllegalStateException.class,
        () -> indexBuilder.render(visitor -> {
          throw new UncheckedIOException(new IOException("cursor closed"));
        }));

    assertEquals("cursor closed", error.getCause().getMessage());
  }

  @Test
  void unsafePathsAreBadRequestsForWritesAndUnknownForReads() {
    String unsafe = "src/../contrib/demo_1.0.0.tar.gz";
    assertTrue(adapter.normalizePath(unsafe).isEmpty());
    assertTrue(adapter.generatedMetadata(
        runtime, 4L, "src/../contrib/PACKAGES.gz", false).isEmpty());
    assertThrows(RepositoryExceptions.BadRequestException.class, () -> adapter.stage(
        runtime, unsafe, new ByteArrayInputStream(new byte[] {1}), null, "alice", "127.0.0.1"));
    verify(staging, never()).listItems(anyLong());
    verify(hosted, never()).storeStagedBlobFile(any(), any(), any(), any(), any(), any(), any());
  }

  private StagedUpload stage(String name, String version) throws Exception {
    return adapter.stage(runtime, "src/contrib/" + name + "_" + version + ".tar.gz",
        new ByteArrayInputStream(RTestPackage.source(name, version)), "application/gzip",
        "alice", "127.0.0.1");
  }

  private List<String> index() throws Exception {
    try (GZIPInputStream gzip = new GZIPInputStream(
        adapter.generatedMetadata(runtime, 4L, INDEX, false).orElseThrow().body())) {
      return RPackageIndex.parse(gzip.readAllBytes()).stream()
          .map(entry -> entry.packageName() + " " + entry.version()).toList();
    }
  }

  private void livePackages(List<RRegistryDao.PackageRecord> rows) {
    doAnswer(call -> {
      Consumer<RRegistryDao.PackageRecord> visitor = call.getArgument(4);
      rows.forEach(visitor);
      return null;
    }).when(registry).visitPackages(
        eq(runtime.id()), eq("src/contrib"), eq("source"), eq("source"), any());
  }

  private static RRegistryDao.PackageRecord live(String name, String version) {
    String filename = name + "_" + version + ".tar.gz";
    return new RRegistryDao.PackageRecord(
        1L, 1L, "src/contrib", "source", "source", name, version,
        ("r1|" + version).getBytes(StandardCharsets.US_ASCII), "source", filename,
        "src/contrib/" + filename, Map.of("Package", name, "Version", version),
        "a".repeat(32), "b".repeat(64), "b".repeat(64), 12L, 1L, 2L,
        RRegistryDao.SOURCE_HOSTED, 1L, Instant.EPOCH, Instant.EPOCH, Instant.EPOCH);
  }

  private static StagingItemRecord item(
      long id, String path, String action, Map<String, Object> attributes) {
    return new StagingItemRecord(
        id, 4L, 1L, RepositoryFormat.R, path, new byte[32], action, "STAGED",
        1L, 1L, "application/gzip", 1L, "2".repeat(64), "3".repeat(32), "1".repeat(40),
        path, null, null, attributes, Instant.EPOCH, Instant.EPOCH);
  }

  private static AssetBlobRecord blob() {
    return new AssetBlobRecord(
        1L, 1L, "blob", new byte[32], "objects/blob", new byte[32], "1".repeat(40),
        "2".repeat(64), "3".repeat(32), 3L, "application/gzip", "alice", "127.0.0.1",
        Instant.EPOCH, Instant.EPOCH, Map.of());
  }
}
