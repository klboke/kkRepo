package com.github.klboke.kkrepo.server.docker;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.AssetBlobRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.StagingItemRecord;
import com.github.klboke.kkrepo.protocol.docker.DockerProtocolException;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import com.github.klboke.kkrepo.server.raw.RawHostedService;
import java.io.ByteArrayInputStream;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

class DockerStagingContentAdapterTest {
  private final RawHostedService hosted = mock(RawHostedService.class);
  private final DockerHostedService dockerHosted = mock(DockerHostedService.class);
  private final DockerStagingContentAdapter adapter =
      new DockerStagingContentAdapter(hosted, dockerHosted);
  private final RepositoryRuntime runtime = new RepositoryRuntime(
      1L, "docker-hosted", RepositoryFormat.DOCKER, RepositoryType.HOSTED, "docker-hosted",
      true, 1L, "ALLOW", null, null, true, null, null, null, null, null, List.of());
  private final String path = "manifest/library/alpine/latest";

  @Test
  void normalizesOnlyManifestPaths() {
    assertTrue(adapter.normalizePath(path).isPresent());
    assertTrue(adapter.normalizePath("blobs/sha256:abc").isEmpty());
    assertTrue(adapter.normalizePath("blob/sha256:abc").isPresent());
    assertTrue(adapter.normalizePath("manifest/library").isEmpty());
  }

  @Test
  void stagesManifestTagsFromThePublishRequest() throws Exception {
    when(hosted.storeStagedBlob(
        eq(runtime), eq(path), any(), eq("application/vnd.oci.image.manifest.v1+json"),
        any(), any(), any()))
        .thenReturn(blob());
    MockHttpServletRequest request = new MockHttpServletRequest("PUT", "/v2/docker-hosted/library/alpine/manifests/latest");
    request.setContentType("application/vnd.oci.image.manifest.v1+json");
    request.addParameter("tag", "latest");
    request.setContent("{}".getBytes(java.nio.charset.StandardCharsets.UTF_8));

    DockerStagingContentAdapter.StagedUpload upload = adapter.stageRequest(
        runtime, path, request, "alice", "127.0.0.1").orElseThrow();

    assertEquals(path, upload.logicalPath());
    assertEquals(List.of("latest"), upload.attributes().get("dockerTags"));
  }

  @Test
  void promotionBindsTheManifestAndTags() throws Exception {
    when(dockerHosted.putManifest(any(), eq("library/alpine"), eq("latest"), any(), any(), any(),
        any(), any())).thenReturn(DockerResponse.noBody(201));
    StagingItemRecord item = new StagingItemRecord(
        1L, 1L, 1L, RepositoryFormat.DOCKER, path, new byte[32], "ADD", "STAGED",
        1L, 1L, "application/vnd.oci.image.manifest.v1+json", 2L, "2".repeat(64),
        "3".repeat(32), "1".repeat(40), path, null, null,
        Map.of("dockerTags", List.of("latest")), Instant.now(), Instant.now());

    assertEquals("published", adapter.promote(
        runtime, item, () -> new ByteArrayInputStream(new byte[] {1}), "alice", "127.0.0.1")
        .orElseThrow());
    verify(dockerHosted).putManifest(
        eq(runtime), eq("library/alpine"), eq("latest"), any(),
        eq("application/vnd.oci.image.manifest.v1+json"), eq(List.of("latest")),
        eq("alice"), eq("127.0.0.1"));
  }

  @Test
  void blobRetentionItemsDoNotPublishLiveRows() {
    StagingItemRecord item = new StagingItemRecord(
        1L, 1L, 1L, RepositoryFormat.DOCKER, "blob/sha256:abc", new byte[32], "ADD", "STAGED",
        1L, 1L, "application/octet-stream", 1L, "2".repeat(64), "3".repeat(32),
        "1".repeat(40), null, null, null, Map.of("dockerBlob", true), Instant.now(), Instant.now());
    assertEquals("retained", adapter.promote(
        runtime, item, () -> new ByteArrayInputStream(new byte[] {1}), "alice", "127.0.0.1")
        .orElseThrow());
  }

  private static AssetBlobRecord blob() {
    Instant now = Instant.now();
    return new AssetBlobRecord(
        1L, 1L, "blob", new byte[32], "objects/blob", new byte[32], "1".repeat(40),
        "2".repeat(64), "3".repeat(32), 2L, "application/vnd.oci.image.manifest.v1+json",
        "alice", "127.0.0.1", now, now, Map.of());
  }

  @Test
  void aStreamedManifestIsStagedWithoutTagsAndUnsupportedPathsAreRefused() throws Exception {
    when(hosted.storeStagedBlob(eq(runtime), eq(path), any(), any(), any(), any(), any()))
        .thenReturn(blob());
    DockerStagingContentAdapter.StagedUpload upload = adapter.stage(
        runtime, "/" + path, new ByteArrayInputStream(new byte[] {1}),
        "application/vnd.oci.image.manifest.v1+json", "alice", "127.0.0.1");
    assertEquals(path, upload.logicalPath());
    assertEquals(List.of(), upload.attributes().get("dockerTags"));

    DockerProtocolException error = assertThrows(DockerProtocolException.class,
        () -> adapter.stage(runtime, "tags/list", new ByteArrayInputStream(new byte[] {1}),
            "application/json", "alice", "127.0.0.1"));
    assertEquals(405, error.status());
    assertTrue(adapter.stageRequest(
        runtime, "tags/list", new MockHttpServletRequest(), "alice", "127.0.0.1").isEmpty());
    assertTrue(adapter.normalizePath("blob/").isEmpty());
    verify(hosted).storeStagedBlob(any(), any(), any(), any(), any(), any(), any());
  }

  @Test
  void anInterruptedManifestUploadStagesNothing() {
    MockHttpServletRequest request = new MockHttpServletRequest() {
      @Override
      public jakarta.servlet.ServletInputStream getInputStream() {
        return new org.springframework.mock.web.DelegatingServletInputStream(
            new ByteArrayInputStream(new byte[] {1})) {
          @Override
          public void close() throws java.io.IOException {
            throw new java.io.IOException("client disconnected");
          }
        };
      }
    };
    assertThrows(java.io.UncheckedIOException.class,
        () -> adapter.stageRequest(runtime, path, request, "alice", "127.0.0.1"));
  }

  @Test
  void deletionRemovesManifestsButNeverSharedBlobs() throws Exception {
    when(dockerHosted.deleteManifest(runtime, "library/alpine", "latest"))
        .thenReturn(DockerResponse.noBody(202), DockerResponse.noBody(404));
    assertTrue(adapter.delete(runtime, path));
    assertFalse(adapter.delete(runtime, path));
    assertFalse(adapter.delete(runtime, "blob/sha256:abc"));
    for (String malformed : new String[] {null, "tags/list", "manifest/latest", "manifest/a/"}) {
      assertThrows(DockerProtocolException.class, () -> adapter.delete(runtime, malformed));
    }
    verify(dockerHosted, org.mockito.Mockito.times(2)).deleteManifest(any(), any(), any());
  }

  @Test
  void promotionWithoutRecordedTagsPublishesOnlyTheReference() throws Exception {
    when(dockerHosted.putManifest(any(), any(), any(), any(), any(), any(), any(), any()))
        .thenReturn(DockerResponse.noBody(201));
    for (Map<String, Object> attributes : java.util.Arrays.<Map<String, Object>>asList(
        null, Map.of("dockerTags", "latest"))) {
      adapter.promote(runtime, manifest(attributes),
          () -> new ByteArrayInputStream(new byte[] {1}), "alice", "127.0.0.1");
    }
    verify(dockerHosted, org.mockito.Mockito.times(2)).putManifest(
        eq(runtime), eq("library/alpine"), eq("latest"), any(), any(), eq(List.of()),
        eq("alice"), eq("127.0.0.1"));
    assertThrows(java.io.UncheckedIOException.class, () -> adapter.promote(
        runtime, manifest(Map.of()), () -> brokenStream(), "alice", "127.0.0.1"));
  }

  private StagingItemRecord manifest(Map<String, Object> attributes) {
    return new StagingItemRecord(
        1L, 1L, 1L, RepositoryFormat.DOCKER, path, new byte[32], "ADD", "STAGED",
        1L, 1L, "application/vnd.oci.image.manifest.v1+json", 2L, "2".repeat(64),
        "3".repeat(32), "1".repeat(40), path, null, null, attributes, Instant.now(), Instant.now());
  }

  /** A blob whose object-store connection breaks while the replay finishes reading it. */
  private static java.io.InputStream brokenStream() {
    return new ByteArrayInputStream(new byte[] {1}) {
      @Override
      public void close() throws java.io.IOException {
        throw new java.io.IOException("connection reset");
      }
    };
  }
}
