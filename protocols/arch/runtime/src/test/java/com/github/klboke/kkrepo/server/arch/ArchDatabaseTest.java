package com.github.klboke.kkrepo.server.arch;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.ComponentRecord;
import com.github.klboke.kkrepo.protocol.arch.ArchDesc;
import com.github.klboke.kkrepo.server.runtime.RepositoryExceptions;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream;
import org.junit.jupiter.api.Test;

class ArchDatabaseTest {
  @Test
  void buildsDeterministicDatabaseFromDurableComponents() {
    ArchDesc first = desc("zeta", "1.0.0-1", "x86_64");
    ArchDesc second = desc("alpha", "2.0.0-1", "any");
    ComponentRecord component = new ComponentRecord(
        1L, 10L, RepositoryFormat.ARCH, null, "zeta", "1.0.0-1@x86_64",
        ArchAssetSupport.KIND, new byte[32], Map.of("archDesc", first.render()), Instant.EPOCH);
    ComponentRecord component2 = new ComponentRecord(
        2L, 10L, RepositoryFormat.ARCH, null, "alpha", "2.0.0-1@any",
        ArchAssetSupport.KIND, new byte[32], Map.of("archDesc", second.render()), Instant.EPOCH);

    ArchDatabase database = new ArchDatabase();
    byte[] bytes = database.build(List.of(component, component2), false);
    byte[] again = database.build(List.of(component2, component), false);
    assertTrue(java.util.Arrays.equals(bytes, again));

    List<ArchDesc> parsed = database.parse(bytes, "core.db");
    assertEquals(2, parsed.size());
    assertEquals("alpha", parsed.getFirst().name());
    assertEquals("zeta", parsed.getLast().name());
  }

  @Test
  void mergesMemberDescriptionsWithoutRewritingIdentity() {
    ArchDatabase database = new ArchDatabase();
    byte[] bytes = database.buildDescs(List.of(desc("demo", "1.0.0-1", "any")), false);
    List<ArchDesc> parsed = database.parse(bytes, "demo.db");
    assertEquals(1, parsed.size());
    assertEquals("demo", parsed.getFirst().name());
  }

  @Test
  void detectsGzipContentEvenWhenTheRequestedAliasIsZstd() {
    ArchDatabase database = new ArchDatabase();
    byte[] bytes = database.buildDescs(List.of(desc("demo", "2.0.0-1", "x86_64")), false);
    List<ArchDesc> parsed = database.parse(bytes, "demo.db.tar.zst");
    assertEquals(1, parsed.size());
    assertEquals("demo", parsed.getFirst().name());
  }

  @Test
  void buildsFilesDatabases() throws Exception {
    ArchDatabase database = new ArchDatabase();
    byte[] files = database.buildDescs(List.of(desc("demo", "1.0.0-1", "x86_64")), true);
    try (TarArchiveInputStream tar = new TarArchiveInputStream(
        new org.apache.commons.compress.compressors.gzip.GzipCompressorInputStream(
            new java.io.ByteArrayInputStream(files)))) {
      TarArchiveEntry entry = tar.getNextEntry();
      assertTrue(entry.getName().endsWith("/files"));
      assertTrue(new String(tar.readAllBytes(), StandardCharsets.UTF_8).startsWith("%FILES%"));
    }
    assertEquals(0, database.parse(files, "core.files").size());
  }

  @Test
  void projectsComponentsWithTypedAndStringifiedAttributes() {
    Map<String, Object> attributes = new java.util.LinkedHashMap<>();
    attributes.put("archFileName", "demo-1.0-1-x86_64.pkg.tar.zst");
    attributes.put("archBase", "demo");
    attributes.put("archVersion", "1.0-1");
    attributes.put("archDescription", "Demo");
    attributes.put("archCsize", 12L);
    attributes.put("archIsize", "34");
    attributes.put("archMd5", "md5");
    attributes.put("archSha256", "sha");
    attributes.put("archUrl", "https://example.test");
    attributes.put("archArchitecture", "x86_64");
    attributes.put("archBuildDate", 99L);
    attributes.put("archPackager", "Packager");
    ComponentRecord component = new ComponentRecord(
        1L, 10L, RepositoryFormat.ARCH, null, "demo", "1.0-1@x86_64",
        ArchAssetSupport.KIND, new byte[32], attributes, Instant.EPOCH);
    ArchDesc desc = ArchDatabase.desc(component);
    assertEquals("demo-1.0-1-x86_64.pkg.tar.zst", desc.fileName());
    assertEquals(12L, desc.compressedSize());
    assertEquals(34L, desc.installedSize());
    assertEquals(99L, desc.buildDate());

    ComponentRecord invalid = new ComponentRecord(
        2L, 10L, RepositoryFormat.ARCH, null, "demo", "1.0-1@any",
        ArchAssetSupport.KIND, new byte[32], Map.of("archCsize", "not-a-number"),
        Instant.EPOCH);
    assertEquals(null, ArchDatabase.desc(invalid).compressedSize());

    ComponentRecord minimal = new ComponentRecord(
        3L, 10L, RepositoryFormat.ARCH, null, "demo2", "1.0-1@any",
        ArchAssetSupport.KIND, new byte[32], null, Instant.EPOCH);
    assertEquals(null, ArchDatabase.desc(minimal).architecture());

    ComponentRecord nameless = new ComponentRecord(
        4L, 10L, RepositoryFormat.ARCH, null, null, null,
        ArchAssetSupport.KIND, new byte[32], Map.of(), Instant.EPOCH);
    assertEquals(null, ArchDatabase.desc(nameless));
  }

  @Test
  void parsesCompressedDatabasesByMagicAndRejectsGarbage() throws Exception {
    ArchDatabase database = new ArchDatabase();
    byte[] tar = tarWithDesc(desc("demo", "1.0.0-1", "x86_64").render());
    assertEquals(1, database.parse(compress(tar, "zstd"), null).size());
    assertEquals(1, database.parse(compress(tar, "xz"), null).size());
    assertEquals(1, database.parse(compress(tar, "bz2"), null).size());
    assertEquals(1, database.parse(tar, null).size());
    assertThrows(RepositoryExceptions.BadUpstreamException.class,
        () -> database.parse(new byte[] {1, 2, 3}, "core.db"));
    byte[] brokenTar = new byte[512];
    java.util.Arrays.fill(brokenTar, (byte) 'x');
    assertThrows(RepositoryExceptions.BadUpstreamException.class,
        () -> database.parse(brokenTar, null));
  }

  @Test
  void refusesAnUpstreamRecordBeyondTheSizeLimit() throws Exception {
    byte[] database = compress(
        tarWithDesc("%NAME%\n" + "x".repeat(4 * 1024 * 1024) + "\n"), "zstd");

    assertEquals("Pacman desc record is too large",
        assertThrows(RepositoryExceptions.BadUpstreamException.class,
            () -> new ArchDatabase().parse(database, "core.db")).getMessage());
  }

  private static byte[] tarWithDesc(String content) throws Exception {
    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    try (TarArchiveOutputStream tar = new TarArchiveOutputStream(bytes)) {
      TarArchiveEntry entry = new TarArchiveEntry("demo/desc");
      entry.setSize(content.length());
      tar.putArchiveEntry(entry);
      tar.write(content.getBytes(StandardCharsets.UTF_8));
      tar.closeArchiveEntry();
      tar.finish();
    }
    return bytes.toByteArray();
  }

  private static byte[] compress(byte[] bytes, String kind) throws Exception {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    switch (kind) {
      case "zstd" -> {
        try (com.github.luben.zstd.ZstdOutputStream zstd =
            new com.github.luben.zstd.ZstdOutputStream(out)) {
          zstd.write(bytes);
        }
      }
      case "xz" -> {
        try (org.tukaani.xz.XZOutputStream xz =
            new org.tukaani.xz.XZOutputStream(out, new org.tukaani.xz.LZMA2Options())) {
          xz.write(bytes);
        }
      }
      case "bz2" -> {
        try (org.apache.commons.compress.compressors.bzip2.BZip2CompressorOutputStream bz2 =
            new org.apache.commons.compress.compressors.bzip2.BZip2CompressorOutputStream(out)) {
          bz2.write(bytes);
        }
      }
      default -> throw new IllegalArgumentException(kind);
    }
    return out.toByteArray();
  }

  private static ArchDesc desc(String name, String version, String arch) {
    return new ArchDesc(
        name + "-" + version + "-" + arch + ".pkg.tar.zst", name, name, version, "desc",
        1L, 2L, "md5", "sha256", null, null, List.of("MIT"), arch, 1L, "packager",
        List.of(), List.of(), List.of(), List.of(), List.of(), List.of(), List.of(), List.of());
  }
}
