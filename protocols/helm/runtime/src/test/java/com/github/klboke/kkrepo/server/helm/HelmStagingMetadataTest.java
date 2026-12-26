package com.github.klboke.kkrepo.server.helm;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.persistence.jdbc.api.StagingDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.StagingItemRecord;
import com.github.klboke.kkrepo.server.runtime.RepositoryExceptions;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import com.github.klboke.kkrepo.server.raw.RawHostedService;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class HelmStagingMetadataTest {
  private final StagingDao staging = mock(StagingDao.class);
  private final HelmHostedService helmHosted = mock(HelmHostedService.class);
  private final HelmStagingContentAdapter adapter = new HelmStagingContentAdapter(
      mock(RawHostedService.class), helmHosted, staging);
  private final RepositoryRuntime runtime = new RepositoryRuntime(
      1L, "helm-hosted", RepositoryFormat.HELM, RepositoryType.HOSTED, "helm-hosted", true,
      1L, "ALLOW", null, null, true, null, null, null, null, null, List.of());

  @Test
  void buildsAnIndexFromStagedCharts() throws Exception {
    when(staging.listItems(7L)).thenReturn(List.of(
        new StagingItemRecord(
            2L, 7L, 1L, RepositoryFormat.HELM, "demo-1.0.0.tgz", new byte[32],
            "ADD", "STAGED", 1L, 1L, "application/gzip", 1L, "2".repeat(64),
            "3".repeat(32), "1".repeat(40), null, null, null,
            Map.of("helmName", "demo", "helmVersion", "1.0.0", "helmApiVersion", "v2",
                "helmDigest", "2".repeat(64), "helmCreated", Instant.now().toString(),
                "helmUrls", List.of("demo-1.0.0.tgz")),
            Instant.now(), Instant.now())));
    when(helmHosted.get(any(), any(), any(Boolean.class)))
        .thenThrow(new RepositoryExceptions.NotFoundException("index.yaml"));

    String yaml = new String(adapter.generatedMetadata(
        runtime, 7L, "index.yaml", false).orElseThrow().body().readAllBytes(),
        StandardCharsets.UTF_8);

    assertTrue(yaml.contains("demo"));
    assertTrue(yaml.contains("1.0.0"));
    assertTrue(yaml.contains("demo-1.0.0.tgz"));
  }

  @Test
  void aStagedReplacementSupersedesTheLiveReleaseInTheIndex() throws Exception {
    byte[] live = com.github.klboke.kkrepo.protocol.helm.HelmIndex.buildHosted(List.of(
        chart("demo", "1.0.0", "a"), chart("other", "3.0.0", "c")), Instant.EPOCH);
    when(helmHosted.get(any(), any(), any(Boolean.class))).thenAnswer(call ->
        com.github.klboke.kkrepo.server.runtime.RepositoryResponse.ok(
            new java.io.ByteArrayInputStream(live), live.length, "text/x-yaml", null, null));
    when(staging.listItems(7L)).thenReturn(List.of(
        item("DELETE", Map.of("helmName", "demo", "helmVersion", "0.9.0")),
        item("ADD", Map.of()),
        item("REPLACE", Map.of("helmName", "demo", "helmVersion", "1.0.0", "helmApiVersion", "v2",
            "helmDigest", "b".repeat(64), "helmUrls", List.of("demo-1.0.0.tgz"),
            "helmMaintainers", List.of(Map.of("name", "alice")),
            "helmSources", List.of("https://example.test/demo")))));

    String yaml = new String(adapter.generatedMetadata(runtime, 7L, "/index.yaml", false)
        .orElseThrow().body().readAllBytes(), StandardCharsets.UTF_8);

    // Helm verifies the downloaded chart against this digest.
    assertTrue(yaml.contains("b".repeat(64)), yaml);
    org.junit.jupiter.api.Assertions.assertFalse(yaml.contains("a".repeat(64)), yaml);
    assertTrue(yaml.contains("c".repeat(64)), yaml);
    assertTrue(yaml.contains("alice"), yaml);
    org.junit.jupiter.api.Assertions.assertFalse(yaml.contains("0.9.0"), yaml);
    var head = adapter.generatedMetadata(runtime, 7L, "index.yaml", true).orElseThrow();
    org.junit.jupiter.api.Assertions.assertFalse(head.hasBody());
    assertTrue(head.contentLength() > 0);
  }

  @Test
  void theLiveIndexIsLeftAloneWithoutStagedCharts() {
    when(staging.listItems(7L)).thenReturn(List.of(item("DELETE", Map.of())));
    assertTrue(adapter.generatedMetadata(runtime, 7L, "index.yaml", false).isEmpty());
    assertTrue(adapter.generatedMetadata(runtime, 7L, "demo-1.0.0.tgz", false).isEmpty());
  }

  private static com.github.klboke.kkrepo.protocol.helm.HelmIndex.ChartRecord chart(
      String name, String version, String digest) {
    return new com.github.klboke.kkrepo.protocol.helm.HelmIndex.ChartRecord(
        name, version, "v2", null, null, null, Instant.EPOCH, digest.repeat(64),
        List.of(name + "-" + version + ".tgz"), List.of(), List.of());
  }

  private static StagingItemRecord item(String action, Map<String, Object> attributes) {
    return new StagingItemRecord(
        2L, 7L, 1L, RepositoryFormat.HELM, "demo-1.0.0.tgz", new byte[32],
        action, "STAGED", 1L, 1L, "application/gzip", 1L, "2".repeat(64),
        "3".repeat(32), "1".repeat(40), null, null, null, attributes, Instant.now(), Instant.now());
  }
}
