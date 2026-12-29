package com.github.klboke.kkrepo.persistence.jdbc.internal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.github.klboke.kkrepo.persistence.jdbc.api.model.AssetBlobRecord;
import com.github.klboke.kkrepo.persistence.jdbc.internal.support.JsonColumns;
import com.github.klboke.kkrepo.persistence.jdbc.spi.DatabaseDialect;
import com.github.klboke.kkrepo.persistence.jdbc.spi.JsonPersistenceDialect;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

/** The database contracts check the returned rows. These checks bound round trips independently. */
class DockerDigestBatchTest {
  private static final String CONFIG = "sha256:" + "a".repeat(64);
  private static final String CHILD = "sha256:" + "b".repeat(64);
  private static final String LEGACY = "sha512:" + "c".repeat(128);

  @Test
  void onlyAbsentDigestsReachTheManifestAndLegacyLookups() {
    var jdbc = new RecordingJdbc();
    var dao = registry(jdbc);
    var layers = IntStream.range(0, 32).mapToObj(i -> "sha256:%064x".formatted(i)).toList();
    var all = new ArrayList<>(List.of(CONFIG, CHILD, LEGACY, CONFIG));
    all.addAll(layers);
    assertEquals(Set.copyOf(layers), dao.findMissingReferencedDigests(7, "team/app", all));
    // 33 SHA-256 layers/config plus one child, then the child and legacy fallbacks.
    assertEquals(List.of(34, 34, 33), jdbc.batchSizes);
    jdbc.batchSizes.clear();
    assertEquals(Optional.of(layers.getFirst()), dao.findMissingReferencedDigest(7, "team/app", all));
    assertEquals(List.of(34, 34, 33), jdbc.batchSizes);
    jdbc.batchSizes.clear();
    assertTrue(dao.findMissingReferencedDigests(7, "team/app", List.of(CONFIG, CONFIG)).isEmpty());
    assertEquals(List.of(1), jdbc.batchSizes);
  }

  @Test
  void oneMissingLayerUsesOneExactFallbackRegardlessOfPresentDescriptorCount() {
    var jdbc = new RecordingJdbc();
    var dao = registry(jdbc);
    String missing = "sha256:" + "d".repeat(64);
    var references = new ArrayList<>(java.util.Collections.nCopies(100, CONFIG));
    references.add(missing);
    assertEquals(Set.of(missing), dao.findMissingReferencedDigests(7, "team/app", references));
    assertEquals(List.of(2, 1), jdbc.batchSizes);
  }

  @Test
  void memberLookupSplitsLargeRequestsAfterDeduplication() {
    var jdbc = new RecordingJdbc();
    var assets = new JdbcAssetDao(jdbc, null);
    var hashes = new ArrayList<>(IntStream.range(0, 501).mapToObj(i -> "%064x".formatted(i)).toList());
    hashes.add(hashes.getFirst());
    assertEquals(Set.copyOf(hashes), assets.findDockerBlobsBySha256(7, hashes).keySet());
    assertEquals(List.of(500, 1), jdbc.batchSizes);
  }

  private static JdbcDockerRegistryDao registry(JdbcTemplate jdbc) {
    var json = (JsonPersistenceDialect) Proxy.newProxyInstance(JsonPersistenceDialect.class.getClassLoader(),
        new Class<?>[]{JsonPersistenceDialect.class}, (proxy, method, args) -> "legacy_digest");
    var dialect = (DatabaseDialect) Proxy.newProxyInstance(DatabaseDialect.class.getClassLoader(),
        new Class<?>[]{DatabaseDialect.class}, (proxy, method, args) -> "digest_prefix");
    return new JdbcDockerRegistryDao(jdbc, new JsonColumns(null, json), dialect);
  }

  private static final class RecordingJdbc extends JdbcTemplate {
    private final List<Integer> batchSizes = new ArrayList<>();

    @Override
    public <T> T queryForObject(String sql, Class<T> type, Object... args) {
      assertEquals("d".repeat(64), args[1]);
      assertEquals("sha256:" + args[1], args[7]);
      batchSizes.add(1);
      return type.cast(false);
    }

    @Override
    public <T> List<T> queryForList(String sql, Class<T> type, Object... args) {
      assertEquals(7L, args[0]);
      boolean manifests = sql.contains("FROM docker_manifest");
      batchSizes.add(args.length - (manifests ? 2 : 1));
      if (manifests) return List.of(type.cast(CHILD));
      if (sql.contains("digest_prefix")) return List.of(type.cast(LEGACY));
      return List.of(type.cast(CONFIG.substring(7)));
    }

    @Override
    @SuppressWarnings("unchecked")
    public <T> List<T> query(String sql, RowMapper<T> mapper, Object... args) {
      assertEquals(7L, args[0]);
      batchSizes.add(args.length - 1);
      var blobs = new ArrayList<T>();
      for (int i = 1; i < args.length; i++) {
        blobs.add((T) new AssetBlobRecord((long) i, 1L, null, null, null, null, null, (String) args[i],
            null, 1L, null, null, null, null, null, Map.of()));
      }
      return blobs;
    }
  }
}
