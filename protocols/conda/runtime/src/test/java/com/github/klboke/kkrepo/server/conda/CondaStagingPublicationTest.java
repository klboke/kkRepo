package com.github.klboke.kkrepo.server.conda;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.persistence.jdbc.api.CondaRegistryDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.StagingDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.AssetBlobRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.StagingItemRecord;
import com.github.klboke.kkrepo.server.raw.RawHostedService;
import com.github.klboke.kkrepo.server.raw.RawProxyService;
import com.github.klboke.kkrepo.server.runtime.RepositoryResponse;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import com.github.klboke.kkrepo.staging.StagingContentAdapter.StagedUpload;
import java.io.ByteArrayInputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Stages real conda packages and reads the repodata a conda client would download. */
class CondaStagingPublicationTest {
  private static final String PACKAGE = "main/linux-64/demo-2.0-0.tar.bz2";
  private static final String REPODATA = "main/linux-64/repodata.json";

  private final ObjectMapper mapper = new ObjectMapper();
  private final CondaRegistryDao registry = mock(CondaRegistryDao.class);
  private final RawHostedService hosted = mock(RawHostedService.class);
  private final StagingDao staging = mock(StagingDao.class);
  private final RepositoryRuntime runtime = new RepositoryRuntime(
      1L, "conda-hosted", RepositoryFormat.CONDA, RepositoryType.HOSTED, "conda-hosted", true,
      1L, "ALLOW", null, null, true, null, 60, 60, true, null, List.of());
  private CondaStagingContentAdapter adapter;

  @BeforeEach
  void setUp() {
    CondaService service = new CondaService(
        registry, new CondaArchiveInspector(mapper), new CondaMetadataCodec(mapper),
        new CondaComponentFactory(), mock(CondaAssetSupport.class),
        new CondaLeaseManager(registry), mock(RawProxyService.class));
    adapter = new CondaStagingContentAdapter(
        hosted, service, new CondaArchiveInspector(mapper), staging);
  }

  @Test
  void stagedRepodataMergesReplacesAndRemovesLivePackages() throws Exception {
    byte[] archive = CondaTestArchive.legacy("demo", "2.0", "0", 0, "linux-64");
    AtomicReference<Path> spooled = new AtomicReference<>();
    StagedUpload upload = stage(archive, spooled);
    when(registry.listPackages(runtime.id(), "main", "linux-64")).thenReturn(List.of(
        live("demo-1.0-0.tar.bz2", "1.0"), live("demo-2.0-0.tar.bz2", "2.0"),
        live("gone-1.0-0.tar.bz2", "1.0")));
    when(staging.listItems(6L)).thenReturn(List.of(
        item(1L, upload.logicalPath(), StagingDao.ITEM_REPLACE, upload.attributes()),
        item(2L, "main/linux-64/gone-1.0-0.tar.bz2", StagingDao.ITEM_DELETE, Map.of())));

    RepositoryResponse response =
        adapter.generatedMetadata(runtime, 6L, REPODATA, false).orElseThrow();
    byte[] body = response.body().readAllBytes();
    JsonNode packages = mapper.readTree(body).path("packages");

    assertEquals("2.0", packages.path("demo-2.0-0.tar.bz2").path("version").asText());
    // The staged replacement wins over the live row of the same filename.
    assertEquals(archive.length, packages.path("demo-2.0-0.tar.bz2").path("size").asInt());
    assertTrue(packages.has("demo-1.0-0.tar.bz2"));
    assertFalse(packages.has("gone-1.0-0.tar.bz2"));
    RepositoryResponse head =
        adapter.generatedMetadata(runtime, 6L, REPODATA, true).orElseThrow();
    assertFalse(head.hasBody());
    assertEquals(body.length, head.contentLength());
    assertEquals(response.etag(), head.etag());
  }

  @Test
  void stagingDeletesTheSpooledArchiveOnceTheBlobIsStored() throws Exception {
    AtomicReference<Path> spooled = new AtomicReference<>();

    stage(CondaTestArchive.legacy("demo", "2.0", "0", 0, "linux-64"), spooled);

    assertFalse(Files.exists(spooled.get()), "leaked " + spooled.get());
  }

  @Test
  void unsafePathsAreNeitherStagedNorRendered() {
    assertTrue(adapter.normalizePath("main/../linux-64/demo-1.0-0.conda").isEmpty());
    assertTrue(adapter.generatedMetadata(
        runtime, 6L, "main/../linux-64/repodata.json", false).isEmpty());
    verify(staging, never()).listItems(anyLong());
  }

  private StagedUpload stage(byte[] archive, AtomicReference<Path> spooled) {
    when(hosted.storeStagedBlobFile(any(), anyString(), any(), any(), any(), any(), any()))
        .thenAnswer(call -> {
          spooled.set(call.getArgument(2));
          assertArrayEquals(archive, Files.readAllBytes(spooled.get()));
          return new AssetBlobRecord(
              1L, 1L, "blob", new byte[32], "objects/blob", new byte[32], "1".repeat(40),
              "2".repeat(64), "3".repeat(32), archive.length, "application/x-tar", "alice",
              "127.0.0.1", Instant.EPOCH, Instant.EPOCH, Map.of());
        });
    return adapter.stage(runtime, PACKAGE, new ByteArrayInputStream(archive),
        "application/x-tar", "alice", "127.0.0.1");
  }

  private static CondaRegistryDao.PackageRecord live(String filename, String version) {
    return new CondaRegistryDao.PackageRecord(
        1L, 1L, "main", "linux-64", filename, filename.substring(0, 4), version, "0", 0,
        "tar.bz2", Map.of("depends", List.of()), "a".repeat(64), "b".repeat(32), "a".repeat(64),
        5, 10L, 20L, CondaRegistryDao.SOURCE_HOSTED, 1, Instant.EPOCH, Instant.EPOCH);
  }

  private static StagingItemRecord item(
      long id, String path, String action, Map<String, Object> attributes) {
    return new StagingItemRecord(
        id, 6L, 1L, RepositoryFormat.CONDA, path, new byte[32], action, "STAGED",
        1L, 1L, "application/x-tar", 1L, "2".repeat(64), "3".repeat(32), "1".repeat(40),
        path, null, null, attributes, Instant.EPOCH, Instant.EPOCH);
  }
}
