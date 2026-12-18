package com.github.klboke.kkrepo.server.arch;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.github.klboke.kkrepo.server.runtime.RepositoryExceptions;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ArchPackageInspectorTest {
  @TempDir
  Path tempDir;

  @Test
  void readsPkginfoAndValidatesFilenameIdentity() throws Exception {
    Path packageFile = tempDir.resolve("demo-1.0.0-1-x86_64.pkg.tar");
    Files.write(packageFile, packageWithPkginfo("""
        pkgname = demo
        pkgbase = demo
        pkgver = 1.0.0-1
        pkgdesc = Demo package
        url = https://example.test/demo
        builddate = 1700000000
        packager = Demo Packager
        size = 5678
        arch = x86_64
        license = MIT
        depend = glibc
        optdepend = bash: completion
        provides = demo-api=1.0
        """));

    ArchPackageInspector.Inspected inspected = new ArchPackageInspector().inspect(
        packageFile, "demo-1.0.0-1-x86_64.pkg.tar", 1234, "md5", "sha256");

    assertEquals("demo", inspected.desc().name());
    assertEquals("1.0.0-1", inspected.desc().version());
    assertEquals("x86_64", inspected.desc().architecture());
    assertEquals(1234, inspected.desc().compressedSize());
    assertEquals(5678, inspected.desc().installedSize());
    assertEquals("md5", inspected.desc().md5());
    assertEquals("sha256", inspected.desc().sha256());
    assertEquals(java.util.List.of("glibc"), inspected.desc().depends());
    assertEquals(java.util.List.of("bash: completion"), inspected.desc().optionalDepends());
  }

  @Test
  void rejectsFilenameDriftAndMissingPkginfo() throws Exception {
    Path packageFile = tempDir.resolve("demo-1.0.0-1-x86_64.pkg.tar");
    Files.write(packageFile, packageWithPkginfo("""
        pkgname = other
        pkgver = 1.0.0-1
        arch = x86_64
        """));

    assertThrows(RepositoryExceptions.BadRequestException.class,
        () -> new ArchPackageInspector().inspect(
            packageFile, "demo-1.0.0-1-x86_64.pkg.tar", 1, "md5", "sha256"));

    Path empty = tempDir.resolve("empty-1.0.0-1-any.pkg.tar");
    Files.write(empty, tarWithoutPkginfo());
    assertThrows(RepositoryExceptions.BadRequestException.class,
        () -> new ArchPackageInspector().inspect(
            empty, "empty-1.0.0-1-any.pkg.tar", 1, "md5", "sha256"));
  }

  @Test
  void rejectsInvalidFilenamesAndMissingIdentityFields() throws Exception {
    ArchPackageInspector inspector = new ArchPackageInspector();
    assertThrows(RepositoryExceptions.BadRequestException.class,
        () -> inspector.inspect(
            tempDir.resolve("missing"), "not-a-package.txt", 1, "md5", "sha256"));

    Path packageFile = tempDir.resolve("demo-1.0.0-1-x86_64.pkg.tar");
    Files.write(packageFile, packageWithPkginfo("""
        pkgname = demo
        arch = x86_64
        """));
    assertThrows(RepositoryExceptions.BadRequestException.class,
        () -> inspector.inspect(
            packageFile, "demo-1.0.0-1-x86_64.pkg.tar", 1, "md5", "sha256"));
  }

  @Test
  void rejectsUnsupportedCompressionAndOversizedPkginfo() throws Exception {
    ArchPackageInspector inspector = new ArchPackageInspector();
    Path unsupported = tempDir.resolve("demo-1.0.0-1-x86_64.pkg.tar.lrz");
    Files.write(unsupported, new byte[] {1});
    assertThrows(RepositoryExceptions.BadRequestException.class,
        () -> inspector.inspect(
            unsupported, "demo-1.0.0-1-x86_64.pkg.tar.lrz", 1, "md5", "sha256"));

    Path oversized = tempDir.resolve("big-1.0.0-1-any.pkg.tar");
    byte[] pkginfo = new byte[1024 * 1024 + 1];
    java.util.Arrays.fill(pkginfo, (byte) '#');
    Files.write(oversized, tar(entry(".PKGINFO", pkginfo)));
    assertThrows(RepositoryExceptions.BadRequestException.class,
        () -> inspector.inspect(
            oversized, "big-1.0.0-1-any.pkg.tar", 1, "md5", "sha256"));
  }

  @Test
  void stripsDotSlashPrefixesAndSkipsMalformedPkginfoLines() throws Exception {
    Path packageFile = tempDir.resolve("demo-1.0.0-1-x86_64.pkg.tar");
    Files.write(packageFile, tar(
        entry("usr/bin/demo", new byte[] {1}),
        entry("./.PKGINFO", ("""
            # comment
            garbage
             = orphan
            empty =
            pkgname = demo
            pkgver = 1.0.0-1
            arch = x86_64
            size = not-a-number
            """).getBytes(StandardCharsets.UTF_8))));

    ArchPackageInspector.Inspected inspected = new ArchPackageInspector().inspect(
        packageFile, "demo-1.0.0-1-x86_64.pkg.tar", 1, "md5", "sha256");

    assertEquals("demo", inspected.desc().name());
    assertEquals(null, inspected.desc().installedSize());
  }

  private static byte[] packageWithPkginfo(String pkginfo) throws Exception {
    return tar(entry(".PKGINFO", pkginfo.getBytes(StandardCharsets.UTF_8)));
  }

  private static byte[] tarWithoutPkginfo() throws Exception {
    return tar(entry("usr/bin/demo", "demo".getBytes(StandardCharsets.UTF_8)));
  }

  private static byte[] tar(Entry... entries) throws Exception {
    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    try (TarArchiveOutputStream tar = new TarArchiveOutputStream(bytes)) {
      for (Entry entry : entries) {
        TarArchiveEntry archiveEntry = new TarArchiveEntry(entry.name());
        archiveEntry.setSize(entry.content().length);
        tar.putArchiveEntry(archiveEntry);
        tar.write(entry.content());
        tar.closeArchiveEntry();
      }
      tar.finish();
    }
    return bytes.toByteArray();
  }

  private static Entry entry(String name, byte[] content) {
    return new Entry(name, content);
  }

  private record Entry(String name, byte[] content) {
  }
}
