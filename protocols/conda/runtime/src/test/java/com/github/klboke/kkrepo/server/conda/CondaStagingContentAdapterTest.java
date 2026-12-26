package com.github.klboke.kkrepo.server.conda;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.persistence.jdbc.api.CondaRegistryDao;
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

class CondaStagingContentAdapterTest {
  private final RawHostedService hosted = mock(RawHostedService.class);
  private final CondaService condaHosted = mock(CondaService.class);
  private final CondaArchiveInspector inspector = mock(CondaArchiveInspector.class);
  private final StagingDao staging = mock(StagingDao.class);
  private final CondaStagingContentAdapter adapter =
      new CondaStagingContentAdapter(hosted, condaHosted, inspector, staging);
  private final RepositoryRuntime runtime = new RepositoryRuntime(
      1L, "conda-hosted", RepositoryFormat.CONDA, RepositoryType.HOSTED, "conda-hosted",
      true, 1L, "ALLOW", null, null, true, null, null, null, null, null, List.of());
  private final String path = "noarch/demo-1.0-py_0.conda";

  @Test
  void acceptsPackageAndRepodataPaths() {
    assertTrue(adapter.normalizePath(path).isPresent());
    assertTrue(adapter.normalizePath("main/noarch/repodata.json").isPresent());
    assertTrue(adapter.normalizePath("other/file.txt").isEmpty());
  }

  @Test
  void promotionAndDeleteReplayTheCondaWriter() {
    when(condaHosted.put(any(), any(), any(), any(), any(), any()))
        .thenReturn(RepositoryResponse.created());
    when(condaHosted.delete(any(), any())).thenReturn(RepositoryResponse.noBody(204));
    StagingItemRecord item = item();
    assertEquals("published", adapter.promote(
        runtime, item, () -> new ByteArrayInputStream(new byte[] {1}), "alice", "127.0.0.1")
        .orElseThrow());
    assertTrue(adapter.delete(runtime, path));
    verify(condaHosted).put(eq(runtime), eq(path), any(), any(), eq("alice"), eq("127.0.0.1"));
    verify(condaHosted).delete(runtime, path);
  }

  @Test
  @SuppressWarnings("unchecked")
  void servesRepodataFromStagedPackages() {
    String packagePath = "main/noarch/demo-1.0-py_0.conda";
    Map<String, Object> metadata = new LinkedHashMap<>();
    metadata.put("name", "demo");
    metadata.put("version", "1.0");
    metadata.put("build", "py_0");
    metadata.put("depends", List.of("python >=3.9"));
    Map<String, Object> descriptor = new LinkedHashMap<>();
    descriptor.put("filename", "demo-1.0-py_0.conda");
    descriptor.put("archiveFormat", "conda");
    descriptor.put("name", "demo");
    descriptor.put("version", "1.0");
    descriptor.put("build", "py_0");
    descriptor.put("buildNumber", 0);
    descriptor.put("metadata", metadata);
    descriptor.put("md5", "a".repeat(32));
    descriptor.put("sha256", "b".repeat(64));
    descriptor.put("size", 10);
    StagingItemRecord staged = new StagingItemRecord(
        1L, 1L, 1L, RepositoryFormat.CONDA, packagePath, new byte[32], "ADD", "STAGED",
        1L, 1L, "application/octet-stream", 1L, "2".repeat(64), "3".repeat(32),
        "1".repeat(40), packagePath, null, null,
        Map.of("condaPackage", descriptor), Instant.now(), Instant.now());
    when(staging.listItems(6L)).thenReturn(List.of(staged));
    when(condaHosted.stagedRepodata(any(), any(), any(), any(), anyBoolean()))
        .thenReturn(RepositoryResponse.noBody(200));

    assertTrue(adapter.generatedMetadata(
        runtime, 6L, "main/noarch/repodata.json", false).isPresent());

    org.mockito.ArgumentCaptor<List<CondaRegistryDao.PackageRecord>> records =
        org.mockito.ArgumentCaptor.forClass(List.class);
    verify(condaHosted).stagedRepodata(
        eq(runtime), any(), records.capture(), eq(Set.of()), eq(false));
    assertEquals("demo", records.getValue().getFirst().name());
    assertEquals("noarch", records.getValue().getFirst().subdir());
  }

  @Test
  void leavesLiveRepodataAloneWhenNothingIsStaged() {
    when(staging.listItems(6L)).thenReturn(List.of());
    assertTrue(adapter.generatedMetadata(
        runtime, 6L, "main/noarch/repodata.json", false).isEmpty());
  }

  @Test
  void repodataIgnoresItemsThatBelongElsewhereAndRecordsDeletions() {
    StagingItemRecord otherRepository = staged("main/noarch/other-1.0-py_0.conda", 2L,
        RepositoryFormat.CONDA, "ADD", Map.of());
    StagingItemRecord otherFormat = staged("main/noarch/other-1.0-py_0.conda", 1L,
        RepositoryFormat.MAVEN2, "ADD", Map.of());
    StagingItemRecord otherSubdir = staged("main/linux-64/other-1.0-py_0.conda", 1L,
        RepositoryFormat.CONDA, "ADD", Map.of());
    StagingItemRecord noDescriptor = staged("main/noarch/bare-1.0-py_0.conda", 1L,
        RepositoryFormat.CONDA, "ADD", Map.of());
    StagingItemRecord notAPackage = staged("main/noarch/repodata.json", 1L,
        RepositoryFormat.CONDA, "ADD", Map.of());
    StagingItemRecord deleted = staged("main/noarch/gone-1.0-py_0.conda", 1L,
        RepositoryFormat.CONDA, "DELETE", Map.of());
    when(staging.listItems(6L)).thenReturn(List.of(
        otherRepository, otherFormat, otherSubdir, noDescriptor, notAPackage, deleted));
    when(condaHosted.stagedRepodata(any(), any(), any(), any(), anyBoolean()))
        .thenReturn(RepositoryResponse.noBody(200));

    assertTrue(adapter.generatedMetadata(runtime, 6L, "main/noarch/repodata.json", false)
        .isPresent());

    org.mockito.ArgumentCaptor<List<CondaRegistryDao.PackageRecord>> records =
        org.mockito.ArgumentCaptor.forClass(List.class);
    verify(condaHosted).stagedRepodata(
        eq(runtime), any(), records.capture(), eq(Set.of("gone-1.0-py_0.conda")), eq(false));
    assertTrue(records.getValue().isEmpty());
  }

  @Test
  void deletionsAloneStillRegenerateTheStagedRepodata() {
    when(staging.listItems(6L)).thenReturn(List.of(
        staged("main/noarch/gone-1.0-py_0.conda", 1L, RepositoryFormat.CONDA, "DELETE", Map.of())));
    when(condaHosted.stagedRepodata(any(), any(), any(), any(), anyBoolean()))
        .thenReturn(RepositoryResponse.noBody(200));

    assertTrue(adapter.generatedMetadata(runtime, 6L, "main/noarch/repodata.json", true)
        .isPresent());
  }

  @Test
  void nonRepodataAndUnparsablePathsProduceNoMetadata() {
    when(staging.listItems(6L)).thenReturn(List.of(item()));

    assertTrue(adapter.generatedMetadata(runtime, 6L, path, false).isEmpty());
    assertTrue(adapter.generatedMetadata(runtime, 6L, "main/repodata.json", false).isEmpty());
    assertTrue(adapter.generatedMetadata(runtime, 6L, "main/noarch/", false).isEmpty());
  }

  @Test
  void descriptorsWithoutOptionalFieldsStillYieldARecord() {
    Map<String, Object> descriptor = new LinkedHashMap<>();
    descriptor.put("filename", "demo-1.0-py_0.conda");
    descriptor.put("name", "demo");
    descriptor.put("version", "1.0");
    descriptor.put("build", "py_0");
    // buildNumber/size are absent, archiveFormat/metadata are not maps: defaults must hold.
    descriptor.put("archiveFormat", "tar.bz2");
    descriptor.put("size", "unknown");
    when(staging.listItems(6L)).thenReturn(List.of(staged(
        "main/noarch/demo-1.0-py_0.conda", 1L, RepositoryFormat.CONDA, "ADD",
        Map.of("condaPackage", descriptor))));
    when(condaHosted.stagedRepodata(any(), any(), any(), any(), anyBoolean()))
        .thenReturn(RepositoryResponse.noBody(200));

    adapter.generatedMetadata(runtime, 6L, "main/noarch/repodata.json", false);

    org.mockito.ArgumentCaptor<List<CondaRegistryDao.PackageRecord>> records =
        org.mockito.ArgumentCaptor.forClass(List.class);
    verify(condaHosted).stagedRepodata(any(), any(), records.capture(), any(), anyBoolean());
    CondaRegistryDao.PackageRecord record = records.getValue().getFirst();
    assertEquals(0L, record.buildNumber());
    assertEquals(0L, record.size());
    assertEquals("tar.bz2", record.archiveFormat());
  }

  @Test
  void deleteReportsTheCondaWriterOutcome() {
    when(condaHosted.delete(any(), any())).thenReturn(RepositoryResponse.noBody(404));

    assertTrue(!adapter.delete(runtime, path));
  }

  @Test
  void supportsOnlyCondaAndRejectsMalformedPaths() {
    assertTrue(adapter.supports(RepositoryFormat.CONDA));
    assertTrue(!adapter.supports(RepositoryFormat.MAVEN2));
    assertTrue(adapter.normalizePath("bad%").isEmpty());
    assertTrue(adapter.generatedMetadata(runtime, 6L, "bad%", false).isEmpty());
  }

  @Test
  void stageInspectsPackageFilesAndStoresTheirCanonicalPath() throws Exception {
    CondaArchiveInspector.InspectedPackage inspected =
        mock(CondaArchiveInspector.InspectedPackage.class);
    when(inspector.inspect(any(), eq("demo-1.0-py_0.conda"), eq("noarch")))
        .thenReturn(inspected);
    when(inspected.file()).thenReturn(java.nio.file.Path.of("demo.conda"));
    when(inspected.filename()).thenReturn("demo-1.0-py_0.conda");
    when(inspected.archiveFormat()).thenReturn("conda");
    when(inspected.name()).thenReturn("demo");
    when(inspected.version()).thenReturn("1.0");
    when(inspected.build()).thenReturn("py_0");
    when(inspected.buildNumber()).thenReturn(3L);
    Map<String, Object> metadata = new LinkedHashMap<>();
    metadata.put("base_url", "stale");
    metadata.put("download_url", "stale");
    metadata.put("name", "demo");
    when(inspected.metadata()).thenReturn(metadata);
    when(inspected.md5()).thenReturn("a".repeat(32));
    when(inspected.sha256()).thenReturn("b".repeat(64));
    when(inspected.size()).thenReturn(42L);
    when(hosted.storeStagedBlobFile(any(), any(), any(), any(), any(), any(), any()))
        .thenReturn(mock(com.github.klboke.kkrepo.persistence.jdbc.api.model.AssetBlobRecord.class));

    var upload = adapter.stage(runtime, path, new ByteArrayInputStream(new byte[] {1}),
        "application/octet-stream", "alice", "127.0.0.1");

    assertEquals(path, upload.logicalPath());
    Map<?, ?> descriptor = (Map<?, ?>) upload.attributes().get("condaPackage");
    assertEquals("demo-1.0-py_0.conda", descriptor.get("filename"));
    assertEquals(3L, descriptor.get("buildNumber"));
    assertEquals(42L, descriptor.get("size"));
    Map<?, ?> sanitized = (Map<?, ?>) descriptor.get("metadata");
    assertTrue(!sanitized.containsKey("base_url") && !sanitized.containsKey("download_url"));
    assertEquals("noarch", sanitized.get("subdir"));
    assertEquals("demo", sanitized.get("name"));
  }

  @Test
  void stageReplaysNonPackagePathsThroughRawStaging() {
    when(hosted.storeStagedBlob(any(), any(), any(), any(), any(), any(), any()))
        .thenReturn(mock(com.github.klboke.kkrepo.persistence.jdbc.api.model.AssetBlobRecord.class));

    var upload = adapter.stage(runtime, "main/noarch/repodata.json",
        new ByteArrayInputStream(new byte[] {1}), "application/json", "alice", "127.0.0.1");

    assertEquals("main/noarch/repodata.json", upload.logicalPath());
    verify(hosted).storeStagedBlob(eq(runtime), eq("main/noarch/repodata.json"),
        any(), eq("application/json"), any(), eq("alice"), eq("127.0.0.1"));
  }

  @Test
  @SuppressWarnings("unchecked")
  void stagedItemsWithoutATimestampAreIndexedNow() {
    Map<String, Object> descriptor = new LinkedHashMap<>();
    descriptor.put("filename", "demo-1.0-py_0.conda");
    descriptor.put("name", "demo");
    descriptor.put("version", "1.0");
    descriptor.put("build", "py_0");
    descriptor.put("sha256", "b".repeat(64));
    descriptor.put("md5", "a".repeat(32));
    StagingItemRecord staged = new StagingItemRecord(
        1L, 6L, 1L, RepositoryFormat.CONDA, "main/noarch/demo-1.0-py_0.conda",
        new byte[32], "ADD", "STAGED", 1L, 1L, "application/octet-stream", 1L,
        "2".repeat(64), "3".repeat(32), "1".repeat(40), null, null, null,
        Map.of("condaPackage", descriptor), null, Instant.now());
    when(staging.listItems(6L)).thenReturn(List.of(staged));
    when(condaHosted.stagedRepodata(any(), any(), any(), any(), anyBoolean()))
        .thenReturn(RepositoryResponse.noBody(200));

    adapter.generatedMetadata(runtime, 6L, "main/noarch/repodata.json", false);

    org.mockito.ArgumentCaptor<List<CondaRegistryDao.PackageRecord>> records =
        org.mockito.ArgumentCaptor.forClass(List.class);
    verify(condaHosted).stagedRepodata(any(), any(), records.capture(), any(), anyBoolean());
    org.junit.jupiter.api.Assertions.assertNotNull(records.getValue().getFirst().indexedAt());
  }

  private StagingItemRecord staged(
      String logicalPath, long repositoryId, RepositoryFormat format, String action,
      Map<String, Object> attributes) {
    return new StagingItemRecord(
        1L, 6L, repositoryId, format, logicalPath, new byte[32], action, "STAGED",
        1L, 1L, "application/octet-stream", 1L, "2".repeat(64), "3".repeat(32),
        "1".repeat(40), logicalPath, null, null, attributes, Instant.now(), Instant.now());
  }

  private StagingItemRecord item() {
    return new StagingItemRecord(
        1L, 1L, 1L, RepositoryFormat.CONDA, path, new byte[32], "ADD", "STAGED",
        1L, 1L, "application/octet-stream", 1L, "2".repeat(64), "3".repeat(32),
        "1".repeat(40), path, null, null, Map.of(), Instant.now(), Instant.now());
  }
}
