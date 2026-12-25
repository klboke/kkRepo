package com.github.klboke.kkrepo.server.nuget;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.persistence.jdbc.api.AssetDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.StagingDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.AssetBlobRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.AssetRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.StagingItemRecord;
import com.github.klboke.kkrepo.server.raw.RawHostedService;
import com.github.klboke.kkrepo.server.runtime.RepositoryExceptions;
import com.github.klboke.kkrepo.server.runtime.RepositoryResponse;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import com.github.klboke.kkrepo.staging.StagingContentAdapter.StagedUpload;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockPart;

/** Stages real nupkg files and reads the indexes a NuGet client restores from. */
class NugetStagingPublicationTest {
  private static final String BASE = "https://repo.example/repository/nuget-hosted";
  private static final String VERSIONS = "v3-flatcontainer/demo/index.json";
  private static final String REGISTRATION = "v3/registration5-semver1/demo/index.json";

  private final ObjectMapper mapper = new ObjectMapper();
  private final RawHostedService hosted = mock(RawHostedService.class);
  private final AssetDao assets = mock(AssetDao.class);
  private final StagingDao staging = mock(StagingDao.class);
  private final NugetService nuget = new NugetService(hosted, null, assets, mapper);
  private final NugetStagingContentAdapter adapter =
      new NugetStagingContentAdapter(hosted, nuget, staging);
  private final AtomicReference<byte[]> stored = new AtomicReference<>();
  private final RepositoryRuntime runtime = new RepositoryRuntime(
      1L, "nuget-hosted", RepositoryFormat.NUGET, RepositoryType.HOSTED, "nuget-hosted", true,
      1L, "ALLOW", null, null, true, null, null, null, null, null, List.of());

  @BeforeEach
  void storeUploads() {
    when(hosted.storeStagedBlobFile(any(), anyString(), any(), any(), any(), any(), any()))
        .thenAnswer(call -> {
          stored.set(Files.readAllBytes(call.<Path>getArgument(2)));
          return blob();
        });
  }

  @Test
  void aMultipartClientPushStagesTheEnclosedPackage() throws Exception {
    byte[] nupkg = nupkg("Demo", "2.0.0");
    // dotnet nuget push and nuget.exe always send the package as a multipart file part.
    MockHttpServletRequest request = multipart();
    request.addPart(new MockPart("empty", new byte[0]));
    request.addPart(new MockPart("package", "package.nupkg", nupkg));

    StagedUpload upload = adapter.stageRequest(
        runtime, "api/v2/package", request, "alice", "127.0.0.1").orElseThrow();

    assertArrayEquals(nupkg, stored.get());
    assertEquals("Demo", upload.attributes().get("nugetId"));
    assertEquals("2.0.0", upload.attributes().get("nugetVersion"));
  }

  @Test
  void aMultipartPushWithoutAPackageIsRejectedBeforeStorage() {
    MockHttpServletRequest request = multipart();
    request.addPart(new MockPart("comment", "hello".getBytes(StandardCharsets.UTF_8)));

    assertThrows(RepositoryExceptions.LayoutPolicyViolation.class, () -> adapter.stageRequest(
        runtime, "api/v2/package", request, "alice", "127.0.0.1"));
    verify(hosted, never()).storeStagedBlobFile(any(), any(), any(), any(), any(), any(), any());
  }

  @Test
  void aStagedVersionIsRestorableNextToTheLiveOnes() throws Exception {
    live("v3-flatcontainer/demo/1.0.0/demo.1.0.0.nupkg");
    stagedItems(stageRaw("Demo", "2.0.0"));

    assertEquals(List.of("1.0.0", "2.0.0"), versions());
    JsonNode registration = json(
        adapter.generatedMetadata(runtime, 9L, REGISTRATION, false, BASE).orElseThrow());
    String document = registration.toString();
    assertTrue(document.contains("\"version\":\"1.0.0\""), document);
    assertTrue(document.contains(
        BASE + "/v3-flatcontainer/demo/2.0.0/demo.2.0.0.nupkg"), document);
    RepositoryResponse head =
        adapter.generatedMetadata(runtime, 9L, VERSIONS, true, BASE).orElseThrow();
    assertFalse(head.hasBody());
  }

  @Test
  void aPackageIdCanAppearEntirelyThroughStaging() throws Exception {
    when(assets.listAssetsByPrefix(anyLong(), anyString())).thenReturn(List.of());
    stagedItems(stageRaw("Demo", "1.0.0"));

    assertEquals(List.of("1.0.0"), versions());
    assertTrue(json(adapter.generatedMetadata(runtime, 9L, REGISTRATION, false, BASE)
        .orElseThrow()).toString().contains("\"version\":\"1.0.0\""));
  }

  @Test
  void theSemVer1RegistrationHidesStagedSemVer2Versions() throws Exception {
    live("v3-flatcontainer/demo/1.0.0/demo.1.0.0.nupkg");
    stagedItems(stageRaw("Demo", "2.0.0-beta.1"));

    assertFalse(json(adapter.generatedMetadata(runtime, 9L, REGISTRATION, false, BASE)
        .orElseThrow()).toString().contains("2.0.0-beta.1"));
    assertEquals(List.of("1.0.0", "2.0.0-beta.1"), versions());
  }

  @Test
  void onlyIndexesOfAStagedPackageAreGenerated() {
    stagedItems(
        item(2L, RepositoryFormat.NUGET, Map.of("nugetId", "demo", "nugetVersion", "9.0.0")),
        item(1L, RepositoryFormat.NUGET, Map.of("nugetId", "other", "nugetVersion", "9.0.0")),
        item(1L, RepositoryFormat.NUGET, Map.of()));
    assertTrue(adapter.generatedMetadata(runtime, 9L, VERSIONS, false, BASE).isEmpty());
    assertTrue(adapter.generatedMetadata(
        runtime, 9L, "v3-flatcontainer/demo/1.0.0/demo.1.0.0.nupkg", false, BASE).isEmpty());

    stagedItems(item(1L, RepositoryFormat.NUGET,
        Map.of("nugetId", "demo", "nugetVersion", "1.0.0")));
    // A registration document needs absolute links.
    assertTrue(adapter.generatedMetadata(runtime, 9L, REGISTRATION, false, null).isEmpty());
  }

  @Test
  void unreadableAndInvalidPackagesNeverReachTheBlobStore() {
    assertThrows(RepositoryExceptions.MethodNotAllowed.class, () -> adapter.stage(
        runtime, "api/v2/package", new ByteArrayInputStream(new byte[] {1, 2, 3}),
        "application/octet-stream", "alice", "127.0.0.1"));
    InputStream broken = new InputStream() {
      @Override
      public int read() throws IOException {
        throw new IOException("client disconnected");
      }
    };
    assertThrows(RepositoryExceptions.BadRequestException.class, () -> adapter.stage(
        runtime, "api/v2/package", broken, "application/octet-stream", "alice", "127.0.0.1"));

    verify(hosted, never()).storeStagedBlobFile(any(), any(), any(), any(), any(), any(), any());
  }

  @Test
  void promotionAndDeletionReportTheLiveOutcome() {
    NugetService writer = mock(NugetService.class);
    NugetStagingContentAdapter replay = new NugetStagingContentAdapter(hosted, writer, staging);
    when(writer.deletePackage(runtime, "demo/1.0.0"))
        .thenReturn(RepositoryResponse.noBody(204), RepositoryResponse.noBody(404));
    assertTrue(replay.delete(runtime, "demo/1.0.0"));
    assertFalse(replay.delete(runtime, "demo/1.0.0"));

    StagingItemRecord item = item(1L, RepositoryFormat.NUGET, Map.of());
    assertThrows(UncheckedIOException.class, () -> replay.promote(runtime, item, () -> brokenStream(), "alice", "127.0.0.1"));
  }

  private List<String> versions() throws IOException {
    List<String> versions = new ArrayList<>();
    json(adapter.generatedMetadata(runtime, 9L, VERSIONS, false, BASE).orElseThrow())
        .path("versions").forEach(version -> versions.add(version.asText()));
    return versions;
  }

  private StagingItemRecord stageRaw(String id, String version) throws IOException {
    StagedUpload upload = adapter.stage(
        runtime, " ", new ByteArrayInputStream(nupkg(id, version)),
        "application/octet-stream", "alice", "127.0.0.1");
    assertEquals("api/v2/package", upload.attributes().get("nugetPublishPath"));
    return item(1L, RepositoryFormat.NUGET, upload.attributes());
  }

  private void stagedItems(StagingItemRecord... items) {
    when(staging.listItems(9L)).thenReturn(List.of(items));
  }

  private void live(String path) {
    AssetRecord asset = new AssetRecord(
        1L, 1L, null, 1L, RepositoryFormat.NUGET, path, new byte[] {1}, path, "nuget",
        "application/octet-stream", 1L, null, null, Map.of());
    when(assets.listAssetsByPrefix(anyLong(), anyString())).thenAnswer(call ->
        path.startsWith(call.getArgument(1)) ? List.of(asset) : List.of());
  }

  private JsonNode json(RepositoryResponse response) throws IOException {
    return mapper.readTree(response.body().readAllBytes());
  }

  private static MockHttpServletRequest multipart() {
    MockHttpServletRequest request = new MockHttpServletRequest("PUT", "/repository/nuget-hosted/");
    request.setContentType("multipart/form-data; boundary=x");
    request.setContent("--x\r\n".getBytes(StandardCharsets.UTF_8));
    return request;
  }

  private static StagingItemRecord item(
      long repositoryId, RepositoryFormat format, Map<String, Object> attributes) {
    return new StagingItemRecord(
        1L, 9L, repositoryId, format, "demo.nupkg", new byte[32], "ADD", "STAGED",
        1L, 1L, "application/octet-stream", 1L, "2".repeat(64), "3".repeat(32),
        "1".repeat(40), null, null, null, attributes, Instant.EPOCH, Instant.EPOCH);
  }

  private static byte[] nupkg(String id, String version) throws IOException {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    try (ZipOutputStream zip = new ZipOutputStream(out)) {
      zip.putNextEntry(new ZipEntry(id + ".nuspec"));
      zip.write(("<?xml version=\"1.0\"?><package><metadata><id>" + id + "</id><version>"
          + version + "</version></metadata></package>").getBytes(StandardCharsets.UTF_8));
      zip.closeEntry();
    }
    return out.toByteArray();
  }

  private static AssetBlobRecord blob() {
    return new AssetBlobRecord(
        1L, 1L, "blob", new byte[32], "objects/blob", new byte[32], "1".repeat(40),
        "2".repeat(64), "3".repeat(32), 1L, "application/octet-stream", "alice",
        "127.0.0.1", Instant.EPOCH, Instant.EPOCH, Map.of());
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
