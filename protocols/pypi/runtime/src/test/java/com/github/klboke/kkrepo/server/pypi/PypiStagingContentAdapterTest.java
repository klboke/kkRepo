package com.github.klboke.kkrepo.server.pypi;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.github.klboke.kkrepo.server.runtime.RepositoryResponse;
import com.github.klboke.kkrepo.protocol.pypi.PypiExceptions;
import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.persistence.jdbc.api.AssetDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.ComponentDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.RepositoryIndexRebuildDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.StagingDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.AssetBlobRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.AssetRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.RepositoryRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.StagingItemRecord;
import com.github.klboke.kkrepo.server.cache.AssetMetadataCache;
import com.github.klboke.kkrepo.server.runtime.BlobStorageRegistry;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import com.github.klboke.kkrepo.server.raw.RawHostedService;
import com.github.klboke.kkrepo.staging.StagingBlobSource;
import java.io.ByteArrayOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockPart;

class PypiStagingContentAdapterTest {
  private final RawHostedService hosted = mock(RawHostedService.class);
  private final PypiHostedService pypiHosted = mock(PypiHostedService.class);
  private final PypiStagingContentAdapter adapter =
      new PypiStagingContentAdapter(hosted, pypiHosted);
  private final RepositoryRuntime runtime = new RepositoryRuntime(
      1L, "pypi-hosted", RepositoryFormat.PYPI, RepositoryType.HOSTED, "pypi-hosted", true,
      1L, "ALLOW", null, null, true, null, null, null, null, null, List.of());
  private final String filename = "demo-1.0.0-py3-none-any.whl";
  private final String packagePath = "packages/demo/1.0.0/" + filename;

  @Test
  void derivesTheCanonicalPackagePathFromTheWheelMetadata() throws Exception {
    PypiHostedService service = new PypiHostedService(
        mock(AssetDao.class), mock(ComponentDao.class), mock(RepositoryIndexRebuildDao.class),
        mock(BlobStorageRegistry.class), mock(PypiAssetWriter.class), mock(PypiAssetReader.class),
        mock(AssetMetadataCache.class), 0);
    Path wheel = Files.createTempFile("pypi-staging-test-", ".whl");
    try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(wheel))) {
      zip.putNextEntry(new ZipEntry("demo-1.0.0.dist-info/METADATA"));
      zip.write("Metadata-Version: 2.1\nName: demo\nVersion: 1.0.0\n"
          .getBytes(java.nio.charset.StandardCharsets.UTF_8));
      zip.closeEntry();
    }
    try {
      PypiHostedService.UploadPlan plan = service.planUpload(wheel, filename, "application/zip");
      assertEquals(packagePath, plan.packagePath());
      assertEquals("demo", plan.name());
      assertEquals("1.0.0", plan.version());
    } finally {
      Files.deleteIfExists(wheel);
    }
  }

  @Test
  void stagesAMultipartUploadAndRejectsDetachedSignatures() throws Exception {
    when(pypiHosted.planUpload(any(), any(), any()))
        .thenReturn(new PypiHostedService.UploadPlan(
            packagePath, "demo", "1.0.0", "application/zip", filename));
    when(hosted.storeStagedBlobFile(
        eq(runtime), eq(packagePath), any(), eq("application/zip"), any(), any(), any()))
        .thenReturn(blob());
    MockHttpServletRequest request = multipartRequest();
    assertTrue(adapter.stageRequest(runtime, "", request, "alice", "127.0.0.1").isPresent());

    MockHttpServletRequest signed = multipartRequest();
    signed.addPart(new MockPart("gpg_signature", "demo.asc", new byte[] {1}));
    org.junit.jupiter.api.Assertions.assertThrows(
        PypiExceptions.BadRequestException.class,
        () -> adapter.stageRequest(runtime, "", signed, "alice", "127.0.0.1"));
  }

  @Test
  void preflightRejectsDeletesAndExistingPackages() {
    RepositoryRecord repository = new RepositoryRecord(
        1L, "pypi-hosted", RepositoryFormat.PYPI, RepositoryType.HOSTED, "pypi-hosted", true,
        1L, null, null, null, null, "ALLOW", true, Map.of());
    assertTrue(adapter.validateItem(repository, item("DELETE"), null).contains("deletions"));
    assertTrue(adapter.validateItem(repository, item("ADD"), mock(AssetRecord.class))
        .contains("already exists"));
  }

  @Test
  void acceptsPublicationOnlyAtTheRepositoryRoot() {
    assertTrue(adapter.supportsPublication(""));
    assertTrue(adapter.supportsPublication("/"));
    assertFalse(adapter.supportsPublication("packages/demo/1.0.0/" + filename));
  }

  @Test
  void rootIndexListsStagedProjectsAndKeepsTheLiveIndex() throws Exception {
    StagingDao dao = mock(StagingDao.class);
    when(dao.listItems(3L)).thenReturn(List.of(
        item("ADD"),
        staged("ADD", "1", "packages/other/2.0.0/other-2.0.0.tar.gz", "5".repeat(64)),
        staged("DELETE", "1", "packages/deleted/1.0.0/deleted-1.0.0.tar.gz", null),
        staged("ADD", "2", "packages/elsewhere/1.0.0/elsewhere-1.0.0.tar.gz", null),
        staged("ADD", "1", "not-packages/demo/1.0.0/x.whl", null)));
    byte[] live = "<html><body><a href=\"demo/\">demo</a></body></html>"
        .getBytes(java.nio.charset.StandardCharsets.UTF_8);
    when(pypiHosted.getRootIndex(any(), eq(false))).thenReturn(
        RepositoryResponse.ok(new java.io.ByteArrayInputStream(live), live.length, "text/html", null, null));
    PypiStagingContentAdapter stagedAdapter =
        new PypiStagingContentAdapter(hosted, pypiHosted, dao);

    String body = new String(stagedAdapter.generatedMetadata(runtime, 3L, "simple/", false)
        .orElseThrow().body().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);

    // The live index stays, the already advertised project is not duplicated, and only this
    // repository's staged ADD items add entries.
    assertTrue(body.contains("<a href=\"demo/\">demo</a>"));
    assertEquals(1, body.split(">demo<", -1).length - 1);
    assertTrue(body.contains(">other<"));
    assertFalse(body.contains("deleted"));
    assertFalse(body.contains("elsewhere"));
  }

  @Test
  void projectIndexListsStagedFilesWithTheirChecksums() throws Exception {
    StagingDao dao = mock(StagingDao.class);
    when(dao.listItems(3L)).thenReturn(List.of(item("ADD")));
    when(pypiHosted.getIndex(any(), eq("demo"), eq(false)))
        .thenThrow(new PypiExceptions.PypiNotFoundException("absent"));
    PypiStagingContentAdapter stagedAdapter =
        new PypiStagingContentAdapter(hosted, pypiHosted, dao);

    String body = new String(stagedAdapter.generatedMetadata(runtime, 3L, "simple/demo/", false)
        .orElseThrow().body().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);

    assertTrue(body.contains("<!DOCTYPE html>"));
    assertTrue(body.contains("../../packages/demo/1.0.0/" + filename + "#sha256=" + "2".repeat(64)));
  }

  @Test
  void stagedIndexesStayEmptyWhenNothingQualifies() {
    StagingDao dao = mock(StagingDao.class);
    when(dao.listItems(3L)).thenReturn(List.of());
    PypiStagingContentAdapter stagedAdapter =
        new PypiStagingContentAdapter(hosted, pypiHosted, dao);

    assertTrue(stagedAdapter.generatedMetadata(runtime, 3L, "simple/", false).isEmpty());
    assertTrue(stagedAdapter.generatedMetadata(runtime, 3L, "simple/demo", false).isEmpty());
    // Anything outside the simple index is not generated metadata.
    assertTrue(stagedAdapter.generatedMetadata(runtime, 3L, "packages/demo/1.0.0/x.whl", false)
        .isEmpty());
    // Without a staging DAO the adapter serves nothing.
    assertTrue(adapter.generatedMetadata(runtime, 3L, "simple/", false).isEmpty());
  }

  @Test
  void headRequestsForStagedIndexesCarryNoBody() throws Exception {
    StagingDao dao = mock(StagingDao.class);
    when(dao.listItems(3L)).thenReturn(List.of(item("ADD")));
    when(pypiHosted.getIndex(any(), eq("demo"), eq(false)))
        .thenThrow(new PypiExceptions.PypiNotFoundException("absent"));
    PypiStagingContentAdapter stagedAdapter =
        new PypiStagingContentAdapter(hosted, pypiHosted, dao);

    var response = stagedAdapter.generatedMetadata(runtime, 3L, "simple/demo", true).orElseThrow();

    assertEquals(null, response.body());
    assertEquals(200, response.status());
  }

  @Test
  void promoteReplaysTheUploadAndRemovesTheMaterializedFile() throws Exception {
    StagingBlobSource source = mock(StagingBlobSource.class);
    Path materialized = Files.createTempFile("pypi-staging-promote-", ".upload");
    when(source.materialize(any())).thenReturn(materialized);
    when(pypiHosted.uploadAsset(any(), any(), any(), any())).thenReturn(null);

    assertEquals(Optional.of("published"), adapter.promote(
        runtime, item("ADD"), source, "alice", "127.0.0.1"));
    assertFalse(Files.exists(materialized));
    org.mockito.Mockito.verify(pypiHosted).uploadAsset(
        eq(runtime), any(org.springframework.web.multipart.MultipartFile.class),
        eq("alice"), eq("127.0.0.1"));
  }

  @Test
  void promoteReportsAnUnreadableStagedBlob() throws Exception {
    StagingBlobSource source = mock(StagingBlobSource.class);
    Path materialized = Files.createTempFile("pypi-staging-promote-", ".upload");
    when(source.materialize(any())).thenReturn(materialized);
    when(pypiHosted.uploadAsset(any(), any(), any(), any()))
        .thenThrow(new java.io.IOException("disk full"));

    org.junit.jupiter.api.Assertions.assertThrows(PypiExceptions.BadRequestException.class,
        () -> adapter.promote(runtime, item("ADD"), source, "alice", "127.0.0.1"));
    assertFalse(Files.exists(materialized));
  }

  @Test
  void supportsOnlyPypiAndNormalizesPaths() {
    assertTrue(adapter.supports(RepositoryFormat.PYPI));
    assertFalse(adapter.supports(RepositoryFormat.R));
    assertTrue(adapter.normalizePath(null).isEmpty());
    assertTrue(adapter.normalizePath("/").isEmpty());
    assertEquals(packagePath, adapter.normalizePath("/" + packagePath).orElseThrow());
    assertTrue(adapter.supportsPublication(null));
  }

  @Test
  void plainStreamStagingIsRejected() {
    org.junit.jupiter.api.Assertions.assertThrows(PypiExceptions.BadRequestException.class,
        () -> adapter.stage(runtime, "", new java.io.ByteArrayInputStream(new byte[] {1}),
            "application/zip", "alice", "ip"));
  }

  @Test
  void stageRequestRejectsMalformedMultipartPayloads() throws Exception {
    when(pypiHosted.planUpload(any(), any(), any())).thenReturn(
        new PypiHostedService.UploadPlan(
            packagePath, "demo", "1.0.0", "application/zip", filename));
    when(hosted.storeStagedBlobFile(any(), any(), any(), any(), any(), any(), any()))
        .thenReturn(blob());

    MockHttpServletRequest notMultipart = new MockHttpServletRequest();
    assertTrue(adapter.stageRequest(runtime, "", notMultipart, "alice", "ip").isEmpty());

    MockHttpServletRequest json = new MockHttpServletRequest();
    json.setContentType("application/json");
    assertTrue(adapter.stageRequest(runtime, "", json, "alice", "ip").isEmpty());

    MockHttpServletRequest missingContent = new MockHttpServletRequest();
    missingContent.setContentType("multipart/form-data");
    org.junit.jupiter.api.Assertions.assertThrows(PypiExceptions.BadRequestException.class,
        () -> adapter.stageRequest(runtime, "", missingContent, "alice", "ip"));

    MockHttpServletRequest blankFilename = new MockHttpServletRequest();
    blankFilename.setContentType("multipart/form-data");
    blankFilename.addPart(new MockPart("content", "", new byte[] {1}));
    org.junit.jupiter.api.Assertions.assertThrows(PypiExceptions.BadRequestException.class,
        () -> adapter.stageRequest(runtime, "", blankFilename, "alice", "ip"));

    MockHttpServletRequest emptyContent = new MockHttpServletRequest();
    emptyContent.setContentType("multipart/form-data");
    emptyContent.addPart(new MockPart("content", filename, new byte[0]));
    org.junit.jupiter.api.Assertions.assertThrows(PypiExceptions.BadRequestException.class,
        () -> adapter.stageRequest(runtime, "", emptyContent, "alice", "ip"));

    MockHttpServletRequest emptySignature = multipartRequest();
    emptySignature.addPart(new MockPart("gpg_signature", "demo.asc", new byte[0]));
    assertTrue(adapter.stageRequest(runtime, "", emptySignature, "alice", "ip").isPresent());

    jakarta.servlet.http.HttpServletRequest unreadable =
        mock(jakarta.servlet.http.HttpServletRequest.class);
    when(unreadable.getContentType()).thenReturn("multipart/form-data");
    when(unreadable.getPart(any())).thenThrow(new jakarta.servlet.ServletException("boom"));
    org.junit.jupiter.api.Assertions.assertThrows(PypiExceptions.BadRequestException.class,
        () -> adapter.stageRequest(runtime, "", unreadable, "alice", "ip"));

    MockHttpServletRequest unsupportedPath = multipartRequest();
    assertTrue(adapter.stageRequest(
        runtime, "packages/demo/1.0.0/" + filename, unsupportedPath, "alice", "ip").isEmpty());

    jakarta.servlet.http.HttpServletRequest nullFilename =
        mock(jakarta.servlet.http.HttpServletRequest.class);
    when(nullFilename.getContentType()).thenReturn("multipart/form-data");
    jakarta.servlet.http.Part unnamed = mock(jakarta.servlet.http.Part.class);
    when(nullFilename.getPart("content")).thenReturn(unnamed);
    when(unnamed.getSize()).thenReturn(1L);
    when(unnamed.getSubmittedFileName()).thenReturn(null);
    org.junit.jupiter.api.Assertions.assertThrows(PypiExceptions.BadRequestException.class,
        () -> adapter.stageRequest(runtime, "", nullFilename, "alice", "ip"));
  }

  @Test
  void stageRequestReportsUnreadableContent() throws Exception {
    jakarta.servlet.http.HttpServletRequest request =
        mock(jakarta.servlet.http.HttpServletRequest.class);
    when(request.getContentType()).thenReturn("multipart/form-data");
    jakarta.servlet.http.Part content = mock(jakarta.servlet.http.Part.class);
    when(request.getPart("content")).thenReturn(content);
    when(content.getSize()).thenReturn(1L);
    when(content.getSubmittedFileName()).thenReturn(filename);
    when(content.getInputStream()).thenThrow(new java.io.IOException("boom"));

    org.junit.jupiter.api.Assertions.assertThrows(PypiExceptions.BadRequestException.class,
        () -> adapter.stageRequest(runtime, "", request, "alice", "ip"));
  }

  @Test
  void rootIndexAcceptsPlainSimplePathAndSkipsIncompleteItems() throws Exception {
    StagingDao dao = mock(StagingDao.class);
    when(dao.listItems(3L)).thenReturn(List.of(
        staged(RepositoryFormat.R, "ADD", "1", "packages/foreign/1.0.0/foreign-1.0.0.tar.gz", null),
        staged("ADD", "1", "packages/short", null),
        staged("ADD", "1", "packages/demo/1.0.0/" + filename, "2".repeat(64))));
    when(pypiHosted.getRootIndex(any(), eq(false))).thenReturn(
        RepositoryResponse.noBody(200), RepositoryResponse.noBody(404));
    PypiStagingContentAdapter stagedAdapter =
        new PypiStagingContentAdapter(hosted, pypiHosted, dao);

    String body = new String(stagedAdapter.generatedMetadata(runtime, 3L, "/simple/", false)
        .orElseThrow().body().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
    assertTrue(body.contains("<!DOCTYPE html>"));
    assertTrue(body.contains(">demo<"));
    assertFalse(body.contains("foreign"));

    assertTrue(stagedAdapter.generatedMetadata(runtime, 3L, "simple", false).isPresent());
    assertTrue(stagedAdapter.generatedMetadata(runtime, 3L, null, false).isEmpty());
    assertTrue(stagedAdapter.generatedMetadata(runtime, 3L, "simple//", false).isEmpty());
  }

  @Test
  void projectIndexSkipsOtherProjectsDuplicatesAndNullChecksums() throws Exception {
    StagingDao dao = mock(StagingDao.class);
    when(dao.listItems(3L)).thenReturn(List.of(
        staged("ADD", "1", "packages/demo/1.0.0/" + filename, null),
        staged("ADD", "1", "packages/demo/1.0.0/duplicate.whl", "4".repeat(64)),
        staged("ADD", "1", "packages/other/1.0.0/other-1.0.0.tar.gz", null)));
    byte[] live = ("<html><body><a href=\"demo/\">demo</a>"
        + "<a>duplicate.whl</a></body></html>")
        .getBytes(java.nio.charset.StandardCharsets.UTF_8);
    when(pypiHosted.getIndex(any(), eq("demo"), eq(false))).thenReturn(
        RepositoryResponse.ok(new java.io.ByteArrayInputStream(live), live.length, "text/html", null, null));
    PypiStagingContentAdapter stagedAdapter =
        new PypiStagingContentAdapter(hosted, pypiHosted, dao);

    String body = new String(stagedAdapter.generatedMetadata(runtime, 3L, "simple/demo/", false)
        .orElseThrow().body().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);

    assertTrue(body.contains("../../packages/demo/1.0.0/" + filename + "#sha256="));
    assertEquals(1, body.split("duplicate\\.whl", -1).length - 1);
    assertFalse(body.contains("other-1.0.0.tar.gz"));
  }

  @Test
  void preflightAcceptsNewAdds() {
    RepositoryRecord repository = new RepositoryRecord(
        1L, "pypi-hosted", RepositoryFormat.PYPI, RepositoryType.HOSTED, "pypi-hosted", true,
        1L, null, null, null, null, "ALLOW", true, Map.of());
    assertEquals(null, adapter.validateItem(repository, item("ADD"), null));
    assertEquals(null, adapter.validateItem(repository, null, null));
  }

  @Test
  void stagingDeletionsAreRejected() {
    org.junit.jupiter.api.Assertions.assertThrows(
        com.github.klboke.kkrepo.server.runtime.RepositoryExceptions.MethodNotAllowed.class,
        () -> adapter.delete(runtime, packagePath));
  }

  @Test
  void promotionExposesTheMaterializedFileAsAMultipartFile() throws Exception {
    StagingBlobSource source = mock(StagingBlobSource.class);
    Path materialized = Files.createTempFile("pypi-staging-promote-", ".upload");
    Files.writeString(materialized, "wheel");
    Path empty = Files.createTempFile("pypi-staging-empty-", ".upload");
    when(source.materialize(any())).thenReturn(materialized, empty);
    Path copied = Files.createTempFile("pypi-staging-copy-", ".upload");
    when(pypiHosted.uploadAsset(any(), any(), any(), any())).thenAnswer(invocation -> {
      org.springframework.web.multipart.MultipartFile file = invocation.getArgument(1);
      if (file.getSize() == 0) {
        assertTrue(file.isEmpty());
        return null;
      }
      assertEquals("asset", file.getName());
      assertEquals(filename, file.getOriginalFilename());
      assertEquals("application/zip", file.getContentType());
      assertFalse(file.isEmpty());
      assertEquals(5L, file.getSize());
      assertEquals("wheel", new String(
          file.getBytes(), java.nio.charset.StandardCharsets.UTF_8));
      try (var input = file.getInputStream()) {
        assertEquals('w', input.read());
      }
      file.transferTo(copied.toFile());
      return null;
    });

    try {
      assertEquals(Optional.of("published"), adapter.promote(
          runtime, item("ADD"), source, "alice", "127.0.0.1"));
      assertEquals(Optional.of("published"), adapter.promote(
          runtime, item("ADD"), source, "alice", "127.0.0.1"));
      assertEquals("wheel", Files.readString(copied));
    } finally {
      Files.deleteIfExists(copied);
    }
  }

  @Test
  void stagedMultipartFileReportsMissingFiles() throws Exception {
    StagingBlobSource source = mock(StagingBlobSource.class);
    Path materialized = Files.createTempFile("pypi-staging-promote-", ".upload");
    when(source.materialize(any())).thenReturn(materialized);
    when(pypiHosted.uploadAsset(any(), any(), any(), any()))
        .thenThrow(new java.io.IOException("disk full"));

    org.junit.jupiter.api.Assertions.assertThrows(PypiExceptions.BadRequestException.class,
        () -> adapter.promote(runtime, item("ADD"), source, "alice", "127.0.0.1"));

    var file = org.mockito.ArgumentCaptor.forClass(
        org.springframework.web.multipart.MultipartFile.class);
    org.mockito.Mockito.verify(pypiHosted).uploadAsset(
        eq(runtime), file.capture(), eq("alice"), eq("127.0.0.1"));
    assertTrue(file.getValue().isEmpty());
    assertEquals(0L, file.getValue().getSize());
    org.junit.jupiter.api.Assertions.assertThrows(java.io.IOException.class,
        () -> file.getValue().getBytes());
    org.junit.jupiter.api.Assertions.assertThrows(java.io.IOException.class,
        () -> file.getValue().getInputStream());
    Path destination = Files.createTempFile("pypi-staging-destination-", ".upload");
    try {
      org.junit.jupiter.api.Assertions.assertThrows(java.io.IOException.class,
          () -> file.getValue().transferTo(destination.toFile()));
    } finally {
      Files.deleteIfExists(destination);
    }
  }

  private StagingItemRecord staged(String action, String repositoryId, String path, String sha256) {
    Instant now = Instant.now();
    return new StagingItemRecord(
        1L, 3L, Long.parseLong(repositoryId), RepositoryFormat.PYPI, path, new byte[32],
        action, "STAGED", 1L, 1L, "application/zip", 3L, sha256, "3".repeat(32),
        "1".repeat(40), null, null, null, Map.of(), now, now);
  }

  private StagingItemRecord staged(
      RepositoryFormat format, String action, String repositoryId, String path, String sha256) {
    Instant now = Instant.now();
    return new StagingItemRecord(
        1L, 3L, Long.parseLong(repositoryId), format, path, new byte[32],
        action, "STAGED", 1L, 1L, "application/zip", 3L, sha256, "3".repeat(32),
        "1".repeat(40), null, null, null, Map.of(), now, now);
  }

  private MockHttpServletRequest multipartRequest() {
    MockHttpServletRequest request = new MockHttpServletRequest();
    request.setContentType("multipart/form-data; boundary=----test");
    MockPart content = new MockPart(
        "content", filename, new byte[] {1, 2, 3}, org.springframework.http.MediaType.APPLICATION_OCTET_STREAM);
    request.addPart(content);
    return request;
  }

  private StagingItemRecord item(String action) {
    return new StagingItemRecord(
        1L, 1L, 1L, RepositoryFormat.PYPI, packagePath, new byte[32], action, "STAGED",
        1L, 1L, "application/zip", 3L, "2".repeat(64), "3".repeat(32), "1".repeat(40),
        null, null, null, Map.of(), Instant.now(), Instant.now());
  }

  private static AssetBlobRecord blob() {
    Instant now = Instant.now();
    return new AssetBlobRecord(
        1L, 1L, "blob", new byte[32], "objects/blob", new byte[32], "1".repeat(40),
        "2".repeat(64), "3".repeat(32), 3L, "application/zip", "alice", "127.0.0.1",
        now, now, Map.of());
  }

  @Test
  void sourceDistributionsAreIdentifiedByTheirPkgInfoOrFilename() throws Exception {
    PypiHostedService service = new PypiHostedService(
        mock(AssetDao.class), mock(ComponentDao.class), mock(RepositoryIndexRebuildDao.class),
        mock(BlobStorageRegistry.class), mock(PypiAssetWriter.class), mock(PypiAssetReader.class),
        mock(AssetMetadataCache.class), 0);
    Path sdist = Files.createTempFile("pypi-sdist-", ".tar.gz");
    Path empty = Files.createTempFile("pypi-empty-", ".tar.gz");
    Path emptyZip = Files.createTempFile("pypi-empty-", ".zip");
    try {
      tarGz(sdist, Map.of("Demo_Pkg-2.0/PKG-INFO",
          "Metadata-Version: 2.1\nName: Demo_Pkg\nVersion: 2.0\n"));
      tarGz(empty, Map.of("demo-1.0/setup.py", "setup()"));
      try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(emptyZip))) {
        zip.putNextEntry(new ZipEntry("demo/"));
        zip.closeEntry();
      }

      assertEquals("packages/demo-pkg/2.0/Demo_Pkg-2.0.tar.gz",
          service.planUpload(sdist, "Demo_Pkg-2.0.tar.gz", "application/gzip").packagePath());
      assertEquals("packages/demo/1.0/demo-1.0.tar.gz",
          service.planUpload(empty, "demo-1.0.tar.gz", "application/gzip").packagePath());
      assertEquals("packages/demo/1.0/demo-1.0.zip",
          service.planUpload(emptyZip, "demo-1.0.zip", "application/zip").packagePath());
      org.junit.jupiter.api.Assertions.assertThrows(PypiExceptions.BadRequestException.class,
          () -> service.planUpload(empty, "README.txt", "text/plain"));
    } finally {
      Files.deleteIfExists(sdist);
      Files.deleteIfExists(empty);
      Files.deleteIfExists(emptyZip);
    }
  }

  private static void tarGz(Path file, Map<String, String> entries) throws Exception {
    try (var tar = new org.apache.commons.compress.archivers.tar.TarArchiveOutputStream(
        new java.util.zip.GZIPOutputStream(Files.newOutputStream(file)))) {
      var directory = new org.apache.commons.compress.archivers.tar.TarArchiveEntry("demo/");
      tar.putArchiveEntry(directory);
      tar.closeArchiveEntry();
      for (Map.Entry<String, String> entry : entries.entrySet()) {
        byte[] body = entry.getValue().getBytes(java.nio.charset.StandardCharsets.UTF_8);
        var header = new org.apache.commons.compress.archivers.tar.TarArchiveEntry(entry.getKey());
        header.setSize(body.length);
        tar.putArchiveEntry(header);
        tar.write(body);
        tar.closeArchiveEntry();
      }
    }
  }
}
