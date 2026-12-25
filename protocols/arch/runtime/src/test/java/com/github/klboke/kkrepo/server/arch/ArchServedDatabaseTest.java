package com.github.klboke.kkrepo.server.arch;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.persistence.jdbc.api.ComponentDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.ComponentRecord;
import com.github.klboke.kkrepo.protocol.arch.ArchDesc;
import com.github.klboke.kkrepo.protocol.arch.ArchPathParser;
import com.github.klboke.kkrepo.server.raw.RawProxyService;
import com.github.klboke.kkrepo.server.runtime.RepositoryResponse;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;
import org.apache.commons.compress.compressors.gzip.GzipCompressorInputStream;
import org.junit.jupiter.api.Test;

/** Reads the served databases back, with the real database writer and parser. */
class ArchServedDatabaseTest {
  private static final int MAX_MEMBER_DATABASE = 64 * 1024 * 1024;

  private final ComponentDao components = mock(ComponentDao.class);
  private final ArchAssetSupport assets = mock(ArchAssetSupport.class);
  private final RawProxyService proxy = mock(RawProxyService.class);
  private final ArchSigningService signing = mock(ArchSigningService.class);
  private final ArchDatabase database = new ArchDatabase();
  private final ArchPathParser paths = new ArchPathParser();
  private final ArchService service = new ArchService(
      components, assets, new ArchPackageInspector(), database, proxy, signing);

  @Test
  void aNestedGroupContributesItsPackagesToBothDatabases() throws Exception {
    RepositoryRuntime hosted = runtime(1, RepositoryType.HOSTED);
    RepositoryRuntime direct = runtime(2, RepositoryType.HOSTED);
    RepositoryRuntime group = runtime(4, RepositoryType.GROUP,
        runtime(3, RepositoryType.GROUP, hosted), direct);
    when(components.listByRepositoryId(1L)).thenReturn(List.of(component(1, "nested")));
    when(components.listByRepositoryId(2L)).thenReturn(List.of(component(2, "direct")));

    assertEquals(List.of("direct-1.0-1/desc", "nested-1.0-1/desc"), entries(group, "core.db"));
    assertEquals(List.of("direct-1.0-1/files", "nested-1.0-1/files"),
        entries(group, "core.files"));
    assertEquals(List.of("direct-1.0-1/files", "nested-1.0-1/files"),
        entries(group, "core.files.tar.gz"));
  }

  @Test
  void bothDatabasesListOnlyTheNewestVersionWhateverThePublicationOrder() throws Exception {
    RepositoryRuntime hosted = runtime(1, RepositoryType.HOSTED);
    RepositoryRuntime group = runtime(2, RepositoryType.GROUP, hosted);
    List<ComponentRecord> published = new ArrayList<>(List.of(
        component(1, "demo", "1.0-1", "any"), component(1, "demo", "2.0rc1-1", "any"),
        component(1, "demo", "2.0-1", "any"), component(1, "epoch", "1:1.0-1", "any"),
        component(1, "epoch", "9.0-1", "any")));
    for (int order = 0; order < published.size(); order++) {
      java.util.Collections.rotate(published, 1);
      when(components.listByRepositoryId(1L)).thenReturn(List.copyOf(published));
      for (RepositoryRuntime served : List.of(hosted, group)) {
        assertEquals(List.of("demo-2.0-1/desc", "epoch-1:1.0-1/desc"), entries(served, "core.db"));
        assertEquals(List.of("demo-2.0-1/files", "epoch-1:1.0-1/files"),
            entries(served, "core.files"));
      }
    }
  }

  @Test
  void aPackageThatChangesBetweenAnyAndAMachineArchitectureIsListedOnce() throws Exception {
    RepositoryRuntime hosted = runtime(1, RepositoryType.HOSTED);
    when(components.listByRepositoryId(1L)).thenReturn(List.of(
        component(1, "compiled", "1.0-1", "any"), component(1, "compiled", "2.0-1", "x86_64"),
        component(1, "same", "1.0-1", "any"), component(1, "same", "1.0-1", "x86_64"),
        component(1, "script", "1.0-1", "x86_64"), component(1, "script", "2.0-1", "any")));

    assertEquals(List.of("compiled-2.0-1-x86_64", "same-1.0-1-x86_64", "script-2.0-1-any"),
        packages(hosted));
  }

  @Test
  void eachMachineArchitectureKeepsItsOwnNewestVersion() throws Exception {
    RepositoryRuntime hosted = runtime(1, RepositoryType.HOSTED);
    when(components.listByRepositoryId(1L)).thenReturn(List.of(
        component(1, "demo", "1.0-1", "aarch64"), component(1, "demo", "2.0-1", "aarch64"),
        component(1, "demo", "1.0-1", "x86_64")));

    assertEquals(List.of("demo-2.0-1-aarch64", "demo-1.0-1-x86_64"), packages(hosted));
  }

  @Test
  void theFirstGroupMemberWinsBetweenAnyAndAMachineArchitecture() throws Exception {
    RepositoryRuntime first = runtime(1, RepositoryType.HOSTED);
    RepositoryRuntime second = runtime(2, RepositoryType.HOSTED);
    when(components.listByRepositoryId(1L)).thenReturn(List.of(
        component(1, "demo", "1.0-1", "any"), component(1, "arm", "1.0-1", "aarch64")));
    when(components.listByRepositoryId(2L)).thenReturn(List.of(
        component(2, "demo", "2.0-1", "x86_64"), component(2, "arm", "1.0-1", "x86_64")));

    assertEquals(List.of("arm-1.0-1-aarch64", "arm-1.0-1-x86_64", "demo-1.0-1-any"),
        packages(runtime(3, RepositoryType.GROUP, first, second)));
    assertEquals(List.of("arm-1.0-1-aarch64", "arm-1.0-1-x86_64", "demo-2.0-1-x86_64"),
        packages(runtime(3, RepositoryType.GROUP, second, first)));
  }

  @Test
  void theStagingPreviewMatchesTheDatabaseServedAfterPromotion() throws Exception {
    RepositoryRuntime hosted = runtime(1, RepositoryType.HOSTED);
    ComponentRecord older = component(1, "demo", "1.0-1", "any");
    ComponentRecord newer = component(1, "demo", "2.0-1", "any");

    when(components.listByRepositoryId(1L)).thenReturn(List.of(newer));
    assertEquals(List.of("demo-2.0-1/desc"), names(service.stagedDatabase(
        hosted, paths.parse("core.db"), List.of(older), null, false)));
    when(components.listByRepositoryId(1L)).thenReturn(List.of(older));
    assertEquals(List.of("demo-2.0-1/desc"), names(service.stagedDatabase(
        hosted, paths.parse("core.db"), List.of(newer), null, false)));
  }

  @Test
  void anUnusableUpstreamDatabaseLeavesTheOtherMembersServed() throws Exception {
    RepositoryRuntime oversized = runtime(1, RepositoryType.PROXY);
    RepositoryRuntime interrupted = runtime(2, RepositoryType.PROXY);
    RepositoryRuntime upstream = runtime(3, RepositoryType.PROXY);
    RepositoryRuntime group =
        runtime(4, RepositoryType.GROUP, oversized, interrupted, upstream);
    when(proxy.getAsset(oversized, "core.db", false))
        .thenReturn(response(new ZeroStream(MAX_MEMBER_DATABASE + 1L)));
    when(proxy.getAsset(interrupted, "core.db", false)).thenReturn(response(new InputStream() {
      @Override
      public int read() throws IOException {
        throw new IOException("connection reset");
      }
    }));
    byte[] served = database.buildDescs(List.of(desc("glibc")), false);
    when(proxy.getAsset(upstream, "core.db", false))
        .thenReturn(response(new ByteArrayInputStream(served)));

    assertEquals(List.of("glibc-1.0-1/desc"), entries(group, "core.db"));
  }

  @Test
  void aGroupServesPackagesFromItsProxyMembers() throws Exception {
    RepositoryRuntime upstream = runtime(1, RepositoryType.PROXY);
    RepositoryRuntime group = runtime(2, RepositoryType.GROUP, upstream);
    String fileName = "glibc-2.40-1-x86_64.pkg.tar.zst";
    when(proxy.getAsset(upstream, fileName, false))
        .thenReturn(response(new ByteArrayInputStream(new byte[] {4, 2})));

    RepositoryResponse served = service.get(group, paths.parse(fileName), false);

    assertArrayEquals(new byte[] {4, 2}, served.body().readAllBytes());
  }

  @Test
  void headOnADatabaseSignatureAnnouncesTheSignatureServedByGet() throws Exception {
    RepositoryRuntime hosted = runtime(1, RepositoryType.HOSTED);
    when(components.listByRepositoryId(1L)).thenReturn(List.of(component(1, "demo")));
    when(signing.active(hosted)).thenReturn(Optional.of(new ArchSigningService.SigningMaterial(
        1, "key", "fp", "public", "private", "")));
    when(signing.sign(any(), any(), any())).thenReturn(new byte[] {1, 2, 3});

    RepositoryResponse head = service.get(hosted, paths.parse("core.db.sig"), true);
    RepositoryResponse get = service.get(hosted, paths.parse("core.db.sig"), false);

    assertFalse(head.hasBody());
    assertEquals(3, head.contentLength());
    assertEquals(get.etag(), head.etag());
    assertEquals("application/pgp-signature", head.contentType());
    assertArrayEquals(new byte[] {1, 2, 3}, get.body().readAllBytes());
  }

  @Test
  void aStoredPackageSignatureIsPublishedUnderItsOwnPath() {
    RepositoryRuntime hosted = runtime(1, RepositoryType.HOSTED);
    String fileName = "demo-1.0-1-any.pkg.tar.zst.sig";
    when(assets.storeSignature(
        eq(hosted), eq(fileName), eq(new byte[] {9}), eq("alice"), eq("ip"), eq(false)))
        .thenReturn(true);

    assertEquals(fileName, service.publishSignature(
        hosted, fileName, new ByteArrayInputStream(new byte[] {9}), "alice", "ip").path());
  }

  private List<String> packages(RepositoryRuntime runtime) throws Exception {
    byte[] served = service.get(runtime, paths.parse("core.db"), false).body().readAllBytes();
    return database.parse(served, "core.db").stream()
        .map(desc -> desc.directory() + "-" + desc.architecture()).toList();
  }

  private List<String> entries(RepositoryRuntime runtime, String path) throws Exception {
    return names(service.get(runtime, paths.parse(path), false));
  }

  private static List<String> names(RepositoryResponse database) throws Exception {
    List<String> names = new ArrayList<>();
    try (TarArchiveInputStream tar = new TarArchiveInputStream(
        new GzipCompressorInputStream(database.body()))) {
      TarArchiveEntry entry;
      while ((entry = tar.getNextEntry()) != null) names.add(entry.getName());
    }
    return names;
  }

  private static RepositoryResponse response(InputStream body) {
    return RepositoryResponse.ok(body, -1, "application/octet-stream", null, null);
  }

  private static RepositoryRuntime runtime(
      long id, RepositoryType type, RepositoryRuntime... members) {
    return new RepositoryRuntime(
        id, "arch-" + id, RepositoryFormat.ARCH, type, "arch", true, 1L, "ALLOW", null, null,
        true, null, null, null, null, null, List.of(members));
  }

  private static ComponentRecord component(long repositoryId, String name) {
    return component(repositoryId, name, "1.0-1", "any");
  }

  private static ComponentRecord component(
      long repositoryId, String name, String version, String architecture) {
    ArchDesc desc = desc(name, version, architecture);
    return new ComponentRecord(
        null, repositoryId, RepositoryFormat.ARCH, null, name, version + "@" + architecture,
        ArchAssetSupport.KIND, new byte[32],
        Map.of("archDesc", desc.render(), "archFileName", desc.fileName()), Instant.EPOCH);
  }

  private static ArchDesc desc(String name) {
    return desc(name, "1.0-1", "any");
  }

  private static ArchDesc desc(String name, String version, String architecture) {
    return new ArchDesc(
        name + "-" + version + "-" + architecture + ".pkg.tar.zst", name, name, version, "Demo",
        1L, 2L, "md5", "sha256", null, null, List.of("MIT"), architecture, 1L, "packager", List.of(), List.of(), List.of(),
        List.of(), List.of(), List.of(), List.of(), List.of());
  }

  /** Streams zeroes without holding them, so the size limit is tested without a large array. */
  private static final class ZeroStream extends InputStream {
    private long remaining;

    private ZeroStream(long length) {
      this.remaining = length;
    }

    @Override
    public int read() {
      return remaining-- > 0 ? 0 : -1;
    }

    @Override
    public int read(byte[] buffer, int offset, int length) {
      if (length == 0) return 0;
      if (remaining <= 0) return -1;
      int count = (int) Math.min(length, remaining);
      java.util.Arrays.fill(buffer, offset, offset + count, (byte) 0);
      remaining -= count;
      return count;
    }
  }
}
