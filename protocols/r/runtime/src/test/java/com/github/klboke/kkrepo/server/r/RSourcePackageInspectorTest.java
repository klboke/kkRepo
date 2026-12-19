package com.github.klboke.kkrepo.server.r;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.github.klboke.kkrepo.server.runtime.RepositoryExceptions;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.util.List;
import org.junit.jupiter.api.Test;

class RSourcePackageInspectorTest {
  private final RSourcePackageInspector inspector = new RSourcePackageInspector();

  @Test
  void inspectsBinaryArchivesWithoutChangingTheirBytes() throws Exception {
    for (String extension : List.of(".zip", ".tgz", ".tar.gz")) {
      byte[] bytes = RTestPackage.binary("demo", "1.0.0", extension);
      java.nio.file.Path spool;
      try (var inspected = inspector.inspect(new ByteArrayInputStream(bytes), "demo_1.0.0" + extension)) {
        assertEquals("demo", inspected.metadata().packageName());
        org.junit.jupiter.api.Assertions.assertArrayEquals(bytes, Files.readAllBytes(inspected.file()));
        spool = inspected.file();
      }
      org.junit.jupiter.api.Assertions.assertFalse(Files.exists(spool));
    }
  }

  @Test
  void rejectsUnsafeZipEntriesAndBoundsExpansion() throws Exception {
    for (List<RTestPackage.Item> entries : List.of(
        List.of(RTestPackage.Item.file("demo/../outside", "x")),
        List.of(RTestPackage.Item.file("demo/DESCRIPTION", "x"),
            RTestPackage.Item.file("demo/DESCRIPTION", "x")),
        List.of(RTestPackage.Item.link("demo/link", "../../outside")),
        List.of(RTestPackage.Item.file("demo/file", "x"), RTestPackage.Item.file("other/file", "x")),
        List.of(RTestPackage.Item.file("demo/file:stream", "x")))) {
      byte[] bytes = RTestPackage.zip(entries);
      assertThrows(RepositoryExceptions.BadRequestException.class, () -> inspector.inspect(
          new ByteArrayInputStream(bytes), "demo_1.0.0.zip"));
    }
    byte[] valid = RTestPackage.binary("demo", "1.0.0", ".zip");
    assertThrows(RepositoryExceptions.BadRequestException.class, () -> inspector.inspect(
        new ByteArrayInputStream(valid), "other_1.0.0.zip"));
    assertThrows(RepositoryExceptions.BadRequestException.class, () -> inspector.inspect(
        new ByteArrayInputStream(java.util.Arrays.copyOf(valid, valid.length / 2)), "demo_1.0.0.zip"));
    for (var limited : List.of(
        new RSourcePackageInspector(10000, 8, 10000, 500, 100, 10, 1, 1000),
        new RSourcePackageInspector(10000, 10000, 8, 500, 100, 10, 1, 1000),
        new RSourcePackageInspector(10000, 10000, 10000, 500, 1, 10, 1, 1000))) {
      assertThrows(RepositoryExceptions.BadRequestException.class, () -> limited.inspect(
          new ByteArrayInputStream(valid), "demo_1.0.0.zip"));
    }
  }

  @Test
  void rejectsMissingOversizedAndCorruptZipDescriptions() throws Exception {
    byte[] oversized = new byte[1024 * 1024 + 1];
    new java.util.Random(490).nextBytes(oversized);
    for (List<RTestPackage.Item> entries : List.of(
        List.of(RTestPackage.Item.directory("demo/")),
        List.of(RTestPackage.Item.file("demo/DESCRIPTION", "")),
        List.of(RTestPackage.Item.file("demo/DESCRIPTION", oversized)))) {
      var failure = assertThrows(RepositoryExceptions.BadRequestException.class,
          () -> inspector.inspect(new ByteArrayInputStream(RTestPackage.zip(entries)), "demo_1.0.0.zip"));
      assertTrue(failure.getMessage().contains("DESCRIPTION"));
    }
    byte[] corrupt = RTestPackage.binary("demo", "1.0.0", ".zip");
    java.nio.ByteBuffer buffer = java.nio.ByteBuffer.wrap(corrupt).order(java.nio.ByteOrder.LITTLE_ENDIAN);
    boolean changed = false;
    for (int offset = 0; offset <= corrupt.length - 20; offset++) {
      if (buffer.getInt(offset) == 0x02014b50) {
        buffer.putInt(offset + 16, buffer.getInt(offset + 16) ^ 1);
        changed = true;
        break;
      }
    }
    assertTrue(changed);
    var failure = assertThrows(RepositoryExceptions.BadRequestException.class,
        () -> inspector.inspect(new ByteArrayInputStream(corrupt), "demo_1.0.0.zip"));
    assertTrue(failure.getMessage().contains("corrupt entry"));
  }

  @Test
  void validatesDescriptionIdentityAndPreservesOriginalArchive() throws Exception {
    byte[] bytes = RTestPackage.source("demo", "1.2-3");

    try (RSourcePackageInspector.InspectedPackage inspected = inspector.inspect(
        new ByteArrayInputStream(bytes), "demo_1.2-3.tar.gz")) {
      assertEquals("demo", inspected.metadata().packageName());
      assertEquals("1.2-3", inspected.metadata().version());
      assertEquals(bytes.length, inspected.size());
      assertEquals(32, inspected.md5().length());
      assertEquals(40, inspected.sha1().length());
      assertEquals(64, inspected.sha256().length());
      assertTrue(inspected.entryCount() >= 3);
      assertTrue(Files.exists(inspected.file()));
      assertEquals(bytes.length, Files.size(inspected.file()));
    }
  }

  @Test
  void rejectsFilenameDriftMultipleRootsTraversalLinksAndDuplicateDescription() throws Exception {
    byte[] valid = RTestPackage.source("demo", "1.0.0");
    assertThrows(RepositoryExceptions.BadRequestException.class, () -> inspector.inspect(
        new ByteArrayInputStream(valid), "other_1.0.0.tar.gz"));
    assertThrows(RepositoryExceptions.BadRequestException.class, () -> inspector.inspect(
        new ByteArrayInputStream(valid), "demo_1.0.0.zip"));

    byte[] multipleRoots = RTestPackage.archive(List.of(
        RTestPackage.Item.file("demo/DESCRIPTION", "Package: demo\n"),
        RTestPackage.Item.file("other/file", "x")));
    assertThrows(RepositoryExceptions.BadRequestException.class, () -> inspector.inspect(
        new ByteArrayInputStream(multipleRoots), "demo_1.0.0.tar.gz"));

    byte[] traversal = RTestPackage.archive(List.of(
        RTestPackage.Item.file("demo/DESCRIPTION", "Package: demo\n"),
        RTestPackage.Item.file("demo/../outside", "x")));
    assertThrows(RepositoryExceptions.BadRequestException.class, () -> inspector.inspect(
        new ByteArrayInputStream(traversal), "demo_1.0.0.tar.gz"));

    byte[] linked = RTestPackage.source(
        "demo", "1.0.0", List.of(RTestPackage.Item.link("demo/link", "../../outside")));
    assertThrows(RepositoryExceptions.BadRequestException.class, () -> inspector.inspect(
        new ByteArrayInputStream(linked), "demo_1.0.0.tar.gz"));

    byte[] duplicate = RTestPackage.source(
        "demo", "1.0.0", List.of(RTestPackage.Item.file(
            "demo/DESCRIPTION", "Package: demo\nVersion: 1.0.0\n")));
    assertThrows(RepositoryExceptions.BadRequestException.class, () -> inspector.inspect(
        new ByteArrayInputStream(duplicate), "demo_1.0.0.tar.gz"));
  }

  @Test
  void enforcesCompressedExpandedEntryAndCountLimits() throws Exception {
    byte[] bytes = RTestPackage.source("demo", "1.0.0");
    RSourcePackageInspector compressed = new RSourcePackageInspector(
        bytes.length - 1L, 1024 * 1024, 1024 * 1024, 500, 100, 10, 1, 1000);
    assertThrows(RepositoryExceptions.BadRequestException.class, () -> compressed.inspect(
        new ByteArrayInputStream(bytes), "demo_1.0.0.tar.gz"));

    RSourcePackageInspector expanded = new RSourcePackageInspector(
        bytes.length + 1L, 16, 1024 * 1024, 500, 100, 10, 1, 1000);
    assertThrows(RepositoryExceptions.BadRequestException.class, () -> expanded.inspect(
        new ByteArrayInputStream(bytes), "demo_1.0.0.tar.gz"));

    RSourcePackageInspector entry = new RSourcePackageInspector(
        bytes.length + 1L, 1024 * 1024, 8, 500, 100, 10, 1, 1000);
    assertThrows(RepositoryExceptions.BadRequestException.class, () -> entry.inspect(
        new ByteArrayInputStream(bytes), "demo_1.0.0.tar.gz"));

    RSourcePackageInspector count = new RSourcePackageInspector(
        bytes.length + 1L, 1024 * 1024, 1024 * 1024, 500, 1, 10, 1, 1000);
    assertThrows(RepositoryExceptions.BadRequestException.class, () -> count.inspect(
        new ByteArrayInputStream(bytes), "demo_1.0.0.tar.gz"));
  }

  @Test
  void rejectsEmptyTruncatedAndFailingStreams() throws Exception {
    assertThrows(RepositoryExceptions.BadRequestException.class,
        () -> inspector.inspect(null, "demo_1.0.0.tar.gz"));
    assertThrows(RepositoryExceptions.BadRequestException.class, () -> inspector.inspect(
        new ByteArrayInputStream(new byte[0]), "demo_1.0.0.tar.gz"));
    byte[] valid = RTestPackage.source("demo", "1.0.0");
    assertThrows(RepositoryExceptions.BadRequestException.class, () -> inspector.inspect(
        new ByteArrayInputStream(java.util.Arrays.copyOf(valid, valid.length - 2)),
        "demo_1.0.0.tar.gz"));
    InputStream failing = new InputStream() {
      @Override
      public int read() throws IOException {
        throw new IOException("fixture failure");
      }
    };
    assertThrows(RepositoryExceptions.BadRequestException.class, () -> inspector.inspect(
        failing, "demo_1.0.0.tar.gz"));
  }

  @Test
  void rejectsTopLevelIdentityMissingDescriptionAndUnsafePathShapes() throws Exception {
    String description = "Package: demo\nVersion: 1.0.0\nTitle: Demo\nDescription: Demo\n"
        + "License: MIT\nAuthor: A\nMaintainer: M\n";
    byte[] wrongTopLevel = RTestPackage.archive(List.of(
        RTestPackage.Item.directory("other/"),
        RTestPackage.Item.file("other/DESCRIPTION", description)));
    assertThrows(RepositoryExceptions.BadRequestException.class, () -> inspector.inspect(
        new ByteArrayInputStream(wrongTopLevel), "demo_1.0.0.tar.gz"));

    byte[] missingDescription = RTestPackage.archive(List.of(
        RTestPackage.Item.directory("demo/"),
        RTestPackage.Item.file("demo/R/example.R", "example <- 1\n")));
    assertThrows(RepositoryExceptions.BadRequestException.class, () -> inspector.inspect(
        new ByteArrayInputStream(missingDescription), "demo_1.0.0.tar.gz"));

    byte[] shallowFile = RTestPackage.archive(List.of(RTestPackage.Item.file("demo", "x")));
    assertThrows(RepositoryExceptions.BadRequestException.class, () -> inspector.inspect(
        new ByteArrayInputStream(shallowFile), "demo_1.0.0.tar.gz"));

    byte[] invalidTopLevel = RTestPackage.archive(List.of(
        RTestPackage.Item.file("1demo/DESCRIPTION", description)));
    assertThrows(RepositoryExceptions.BadRequestException.class, () -> inspector.inspect(
        new ByteArrayInputStream(invalidTopLevel), "demo_1.0.0.tar.gz"));

    byte[] backslash = RTestPackage.archive(List.of(
        RTestPackage.Item.file("demo\\DESCRIPTION", description)));
    assertThrows(RepositoryExceptions.BadRequestException.class, () -> inspector.inspect(
        new ByteArrayInputStream(backslash), "demo_1.0.0.tar.gz"));
  }

  @Test
  void boundsDescriptionAndRejectsInterruptedCapacityWaits() throws Exception {
    byte[] oversizedDescription = new byte[1024 * 1024 + 1];
    java.util.Arrays.fill(oversizedDescription, (byte) 'a');
    byte[] archive = RTestPackage.archive(List.of(
        RTestPackage.Item.directory("demo/"),
        RTestPackage.Item.file("demo/DESCRIPTION", oversizedDescription)));
    assertThrows(RepositoryExceptions.BadRequestException.class, () -> inspector.inspect(
        new ByteArrayInputStream(archive), "demo_1.0.0.tar.gz"));

    Thread.currentThread().interrupt();
    try {
      assertThrows(RepositoryExceptions.WritePolicyDenied.class, () -> inspector.inspect(
          new ByteArrayInputStream(RTestPackage.source("demo", "1.0.0")),
          "demo_1.0.0.tar.gz"));
      assertTrue(Thread.currentThread().isInterrupted());
    } finally {
      Thread.interrupted();
    }
  }
}
