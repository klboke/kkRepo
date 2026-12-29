package com.github.klboke.kkrepo.staging;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.persistence.jdbc.api.PersistenceHashes;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.ComponentRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.RepositoryRecord;
import com.github.klboke.kkrepo.server.runtime.RepositoryExceptions;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import com.github.klboke.kkrepo.server.runtime.RepositoryWriteTargetResolver;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class StagingComponentsTest {
  @Test
  void aComponentSurvivesTheRoundTripThroughItemAttributes() {
    ComponentRecord source = new ComponentRecord(
        9L, 3L, RepositoryFormat.MAVEN2, "com.acme", "demo", "1.0", "jar", new byte[32],
        Map.of("packaging", "jar"), Instant.EPOCH);
    Instant promotedAt = Instant.parse("2026-01-01T00:00:00Z");

    ComponentRecord decoded = StagingComponents.decode(5L, RepositoryFormat.MAVEN2,
        Map.of(StagingComponents.ATTRIBUTE, StagingComponents.encode(source)), promotedAt)
        .orElseThrow();

    assertNull(decoded.id(), "promotion creates the live row");
    assertEquals(5L, decoded.repositoryId());
    assertEquals("com.acme", decoded.namespace());
    assertEquals("1.0", decoded.version());
    assertEquals("jar", decoded.kind());
    assertEquals(Map.of("packaging", "jar"), decoded.attributes());
    assertArrayEquals(PersistenceHashes.componentCoordinateHash("com.acme", "demo", "1.0"),
        decoded.coordinateHash());
    assertEquals(promotedAt, decoded.lastUpdatedAt());
  }

  @Test
  void itemsWithoutAUsableProjectionDecodeToNothing() {
    Map<String, Object> blankName = new HashMap<>();
    blankName.put("name", " ");
    assertTrue(decode(null).isEmpty());
    assertTrue(decode(Map.of()).isEmpty());
    assertTrue(decode(Map.of(StagingComponents.ATTRIBUTE, "demo")).isEmpty());
    assertTrue(decode(Map.of(StagingComponents.ATTRIBUTE, blankName)).isEmpty());
    ComponentRecord minimal =
        decode(Map.of(StagingComponents.ATTRIBUTE, Map.of("name", "demo"))).orElseThrow();
    assertNull(minimal.version());
    assertEquals(Map.of(), minimal.attributes());
    assertTrue(StagingComponents.unindexed(Map.of(StagingComponents.UNINDEXED_ATTRIBUTE, true)));
    assertFalse(StagingComponents.unindexed(null));
  }

  @Test
  void materializeGivesTheCallerAFileAndCleansUpAfterAFailedRead() throws Exception {
    StagingBlobSource readable = () -> new ByteArrayInputStream(new byte[] {1, 2, 3});
    Path file = readable.materialize(null);
    try {
      assertArrayEquals(new byte[] {1, 2, 3}, Files.readAllBytes(file));
    } finally {
      Files.deleteIfExists(file);
    }

    String suffix = ".broken-" + System.nanoTime();
    assertThrows(IllegalStateException.class, () -> new BrokenSource(false).materialize(suffix));
    assertThrows(IllegalArgumentException.class, () -> new BrokenSource(true).materialize(suffix));
    try (var files = Files.list(file.getParent())) {
      assertEquals(List.of(), files.filter(path -> path.toString().endsWith(suffix)).toList());
    }
  }

  @Test
  void aGroupWithoutAHostedTargetRejectsWrites() {
    RepositoryRuntime group = new RepositoryRuntime(
        1L, "all", RepositoryFormat.RAW, RepositoryType.GROUP, "raw-group", true,
        null, null, null, null, true, null, null, null, null, null, List.of());
    Resolver resolver = new Resolver();
    RepositoryExceptions.MethodNotAllowed error = assertThrows(
        RepositoryExceptions.MethodNotAllowed.class, () -> resolver.requireWriteTarget(group));
    assertTrue(error.getMessage().contains("all"));
    resolver.target = group;
    assertEquals(group, resolver.requireWriteTarget(group));
  }

  private static Optional<ComponentRecord> decode(Map<String, Object> attributes) {
    return StagingComponents.decode(5L, RepositoryFormat.RAW, attributes, Instant.EPOCH);
  }

  private record BrokenSource(boolean unchecked) implements StagingBlobSource {
    @Override
    public InputStream open() {
      return new InputStream() {
        @Override
        public int read() throws IOException {
          if (unchecked) throw new IllegalArgumentException("corrupt blob");
          throw new IOException("connection reset");
        }
      };
    }
  }

  private static final class Resolver implements RepositoryWriteTargetResolver {
    private RepositoryRuntime target;

    @Override
    public Optional<RepositoryRuntime> writeTargetRuntime(RepositoryRuntime repository) {
      return Optional.ofNullable(target);
    }

    @Override
    public Optional<RepositoryRecord> writeTargetRecord(RepositoryRecord repository) {
      return Optional.empty();
    }
  }
}
