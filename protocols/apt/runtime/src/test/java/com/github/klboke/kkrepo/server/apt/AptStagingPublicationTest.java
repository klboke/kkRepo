package com.github.klboke.kkrepo.server.apt;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.persistence.jdbc.api.AptRegistryDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.StagingDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.AssetBlobRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.StagingItemRecord;
import com.github.klboke.kkrepo.server.raw.RawHostedService;
import com.github.klboke.kkrepo.server.raw.RawProxyService;
import com.github.klboke.kkrepo.server.runtime.RepositoryExceptions;
import com.github.klboke.kkrepo.server.runtime.RepositoryResponse;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import com.github.klboke.kkrepo.staging.StagingContentAdapter.StagedUpload;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.GZIPInputStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Stages real Debian packages and reads the metadata an apt client would download. */
class AptStagingPublicationTest {
  private static final String POOL = "pool/main/d/demo/demo_2.0-1_amd64.deb";

  private final AptRegistryDao registry = mock(AptRegistryDao.class);
  private final AptRepositorySettings repositorySettings = mock(AptRepositorySettings.class);
  private final AptAssetSupport assets = mock(AptAssetSupport.class);
  private final AptSigningService signing = mock(AptSigningService.class);
  private final RawHostedService hosted = mock(RawHostedService.class);
  private final StagingDao staging = mock(StagingDao.class);
  private final RepositoryRuntime runtime = runtime(RepositoryType.HOSTED);
  private AptService service;
  private AptStagingContentAdapter adapter;

  @BeforeEach
  void setUp() {
    AptSigningService.SigningMaterial key = new AptSigningService.SigningMaterial(
        1, "key", "fingerprint", "public", "private", "");
    when(repositorySettings.get(any())).thenReturn(new AptRepositorySettings.Settings(
        "stable", "main", List.of("amd64"), false, true, true, null, "kkRepo", "kkRepo"));
    when(signing.active(any())).thenReturn(key);
    when(signing.sign(any(), eq(key), any())).thenAnswer(call -> new AptSigningService.SignedRelease(
        ("signed:" + new String(call.<byte[]>getArgument(0), StandardCharsets.UTF_8))
            .getBytes(StandardCharsets.UTF_8),
        "detached".getBytes(StandardCharsets.UTF_8)));
    service = new AptService(
        registry, new AptPublishedSnapshotCache(registry), repositorySettings,
        new AptDebPackageInspector(), new AptComponentFactory(), assets,
        new AptMetadataBuilder(registry, assets, signing), signing, mock(AptLeaseManager.class),
        mock(RawProxyService.class), mock(AptProxyProjectionService.class));
    adapter = new AptStagingContentAdapter(
        hosted, service, new AptDebPackageInspector(), staging);
  }

  @Test
  void aStagedPackageIsInstallableNextToTheLivePackages() throws Exception {
    byte[] deb = AptTestPackage.deb("gz", AptTestPackage.control("demo", "2.0-1", "amd64"));
    AtomicReference<byte[]> stored = new AtomicReference<>();
    StagedUpload upload = stage(deb, stored);
    AptRegistryDao.PackageRecord live = live("other", "1.0", "amd64");
    AptRegistryDao.PackageRecord removed = live("gone", "1.0", "amd64");
    when(registry.listArchitectures(runtime.id(), "stable", "main")).thenReturn(List.of("arm64"));
    when(registry.listPackages(runtime.id(), "stable", "main", "amd64"))
        .thenReturn(List.of(live, removed, live("demo", "2.0-1", "amd64")));
    when(staging.listItems(7L)).thenReturn(List.of(
        item(1L, upload.logicalPath(), StagingDao.ITEM_ADD, upload.attributes()),
        item(2L, removed.path(), StagingDao.ITEM_DELETE, Map.of())));

    String packages = text("dists/stable/main/binary-amd64/Packages");

    assertArrayEquals(deb, stored.get());
    assertEquals(POOL, upload.logicalPath());
    // The staged replacement supersedes the live package published under the same path.
    assertEquals(1, packages.split("Package: demo\n", -1).length - 1, packages);
    assertTrue(packages.contains("Version: 2.0-1\n"), packages);
    assertTrue(packages.contains("Filename: " + POOL + "\n"), packages);
    assertTrue(packages.contains("SHA256: " + sha256(deb) + "\n"), packages);
    assertTrue(packages.contains("Size: " + deb.length + "\n"), packages);
    assertTrue(packages.contains("Package: other\n"), packages);
    assertFalse(packages.contains("Package: gone\n"), packages);
    try (GZIPInputStream gzip = new GZIPInputStream(new ByteArrayInputStream(
        body("dists/stable/main/binary-amd64/Packages.gz")))) {
      assertEquals(packages, new String(gzip.readAllBytes(), StandardCharsets.UTF_8));
    }

    // The Release advertises every known architecture and the digests of the index just served.
    String release = text("dists/stable/Release");
    assertTrue(release.contains("Architectures: amd64 arm64"), release);
    assertTrue(release.contains(sha256(packages.getBytes(StandardCharsets.UTF_8))), release);
    assertTrue(text("dists/stable/InRelease").startsWith("signed:"));
    assertEquals("detached", text("dists/stable/Release.gpg"));
    RepositoryResponse head = adapter.generatedMetadata(
        runtime, 7L, "dists/stable/main/binary-amd64/Packages", true).orElseThrow();
    assertFalse(head.hasBody());
    assertEquals(packages.getBytes(StandardCharsets.UTF_8).length, head.contentLength());
  }

  @Test
  void anInvalidPackageIsRejectedBeforeAnythingIsStored() {
    assertThrows(RepositoryExceptions.BadRequestException.class, () -> adapter.stage(
        runtime, POOL, new ByteArrayInputStream("not a deb".getBytes(StandardCharsets.UTF_8)),
        "application/vnd.debian.binary-package", "alice", "127.0.0.1"));

    verify(hosted, never()).storeStagedBlobFile(any(), any(), any(), any(), any(), any(), any());
  }

  @Test
  void unsafePathsAreNeitherStagedNorRendered() {
    assertTrue(adapter.normalizePath("dists/../../etc/passwd").isEmpty());
    assertTrue(adapter.generatedMetadata(runtime, 7L, "dists/../Release", false).isEmpty());
    verify(staging, never()).listItems(anyLong());
  }

  @Test
  void onlyHostedRepositoriesRenderStagedMetadata() {
    RepositoryRuntime proxy = runtime(RepositoryType.PROXY);
    assertThrows(RepositoryExceptions.MethodNotAllowed.class, () -> service.stagedMetadataFiles(
        proxy, new com.github.klboke.kkrepo.protocol.apt.AptPathParser().parse("dists/stable/Release"),
        List.of(), java.util.Set.of()));
  }

  private StagedUpload stage(byte[] deb, AtomicReference<byte[]> stored) {
    when(hosted.storeStagedBlobFile(eq(runtime), eq(POOL), any(), anyString(), any(), any(), any()))
        .thenAnswer(call -> {
          stored.set(Files.readAllBytes(call.<Path>getArgument(2)));
          return new AssetBlobRecord(
              1L, 1L, "blob", new byte[32], "objects/blob", new byte[32], "1".repeat(40),
              sha256(stored.get()), "3".repeat(32), stored.get().length,
              "application/vnd.debian.binary-package", "alice", "127.0.0.1",
              Instant.EPOCH, Instant.EPOCH, Map.of());
        });
    return adapter.stage(runtime, POOL, new ByteArrayInputStream(deb),
        "application/vnd.debian.binary-package", "alice", "127.0.0.1");
  }

  private String text(String path) throws Exception {
    return new String(body(path), StandardCharsets.UTF_8);
  }

  private byte[] body(String path) throws Exception {
    return adapter.generatedMetadata(runtime, 7L, path, false).orElseThrow().body().readAllBytes();
  }

  private static StagingItemRecord item(
      long id, String path, String action, Map<String, Object> attributes) {
    return new StagingItemRecord(
        id, 7L, 1L, RepositoryFormat.APT, path, new byte[32], action, "STAGED",
        1L, 1L, "application/vnd.debian.binary-package", 1L, "2".repeat(64),
        "3".repeat(32), "1".repeat(40), path, null, null, attributes,
        Instant.EPOCH, Instant.EPOCH);
  }

  private static AptRegistryDao.PackageRecord live(String name, String version, String architecture) {
    String filename = name + "_" + version + "_" + architecture + ".deb";
    return new AptRegistryDao.PackageRecord(
        1L, 1L, "stable", "main", architecture, name, version, name, filename,
        "pool/main/" + name.charAt(0) + "/" + name + "/" + filename,
        Map.of("Package", name, "Version", version, "Architecture", architecture,
            "Maintainer", "Demo <demo@example.com>", "Description", "demo"),
        "b".repeat(32), "c".repeat(40), "d".repeat(64), 1, 1L, 2L,
        AptRegistryDao.SOURCE_HOSTED, 1, Instant.EPOCH, Instant.EPOCH, Instant.EPOCH);
  }

  private static RepositoryRuntime runtime(RepositoryType type) {
    return new RepositoryRuntime(
        1L, "apt", RepositoryFormat.APT, type, "apt-" + type.name().toLowerCase(), true, 1L,
        "ALLOW", null, null, true, type == RepositoryType.PROXY ? "https://apt.example/" : null,
        60, 60, true, null, List.of());
  }

  private static String sha256(byte[] bytes) throws Exception {
    return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
  }
}
