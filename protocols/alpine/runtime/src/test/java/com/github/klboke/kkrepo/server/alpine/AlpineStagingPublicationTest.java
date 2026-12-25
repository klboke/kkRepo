package com.github.klboke.kkrepo.server.alpine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.persistence.jdbc.api.AlpineRegistryDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.StagingDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.AssetBlobRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.StagingItemRecord;
import com.github.klboke.kkrepo.protocol.alpine.AlpineIndexRecord;
import com.github.klboke.kkrepo.protocol.alpine.AlpineMediaTypes;
import com.github.klboke.kkrepo.protocol.alpine.AlpineSignature;
import com.github.klboke.kkrepo.server.raw.RawHostedService;
import com.github.klboke.kkrepo.server.raw.RawProxyService;
import com.github.klboke.kkrepo.server.runtime.RepositoryResponse;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntimeRegistry;
import com.github.klboke.kkrepo.staging.StagingContentAdapter.StagedUpload;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Stages a real apk and reads the APKINDEX an apk client would download. */
class AlpineStagingPublicationTest {
  private static final String NAMESPACE = "v3.20/main/x86_64";
  private static final String INDEX = NAMESPACE + "/APKINDEX.tar.gz";

  private final AlpineRegistryDao registry = mock(AlpineRegistryDao.class);
  private final AlpineAssetSupport assets = mock(AlpineAssetSupport.class);
  private final AlpineSigningService signing = mock(AlpineSigningService.class);
  private final AlpineRepositorySettings repositorySettings = mock(AlpineRepositorySettings.class);
  private final RawHostedService hosted = mock(RawHostedService.class);
  private final StagingDao staging = mock(StagingDao.class);
  private final AlpineIndexBuilder indexBuilder =
      new AlpineIndexBuilder(registry, assets, signing);
  private final AlpineRepositorySettings.Settings settings = new AlpineRepositorySettings.Settings(
      List.of(), List.of(), List.of(), true, true, true, "key.rsa.pub", "RSA", "kkRepo", List.of());
  private final AlpineSigningService.SigningMaterial key = new AlpineSigningService.SigningMaterial(
      1, "key.rsa.pub", "fingerprint", "public", null, null, AlpineSignature.Type.RSA);
  private final RepositoryRuntime runtime = new RepositoryRuntime(
      1L, "alpine", RepositoryFormat.ALPINE, RepositoryType.HOSTED, "alpine-hosted", true,
      1L, "ALLOW", null, null, true, null, 60, 60, true, null, List.of());
  private AlpineStagingContentAdapter adapter;

  @BeforeEach
  void setUp() {
    when(repositorySettings.get(any())).thenReturn(settings);
    when(signing.active(any())).thenReturn(key);
    when(signing.sign(any(Path.class), eq(key))).thenReturn(
        new AlpineSignature(AlpineSignature.Type.RSA, "key.rsa.pub", new byte[] {1, 2, 3}));
    AlpineService service = new AlpineService(
        registry, mock(AlpinePublishedSnapshotCache.class), repositorySettings,
        new AlpinePackageInspector(), new AlpineComponentFactory(), assets, indexBuilder, signing,
        mock(AlpineLeaseManager.class), mock(RawProxyService.class),
        mock(AlpineProxyProjectionService.class), mock(RepositoryRuntimeRegistry.class));
    adapter = new AlpineStagingContentAdapter(
        hosted, service, new AlpinePackageInspector(), staging);
  }

  @Test
  void theStagedIndexKeepsLivePackagesAddsStagedOnesAndDropsDeletions() throws Exception {
    when(hosted.storeStagedBlobFile(any(), anyString(), any(), any(), any(), any(), any()))
        .thenReturn(blob());
    String path = NAMESPACE + "/demo-2.0-r0.apk";
    StagedUpload upload = adapter.stage(runtime, path,
        new ByteArrayInputStream(AlpineTestPackage.apk("demo", "2.0-r0", "x86_64").bytes()),
        AlpineMediaTypes.APK_PACKAGE, "alice", "127.0.0.1");
    AlpineRegistryDao.PackageRecord removed = live("gone", "1.0-r0");
    // The live demo 2.0-r0 is superseded by the staged replacement of the same path.
    livePackages(List.of(live("curl", "8.0-r0"), live("demo", "2.0-r0"), removed));
    when(staging.listItems(5L)).thenReturn(List.of(
        item(1L, upload.logicalPath(), StagingDao.ITEM_ADD, upload.attributes()),
        item(2L, removed.path(), StagingDao.ITEM_DELETE, Map.of())));

    RepositoryResponse response = adapter.generatedMetadata(runtime, 5L, INDEX, false).orElseThrow();
    AlpineIndexArchive.Parsed parsed = AlpineIndexArchive.read(response.body(), List.of(), false);

    assertEquals(List.of("curl-8.0-r0", "demo-2.0-r0"), parsed.records().stream()
        .map(record -> record.packageName() + "-" + record.version()).toList());
    AlpineIndexRecord staged = parsed.records().getLast();
    assertEquals("x86_64", staged.architecture());
    assertEquals(AlpineMediaTypes.APK_INDEX, response.contentType());
    // A HEAD advertises an entity but never streams it.
    RepositoryResponse head = adapter.generatedMetadata(runtime, 5L, INDEX, true).orElseThrow();
    assertTrue(head.contentLength() > 0);
    assertTrue(!head.hasBody());
  }

  @Test
  void aFailingPackageSourceIsReportedAsAnIndexBuildFailure() {
    IllegalStateException error = assertThrows(IllegalStateException.class,
        () -> indexBuilder.render(settings, key, Instant.EPOCH, visitor -> {
          throw new UncheckedIOException(new IOException("cursor closed"));
        }));

    assertEquals("cursor closed", error.getCause().getMessage());
    verify(signing, never()).sign(any(Path.class), any());
  }

  @Test
  void unsafePathsAreNeitherStagedNorRendered() {
    assertTrue(adapter.normalizePath("v3.20/../x86_64/demo-1.0-r0.apk").isEmpty());
    assertTrue(adapter.generatedMetadata(
        runtime, 5L, "v3.20/../x86_64/APKINDEX.tar.gz", false).isEmpty());
    verify(staging, never()).listItems(anyLong());
  }

  /** Rows are stored under the full {branch}/{channel}/{arch} namespace, like the live builder. */
  private void livePackages(List<AlpineRegistryDao.PackageRecord> rows) {
    doAnswer(call -> {
      Consumer<AlpineRegistryDao.PackageRecord> visitor = call.getArgument(4);
      rows.forEach(visitor);
      return null;
    }).when(registry).visitPackages(
        eq(runtime.id()), eq(NAMESPACE), eq("main"), eq("x86_64"), any());
  }

  private static AlpineRegistryDao.PackageRecord live(String name, String version) {
    String filename = name + "-" + version + ".apk";
    return new AlpineRegistryDao.PackageRecord(
        1L, 1L, NAMESPACE, "main", "x86_64", name, version, "x86_64", filename,
        NAMESPACE + "/" + filename, Map.of("P", name, "V", version, "A", "x86_64", "I", "7"),
        "Q1" + "A".repeat(27) + "=", "c".repeat(64), "d".repeat(64), 100L, 1L, 2L,
        AlpineRegistryDao.SOURCE_HOSTED, 1L, Instant.EPOCH, Instant.EPOCH, Instant.EPOCH);
  }

  private static StagingItemRecord item(
      long id, String path, String action, Map<String, Object> attributes) {
    return new StagingItemRecord(
        id, 5L, 1L, RepositoryFormat.ALPINE, path, new byte[32], action, "STAGED",
        1L, 1L, AlpineMediaTypes.APK_PACKAGE, 1L, "2".repeat(64), "3".repeat(32),
        "1".repeat(40), path, null, null, attributes, Instant.EPOCH, Instant.EPOCH);
  }

  private static AssetBlobRecord blob() {
    return new AssetBlobRecord(
        1L, 1L, "blob", new byte[32], "objects/blob", new byte[32], "1".repeat(40),
        "2".repeat(64), "3".repeat(32), 3L, AlpineMediaTypes.APK_PACKAGE, "alice",
        "127.0.0.1", Instant.EPOCH, Instant.EPOCH, Map.of());
  }
}
