package com.github.klboke.kkrepo.server.r;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.persistence.jdbc.api.RRegistryDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.StagingDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.StagingItemRecord;
import com.github.klboke.kkrepo.server.runtime.RepositoryResponse;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import com.github.klboke.kkrepo.server.raw.RawHostedService;
import java.io.ByteArrayInputStream;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class RStagingContentAdapterTest {
  private final RawHostedService hosted = mock(RawHostedService.class);
  private final RService rHosted = mock(RService.class);
  private final StagingDao staging = mock(StagingDao.class);
  private final RStagingContentAdapter adapter = new RStagingContentAdapter(
      hosted, rHosted, mock(RSourcePackageInspector.class), staging);
  private final RepositoryRuntime runtime = new RepositoryRuntime(
      1L, "r-hosted", RepositoryFormat.R, RepositoryType.HOSTED, "r-hosted", true,
      1L, "ALLOW", null, null, true, null, null, null, null, null, List.of());
  private final String path = "src/contrib/demo_1.0.0.tar.gz";

  @Test
  void acceptsSourcePackagesAndTheIndex() {
    assertTrue(adapter.normalizePath(path).isPresent());
    assertEquals("src/contrib/PACKAGES.gz",
        adapter.normalizePath("src/contrib/PACKAGES.gz").orElseThrow());
    assertTrue(adapter.normalizePath("other/file.txt").isEmpty());
  }

  @Test
  void promotionAndDeleteReplayTheRWriter() {
    when(rHosted.put(any(), any(), any(), any(), any(), any()))
        .thenReturn(RepositoryResponse.noBody(200));
    when(rHosted.delete(any(), any(), any(), eq(false)))
        .thenReturn(RepositoryResponse.noBody(204));
    StagingItemRecord item = item();

    assertEquals("published", adapter.promote(
        runtime, item, () -> new ByteArrayInputStream(new byte[] {1}), "alice", "127.0.0.1")
        .orElseThrow());
    assertTrue(adapter.delete(runtime, path));
    verify(rHosted).put(eq(runtime), eq(path), any(), any(), eq("alice"), eq("127.0.0.1"));
    verify(rHosted).delete(runtime, path, "staging promotion", false);
  }

  @Test
  @SuppressWarnings("unchecked")
  void rendersTheIndexFromStagedPackageAttributes() {
    Map<String, Object> descriptor = new LinkedHashMap<>();
    descriptor.put("name", "demo");
    descriptor.put("version", "1.0.0");
    descriptor.put("filename", "demo_1.0.0.tar.gz");
    descriptor.put("md5", "a".repeat(32));
    descriptor.put("sha256", "b".repeat(64));
    descriptor.put("size", 42);
    descriptor.put("controlFields", Map.of("Package", "demo", "Version", "1.0.0"));
    Map<String, Object> attributes = Map.of("rPackage", descriptor);
    StagingItemRecord staged = new StagingItemRecord(
        1L, 1L, 1L, RepositoryFormat.R, path, new byte[32], "ADD", "STAGED",
        1L, 1L, "application/gzip", 1L, "2".repeat(64), "3".repeat(32), "1".repeat(40),
        path, null, null, attributes, Instant.now(), Instant.now());
    when(staging.listItems(4L)).thenReturn(List.of(staged));
    when(rHosted.stagedPackagesIndex(any(), any(), any(), any(), anyBoolean()))
        .thenReturn(RepositoryResponse.noBody(200));

    assertTrue(adapter.generatedMetadata(
        runtime, 4L, "src/contrib/PACKAGES.gz", false).isPresent());

    org.mockito.ArgumentCaptor<List<RRegistryDao.PackageRecord>> records =
        org.mockito.ArgumentCaptor.forClass(List.class);
    verify(rHosted).stagedPackagesIndex(
        eq(runtime), any(), records.capture(), eq(Set.<String>of()), eq(false));
    assertEquals("demo", records.getValue().getFirst().packageName());
    assertEquals(path, records.getValue().getFirst().path());
  }

  @Test
  void leavesLiveIndexAloneWhenNothingIsStaged() {
    when(staging.listItems(4L)).thenReturn(List.of());
    assertTrue(adapter.generatedMetadata(
        runtime, 4L, "src/contrib/PACKAGES.gz", false).isEmpty());
  }

  @Test
  void stageInspectsSourcePackagesAndStoresTheFile() throws Exception {
    RSourcePackageInspector inspector = mock(RSourcePackageInspector.class);
    RStagingContentAdapter withInspector = new RStagingContentAdapter(
        hosted, rHosted, inspector, staging);
    RSourcePackageInspector.InspectedPackage inspected =
        mock(RSourcePackageInspector.InspectedPackage.class);
    com.github.klboke.kkrepo.protocol.r.RPackageMetadata metadata =
        mock(com.github.klboke.kkrepo.protocol.r.RPackageMetadata.class);
    when(inspector.inspect(any(), any())).thenReturn(inspected);
    when(inspected.file()).thenReturn(java.nio.file.Path.of("demo_1.0.0.tar.gz"));
    when(inspected.filename()).thenReturn("demo_1.0.0.tar.gz");
    when(inspected.metadata()).thenReturn(metadata);
    when(metadata.packageName()).thenReturn("demo");
    when(metadata.version()).thenReturn("1.0.0");
    when(metadata.indexFields(any(), any())).thenReturn(Map.of("Package", "demo"));
    when(inspected.md5()).thenReturn("a".repeat(32));
    when(inspected.sha256()).thenReturn("b".repeat(64));
    when(inspected.size()).thenReturn(42L);
    when(hosted.storeStagedBlobFile(any(), any(), any(), any(), any(), any(), any()))
        .thenReturn(mock(com.github.klboke.kkrepo.persistence.jdbc.api.model.AssetBlobRecord.class));

    var upload = withInspector.stage(runtime, path,
        new ByteArrayInputStream(new byte[] {1}), "application/gzip", "alice", "127.0.0.1");

    assertEquals(path, upload.logicalPath());
    assertEquals("demo", ((Map<?, ?>) upload.attributes().get("rPackage")).get("name"));
    verify(hosted).storeStagedBlobFile(eq(runtime), eq(path), any(), eq("application/gzip"),
        eq(Map.of()), eq("alice"), eq("127.0.0.1"));
    verify(inspected).close();
  }

  @Test
  void stageRejectsMalformedAndNonSourcePaths() {
    assertThrows(
        com.github.klboke.kkrepo.server.runtime.RepositoryExceptions.BadRequestException.class,
        () -> adapter.stage(runtime, "other/file.txt", new ByteArrayInputStream(new byte[] {1}),
            "application/gzip", "alice", "127.0.0.1"));
    assertThrows(
        com.github.klboke.kkrepo.server.runtime.RepositoryExceptions.BadRequestException.class,
        () -> adapter.stage(runtime, "bad%", new ByteArrayInputStream(new byte[] {1}),
            "application/gzip", "alice", "127.0.0.1"));
  }

  @Test
  void supportsOnlyRRepositories() {
    assertTrue(adapter.supports(RepositoryFormat.R));
    assertFalse(adapter.supports(RepositoryFormat.PYPI));
  }

  @Test
  void deleteReportsMissingLivePaths() {
    when(rHosted.delete(any(), any(), any(), eq(false)))
        .thenReturn(RepositoryResponse.noBody(404));

    assertFalse(adapter.delete(runtime, path));
  }

  @Test
  void indexIsLeftAloneForPathsThatAreNotPackagesGzip() {
    assertTrue(adapter.generatedMetadata(runtime, 4L, path, false).isEmpty());
    assertTrue(adapter.generatedMetadata(runtime, 4L, "other/file.txt", false).isEmpty());
    verifyNoInteractions(staging);
  }

  @Test
  void rendersTheIndexForDeletedOnlySessions() {
    String deleted = "src/contrib/old_1.0.0.tar.gz";
    when(staging.listItems(4L)).thenReturn(List.of(
        item(1L, RepositoryFormat.R, deleted, StagingDao.ITEM_DELETE, Map.of(), Instant.now())));
    when(rHosted.stagedPackagesIndex(any(), any(), any(), any(), anyBoolean()))
        .thenReturn(RepositoryResponse.noBody(200));

    assertTrue(adapter.generatedMetadata(
        runtime, 4L, "src/contrib/PACKAGES.gz", true).isPresent());

    verify(rHosted).stagedPackagesIndex(
        eq(runtime), any(), eq(List.of()), eq(Set.of(deleted)), eq(true));
  }

  @Test
  void indexSkipsForeignIncompleteAndMalformedStagedItems() {
    String deleted = "src/contrib/old_1.0.0.tar.gz";
    Map<String, Object> minimal = Map.of("rPackage", Map.of(
        "name", "minimal", "version", "2.0.0", "filename", "minimal_2.0.0.tar.gz",
        "size", "large", "controlFields", "not-a-map"));
    when(staging.listItems(4L)).thenReturn(List.of(
        item(2L, RepositoryFormat.R, path, "ADD", packageAttributes("foreign", "1.0.0"), Instant.now()),
        item(1L, RepositoryFormat.PYPI, path, "ADD", packageAttributes("pypi", "1.0.0"), Instant.now()),
        item(1L, RepositoryFormat.R, deleted, StagingDao.ITEM_DELETE, Map.of(), Instant.now()),
        item(1L, RepositoryFormat.R, path, "ADD", packageAttributes(null, "1.0.0"), Instant.now()),
        item(1L, RepositoryFormat.R, path, "ADD", packageAttributes("demo", null), Instant.now()),
        item(1L, RepositoryFormat.R, path, "ADD", Map.of("rPackage", Map.of(
            "name", "demo", "version", "1.0.0")), Instant.now()),
        item(1L, RepositoryFormat.R, path, "ADD", minimal, null)));
    when(rHosted.stagedPackagesIndex(any(), any(), any(), any(), anyBoolean()))
        .thenReturn(RepositoryResponse.noBody(200));

    assertTrue(adapter.generatedMetadata(
        runtime, 4L, "src/contrib/PACKAGES.gz", false).isPresent());

    @SuppressWarnings("unchecked")
    org.mockito.ArgumentCaptor<List<RRegistryDao.PackageRecord>> records =
        org.mockito.ArgumentCaptor.forClass(List.class);
    verify(rHosted).stagedPackagesIndex(
        eq(runtime), any(), records.capture(), eq(Set.of(deleted)), eq(false));
    assertEquals(1, records.getValue().size());
    RRegistryDao.PackageRecord record = records.getValue().getFirst();
    assertEquals("minimal", record.packageName());
    assertEquals(0L, record.size());
    assertNull(record.identity());
    assertNotNull(record.createdAt());
  }

  private StagingItemRecord item() {
    return new StagingItemRecord(
        1L, 1L, 1L, RepositoryFormat.R, path, new byte[32], "ADD", "STAGED",
        1L, 1L, "application/gzip", 1L, "2".repeat(64), "3".repeat(32), "1".repeat(40),
        path, null, null, Map.of(), Instant.now(), Instant.now());
  }

  private StagingItemRecord item(
      long repositoryId,
      RepositoryFormat format,
      String logicalPath,
      String action,
      Map<String, Object> attributes,
      Instant createdAt) {
    return new StagingItemRecord(
        1L, 4L, repositoryId, format, logicalPath, new byte[32], action, "STAGED",
        1L, 1L, "application/gzip", 1L, "2".repeat(64), "3".repeat(32), "1".repeat(40),
        logicalPath, null, null, attributes, createdAt, Instant.now());
  }

  private static Map<String, Object> packageAttributes(String name, String version) {
    Map<String, Object> descriptor = new LinkedHashMap<>();
    descriptor.put("name", name);
    descriptor.put("version", version);
    descriptor.put("filename", "demo_1.0.0.tar.gz");
    descriptor.put("md5", "a".repeat(32));
    descriptor.put("sha256", "b".repeat(64));
    descriptor.put("size", 42);
    descriptor.put("controlFields", Map.of("Package", "demo"));
    return Map.of("rPackage", descriptor);
  }
}
