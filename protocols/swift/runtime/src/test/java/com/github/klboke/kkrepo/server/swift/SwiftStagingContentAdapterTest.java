package com.github.klboke.kkrepo.server.swift;

import com.github.klboke.kkrepo.server.runtime.RepositoryResponse;
import com.github.klboke.kkrepo.server.runtime.RepositoryExceptions;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.persistence.jdbc.api.StagingDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.RepositoryRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.StagingItemRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.AssetBlobRecord;
import com.github.klboke.kkrepo.protocol.swift.SwiftPath;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import com.github.klboke.kkrepo.server.raw.RawHostedService;
import com.github.klboke.kkrepo.server.security.ForwardedHeaderPolicy;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class SwiftStagingContentAdapterTest {
  private final RawHostedService hosted = mock(RawHostedService.class);
  private final SwiftService swiftHosted = mock(SwiftService.class);
  private final StagingDao staging = mock(StagingDao.class);
  private final ObjectMapper objectMapper = new ObjectMapper();
  private final SwiftStagingContentAdapter adapter = new SwiftStagingContentAdapter(
      hosted, swiftHosted, mock(ForwardedHeaderPolicy.class),
      mock(SwiftArchiveInspector.class), objectMapper, staging);
  private final RepositoryRuntime runtime = new RepositoryRuntime(
      1L, "swift-hosted", RepositoryFormat.SWIFT, RepositoryType.HOSTED, "swift-hosted",
      true, 1L, "ALLOW", null, null, true, null, null, null, null, null, List.of());

  @Test
  void normalizesPublishPaths() {
    assertEquals("acme/demo/1.0.0", adapter.normalizePath("/acme/demo/1.0.0").orElseThrow());
    assertEquals("swift/acme/demo/1.0.0.zip",
        adapter.normalizePath("acme/demo/1.0.0.zip").orElseThrow());
    assertTrue(adapter.normalizePath("../demo").isEmpty());
  }

  @Test
  void plainStreamStagingIsRejectedBecauseSwiftRequiresMultipart() {
    assertThrows(com.github.klboke.kkrepo.server.runtime.RepositoryExceptions.BadRequestException.class,
        () -> adapter.stage(runtime, "acme/demo/1.0.0",
            new ByteArrayInputStream(new byte[] {1}), "application/zip", "alice", "ip"));
  }

  @Test
  void servesTheReleaseListFromStagedReleases() {
    when(staging.listItems(3L)).thenReturn(List.of(stagedItem(Map.of())));
    when(swiftHosted.stagedReleaseList(any(), any(), any(), any(), any(), anyBoolean()))
        .thenReturn(com.github.klboke.kkrepo.server.runtime.RepositoryResponse.noBody(200));

    assertTrue(adapter.generatedMetadata(runtime, 3L, "acme/demo", false,
        "https://repo.example/repository/swift-hosted").isPresent());

    verify(swiftHosted).stagedReleaseList(
        eq(runtime), eq("acme"), eq("demo"),
        eq("https://repo.example/repository/swift-hosted"),
        eq(List.of("1.0.0")), eq(false));
  }

  @Test
  void servesStagedReleaseMetadataAndDefaultManifest() throws Exception {
    String manifest = "// swift-tools-version:5.9\nimport PackageDescription\n";
    Map<String, Object> attributes = new LinkedHashMap<>();
    attributes.put("swiftMetadata", "{\"description\":\"Demo\"}");
    attributes.put("swiftArchiveSha256", "a".repeat(64));
    attributes.put("swiftManifests", List.of(Map.of(
        "filename", "Package.swift",
        "declaredToolsVersion", "5.9",
        "sha256", "b".repeat(64),
        "content", Base64.getEncoder().encodeToString(
            manifest.getBytes(StandardCharsets.UTF_8)))));
    StagingItemRecord item = stagedItem(attributes);
    when(staging.listItems(3L)).thenReturn(List.of(item));
    when(swiftHosted.stagedReleaseMetadata(any(), anyBoolean()))
        .thenReturn(com.github.klboke.kkrepo.server.runtime.RepositoryResponse.noBody(200));

    assertTrue(adapter.generatedMetadata(runtime, 3L, "acme/demo/1.0.0", false,
        "https://repo.example/repository/swift-hosted").isPresent());
    org.mockito.ArgumentCaptor<com.github.klboke.kkrepo.protocol.swift.SwiftReleaseMetadata>
        metadata = org.mockito.ArgumentCaptor.forClass(
            com.github.klboke.kkrepo.protocol.swift.SwiftReleaseMetadata.class);
    verify(swiftHosted).stagedReleaseMetadata(metadata.capture(), eq(false));
    assertEquals("acme.demo", metadata.getValue().id());
    assertEquals("a".repeat(64),
        metadata.getValue().resources().getFirst().checksum());

    var manifestResponse = adapter.generatedMetadata(
        runtime, 3L, "acme/demo/1.0.0/Package.swift", false, null).orElseThrow();
    assertEquals(manifest, new String(manifestResponse.body().readAllBytes(),
        StandardCharsets.UTF_8));
  }

  @Test
  void multipartPublishCapturesTheArchiveSignaturesAndManifests() throws Exception {
    SwiftService publishes = mock(SwiftService.class);
    RawHostedService stored = mock(RawHostedService.class);
    SwiftArchiveInspector inspector = mock(SwiftArchiveInspector.class);
    StagingDao dao = mock(StagingDao.class);
    SwiftStagingContentAdapter uploading = new SwiftStagingContentAdapter(
        stored, publishes, mock(ForwardedHeaderPolicy.class), inspector, objectMapper, dao);
    var path = new SwiftPath(SwiftPath.Kind.RELEASE_METADATA, "acme/demo/1.0.0",
        "acme", "demo", "1.0.0");
    when(publishes.validatePublishRequest(any(), any(), any(), any())).thenReturn(path);
    when(stored.storeStagedBlobFile(any(), any(), any(), any(), any(), any(), any()))
        .thenReturn(blob());

    java.nio.file.Path inspectedFile = java.nio.file.Files.createTempFile("swift-staging-test", ".zip");
    try {
      when(inspector.inspect(any())).thenReturn(new SwiftArchiveInspector.InspectedArchive(
          inspectedFile, 3L, "a".repeat(64), "base64sha",
          List.of(new SwiftArchiveInspector.ManifestEntry(
              "Package.swift", null, "5.9",
              "let package = 1".getBytes(StandardCharsets.UTF_8), "b".repeat(64)))));

      org.springframework.mock.web.MockHttpServletRequest request =
          new org.springframework.mock.web.MockHttpServletRequest("PUT", "/acme/demo/1.0.0");
      request.setQueryString("?signature-format=cms-1.0.0");
      org.springframework.mock.web.MockPart archive =
          new org.springframework.mock.web.MockPart("source-archive", "demo.zip", new byte[] {1, 2, 3});
      archive.getHeaders().setContentType(org.springframework.http.MediaType.APPLICATION_OCTET_STREAM);
      org.springframework.mock.web.MockPart signature =
          new org.springframework.mock.web.MockPart("source-archive-signature", "demo.sig",
              new byte[] {9, 8, 7});
      signature.getHeaders().setContentType(org.springframework.http.MediaType.APPLICATION_OCTET_STREAM);
      org.springframework.mock.web.MockPart metadata =
          new org.springframework.mock.web.MockPart("metadata", "metadata.json",
              "{\"description\":\"Demo\"}".getBytes(StandardCharsets.UTF_8));
      metadata.getHeaders().setContentType(org.springframework.http.MediaType.APPLICATION_JSON);
      request.addPart(archive);
      request.addPart(signature);
      request.addPart(metadata);
      request.addHeader("X-Swift-Package-Signature-Format", "cms-1.0.0");

      var upload = uploading.stageRequest(
          runtime, "acme/demo/1.0.0", request, "alice", "127.0.0.1").orElseThrow();

      assertEquals("swift/acme/demo/1.0.0.zip", upload.logicalPath());
      assertEquals("application/zip", upload.contentType());
      assertEquals("acme", upload.attributes().get("swiftScope"));
      assertEquals("demo", upload.attributes().get("swiftName"));
      assertEquals("1.0.0", upload.attributes().get("swiftVersion"));
      assertEquals("{\"description\":\"Demo\"}", upload.attributes().get("swiftMetadata"));
      assertEquals("cms-1.0.0", upload.attributes().get("swiftSignatureFormat"));
      assertEquals(Base64.getEncoder().encodeToString(new byte[] {9, 8, 7}),
          upload.attributes().get("swiftSourceSignature"));
      assertEquals("a".repeat(64), upload.attributes().get("swiftArchiveSha256"));
      assertEquals(1, ((List<?>) upload.attributes().get("swiftManifests")).size());
      // The inspector's own temporary file is removed after the manifests are captured.
      assertTrue(!java.nio.file.Files.exists(inspectedFile));
    } finally {
      java.nio.file.Files.deleteIfExists(inspectedFile);
    }
  }

  @Test
  void manifestsBeyondTheirSizeBudgetAreDroppedInsteadOfStored() throws Exception {
    SwiftService publishes = mock(SwiftService.class);
    RawHostedService stored = mock(RawHostedService.class);
    SwiftArchiveInspector inspector = mock(SwiftArchiveInspector.class);
    SwiftStagingContentAdapter uploading = new SwiftStagingContentAdapter(
        stored, publishes, mock(ForwardedHeaderPolicy.class), inspector, objectMapper,
        mock(StagingDao.class));
    var path = new SwiftPath(SwiftPath.Kind.RELEASE_METADATA, "acme/demo/1.0.0",
        "acme", "demo", "1.0.0");
    when(publishes.validatePublishRequest(any(), any(), any(), any())).thenReturn(path);
    when(stored.storeStagedBlobFile(any(), any(), any(), any(), any(), any(), any()))
        .thenReturn(blob());

    java.nio.file.Path inspectedFile = java.nio.file.Files.createTempFile("swift-staging-test", ".zip");
    try {
      byte[] tooLarge = new byte[129 * 1024];
      when(inspector.inspect(any())).thenReturn(new SwiftArchiveInspector.InspectedArchive(
          inspectedFile, 3L, "a".repeat(64), "base64sha",
          List.of(
              new SwiftArchiveInspector.ManifestEntry(
                  "Package.swift", null, "5.9", tooLarge, "c".repeat(64)),
              new SwiftArchiveInspector.ManifestEntry(
                  "Package@swift-5.9.swift", "5.9", "5.9",
                  "alt".getBytes(StandardCharsets.UTF_8), "d".repeat(64)))));

      var request = new org.springframework.mock.web.MockHttpServletRequest("PUT", "/acme/demo/1.0.0");
      var archive = new org.springframework.mock.web.MockPart(
          "source-archive", "demo.zip", new byte[] {1, 2, 3});
      archive.getHeaders().setContentType(org.springframework.http.MediaType.APPLICATION_OCTET_STREAM);
      request.addPart(archive);

      var upload = uploading.stageRequest(
          runtime, "acme/demo/1.0.0", request, "alice", "127.0.0.1").orElseThrow();

      List<?> manifests = (List<?>) upload.attributes().get("swiftManifests");
      assertEquals(1, manifests.size());
      assertEquals("Package@swift-5.9.swift", ((Map<?, ?>) manifests.getFirst()).get("filename"));
    } finally {
      java.nio.file.Files.deleteIfExists(inspectedFile);
    }
  }

  @Test
  void releaseMetadataFallsBackWhenTheStoredJsonOrShaIsUnusable() {
    when(staging.listItems(3L)).thenReturn(List.of(stagedItem(new LinkedHashMap<>(Map.of(
        "swiftMetadata", "not-json")))));
    when(swiftHosted.stagedReleaseMetadata(any(), anyBoolean()))
        .thenReturn(com.github.klboke.kkrepo.server.runtime.RepositoryResponse.noBody(200));

    adapter.generatedMetadata(runtime, 3L, "acme/demo/1.0.0", false,
        "https://repo.example/repository/swift-hosted");

    var metadata = org.mockito.ArgumentCaptor.forClass(
        com.github.klboke.kkrepo.protocol.swift.SwiftReleaseMetadata.class);
    verify(swiftHosted).stagedReleaseMetadata(metadata.capture(), eq(false));
    assertEquals(Map.of(), metadata.getValue().metadata());
    // No signature attributes and no explicit archive sha: the staged item's own checksum is used.
    assertEquals("2".repeat(64), metadata.getValue().resources().getFirst().checksum());
    assertEquals(null, metadata.getValue().resources().getFirst().signing());
  }

  @Test
  void unknownReleasesAndNonRegistryPathsProduceNoStagedMetadata() {
    when(staging.listItems(3L)).thenReturn(List.of(stagedItem(Map.of())));

    assertTrue(adapter.generatedMetadata(runtime, 3L, "acme/demo/9.9.9", false,
        "https://repo.example/repository/swift-hosted").isEmpty());
    assertTrue(adapter.generatedMetadata(runtime, 3L, "acme/demo/1.0.0", false, null)
        .filter(response -> false).isEmpty());
    // The archive itself is not generated metadata.
    assertTrue(adapter.generatedMetadata(runtime, 3L, "acme/demo/1.0.0.zip", false,
        "https://repo.example/repository/swift-hosted").isEmpty());
    // A release with no staged manifest attribute cannot serve Package.swift.
    assertTrue(adapter.generatedMetadata(runtime, 3L, "acme/demo/1.0.0/Package.swift", false,
        "https://repo.example/repository/swift-hosted").isEmpty());
  }

  @Test
  void releaseListIsEmptyWhenNoStagedItemCarriesAVersion() {
    when(staging.listItems(3L)).thenReturn(List.of(new StagingItemRecord(
        1L, 1L, 1L, RepositoryFormat.SWIFT, "swift/acme/demo/1.0.0.zip", new byte[32],
        "ADD", "STAGED", 1L, 1L, "application/zip", 1L, "2".repeat(64), "3".repeat(32),
        "1".repeat(40), null, null, null, Map.of("swiftScope", "acme", "swiftName", "demo"),
        Instant.now(), Instant.now())));

    assertTrue(adapter.generatedMetadata(runtime, 3L, "acme/demo", false,
        "https://repo.example/repository/swift-hosted").isEmpty());
  }

  @Test
  void headRequestsForAStagedManifestCarryNoBody() {
    String manifest = "// swift-tools-version:5.9\n";
    Map<String, Object> attributes = new LinkedHashMap<>();
    attributes.put("swiftManifests", List.of(Map.of(
        "filename", "Package@swift-5.9.swift",
        "toolsVersion", "5.9",
        "sha256", "b".repeat(64),
        "content", Base64.getEncoder().encodeToString(
            manifest.getBytes(StandardCharsets.UTF_8)))));
    when(staging.listItems(3L)).thenReturn(List.of(stagedItem(attributes)));

    var response = adapter.generatedMetadata(runtime, 3L, "acme/demo/1.0.0/Package.swift", true,
        "https://repo.example/repository/swift-hosted").orElseThrow();

    assertEquals(null, response.body());
    assertEquals("attachment; filename=\"Package@swift-5.9.swift\"",
        response.headers().get("Content-Disposition"));
  }

  @Test
  void stagingDeletionsAreRejected() {
    assertThrows(com.github.klboke.kkrepo.server.runtime.RepositoryExceptions.MethodNotAllowed.class,
        () -> adapter.delete(runtime, "acme/demo/1.0.0"));
  }

  private AssetBlobRecord blob() {
    Instant now = Instant.now();
    return new AssetBlobRecord(
        1L, 1L, "blob", new byte[32], "objects/blob", new byte[32], "1".repeat(40),
        "2".repeat(64), "3".repeat(32), 3L, "application/zip", "alice", "127.0.0.1",
        now, now, Map.of());
  }

  private StagingItemRecord stagedItem(Map<String, Object> extra) {
    Map<String, Object> attributes = new LinkedHashMap<>();
    attributes.put("swiftScope", "acme");
    attributes.put("swiftName", "demo");
    attributes.put("swiftVersion", "1.0.0");
    attributes.putAll(extra);
    return new StagingItemRecord(
        1L, 1L, 1L, RepositoryFormat.SWIFT, "swift/acme/demo/1.0.0.zip", new byte[32],
        "ADD", "STAGED", 1L, 1L, "application/zip", 1L, "2".repeat(64),
        "3".repeat(32), "1".repeat(40), null, null, null, attributes,
        Instant.now(), Instant.now());
  }

  @Test
  void preflightRejectsDeletes() {
    RepositoryRecord repository = new RepositoryRecord(
        1L, "swift-hosted", RepositoryFormat.SWIFT, RepositoryType.HOSTED, "swift-hosted",
        true, 1L, null, null, null, null, "ALLOW", true, Map.of());
    StagingItemRecord item = new StagingItemRecord(
        1L, 1L, 1L, RepositoryFormat.SWIFT, "swift/acme/demo/1.0.0.zip", new byte[32],
        "DELETE", "STAGED", 1L, 1L, "application/zip", 1L, "2".repeat(64),
        "3".repeat(32), "1".repeat(40), null, null, null, Map.of(), Instant.now(), Instant.now());
    assertNotNull(adapter.validateItem(repository, item, null));
  }
}
