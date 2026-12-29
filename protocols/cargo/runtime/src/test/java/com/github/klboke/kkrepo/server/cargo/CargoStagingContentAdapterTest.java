package com.github.klboke.kkrepo.server.cargo;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.persistence.jdbc.api.StagingDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.AssetBlobRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.RepositoryRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.StagingItemRecord;
import com.github.klboke.kkrepo.server.runtime.RepositoryResponse;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import com.github.klboke.kkrepo.server.raw.RawHostedService;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream;
import org.apache.commons.compress.compressors.gzip.GzipCompressorOutputStream;
import org.junit.jupiter.api.Test;

class CargoStagingContentAdapterTest {
  private final RawHostedService hosted = mock(RawHostedService.class);
  private final CargoHostedService cargoHosted = mock(CargoHostedService.class);
  private final StagingDao staging = mock(StagingDao.class);
  private final CargoStagingContentAdapter adapter = new CargoStagingContentAdapter(
      hosted, cargoHosted, new ObjectMapper(), staging);
  private final RepositoryRuntime runtime = new RepositoryRuntime(
      1L, "cargo-hosted", RepositoryFormat.CARGO, RepositoryType.HOSTED, "cargo-hosted",
      true, 1L, "ALLOW", null, null, true, null, null, null, null, null, List.of());

  @Test
  void recognizesThePublishEndpoint() {
    assertTrue(adapter.supportsPublication("api/v1/crates/new"));
    assertTrue(!adapter.supportsPublication("api/v1/crates/demo/1.0.0/download"));
    assertEquals("api/v1/crates/new", adapter.normalizePath("/api/v1/crates/new").orElseThrow());
  }

  @Test
  void mapsSparseIndexDownloadRequestsToTheStagedArchive() {
    assertEquals("crates/demo/1.0.0/demo-1.0.0.crate",
        adapter.normalizePath("crates/demo/1.0.0/download").orElseThrow());
    assertEquals("crates/demo/1.0.0/demo-1.0.0.crate",
        adapter.normalizePath("crates/demo/1.0.0/demo-1.0.0.crate").orElseThrow());
  }

  @Test
  void preflightRejectsDeletesAndExistingVersions() {
    RepositoryRecord repository = new RepositoryRecord(
        1L, "cargo-hosted", RepositoryFormat.CARGO, RepositoryType.HOSTED, "cargo-hosted",
        true, 1L, null, null, null, null, "ALLOW", true, Map.of());
    assertNotNull(adapter.validateItem(repository, item("DELETE"), null));
    assertNotNull(adapter.validateItem(repository, item("ADD"), mock(
        com.github.klboke.kkrepo.persistence.jdbc.api.model.AssetRecord.class)));
  }

  @Test
  void mergesStagedCrateVersionsIntoTheSparseIndex() throws Exception {
    when(cargoHosted.indexEntries(any(), any())).thenReturn(List.of(indexEntry("1.0.0")));
    StagingItemRecord staged = new StagingItemRecord(
        1L, 1L, 1L, RepositoryFormat.CARGO, "crates/demo/1.1.0/demo-1.1.0.crate",
        new byte[32], "ADD", "STAGED", 1L, 1L, "application/octet-stream", 1L,
        "2".repeat(64), "3".repeat(32), "1".repeat(40), null, null, null,
        Map.of("cargoPublishPath", "api/v1/crates/new", "indexEntry", indexEntry("1.1.0")),
        Instant.now(), Instant.now());
    when(staging.listItems(7L)).thenReturn(List.of(staged));

    var response = adapter.generatedMetadata(runtime, 7L, "de/mo/demo", false).orElseThrow();
    String body = new String(response.body().readAllBytes(), StandardCharsets.UTF_8);

    assertTrue(body.contains("\"vers\":\"1.0.0\""));
    assertTrue(body.contains("\"vers\":\"1.1.0\""));
  }

  @Test
  void supportsOnlyCargoAndRejectsDeletion() {
    assertTrue(adapter.supports(RepositoryFormat.CARGO));
    assertTrue(!adapter.supports(RepositoryFormat.RAW));
    org.junit.jupiter.api.Assertions.assertThrows(
        com.github.klboke.kkrepo.server.runtime.RepositoryExceptions.MethodNotAllowed.class,
        () -> adapter.delete(runtime, "crates/demo/1.0.0/demo-1.0.0.crate"));
  }

  @Test
  void generatedMetadataIgnoresNonIndexPathsAndEmptyIndexes() {
    when(cargoHosted.indexEntries(any(), any())).thenReturn(List.of());
    when(staging.listItems(7L)).thenReturn(List.of());

    assertTrue(adapter.generatedMetadata(runtime, 7L,
        "crates/demo/1.0.0/demo-1.0.0.crate", false).isEmpty());
    assertTrue(adapter.generatedMetadata(runtime, 7L, "de/mo/demo", false).isEmpty());
  }

  @Test
  void stagedEntriesFromOtherRepositoriesOrCratesAreIgnored() {
    when(cargoHosted.indexEntries(any(), any())).thenReturn(List.of(indexEntry("1.0.0")));
    StagingItemRecord otherRepository = new StagingItemRecord(
        1L, 1L, 2L, RepositoryFormat.CARGO, "crates/demo/1.1.0/demo-1.1.0.crate",
        new byte[32], "ADD", "STAGED", 1L, 1L, "application/octet-stream", 1L,
        "2".repeat(64), "3".repeat(32), "1".repeat(40), null, null, null,
        Map.of("indexEntry", indexEntry("1.1.0")), Instant.now(), Instant.now());
    StagingItemRecord otherCrate = new StagingItemRecord(
        2L, 1L, 1L, RepositoryFormat.CARGO, "crates/other/1.1.0/other-1.1.0.crate",
        new byte[32], "ADD", "STAGED", 1L, 1L, "application/octet-stream", 1L,
        "2".repeat(64), "3".repeat(32), "1".repeat(40), null, null, null,
        Map.of("indexEntry", indexEntry("1.1.0")), Instant.now(), Instant.now());
    when(staging.listItems(7L)).thenReturn(List.of(otherRepository, otherCrate));

    var response = adapter.generatedMetadata(runtime, 7L, "de/mo/demo", false).orElseThrow();

    assertTrue(response.hasBody());
  }

  @Test
  void promotionReplaysTheCargoPublisher() throws Exception {
    when(cargoHosted.publish(any(), any(), any(), any()))
        .thenReturn(RepositoryResponse.noBody(200));

    assertEquals("published", adapter.promote(runtime, item("ADD"),
        () -> new ByteArrayInputStream(new byte[] {1}), "alice", "127.0.0.1").orElseThrow());
  }

  @Test
  void malformedPublishBodiesAreBadRequests() {
    org.junit.jupiter.api.Assertions.assertThrows(
        CargoExceptions.BadRequestException.class,
        () -> adapter.stage(runtime, "api/v1/crates/new",
            new ByteArrayInputStream("garbage".getBytes(StandardCharsets.UTF_8)),
            "application/octet-stream", "alice", "127.0.0.1"));
  }

  @Test
  void normalizePathHandlesNullBlankAndTraversal() {
    assertTrue(adapter.normalizePath(null).isEmpty());
    assertTrue(adapter.normalizePath(" ").isEmpty());
    assertTrue(adapter.normalizePath("crates/../demo").isEmpty());
  }

  @Test
  void stagedItemsFromOtherFormatsAreIgnored() throws Exception {
    when(cargoHosted.indexEntries(any(), any())).thenReturn(List.of(indexEntry("1.0.0")));
    StagingItemRecord wrongFormat = new StagingItemRecord(
        3L, 1L, 1L, RepositoryFormat.NPM, "crates/demo/1.1.0/demo-1.1.0.crate",
        new byte[32], "ADD", "STAGED", 1L, 1L, "application/octet-stream", 1L,
        "2".repeat(64), "3".repeat(32), "1".repeat(40), null, null, null,
        Map.of("indexEntry", indexEntry("1.1.0")), Instant.now(), Instant.now());
    when(staging.listItems(7L)).thenReturn(List.of(wrongFormat));

    var response = adapter.generatedMetadata(runtime, 7L, "de/mo/demo", false).orElseThrow();

    String body = new String(response.body().readAllBytes(), StandardCharsets.UTF_8);
    assertTrue(body.contains("1.0.0"));
    assertTrue(!body.contains("1.1.0"));
  }

  @Test
  void stagesAValidPublishBodyAndReadsItFromTheRequest() throws Exception {
    byte[] body = publishBody(publishMetadata("demo", "1.0.0"), crateArchive("demo", "1.0.0"));
    when(hosted.storeStagedBlobFile(any(), any(), any(), any(), any(), any(), any()))
        .thenReturn(stagedBlob());

    CargoStagingContentAdapter.StagedUpload upload = adapter.stage(
        runtime, "api/v1/crates/new", new ByteArrayInputStream(body),
        "application/octet-stream", "alice", "127.0.0.1");
    assertEquals("crates/demo/1.0.0/demo-1.0.0.crate", upload.logicalPath());
    assertTrue(upload.attributes().containsKey("indexEntry"));

    HttpServletRequest request = mock(HttpServletRequest.class);
    when(request.getInputStream()).thenReturn(servletStream(body));
    when(request.getContentType()).thenReturn("application/octet-stream");
    assertTrue(adapter.stageRequest(runtime, "api/v1/crates/new", request,
        "alice", "127.0.0.1").isPresent());
  }

  @Test
  void stageRequestPropagatesRequestReadFailures() throws Exception {
    HttpServletRequest request = mock(HttpServletRequest.class);
    when(request.getInputStream()).thenThrow(new IOException("broken request"));

    assertThrows(UncheckedIOException.class,
        () -> adapter.stageRequest(runtime, "api/v1/crates/new", request,
            "alice", "127.0.0.1"));
  }

  @Test
  void preflightAcceptsNewVersions() {
    RepositoryRecord repository = new RepositoryRecord(
        1L, "cargo-hosted", RepositoryFormat.CARGO, RepositoryType.HOSTED, "cargo-hosted",
        true, 1L, null, null, null, null, "ALLOW", true, Map.of());
    assertNull(adapter.validateItem(repository, item("ADD"), null));
  }

  @Test
  void promotePropagatesBlobCloseFailures() {
    InputStream failing = new ByteArrayInputStream(new byte[] {1}) {
      @Override
      public void close() throws IOException {
        throw new IOException("close failed");
      }
    };

    assertThrows(UncheckedIOException.class,
        () -> adapter.promote(runtime, item("ADD"), () -> failing, "alice", "127.0.0.1"));
  }

  private static Map<String, Object> publishMetadata(String name, String version) {
    Map<String, Object> metadata = new LinkedHashMap<>();
    metadata.put("name", name);
    metadata.put("vers", version);
    metadata.put("deps", List.of());
    metadata.put("features", Map.of());
    return metadata;
  }

  private static byte[] publishBody(Map<String, Object> metadata, byte[] crate) throws IOException {
    byte[] json = new ObjectMapper().writeValueAsBytes(metadata);
    ByteArrayOutputStream body = new ByteArrayOutputStream();
    writeU32Le(body, json.length);
    body.write(json);
    writeU32Le(body, crate.length);
    body.write(crate);
    return body.toByteArray();
  }

  private static byte[] crateArchive(String name, String version) throws IOException {
    String dir = name + "-" + version + "/";
    byte[] manifest = ("[package]\nname = \"" + name + "\"\nversion = \"" + version + "\"\n")
        .getBytes(StandardCharsets.UTF_8);
    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    try (GzipCompressorOutputStream gzip = new GzipCompressorOutputStream(bytes);
        TarArchiveOutputStream tar = new TarArchiveOutputStream(gzip)) {
      TarArchiveEntry entry = new TarArchiveEntry(dir + "Cargo.toml");
      entry.setSize(manifest.length);
      tar.putArchiveEntry(entry);
      tar.write(manifest);
      tar.closeArchiveEntry();
      tar.finish();
    }
    return bytes.toByteArray();
  }

  private static void writeU32Le(ByteArrayOutputStream out, int value) {
    out.write(value & 0xff);
    out.write((value >>> 8) & 0xff);
    out.write((value >>> 16) & 0xff);
    out.write((value >>> 24) & 0xff);
  }

  private static ServletInputStream servletStream(byte[] body) {
    ByteArrayInputStream delegate = new ByteArrayInputStream(body);
    return new ServletInputStream() {
      @Override
      public int read() {
        return delegate.read();
      }

      @Override
      public boolean isFinished() {
        return delegate.available() == 0;
      }

      @Override
      public boolean isReady() {
        return true;
      }

      @Override
      public void setReadListener(ReadListener listener) {
      }
    };
  }

  private static AssetBlobRecord stagedBlob() {
    Instant now = Instant.now();
    return new AssetBlobRecord(
        1L, 1L, "blob://store/objects/demo.crate", new byte[32], "objects/demo.crate",
        new byte[32], "1".repeat(40), "2".repeat(64), "3".repeat(32), 1L,
        "application/octet-stream", "alice", "127.0.0.1", now, now, Map.of());
  }

  private static Map<String, Object> indexEntry(String version) {
    Map<String, Object> entry = new LinkedHashMap<>();
    entry.put("name", "demo");
    entry.put("vers", version);
    entry.put("deps", List.of());
    entry.put("cksum", "a".repeat(64));
    entry.put("features", Map.of());
    entry.put("yanked", false);
    entry.put("v", 2);
    return entry;
  }

  private StagingItemRecord item(String action) {
    String path = "crates/demo/1.0.0/demo-1.0.0.crate";
    return new StagingItemRecord(
        1L, 1L, 1L, RepositoryFormat.CARGO, path, new byte[32], action, "STAGED",
        1L, 1L, "application/octet-stream", 1L, "2".repeat(64), "3".repeat(32),
        "1".repeat(40), null, null, null, Map.of("cargoPublishPath", "api/v1/crates/new"),
        Instant.now(), Instant.now());
  }

  @Test
  void theSparseIndexReadsLiveEntriesFromTheirComponents() throws Exception {
    var components = mock(com.github.klboke.kkrepo.persistence.jdbc.api.ComponentDao.class);
    when(components.listByName(1L, "my_crate")).thenReturn(List.of(
        new com.github.klboke.kkrepo.persistence.jdbc.api.model.ComponentRecord(
            1L, 1L, RepositoryFormat.CARGO, null, "my-crate", "1.0.0", "crate", new byte[32],
            Map.of("indexEntry", indexEntry("1.0.0")), Instant.EPOCH)));
    CargoStagingContentAdapter real = new CargoStagingContentAdapter(hosted,
        new CargoHostedService(null, components, null, null, null, null, new ObjectMapper()),
        new ObjectMapper(), staging);
    when(staging.listItems(7L)).thenReturn(List.of());

    // Cargo treats dashes and underscores as the same crate.
    String body = new String(real.generatedMetadata(runtime, 7L, "my/_c/my_crate", false)
        .orElseThrow().body().readAllBytes(), StandardCharsets.UTF_8);
    assertTrue(body.contains("\"vers\":\"1.0.0\""), body);
  }
}
