package com.github.klboke.kkrepo.server.terraform;

import com.github.klboke.kkrepo.persistence.jdbc.api.AssetDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.AssetBlobRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.AssetRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.ComponentRecord;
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
import java.nio.file.Path;
import java.util.Map;
import java.util.Optional;
import org.springframework.stereotype.Component;

@Component
final class TerraformAssetSupport {
  private final AssetDao assets;
  private final BlobStorageRegistry storages;
  private final RawHostedService hosted;
  private final ArtifactDownloadPolicy downloadPolicy;

  TerraformAssetSupport(AssetDao assets, BlobStorageRegistry storages, RawHostedService hosted) {
    this(assets, storages, hosted, null);
  }

  @org.springframework.beans.factory.annotation.Autowired
  TerraformAssetSupport(
      AssetDao assets,
      BlobStorageRegistry storages,
      RawHostedService hosted,
      ArtifactDownloadPolicy downloadPolicy) {
    this.assets = assets;
    this.storages = storages;
    this.hosted = hosted;
    this.downloadPolicy = downloadPolicy;
  }

  void store(RepositoryRuntime runtime, String path, InputStream body, String contentType,
      Map<String, ?> attributes, String actor, String ip) {
    hosted.putInternal(runtime, path, body, contentType, attributes, actor, ip);
  }

  void storeUnindexed(RepositoryRuntime runtime, String path, InputStream body, String contentType,
      Map<String, ?> attributes, String actor, String ip) {
    hosted.putInternalUnindexed(runtime, path, body, contentType, attributes, actor, ip);
  }

  void storeWithComponent(
      RepositoryRuntime runtime,
      String path,
      InputStream body,
      String contentType,
      Map<String, ?> attributes,
      String actor,
      String ip,
      ComponentRecord component) {
    hosted.putInternalWithComponent(
        runtime, path, body, contentType, attributes, actor, ip, component);
  }

  void storeUnindexedFile(
      RepositoryRuntime runtime,
      String path,
      Path file,
      String contentType,
      Map<String, ?> attributes,
      String actor,
      String ip) {
    hosted.putInternalUnindexedFile(runtime, path, file, contentType, attributes, actor, ip);
  }

  void storeWithComponentFile(
      RepositoryRuntime runtime,
      String path,
      Path file,
      String contentType,
      Map<String, ?> attributes,
      String actor,
      String ip,
      ComponentRecord component) {
    hosted.putInternalWithComponentFile(
        runtime, path, file, contentType, attributes, actor, ip, component);
  }

  void storeBytes(RepositoryRuntime runtime, String path, byte[] body, String contentType,
      Map<String, ?> attributes) {
    storeUnindexed(
        runtime, path, new ByteArrayInputStream(body), contentType, attributes, "terraform", null);
  }

  void delete(RepositoryRuntime runtime, String path) {
    hosted.deleteInternal(runtime, path);
  }

  Optional<AssetRecord> find(RepositoryRuntime runtime, String path) {
    return assets.findAssetByPath(runtime.id(), path);
  }

  java.util.List<AssetRecord> list(RepositoryRuntime runtime, String prefix) {
    return assets.listAssetsByPrefix(runtime.id(), prefix);
  }

  java.util.Set<String> findExistingPaths(RepositoryRuntime runtime, java.util.Collection<String> paths) {
    return assets.findExistingAssetPaths(runtime.id(), paths);
  }

  AssetBlobRecord blob(AssetRecord asset) {
    return asset.assetBlobId() == null ? null : assets.findBlobById(asset.assetBlobId()).orElse(null);
  }

  byte[] bytes(RepositoryRuntime runtime, String path) {
    AssetRecord asset = find(runtime, path).orElseThrow(() -> notFound(path));
    AssetBlobRecord blob = blob(asset);
    if (blob == null) throw notFound(path);
    try (InputStream in = storages.forBlobStoreId(blob.blobStoreId()).get(
        BlobReferenceCodec.reference(blob.blobRef(), blob.objectKey(), blob.sha256(), blob.size()))
        .orElseThrow(() -> notFound(path))) {
      return in.readAllBytes();
    } catch (IOException e) {
      throw new RepositoryExceptions.BadUpstreamException("Failed reading Terraform asset " + path, e);
    }
  }

  RepositoryResponse serve(RepositoryRuntime runtime, String path, boolean headOnly) {
    AssetRecord asset = find(runtime, path).orElseThrow(() -> notFound(path));
    AssetBlobRecord blob = blob(asset);
    if (blob == null) throw notFound(path);
    if (downloadPolicy != null) {
      downloadPolicy.beforeReadFromRepository(asset.id(), blob.id(), asset.repositoryId());
    }
    var ref = BlobReferenceCodec.reference(blob.blobRef(), blob.objectKey(), blob.sha256(), blob.size());
    var storage = storages.forBlobStoreId(blob.blobStoreId());
    if (storage.stat(ref).isEmpty()) throw notFound(path);
    return headOnly
        ? RepositoryResponse.noBody(200, blob.size(), asset.contentType(), blob.sha1(), asset.lastUpdatedAt())
        : RepositoryResponse.ok(() -> storage.get(ref).orElseThrow(() -> notFound(path)),
            blob.size(), asset.contentType(), blob.sha1(), asset.lastUpdatedAt());
  }

  private static RepositoryExceptions.NotFoundException notFound(String path) {
    return new RepositoryExceptions.NotFoundException(path);
  }
}
