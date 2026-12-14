package com.github.klboke.kkrepo.server.composer;

import com.github.klboke.kkrepo.persistence.jdbc.api.AssetDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.AssetBlobRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.AssetRecord;
import com.github.klboke.kkrepo.server.blob.BlobReferenceCodec;
import com.github.klboke.kkrepo.server.runtime.BlobStorageRegistry;
import com.github.klboke.kkrepo.server.runtime.RepositoryExceptions;
import com.github.klboke.kkrepo.server.runtime.RepositoryResponse;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import com.github.klboke.kkrepo.server.raw.RawHostedService;
import com.github.klboke.kkrepo.server.securityscan.ArtifactDownloadPolicy;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import org.springframework.stereotype.Component;

@Component
final class ComposerAssetSupport {
  private final AssetDao assetDao;
  private final BlobStorageRegistry blobStorageRegistry;
  private final RawHostedService rawHosted;
  private final ArtifactDownloadPolicy downloadPolicy;

  ComposerAssetSupport(
      AssetDao assetDao,
      BlobStorageRegistry blobStorageRegistry,
      RawHostedService rawHosted) {
    this(assetDao, blobStorageRegistry, rawHosted, null);
  }

  @org.springframework.beans.factory.annotation.Autowired
  ComposerAssetSupport(
      AssetDao assetDao,
      BlobStorageRegistry blobStorageRegistry,
      RawHostedService rawHosted,
      ArtifactDownloadPolicy downloadPolicy) {
    this.assetDao = assetDao;
    this.blobStorageRegistry = blobStorageRegistry;
    this.rawHosted = rawHosted;
    this.downloadPolicy = downloadPolicy;
  }

  void storeBytes(
      RepositoryRuntime runtime,
      String path,
      byte[] bytes,
      String contentType,
      Map<String, ?> attributes) {
    store(runtime, path, new ByteArrayInputStream(bytes), contentType, attributes);
  }

  void store(
      RepositoryRuntime runtime,
      String path,
      InputStream body,
      String contentType,
      Map<String, ?> attributes) {
    store(runtime, path, body, contentType, attributes, "system", null);
  }

  void store(
      RepositoryRuntime runtime,
      String path,
      InputStream body,
      String contentType,
      Map<String, ?> attributes,
      String createdBy,
      String createdByIp) {
    rawHosted.putInternal(runtime, path, body, contentType, attributes, createdBy, createdByIp);
  }

  Optional<AssetRecord> find(RepositoryRuntime runtime, String path) {
    return assetDao.findAssetByPath(runtime.id(), path);
  }

  AssetBlobRecord blob(AssetRecord asset, String path) {
    if (asset.assetBlobId() == null) throw new RepositoryExceptions.NotFoundException(path);
    return assetDao.findBlobById(asset.assetBlobId())
        .orElseThrow(() -> new RepositoryExceptions.NotFoundException(path));
  }

  byte[] readBytes(RepositoryRuntime runtime, String path) {
    AssetRecord asset = find(runtime, path)
        .orElseThrow(() -> new RepositoryExceptions.NotFoundException(path));
    AssetBlobRecord blob = blob(asset, path);
    try (InputStream in = blobStorageRegistry.forBlobStoreId(blob.blobStoreId()).get(
        BlobReferenceCodec.reference(blob.blobRef(), blob.objectKey(), blob.sha256(), blob.size()))
        .orElseThrow(() -> new RepositoryExceptions.NotFoundException(path))) {
      return in.readAllBytes();
    } catch (IOException e) {
      throw new RepositoryExceptions.BadUpstreamException("Failed reading Composer asset " + path, e);
    }
  }

  RepositoryResponse serve(RepositoryRuntime runtime, String path, boolean headOnly) {
    AssetRecord asset = find(runtime, path)
        .orElseThrow(() -> new RepositoryExceptions.NotFoundException(path));
    AssetBlobRecord blob = blob(asset, path);
    if (downloadPolicy != null) {
      downloadPolicy.beforeReadFromRepository(asset.id(), blob.id(), asset.repositoryId());
    }
    var reference = BlobReferenceCodec.reference(blob.blobRef(), blob.objectKey(), blob.sha256(), blob.size());
    var storage = blobStorageRegistry.forBlobStoreId(blob.blobStoreId());
    if (storage.stat(reference).isEmpty()) throw new RepositoryExceptions.NotFoundException(path);
    if (headOnly) {
      return RepositoryResponse.noBody(200, blob.size(), asset.contentType(), blob.sha1(), asset.lastUpdatedAt());
    }
    return RepositoryResponse.ok(
        () -> storage.get(reference).orElseThrow(() -> new RepositoryExceptions.NotFoundException(path)),
        blob.size(), asset.contentType(), blob.sha1(), asset.lastUpdatedAt());
  }

  Instant lastModified(RepositoryRuntime runtime, String path) {
    return find(runtime, path).map(AssetRecord::lastUpdatedAt).orElse(null);
  }

  void delete(RepositoryRuntime runtime, String path) {
    rawHosted.deleteInternal(runtime, path);
  }
}
