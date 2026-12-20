package com.github.klboke.kkrepo.server.rubygems;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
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
import com.github.klboke.kkrepo.persistence.jdbc.api.model.AssetRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.RepositoryRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.StagingItemRecord;
import com.github.klboke.kkrepo.server.runtime.RepositoryExceptions;
import com.github.klboke.kkrepo.server.runtime.RepositoryResponse;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import com.github.klboke.kkrepo.server.raw.RawHostedService;
import jakarta.servlet.http.HttpServletRequest;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class RubygemsStagingContentAdapterTest {
  private final RawHostedService hosted = mock(RawHostedService.class);
  private final RubygemsService rubygemsHosted = mock(RubygemsService.class);
  private final StagingDao staging = mock(StagingDao.class);
  private final RubygemsStagingContentAdapter adapter =
      new RubygemsStagingContentAdapter(hosted, rubygemsHosted, staging);
  private final RepositoryRuntime runtime = new RepositoryRuntime(
      1L, "gems-hosted", RepositoryFormat.RUBYGEMS, RepositoryType.HOSTED, "gems-hosted",
      true, 1L, "ALLOW", null, null, true, null, null, null, null, null, List.of());
  private final String gemPath = "gems/demo-1.0.0.gem";

  @Test
  void supportsOnlyRubygemsFormats() {
    assertTrue(adapter.supports(RepositoryFormat.RUBYGEMS));
    assertFalse(adapter.supports(RepositoryFormat.MAVEN2));
  }

  @Test
  void normalizePathTrimsSlashesAndRejectsTraversal() {
    assertEquals(java.util.Optional.of("api/v1/gems"), adapter.normalizePath("//api/v1/gems"));
    assertTrue(adapter.normalizePath(null).isEmpty());
    assertTrue(adapter.normalizePath("gems/../secret").isEmpty());
  }

  @Test
  void stageUsesTheGemPathDerivedFromTheUpload() throws Exception {
    when(rubygemsHosted.planPush(any())).thenReturn(new RubygemsService.UploadPlan(
        gemPath, "demo", "1.0.0", new RubygemsService.GemMetadata(
            "demo", "1.0.0", "ruby", List.of(), "a".repeat(64), "Demo", List.of("Alice"))));
    when(hosted.storeStagedBlobFile(
        eq(runtime), eq(gemPath), any(), any(), any(), any(), any()))
        .thenReturn(blob());
    RubygemsStagingContentAdapter.StagedUpload upload = adapter.stage(
        runtime, "api/v1/gems", new ByteArrayInputStream(new byte[] {1}),
        "application/octet-stream", "alice", "127.0.0.1");
    assertEquals(gemPath, upload.logicalPath());
  }

  @Test
  void promotionReplaysTheNormalRubygemsPushWriter() {
    when(rubygemsHosted.push(any(), any(), any(), any(), any()))
        .thenReturn(RepositoryResponse.noBody(200));
    StagingItemRecord item = item();
    assertEquals("published", adapter.promote(
        runtime, item, () -> new ByteArrayInputStream(new byte[] {1}), "alice", "127.0.0.1")
        .orElseThrow());
    verify(rubygemsHosted).push(
        eq(runtime), any(), any(), eq("alice"), eq("127.0.0.1"));
  }

  @Test
  void preflightRejectsDeletesAndExistingGems() {
    RepositoryRecord repository = new RepositoryRecord(
        1L, "gems-hosted", RepositoryFormat.RUBYGEMS, RepositoryType.HOSTED, "gems-hosted",
        true, 1L, null, null, null, null, "ALLOW", true, Map.of());
    assertTrue(adapter.validateItem(repository, itemWithAction("DELETE"), null) != null);
    assertTrue(adapter.validateItem(repository, itemWithAction("ADD"), mock(AssetRecord.class)) != null);
    assertTrue(adapter.supportsPublication("api/v1/gems"));
  }

  @Test
  @SuppressWarnings("unchecked")
  void mergesStagedGemsIntoTheCompactIndex() {
    Map<String, Object> descriptor = new LinkedHashMap<>();
    descriptor.put("name", "demo");
    descriptor.put("version", "1.0.0");
    descriptor.put("platform", "ruby");
    descriptor.put("sha256", "a".repeat(64));
    descriptor.put("summary", "Demo");
    descriptor.put("authors", List.of("Alice"));
    descriptor.put("dependencies", List.of(
        Map.of("name", "rake", "requirements", List.of(">= 13"))));
    StagingItemRecord staged = new StagingItemRecord(
        1L, 1L, 1L, RepositoryFormat.RUBYGEMS, gemPath, new byte[32], "ADD", "STAGED",
        1L, 1L, "application/octet-stream", 1L, "2".repeat(64), "3".repeat(32),
        "1".repeat(40), null, null, null,
        Map.of("gemMetadata", descriptor), Instant.now(), Instant.now());
    when(staging.listItems(8L)).thenReturn(List.of(staged));
    when(rubygemsHosted.stagedCompactVersions(any(), any(), any(), anyBoolean()))
        .thenReturn(RepositoryResponse.noBody(200));

    assertTrue(adapter.generatedMetadata(runtime, 8L, "versions", false).isPresent());

    org.mockito.ArgumentCaptor<List<RubygemsService.GemMetadata>> gems =
        org.mockito.ArgumentCaptor.forClass(List.class);
    org.mockito.ArgumentCaptor<Set<String>> deleted =
        org.mockito.ArgumentCaptor.forClass(Set.class);
    verify(rubygemsHosted).stagedCompactVersions(
        eq(runtime), gems.capture(), deleted.capture(), eq(false));
    assertEquals("demo", gems.getValue().getFirst().name());
    assertEquals("rake", gems.getValue().getFirst().dependencies().getFirst().name());
    assertTrue(deleted.getValue().isEmpty());
  }

  @Test
  void leavesTheLiveIndexAloneWhenNothingIsStaged() {
    when(staging.listItems(8L)).thenReturn(List.of());
    assertTrue(adapter.generatedMetadata(runtime, 8L, "versions", false).isEmpty());
  }

  @Test
  @SuppressWarnings("unchecked")
  void stageCapturesDependencyMetadataForTheStagedDescriptor() throws Exception {
    when(rubygemsHosted.planPush(any())).thenReturn(new RubygemsService.UploadPlan(
        gemPath, "demo", "1.0.0", new RubygemsService.GemMetadata(
            "demo", "1.0.0", "ruby",
            List.of(new RubygemsService.GemDependency("rake", List.of(">= 13"))),
            "a".repeat(64), "Demo", List.of("Alice"))));
    when(hosted.storeStagedBlobFile(any(), any(), any(), any(), any(), any(), any()))
        .thenReturn(blob());

    RubygemsStagingContentAdapter.StagedUpload upload = adapter.stage(
        runtime, "api/v1/gems", new ByteArrayInputStream(new byte[] {1}),
        "application/octet-stream", "alice", null);

    Map<String, Object> descriptor = (Map<String, Object>) upload.attributes().get("gemMetadata");
    assertEquals(List.of(Map.of("name", "rake", "requirements", List.of(">= 13"))),
        descriptor.get("dependencies"));
  }

  @Test
  void stageRejectsUnreadableUploadBodies() {
    InputStream broken = new InputStream() {
      @Override
      public int read() throws IOException {
        throw new IOException("boom");
      }
    };

    assertThrows(RepositoryExceptions.BadRequestException.class, () -> adapter.stage(
        runtime, "api/v1/gems", broken, "application/octet-stream", "alice", null));
  }

  @Test
  void stageRequestReadsTheServletBody() throws Exception {
    HttpServletRequest request = mock(HttpServletRequest.class);
    when(request.getInputStream()).thenReturn(servletBody(new byte[] {1}));
    when(request.getContentType()).thenReturn("application/octet-stream");
    when(rubygemsHosted.planPush(any())).thenReturn(new RubygemsService.UploadPlan(
        gemPath, "demo", "1.0.0", new RubygemsService.GemMetadata(
            "demo", "1.0.0", "ruby", List.of(), "a".repeat(64), "Demo", List.of("Alice"))));
    when(hosted.storeStagedBlobFile(any(), any(), any(), any(), any(), any(), any()))
        .thenReturn(blob());

    assertTrue(adapter.stageRequest(
        runtime, "api/v1/gems", request, "alice", "127.0.0.1").isPresent());
  }

  @Test
  void stageRequestWrapsUnreadableServletBodies() throws Exception {
    HttpServletRequest request = mock(HttpServletRequest.class);
    when(request.getInputStream()).thenThrow(new IOException("boom"));

    assertThrows(UncheckedIOException.class, () -> adapter.stageRequest(
        runtime, "api/v1/gems", request, "alice", null));
  }

  @Test
  void deleteReportsTheRubygemsWriterOutcome() {
    when(rubygemsHosted.delete(runtime, gemPath))
        .thenReturn(RepositoryResponse.noBody(204))
        .thenReturn(RepositoryResponse.noBody(404));

    assertTrue(adapter.delete(runtime, gemPath));
    assertFalse(adapter.delete(runtime, gemPath));
  }

  @Test
  void preflightAcceptsNewGems() {
    RepositoryRecord repository = new RepositoryRecord(
        1L, "gems-hosted", RepositoryFormat.RUBYGEMS, RepositoryType.HOSTED, "gems-hosted",
        true, 1L, null, null, null, null, "ALLOW", true, Map.of());

    assertNull(adapter.validateItem(repository, itemWithAction("ADD"), null));
  }

  @Test
  void promotionWrapsUnreadableStagedBodies() {
    InputStream body = new ByteArrayInputStream(new byte[] {1}) {
      @Override
      public void close() throws IOException {
        throw new IOException("boom");
      }
    };
    when(rubygemsHosted.push(any(), any(), any(), any(), any()))
        .thenReturn(RepositoryResponse.noBody(200));

    assertThrows(UncheckedIOException.class, () -> adapter.promote(
        runtime, item(), () -> body, "alice", null));
  }

  @Test
  void generatedMetadataLeavesUnrelatedPathsAlone() {
    assertTrue(adapter.generatedMetadata(runtime, 8L, "other/path", false).isEmpty());
    assertTrue(adapter.generatedMetadata(runtime, 8L, "..", false).isEmpty());
  }

  @Test
  void generatedMetadataIgnoresForeignItemsAndCollectsDeletions() {
    when(staging.listItems(8L)).thenReturn(List.of(
        stagedItem(2L, RepositoryFormat.RUBYGEMS, "ADD", Map.of()),
        stagedItem(1L, RepositoryFormat.MAVEN2, "ADD", Map.of()),
        stagedItem(1L, RepositoryFormat.RUBYGEMS, "DELETE", Map.of())));
    when(rubygemsHosted.stagedCompactVersions(any(), any(), any(), anyBoolean()))
        .thenReturn(RepositoryResponse.noBody(200));

    assertTrue(adapter.generatedMetadata(runtime, 8L, "versions", false).isPresent());

    ArgumentCaptor<Set<String>> deleted = ArgumentCaptor.forClass(Set.class);
    verify(rubygemsHosted).stagedCompactVersions(
        eq(runtime), eq(List.of()), deleted.capture(), eq(false));
    assertEquals(Set.of(gemPath), deleted.getValue());
  }

  @Test
  void servesStagedGemInfoFromCapturedMetadata() {
    Map<String, Object> descriptor = new LinkedHashMap<>();
    descriptor.put("name", "demo");
    descriptor.put("version", "1.0.0");
    when(staging.listItems(8L)).thenReturn(List.of(
        stagedItem(1L, RepositoryFormat.RUBYGEMS, "ADD", Map.of("gemMetadata", descriptor))));
    when(rubygemsHosted.stagedCompactInfo(any(), any(), any(), any(), anyBoolean()))
        .thenReturn(RepositoryResponse.noBody(200));

    assertTrue(adapter.generatedMetadata(runtime, 8L, "info/demo", false).isPresent());

    @SuppressWarnings("unchecked")
    ArgumentCaptor<List<RubygemsService.GemMetadata>> gems = ArgumentCaptor.forClass(List.class);
    verify(rubygemsHosted).stagedCompactInfo(
        eq(runtime), eq("demo"), gems.capture(), any(), eq(false));
    assertEquals("ruby", gems.getValue().getFirst().platform());
  }

  @Test
  @SuppressWarnings("unchecked")
  void stagedDescriptorRowsSkipIncompleteMetadata() {
    Map<String, Object> incompleteDependency = Map.of(
        "name", "demo", "version", "1.0.0",
        "dependencies", List.of(
            Map.of("requirements", List.of(">= 1")),
            "not-a-map",
            Map.of("name", "rake", "requirements", "not-a-list")),
        "authors", "Alice");
    when(staging.listItems(8L)).thenReturn(List.of(
        stagedItem(1L, RepositoryFormat.RUBYGEMS, "ADD", Map.of("gemMetadata", "not-a-map")),
        stagedItem(1L, RepositoryFormat.RUBYGEMS, "ADD",
            Map.of("gemMetadata", Map.of("version", "1.0.0"))),
        stagedItem(1L, RepositoryFormat.RUBYGEMS, "ADD",
            Map.of("gemMetadata", Map.of("name", "demo"))),
        stagedItem(1L, RepositoryFormat.RUBYGEMS, "ADD",
            Map.of("gemMetadata", incompleteDependency))));
    when(rubygemsHosted.stagedCompactVersions(any(), any(), any(), anyBoolean()))
        .thenReturn(RepositoryResponse.noBody(200));

    assertTrue(adapter.generatedMetadata(runtime, 8L, "versions", false).isPresent());

    ArgumentCaptor<List<RubygemsService.GemMetadata>> gems = ArgumentCaptor.forClass(List.class);
    verify(rubygemsHosted).stagedCompactVersions(
        eq(runtime), gems.capture(), any(), anyBoolean());
    assertEquals(1, gems.getValue().size());
    RubygemsService.GemMetadata gem = gems.getValue().getFirst();
    assertEquals("ruby", gem.platform());
    assertEquals("", gem.sha256());
    assertEquals("", gem.summary());
    assertEquals(List.of(), gem.authors());
    assertEquals(List.of(new RubygemsService.GemDependency("rake", List.of())),
        gem.dependencies());
  }

  private static jakarta.servlet.ServletInputStream servletBody(byte[] bytes) {
    ByteArrayInputStream delegate = new ByteArrayInputStream(bytes);
    return new jakarta.servlet.ServletInputStream() {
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
      public void setReadListener(jakarta.servlet.ReadListener listener) {
      }
    };
  }

  private StagingItemRecord stagedItem(
      long repositoryId, RepositoryFormat format, String action, Map<String, Object> attributes) {
    return new StagingItemRecord(
        1L, 1L, repositoryId, format, gemPath, new byte[32], action, "STAGED",
        1L, 1L, "application/octet-stream", 1L, "2".repeat(64), "3".repeat(32),
        "1".repeat(40), null, null, null, attributes, Instant.now(), Instant.now());
  }

  private StagingItemRecord item() {
    return itemWithAction("ADD");
  }

  private StagingItemRecord itemWithAction(String action) {
    return new StagingItemRecord(
        1L, 1L, 1L, RepositoryFormat.RUBYGEMS, gemPath, new byte[32], action, "STAGED",
        1L, 1L, "application/octet-stream", 1L, "2".repeat(64), "3".repeat(32),
        "1".repeat(40), null, null, null, Map.of(), Instant.now(), Instant.now());
  }

  private static AssetBlobRecord blob() {
    Instant now = Instant.now();
    return new AssetBlobRecord(
        1L, 1L, "blob", new byte[32], "objects/blob", new byte[32], "1".repeat(40),
        "2".repeat(64), "3".repeat(32), 1L, "application/octet-stream", "alice",
        "127.0.0.1", now, now, Map.of());
  }
}
