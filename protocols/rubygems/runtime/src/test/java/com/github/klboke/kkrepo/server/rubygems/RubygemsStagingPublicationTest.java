package com.github.klboke.kkrepo.server.rubygems;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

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
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.zip.GZIPOutputStream;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Stages real gems and reads the compact index Bundler resolves from. */
class RubygemsStagingPublicationTest {
  private final RawHostedService hosted = mock(RawHostedService.class);
  private final AssetDao assets = mock(AssetDao.class);
  private final StagingDao staging = mock(StagingDao.class);
  private final RubygemsStagingContentAdapter adapter = new RubygemsStagingContentAdapter(
      hosted, new RubygemsService(hosted, null, null, assets), staging);
  private final RepositoryRuntime runtime = new RepositoryRuntime(
      1L, "gems-hosted", RepositoryFormat.RUBYGEMS, RepositoryType.HOSTED, "gems-hosted",
      true, 1L, "ALLOW", null, null, true, null, null, null, null, null, List.of());

  @BeforeEach
  void liveGems() {
    AssetRecord demo = live(1L, "demo", "1.0.0");
    AssetRecord gone = live(2L, "gone", "1.0.0");
    when(assets.listAssetsByPrefix(anyLong(), anyString())).thenAnswer(call ->
        List.of(demo, gone).stream()
            .filter(asset -> asset.path().startsWith(call.getArgument(1))).toList());
    when(assets.findBlobsByIds(any())).thenReturn(Map.of(
        1L, blob(1L, "a".repeat(64)), 2L, blob(2L, "b".repeat(64))));
    when(hosted.storeStagedBlobFile(any(), anyString(), any(), any(), any(), any(), any()))
        .thenReturn(blob(9L, "9".repeat(64)));
  }

  @Test
  void aStagedGemIsResolvableAndDeletedGemsDisappear() throws Exception {
    StagedUpload upload = stage("demo", "2.0.0");
    assertEquals("gems/demo-2.0.0.gem", upload.logicalPath());
    when(staging.listItems(5L)).thenReturn(List.of(
        item(upload.logicalPath(), StagingDao.ITEM_ADD, upload.attributes()),
        item("gems/gone-1.0.0.gem", StagingDao.ITEM_DELETE, Map.of())));

    String info = get("info/demo");
    assertTrue(info.contains("1.0.0 |checksum:" + "a".repeat(64) + "\n"), info);
    // Bundler verifies the downloaded gem against the checksum of its info line.
    assertTrue(info.contains("2.0.0 rack:>= 2.0.0|checksum:" + "9".repeat(64) + "\n"), info);
    String versions = get("versions");
    assertTrue(versions.contains("\ndemo 1.0.0,2.0.0 " + md5(info) + "\n"), versions);
    assertFalse(versions.contains("gone"), versions);
    assertThrows(RepositoryExceptions.NotFoundException.class, () -> get("info/gone"));
    RepositoryResponse head =
        adapter.generatedMetadata(runtime, 5L, "info/demo", true).orElseThrow();
    assertFalse(head.hasBody());
    assertEquals(info.getBytes(StandardCharsets.UTF_8).length, head.contentLength());
  }

  @Test
  void aStagedReplacementIsListedOnceAndMatchesItsInfoDigest() throws Exception {
    StagedUpload upload = stage("demo", "1.0.0");
    when(staging.listItems(5L)).thenReturn(List.of(
        item(upload.logicalPath(), StagingDao.ITEM_REPLACE, upload.attributes())));

    String info = get("info/demo");
    assertFalse(info.contains("a".repeat(64)), info);
    // Bundler refetches info/demo forever when this digest does not match the document.
    String versions = get("versions");
    assertTrue(versions.contains("\ndemo 1.0.0 " + md5(info) + "\n"), versions);
  }

  private String get(String path) throws Exception {
    return new String(adapter.generatedMetadata(runtime, 5L, path, false).orElseThrow()
        .body().readAllBytes(), StandardCharsets.UTF_8);
  }

  private StagedUpload stage(String name, String version) throws Exception {
    ByteArrayOutputStream yaml = new ByteArrayOutputStream();
    try (GZIPOutputStream gzip = new GZIPOutputStream(yaml)) {
      gzip.write(("""
          name: %s
          version: !ruby/object:Gem::Version
            version: %s
          platform: ruby
          dependencies:
          - !ruby/object:Gem::Dependency
            name: rack
            requirement: !ruby/object:Gem::Requirement
              requirements:
              - - ">="
                - !ruby/object:Gem::Version
                  version: 2.0.0
          """).formatted(name, version).getBytes(StandardCharsets.UTF_8));
    }
    ByteArrayOutputStream gem = new ByteArrayOutputStream();
    try (TarArchiveOutputStream tar = new TarArchiveOutputStream(gem)) {
      TarArchiveEntry entry = new TarArchiveEntry("metadata.gz");
      entry.setSize(yaml.size());
      tar.putArchiveEntry(entry);
      tar.write(yaml.toByteArray());
      tar.closeArchiveEntry();
    }
    return adapter.stage(runtime, "api/v1/gems", new ByteArrayInputStream(gem.toByteArray()),
        "application/octet-stream", "alice", "127.0.0.1");
  }

  private static StagingItemRecord item(
      String path, String action, Map<String, Object> attributes) {
    return new StagingItemRecord(
        1L, 5L, 1L, RepositoryFormat.RUBYGEMS, path, new byte[32], action, "STAGED",
        1L, 9L, "application/octet-stream", 1L, "9".repeat(64), "3".repeat(32),
        "1".repeat(40), path, null, null, attributes, Instant.EPOCH, Instant.EPOCH);
  }

  private static AssetRecord live(long id, String name, String version) {
    return new AssetRecord(
        id, 1L, null, id, RepositoryFormat.RUBYGEMS, "gems/" + name + "-" + version + ".gem",
        new byte[] {1}, name, name, "application/octet-stream", 1L, null, Instant.EPOCH,
        Map.of("rubygems.name", name, "rubygems.version", version, "rubygems.platform", "ruby",
            "rubygems.dependencies", ""));
  }

  private static AssetBlobRecord blob(long id, String sha256) {
    return new AssetBlobRecord(
        id, 1L, "blob", new byte[32], "objects/blob", new byte[32], "1".repeat(40), sha256,
        "3".repeat(32), 1L, "application/octet-stream", "alice", "127.0.0.1",
        Instant.EPOCH, Instant.EPOCH, Map.of());
  }

  private static String md5(String value) throws Exception {
    return HexFormat.of().formatHex(MessageDigest.getInstance("MD5")
        .digest(value.getBytes(StandardCharsets.UTF_8)));
  }
}
