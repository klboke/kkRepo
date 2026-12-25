package com.github.klboke.kkrepo.server.pub;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.persistence.jdbc.api.StagingDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.AssetRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.RepositoryRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.StagingItemRecord;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import java.io.ByteArrayInputStream;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class PubStagingContentAdapterTest {
  private final PubHostedService pubHosted = mock(PubHostedService.class);
  private final StagingDao staging = mock(StagingDao.class);
  private final ObjectMapper objectMapper = new ObjectMapper();
  private final PubStagingContentAdapter adapter =
      new PubStagingContentAdapter(pubHosted, objectMapper, staging);
  private final RepositoryRuntime runtime = new RepositoryRuntime(
      1L, "pub-hosted", RepositoryFormat.PUB, RepositoryType.HOSTED, "pub-hosted", true,
      1L, "ALLOW", null, null, true, null, null, null, null, null, List.of());
  private final String path = "packages/demo-1.0.0.tar.gz";

  @Test
  void normalizesArchivePaths() {
    assertEquals(path, adapter.normalizePath("/" + path).orElseThrow());
    assertTrue(adapter.normalizePath("../demo").isEmpty());
  }

  @Test
  void promotionReplaysThePubArchiveWriter() {
    when(pubHosted.uploadArchive(any(), any(), any(), any(), any())).thenReturn(path);
    StagingItemRecord item = item();
    assertEquals("published", adapter.promote(
        runtime, item, () -> new ByteArrayInputStream(new byte[] {1}), "alice", "127.0.0.1")
        .orElseThrow());
    verify(pubHosted).uploadArchive(
        eq(runtime), any(), eq("alice"), eq("127.0.0.1"), eq("staging"));
  }

  @Test
  void mergesStagedReleasesIntoThePackageMetadata() throws Exception {
    when(pubHosted.packageEntries(any(), any(), any())).thenReturn(List.of());
    when(pubHosted.packageMetadataBodyFromEntries(any(), any())).thenAnswer(invocation -> {
      List<Map<String, Object>> entries = invocation.getArgument(1);
      return Map.of(
          "name", invocation.getArgument(0),
          "latest", entries.isEmpty() ? Map.of() : entries.get(entries.size() - 1),
          "versions", entries);
    });
    StagingItemRecord staged = new StagingItemRecord(
        1L, 1L, 1L, RepositoryFormat.PUB, "packages/demo/versions/1.0.0.tar.gz",
        new byte[32], "ADD", "STAGED", 1L, 1L, "application/octet-stream", 1L,
        "2".repeat(64), "3".repeat(32), "1".repeat(40), null, null, null,
        Map.of("pubPackage", "demo", "pubVersion", "1.0.0",
            "archiveSha256", "4".repeat(64),
            "pubspec", Map.of("name", "demo", "version", "1.0.0"),
            "publishedAt", "2026-10-27T00:00:00Z"),
        Instant.now(), Instant.now());
    when(staging.listItems(3L)).thenReturn(List.of(staged));

    var response = adapter.generatedMetadata(
        runtime, 3L, "api/packages/demo", false, "https://repo.example/repository/pub-hosted")
        .orElseThrow();
    JsonNode body = objectMapper.readTree(response.body().readAllBytes());

    assertEquals("demo", body.path("name").asText());
    assertEquals("1.0.0", body.path("versions").get(0).path("version").asText());
    assertEquals("https://repo.example/repository/pub-hosted/api/archives/demo-1.0.0.tar.gz",
        body.path("versions").get(0).path("archive_url").asText());
  }

  @Test
  void mapsArchiveApiRequestsToTheStagedArchivePath() {
    assertEquals("packages/demo/versions/1.0.0.tar.gz",
        adapter.normalizePath("api/archives/demo-1.0.0.tar.gz").orElseThrow());
  }

  @Test
  void preflightRejectsDeletesAndExistingArchives() {
    RepositoryRecord repository = new RepositoryRecord(
        1L, "pub-hosted", RepositoryFormat.PUB, RepositoryType.HOSTED, "pub-hosted", true,
        1L, null, null, null, null, "ALLOW", true, Map.of());
    assertTrue(adapter.validateItem(repository, item("DELETE"), null) != null);
    assertTrue(adapter.validateItem(repository, item("ADD"), mock(AssetRecord.class)) != null);
  }

  private StagingItemRecord item() {
    return item("ADD");
  }

  private StagingItemRecord item(String action) {
    return new StagingItemRecord(
        1L, 1L, 1L, RepositoryFormat.PUB, path, new byte[32], action, "STAGED",
        1L, 1L, "application/octet-stream", 1L, "2".repeat(64), "3".repeat(32),
        "1".repeat(40), null, null, null, Map.of(), Instant.now(), Instant.now());
  }

  @Test
  void theStagedViewListsLiveAndStagedReleasesInVersionOrder() throws Exception {
    var components = mock(com.github.klboke.kkrepo.persistence.jdbc.api.ComponentDao.class);
    when(components.listByName(1L, "demo")).thenReturn(List.of(
        new com.github.klboke.kkrepo.persistence.jdbc.api.model.ComponentRecord(
            1L, 1L, RepositoryFormat.PUB, null, "demo", "1.2.0", "package", new byte[32],
            Map.of("archiveSha256", "a".repeat(64)), Instant.EPOCH)));
    PubStagingContentAdapter real = new PubStagingContentAdapter(
        new PubHostedService(null, components, null, null, null, null, null, objectMapper),
        objectMapper, staging);
    when(staging.listItems(3L)).thenReturn(List.of(
        staged(2L, Map.of("pubPackage", "demo", "pubVersion", "9.0.0")),
        staged(1L, Map.of("pubPackage", "other", "pubVersion", "9.0.0")),
        staged(1L, Map.of()),
        staged(1L, Map.of("pubPackage", "demo", "pubVersion", "1.10.0"))));

    JsonNode body = objectMapper.readTree(real.generatedMetadata(
        runtime, 3L, "api/packages/demo", false, "https://repo.example").orElseThrow()
        .body().readAllBytes());

    assertEquals(2, body.path("versions").size());
    assertEquals("1.10.0", body.path("latest").path("version").asText());
    assertEquals("demo", body.path("latest").path("pubspec").path("name").asText());
    assertEquals("a".repeat(64), body.path("versions").get(0).path("archive_sha256").asText());
    assertTrue(real.generatedMetadata(
        runtime, 3L, "api/packages/demo", false, null).isEmpty());
    assertTrue(real.generatedMetadata(
        runtime, 3L, "api/packages/unknown", false, "https://repo.example").isEmpty());
  }

  @Test
  void directStreamsAndDeletionsAreRefused() {
    assertThrows(com.github.klboke.kkrepo.server.runtime.RepositoryExceptions
        .BadRequestException.class, () -> adapter.stage(runtime, path,
            new ByteArrayInputStream(new byte[] {1}), null, "alice", "127.0.0.1"));
    assertThrows(com.github.klboke.kkrepo.server.runtime.RepositoryExceptions
        .MethodNotAllowed.class, () -> adapter.delete(runtime, path));
    org.junit.jupiter.api.Assertions.assertNull(
        adapter.validateItem(mock(RepositoryRecord.class), item("ADD"), null));
    assertThrows(java.io.UncheckedIOException.class, () -> adapter.promote(
        runtime, item(), () -> brokenStream(), "alice", "127.0.0.1"));
  }

  private static StagingItemRecord staged(long repositoryId, Map<String, Object> attributes) {
    return new StagingItemRecord(
        1L, 3L, repositoryId, RepositoryFormat.PUB, "demo", new byte[32], "ADD", "STAGED",
        1L, 1L, "application/octet-stream", 1L, "2".repeat(64), "3".repeat(32),
        "1".repeat(40), null, null, null, attributes, Instant.EPOCH, Instant.EPOCH);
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
