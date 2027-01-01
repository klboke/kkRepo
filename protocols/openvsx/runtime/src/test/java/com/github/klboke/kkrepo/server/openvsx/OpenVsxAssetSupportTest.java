package com.github.klboke.kkrepo.server.openvsx;

import static com.github.klboke.kkrepo.server.openvsx.OpenVsxTestFixtures.hosted;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.persistence.jdbc.api.AssetDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.AssetRecord;
import com.github.klboke.kkrepo.protocol.openvsx.OpenVsxProtocol;
import com.github.klboke.kkrepo.server.runtime.RepositoryExceptions;
import com.github.klboke.kkrepo.server.runtime.RepositoryResponse;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import com.github.klboke.kkrepo.server.raw.RawHostedService;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.junit.jupiter.api.Test;

class OpenVsxAssetSupportTest {
  private static final String VSIX_PATH = "acme/demo/1.0.0/acme.demo-1.0.0.vsix";

  private final AssetDao assets = mock(AssetDao.class);
  private final RawHostedService hosted = mock(RawHostedService.class);
  private final ObjectMapper objectMapper = new ObjectMapper();
  private final OpenVsxAssetSupport support =
      new OpenVsxAssetSupport(assets, hosted, objectMapper);
  private final RepositoryRuntime runtime = hosted(1L, "demo");

  @Test
  void storeHostedPublishesTheComponentAndBlobAttributes() throws Exception {
    OpenVsxVsixInspector.Inspected inspected = new OpenVsxVsixInspector.Inspected(
        "acme", "demo", "1.0.0", null, false, "acme.demo-1.0.0.vsix", "Demo", "desc", Map.of());
    Path file = Files.createTempFile("openvsx-test", ".vsix");
    try {
      when(hosted.putInternalWithComponentFileAtBrowsePathIfAbsent(
          eq(runtime), eq(VSIX_PATH), eq(file), eq(OpenVsxProtocol.VSIX_MEDIA_TYPE), any(),
          eq("alice"), eq("127.0.0.1"), any(), eq(VSIX_PATH))).thenReturn(true);

      boolean created = support.storeHosted(
          runtime, inspected, file, VSIX_PATH, "sha1", "sha256", 12L, "alice", "127.0.0.1");

      assertTrue(created);
      @SuppressWarnings("unchecked")
      org.mockito.ArgumentCaptor<Map<String, ?>> attributes =
          org.mockito.ArgumentCaptor.forClass(Map.class);
      verify(hosted).putInternalWithComponentFileAtBrowsePathIfAbsent(
          eq(runtime), eq(VSIX_PATH), eq(file), eq(OpenVsxProtocol.VSIX_MEDIA_TYPE),
          attributes.capture(), eq("alice"), eq("127.0.0.1"), any(), eq(VSIX_PATH));
      assertEquals("sha1", attributes.getValue().get("openvsxSha1"));
      assertEquals("sha256", attributes.getValue().get("openvsxSha256"));
      assertEquals(12L, attributes.getValue().get("openvsxSize"));
    } finally {
      Files.deleteIfExists(file);
    }
  }

  @Test
  void serveFindAndDeleteDelegateToTheStorageLayer() {
    RepositoryResponse expected = RepositoryResponse.noBody(200);
    when(hosted.getInternal(runtime, "some/path", true)).thenReturn(expected);
    when(assets.findAssetByPath(1L, "some/path")).thenReturn(Optional.of(asset("some/path")));

    assertSame(expected, support.serve(runtime, "some/path", true));
    assertTrue(support.find(runtime, "some/path").isPresent());

    support.delete(runtime, "some/path");
    verify(hosted).deleteInternal(runtime, "some/path");
  }

  @Test
  void archiveMembersAreServedWithTheirContentType() throws Exception {
    byte[] archive = archive();
    stubArchive(archive);

    assertEquals("application/json",
        support.extract(runtime, VSIX_PATH, "extension/package.json", false).contentType());
    assertEquals("text/markdown",
        support.extract(runtime, VSIX_PATH, "extension/README.md", false).contentType());
    assertEquals("text/markdown",
        support.extract(runtime, VSIX_PATH, "extension/NOTES.txt", false).contentType());
    assertEquals("text/html",
        support.extract(runtime, VSIX_PATH, "extension/sub/page.html", false).contentType());
    assertEquals("image/png",
        support.extract(runtime, VSIX_PATH, "extension/images/icon.png", false).contentType());
    assertEquals("image/jpeg",
        support.extract(runtime, VSIX_PATH, "extension/photo.jpg", false).contentType());
    assertEquals("image/svg+xml",
        support.extract(runtime, VSIX_PATH, "extension/logo.svg", false).contentType());
    assertEquals("text/xml",
        support.extract(runtime, VSIX_PATH, "extension.vsixmanifest", false).contentType());
    assertEquals(OpenVsxProtocol.VSIX_MEDIA_TYPE,
        support.extract(runtime, VSIX_PATH, "extension/other.vsix", false).contentType());
    assertEquals("application/octet-stream",
        support.extract(runtime, VSIX_PATH, "extension/blob.bin", false).contentType());

    RepositoryResponse member =
        support.extract(runtime, VSIX_PATH, "extension/README.md", false);
    assertEquals("readme", new String(member.body().readAllBytes(), StandardCharsets.UTF_8));
    assertNotNull(member.etag());
  }

  @Test
  void headRequestsForMembersCarryTheLengthWithoutABody() throws Exception {
    stubArchive(archive());

    RepositoryResponse head =
        support.extract(runtime, VSIX_PATH, "extension/README.md", true);

    assertFalse(head.hasBody());
    assertEquals(6, head.contentLength());
    assertEquals("text/markdown", head.contentType());
    assertNotNull(head.etag());
  }

  @Test
  void directoriesAreListedAsJsonChildren() throws Exception {
    stubArchive(archive());

    assertEquals(List.of("extension", "extension.vsixmanifest"),
        readList(support.extract(runtime, VSIX_PATH, "", false)));
    assertEquals(List.of("extension/package.json", "extension/README.md", "extension/NOTES.txt",
            "extension/images", "extension/sub", "extension/photo.jpg", "extension/logo.svg",
            "extension/other.vsix", "extension/blob.bin"),
        readList(support.extract(runtime, VSIX_PATH, "extension", false)));
    assertEquals(9, readList(support.extract(runtime, VSIX_PATH, "extension/", false)).size());

    RepositoryResponse head = support.extract(runtime, VSIX_PATH, "extension", true);
    assertFalse(head.hasBody());
    assertEquals("application/json", head.contentType());
  }

  @Test
  void missingMembersAndArchivesAreNotFound() throws Exception {
    stubArchive(archive());
    assertThrows(RepositoryExceptions.NotFoundException.class,
        () -> support.extract(runtime, VSIX_PATH, "extension/missing.txt", false));

    when(assets.findAssetByPath(1L, "absent.vsix")).thenReturn(Optional.empty());
    assertThrows(RepositoryExceptions.NotFoundException.class,
        () -> support.extract(runtime, "absent.vsix", "extension/README.md", false));
    assertThrows(RepositoryExceptions.NotFoundException.class,
        () -> support.extract(runtime, "absent.vsix", "extension", false));
  }

  @Test
  void nullBodiesAndUnreadableArchivesAreRejected() throws Exception {
    when(assets.findAssetByPath(1L, VSIX_PATH)).thenReturn(Optional.of(asset(VSIX_PATH)));
    when(hosted.getInternal(runtime, VSIX_PATH, false)).thenReturn(RepositoryResponse.noBody(200));
    assertThrows(RepositoryExceptions.NotFoundException.class,
        () -> support.extract(runtime, VSIX_PATH, "extension/README.md", false));
    assertThrows(RepositoryExceptions.NotFoundException.class,
        () -> support.extract(runtime, VSIX_PATH, "", false));

    InputStream unreadable = new InputStream() {
      @Override
      public int read() throws IOException {
        throw new IOException("broken archive");
      }
    };
    when(hosted.getInternal(runtime, VSIX_PATH, false)).thenReturn(
        RepositoryResponse.ok(unreadable, 1, "application/octet-stream", null, null));
    assertThrows(RepositoryExceptions.BadRequestException.class,
        () -> support.extract(runtime, VSIX_PATH, "extension/README.md", false));
    assertThrows(RepositoryExceptions.BadRequestException.class,
        () -> support.extract(runtime, VSIX_PATH, "", false));
  }

  private void stubArchive(byte[] archive) {
    when(assets.findAssetByPath(1L, VSIX_PATH)).thenReturn(Optional.of(asset(VSIX_PATH)));
    when(hosted.getInternal(eq(runtime), eq(VSIX_PATH), eq(false)))
        .thenAnswer(invocation -> RepositoryResponse.ok(new ByteArrayInputStream(archive),
            archive.length, "application/octet-stream", null, null));
  }

  private static List<?> readList(RepositoryResponse response) throws IOException {
    return new ObjectMapper().readValue(response.body(), List.class);
  }

  private static AssetRecord asset(String path) {
    return new AssetRecord(1L, 1L, 1L, 1L, RepositoryFormat.OPENVSX, path, new byte[] {1},
        "demo.vsix", "file", "application/octet-stream", 10L, null, Instant.EPOCH, Map.of());
  }

  private static byte[] archive() throws IOException {
    Map<String, String> entries = new LinkedHashMap<>();
    entries.put("extension/package.json", "{}");
    entries.put("extension/README.md", "readme");
    entries.put("extension/NOTES.txt", "notes");
    entries.put("extension/images/icon.png", "png");
    entries.put("extension/sub/page.html", "<html></html>");
    entries.put("extension/photo.jpg", "jpg");
    entries.put("extension/logo.svg", "<svg/>");
    entries.put("extension/other.vsix", "vsix");
    entries.put("extension/blob.bin", "blob");
    entries.put("extension.vsixmanifest", "<PackageManifest/>");
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    try (ZipOutputStream zip = new ZipOutputStream(out)) {
      for (Map.Entry<String, String> entry : entries.entrySet()) {
        zip.putNextEntry(new ZipEntry(entry.getKey()));
        zip.write(entry.getValue().getBytes(StandardCharsets.UTF_8));
        zip.closeEntry();
      }
    }
    return out.toByteArray();
  }

  @Test
  void archivesBeyondTheLimitsAreRefusedInsteadOfRead() throws Exception {
    stubArchive(OpenVsxTestFixtures.oversizedZip());
    assertRefused("VSIX payload is too large", "extension/package.json");
    assertRefused("VSIX payload is too large", "extension/");

    stubArchive(OpenVsxTestFixtures.crowdedZip(100_001));
    assertRefused("VSIX contains too many entries", "extension/missing");
    assertRefused("VSIX contains too many entries", "missing/");
    assertRefused("VSIX directory has too many entries", "extension/");

    ByteArrayOutputStream large = new ByteArrayOutputStream();
    try (ZipOutputStream zip = new ZipOutputStream(large)) {
      zip.putNextEntry(new ZipEntry("extension/large.bin"));
      byte[] block = new byte[1024 * 1024];
      for (int i = 0; i < 65; i++) zip.write(block);
    }
    stubArchive(large.toByteArray());
    assertRefused("VSIX member is too large", "extension/large.bin");
  }

  private void assertRefused(String message, String member) {
    assertEquals(message, assertThrows(RepositoryExceptions.BadRequestException.class,
        () -> support.extract(runtime, VSIX_PATH, member, false)).getMessage(), member);
  }
}
