package com.github.klboke.kkrepo.server.raw;

import com.github.klboke.kkrepo.core.BlobReference;
import com.github.klboke.kkrepo.core.BlobStorage;
import com.github.klboke.kkrepo.persistence.jdbc.api.AssetDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.AssetBlobRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.AssetRecord;
import com.github.klboke.kkrepo.server.blob.BlobReferenceCodec;
import com.github.klboke.kkrepo.server.cache.CachedAssetMetadata;
import com.github.klboke.kkrepo.server.runtime.BlobStorageRegistry;
import com.github.klboke.kkrepo.server.runtime.RepositoryExceptions;
import com.github.klboke.kkrepo.server.runtime.RepositoryResponse;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import com.github.klboke.kkrepo.server.runtime.RepositoryReadPolicy;
import com.github.klboke.kkrepo.staging.ContentView;
import java.time.Instant;
import java.util.Locale;
import org.springframework.stereotype.Component;

@Component
class RawAssetReader {
  private final AssetDao assetDao;
  private final BlobStorageRegistry blobStorageRegistry;
  private final RepositoryReadPolicy downloadPolicy;

  RawAssetReader(AssetDao assetDao, BlobStorageRegistry blobStorageRegistry) {
    this(assetDao, blobStorageRegistry, null);
  }

  @org.springframework.beans.factory.annotation.Autowired
  RawAssetReader(
      AssetDao assetDao,
      BlobStorageRegistry blobStorageRegistry,
      RepositoryReadPolicy downloadPolicy) {
    this.assetDao = assetDao;
    this.blobStorageRegistry = blobStorageRegistry;
    this.downloadPolicy = downloadPolicy;
  }

  RepositoryResponse serve(AssetRecord asset, boolean headOnly, String path, String contentDisposition) {
    AssetBlobRecord blob = asset.assetBlobId() == null
        ? null
        : assetDao.findBlobById(asset.assetBlobId()).orElse(null);
    return serveBlob(
        asset.id(),
        asset.repositoryId(),
        blob,
        asset.contentType(),
        asset.lastUpdatedAt(),
        headOnly,
        path,
        contentDisposition);
  }

  RepositoryResponse serveSnapshot(CachedAssetMetadata snapshot, boolean headOnly, String path, String contentDisposition) {
    return serveBlob(
        snapshot.assetId(),
        snapshot.repositoryId(),
        snapshot.toBlobRecord(),
        snapshot.contentType(),
        snapshot.lastUpdatedAt(),
        headOnly,
        path,
        contentDisposition);
  }

  private RepositoryResponse serveBlob(
      long assetId,
      long sourceRepositoryId,
      AssetBlobRecord blob,
      String contentType,
      Instant lastModified,
      boolean headOnly,
      String path,
      String contentDisposition) {
    if (blob == null) {
      throw new RepositoryExceptions.NotFoundException(path);
    }
    beforeRead(assetId, blob.id(), sourceRepositoryId);
    String etag = blob.sha1();
    if (headOnly) {
      return RepositoryResponse.noBody(200, blob.size(), contentType, etag, lastModified);
    }
    RepositoryResponse response = RepositoryResponse.ok(
        () -> blobStorageRegistry.forBlobStoreId(blob.blobStoreId()).get(
            BlobReferenceCodec.reference(blob.blobRef(), blob.objectKey(), blob.sha256(), blob.size()))
            .orElseThrow(() -> new RepositoryExceptions.NotFoundException(path)),
        blob.size(), contentType, etag, lastModified);
    return response.withHeader("Content-Disposition", dispositionHeader(contentDisposition));
  }

  private static String dispositionHeader(String contentDisposition) {
    String value = contentDisposition == null || contentDisposition.isBlank()
        ? "ATTACHMENT"
        : contentDisposition;
    return value.toLowerCase(Locale.ROOT);
  }

  void beforeRead(long assetId, long blobId, long sourceRepositoryId) {
    if (downloadPolicy != null && assetId != ContentView.NO_ASSET) {
      downloadPolicy.beforeReadFromRepository(assetId, blobId, sourceRepositoryId);
    }
  }

}
