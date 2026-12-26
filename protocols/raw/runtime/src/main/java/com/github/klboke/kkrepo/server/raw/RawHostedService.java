package com.github.klboke.kkrepo.server.raw;

import com.github.klboke.kkrepo.core.AssetAttributes;
import com.github.klboke.kkrepo.core.BlobStorage;
import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.WritePolicy;
import com.github.klboke.kkrepo.persistence.jdbc.api.AssetDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.ComponentRecord;
import com.github.klboke.kkrepo.server.blob.BufferedUpload;
import com.github.klboke.kkrepo.server.blob.TempBlobFiles;
import com.github.klboke.kkrepo.server.cache.AssetMetadataCache;
import com.github.klboke.kkrepo.server.cache.CachedAssetMetadata;
import com.github.klboke.kkrepo.server.runtime.BlobStorageRegistry;
import com.github.klboke.kkrepo.server.runtime.RepositoryExceptions;
import com.github.klboke.kkrepo.server.runtime.RepositoryResponse;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Path;
import java.util.Map;
import java.util.Optional;
import org.springframework.stereotype.Service;

@Service
public class RawHostedService {
  private static final String MAVEN_METADATA = "maven-metadata.xml";

  private final AssetDao assetDao;
  private final BlobStorageRegistry blobStorageRegistry;
  private final RawAssetWriter writer;
  private final RawAssetReader reader;
  private final AssetMetadataCache assetMetadataCache;

  public RawHostedService(
      AssetDao assetDao,
      BlobStorageRegistry blobStorageRegistry,
      RawAssetWriter writer,
      RawAssetReader reader,
      AssetMetadataCache assetMetadataCache) {
    this.assetDao = assetDao;
    this.blobStorageRegistry = blobStorageRegistry;
    this.writer = writer;
    this.reader = reader;
    this.assetMetadataCache = assetMetadataCache;
  }

  public RepositoryResponse get(RepositoryRuntime runtime, String rawPath, boolean headOnly) {
    ensureHosted(runtime);
    if (isDirectoryRequest(rawPath)) {
      return getIndex(runtime, rawPath, headOnly);
    }
    String path = normalizeAssetPath(rawPath);
    CachedAssetMetadata snapshot = lookupCached(runtime, path)
        .orElseThrow(() -> new RepositoryExceptions.NotFoundException(path));
    return reader.serveSnapshot(snapshot, headOnly, path, runtime.rawContentDispositionOrDefault());
  }

  /**
   * Serves a hidden protocol-owned asset for hosted, proxy, or group repositories. Protocol
   * implementations use this for revisioned derived metadata stored in the repository blob store;
   * callers remain responsible for format/type validation.
   */
  public RepositoryResponse getInternal(RepositoryRuntime runtime, String rawPath, boolean headOnly) {
    String path = normalizeAssetPath(rawPath);
    CachedAssetMetadata snapshot = lookupCached(runtime, path)
        .orElseThrow(() -> new RepositoryExceptions.NotFoundException(path));
    return reader.serveSnapshot(snapshot, headOnly, path, runtime.rawContentDispositionOrDefault());
  }

  /** Returns the metadata/blob snapshot without opening the object-store body. */
  public Optional<CachedAssetMetadata> findInternal(
      RepositoryRuntime runtime, String rawPath) {
    return lookupCached(runtime, normalizeAssetPath(rawPath));
  }

  Optional<CachedAssetMetadata> lookupCached(RepositoryRuntime runtime, String path) {
    return assetMetadataCache.find(
        runtime.id(), path,
        () -> AssetMetadataCache.Loaded.from(assetDao.findAssetByPath(runtime.id(), path), assetDao));
  }

  public RepositoryResponse put(RepositoryRuntime runtime, String rawPath, InputStream body,
      String contentType, String createdBy, String createdByIp) {
    return put(runtime, rawPath, body, contentType, Map.of(), createdBy, createdByIp, true);
  }

  public RepositoryResponse putWithAttributes(RepositoryRuntime runtime, String rawPath, InputStream body,
      String contentType, Map<String, ?> blobAttributes, String createdBy, String createdByIp) {
    return put(runtime, rawPath, body, contentType, blobAttributes, createdBy, createdByIp, true);
  }

  public record ComponentMetadata(ComponentRecord component, Map<String, ?> blobAttributes) {}

  @FunctionalInterface
  public interface ComponentMetadataReader {
    ComponentMetadata read(Path file) throws IOException;
  }

  /** Inspect the same staged file that supplies the checksums and blob for a client upload. */
  public RepositoryResponse putWithComponent(RepositoryRuntime runtime, String rawPath, InputStream body,
      String contentType, String createdBy, String createdByIp, ComponentMetadataReader metadataReader) {
    ensureHosted(runtime);
    String path = normalizeAssetPath(rawPath);
    var onConflict = enforceWritePolicy(runtime, path).checkUpdateAllowed()
        ? RawAssetWriter.OnConflict.REPLACE : RawAssetWriter.OnConflict.REJECT;
    BlobStorage storage = blobStorage(runtime);
    Path file = null;
    try {
      BufferedUpload upload = BufferedUpload.create(
          body, storage, "kkrepo-raw-", BufferedUpload.Checksums.WITH_SHA512);
      file = upload.file();
      ComponentMetadata metadata = metadataReader.read(file);
      writer.writeBuffered(runtime, storage, requireBlobStore(runtime), path, upload, contentType,
          metadata.blobAttributes(), createdBy, createdByIp, metadata.component(), path, onConflict,
          hostedAssetAttributes(runtime, false));
      return RepositoryResponse.created();
    } catch (IOException e) {
      throw new IllegalStateException("Failed to read upload " + path, e);
    } finally {
      TempBlobFiles.deleteQuietly(file);
    }
  }

  public RepositoryResponse putGenerated(RepositoryRuntime runtime, String rawPath, InputStream body,
      String contentType, String createdBy, String createdByIp) {
    return put(runtime, rawPath, body, contentType, Map.of(), createdBy, createdByIp, false);
  }

  /**
   * Stores generated protocol content for any repository format. The caller owns format/type
   * validation; this exists so protocol implementations can reuse the distributed blob/metadata
   * transaction without pretending their content is a Raw repository.
   */
  public RepositoryResponse putInternal(RepositoryRuntime runtime, String rawPath, InputStream body,
      String contentType, Map<String, ?> blobAttributes, String createdBy, String createdByIp) {
    String path = normalizeAssetPath(rawPath);
    writer.write(runtime, blobStorage(runtime), requireBlobStore(runtime), path, body, contentType,
        blobAttributes == null ? Map.of() : blobAttributes, createdBy, createdByIp);
    return RepositoryResponse.created();
  }

  public RepositoryResponse putInternalUnindexed(
      RepositoryRuntime runtime,
      String rawPath,
      InputStream body,
      String contentType,
      Map<String, ?> blobAttributes,
      String createdBy,
      String createdByIp) {
    String path = normalizeAssetPath(rawPath);
    writer.writeUnindexed(
        runtime, blobStorage(runtime), requireBlobStore(runtime), path, body, contentType,
        blobAttributes == null ? Map.of() : blobAttributes, createdBy, createdByIp, false);
    return RepositoryResponse.created();
  }

  /**
   * Stores an unindexed protocol asset and returns whether this call created the path binding.
   * If another replica already owns or concurrently wins the path, its asset/blob binding is
   * returned unchanged by the writer and this method reports {@code false}.
   */
  public boolean putInternalUnindexedIfAbsent(
      RepositoryRuntime runtime,
      String rawPath,
      InputStream body,
      String contentType,
      Map<String, ?> blobAttributes,
      String createdBy,
      String createdByIp) {
    String path = normalizeAssetPath(rawPath);
    return writer.writeUnindexedIfAbsent(
        runtime, blobStorage(runtime), requireBlobStore(runtime), path, body, contentType,
        blobAttributes == null ? Map.of() : blobAttributes, createdBy, createdByIp);
  }

  /** Stores protocol staging/cache state without making it visible in Browse or Search. */
  public RepositoryResponse putInternalHidden(
      RepositoryRuntime runtime,
      String rawPath,
      InputStream body,
      String contentType,
      Map<String, ?> blobAttributes,
      String createdBy,
      String createdByIp) {
    String path = normalizeAssetPath(rawPath);
    writer.writeHidden(
        runtime, blobStorage(runtime), requireBlobStore(runtime), path, body, contentType,
        blobAttributes == null ? Map.of() : blobAttributes, createdBy, createdByIp, false);
    return RepositoryResponse.created();
  }

  /**
   * Stores bytes for a staging session without creating live repository rows.
   *
   * <p>The returned blob is not owned by any asset yet; callers must retain it through
   * {@code BlobReferenceDao} in the same transaction.
   */
  public com.github.klboke.kkrepo.persistence.jdbc.api.model.AssetBlobRecord storeStagedBlob(
      RepositoryRuntime runtime,
      String rawPath,
      InputStream body,
      String contentType,
      Map<String, ?> blobAttributes,
      String createdBy,
      String createdByIp) {
    ensureHosted(runtime);
    String path = normalizeAssetPath(rawPath);
    return writer.storeStagedBlob(
        runtime, blobStorage(runtime), requireBlobStore(runtime), path, body, contentType,
        blobAttributes == null ? Map.of() : blobAttributes, createdBy, createdByIp);
  }

  /** Stores staged bytes from a temporary file inspected by a format adapter. */
  public com.github.klboke.kkrepo.persistence.jdbc.api.model.AssetBlobRecord storeStagedBlobFile(
      RepositoryRuntime runtime,
      String rawPath,
      Path file,
      String contentType,
      Map<String, ?> blobAttributes,
      String createdBy,
      String createdByIp) {
    ensureHosted(runtime);
    String path = normalizeAssetPath(rawPath);
    return writer.storeStagedBlobFile(
        runtime, blobStorage(runtime), requireBlobStore(runtime), path, file, contentType,
        blobAttributes == null ? Map.of() : blobAttributes, createdBy, createdByIp);
  }

  /**
   * Links a staged blob into a live hosted repository as an unindexed asset without a component or
   * Browse node. Format adapters use this for signatures and other protocol-owned side files.
   */
  public RepositoryResponse linkInternalBlobUnindexed(
      RepositoryRuntime runtime,
      String rawPath,
      com.github.klboke.kkrepo.persistence.jdbc.api.model.AssetBlobRecord blob,
      String contentType,
      String createdBy,
      String createdByIp) {
    String path = normalizeAssetPath(rawPath);
    writer.linkExistingBlobUnindexed(
        runtime, blobStorage(runtime), requireBlobStore(runtime), path, blob, contentType,
        createdBy, createdByIp);
    return RepositoryResponse.created();
  }

  public RepositoryResponse putInternalWithComponent(
      RepositoryRuntime runtime,
      String rawPath,
      InputStream body,
      String contentType,
      Map<String, ?> blobAttributes,
      String createdBy,
      String createdByIp,
      ComponentRecord component) {
    String path = normalizeAssetPath(rawPath);
    writer.writeWithComponent(
        runtime, blobStorage(runtime), requireBlobStore(runtime), path, body, contentType,
        blobAttributes == null ? Map.of() : blobAttributes, createdBy, createdByIp, component, false);
    return RepositoryResponse.created();
  }

  public RepositoryResponse putInternalUnindexedFile(
      RepositoryRuntime runtime,
      String rawPath,
      Path file,
      String contentType,
      Map<String, ?> blobAttributes,
      String createdBy,
      String createdByIp) {
    String path = normalizeAssetPath(rawPath);
    writer.writeFile(
        runtime, blobStorage(runtime), requireBlobStore(runtime), path, file, contentType,
        blobAttributes == null ? Map.of() : blobAttributes, createdBy, createdByIp, null);
    return RepositoryResponse.created();
  }

  public RepositoryResponse putInternalWithComponentFile(
      RepositoryRuntime runtime,
      String rawPath,
      Path file,
      String contentType,
      Map<String, ?> blobAttributes,
      String createdBy,
      String createdByIp,
      ComponentRecord component) {
    String path = normalizeAssetPath(rawPath);
    writer.writeFile(
        runtime, blobStorage(runtime), requireBlobStore(runtime), path, file, contentType,
        blobAttributes == null ? Map.of() : blobAttributes, createdBy, createdByIp, component);
    return RepositoryResponse.created();
  }

  /**
   * Stores protocol content at its wire path while exposing a separate logical browse path.
   * The asset has exactly one browse leaf, matching the browse schema's unique asset binding.
   */
  public RepositoryResponse putInternalWithComponentFileAtBrowsePath(
      RepositoryRuntime runtime,
      String rawPath,
      Path file,
      String contentType,
      Map<String, ?> blobAttributes,
      String createdBy,
      String createdByIp,
      ComponentRecord component,
      String rawBrowsePath) {
    String path = normalizeAssetPath(rawPath);
    String browsePath = normalizeAssetPath(rawBrowsePath);
    writer.writeFileAtBrowsePath(
        runtime, blobStorage(runtime), requireBlobStore(runtime), path, file, contentType,
        blobAttributes == null ? Map.of() : blobAttributes, createdBy, createdByIp,
        component, browsePath);
    return RepositoryResponse.created();
  }

  /**
   * Stores an immutable protocol asset and returns whether this call created the path binding.
   * If another replica already owns or concurrently wins the path, its asset/blob binding is
   * returned unchanged by the writer and this method reports {@code false}.
   */
  public boolean putInternalWithComponentFileAtBrowsePathIfAbsent(
      RepositoryRuntime runtime,
      String rawPath,
      Path file,
      String contentType,
      Map<String, ?> blobAttributes,
      String createdBy,
      String createdByIp,
      ComponentRecord component,
      String rawBrowsePath) {
    String path = normalizeAssetPath(rawPath);
    String browsePath = normalizeAssetPath(rawBrowsePath);
    return writer.writeFileAtBrowsePathIfAbsent(
        runtime, blobStorage(runtime), requireBlobStore(runtime), path, file, contentType,
        blobAttributes == null ? Map.of() : blobAttributes, createdBy, createdByIp,
        component, browsePath).created();
  }

  public interface PreparedFile extends AutoCloseable {
    boolean publish(RepositoryRuntime runtime, String path, String actor, String remoteAddress,
        ComponentRecord component, String browsePath, boolean replaceExisting);

    @Override
    void close();
  }

  public PreparedFile prepareInternalFile(RepositoryRuntime runtime, String path, Path file) {
    return writer.prepareFile(runtime, blobStorage(runtime), requireBlobStore(runtime),
        normalizeAssetPath(path), file);
  }

  public boolean linkInternalBlobWithComponentAtBrowsePathIfAbsent(
      RepositoryRuntime runtime,
      String rawPath,
      com.github.klboke.kkrepo.persistence.jdbc.api.model.AssetBlobRecord blob,
      String contentType,
      String createdBy,
      String createdByIp,
      ComponentRecord component,
      String rawBrowsePath) {
    String path = normalizeAssetPath(rawPath);
    String browsePath = normalizeAssetPath(rawBrowsePath);
    return writer.linkExistingBlobAtBrowsePathIfAbsent(
        runtime, blobStorage(runtime), requireBlobStore(runtime), path, blob, contentType,
        createdBy, createdByIp, component, browsePath).created();
  }

  /** Rebinds a protocol path to an already uploaded blob inside the caller's transaction. */
  public RepositoryResponse linkInternalBlobWithComponentAtBrowsePath(
      RepositoryRuntime runtime,
      String rawPath,
      com.github.klboke.kkrepo.persistence.jdbc.api.model.AssetBlobRecord blob,
      String contentType,
      String createdBy,
      String createdByIp,
      ComponentRecord component,
      String rawBrowsePath) {
    String path = normalizeAssetPath(rawPath);
    String browsePath = normalizeAssetPath(rawBrowsePath);
    writer.linkExistingBlobAtBrowsePath(
        runtime, blobStorage(runtime), requireBlobStore(runtime), path, blob, contentType,
        createdBy, createdByIp, component, browsePath);
    return RepositoryResponse.created();
  }

  /** Deletes protocol-generated content without applying Raw repository type checks. */
  public RepositoryResponse deleteInternal(RepositoryRuntime runtime, String rawPath) {
    String path = normalizeAssetPath(rawPath);
    int deleted = writer.deleteAsset(runtime, blobStorage(runtime), path);
    return deleted == 0 ? RepositoryResponse.noBody(404) : RepositoryResponse.noBody(204);
  }

  private RepositoryResponse put(RepositoryRuntime runtime, String rawPath, InputStream body,
      String contentType, Map<String, ?> blobAttributes,
      String createdBy, String createdByIp, boolean enforcePolicy) {
    ensureHosted(runtime);
    String path = normalizeAssetPath(rawPath);
    if (enforcePolicy) {
      enforceWritePolicy(runtime, path);
    }
    writer.write(runtime, blobStorage(runtime), requireBlobStore(runtime), path, body, contentType,
        blobAttributes == null ? Map.of() : blobAttributes, createdBy, createdByIp,
        hostedAssetAttributes(runtime, !enforcePolicy));
    return RepositoryResponse.created();
  }

  private static Map<String, ?> hostedAssetAttributes(RepositoryRuntime runtime, boolean generated) {
    // Provenance belongs to the asset binding: blob deduplication can cross users/repositories.
    return runtime.format() == RepositoryFormat.YUM
        ? Map.of(AssetAttributes.YUM_GENERATED_METADATA, generated) : Map.of();
  }

  public RepositoryResponse delete(RepositoryRuntime runtime, String rawPath) {
    ensureHosted(runtime);
    String path = normalizeAssetPath(rawPath);
    BlobStorage storage = blobStorage(runtime);
    int deleted = writer.deleteAsset(runtime, storage, path);
    return deleted == 0 ? RepositoryResponse.noBody(404) : RepositoryResponse.noBody(204);
  }

  /** Deletes the exact Raw asset selected by the Nexus management API opaque asset ID. */
  public RepositoryResponse deleteById(RepositoryRuntime runtime, long assetId) {
    ensureHosted(runtime);
    if (runtime.format() != RepositoryFormat.RAW) {
      throw new RepositoryExceptions.MethodNotAllowed(
          "Asset management deletion is currently supported only for Raw repositories");
    }
    int deleted = writer.deleteAssetById(runtime, assetId);
    return deleted == 0 ? RepositoryResponse.noBody(404) : RepositoryResponse.noBody(204);
  }

  private RepositoryResponse getIndex(RepositoryRuntime runtime, String rawPath, boolean headOnly) {
    String base = normalizeDirectoryPath(rawPath);
    for (String candidate : indexCandidates(base)) {
      Optional<CachedAssetMetadata> snapshot = lookupCached(runtime, candidate);
      if (snapshot.isPresent()) {
        return reader.serveSnapshot(snapshot.get(), headOnly, candidate, runtime.rawContentDispositionOrDefault());
      }
    }
    throw new RepositoryExceptions.NotFoundException("You can't browse this way");
  }

  private WritePolicy enforceWritePolicy(RepositoryRuntime runtime, String path) {
    WritePolicy policy = WritePolicy.parse(runtime.writePolicy());
    if (policy == WritePolicy.DENY) {
      throw new RepositoryExceptions.WritePolicyDenied("Write policy DENY forbids writing " + path);
    }
    if (policy == WritePolicy.ALLOW_ONCE && !isMavenMetadataInYum(runtime, path)
        && assetDao.findAssetByPath(runtime.id(), path).isPresent()) {
      throw new RepositoryExceptions.WritePolicyDenied("Write policy ALLOW_ONCE forbids overwriting " + path);
    }
    return policy;
  }

  /**
   * {@code mvn deploy} into a Yum repository rewrites {@code maven-metadata.xml} on every release.
   * It is an index, not a package, so ALLOW_ONCE must not freeze it. Maven repositories have the
   * same exception.
   */
  private static boolean isMavenMetadataInYum(RepositoryRuntime runtime, String path) {
    if (runtime.format() != RepositoryFormat.YUM) return false;
    int name = path.lastIndexOf('/') + 1;
    if (!path.startsWith(MAVEN_METADATA, name)) return false;
    return switch (path.substring(name + MAVEN_METADATA.length())) {
      case "", ".md5", ".sha1", ".sha256", ".sha512" -> true;
      default -> false;
    };
  }

  private void ensureHosted(RepositoryRuntime runtime) {
    if (!runtime.isHosted()) {
      throw new RepositoryExceptions.MethodNotAllowed("Operation is only valid on hosted raw repositories");
    }
  }

  BlobStorage blobStorage(RepositoryRuntime runtime) {
    return blobStorageRegistry.forBlobStoreId(requireBlobStore(runtime));
  }

  long requireBlobStore(RepositoryRuntime runtime) {
    Long id = runtime.blobStoreId();
    if (id == null) {
      throw new IllegalStateException("Raw repository " + runtime.name() + " has no blob store assigned");
    }
    return id;
  }

  static boolean isDirectoryRequest(String rawPath) {
    return rawPath == null || rawPath.isBlank() || rawPath.endsWith("/");
  }

  static String[] indexCandidates(String directory) {
    return directory.isEmpty()
        ? new String[] {"index.html", "index.htm"}
        : new String[] {directory + "/index.html", directory + "/index.htm"};
  }

  public static String normalizeAssetPath(String rawPath) {
    String path = normalizeDirectoryPath(rawPath);
    if (path.isEmpty()) {
      throw new RepositoryExceptions.NotFoundException("Missing raw path");
    }
    return path;
  }

  static String normalizeDirectoryPath(String rawPath) {
    String path = rawPath == null ? "" : rawPath.trim().replaceAll("/+", "/");
    while (path.startsWith("/")) path = path.substring(1);
    while (path.endsWith("/")) path = path.substring(0, path.length() - 1);
    return path;
  }
}
