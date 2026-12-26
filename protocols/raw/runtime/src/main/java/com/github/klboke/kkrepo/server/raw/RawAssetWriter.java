package com.github.klboke.kkrepo.server.raw;

import com.github.klboke.kkrepo.core.BlobReference;
import com.github.klboke.kkrepo.core.BlobStorage;
import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.persistence.jdbc.api.AssetDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.BrowseNodeDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.ComponentDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.AssetBlobRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.AssetRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.ComponentRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.PersistenceHashes;
import com.github.klboke.kkrepo.server.blob.BlobReferenceCodec;
import com.github.klboke.kkrepo.server.blob.BufferedUpload;
import com.github.klboke.kkrepo.server.blob.TempBlobFiles;
import com.github.klboke.kkrepo.server.blob.BlobTransactionCleanup;
import com.github.klboke.kkrepo.server.cache.AssetMetadataCache;
import com.github.klboke.kkrepo.server.cache.NexusLikeCacheInfo;
import com.github.klboke.kkrepo.server.runtime.RepositoryExceptions;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import com.github.klboke.kkrepo.server.runtime.proxy.UpstreamBodyReadException;
import com.github.klboke.kkrepo.server.transaction.TransientTransactionRetry;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@Component
class RawAssetWriter {
  private final AssetDao assetDao;
  private final ComponentDao componentDao;
  private final BrowseNodeDao browseNodeDao;
  private final AssetMetadataCache assetMetadataCache;
  private final TransientTransactionRetry transactionRetry;

  RawAssetWriter(AssetDao assetDao, ComponentDao componentDao, BrowseNodeDao browseNodeDao,
      AssetMetadataCache assetMetadataCache, TransientTransactionRetry transactionRetry) {
    this.assetDao = assetDao;
    this.componentDao = componentDao;
    this.browseNodeDao = browseNodeDao;
    this.assetMetadataCache = assetMetadataCache;
    this.transactionRetry = transactionRetry;
  }

  record Stored(AssetRecord asset, AssetBlobRecord blob, Digests digests, boolean created, Path responseFile) {
    InputStream openBody() {
      return TempBlobFiles.openDeleteOnClose(responseFile);
    }

    void discardBody() {
      TempBlobFiles.deleteQuietly(responseFile);
    }
  }

  record Digests(String md5, String sha1, String sha256, String sha512, long size) {
  }

  enum OnConflict {
    REPLACE, KEEP, REJECT;

    static OnConflict internal(boolean replace) {
      return replace ? REPLACE : KEEP;
    }

    void check(String path) {
      if (this == REJECT) {
        // Roll back a losing upload before its unreferenced storage object is removed.
        throw new RepositoryExceptions.WritePolicyDenied("Write policy ALLOW_ONCE forbids overwriting " + path);
      }
    }
  }

  Stored write(
      RepositoryRuntime runtime,
      BlobStorage storage,
      long blobStoreId,
      String path,
      InputStream body,
      String contentTypeHint,
      Map<String, ?> extraBlobAttributes,
      String createdBy,
      String createdByIp) {
    return write(runtime, storage, blobStoreId, path, body, contentTypeHint,
        extraBlobAttributes, createdBy, createdByIp, ComponentBinding.perAsset(), false);
  }

  Stored write(
      RepositoryRuntime runtime,
      BlobStorage storage,
      long blobStoreId,
      String path,
      InputStream body,
      String contentTypeHint,
      Map<String, ?> extraBlobAttributes,
      String createdBy,
      String createdByIp,
      boolean keepResponseFile) {
    return write(runtime, storage, blobStoreId, path, body, contentTypeHint,
        extraBlobAttributes, createdBy, createdByIp, ComponentBinding.perAsset(), keepResponseFile);
  }

  /**
   * Stores staged bytes and their blob row without creating a live asset, component, or Browse
   * node. The caller must publish blob ownership in the same transaction.
   */
  AssetBlobRecord storeStagedBlob(
      RepositoryRuntime runtime,
      BlobStorage storage,
      long blobStoreId,
      String path,
      InputStream body,
      String contentTypeHint,
      Map<String, ?> extraBlobAttributes,
      String createdBy,
      String createdByIp) {
    DigestedUpload upload = uploadWithDigests(
        runtime, storage, blobStoreId, path, body, extraBlobAttributes);
    try {
      AssetBlobRecord blob = executePersist(
          "Store staged blob " + runtime.name() + "/" + path,
          () -> persistStagedBlob(
              blobStoreId, upload, contentTypeHint, extraBlobAttributes, createdBy, createdByIp));
      cleanupUnusedUploadedBlob(storage, blobStoreId, upload, blob);
      TempBlobFiles.deleteQuietly(upload.tempFile());
      return blob;
    } catch (RuntimeException error) {
      cleanupUploadedBlob(storage, blobStoreId, upload);
      TempBlobFiles.deleteQuietly(upload.tempFile());
      throw error;
    }
  }

  /**
   * Stores staged bytes from an already materialized file without creating live rows. Used by
   * format adapters that must inspect the payload before publishing it.
   */
  AssetBlobRecord storeStagedBlobFile(
      RepositoryRuntime runtime,
      BlobStorage storage,
      long blobStoreId,
      String path,
      Path file,
      String contentTypeHint,
      Map<String, ?> extraBlobAttributes,
      String createdBy,
      String createdByIp) {
    BufferedUpload.Digests computed;
    try {
      computed = BufferedUpload.inspect(file, BufferedUpload.Checksums.WITH_SHA512);
    } catch (IOException e) {
      throw new java.io.UncheckedIOException("Failed to digest raw file " + path, e);
    }
    DigestedUpload upload = uploadBuffered(
        runtime, storage, blobStoreId, path, new BufferedUpload(file, computed),
        extraBlobAttributes, null);
    try {
      return executePersist(
          "Store staged file blob " + runtime.name() + "/" + path,
          () -> persistStagedBlob(
              blobStoreId, upload, contentTypeHint, extraBlobAttributes, createdBy, createdByIp));
    } catch (RuntimeException error) {
      cleanupUploadedBlob(storage, blobStoreId, upload);
      throw error;
    }
  }

  /**
   * Links an existing blob as a hidden, component-less live asset during promotion.
   */
  void linkExistingBlobUnindexed(
      RepositoryRuntime runtime,
      BlobStorage storage,
      long blobStoreId,
      String path,
      AssetBlobRecord blob,
      String contentTypeHint,
      String createdBy,
      String createdByIp) {
    if (blob == null || blob.id() == null || blob.blobStoreId() != blobStoreId) {
      throw new IllegalArgumentException("An existing blob from the repository blob store is required");
    }
    String sha512 = blob.attributes() == null
        ? "" : String.valueOf(blob.attributes().getOrDefault("sha512", ""));
    Digests digests = new Digests(blob.md5(), blob.sha1(), blob.sha256(), sha512, blob.size());
    DigestedUpload upload = new DigestedUpload(
        BlobReferenceCodec.reference(
            blob.blobRef(), blob.objectKey(), blob.sha256(), blob.size()),
        digests,
        null,
        false);
    executePersist(
        "Link existing unindexed blob " + runtime.name() + "/" + path,
        () -> persist(
            runtime, storage, blobStoreId, path, upload, contentTypeHint, Map.of(),
            createdBy, createdByIp, ComponentBinding.none(), Map.of(), null, null, OnConflict.REPLACE));
  }

  private AssetBlobRecord persistStagedBlob(
      long blobStoreId,
      DigestedUpload upload,
      String contentTypeHint,
      Map<String, ?> extraBlobAttributes,
      String createdBy,
      String createdByIp) {
    Instant now = Instant.now();
    String contentType = contentTypeHint == null || contentTypeHint.isBlank()
        ? MediaType.APPLICATION_OCTET_STREAM_VALUE
        : contentTypeHint;
    BlobReference ref = upload.reference();
    Digests digests = upload.digests();
    String blobRef = BlobReferenceCodec.format(ref);
    Map<String, Object> blobAttrs = new LinkedHashMap<>();
    blobAttrs.put("sha512", digests.sha512());
    if (extraBlobAttributes != null) {
      extraBlobAttributes.forEach((key, value) -> {
        if (value != null) blobAttrs.put(key, value);
      });
    }
    AssetBlobRecord persisted = reusableBlob(
            blobStoreId, digests.sha256(), digests.size(), extraBlobAttributes)
        .orElse(null);
    if (persisted == null) {
      persisted = assetDao.insertBlobOrFindExisting(new AssetBlobRecord(
          null,
          blobStoreId,
          blobRef,
          PersistenceHashes.blobRefHash(blobRef),
          ref.objectKey(),
          PersistenceHashes.objectKeyHash(ref.objectKey()),
          digests.sha1(),
          digests.sha256(),
          digests.md5(),
          digests.size(),
          contentType,
          createdBy,
          createdByIp,
          now,
          now,
          blobAttrs));
    }
    if (extraBlobAttributes != null && !extraBlobAttributes.isEmpty()) {
      // The row may already back live assets: add the staged attributes without dropping theirs.
      Map<String, Object> merged = new LinkedHashMap<>(persisted.attributes());
      merged.putAll(blobAttrs);
      if (!merged.equals(persisted.attributes())) {
        assetDao.updateBlobAttributes(persisted.id(), merged);
        persisted = persisted.withAttributes(merged);
      }
    }
    return persisted;
  }

  Stored writeUnindexed(
      RepositoryRuntime runtime,
      BlobStorage storage,
      long blobStoreId,
      String path,
      InputStream body,
      String contentTypeHint,
      Map<String, ?> extraBlobAttributes,
      String createdBy,
      String createdByIp,
      boolean keepResponseFile) {
    return write(runtime, storage, blobStoreId, path, body, contentTypeHint,
        extraBlobAttributes, createdBy, createdByIp, ComponentBinding.none(), keepResponseFile);
  }

  /**
   * Stores an unindexed protocol asset and reports whether this call created the path binding:
   * ALLOW_ONCE-style callers enforce their immutability policy atomically at this final binding
   * instead of pre-checking existence before reading the upload.
   */
  boolean writeUnindexedIfAbsent(
      RepositoryRuntime runtime,
      BlobStorage storage,
      long blobStoreId,
      String path,
      InputStream body,
      String contentTypeHint,
      Map<String, ?> extraBlobAttributes,
      String createdBy,
      String createdByIp) {
    DigestedUpload upload = uploadWithDigests(
        runtime, storage, blobStoreId, path, body, extraBlobAttributes);
    cleanupAfterRollback(storage, blobStoreId, upload);
    try {
      Stored stored = executePersist(
          "Persist raw asset " + runtime.name() + "/" + path,
          () -> persist(runtime, storage, blobStoreId, path, upload, contentTypeHint,
              extraBlobAttributes, createdBy, createdByIp, ComponentBinding.none(),
              Map.of(), null, null, OnConflict.KEEP));
      cleanupUnusedUploadedBlob(storage, blobStoreId, upload, stored.blob());
      TempBlobFiles.deleteQuietly(upload.tempFile());
      return stored.created();
    } catch (RuntimeException e) {
      cleanupUploadedBlob(storage, blobStoreId, upload);
      TempBlobFiles.deleteQuietly(upload.tempFile());
      throw e;
    }
  }

  Stored write(
      RepositoryRuntime runtime, BlobStorage storage, long blobStoreId, String path,
      InputStream body, String contentTypeHint, Map<String, ?> extraBlobAttributes,
      String createdBy, String createdByIp, Map<String, ?> assetAttributes) {
    return write(runtime, storage, blobStoreId, path, body, contentTypeHint, extraBlobAttributes,
        createdBy, createdByIp, ComponentBinding.perAsset(), false, path, assetAttributes);
  }

  /** Stores a protocol-owned asset without a component or any Browse node. */
  Stored writeHidden(
      RepositoryRuntime runtime,
      BlobStorage storage,
      long blobStoreId,
      String path,
      InputStream body,
      String contentTypeHint,
      Map<String, ?> extraBlobAttributes,
      String createdBy,
      String createdByIp,
      boolean keepResponseFile) {
    return write(runtime, storage, blobStoreId, path, body, contentTypeHint,
        extraBlobAttributes, createdBy, createdByIp, ComponentBinding.none(), keepResponseFile,
        null);
  }

  Stored writeWithComponent(
      RepositoryRuntime runtime,
      BlobStorage storage,
      long blobStoreId,
      String path,
      InputStream body,
      String contentTypeHint,
      Map<String, ?> extraBlobAttributes,
      String createdBy,
      String createdByIp,
      ComponentRecord component,
      boolean keepResponseFile) {
    return write(runtime, storage, blobStoreId, path, body, contentTypeHint,
        extraBlobAttributes, createdBy, createdByIp, ComponentBinding.explicit(component),
        keepResponseFile);
  }

  Stored writeWithComponentAtBrowsePath(
      RepositoryRuntime runtime,
      BlobStorage storage,
      long blobStoreId,
      String path,
      InputStream body,
      String contentTypeHint,
      Map<String, ?> extraBlobAttributes,
      String createdBy,
      String createdByIp,
      ComponentRecord component,
      String browsePath,
      boolean keepResponseFile) {
    return write(runtime, storage, blobStoreId, path, body, contentTypeHint,
        extraBlobAttributes, createdBy, createdByIp, ComponentBinding.explicit(component),
        keepResponseFile, browsePath);
  }

  /**
   * Publishes immutable protocol content only after its expected full-file identity has passed.
   * A losing replica never replaces the winner's canonical asset binding.
   */
  Stored writeVerifiedWithComponentAtBrowsePathIfAbsent(
      RepositoryRuntime runtime,
      BlobStorage storage,
      long blobStoreId,
      String path,
      InputStream body,
      String contentTypeHint,
      Map<String, ?> extraBlobAttributes,
      Map<String, ?> assetAttributes,
      String createdBy,
      String createdByIp,
      ComponentRecord component,
      String browsePath,
      Long expectedSize,
      String expectedSha256,
      String expectedGitOid) {
    DigestedUpload upload = uploadWithDigests(
        runtime, storage, blobStoreId, path, body, extraBlobAttributes);
    cleanupAfterRollback(storage, blobStoreId, upload);
    try {
      if (expectedSize != null && expectedSize.longValue() != upload.digests().size()) {
        throw new IllegalArgumentException(
            "Protocol content size mismatch for " + path + ": expected " + expectedSize
                + ", got " + upload.digests().size());
      }
      if (expectedSha256 != null && !expectedSha256.isBlank()
          && !expectedSha256.equalsIgnoreCase(upload.digests().sha256())) {
        throw new IllegalArgumentException("Protocol content SHA-256 mismatch for " + path);
      }
      if (expectedGitOid != null && !expectedGitOid.isBlank()
          && !expectedGitOid.equalsIgnoreCase(gitBlobOid(
              upload.tempFile(), upload.digests().size(), expectedGitOid.length()))) {
        throw new IllegalArgumentException("Protocol Git blob OID mismatch for " + path);
      }
      Stored stored = executePersist(
          "Persist immutable protocol asset " + runtime.name() + "/" + path,
          () -> persist(
              runtime, storage, blobStoreId, path, upload, contentTypeHint,
              extraBlobAttributes, createdBy, createdByIp,
              ComponentBinding.existing(component), assetAttributes, upload.tempFile(), browsePath,
              OnConflict.KEEP));
      cleanupUnusedUploadedBlob(storage, blobStoreId, upload, stored.blob());
      return stored;
    } catch (RuntimeException error) {
      cleanupUploadedBlob(storage, blobStoreId, upload);
      TempBlobFiles.deleteQuietly(upload.tempFile());
      throw error;
    }
  }

  Stored writeFile(
      RepositoryRuntime runtime,
      BlobStorage storage,
      long blobStoreId,
      String path,
      Path file,
      String contentTypeHint,
      Map<String, ?> extraBlobAttributes,
      String createdBy,
      String createdByIp,
      ComponentRecord component) {
    return writeFileAtBrowsePath(
        runtime, storage, blobStoreId, path, file, contentTypeHint, extraBlobAttributes,
        createdBy, createdByIp, component, path);
  }

  Stored writeFileAtBrowsePath(
      RepositoryRuntime runtime,
      BlobStorage storage,
      long blobStoreId,
      String path,
      Path file,
      String contentTypeHint,
      Map<String, ?> extraBlobAttributes,
      String createdBy,
      String createdByIp,
      ComponentRecord component,
      String browsePath) {
    return writeFileAtBrowsePath(
        runtime, storage, blobStoreId, path, file, contentTypeHint, extraBlobAttributes,
        createdBy, createdByIp, component, browsePath, true);
  }

  /**
   * Writes an immutable protocol asset without ever replacing a row that already owns the path.
   * The database path uniqueness constraint decides concurrent races; the losing upload reuses the
   * winning asset and its blob instead of rebinding that asset to newly uploaded bytes.
   */
  Stored writeFileAtBrowsePathIfAbsent(
      RepositoryRuntime runtime,
      BlobStorage storage,
      long blobStoreId,
      String path,
      Path file,
      String contentTypeHint,
      Map<String, ?> extraBlobAttributes,
      String createdBy,
      String createdByIp,
      ComponentRecord component,
      String browsePath) {
    return writeFileAtBrowsePath(
        runtime, storage, blobStoreId, path, file, contentTypeHint, extraBlobAttributes,
        createdBy, createdByIp, component, browsePath, false);
  }

  Stored linkExistingBlobAtBrowsePathIfAbsent(
      RepositoryRuntime runtime,
      BlobStorage storage,
      long blobStoreId,
      String path,
      AssetBlobRecord blob,
      String contentTypeHint,
      String createdBy,
      String createdByIp,
      ComponentRecord component,
      String browsePath) {
    return linkExistingBlobAtBrowsePath(
        runtime, storage, blobStoreId, path, blob, contentTypeHint, createdBy, createdByIp,
        component, browsePath, false);
  }

  Stored linkExistingBlobAtBrowsePath(
      RepositoryRuntime runtime,
      BlobStorage storage,
      long blobStoreId,
      String path,
      AssetBlobRecord blob,
      String contentTypeHint,
      String createdBy,
      String createdByIp,
      ComponentRecord component,
      String browsePath) {
    return linkExistingBlobAtBrowsePath(
        runtime, storage, blobStoreId, path, blob, contentTypeHint, createdBy, createdByIp,
        component, browsePath, true);
  }

  private Stored linkExistingBlobAtBrowsePath(
      RepositoryRuntime runtime,
      BlobStorage storage,
      long blobStoreId,
      String path,
      AssetBlobRecord blob,
      String contentTypeHint,
      String createdBy,
      String createdByIp,
      ComponentRecord component,
      String browsePath,
      boolean replaceExisting) {
    if (blob == null || blob.id() == null || blob.blobStoreId() != blobStoreId) {
      throw new IllegalArgumentException("An existing blob from the repository blob store is required");
    }
    String sha512 = blob.attributes() == null
        ? "" : String.valueOf(blob.attributes().getOrDefault("sha512", ""));
    Digests digests = new Digests(blob.md5(), blob.sha1(), blob.sha256(), sha512, blob.size());
    DigestedUpload upload = new DigestedUpload(
        BlobReferenceCodec.reference(
            blob.blobRef(), blob.objectKey(), blob.sha256(), blob.size()),
        digests,
        null,
        false);
    return executePersist(
        "Link existing raw blob " + runtime.name() + "/" + path,
        () -> persist(
            runtime, storage, blobStoreId, path, upload, contentTypeHint, Map.of(),
            createdBy, createdByIp, ComponentBinding.explicit(component), Map.of(), null,
            browsePath, OnConflict.internal(replaceExisting)));
  }

  private Stored writeFileAtBrowsePath(
      RepositoryRuntime runtime,
      BlobStorage storage,
      long blobStoreId,
      String path,
      Path file,
      String contentTypeHint,
      Map<String, ?> extraBlobAttributes,
      String createdBy,
      String createdByIp,
      ComponentRecord component,
      String browsePath,
      boolean replaceExisting) {
    BufferedUpload.Digests digests;
    try {
      digests = BufferedUpload.inspect(file, BufferedUpload.Checksums.WITH_SHA512);
    } catch (IOException e) {
      throw new java.io.UncheckedIOException("Failed to digest raw file " + path, e);
    }
    return writeBuffered(runtime, storage, blobStoreId, path, new BufferedUpload(file, digests),
        contentTypeHint, extraBlobAttributes, createdBy, createdByIp, component, browsePath,
        OnConflict.internal(replaceExisting), Map.of());
  }

  /** The caller retains ownership of the staged file. */
  Stored writeBuffered(RepositoryRuntime runtime, BlobStorage storage, long blobStoreId,
      String path, BufferedUpload buffered, String contentTypeHint, Map<String, ?> extraBlobAttributes,
      String createdBy, String createdByIp, ComponentRecord component, String browsePath,
      OnConflict onConflict, Map<String, ?> assetAttributes) {
    DigestedUpload upload = uploadBuffered(
        runtime, storage, blobStoreId, path, buffered, extraBlobAttributes, null);
    cleanupAfterRollback(storage, blobStoreId, upload);
    try {
      Stored stored = executePersist(
          "Persist raw asset " + runtime.name() + "/" + path,
          () -> persist(runtime, storage, blobStoreId, path, upload, contentTypeHint,
              extraBlobAttributes, createdBy, createdByIp,
              component == null ? ComponentBinding.none() : ComponentBinding.explicit(component),
              assetAttributes, null, browsePath, onConflict));
      cleanupUnusedUploadedBlob(storage, blobStoreId, upload, stored.blob());
      return stored;
    } catch (RuntimeException e) {
      cleanupUploadedBlob(storage, blobStoreId, upload);
      throw e;
    }
  }

  private Stored write(
      RepositoryRuntime runtime,
      BlobStorage storage,
      long blobStoreId,
      String path,
      InputStream body,
      String contentTypeHint,
      Map<String, ?> extraBlobAttributes,
      String createdBy,
      String createdByIp,
      ComponentBinding componentBinding,
      boolean keepResponseFile) {
    return write(
        runtime, storage, blobStoreId, path, body, contentTypeHint, extraBlobAttributes,
        createdBy, createdByIp, componentBinding, keepResponseFile, path);
  }

  private Stored write(
      RepositoryRuntime runtime,
      BlobStorage storage,
      long blobStoreId,
      String path,
      InputStream body,
      String contentTypeHint,
      Map<String, ?> extraBlobAttributes,
      String createdBy,
      String createdByIp,
      ComponentBinding componentBinding,
      boolean keepResponseFile,
      String browsePath) {
    return write(runtime, storage, blobStoreId, path, body, contentTypeHint, extraBlobAttributes,
        createdBy, createdByIp, componentBinding, keepResponseFile, browsePath, Map.of());
  }

  private Stored write(
      RepositoryRuntime runtime, BlobStorage storage, long blobStoreId, String path,
      InputStream body, String contentTypeHint, Map<String, ?> extraBlobAttributes,
      String createdBy, String createdByIp, ComponentBinding componentBinding,
      boolean keepResponseFile, String browsePath, Map<String, ?> assetAttributes) {
    DigestedUpload upload = uploadWithDigests(runtime, storage, blobStoreId, path, body, extraBlobAttributes);
    cleanupAfterRollback(storage, blobStoreId, upload);
    try {
      Stored stored = executePersist(
          "Persist raw asset " + runtime.name() + "/" + path,
          () -> persist(runtime, storage, blobStoreId, path, upload, contentTypeHint,
              extraBlobAttributes, createdBy, createdByIp, componentBinding,
              assetAttributes, keepResponseFile ? upload.tempFile() : null, browsePath, OnConflict.REPLACE));
      cleanupUnusedUploadedBlob(storage, blobStoreId, upload, stored.blob());
      if (!keepResponseFile) {
        TempBlobFiles.deleteQuietly(upload.tempFile());
      }
      return stored;
    } catch (RuntimeException e) {
      cleanupUploadedBlob(storage, blobStoreId, upload);
      TempBlobFiles.deleteQuietly(upload.tempFile());
      throw e;
    }
  }

  private <T> T executePersist(String operation, java.util.function.Supplier<T> callback) {
    if (transactionRetry == null) {
      return callback.get();
    }
    return transactionRetry.executeIfNoTransaction(operation, callback);
  }

  int deleteAsset(RepositoryRuntime runtime, BlobStorage storage, String path) {
    return executePersist("raw-delete", () -> {
      Optional<AssetRecord> existing = assetDao.findAssetByPath(runtime.id(), path);
      if (existing.isEmpty()) {
        return 0;
      }
      AssetRecord asset = existing.get();
      Long componentId = asset.componentId();
      int deleted = deleteOne(asset);
      if (deleted == 0) {
        return 0;
      }
      if (componentId != null) {
        componentDao.deleteIfNoAssets(componentId);
      }
      return 1;
    });
  }

  int deleteAssetById(RepositoryRuntime runtime, long assetId) {
    return executePersist("raw-delete-by-id", () -> {
      Optional<AssetRecord> existing = assetDao.findAssetById(assetId)
          .filter(asset -> asset.repositoryId() == runtime.id()
              && asset.format() == runtime.format());
      if (existing.isEmpty()) {
        return 0;
      }
      AssetRecord asset = existing.orElseThrow();
      Long componentId = asset.componentId();
      int deleted = deleteOne(asset);
      if (deleted == 0) {
        return 0;
      }
      if (componentId != null) {
        componentDao.deleteIfNoAssets(componentId);
      }
      return 1;
    });
  }

  private Stored persist(
      RepositoryRuntime runtime,
      BlobStorage storage,
      long blobStoreId,
      String path,
      DigestedUpload upload,
      String contentTypeHint,
      Map<String, ?> extraBlobAttributes,
      String createdBy,
      String createdByIp,
      ComponentBinding componentBinding,
      Map<String, ?> extraAssetAttributes,
      Path responseFile,
      String browsePath,
      OnConflict onConflict) {
    com.github.klboke.kkrepo.server.proxy.ProxyCachePublication.check(runtime, path);
    Instant now = Instant.now();
    String contentType = contentTypeHint == null || contentTypeHint.isBlank()
        ? MediaType.APPLICATION_OCTET_STREAM_VALUE
        : contentTypeHint;
    BlobReference ref = upload.reference();
    Digests digests = upload.digests();
    String blobRef = BlobReferenceCodec.format(ref);
    LinkedHashMap<String, Object> mergedAssetAttributes = new LinkedHashMap<>();
    mergedAssetAttributes.put("path", path);
    if (extraAssetAttributes != null) {
      extraAssetAttributes.forEach((key, value) -> {
        if (key != null && value != null) mergedAssetAttributes.put(key, value);
      });
    }
    // Verification is per repository and path. Never attach it to a deduplicated blob.
    NexusLikeCacheInfo verification = extraBlobAttributes != null
        && extraBlobAttributes.get(NexusLikeCacheInfo.ATTR_CACHE) instanceof NexusLikeCacheInfo info ? info : null;
    Map<String, Object> assetAttrs = verification == null ? Map.copyOf(mergedAssetAttributes)
        : NexusLikeCacheInfo.applyToAttributes(mergedAssetAttributes, verification);

    Optional<AssetRecord> existing = assetDao.findAssetByPath(runtime.id(), path);
    if (existing.isPresent() && onConflict != OnConflict.REPLACE) {
      onConflict.check(path);
      AssetRecord prior = existing.orElseThrow();
      if (!sameAssetAttributes(assetAttrs, prior.attributes())) {
        assetDao.updateAssetAttributes(prior.id(), assetAttrs);
        assetMetadataCache.evictAfterCommit(runtime.id(), path);
        prior = new AssetRecord(
            prior.id(), prior.repositoryId(), prior.componentId(), prior.assetBlobId(),
            prior.format(), prior.path(), prior.pathHash(), prior.name(), prior.kind(),
            prior.contentType(), prior.size(), prior.lastDownloadedAt(), prior.lastUpdatedAt(),
            assetAttrs);
      }
      return existingAsset(prior, upload.digests(), responseFile);
    }
    Long previousComponentId = existing.map(AssetRecord::componentId).orElse(null);
    Long previousBlobId = existing.map(AssetRecord::assetBlobId).orElse(null);
    AssetBlobRecord previousBlob = previousBlobId == null
        ? null
        : assetDao.findBlobById(previousBlobId).orElse(null);

    Map<String, Object> blobAttrs = new LinkedHashMap<>();
    if (digests.sha512() != null && !digests.sha512().isBlank()) {
      blobAttrs.put("sha512", digests.sha512());
    }
    if (extraBlobAttributes != null) {
      extraBlobAttributes.forEach((key, value) -> {
        if (value != null && value != verification) blobAttrs.put(key, value);
      });
    }
    AssetBlobRecord persistedBlob = reusableBlob(blobStoreId, digests.sha256(), digests.size(), extraBlobAttributes)
        .orElse(null);
    if (persistedBlob == null) {
      AssetBlobRecord blobRecord = new AssetBlobRecord(
          null,
          blobStoreId,
          blobRef,
          PersistenceHashes.blobRefHash(blobRef),
          ref.objectKey(),
          PersistenceHashes.objectKeyHash(ref.objectKey()),
          digests.sha1(),
          digests.sha256(),
          digests.md5(),
          digests.size(),
          contentType,
          createdBy,
          createdByIp,
          now,
          now,
          blobAttrs);
      persistedBlob = assetDao.insertBlobOrFindExisting(blobRecord);
    }
    long blobId = persistedBlob.id();
    Map<String, Object> mergedBlobAttributes = new LinkedHashMap<>(persistedBlob.attributes());
    mergedBlobAttributes.putAll(blobAttrs);
    if (!mergedBlobAttributes.equals(persistedBlob.attributes())) {
      assetDao.updateBlobAttributes(blobId, mergedBlobAttributes);
      persistedBlob = persistedBlob.withAttributes(mergedBlobAttributes);
    }

    Long componentId = componentId(runtime, path, now, componentBinding);
    AssetRecord persistedAsset;
    boolean created;
    if (existing.isPresent()) {
      AssetRecord prior = existing.get();
      persistedAsset = updateExistingAsset(prior, componentId, blobId, contentType,
          digests.size(), now, assetAttrs);
      created = false;
    } else {
      AssetRecord record = new AssetRecord(
          null,
          runtime.id(),
          componentId,
          blobId,
          runtime.format(),
          path,
          PersistenceHashes.pathHash(path),
          fileName(path),
          runtime.format().id(),
          contentType,
          digests.size(),
          null,
          now,
          assetAttrs);
      OptionalLong insertedAssetId = assetDao.tryInsertAsset(record);
      if (insertedAssetId.isPresent()) {
        long assetId = insertedAssetId.getAsLong();
        persistedAsset = new AssetRecord(
            assetId, record.repositoryId(), record.componentId(), record.assetBlobId(),
            record.format(), record.path(), record.pathHash(), record.name(), record.kind(),
            record.contentType(), record.size(), record.lastDownloadedAt(), record.lastUpdatedAt(),
            record.attributes());
        created = true;
      } else {
        onConflict.check(path);
        AssetRecord prior = assetDao.findAssetByPath(runtime.id(), path)
            .orElseThrow(() -> new IllegalStateException(
                "Concurrent raw asset insert won but row is not visible for " + runtime.name() + "/" + path));
        if (onConflict == OnConflict.KEEP) {
          assetDao.markBlobDeletedIfUnreferenced(blobId, "immutable asset insert lost");
          if (componentId != null && !componentId.equals(prior.componentId())) {
            componentDao.deleteIfNoAssets(componentId);
          }
          return existingAsset(prior, digests, responseFile);
        }
        previousComponentId = prior.componentId();
        previousBlob = prior.assetBlobId() == null ? null : assetDao.findBlobById(prior.assetBlobId()).orElse(null);
        persistedAsset = updateExistingAsset(prior, componentId, blobId, contentType,
            digests.size(), now, assetAttrs);
        created = false;
      }
    }

    if (previousBlob != null && previousBlob.id() != null && previousBlob.id() != blobId) {
      assetDao.markBlobDeletedIfUnreferenced(previousBlob.id(), "asset replaced");
    }
    if (browsePath != null && !browsePath.isBlank()) {
      browseNodeDao.upsertPathAncestors(
          runtime.id(), browsePath, persistedAsset.id(), componentId);
    }
    if (previousComponentId != null && !previousComponentId.equals(componentId)) {
      componentDao.deleteIfNoAssets(previousComponentId);
    }
    assetMetadataCache.evictAfterCommit(runtime.id(), path);
    return new Stored(persistedAsset, persistedBlob, digests, created, responseFile);
  }

  private static boolean sameAssetAttributes(
      Map<String, Object> incoming, Map<String, Object> persisted) {
    if (persisted == null || incoming.size() != persisted.size()) return false;
    for (var entry : incoming.entrySet()) {
      Object value = entry.getValue();
      Object stored = persisted.get(entry.getKey());
      if (value.equals(stored)) continue;
      // JSON can round-trip a small Long (e.g. expectedSize) as an Integer.
      if (value instanceof Long l && stored instanceof Integer i && l.longValue() == i.longValue()) continue;
      if (value instanceof Integer i && stored instanceof Long l && i.longValue() == l.longValue()) continue;
      return false;
    }
    return true;
  }

  private Stored existingAsset(
      AssetRecord asset, Digests digests, Path responseFile) {
    AssetBlobRecord blob = asset.assetBlobId() == null
        ? null
        : assetDao.findBlobById(asset.assetBlobId()).orElse(null);
    return new Stored(asset, blob, digests, false, responseFile);
  }

  private AssetRecord updateExistingAsset(
      AssetRecord prior,
      Long componentId,
      long blobId,
      String contentType,
      long size,
      Instant lastUpdatedAt,
      Map<String, Object> attributes) {
    assetDao.updateAssetBlobBindingAndMetadata(
        prior.id(), componentId, blobId, prior.format().id(), contentType, size, lastUpdatedAt, attributes);
    return new AssetRecord(
        prior.id(), prior.repositoryId(), componentId, blobId, prior.format(), prior.path(),
        prior.pathHash(), prior.name(), prior.format().id(), contentType, size, prior.lastDownloadedAt(),
        lastUpdatedAt, attributes);
  }

  private long upsertComponent(RepositoryRuntime runtime, String path, Instant now) {
    String group = rawGroup(path);
    byte[] coordinate = PersistenceHashes.componentCoordinateHash(group, path, null);
    ComponentRecord rec = new ComponentRecord(
        null,
        runtime.id(),
        runtime.format(),
        group,
        path,
        null,
        runtime.format().id(),
        coordinate,
        Map.of("path", path),
        now);
    return componentDao.upsertReturningId(rec);
  }

  private Long componentId(
      RepositoryRuntime runtime,
      String path,
      Instant now,
      ComponentBinding binding) {
    return switch (binding.mode()) {
      case PER_ASSET -> upsertComponent(runtime, path, now);
      case NONE -> null;
      case EXPLICIT -> {
        ComponentRecord component = binding.component();
        if (component.repositoryId() != runtime.id() || component.format() != runtime.format()) {
          throw new IllegalArgumentException(
              "Explicit component must belong to the raw asset repository and format");
        }
        yield componentDao.upsertReturningId(component);
      }
      case EXISTING -> {
        ComponentRecord component = binding.component();
        if (component.id() == null || component.repositoryId() != runtime.id()
            || component.format() != runtime.format()) {
          throw new IllegalArgumentException(
              "Existing component must be persisted in the raw asset repository and format");
        }
        yield component.id();
      }
    };
  }

  private enum ComponentMode {
    PER_ASSET,
    NONE,
    EXPLICIT,
    EXISTING
  }

  private record ComponentBinding(ComponentMode mode, ComponentRecord component) {
    private static ComponentBinding perAsset() {
      return new ComponentBinding(ComponentMode.PER_ASSET, null);
    }

    private static ComponentBinding none() {
      return new ComponentBinding(ComponentMode.NONE, null);
    }

    private static ComponentBinding explicit(ComponentRecord component) {
      if (component == null) {
        throw new IllegalArgumentException("Explicit component is required");
      }
      return new ComponentBinding(ComponentMode.EXPLICIT, component);
    }

    private static ComponentBinding existing(ComponentRecord component) {
      if (component == null || component.id() == null) {
        throw new IllegalArgumentException("Persisted component is required");
      }
      return new ComponentBinding(ComponentMode.EXISTING, component);
    }
  }

  private record DigestedUpload(
      BlobReference reference,
      Digests digests,
      Path tempFile,
      boolean uploaded) {
  }

  RawHostedService.PreparedFile prepareFile(RepositoryRuntime runtime, BlobStorage storage,
      long blobStoreId, String path, Path file) {
    if (TransactionSynchronizationManager.isActualTransactionActive()) {
      throw new IllegalStateException("Prepare protocol files before starting a metadata transaction");
    }
    DigestedUpload upload;
    try {
      var computed = BufferedUpload.inspect(file, BufferedUpload.Checksums.WITH_SHA512);
      var digests = new Digests(computed.md5(), computed.sha1(), computed.sha256(),
          computed.sha512(), computed.size());
      upload = new DigestedUpload(storage.putFile(runtime.name(), path, file, computed.sha256()),
          digests, null, true);
    } catch (IOException error) {
      throw new java.io.UncheckedIOException(error);
    }
    return new RawHostedService.PreparedFile() {
      private boolean closed;

      @Override
      public boolean publish(RepositoryRuntime current, String assetPath, String actor, String remoteAddress,
          ComponentRecord component, String browsePath, boolean replaceExisting) {
        if (closed || !TransactionSynchronizationManager.isActualTransactionActive()) {
          throw new IllegalStateException("Prepared publication requires an active metadata transaction");
        }
        if (current.id() != runtime.id() || current.blobStoreId() != blobStoreId) {
          throw new IllegalStateException("Repository storage changed during upload");
        }
        return persist(current, storage, blobStoreId, assetPath, upload, "application/octet-stream",
            Map.of(), actor, remoteAddress, ComponentBinding.explicit(component), Map.of(), null,
            browsePath, OnConflict.internal(replaceExisting)).created();
      }

      @Override
      public void close() {
        if (!closed) {
          if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Release prepared files after the metadata transaction");
          }
          closed = true;
          cleanupUploadedBlob(storage, blobStoreId, upload);
        }
      }
    };
  }

  private DigestedUpload uploadWithDigests(
      RepositoryRuntime runtime,
      BlobStorage storage,
      long blobStoreId,
      String path,
      InputStream body,
      Map<String, ?> extraBlobAttributes) {
    Path tmp = null;
    try {
      BufferedUpload buffered = BufferedUpload.create(
          UpstreamBodyReadException.wrap(body), storage, "kkrepo-raw-",
          BufferedUpload.Checksums.WITH_SHA512);
      tmp = buffered.file();
      return uploadBuffered(runtime, storage, blobStoreId, path, buffered, extraBlobAttributes, tmp);
    } catch (RuntimeException | IOException e) {
      TempBlobFiles.deleteQuietly(tmp);
      if (e instanceof IOException io) {
        throw new IllegalStateException("Failed to buffer raw content for " + path, io);
      }
      throw (RuntimeException) e;
    }
  }

  private DigestedUpload uploadBuffered(RepositoryRuntime runtime, BlobStorage storage,
      long blobStoreId, String path, BufferedUpload buffered, Map<String, ?> extraBlobAttributes,
      Path ownedTempFile) {
    BufferedUpload.Digests computed = buffered.digests();
    Digests digests = new Digests(computed.md5(), computed.sha1(), computed.sha256(),
        computed.sha512(), computed.size());
    Optional<AssetBlobRecord> reusable =
        precheckedReusableBlob(blobStoreId, digests.sha256(), digests.size(), extraBlobAttributes);
    if (reusable.isPresent()) {
      AssetBlobRecord blob = reusable.get();
      return new DigestedUpload(
          BlobReferenceCodec.reference(blob.blobRef(), blob.objectKey(), blob.sha256(), blob.size()),
          digests, ownedTempFile, false);
    }
    BlobReference ref = storage.putFile(runtime.name(), path, buffered.file(), digests.sha256());
    return new DigestedUpload(ref, digests, ownedTempFile, true);
  }

  private void cleanupAfterRollback(BlobStorage storage, long blobStoreId, DigestedUpload upload) {
    if (!upload.uploaded() || !TransactionSynchronizationManager.isActualTransactionActive()
        || !TransactionSynchronizationManager.isSynchronizationActive()) {
      return;
    }
    TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
      @Override
      public void afterCompletion(int status) {
        if (status != STATUS_ROLLED_BACK) return;
        if (transactionRetry == null) {
          cleanupUploadedBlob(storage, blobStoreId, upload);
        } else {
          transactionRetry.execute("Clean up rolled back protocol upload", () -> {
            cleanupUploadedBlob(storage, blobStoreId, upload);
            return null;
          });
        }
      }
    });
  }

  private void cleanupUploadedBlob(BlobStorage storage, long blobStoreId, DigestedUpload upload) {
    if (upload == null || !upload.uploaded()) {
      return;
    }
    BlobTransactionCleanup.deleteIfUnreferenced(
        assetDao, storage, blobStoreId, upload.reference(), "raw metadata persist failure");
  }

  private void cleanupUnusedUploadedBlob(
      BlobStorage storage,
      long blobStoreId,
      DigestedUpload upload,
      AssetBlobRecord persistedBlob) {
    if (upload == null || !upload.uploaded()) {
      return;
    }
    BlobTransactionCleanup.deleteIfNotReferencedByMetadata(
        assetDao, storage, blobStoreId, upload.reference(),
        persistedBlob == null ? null : persistedBlob.objectKey(), "raw metadata reuse");
  }

  private Optional<AssetBlobRecord> reusableBlob(
      long blobStoreId,
      String sha256,
      long size,
      Map<String, ?> extraBlobAttributes) {
    if (extraBlobAttributes != null && !extraBlobAttributes.isEmpty()) {
      return assetDao.recoverDeletedBlobBySha256(blobStoreId, sha256, size);
    }
    return assetDao.findReusableBlobBySha256(blobStoreId, sha256, size);
  }

  private Optional<AssetBlobRecord> precheckedReusableBlob(
      long blobStoreId,
      String sha256,
      long size,
      Map<String, ?> extraBlobAttributes) {
    if (extraBlobAttributes != null && !extraBlobAttributes.isEmpty()) {
      return Optional.empty();
    }
    return assetDao.findReusableBlobBySha256(blobStoreId, sha256, size);
  }

  private int deleteOne(AssetRecord asset) {
    Long blobId = asset.assetBlobId();
    browseNodeDao.deleteByAssetId(asset.id());
    int deleted = assetDao.deleteAssetById(asset.id());
    if (deleted == 0) {
      return 0;
    }
    if (blobId != null) {
      assetDao.markBlobDeletedIfUnreferenced(blobId, "asset unlinked");
    }
    assetMetadataCache.evictAfterCommit(asset.repositoryId(), asset.path());
    return 1;
  }

  private static String rawGroup(String path) {
    int slash = path.lastIndexOf('/');
    if (slash <= 0) return "/";
    return "/" + path.substring(0, slash);
  }

  private static String fileName(String path) {
    int slash = path.lastIndexOf('/');
    return slash < 0 ? path : path.substring(slash + 1);
  }

  private static MessageDigest digest(String algorithm) {
    try {
      return MessageDigest.getInstance(algorithm);
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("Missing digest algorithm: " + algorithm, e);
    }
  }

  private static String gitBlobOid(Path file, long size, int expectedLength) {
    if (file == null || (expectedLength != 40 && expectedLength != 64)) {
      throw new IllegalArgumentException("Unsupported protocol Git blob OID");
    }
    MessageDigest digest = digest(expectedLength == 40 ? "SHA-1" : "SHA-256");
    digest.update(("blob " + size + "\0").getBytes(java.nio.charset.StandardCharsets.UTF_8));
    try (InputStream input = Files.newInputStream(file)) {
      byte[] buffer = new byte[64 * 1024];
      int read;
      while ((read = input.read(buffer)) >= 0) {
        if (read > 0) digest.update(buffer, 0, read);
      }
      return hex(digest.digest());
    } catch (IOException error) {
      throw new IllegalStateException("Unable to verify protocol Git blob identity", error);
    }
  }

  private static String hex(byte[] bytes) {
    return HexFormat.of().formatHex(bytes);
  }

}
