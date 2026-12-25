package com.github.klboke.kkrepo.server.npm;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.klboke.kkrepo.core.BlobReference;
import com.github.klboke.kkrepo.core.BlobStorage;
import com.github.klboke.kkrepo.persistence.jdbc.api.AssetDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.AssetBlobRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.AssetRecord;
import com.github.klboke.kkrepo.protocol.npm.NpmMetadata;
import com.github.klboke.kkrepo.protocol.npm.NpmPackageId;
import com.github.klboke.kkrepo.protocol.npm.NpmPath;
import com.github.klboke.kkrepo.protocol.npm.NpmPathParser;
import com.github.klboke.kkrepo.server.cache.AssetMetadataCache;
import com.github.klboke.kkrepo.server.cache.CachedAssetMetadata;
import com.github.klboke.kkrepo.server.blob.BlobReferenceCodec;
import com.github.klboke.kkrepo.server.runtime.BlobStorageRegistry;
import com.github.klboke.kkrepo.server.runtime.RepositoryResponse;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import com.github.klboke.kkrepo.server.runtime.RepositoryReadPolicy;
import com.github.klboke.kkrepo.server.transaction.TransientTransactionRetry;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;
import org.apache.commons.compress.compressors.gzip.GzipCompressorInputStream;
import org.apache.maven.artifact.versioning.ComparableVersion;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;

@Service
public class NpmHostedService {
  private static final TypeReference<LinkedHashMap<String, Object>> MAP_TYPE = new TypeReference<>() {};

  private final AssetDao assetDao;
  private final BlobStorageRegistry blobStorageRegistry;
  private final NpmAssetWriter writer;
  private final ObjectMapper mapper;
  private final AssetMetadataCache assetMetadataCache;
  private final RepositoryReadPolicy downloadPolicy;
  private final NpmPublishParser publishParser;
  private final TransientTransactionRetry publicationRetry;

  private record PublishWritePlan(Optional<Map<String, Object>> existingPackageRoot, String effectiveRevision) {}

  public NpmHostedService(
      AssetDao assetDao,
      BlobStorageRegistry blobStorageRegistry,
      NpmAssetWriter writer,
      ObjectMapper mapper,
      AssetMetadataCache assetMetadataCache) {
    this(assetDao, blobStorageRegistry, writer, mapper, assetMetadataCache, null);
  }

  public NpmHostedService(
      AssetDao assetDao,
      BlobStorageRegistry blobStorageRegistry,
      NpmAssetWriter writer,
      ObjectMapper mapper,
      AssetMetadataCache assetMetadataCache,
      RepositoryReadPolicy downloadPolicy) {
    this(
        assetDao,
        blobStorageRegistry,
        writer,
        mapper,
        assetMetadataCache,
        downloadPolicy,
        new NpmPublishParser(mapper));
  }

  @org.springframework.beans.factory.annotation.Autowired
  public NpmHostedService(
      AssetDao assetDao, BlobStorageRegistry blobStorageRegistry, NpmAssetWriter writer,
      ObjectMapper mapper, AssetMetadataCache assetMetadataCache,
      RepositoryReadPolicy downloadPolicy, TransientTransactionRetry publicationRetry) {
    this(assetDao, blobStorageRegistry, writer, mapper, assetMetadataCache, downloadPolicy,
        new NpmPublishParser(mapper), publicationRetry);
  }

  NpmHostedService(
      AssetDao assetDao,
      BlobStorageRegistry blobStorageRegistry,
      NpmAssetWriter writer,
      ObjectMapper mapper,
      AssetMetadataCache assetMetadataCache,
      RepositoryReadPolicy downloadPolicy,
      NpmPublishParser publishParser) {
    this(assetDao, blobStorageRegistry, writer, mapper, assetMetadataCache, downloadPolicy,
        publishParser, null);
  }

  NpmHostedService(
      AssetDao assetDao, BlobStorageRegistry blobStorageRegistry, NpmAssetWriter writer,
      ObjectMapper mapper, AssetMetadataCache assetMetadataCache,
      RepositoryReadPolicy downloadPolicy, NpmPublishParser publishParser,
      TransientTransactionRetry publicationRetry) {
    this.assetDao = assetDao;
    this.blobStorageRegistry = blobStorageRegistry;
    this.writer = writer;
    this.mapper = mapper;
    this.assetMetadataCache = assetMetadataCache;
    this.downloadPolicy = downloadPolicy;
    this.publishParser = publishParser;
    this.publicationRetry = publicationRetry;
  }

  public RepositoryResponse get(RepositoryRuntime runtime, NpmPath path, String repositoryBaseUrl, boolean headOnly) {
    return get(runtime, path, repositoryBaseUrl, headOnly, NpmPackumentVariant.FULL);
  }

  public RepositoryResponse get(
      RepositoryRuntime runtime,
      NpmPath path,
      String repositoryBaseUrl,
      boolean headOnly,
      NpmPackumentVariant variant) {
    if (!runtime.isHosted()) {
      throw new IllegalStateException("NpmHostedService.get called on non-hosted " + runtime.name());
    }
    if (path.isPackageMetadata()) {
      return getPackage(runtime, path.packageId(), repositoryBaseUrl, headOnly, variant);
    }
    if (path.isTarball()) {
      return getTarball(runtime, path.packageId(), path.readTarballName(), headOnly);
    }
    if (path.kind() == NpmPath.Kind.DIST_TAGS) {
      return getDistTags(runtime, path.packageId(), headOnly);
    }
    throw new NpmExceptions.NpmNotFoundException(path.rawPath());
  }

  public RepositoryResponse putPackage(
      RepositoryRuntime runtime,
      NpmPackageId packageId,
      String revision,
      InputStream body,
      String createdBy,
      String createdByIp) {
    enforceHosted(runtime);
    try (NpmPublishParser.PublishRequest publish = publishParser.parse(body)) {
      return publicationTransaction("Publish npm package " + runtime.name() + "/" + packageId.id(), () -> {
        // Each transaction gets fresh metadata and fresh streams from the request-scoped staging files.
        Map<String, Object> incoming = NpmMetadata.deepCopy(publish.packageRoot());
        String payloadName = NpmMetadata.stringValue(incoming.get(NpmMetadata.NAME), packageId.id());
        if (!packageId.id().equals(payloadName)) {
          throw new NpmExceptions.BadRequestException(
              "Package name mismatch. Path is " + packageId.id() + " but payload is " + payloadName);
        }

        PublishWritePlan plan = packageRootWritePlan(runtime, packageId, revision, incoming);
        validateAttachmentsWrite(runtime, packageId, incoming, publish.attachments());
        long blobStoreId = requireBlobStore(runtime);
        BlobStorage storage = blobStorageRegistry.forBlobStoreId(blobStoreId);
        writeAttachments(
            runtime,
            storage,
            blobStoreId,
            packageId,
            incoming,
            publish.attachments(),
            createdBy,
            createdByIp);
        Map<String, Object> toStore = packageRootForStorage(packageId, incoming, plan);
        byte[] json = NpmResponseSupport.write(mapper, toStore);
        writer.writePackageRoot(runtime, storage, blobStoreId, packageId, json, createdBy, createdByIp);
        return NpmResponseSupport.success(mapper);
      });
    } catch (IOException e) {
      throw new NpmExceptions.BadRequestException("Invalid npm publish JSON", e);
    }
  }

  public RepositoryResponse deletePackage(RepositoryRuntime runtime, NpmPackageId packageId, String revision) {
    enforceHosted(runtime);
    enforceDeletePolicy(runtime, "package");
    return mutatePackageRoot(runtime, packageId, existing -> {
      assertRevisionIfPresent(packageId, revision, existing);
      long blobStoreId = requireBlobStore(runtime);
      BlobStorage storage = blobStorageRegistry.forBlobStoreId(blobStoreId);
      int deleted = writer.deletePackage(runtime, storage, packageId);
      if (deleted == 0) {
        throw new NpmExceptions.NpmNotFoundException("Package '" + packageId.id() + "' not found");
      }
      return NpmResponseSupport.success(mapper);
    });
  }

  public RepositoryResponse uploadTarball(
      RepositoryRuntime runtime,
      MultipartFile asset,
      String createdBy,
      String createdByIp) throws IOException {
    enforceHosted(runtime);
    if (asset == null || asset.isEmpty()) {
      throw new NpmExceptions.BadRequestException("npm upload requires multipart file field 'asset'");
    }
    String tarballName = originalFilename(asset);
    if (!tarballName.endsWith(".tgz")) {
      throw new NpmExceptions.BadRequestException("npm upload only accepts .tgz package archives");
    }

    try (StagedArchive archive = new StagedArchive(Files.createTempFile("kkrepo-npm-multipart-", ".tgz"))) {
      try (InputStream input = asset.getInputStream()) {
        Files.copy(input, archive.file(), StandardCopyOption.REPLACE_EXISTING);
      }
      Map<String, Object> packageJson = readPackageJson(archive.file());
      try {
        return publicationTransaction("Upload npm tarball " + runtime.name() + "/" + tarballName, () -> {
          try {
            return persistTarball(runtime, tarballName, asset.getContentType(), archive.file(),
                packageJson, createdBy, createdByIp);
          } catch (IOException failure) {
            // TransactionTemplate needs a runtime failure to roll back checked I/O errors.
            throw new UncheckedIOException(failure);
          }
        });
      } catch (UncheckedIOException failure) {
        throw failure.getCause();
      }
    }
  }

  private RepositoryResponse persistTarball(
      RepositoryRuntime runtime, String tarballName, String contentType, Path archive,
      Map<String, Object> packageJson, String createdBy, String createdByIp) throws IOException {
    String packageName = NpmMetadata.stringValue(packageJson.get(NpmMetadata.NAME), null);
    String version = NpmMetadata.stringValue(packageJson.get(NpmMetadata.VERSION), null);
    if (packageName == null || packageName.isBlank()) {
      throw new NpmExceptions.BadRequestException("npm package.json is missing name");
    }
    if (version == null || version.isBlank()) {
      throw new NpmExceptions.BadRequestException("npm package.json is missing version");
    }

    NpmPackageId packageId;
    try {
      packageId = NpmPackageId.parse(packageName);
    } catch (IllegalArgumentException e) {
      throw new NpmExceptions.BadRequestException(e.getMessage(), e);
    }

    Optional<Map<String, Object>> existingRoot = loadPackageRootMapForUpdate(runtime, packageId);
    enforceWritePolicy(runtime, "package-root", false);
    if (existingRoot.map(root -> NpmMetadata.versions(root).containsKey(version)).orElse(false)) {
      throw new NpmExceptions.WritePolicyDenied(
          "Asset already exists: " + packageId.id() + " version " + version);
    }
    Optional<AssetRecord> existingTarball = assetDao.findAssetByPath(runtime.id(), packageId.tarballPath(tarballName));
    if (existingTarball.isPresent()) {
      throw new NpmExceptions.WritePolicyDenied(
          "Asset already exists: " + packageId.tarballPath(tarballName));
    }
    enforceWritePolicy(runtime, "tarball", false);

    long blobStoreId = requireBlobStore(runtime);
    BlobStorage storage = blobStorageRegistry.forBlobStoreId(blobStoreId);
    NpmAssetWriter.Stored stored;
    try (InputStream body = Files.newInputStream(archive)) {
      stored = writer.writeTarball(runtime, storage, blobStoreId, packageId, version, tarballName,
          body, contentType, createdBy, createdByIp, Map.of());
    }

    Map<String, Object> packageRoot = existingRoot
        .map(NpmMetadata::deepCopy)
        .orElseGet(LinkedHashMap::new);
    packageRoot.put(NpmMetadata.NAME, packageId.id());
    Map<String, Object> versionDocument = NpmMetadata.deepCopy(packageJson);
    versionDocument.put(NpmMetadata.NAME, packageId.id());
    versionDocument.put(NpmMetadata.VERSION, version);
    Map<String, Object> dist = mapValue(versionDocument.get(NpmMetadata.DIST));
    dist.put(NpmMetadata.TARBALL, tarballName);
    dist.put(NpmMetadata.SHASUM, stored.digests().sha1());
    versionDocument.put(NpmMetadata.DIST, dist);
    NpmMetadata.versions(packageRoot).put(version, versionDocument);
    NpmMetadata.distTags(packageRoot).put("latest", version);
    NpmMetadata.prepareForStorage(
        packageRoot, packageId, NpmMetadata.nextRevision(existingRoot.orElse(null), existingRoot.isEmpty()));
    writer.writePackageRoot(runtime, storage, blobStoreId, packageId,
        NpmResponseSupport.write(mapper, packageRoot), createdBy, createdByIp);
    return RepositoryResponse.created();
  }

  private <T> T publicationTransaction(String operation, java.util.function.Supplier<T> publication) {
    // The complete publication, including policy revalidation, owns every retry transaction.
    return publicationRetry == null ? publication.get() : publicationRetry.execute(operation, publication);
  }

  private record StagedArchive(Path file) implements java.io.Closeable {
    @Override public void close() throws IOException { Files.deleteIfExists(file); }
  }

  public RepositoryResponse deleteTarball(
      RepositoryRuntime runtime,
      NpmPackageId packageId,
      String tarballName,
      String revision) {
    enforceHosted(runtime);
    enforceDeletePolicy(runtime, "tarball");
    return mutatePackageRoot(runtime, packageId, existing -> {
      long blobStoreId = requireBlobStore(runtime);
      BlobStorage storage = blobStorageRegistry.forBlobStoreId(blobStoreId);
      int deleted = writer.deletePath(runtime, storage, packageId.tarballPath(tarballName));
      if (deleted == 0) {
        throw new NpmExceptions.NpmNotFoundException(
            "Tarball '" + tarballName + "' in package '" + packageId.id() + "' not found");
      }
      if (existing.isPresent() && removeVersionsForTarballs(existing.get(), List.of(tarballName))) {
        savePackageRoot(runtime, packageId, existing.get(), "system", null);
      }
      return NpmResponseSupport.success(mapper);
    });
  }

  /**
   * Deletes one hosted npm version for an administrator-owned cleanup run.
   *
   * <p>The package-root document is canonical hosted metadata, not a disposable cache. Keeping
   * the tarball deletion and packument rewrite in one transaction prevents cleanup from leaving a
   * published version that points at a missing tarball. Repository client write policy does not
   * apply to this separately authorized administrative workflow.
   */
  @Transactional
  public int deleteTarballForCleanup(
      RepositoryRuntime runtime, String rawPath, String actorId) {
    return deleteTarballsForCleanup(runtime, List.of(rawPath), actorId).getFirst();
  }

  /** Deletes a bounded set of versions from one package and rewrites its packument once. */
  @Transactional
  public List<Integer> deleteTarballsForCleanup(
      RepositoryRuntime runtime, List<String> rawPaths, String actorId) {
    enforceHosted(runtime);
    if (rawPaths == null || rawPaths.isEmpty()) return List.of();
    NpmPathParser parser = new NpmPathParser();
    List<NpmPath> paths = rawPaths.stream().map(parser::parse).toList();
    NpmPackageId packageId = null;
    for (NpmPath path : paths) {
      if (!path.isTarball() || path.packageId() == null || path.tarballName() == null) {
        throw new IllegalArgumentException("npm cleanup subject must be a package tarball path");
      }
      if (packageId == null) packageId = path.packageId();
      if (!packageId.equals(path.packageId())) {
        throw new IllegalArgumentException("npm cleanup batch must contain one package family");
      }
    }
    long blobStoreId = requireBlobStore(runtime);
    BlobStorage storage = blobStorageRegistry.forBlobStoreId(blobStoreId);
    Map<String, Object> packageRoot = loadPackageRootMapForUpdate(runtime, packageId).orElse(null);
    List<Integer> deleted = new ArrayList<>(paths.size());
    List<String> deletedTarballs = new ArrayList<>();
    for (NpmPath path : paths) {
      int count = writer.deletePath(runtime, storage, path.assetPath());
      deleted.add(count);
      if (count > 0) deletedTarballs.add(path.readTarballName());
    }
    if (packageRoot != null && removeVersionsForTarballs(packageRoot, deletedTarballs)) {
      savePackageRoot(
          runtime,
          packageId,
          packageRoot,
          actorId == null || actorId.isBlank() ? "system:cleanup" : actorId,
          null);
    }
    return List.copyOf(deleted);
  }

  /**
   * Deletes the version of one stored tarball. The ID is checked under the package lock, because
   * the same path can hold a new tarball by then. A package without versions is removed, as in Nexus.
   */
  public int deleteTarballAsset(
      RepositoryRuntime runtime, long assetId, String rawPath, String actorId) {
    enforceHosted(runtime);
    NpmPath path = new NpmPathParser().parse(rawPath);
    if (!path.isTarball() || path.packageId() == null) {
      throw new IllegalArgumentException("npm deletion subject must be a package tarball path");
    }
    NpmPackageId packageId = path.packageId();
    return mutatePackageRoot(runtime, packageId, existing -> {
      AssetRecord tarball = assetDao.findAssetByIdForUpdate(assetId)
          .filter(asset -> asset.repositoryId() == runtime.id() && asset.path().equals(rawPath))
          .orElse(null);
      if (tarball == null) {
        return 0;
      }
      BlobStorage storage = blobStorageRegistry.forBlobStoreId(requireBlobStore(runtime));
      writer.deleteLockedAsset(storage, tarball);
      if (existing.isEmpty()) return 1;
      Map<String, Object> root = existing.get();
      Map<String, Object> tags = NpmMetadata.distTags(root);
      boolean hadLatest = tags.containsKey("latest");
      if (!removeVersionsForTarballs(root, List.of(path.readTarballName()))) return 1;
      Map<String, Object> versions = NpmMetadata.versions(root);
      if (versions.isEmpty()) {
        writer.deletePath(runtime, storage, packageId.id());
      } else {
        // Nexus reassigns only a deleted latest tag. Keep any deliberately pinned target.
        if (hadLatest && !tags.containsKey("latest")) {
          versions.keySet().stream().map(ComparableVersion::new).max(ComparableVersion::compareTo)
              .ifPresent(version -> tags.put("latest", version.toString()));
        }
        savePackageRoot(runtime, packageId, root, actorId, null);
      }
      return 1;
    });
  }

  public RepositoryResponse putDistTag(
      RepositoryRuntime runtime,
      NpmPackageId packageId,
      String tag,
      InputStream body,
      String createdBy,
      String createdByIp) {
    enforceHosted(runtime);
    enforceWritePolicy(runtime, "package-root", true);
    if ("latest".equals(tag)) {
      throw new NpmExceptions.BadRequestException("Unable to update latest tag");
    }
    String version;
    try {
      version = mapper.readValue(body, String.class);
    } catch (IOException e) {
      throw new NpmExceptions.BadRequestException("dist-tag payload must be a JSON string", e);
    }
    return mutatePackageRoot(runtime, packageId, packageRootOpt -> {
      if (packageRootOpt.isEmpty()) {
        return NpmResponseSupport.success(mapper);
      }
      Map<String, Object> packageRoot = packageRootOpt.get();
      if (!NpmMetadata.versions(packageRoot).containsKey(version)) {
        throw new NpmExceptions.BadRequestException(
            "version " + version + " of package " + packageId.id() + " is not present in repository " + runtime.name());
      }
      NpmMetadata.distTags(packageRoot).put(tag, version);
      savePackageRoot(runtime, packageId, packageRoot, createdBy, createdByIp);
      return NpmResponseSupport.success(mapper);
    });
  }

  public RepositoryResponse deleteDistTag(
      RepositoryRuntime runtime,
      NpmPackageId packageId,
      String tag,
      String createdBy,
      String createdByIp) {
    enforceHosted(runtime);
    enforceWritePolicy(runtime, "package-root", true);
    if ("latest".equals(tag)) {
      throw new NpmExceptions.BadRequestException("Unable to delete latest");
    }
    return mutatePackageRoot(runtime, packageId, packageRootOpt -> {
      if (packageRootOpt.isEmpty()) {
        return NpmResponseSupport.success(mapper);
      }
      Map<String, Object> packageRoot = packageRootOpt.get();
      NpmMetadata.distTags(packageRoot).remove(tag);
      savePackageRoot(runtime, packageId, packageRoot, createdBy, createdByIp);
      return NpmResponseSupport.success(mapper);
    });
  }

  Optional<Map<String, Object>> packageRoot(RepositoryRuntime runtime, NpmPackageId packageId) {
    return loadPackageRootMap(runtime, packageId);
  }

  /** Reads a package root from an already resolved hot-path metadata snapshot without more SQL. */
  Optional<Map<String, Object>> packageRoot(CachedAssetMetadata metadata) {
    if (metadata == null || metadata.blob() == null) {
      return Optional.empty();
    }
    AssetBlobRecord blob = metadata.toBlobRecord();
    BlobStorage storage = blobStorageRegistry.forBlobStoreId(blob.blobStoreId());
    try (InputStream in = storage.get(BlobReferenceCodec.reference(
        blob.blobRef(), blob.objectKey(), blob.sha256(), blob.size())).orElse(null)) {
      if (in == null) {
        return Optional.empty();
      }
      return Optional.of(mapper.readValue(in, MAP_TYPE));
    } catch (IOException e) {
      throw new IllegalStateException("Failed to read npm package root " + metadata.path(), e);
    }
  }

  RepositoryResponse getPackage(RepositoryRuntime runtime, NpmPackageId packageId, String repositoryBaseUrl, boolean headOnly) {
    return getPackage(runtime, packageId, repositoryBaseUrl, headOnly, NpmPackumentVariant.FULL);
  }

  RepositoryResponse getPackage(
      RepositoryRuntime runtime,
      NpmPackageId packageId,
      String repositoryBaseUrl,
      boolean headOnly,
      NpmPackumentVariant variant) {
    CachedAssetMetadata metadata = assetMetadataCache.find(
        runtime.id(),
        packageId.id(),
        () -> AssetMetadataCache.Loaded.from(
            assetDao.findAssetByPath(runtime.id(), packageId.id()), assetDao))
        .orElseThrow(() -> new NpmExceptions.NpmNotFoundException(
            "Package '" + packageId.id() + "' not found"));
    Map<String, Object> packageRoot = packageRoot(metadata)
        .orElseThrow(() -> new NpmExceptions.NpmNotFoundException("Package '" + packageId.id() + "' not found"));
    if (runtime.isHosted()) {
      // Publish attachments are stored by their basename, including existing hosted metadata.
      // Proxy caches use this reader too, and must retain the upstream suffix instead.
      NpmMetadata.rewriteTarballUrls(packageRoot, packageId, repositoryBaseUrl, false);
    }
    byte[] bytes = NpmPackumentResponseWriter.write(
        mapper, packageRoot, null, null, variant, packageId,
        runtime.isHosted() ? null : repositoryBaseUrl);
    AssetBlobRecord blob = metadata.toBlobRecord();
    if (downloadPolicy != null) {
      downloadPolicy.beforeReadFromRepository(
          metadata.assetId(), blob.id(), metadata.repositoryId());
    }
    Instant lastModified = metadata.lastUpdatedAt();
    return RepositoryResponse.bytes(200, bytes, NpmResponseSupport.JSON, null, lastModified, headOnly)
        .withInternalAttribute(NpmGroupPackumentCache.SOURCE, metadata);
  }

  RepositoryResponse getDistTags(RepositoryRuntime runtime, NpmPackageId packageId, boolean headOnly) {
    Map<String, Object> packageRoot = loadPackageRootMap(runtime, packageId)
        .orElseThrow(() -> new NpmExceptions.NpmNotFoundException("Package '" + packageId.id() + "' not found"));
    byte[] bytes = NpmResponseSupport.write(mapper, NpmMetadata.distTags(packageRoot));
    return RepositoryResponse.bytes(200, bytes, NpmResponseSupport.JSON, null, Instant.now(), headOnly);
  }

  RepositoryResponse getTarball(
      RepositoryRuntime runtime,
      NpmPackageId packageId,
      String tarballName,
      boolean headOnly) {
    String tarballPath = packageId.tarballPath(tarballName);
    CachedAssetMetadata snapshot = assetMetadataCache.find(
        runtime.id(),
        tarballPath,
        () -> AssetMetadataCache.Loaded.from(
            assetDao.findAssetByPath(runtime.id(), tarballPath), assetDao))
        .orElseThrow(() -> new NpmExceptions.NpmNotFoundException(
            "Tarball '" + tarballName + "' in package '" + packageId.id() + "' not found"));
    return serveSnapshot(snapshot, headOnly);
  }

  RepositoryResponse serveAsset(AssetRecord asset, boolean headOnly) {
    AssetBlobRecord blob = asset.assetBlobId() == null
        ? null
        : assetDao.findBlobById(asset.assetBlobId()).orElse(null);
    if (blob == null) {
      throw new NpmExceptions.NpmNotFoundException(asset.path());
    }
    beforeRead(asset.id(), blob.id(), asset.repositoryId());
    String contentType = responseContentType(asset);
    if (headOnly) {
      return RepositoryResponse.noBody(200, blob.size(), contentType, blob.sha1(), asset.lastUpdatedAt());
    }
    return RepositoryResponse.ok(
        () -> blobStorageRegistry.forBlobStoreId(blob.blobStoreId()).get(BlobReferenceCodec.reference(
                blob.blobRef(), blob.objectKey(), blob.sha256(), blob.size()))
            .orElseThrow(() -> new NpmExceptions.NpmNotFoundException(asset.path())),
        blob.size(), contentType, blob.sha1(), asset.lastUpdatedAt());
  }

  private RepositoryResponse serveSnapshot(CachedAssetMetadata snapshot, boolean headOnly) {
    AssetBlobRecord blob = snapshot.toBlobRecord();
    if (blob == null) {
      throw new NpmExceptions.NpmNotFoundException(snapshot.path());
    }
    beforeRead(snapshot.assetId(), blob.id(), snapshot.repositoryId());
    String contentType = responseContentType(snapshot.kind(), snapshot.path(), snapshot.contentType());
    if (headOnly) {
      return RepositoryResponse.noBody(200, blob.size(), contentType, blob.sha1(), snapshot.lastUpdatedAt());
    }
    return RepositoryResponse.ok(
        () -> blobStorageRegistry.forBlobStoreId(blob.blobStoreId()).get(BlobReferenceCodec.reference(
                blob.blobRef(), blob.objectKey(), blob.sha256(), blob.size()))
            .orElseThrow(() -> new NpmExceptions.NpmNotFoundException(snapshot.path())),
        blob.size(), contentType, blob.sha1(), snapshot.lastUpdatedAt());
  }

  void beforeRead(long assetId, long blobId, long sourceRepositoryId) {
    if (downloadPolicy != null) {
      downloadPolicy.beforeReadFromRepository(assetId, blobId, sourceRepositoryId);
    }
  }

  private static String responseContentType(AssetRecord asset) {
    return responseContentType(asset.kind(), asset.path(), asset.contentType());
  }

  private static String responseContentType(String kind, String path, String contentType) {
    if ("tarball".equals(kind) || path.toLowerCase(Locale.ROOT).endsWith(".tgz")) {
      return NpmResponseSupport.TARBALL;
    }
    return contentType;
  }

  @SuppressWarnings("unchecked")
  private void writeAttachments(
      RepositoryRuntime runtime,
      BlobStorage storage,
      long blobStoreId,
      NpmPackageId packageId,
      Map<String, Object> packageRoot,
      Iterable<NpmPublishParser.Attachment> attachments,
      String createdBy,
      String createdByIp) {
    for (NpmPublishParser.Attachment attachment : attachments) {
      String tarballName = attachment.tarballName();
      String version = NpmMetadata.findVersionForTarball(packageRoot, tarballName);
      if (version == null) {
        throw new NpmExceptions.BadRequestException("Unable to resolve version for tarball " + tarballName);
      }
      Optional<AssetRecord> existing = assetDao.findAssetByPath(runtime.id(), packageId.tarballPath(tarballName));
      enforceWritePolicy(runtime, "tarball", existing.isPresent());
      try (InputStream tarball = attachment.openStream()) {
        writer.writeTarball(runtime, storage, blobStoreId, packageId, version, tarballName,
            tarball, attachment.contentType(), createdBy, createdByIp, Map.of());
        Object versionMetadata = NpmMetadata.versions(packageRoot).get(version);
        if (versionMetadata instanceof Map<?, ?> fields && fields.get(NpmMetadata.DIST) instanceof Map<?, ?> dist) {
          ((Map<String, Object>) dist).put(NpmMetadata.TARBALL, tarballName);
        }
      } catch (IOException e) {
        throw new IllegalStateException("Failed to read staged npm attachment " + tarballName, e);
      }
    }
  }

  private void validateAttachmentsWrite(
      RepositoryRuntime runtime,
      NpmPackageId packageId,
      Map<String, Object> packageRoot,
      Iterable<NpmPublishParser.Attachment> attachments) {
    for (NpmPublishParser.Attachment attachment : attachments) {
      String tarballName = attachment.tarballName();
      String version = NpmMetadata.findVersionForTarball(packageRoot, tarballName);
      if (version == null) {
        throw new NpmExceptions.BadRequestException("Unable to resolve version for tarball " + tarballName);
      }
      Optional<AssetRecord> existing = assetDao.findAssetByPath(runtime.id(), packageId.tarballPath(tarballName));
      enforceWritePolicy(runtime, "tarball", existing.isPresent());
    }
  }

  private PublishWritePlan packageRootWritePlan(
      RepositoryRuntime runtime,
      NpmPackageId packageId,
      String revision,
      Map<String, Object> incoming) {
    Optional<Map<String, Object>> existingOpt = loadPackageRootMapForUpdate(runtime, packageId);
    Optional<AssetRecord> existingAsset = assetDao.findAssetByPath(runtime.id(), packageId.id());
    enforceWritePolicy(runtime, "package-root", existingAsset.isPresent());
    String effectiveRevision = revision == null
        ? NpmMetadata.stringValue(incoming.get(NpmMetadata.META_REV), null)
        : revision;
    if (existingOpt.isPresent()) {
      Map<String, Object> existing = existingOpt.get();
      if (effectiveRevision != null) {
        String oldRev = NpmMetadata.stringValue(existing.get(NpmMetadata.META_REV), null);
        if (!effectiveRevision.equals(oldRev)) {
          throw new NpmExceptions.BadRequestException("Revision mismatch for " + packageId.id());
        }
      }
    }
    return new PublishWritePlan(existingOpt, effectiveRevision);
  }

  private Map<String, Object> packageRootForStorage(
      NpmPackageId packageId,
      Map<String, Object> incoming,
      PublishWritePlan plan) {
    Map<String, Object> packageRoot = incoming;
    if (plan.existingPackageRoot().isPresent()) {
      Map<String, Object> existing = plan.existingPackageRoot().get();
      if (plan.effectiveRevision() == null) {
        packageRoot = NpmMetadata.overlay(existing, incoming);
      }
      NpmMetadata.prepareForStorage(packageRoot, packageId, NpmMetadata.nextRevision(existing, false));
      return packageRoot;
    }
    NpmMetadata.prepareForStorage(packageRoot, packageId, "1");
    return packageRoot;
  }

  private static boolean removeVersionsForTarballs(
      Map<String, Object> packageRoot, List<String> tarballNames) {
    if (tarballNames == null || tarballNames.isEmpty()) return false;
    java.util.Set<String> removedVersions = new java.util.LinkedHashSet<>();
    for (String tarballName : tarballNames) {
      String version = NpmMetadata.findVersionForTarball(packageRoot, tarballName);
      if (version != null && NpmMetadata.versions(packageRoot).remove(version) != null) {
        removedVersions.add(version);
      }
    }
    if (removedVersions.isEmpty()) return false;
    NpmMetadata.distTags(packageRoot).entrySet().removeIf(
        entry -> removedVersions.contains(String.valueOf(entry.getValue())));
    return true;
  }

  private void savePackageRoot(
      RepositoryRuntime runtime,
      NpmPackageId packageId,
      Map<String, Object> packageRoot,
      String createdBy,
      String createdByIp) {
    long blobStoreId = requireBlobStore(runtime);
    BlobStorage storage = blobStorageRegistry.forBlobStoreId(blobStoreId);
    String nextRevision = NpmMetadata.nextRevision(packageRoot, false);
    NpmMetadata.prepareForStorage(packageRoot, packageId, nextRevision);
    writer.writePackageRoot(runtime, storage, blobStoreId, packageId,
        NpmResponseSupport.write(mapper, packageRoot), createdBy, createdByIp);
  }

  private <T> T mutatePackageRoot(RepositoryRuntime runtime, NpmPackageId packageId,
      java.util.function.Function<Optional<Map<String, Object>>, T> mutation) {
    return publicationTransaction("Modify npm package " + runtime.name() + "/" + packageId.id(),
        () -> mutation.apply(loadPackageRootMapForUpdate(runtime, packageId)));
  }

  private Optional<Map<String, Object>> loadPackageRootMapForUpdate(RepositoryRuntime runtime, NpmPackageId packageId) {
    // Do not gap-lock an absent package: first publication still arbitrates through unique inserts.
    Optional<AssetRecord> existing = assetDao.findAssetByPath(runtime.id(), packageId.id());
    if (existing.isEmpty()) return Optional.empty();
    AssetRecord current = assetDao.findAssetByIdForUpdate(existing.get().id())
        .orElseThrow(() -> new org.springframework.dao.CannotAcquireLockException(
            "npm package root changed while acquiring its publication lock"));
    return loadPackageRootMap(packageId, Optional.of(current), true);
  }

  private Optional<Map<String, Object>> loadPackageRootMap(RepositoryRuntime runtime, NpmPackageId packageId) {
    return loadPackageRootMap(packageId, assetDao.findAssetByPath(runtime.id(), packageId.id()), false);
  }

  private Optional<Map<String, Object>> loadPackageRootMap(
      NpmPackageId packageId, Optional<AssetRecord> asset, boolean locked) {
    if (asset.isEmpty() || asset.get().assetBlobId() == null) {
      return Optional.empty();
    }
    // A lock wait can advance the root past a MySQL repeatable-read snapshot. Use a
    // current read for its immutable blob too, so the new root cannot appear empty.
    AssetBlobRecord blob = (locked ? assetDao.lockLiveBlobById(asset.get().assetBlobId())
        : assetDao.findBlobById(asset.get().assetBlobId())).orElse(null);
    if (blob == null) {
      return Optional.empty();
    }
    BlobStorage storage = blobStorageRegistry.forBlobStoreId(blob.blobStoreId());
    try (InputStream in = storage.get(BlobReferenceCodec.reference(
        blob.blobRef(), blob.objectKey(), blob.sha256(), blob.size())).orElse(null)) {
      if (in == null) {
        return Optional.empty();
      }
      return Optional.of(mapper.readValue(in, MAP_TYPE));
    } catch (IOException e) {
      throw new IllegalStateException("Failed to read npm package root " + packageId.id(), e);
    }
  }

  private void assertRevisionIfPresent(NpmPackageId packageId, String revision,
      Optional<Map<String, Object>> packageRoot) {
    if (revision == null) {
      return;
    }
    Map<String, Object> existing = packageRoot
        .orElseThrow(() -> new NpmExceptions.NpmNotFoundException("Package '" + packageId.id() + "' not found"));
    String oldRev = NpmMetadata.stringValue(existing.get(NpmMetadata.META_REV), null);
    if (!revision.equals(oldRev)) {
      throw new NpmExceptions.BadRequestException("Revision mismatch for " + packageId.id());
    }
  }

  private void enforceHosted(RepositoryRuntime runtime) {
    if (!runtime.isHosted()) {
      throw new NpmExceptions.MethodNotAllowed("Write methods are only valid on hosted npm repositories");
    }
  }

  private void enforceWritePolicy(RepositoryRuntime runtime, String kind, boolean existing) {
    String policy = runtime.writePolicy() == null ? "ALLOW_ONCE" : runtime.writePolicy();
    if ("DENY".equals(policy)) {
      throw new NpmExceptions.WritePolicyDenied("Write policy DENY forbids writing " + kind);
    }
    if ("ALLOW_ONCE".equals(policy) && existing && !"package-root".equals(kind)) {
      throw new NpmExceptions.WritePolicyDenied("Write policy ALLOW_ONCE forbids overwriting " + kind);
    }
  }

  private void enforceDeletePolicy(RepositoryRuntime runtime, String kind) {
    String policy = runtime.writePolicy() == null ? "ALLOW_ONCE" : runtime.writePolicy();
    if ("DENY".equals(policy)) {
      throw new NpmExceptions.WritePolicyDenied("Write policy DENY forbids deleting " + kind);
    }
  }

  private long requireBlobStore(RepositoryRuntime runtime) {
    Long id = runtime.blobStoreId();
    if (id == null) {
      throw new IllegalStateException("Repository " + runtime.name() + " has no blob store assigned");
    }
    return id;
  }

  private Map<String, Object> readPackageJson(Path archive) throws IOException {
    try (InputStream raw = Files.newInputStream(archive);
        GzipCompressorInputStream gzip = new GzipCompressorInputStream(raw);
        TarArchiveInputStream tar = new TarArchiveInputStream(gzip)) {
      TarArchiveEntry entry;
      byte[] fallback = null;
      while ((entry = tar.getNextTarEntry()) != null) {
        if (!entry.isFile()) continue;
        String name = stripLeadingDotSlash(entry.getName());
        if ("package/package.json".equals(name)) {
          return mapper.readValue(tar.readAllBytes(), MAP_TYPE);
        }
        if (fallback == null && name.endsWith("/package.json")) {
          fallback = tar.readAllBytes();
        }
      }
      if (fallback != null) {
        return mapper.readValue(fallback, MAP_TYPE);
      }
    }
    throw new NpmExceptions.BadRequestException("npm tarball does not contain package/package.json");
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Object> mapValue(Object value) {
    if (value instanceof Map<?, ?> map) {
      return new LinkedHashMap<>((Map<String, Object>) map);
    }
    return new LinkedHashMap<>();
  }

  private static String originalFilename(MultipartFile file) {
    String name = file.getOriginalFilename();
    if (name == null || name.isBlank()) {
      throw new NpmExceptions.BadRequestException("npm upload file name is required");
    }
    int slash = Math.max(name.lastIndexOf('/'), name.lastIndexOf('\\'));
    return slash < 0 ? name : name.substring(slash + 1);
  }

  private static String stripLeadingDotSlash(String value) {
    String result = value == null ? "" : value;
    while (result.startsWith("./")) {
      result = result.substring(2);
    }
    return result;
  }
}
