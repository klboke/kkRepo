package com.github.klboke.kkrepo.server.yum;

import static com.github.klboke.kkrepo.server.yum.YumTestFixtures.rpmFixture;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.klboke.kkrepo.core.BlobObjectMetadata;
import com.github.klboke.kkrepo.core.BlobReference;
import com.github.klboke.kkrepo.core.BlobStorage;
import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.persistence.jdbc.api.AssetDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.PersistenceHashes;
import com.github.klboke.kkrepo.persistence.jdbc.api.RepositoryIndexRebuildDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.AssetBlobRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.AssetRecord;
import com.github.klboke.kkrepo.protocol.yum.RpmCoordinate;
import com.github.klboke.kkrepo.protocol.yum.RpmDependency;
import com.github.klboke.kkrepo.protocol.yum.RpmFile;
import com.github.klboke.kkrepo.protocol.yum.RpmMetadata;
import com.github.klboke.kkrepo.protocol.yum.RpmMetadataParser;
import com.github.klboke.kkrepo.server.runtime.BlobStorageRegistry;
import com.github.klboke.kkrepo.server.runtime.RepositoryExceptions;
import com.github.klboke.kkrepo.server.runtime.RepositoryResponse;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import com.github.klboke.kkrepo.server.raw.RawGroupService;
import com.github.klboke.kkrepo.server.raw.RawHostedService;
import com.github.klboke.kkrepo.server.raw.RawProxyService;
import com.github.klboke.kkrepo.server.support.dao.AssetDaoAdapter;
import com.github.klboke.kkrepo.server.support.dao.RepositoryIndexRebuildDaoAdapter;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.zip.GZIPInputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class YumServiceTest {
  @Test
  void repositoryInfoAndGeneratedMetadataKeepHeadBodyAndErrorSemantics() throws Exception {
    var service = new YumService(null, null, null, new FakeAssetDao(List.of()), null, null);
    var repo = group(hosted(11L));
    var info = service.get(repo, "", false);
    assertEquals("text/html", info.contentType());
    assertEquals(info.body().readAllBytes().length, service.get(repo, "", true).contentLength());
    var head = service.get(repo, "repodata/repomd.xml", true);
    assertTrue(head.contentLength() > 0);
    assertEquals(false, head.hasBody());
    assertThrows(RepositoryExceptions.NotFoundException.class,
        () -> service.get(repo, "repodata/missing-primary.xml.gz", false));
    assertThrows(RepositoryExceptions.MethodNotAllowed.class, () -> service.delete(repo, "demo.rpm"));
  }

  @Test
  void rejectsInvalidOrOversizedRpmCoordinatesBeforeWriting() {
    var raw = new RawHostedService(mock(AssetDao.class), mock(BlobStorageRegistry.class), null, null, null);
    var queue = new RecordingIndexRebuildDao();
    var service = new YumService(raw, null, null, null, null, queue);
    for (byte[] bytes : List.of(new byte[] {1}, YumTestFixtures.rpmFixture("x".repeat(513), "1", "noarch"),
        YumTestFixtures.rpmFixture("demo", "1".repeat(254), "noarch"))) {
      assertThrows(RepositoryExceptions.LayoutPolicyViolation.class, () -> service.put(hosted(11L),
          "demo.rpm", new ByteArrayInputStream(bytes), null, "alice", null));
    }
    assertTrue(queue.enqueues.isEmpty());
  }

  @Test
  void buildsRepomdForPrimaryFilelistsAndOtherMetadata() {
    YumService.MetadataFile primary = YumService.gzipMetadata(YumService.primaryXml(List.of(
        new YumService.RpmAsset("packages/demo-1.0-1.noarch.rpm",
            metadata("demo", "1.0", "1", "noarch"), "abc123", 1234,
            Instant.parse("2026-06-09T00:00:00Z")))));
    YumService.MetadataFile filelists = YumService.gzipMetadata(YumService.filelistsXml(List.of()));
    YumService.MetadataFile other = YumService.gzipMetadata(YumService.otherXml(List.of()));

    String repomd = YumService.repomdXml(List.of(
        new YumService.RepomdEntry("primary", "repodata/" + primary.fileName(), primary),
        new YumService.RepomdEntry("filelists", "repodata/" + filelists.fileName(), filelists),
        new YumService.RepomdEntry("other", "repodata/" + other.fileName(), other)));

    assertTrue(repomd.contains("<data type=\"primary\">"));
    assertTrue(repomd.contains("<data type=\"filelists\">"));
    assertTrue(repomd.contains("<data type=\"other\">"));
    assertTrue(repomd.contains("<open-checksum type=\"sha256\">"));
  }

  @Test
  void parsesRpmCoordinateFromFileName() {
    RpmCoordinate coordinate = YumService.rpmCoordinate("packages/demo-lib-1.2.3-4.x86_64.rpm");

    assertEquals("demo-lib", coordinate.name());
    assertEquals("1.2.3", coordinate.version());
    assertEquals("4", coordinate.release());
    assertEquals("x86_64", coordinate.arch());
  }

  @Test
  void primaryMetadataUsesParsedRpmCoordinate() {
    String primary = YumService.primaryXml(List.of(new YumService.RpmAsset(
        "packages/demo-lib-1.2.3-4.x86_64.rpm",
        metadata("demo-lib", "1.2.3", "4", "x86_64"), "abc123", 1234,
        Instant.parse("2026-06-09T00:00:00Z"))));

    assertTrue(primary.contains("<name>demo-lib</name>"));
    assertTrue(primary.contains("<arch>x86_64</arch>"));
    assertTrue(primary.contains("<version epoch=\"0\" ver=\"1.2.3\" rel=\"4\"/>"));
  }

  @Test
  void rpmPutUsesHeaderCoordinatesAndReturnsOkLikeNexus(@TempDir Path dir) throws Exception {
    RawHostedService hosted = mock(RawHostedService.class);
    RecordingIndexRebuildDao indexRebuildDao = new RecordingIndexRebuildDao();
    YumService service = new YumService(hosted, null, null, null, null, indexRebuildDao);
    RepositoryRuntime runtime = hosted(1L, 0, "STRICT");
    String path = "Packages/renamed-9.9-1.noarch.rpm";
    when(hosted.putWithComponent(eq(runtime), eq(path), any(InputStream.class),
        eq("application/x-rpm"), eq("tester"), eq("127.0.0.1"), any())).thenAnswer(call -> {
          InputStream body = call.getArgument(2);
          RawHostedService.ComponentMetadataReader reader = call.getArgument(6);
          var metadata = reader.read(Files.write(dir.resolve("upload"), body.readAllBytes()));
          var component = metadata.component();
          assertEquals(runtime.id(), component.repositoryId());
          assertEquals(RepositoryFormat.YUM, component.format());
          assertNull(component.namespace());
          assertEquals("demo", component.name());
          assertEquals("1.2.3-4", component.version());
          assertArrayEquals(PersistenceHashes.componentCoordinateHash(null, "demo", "1.2.3-4"),
              component.coordinateHash());
          assertEquals("7", metadata.blobAttributes().get("yum.rpm.epoch"));
          assertEquals("x86_64", metadata.blobAttributes().get("yum.rpm.arch"));
          return RepositoryResponse.created();
        });

    RepositoryResponse response = service.put(runtime, path,
        new ByteArrayInputStream(rpmFixture()), null, "tester", "127.0.0.1");

    assertEquals(200, response.status());
    assertEquals(List.of("1:" + RepositoryIndexRebuildDao.YUM_METADATA + ":d0:"),
        indexRebuildDao.enqueues);
  }

  @Test
  void proxySignsOnlyTheExactMetadataPathAndRequestsFullXmlForHead() throws Exception {
    RawProxyService proxy = mock(RawProxyService.class);
    YumService service = new YumService(null, proxy, null, null, null, null);
    var signing = mock(YumSigningService.class);
    service.setSigning(signing);
    RepositoryRuntime runtime = proxy(21L);
    String xml = "fedora/repodata/repomd.xml";
    var metadata = RepositoryResponse.noBody(200);
    String remote = runtime.proxyRemoteUrl() + xml;
    when(proxy.getPinnedAssetFromUrl(runtime, xml, remote, false)).thenReturn(metadata);
    assertEquals(200, service.get(runtime, xml, false).status());
    service.get(runtime, "Packages/example.rpm", false);
    service.get(runtime, "notrepodata/repomd.xml.asc", false);
    verifyNoInteractions(signing);

    var head = RepositoryResponse.noBody(200);
    when(signing.signature(eq(21L), eq(true), any())).thenAnswer(call -> {
      java.util.function.Supplier<RepositoryResponse> source = call.getArgument(2);
      assertEquals(metadata, source.get());
      return Optional.of(head);
    });
    assertEquals(head, service.get(runtime, xml + ".asc", true));
    verify(proxy, org.mockito.Mockito.times(2)).getPinnedAssetFromUrl(runtime, xml, remote, false);
    verify(proxy).get(runtime, "notrepodata/repomd.xml.asc", false);

    // Without a local key, continue serving the upstream signature unchanged.
    when(proxy.getPinnedAssetFromUrl(runtime, xml + ".asc", remote + ".asc", false))
        .thenReturn(RepositoryResponse.noBody(304));
    assertEquals(304, service.get(runtime, xml + ".asc", false).status());
  }

  @Test
  void nestedGroupsApplyTheProxyMembersMetadataAgeOnlyInsideRepodata() {
    var proxy = mock(RawProxyService.class);
    var groups = new RawGroupService(null, proxy);
    var service = new YumService(null, proxy, groups, null, null, null);
    var member = proxy(21L);
    var nested = runtime(20L, RepositoryType.GROUP, List.of(member));
    var root = group(nested);
    var expected = RepositoryResponse.noBody(200);
    for (String path : List.of("repodata/repomd.xml", "el/9/x86_64/repodata/abc-primary.xml.gz",
        "updates/repodata/repomd.xml.asc")) {
      when(proxy.getPinnedAssetFromUrl(member, path, member.proxyRemoteUrl() + path, true))
          .thenReturn(expected);
      assertEquals(expected, service.get(root, path, true));
    }
    for (String path : List.of("Packages/demo.rpm", "old-repodata/repomd.xml", "repodata-copy/index.xml")) {
      when(proxy.get(member, path, false)).thenReturn(expected);
      assertEquals(expected, service.get(root, path, false));
    }
  }

  @Test
  void proxyReadDelegatesToRawProxyForLazyBackfill() throws Exception {
    RawProxyService proxy = mock(RawProxyService.class);
    YumService service = new YumService(null, proxy, null, null, null, null);
    RepositoryRuntime runtime = proxy(21L);
    byte[] bytes = "rpm".getBytes(StandardCharsets.UTF_8);
    String path = "Packages/demo-1.0-1.noarch.rpm";
    when(proxy.get(eq(runtime), eq(path), eq(false)))
        .thenReturn(RepositoryResponse.ok(new ByteArrayInputStream(bytes), bytes.length,
            "application/x-rpm", "sha1", Instant.parse("2026-06-09T00:00:00Z")));

    RepositoryResponse response = service.get(runtime, path, false);

    assertEquals(200, response.status());
    assertEquals("application/x-rpm", response.contentType());
    assertEquals(bytes.length, response.contentLength());
    verify(proxy).get(eq(runtime), eq(path), eq(false));
  }

  @Test
  void rpmMetadataSurvivesBlobAttributeJsonRoundTrip() throws Exception {
    // Mirrors how blob attributes are persisted: numbers come back as Integer/Long and
    // booleans as Boolean after a Jackson Map<String,Object> round-trip, so fromAttributes
    // must normalize those types back to the original RpmMetadata.
    RpmMetadata original = new RpmMetadata(
        "demo", "1.2.3", "4", "7", "x86_64",
        "Demo package", "Demo package description", "https://example.invalid/demo",
        "MIT", "Example", "Development/Tools", "builder", "demo-1.2.3-4.src.rpm", "packager",
        1710000000L, 4096L, 1024L, 1376L, 9216L,
        List.of(new RpmDependency("demo", "EQ", "7", "1.2.3", "4", false)),
        List.of(new RpmDependency("/bin/sh", "", "", "", "", true)),
        List.of(new RpmDependency("old-demo", "LT", "1", "1.0", "1", false)),
        List.of(new RpmDependency("older-demo", "LT", "1", "0.9", "1", false)),
        List.of(new RpmFile("/usr/bin/demo", "", "digest-bin"),
            new RpmFile("/etc/demo", "dir", "")));

    ObjectMapper mapper = new ObjectMapper();
    String json = mapper.writeValueAsString(original.toAttributes());
    Map<String, Object> roundTripped = mapper.readValue(json, new TypeReference<Map<String, Object>>() {});
    RpmMetadata restored = RpmMetadata.fromAttributes(roundTripped);

    assertEquals(original, restored);
    assertEquals(1710000000L, restored.buildTime());
    assertEquals(1376L, restored.headerStart());
    assertEquals(9216L, restored.headerEnd());
    assertTrue(restored.requires().getFirst().pre());
  }

  @Test
  void stopsAtTheMainHeaderAfterSignaturePadding(@TempDir Path dir) throws Exception {
    byte[] fixture = rpmFixture();
    // Replace the empty signature with one data byte and seven bytes of alignment padding.
    int prefix = 96 + 16;
    byte[] rpm = ByteBuffer.allocate(fixture.length + 8 + 3)
        .put(fixture, 0, prefix - 4).putInt(1).putLong(0)
        .put(fixture, prefix, fixture.length - prefix).put(new byte[] {7, 8, 9}).array();
    var input = new ByteArrayInputStream(rpm);
    RpmMetadata parsed = RpmMetadataParser.parse(input);

    assertArrayEquals(new byte[] {7, 8, 9}, input.readAllBytes());
    assertThrows(IllegalArgumentException.class,
        () -> RpmMetadataParser.parse(Arrays.copyOf(rpm, prefix + 1)));
    assertEquals(prefix + 8, parsed.headerStart());
    assertEquals(rpm.length - 3, parsed.headerEnd());
    assertEquals(new RpmMetadataParser.HeaderRange(parsed.headerStart(), parsed.headerEnd()),
        RpmMetadataParser.headerRange(rpm));
    assertEquals(parsed, RpmMetadataParser.parse(Files.write(dir.resolve("padded.rpm"), rpm)));
    assertEquals(RpmMetadataParser.parse(fixture).files(), parsed.files());
  }

  @Test
  void rejectsTruncatedAndOversizedRpmHeaders() {
    byte[] rpm = rpmFixture();
    for (int length : List.of(95, 110, 112, 127, rpm.length - 1)) {
      assertThrows(IllegalArgumentException.class,
          () -> RpmMetadataParser.parse(Arrays.copyOf(rpm, length)));
    }
    int main = (int) RpmMetadataParser.headerRange(rpm).start();
    ByteBuffer.wrap(rpm).putInt(main + 8, Integer.MAX_VALUE);
    assertThrows(IllegalArgumentException.class, () -> RpmMetadataParser.parse(rpm));
  }

  @Test
  void parsesRpmHeaderMetadataAndWritesDependencyAndFilelistsXml() {
    RpmMetadata metadata = RpmMetadataParser.parse(rpmFixture());

    assertEquals("demo", metadata.name());
    assertEquals("1.2.3", metadata.version());
    assertEquals("4", metadata.release());
    assertEquals("7", metadata.epoch());
    assertEquals("x86_64", metadata.arch());
    assertEquals(2048, metadata.archiveSize());
    assertEquals(1, metadata.provides().size());
    assertEquals("demo", metadata.provides().getFirst().name());
    assertEquals(2, metadata.requires().size());
    assertEquals("/bin/sh", metadata.requires().getFirst().name());
    assertTrue(metadata.requires().get(1).pre());
    assertTrue(metadata.headerStart() > 0);
    assertTrue(metadata.headerEnd() > metadata.headerStart());

    YumService.RpmAsset rpm = new YumService.RpmAsset("packages/demo-1.2.3-4.x86_64.rpm",
        metadata, "abc123", 1234, Instant.parse("2026-06-09T00:00:00Z"));
    String primary = YumService.primaryXml(List.of(rpm));
    String filelists = YumService.filelistsXml(List.of(rpm));

    assertTrue(primary.contains("<rpm:header-range start=\"" + metadata.headerStart()));
    assertTrue(primary.contains("<rpm:provides>"));
    assertTrue(primary.contains("<rpm:requires>"));
    assertTrue(primary.contains("<rpm:entry name=\"/bin/sh\"/>"));
    assertTrue(primary.contains(
        "<rpm:entry name=\"pre-required\" flags=\"EQ\" epoch=\"1\" ver=\"2.0\" rel=\"3\" pre=\"1\"/>"));
    assertTrue(primary.contains("<file>/usr/bin/demo</file>"));
    assertTrue(filelists.contains("<file>/usr/bin/demo</file>"));
    assertTrue(filelists.contains("<file type=\"dir\">/etc/demo</file>"));
    assertTrue(RpmMetadataParser.isPrimaryFile("/usr/lib/sendmail"));
  }

  @Test
  void rpmMetadataAttributesSurviveJsonRoundTrip() throws Exception {
    RpmMetadata metadata = RpmMetadataParser.parse(rpmFixture());
    ObjectMapper mapper = new ObjectMapper();
    Map<String, Object> roundTripped = mapper.readValue(
        mapper.writeValueAsString(metadata.toAttributes()),
        new TypeReference<Map<String, Object>>() {
        });

    RpmMetadata restored = RpmMetadata.fromAttributes(roundTripped);

    assertEquals(metadata.name(), restored.name());
    assertEquals(metadata.version(), restored.version());
    assertEquals(metadata.epoch(), restored.epoch());
    assertEquals(metadata.headerStart(), restored.headerStart());
    assertEquals(metadata.archiveSize(), restored.archiveSize());
    assertEquals(metadata.requires().size(), restored.requires().size());
    assertTrue(restored.requires().get(1).pre());
    assertEquals(metadata.files().size(), restored.files().size());
  }

  @Test
  void groupRepomdAggregatesHostedMemberRpms() throws Exception {
    YumService service = new YumService(null, null, null, new FakeAssetDao(List.of(
        asset(11L, 101L, "a/demo-1.0-1.noarch.rpm"),
        asset(12L, 102L, "b/tool-2.0-3.x86_64.rpm"))), null, null);

    RepositoryResponse response = service.get(group(hosted(11L), hosted(12L)), "repodata/repomd.xml", false);
    String repomd = body(response);

    assertEquals(200, response.status());
    long timestamp = Instant.parse("2026-06-09T00:00:00Z").getEpochSecond();
    assertTrue(repomd.contains("<timestamp>" + timestamp + "</timestamp>"));
    assertEquals(repomd, body(service.get(group(hosted(11L), hosted(12L)), "repodata/repomd.xml", false)));
    assertTrue(repomd.contains("<data type=\"primary\">"));
    assertTrue(repomd.contains("<data type=\"filelists\">"));
    assertTrue(repomd.contains("<data type=\"other\">"));
  }

  @Test
  void groupMetadataLazyParsesRpmHeaderWithRangeReadAndBackfillsAttributes() throws Exception {
    FakeAssetDao assetDao = new FakeAssetDao(
        List.of(asset(11L, 101L, "Packages/demo-1.2.3-4.x86_64.rpm")),
        Map.of(101L, blob(101L, Map.of())));
    RangeBlobStorage storage = new RangeBlobStorage(rpmFixture());
    YumService service = new YumService(null, null, null, assetDao, new SingleBlobStorageRegistry(storage), null);

    RepositoryResponse response = service.get(group(hosted(11L)), "repodata/repomd.xml", false);

    assertEquals(200, response.status());
    assertEquals(0L, storage.lastStart);
    assertEquals(RpmMetadataParser.defaultRangeReadBytes(), storage.lastLength);
    Map<String, Object> attrs = assetDao.updatedAttributes(101L);
    assertEquals("demo", attrs.get("yum.rpm.name"));
    assertEquals("7", attrs.get("yum.rpm.epoch"));
    assertTrue(((Number) attrs.get("yum.rpm.headerStart")).longValue() > 0);
    assertTrue(attrs.get("yum.rpm.requires") instanceof List<?> requires && requires.size() == 2);
    assertTrue(attrs.get("yum.rpm.files") instanceof List<?> files && files.size() == 2);
  }

  @Test
  void groupPrimaryMetadataFallsBackToRpmCoordinateWhenBlobHeaderCannotBeRead() throws Exception {
    YumService service = new YumService(null, null, null, new FakeAssetDao(List.of(
        asset(11L, 101L, "Packages/fallback-demo-2.0-3.noarch.rpm"))), null, null);

    String repomd = body(service.get(group(hosted(11L)), "repodata/repomd.xml", false));
    String primaryHref = metadataHref(repomd, "primary");
    String primary = gunzip(service.get(group(hosted(11L)), primaryHref, false));

    assertTrue(primary.contains("<name>fallback-demo</name>"));
    assertTrue(primary.contains("<arch>noarch</arch>"));
    assertTrue(primary.contains("<version epoch=\"0\" ver=\"2.0\" rel=\"3\"/>"));
    assertTrue(primary.contains("<rpm:header-range start=\"0\" end=\"0\"/>"));
  }

  @Test
  void scopedRebuildReadsOnlyAffectedDirectoryAndRetainsAnEmptyIndexAfterLastDeletion() throws Exception {
    RawHostedService writer = mock(RawHostedService.class);
    Map<String, byte[]> written = new LinkedHashMap<>();
    doAnswer(call -> {
      written.put(call.getArgument(1), ((InputStream) call.getArgument(2)).readAllBytes());
      return RepositoryResponse.created();
    }).when(writer).putGenerated(any(), any(), any(), any(), any(), any());
    var dao = org.mockito.Mockito.spy(new FakeAssetDao(new ArrayList<>(List.of(
        asset(11, 101, "fedora-44/untouched-1.0-1.noarch.rpm"),
        asset(11, 102, "fedora-45/Packages/demo-1.0-1.noarch.rpm"),
        asset(11, 103, "fedora-45/repodata/old-primary.xml.gz")))));
    // Reproduce the broader candidate set returned by a case/accent-insensitive MySQL LIKE.
    org.mockito.Mockito.doAnswer(call -> {
      var records = new ArrayList<>(dao.assets);
      records.add(asset(11, 104, "Fedora-45/other-1.0-1.noarch.rpm"));
      records.add(asset(11, 105, "fédora-45/accent-1.0-1.noarch.rpm"));
      return records;
    }).when(dao).listAssetsByPrefix(11, "fedora-45/");
    YumService service = new YumService(writer, null, null, dao, null, null);
    service.rebuildMetadata(hosted(11, 1), "d1:6665646f72612d34352f", "tester", null);
    verify(dao).listAssetsByPrefix(11, "fedora-45/");
    verify(dao, org.mockito.Mockito.never()).listAssetsByPrefix(11, "");
    verify(dao).findBlobsByIds(List.of(102L));
    assertTrue(written.keySet().stream().allMatch(path -> path.startsWith("fedora-45/repodata/")));
    String repomd = new String(written.get("fedora-45/repodata/repomd.xml"), StandardCharsets.UTF_8);
    String primaryPath = "fedora-45/" + metadataHref(repomd, "primary");
    try (var input = new GZIPInputStream(new ByteArrayInputStream(written.get(primaryPath)))) {
      String xml = new String(input.readAllBytes(), StandardCharsets.UTF_8);
      assertTrue(xml.contains("packages=\"1\""));
      assertTrue(xml.contains("href=\"Packages/demo-1.0-1.noarch.rpm\""));
    }
    dao.assets.removeIf(asset -> asset.path().endsWith("demo-1.0-1.noarch.rpm"));
    written.clear();
    service.rebuildMetadata(hosted(11, 1), "d1:6665646f72612d34352f", "tester", null);
    assertTrue(written.keySet().stream().allMatch(path -> path.startsWith("fedora-45/repodata/")));
    for (var entry : written.entrySet()) {
      if (!entry.getKey().endsWith(".gz")) continue;
      try (var input = new GZIPInputStream(new ByteArrayInputStream(entry.getValue()))) {
        assertTrue(new String(input.readAllBytes(), StandardCharsets.UTF_8).contains("packages=\"0\""));
      }
    }
  }

  @Test
  void staleScopedMutationRepairsMetadataUsingTheCurrentDepth() {
    RawHostedService writer = mock(RawHostedService.class);
    FakeAssetDao dao = org.mockito.Mockito.spy(new FakeAssetDao(List.of(
        asset(11, 101, "fedora-45/Packages/demo-1.0-1.noarch.rpm"))));
    YumService service = new YumService(writer, null, null, dao, null, null);
    service.rebuildMetadata(hosted(11, 1), "d0:", "tester", null);
    verify(dao).listAssetsByPrefix(11, "");
    verify(writer).putGenerated(any(), eq("fedora-45/repodata/repomd.xml"), any(), any(), any(), any());
  }

  @Test
  void rebuildsIndependentReleaseRootsWithRelativePackageLocationsAndEmptyDeletedRoots() throws Exception {
    RawHostedService hosted = mock(RawHostedService.class);
    Map<String, byte[]> written = new LinkedHashMap<>();
    doAnswer(call -> {
      written.put(call.getArgument(1), ((InputStream) call.getArgument(2)).readAllBytes());
      return RepositoryResponse.created();
    }).when(hosted).putGenerated(any(), any(), any(), any(), any(), any());
    FakeAssetDao dao = new FakeAssetDao(List.of(
        asset(11, 101, "fedora-44/demo-1.0-1.noarch.rpm"),
        asset(11, 102, "fedora-45/Packages/tool-2.0-1.noarch.rpm"),
        asset(11, 103, "fedora-43/repodata/repomd.xml")));
    YumService service = new YumService(hosted, null, null, dao, null, null);
    service.rebuildMetadata(hosted(11, 1), "tester", "127.0.0.1");

    assertFalse(written.containsKey("repodata/repomd.xml"));
    for (String release : List.of("fedora-43", "fedora-44", "fedora-45")) {
      String repomd = new String(written.get(release + "/repodata/repomd.xml"), StandardCharsets.UTF_8);
      String href = metadataHref(repomd, "primary");
      String primary = new String(new GZIPInputStream(new ByteArrayInputStream(
          written.get(release + "/" + href))).readAllBytes(), StandardCharsets.UTF_8);
      assertFalse(primary.contains("href=\"fedora-"));
      if (release.equals("fedora-43")) {
        assertTrue(primary.contains("packages=\"0\""));
      } else if (release.equals("fedora-44")) {
        assertTrue(primary.contains("href=\"demo-1.0-1.noarch.rpm\""));
        assertFalse(primary.contains("<name>tool</name>"));
      } else {
        assertTrue(primary.contains("href=\"Packages/tool-2.0-1.noarch.rpm\""));
        assertFalse(primary.contains("<name>demo</name>"));
      }
    }
    assertEquals(12, written.size());
  }

  @Test
  void rebuildsRootAndSecondLevelIndexesWithTheirOwnRelativePaths() throws Exception {
    for (int depth : List.of(0, 2)) {
      RawHostedService hosted = mock(RawHostedService.class);
      Map<String, byte[]> written = new LinkedHashMap<>();
      doAnswer(call -> {
        written.put(call.getArgument(1), ((InputStream) call.getArgument(2)).readAllBytes());
        return RepositoryResponse.created();
      }).when(hosted).putGenerated(any(), any(), any(), any(), any(), any());
      String path = "fedora-45/x86_64/Packages/demo-1.0-1.noarch.rpm";
      YumService service = new YumService(hosted, null, null,
          new FakeAssetDao(List.of(asset(11, 101, path))), null, null);
      service.rebuildMetadata(hosted(11, depth), "tester", null);
      String root = depth == 0 ? "" : "fedora-45/x86_64/";
      String repomd = new String(written.get(root + "repodata/repomd.xml"), StandardCharsets.UTF_8);
      String primary = new String(new GZIPInputStream(new ByteArrayInputStream(
          written.get(root + metadataHref(repomd, "primary")))).readAllBytes(), StandardCharsets.UTF_8);
      assertTrue(primary.contains("href=\"" + path.substring(root.length()) + "\""));
      assertEquals(4, written.size());
    }
  }

  @Test
  void changingDepthRetiresOldRootIndexesInBothDirections() throws Exception {
    for (int depth : List.of(0, 1)) {
      String oldRoot = depth == 0 ? "fedora-45/" : "";
      String newRoot = depth == 0 ? "" : "fedora-45/";
      RawHostedService hosted = mock(RawHostedService.class);
      Map<String, byte[]> written = new LinkedHashMap<>();
      doAnswer(call -> {
        written.put(call.getArgument(1), ((InputStream) call.getArgument(2)).readAllBytes());
        return RepositoryResponse.created();
      }).when(hosted).putGenerated(any(), any(), any(), any(), any(), any());
      YumService service = new YumService(hosted, null, null, new FakeAssetDao(List.of(
          asset(11, 101, "fedora-45/Packages/demo-1.0-1.noarch.rpm"),
          asset(11, 102, oldRoot + "repodata/repomd.xml"))), null, null);
      service.rebuildMetadata(hosted(11, depth), "tester", null);

      assertNotNull(written.get(oldRoot + "repodata/repomd.xml"), "Obsolete root must be retired");
      for (String root : List.of(oldRoot, newRoot)) {
        String repomd = new String(written.get(root + "repodata/repomd.xml"), StandardCharsets.UTF_8);
        for (String kind : List.of("primary", "filelists", "other")) {
          String xml = new String(new GZIPInputStream(new ByteArrayInputStream(
              written.get(root + metadataHref(repomd, kind)))).readAllBytes(), StandardCharsets.UTF_8);
          assertTrue(xml.contains("packages=\"" + (root.equals(oldRoot) ? 0 : 1) + "\""));
          if (root.equals(oldRoot)) assertFalse(xml.contains("<package "));
        }
      }
    }
  }

  @Test
  void deletingNestedMetadataEnqueuesRebuildOnlyAfterSuccessfulDeletion() {
    RawHostedService hosted = mock(RawHostedService.class);
    RecordingIndexRebuildDao queue = new RecordingIndexRebuildDao();
    YumService service = new YumService(hosted, null, null, null, null, queue);
    RepositoryRuntime runtime = hosted(11, 1);
    String path = "fedora-45/repodata/repomd.xml";
    when(hosted.delete(runtime, path)).thenReturn(RepositoryResponse.noBody(204));
    assertEquals(204, service.delete(runtime, path).status());
    when(hosted.delete(runtime, path)).thenReturn(RepositoryResponse.noBody(404));
    assertEquals(404, service.delete(runtime, path).status());
    assertEquals(List.of("11:" + RepositoryIndexRebuildDao.YUM_METADATA + ":d1:6665646f72612d34352f"), queue.enqueues);
  }

  @Test
  void nestedGroupMetadataOnlyIncludesMembersAndPackagesAtThatRoot() throws Exception {
    YumService service = new YumService(null, null, null, new FakeAssetDao(List.of(
        asset(11, 101, "fedora-45/Packages/demo-1.0-1.noarch.rpm"),
        asset(12, 102, "fedora-44/tool-2.0-1.noarch.rpm"),
        asset(13, 103, "fedora-45/root-only-1.0-1.noarch.rpm"))), null, null);
    RepositoryRuntime group = group(hosted(11, 1), hosted(12, 1), hosted(13));
    String root = "fedora-45/";
    String repomd = body(service.get(group, root + "repodata/repomd.xml", false));
    String primary = gunzip(service.get(group, root + metadataHref(repomd, "primary"), false));
    assertTrue(primary.contains("packages=\"1\""));
    assertTrue(primary.contains("href=\"Packages/demo-1.0-1.noarch.rpm\""));
  }

  @Test
  void refusesRpmAboveConfiguredDepthBeforeWritingBlobs() {
    RawHostedService hosted = mock(RawHostedService.class);
    RecordingIndexRebuildDao queue = new RecordingIndexRebuildDao();
    YumService service = new YumService(hosted, null, null, null, null, queue);
    assertThrows(com.github.klboke.kkrepo.server.runtime.RepositoryExceptions.BadRequestException.class,
        () -> service.put(hosted(11, 2), "fedora-45/demo.rpm", new ByteArrayInputStream(rpmFixture()),
            null, "tester", null));
    verifyNoInteractions(hosted);
    assertTrue(queue.enqueues.isEmpty());
  }

  @Test
  void strictLayoutRejectsUnrelatedUploadsBeforeStagingAndPermitsComps() throws Exception {
    RawHostedService store = mock(RawHostedService.class);
    RecordingIndexRebuildDao queue = new RecordingIndexRebuildDao();
    YumService service = new YumService(store, null, null, null, null, queue);
    RepositoryRuntime strict = hosted(3, 0, "STRICT");
    for (String path : List.of("test.pom", "org/demo/maven-metadata.xml", "maven-metadata.xml.sha1",
        "comps.xml", "repo/comps.xml", "repodata/notcomps.xml", "README.txt", "rpm", "foo.rpm.sha1")) {
      assertThrows(RepositoryExceptions.LayoutPolicyViolation.class,
          () -> service.put(strict, path, InputStream.nullInputStream(), null, "user", null), path);
    }
    verifyNoInteractions(store);
    assertTrue(queue.enqueues.isEmpty());
    for (String path : List.of("repodata/comps.xml", "distro/repodata/comps.xml.gz")) {
      when(store.put(eq(strict), eq(path), any(), any(), eq("user"), eq(null)))
          .thenReturn(RepositoryResponse.created());
      assertEquals(200, service.put(strict, path, InputStream.nullInputStream(), null, "user", null).status());
    }
    RepositoryRuntime permissive = hosted(4, 0, "PERMISSIVE");
    String path = "com/acme/demo/maven-metadata.xml";
    when(store.put(eq(permissive), eq(path), any(), any(), eq("user"), eq(null)))
        .thenReturn(RepositoryResponse.created());
    assertEquals(200, service.put(permissive, path, InputStream.nullInputStream(), null, "user", null).status());
  }

  private static RepositoryRuntime hosted(long id, int depth) {
    return hosted(id, depth, null);
  }

  private static RepositoryRuntime hosted(long id, int depth, String policy) {
    return new RepositoryRuntime(id, "yum-" + id, RepositoryFormat.YUM, RepositoryType.HOSTED,
        "yum-hosted", true, 1L, "ALLOW", null, policy, true, null, 1440, 1440, true,
        null, null, null, null, null, null, null, null, List.of(), null, null,
        java.util.Set.of(), null, depth);
  }

  private static String body(RepositoryResponse response) throws Exception {
    try (InputStream body = response.body()) {
      return new String(body.readAllBytes(), StandardCharsets.UTF_8);
    }
  }

  private static String gunzip(RepositoryResponse response) throws Exception {
    try (InputStream body = response.body();
         GZIPInputStream gzip = new GZIPInputStream(body)) {
      return new String(gzip.readAllBytes(), StandardCharsets.UTF_8);
    }
  }

  private static String metadataHref(String repomd, String type) {
    String dataStart = "<data type=\"" + type + "\">";
    int data = repomd.indexOf(dataStart);
    int location = repomd.indexOf("<location href=\"", data);
    int hrefStart = location + "<location href=\"".length();
    int hrefEnd = repomd.indexOf('"', hrefStart);
    return repomd.substring(hrefStart, hrefEnd);
  }

  private static RepositoryRuntime group(RepositoryRuntime... members) {
    return runtime(1L, RepositoryType.GROUP, List.of(members));
  }

  private static RepositoryRuntime hosted(long id) {
    return runtime(id, RepositoryType.HOSTED, null, List.of());
  }

  private static RepositoryRuntime proxy(long id) {
    return runtime(id, RepositoryType.PROXY, "https://example.invalid/yum/", List.of());
  }

  private static RepositoryRuntime runtime(long id, RepositoryType type, List<RepositoryRuntime> members) {
    return runtime(id, type, null, members);
  }

  private static RepositoryRuntime runtime(
      long id, RepositoryType type, String remoteUrl, List<RepositoryRuntime> members) {
    return new RepositoryRuntime(
        id,
        "yum-" + id,
        RepositoryFormat.YUM,
        type,
        "yum-" + type.name().toLowerCase(),
        true,
        1L,
        null,
        null,
        null,
        true,
        remoteUrl,
        1440,
        1440,
        true,
        null,
        members);
  }

  private static AssetRecord asset(long repositoryId, long blobId, String path) {
    return new AssetRecord(
        repositoryId * 100 + blobId,
        repositoryId,
        null,
        blobId,
        RepositoryFormat.YUM,
        path,
        new byte[] {1},
        path,
        "yum",
        "application/x-rpm",
        1234L,
        null,
        Instant.parse("2026-06-09T00:00:00Z"),
        Map.of());
  }

  private static AssetBlobRecord blob(long blobId, Map<String, Object> attributes) {
    return new AssetBlobRecord(
        blobId,
        1L,
        "blob://bucket/rpm-object",
        new byte[] {1},
        "rpm-object",
        new byte[] {1},
        "sha1",
        "sha256-" + blobId,
        "md5",
        1234L,
        "application/x-rpm",
        "test",
        "127.0.0.1",
        Instant.parse("2026-06-09T00:00:00Z"),
        Instant.parse("2026-06-09T00:00:00Z"),
        attributes);
  }

  private static RpmMetadata metadata(String name, String version, String release, String arch) {
    return RpmMetadata.fallback(new RpmCoordinate(name, version, release, arch),
        Instant.parse("2026-06-09T00:00:00Z"));
  }

  private static final class FakeAssetDao extends AssetDaoAdapter {
    private final List<AssetRecord> assets;
    private final Map<Long, AssetBlobRecord> blobs;
    private final Map<Long, Map<String, Object>> updatedAttributes = new LinkedHashMap<>();

    FakeAssetDao(List<AssetRecord> assets) {
      this(assets, Map.of());
    }

    FakeAssetDao(List<AssetRecord> assets, Map<Long, AssetBlobRecord> blobs) {
      super(null, null);
      this.assets = assets;
      this.blobs = blobs;
    }

    @Override
    public List<AssetRecord> listAssetsByPrefix(long repositoryId, String pathPrefix) {
      return assets.stream()
          .filter(asset -> asset.repositoryId() == repositoryId)
          .filter(asset -> asset.path().startsWith(pathPrefix))
          .toList();
    }

    @Override
    public Optional<AssetBlobRecord> findBlobById(long assetBlobId) {
      return Optional.of(blob(assetBlobId));
    }

    @Override
    public Map<Long, AssetBlobRecord> findBlobsByIds(java.util.Collection<Long> assetBlobIds) {
      Map<Long, AssetBlobRecord> result = new LinkedHashMap<>();
      for (Long assetBlobId : assetBlobIds) {
        if (assetBlobId != null) {
          result.put(assetBlobId, blob(assetBlobId));
        }
      }
      return result;
    }

    private AssetBlobRecord blob(long assetBlobId) {
      if (blobs.containsKey(assetBlobId)) {
        return blobs.get(assetBlobId);
      }
      return new AssetBlobRecord(
          assetBlobId,
          1L,
          "blob",
          new byte[] {1},
          "object",
          new byte[] {1},
          "sha1",
          "sha256-" + assetBlobId,
          "md5",
          1234L,
          "application/x-rpm",
          "test",
          "127.0.0.1",
          Instant.parse("2026-06-09T00:00:00Z"),
          Instant.parse("2026-06-09T00:00:00Z"),
          Map.of());
    }

    @Override
    public int updateBlobAttributes(long blobId, Map<String, Object> attributes) {
      updatedAttributes.put(blobId, attributes);
      return 1;
    }

    Map<String, Object> updatedAttributes(long blobId) {
      return updatedAttributes.get(blobId);
    }
  }

  private static final class RecordingIndexRebuildDao extends RepositoryIndexRebuildDaoAdapter {
    private final List<String> enqueues = new ArrayList<>();

    RecordingIndexRebuildDao() {
      super(null);
    }

    @Override
    public void enqueue(long repositoryId, String indexKind) {
      enqueues.add(repositoryId + ":" + indexKind + ":");
    }

    @Override
    public void enqueue(long repositoryId, String indexKind, String scopeKey) {
      enqueues.add(repositoryId + ":" + indexKind + ":" + scopeKey);
    }
  }

  private static final class SingleBlobStorageRegistry extends BlobStorageRegistry {
    private final BlobStorage storage;

    SingleBlobStorageRegistry(BlobStorage storage) {
      super(null, java.util.List.of(), false, null, null);
      this.storage = storage;
    }

    @Override
    public BlobStorage forBlobStoreId(long blobStoreId) {
      return storage;
    }
  }

  private static final class RangeBlobStorage implements BlobStorage {
    private final byte[] bytes;
    private long lastStart = -1L;
    private long lastLength = -1L;

    RangeBlobStorage(byte[] bytes) {
      this.bytes = bytes;
    }

    @Override
    public BlobReference put(String repository, String logicalPath, InputStream content, long size, String sha256) {
      return new BlobReference("bucket", "rpm-object", sha256, size);
    }

    @Override
    public Optional<InputStream> get(BlobReference reference) {
      return Optional.of(new ByteArrayInputStream(bytes));
    }

    @Override
    public Optional<InputStream> getRange(BlobReference reference, long start, long length) {
      lastStart = start;
      lastLength = length;
      return Optional.of(new ByteArrayInputStream(bytes));
    }

    @Override
    public boolean exists(BlobReference reference) {
      return true;
    }

    @Override
    public Optional<BlobObjectMetadata> stat(BlobReference reference) {
      return Optional.empty();
    }

    @Override
    public void delete(BlobReference reference) {
    }
  }
}
