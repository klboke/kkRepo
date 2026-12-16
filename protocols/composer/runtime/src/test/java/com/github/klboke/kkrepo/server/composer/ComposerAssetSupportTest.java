package com.github.klboke.kkrepo.server.composer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.github.klboke.kkrepo.core.BlobObjectMetadata;
import com.github.klboke.kkrepo.core.BlobStorage;
import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.persistence.jdbc.api.AssetDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.AssetBlobRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.AssetRecord;
import com.github.klboke.kkrepo.server.runtime.BlobStorageRegistry;
import com.github.klboke.kkrepo.server.runtime.RepositoryExceptions;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import com.github.klboke.kkrepo.server.raw.RawHostedService;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class ComposerAssetSupportTest {

  @Test
  void headChecksExistenceAndGetOpensTheBlobLazily() throws IOException {
    var dao = mock(AssetDao.class);
    var registry = mock(BlobStorageRegistry.class);
    var storage = mock(BlobStorage.class);
    var assets = new ComposerAssetSupport(dao, registry, mock(RawHostedService.class));
    var repo = ComposerHostedServiceTest.runtime("hosted", RepositoryType.HOSTED, List.of());
    String path = "company/example/1.2.3/company-example-1.2.3.zip";
    assertThrows(RepositoryExceptions.NotFoundException.class, () -> assets.serve(repo, path, false));
    var asset = mock(AssetRecord.class);
    var blob = mock(AssetBlobRecord.class);
    when(dao.findAssetByPath(repo.id(), path)).thenReturn(Optional.of(asset));
    when(asset.assetBlobId()).thenReturn(12L);
    when(dao.findBlobById(12L)).thenReturn(Optional.of(blob));
    when(blob.blobStoreId()).thenReturn(3L);
    when(blob.objectKey()).thenReturn("key");
    when(blob.sha256()).thenReturn("a".repeat(64));
    when(blob.size()).thenReturn(42L);
    when(registry.forBlobStoreId(3L)).thenReturn(storage);
    assertThrows(RepositoryExceptions.NotFoundException.class, () -> assets.serve(repo, path, true));
    when(storage.stat(any())).thenReturn(Optional.of(mock(BlobObjectMetadata.class)));
    assertEquals(42, assets.serve(repo, path, true).contentLength());
    var get = assets.serve(repo, path, false);
    assertThrows(RepositoryExceptions.NotFoundException.class, get::body);
    var broken = mock(InputStream.class);
    when(broken.readAllBytes()).thenThrow(new IOException("incomplete"));
    when(storage.get(any())).thenReturn(Optional.of(broken));
    assertThrows(RepositoryExceptions.BadUpstreamException.class, () -> assets.readBytes(repo, path));
    verify(broken).close();
  }

  @Test
  void storesHostedAssetWithAuthenticatedUploader() {
    RawHostedService rawHosted = mock(RawHostedService.class);
    ComposerAssetSupport assets = new ComposerAssetSupport(
        mock(AssetDao.class), mock(BlobStorageRegistry.class), rawHosted);
    RepositoryRuntime runtime = ComposerHostedServiceTest.runtime("hosted",
        com.github.klboke.kkrepo.core.RepositoryType.HOSTED, java.util.List.of());
    Map<String, Object> attributes = Map.of(
        "composerPackage", "company/example",
        "composerVersion", "1.2.3");

    assets.store(
        runtime,
        "company/example/1.2.3/company-example-1.2.3.zip",
        new ByteArrayInputStream(new byte[] {1, 2, 3}),
        "application/zip",
        attributes,
        "admin",
        "127.0.0.1");

    verify(rawHosted).putInternal(
        eq(runtime),
        eq("company/example/1.2.3/company-example-1.2.3.zip"),
        any(ByteArrayInputStream.class),
        eq("application/zip"),
        eq(attributes),
        eq("admin"),
        eq("127.0.0.1"));
  }
}
