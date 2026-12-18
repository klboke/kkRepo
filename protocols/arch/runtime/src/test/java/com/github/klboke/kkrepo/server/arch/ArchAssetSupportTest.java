package com.github.klboke.kkrepo.server.arch;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.persistence.jdbc.api.AssetDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.AssetRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.ComponentRecord;
import com.github.klboke.kkrepo.protocol.arch.ArchDesc;
import com.github.klboke.kkrepo.protocol.arch.ArchMediaTypes;
import com.github.klboke.kkrepo.protocol.arch.ArchPackageFilename;
import com.github.klboke.kkrepo.server.runtime.RepositoryResponse;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import com.github.klboke.kkrepo.server.raw.RawHostedService;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class ArchAssetSupportTest {
  private final AssetDao assets = mock(AssetDao.class);
  private final RawHostedService hosted = mock(RawHostedService.class);
  private final ArchAssetSupport support = new ArchAssetSupport(assets, hosted);
  private final RepositoryRuntime runtime = new RepositoryRuntime(
      1L, "arch-hosted", RepositoryFormat.ARCH, RepositoryType.HOSTED, "arch-hosted", true,
      1L, "ALLOW", null, null, true, null, null, null, null, null, List.of());

  @Test
  void storesPackagesThroughTheAtomicAndPlainHostedBindings() {
    String fileName = "demo-1.0.0-1-x86_64.pkg.tar.zst";
    Path file = Path.of(fileName);
    ArchPackageInspector.Inspected inspected = inspected(fileName);
    when(hosted.putInternalWithComponentFileAtBrowsePathIfAbsent(
        eq(runtime), eq(fileName), eq(file), eq(ArchMediaTypes.PACKAGE_ZSTD), any(), eq("alice"),
        eq("ip"), any(ComponentRecord.class), eq(fileName))).thenReturn(true);

    assertTrue(support.store(runtime, inspected, file, fileName, "md5", "sha1", "sha256",
        7L, "alice", "ip", true));

    ArgumentCaptor<Map<String, Object>> attributes = mapCaptor();
    verify(hosted).putInternalWithComponentFileAtBrowsePathIfAbsent(
        eq(runtime), eq(fileName), eq(file), eq(ArchMediaTypes.PACKAGE_ZSTD),
        attributes.capture(), eq("alice"), eq("ip"), any(ComponentRecord.class), eq(fileName));
    assertEquals(fileName, attributes.getValue().get("archFileName"));
    assertEquals("demo", attributes.getValue().get("archName"));
    assertEquals("1.0.0-1", attributes.getValue().get("archVersion"));
    assertEquals("x86_64", attributes.getValue().get("archArchitecture"));
    assertEquals("tar.zst", attributes.getValue().get("archCompression"));
    assertEquals("md5", attributes.getValue().get("archMd5"));
    assertEquals("sha1", attributes.getValue().get("archSha1"));
    assertEquals("sha256", attributes.getValue().get("archSha256"));
    assertEquals(inspected.desc().render(), attributes.getValue().get("archDesc"));

    assertTrue(support.store(runtime, inspected, file, fileName, "md5", "sha1", "sha256",
        7L, "alice", "ip", false));
    verify(hosted).putInternalWithComponentFileAtBrowsePath(
        eq(runtime), eq(fileName), eq(file), eq(ArchMediaTypes.PACKAGE_ZSTD), any(), eq("alice"),
        eq("ip"), any(ComponentRecord.class), eq(fileName));
  }

  @Test
  void storesSignaturesAndDelegatesServingLookupAndDeletion() {
    String fileName = "demo-1.0.0-1-x86_64.pkg.tar.zst.sig";
    byte[] signature = new byte[] {1, 2, 3};
    when(hosted.putInternalUnindexedIfAbsent(
        eq(runtime), eq(fileName), any(), eq(ArchMediaTypes.SIGNATURE),
        eq(Map.of("archSignature", true)), eq("alice"), eq("ip"))).thenReturn(true);

    assertTrue(support.storeSignature(runtime, fileName, signature, "alice", "ip", true));
    assertTrue(support.storeSignature(runtime, fileName, signature, "alice", "ip", false));
    verify(hosted).putInternalUnindexed(
        eq(runtime), eq(fileName), any(), eq(ArchMediaTypes.SIGNATURE),
        eq(Map.of("archSignature", true)), eq("alice"), eq("ip"));

    AssetRecord asset = mock(AssetRecord.class);
    when(assets.findAssetByPath(1L, fileName)).thenReturn(Optional.of(asset));
    assertEquals(Optional.of(asset), support.find(runtime, fileName));

    RepositoryResponse served = RepositoryResponse.noBody(200);
    when(hosted.getInternal(runtime, fileName, true)).thenReturn(served);
    assertSame(served, support.serve(runtime, fileName, true));

    support.delete(runtime, fileName);
    verify(hosted).deleteInternal(runtime, fileName);
  }

  @SuppressWarnings("unchecked")
  private static ArgumentCaptor<Map<String, Object>> mapCaptor() {
    return ArgumentCaptor.forClass(Map.class);
  }

  private static ArchPackageInspector.Inspected inspected(String fileName) {
    return new ArchPackageInspector.Inspected(
        ArchPackageFilename.parse(fileName), desc(fileName));
  }

  private static ArchDesc desc(String fileName) {
    return new ArchDesc(
        fileName, "demo", "demo", "1.0.0-1", "Demo", 1L, 2L, "md5", "sha256", null, null,
        List.of("MIT"), "x86_64", 1L, "packager", List.of(), List.of(), List.of(), List.of(),
        List.of(), List.of(), List.of(), List.of());
  }
}
