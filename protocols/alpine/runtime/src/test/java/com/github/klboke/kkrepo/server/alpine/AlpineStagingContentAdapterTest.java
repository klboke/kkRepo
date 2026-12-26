package com.github.klboke.kkrepo.server.alpine;

import com.github.klboke.kkrepo.server.runtime.RepositoryExceptions;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.persistence.jdbc.api.StagingDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.AssetBlobRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.StagingItemRecord;
import com.github.klboke.kkrepo.protocol.alpine.AlpinePackageInfo;
import com.github.klboke.kkrepo.server.runtime.RepositoryResponse;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import com.github.klboke.kkrepo.server.raw.RawHostedService;
import java.io.ByteArrayInputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class AlpineStagingContentAdapterTest {
  private final RawHostedService hosted = mock(RawHostedService.class);
  private final AlpineService alpineHosted = mock(AlpineService.class);
  private final AlpinePackageInspector inspector = mock(AlpinePackageInspector.class);
  private final StagingDao staging = mock(StagingDao.class);
  private final AlpineStagingContentAdapter adapter =
      new AlpineStagingContentAdapter(hosted, alpineHosted, inspector, staging);
  private final RepositoryRuntime runtime = new RepositoryRuntime(
      1L, "alpine-hosted", RepositoryFormat.ALPINE, RepositoryType.HOSTED, "alpine-hosted",
      true, 1L, "ALLOW", null, null, true, null, null, null, null, null, List.of());
  private final String path = "v3.20/main/x86_64/demo-1.0.0-r0.apk";

  @Test
  void supportsOnlyAlpineFormats() {
    assertTrue(adapter.supports(RepositoryFormat.ALPINE));
    assertFalse(adapter.supports(RepositoryFormat.MAVEN2));
  }

  @Test
  void acceptsPackageAndIndexPaths() {
    assertTrue(adapter.normalizePath(path).isPresent());
    assertTrue(adapter.normalizePath("v3.20/main/x86_64/APKINDEX.tar.gz").isPresent());
    assertTrue(adapter.normalizePath("other/file.txt").isEmpty());
  }

  @Test
  void promotionAndDeleteReplayTheAlpineWriter() {
    when(alpineHosted.put(any(), any(), any(), any(), any(), any()))
        .thenReturn(RepositoryResponse.noBody(200));
    when(alpineHosted.delete(any(), any(), any(), eq(false)))
        .thenReturn(RepositoryResponse.noBody(204));
    StagingItemRecord item = item();

    assertEquals("published", adapter.promote(
        runtime, item, () -> new ByteArrayInputStream(new byte[] {1}), "alice", "127.0.0.1")
        .orElseThrow());
    assertTrue(adapter.delete(runtime, path));
    verify(alpineHosted).put(eq(runtime), eq(path), any(), any(), eq("alice"), eq("127.0.0.1"));
    verify(alpineHosted).delete(runtime, path, "staging promotion", false);
  }

  @Test
  @SuppressWarnings("unchecked")
  void servesTheIndexFromStagedPackages() {
    Map<String, Object> fields = new LinkedHashMap<>();
    fields.put("P", "demo");
    fields.put("V", "1.0.0-r0");
    fields.put("A", "x86_64");
    fields.put("S", "10");
    Map<String, Object> descriptor = new LinkedHashMap<>();
    descriptor.put("name", "demo");
    descriptor.put("version", "1.0.0-r0");
    descriptor.put("architecture", "x86_64");
    descriptor.put("filename", "demo-1.0.0-r0.apk");
    descriptor.put("identity", "Q1" + "a".repeat(30));
    descriptor.put("dataSha256", "b".repeat(64));
    descriptor.put("sha256", "c".repeat(64));
    descriptor.put("size", 10);
    descriptor.put("fields", fields);
    StagingItemRecord staged = new StagingItemRecord(
        1L, 1L, 1L, RepositoryFormat.ALPINE, path, new byte[32], "ADD", "STAGED",
        1L, 1L, "application/vnd.alpine.apk", 1L, "2".repeat(64), "3".repeat(32),
        "1".repeat(40), path, null, null,
        Map.of("alpinePackage", descriptor), Instant.now(), Instant.now());
    when(staging.listItems(5L)).thenReturn(List.of(staged));
    when(alpineHosted.stagedIndex(any(), any(), any(), any(), anyBoolean()))
        .thenReturn(RepositoryResponse.noBody(200));

    assertTrue(adapter.generatedMetadata(
        runtime, 5L, "v3.20/main/x86_64/APKINDEX.tar.gz", false).isPresent());

    org.mockito.ArgumentCaptor<List<com.github.klboke.kkrepo.persistence.jdbc.api.AlpineRegistryDao.PackageRecord>>
        rows = org.mockito.ArgumentCaptor.forClass(List.class);
    verify(alpineHosted).stagedIndex(
        eq(runtime), any(), rows.capture(), eq(Set.of()), eq(false));
    assertEquals("demo", rows.getValue().getFirst().packageName());
    assertEquals("v3.20", rows.getValue().getFirst().distribution());
  }

  @Test
  void leavesLiveIndexesAloneWhenNothingIsStaged() {
    when(staging.listItems(5L)).thenReturn(List.of());
    assertTrue(adapter.generatedMetadata(
        runtime, 5L, "v3.20/main/x86_64/APKINDEX.tar.gz", false).isEmpty());
    assertTrue(adapter.generatedMetadata(
        runtime, 5L, "v3.20/main/x86_64/Packages.adb", false).isEmpty());
  }

  @Test
  void indexPathsCannotBeStagedAsContent() {
    org.junit.jupiter.api.Assertions.assertThrows(
        com.github.klboke.kkrepo.server.runtime.RepositoryExceptions.BadRequestException.class,
        () -> adapter.stage(runtime, "v3.20/main/x86_64/APKINDEX.tar.gz",
            new ByteArrayInputStream(new byte[] {1}), "application/gzip", "alice", "127.0.0.1"));
  }

  @Test
  @SuppressWarnings("unchecked")
  void stageStoresTheInspectedPackageAndItsIndexDescriptor() throws Exception {
    Path file = Files.createTempFile("alpine-staging-", ".apk");
    Files.write(file, new byte[] {1, 2, 3});
    AlpinePackageInfo info = AlpinePackageInfo.parse("""
        pkgname = demo
        pkgver = 1.0.0-r0
        arch = x86_64
        size = 10
        datahash = %s
        """.formatted("d".repeat(64)));
    AlpinePackageInspector.InspectedPackage inspected =
        new AlpinePackageInspector.InspectedPackage(
            file, "demo-1.0.0-r0.apk", info, "Q1" + "a".repeat(27) + "=",
            "b".repeat(64), "c".repeat(64), 3L, List.of(), null, null);
    when(inspector.inspect(any(), eq("demo-1.0.0-r0.apk"))).thenReturn(inspected);
    AssetBlobRecord blob = blob();
    when(hosted.storeStagedBlobFile(
        eq(runtime), eq(path), eq(file), eq("application/vnd.alpine.apk"), eq(Map.of()),
        eq("alice"), eq("127.0.0.1"))).thenReturn(blob);

    AlpineStagingContentAdapter.StagedUpload upload = adapter.stage(
        runtime, path, new ByteArrayInputStream(new byte[] {1}),
        "application/vnd.alpine.apk", "alice", "127.0.0.1");

    assertEquals(blob, upload.blob());
    assertEquals(path, upload.logicalPath());
    assertEquals("application/vnd.alpine.apk", upload.contentType());
    Map<String, Object> descriptor =
        (Map<String, Object>) upload.attributes().get("alpinePackage");
    assertEquals("demo", descriptor.get("name"));
    assertEquals("1.0.0-r0", descriptor.get("version"));
    assertEquals("x86_64", descriptor.get("architecture"));
    assertEquals("demo-1.0.0-r0.apk", descriptor.get("filename"));
    assertEquals("Q1" + "a".repeat(27) + "=", descriptor.get("identity"));
    assertEquals("b".repeat(64), descriptor.get("dataSha256"));
    assertEquals("c".repeat(64), descriptor.get("sha256"));
    assertEquals(3L, descriptor.get("size"));
    Map<String, Object> fields = (Map<String, Object>) descriptor.get("fields");
    assertEquals("demo", fields.get("P"));
    assertEquals("1.0.0-r0", fields.get("V"));
    assertEquals("x86_64", fields.get("A"));
    assertEquals("3", fields.get("S"));
    assertEquals("10", fields.get("I"));
    verify(hosted).storeStagedBlobFile(
        runtime, path, file, "application/vnd.alpine.apk", Map.of(), "alice", "127.0.0.1");
  }

  @Test
  void stagedItemsWithoutCreationTimeFallBackToNow() {
    Map<String, Object> descriptor = Map.of(
        "name", "demo", "version", "1.0.0-r0", "architecture", "x86_64",
        "filename", "demo-1.0.0-r0.apk");
    Instant recorded = Instant.parse("2026-01-02T03:04:05Z");
    when(staging.listItems(5L)).thenReturn(List.of(
        staged("v3.20/main/x86_64/demo-1.0.0-r0.apk", 1L, RepositoryFormat.ALPINE, "ADD",
            Map.of("alpinePackage", descriptor), null),
        staged("v3.20/main/x86_64/other-2.0.0-r0.apk", 1L, RepositoryFormat.ALPINE, "ADD",
            Map.of("alpinePackage", descriptor), recorded)));
    when(alpineHosted.stagedIndex(any(), any(), any(), any(), anyBoolean()))
        .thenReturn(RepositoryResponse.noBody(200));

    adapter.generatedMetadata(runtime, 5L, "v3.20/main/x86_64/APKINDEX.tar.gz", false);

    org.mockito.ArgumentCaptor<List<com.github.klboke.kkrepo.persistence.jdbc.api.AlpineRegistryDao.PackageRecord>>
        rows = org.mockito.ArgumentCaptor.forClass(List.class);
    verify(alpineHosted).stagedIndex(any(), any(), rows.capture(), any(), anyBoolean());
    assertNotNull(rows.getValue().get(0).createdAt());
    assertEquals(recorded, rows.getValue().get(1).createdAt());
  }

  @Test
  void stagedIndexIgnoresUnrelatedAndNamespaceMismatchedItems() {
    StagingItemRecord otherRepository = staged("v3.20/main/x86_64/demo-1.0.0-r0.apk",
        2L, RepositoryFormat.ALPINE, "ADD", Map.of());
    StagingItemRecord otherFormat = staged("v3.20/main/x86_64/demo-1.0.0-r0.apk",
        1L, RepositoryFormat.MAVEN2, "ADD", Map.of());
    StagingItemRecord otherNamespace = staged("v3.19/main/x86_64/demo-1.0.0-r0.apk",
        1L, RepositoryFormat.ALPINE, "ADD", Map.of());
    StagingItemRecord notAPackage = staged("v3.20/main/x86_64/APKINDEX.tar.gz",
        1L, RepositoryFormat.ALPINE, "ADD", Map.of());
    StagingItemRecord noDescriptor = staged("v3.20/main/x86_64/bare-1.0.0-r0.apk",
        1L, RepositoryFormat.ALPINE, "ADD", Map.of());
    StagingItemRecord deleted = staged("v3.20/main/x86_64/gone-1.0.0-r0.apk",
        1L, RepositoryFormat.ALPINE, "DELETE", Map.of());
    when(staging.listItems(5L)).thenReturn(List.of(
        otherRepository, otherFormat, otherNamespace, notAPackage, noDescriptor, deleted));
    when(alpineHosted.stagedIndex(any(), any(), any(), any(), anyBoolean()))
        .thenReturn(RepositoryResponse.noBody(200));

    assertTrue(adapter.generatedMetadata(runtime, 5L, "v3.20/main/x86_64/APKINDEX.tar.gz", false)
        .isPresent());

    org.mockito.ArgumentCaptor<List<com.github.klboke.kkrepo.persistence.jdbc.api.AlpineRegistryDao.PackageRecord>>
        rows = org.mockito.ArgumentCaptor.forClass(List.class);
    verify(alpineHosted).stagedIndex(eq(runtime), any(), rows.capture(),
        eq(Set.of("v3.20/main/x86_64/gone-1.0.0-r0.apk")), eq(false));
    assertTrue(rows.getValue().isEmpty());
  }

  @Test
  void deletionsAloneStillRegenerateTheStagedIndex() {
    when(staging.listItems(5L)).thenReturn(List.of(
        staged("v3.20/main/x86_64/gone-1.0.0-r0.apk", 1L, RepositoryFormat.ALPINE, "DELETE",
            Map.of())));
    when(alpineHosted.stagedIndex(any(), any(), any(), any(), anyBoolean()))
        .thenReturn(RepositoryResponse.noBody(200));

    assertTrue(adapter.generatedMetadata(runtime, 5L, "v3.20/main/x86_64/APKINDEX.tar.gz", true)
        .isPresent());
  }

  @Test
  void packageAndRootlessPathsProduceNoIndex() {
    when(staging.listItems(5L)).thenReturn(List.of(item()));

    assertTrue(adapter.generatedMetadata(runtime, 5L, path, false).isEmpty());
    assertTrue(adapter.generatedMetadata(runtime, 5L, "other/file.txt", false).isEmpty());
  }

  @Test
  void descriptorsWithoutOptionalFieldsStillYieldARecord() {
    Map<String, Object> descriptor = new LinkedHashMap<>();
    descriptor.put("name", "demo");
    descriptor.put("version", "1.0.0-r0");
    descriptor.put("architecture", "x86_64");
    descriptor.put("filename", "demo-1.0.0-r0.apk");
    descriptor.put("size", "unknown");
    when(staging.listItems(5L)).thenReturn(List.of(
        staged("v3.20/main/x86_64/demo-1.0.0-r0.apk", 1L, RepositoryFormat.ALPINE, "ADD",
            Map.of("alpinePackage", descriptor))));
    when(alpineHosted.stagedIndex(any(), any(), any(), any(), anyBoolean()))
        .thenReturn(RepositoryResponse.noBody(200));

    adapter.generatedMetadata(runtime, 5L, "v3.20/main/x86_64/APKINDEX.tar.gz", false);

    org.mockito.ArgumentCaptor<List<com.github.klboke.kkrepo.persistence.jdbc.api.AlpineRegistryDao.PackageRecord>>
        rows = org.mockito.ArgumentCaptor.forClass(List.class);
    verify(alpineHosted).stagedIndex(any(), any(), rows.capture(), any(), anyBoolean());
    com.github.klboke.kkrepo.persistence.jdbc.api.AlpineRegistryDao.PackageRecord record =
        rows.getValue().getFirst();
    assertEquals(0L, record.size());
    assertEquals(Map.of(), record.controlFields());
  }

  @Test
  void deleteReportsTheAlpineWriterOutcome() {
    when(alpineHosted.delete(any(), any(), any(), anyBoolean())).thenReturn(RepositoryResponse.noBody(404));

    assertTrue(!adapter.delete(runtime, path));
  }

  private StagingItemRecord staged(
      String logicalPath, long repositoryId, RepositoryFormat format, String action,
      Map<String, Object> attributes) {
    return staged(logicalPath, repositoryId, format, action, attributes, Instant.now());
  }

  private StagingItemRecord staged(
      String logicalPath, long repositoryId, RepositoryFormat format, String action,
      Map<String, Object> attributes, Instant createdAt) {
    return new StagingItemRecord(
        1L, 5L, repositoryId, format, logicalPath, new byte[32], action, "STAGED",
        1L, 1L, "application/vnd.alpine.apk", 1L, "2".repeat(64), "3".repeat(32),
        "1".repeat(40), logicalPath, null, null, attributes, createdAt, Instant.now());
  }

  private static AssetBlobRecord blob() {
    Instant now = Instant.now();
    return new AssetBlobRecord(
        1L, 1L, "blob", new byte[32], "objects/blob", new byte[32], "1".repeat(40),
        "2".repeat(64), "3".repeat(32), 3L, "application/vnd.alpine.apk", "alice",
        "127.0.0.1", now, now, Map.of());
  }

  private StagingItemRecord item() {
    return new StagingItemRecord(
        1L, 1L, 1L, RepositoryFormat.ALPINE, path, new byte[32], "ADD", "STAGED",
        1L, 1L, "application/vnd.alpine.apk", 1L, "2".repeat(64), "3".repeat(32),
        "1".repeat(40), path, null, null, Map.of(), Instant.now(), Instant.now());
  }
}
