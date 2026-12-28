package com.github.klboke.kkrepo.server.migration;

import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.core.BlobReference;
import com.github.klboke.kkrepo.core.BlobStorage;
import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.http.UriPathDecoder;
import com.github.klboke.kkrepo.persistence.jdbc.api.AssetDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.BrowseNodeDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.ComponentDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.DockerRegistryDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.HuggingFaceRegistryDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.PersistenceHashes;
import com.github.klboke.kkrepo.persistence.jdbc.api.RepositoryDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.RepositoryIndexRebuildDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.AssetBlobRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.AssetRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.ComponentRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.RepositoryDataMigrationAssetRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.RepositoryRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.docker.DockerManifestRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.docker.DockerManifestReferenceRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.docker.DockerTagRecord;
import com.github.klboke.kkrepo.protocol.composer.ComposerPath;
import com.github.klboke.kkrepo.protocol.composer.ComposerPathParser;
import com.github.klboke.kkrepo.protocol.docker.DockerDigest;
import com.github.klboke.kkrepo.protocol.docker.DockerManifestDescriptor;
import com.github.klboke.kkrepo.protocol.docker.DockerManifestMetadata;
import com.github.klboke.kkrepo.protocol.docker.DockerPathParser;
import com.github.klboke.kkrepo.protocol.huggingface.HuggingFaceFileKind;
import com.github.klboke.kkrepo.protocol.huggingface.HuggingFacePath;
import com.github.klboke.kkrepo.protocol.huggingface.HuggingFacePathParser;
import com.github.klboke.kkrepo.protocol.maven.MavenContentType;
import com.github.klboke.kkrepo.protocol.maven.path.ChecksumPayload;
import com.github.klboke.kkrepo.protocol.maven.path.HashType;
import com.github.klboke.kkrepo.protocol.maven.path.MavenPath;
import com.github.klboke.kkrepo.protocol.maven.path.MavenPathParser;
import com.github.klboke.kkrepo.protocol.npm.NpmPathParser;
import com.github.klboke.kkrepo.server.alpine.AlpineRepositoryDataMigrationWriter;
import com.github.klboke.kkrepo.server.ansible.AnsibleGalaxyRepositoryDataMigrationWriter;
import com.github.klboke.kkrepo.server.apt.AptRepositoryDataMigrationWriter;
import com.github.klboke.kkrepo.server.blob.BlobReferenceCodec;
import com.github.klboke.kkrepo.server.blob.BlobTransactionCleanup;
import com.github.klboke.kkrepo.server.blob.TempBlobFiles;
import com.github.klboke.kkrepo.server.cache.AssetMetadataCache;
import com.github.klboke.kkrepo.server.cache.GroupMemberAssetCache;
import com.github.klboke.kkrepo.server.conan.ConanRepositoryDataMigrationWriter;
import com.github.klboke.kkrepo.server.conda.CondaRepositoryDataMigrationWriter;
import com.github.klboke.kkrepo.server.docker.DockerManifestParser;
import com.github.klboke.kkrepo.server.runtime.BlobStorageRegistry;
import com.github.klboke.kkrepo.server.npm.NpmGroupPackumentCache;
import com.github.klboke.kkrepo.server.pub.PubRepositoryDataMigrationWriter;
import com.github.klboke.kkrepo.server.r.RRepositoryDataMigrationWriter;
import com.github.klboke.kkrepo.server.swift.SwiftRepositoryDataMigrationWriter;
import com.github.klboke.kkrepo.server.terraform.TerraformRepositoryDataMigrationWriter;
import com.github.klboke.kkrepo.server.transaction.TransientTransactionRetry;
import java.nio.charset.StandardCharsets;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.stream.Stream;
import java.util.regex.Pattern;
import java.util.Objects;
import java.util.Collection;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

@Component
class RepositoryDataMigrationWriter {
  private static final Logger log = LoggerFactory.getLogger(RepositoryDataMigrationWriter.class);
  private static final Pattern BARE_DIGEST = Pattern.compile("[0-9a-fA-F]+");
  private static final int YUM_DOCUMENTS_PER_QUERY = 200;
  private static final int YUM_REPAIR_ATTEMPTS = 5;
  private static final String CREATED_BY = "nexus-migration";
  private static final ComposerPathParser COMPOSER_PATHS = new ComposerPathParser();

  private final RepositoryDao repositoryDao;
  private final ComponentDao componentDao;
  private final AssetDao assetDao;
  private final BrowseNodeDao browseNodeDao;
  private final BlobStorageRegistry blobStorageRegistry;
  private final RepositoryIndexRebuildDao indexRebuildDao;
  private final DockerRegistryDao dockerRegistryDao;
  private final DockerManifestParser dockerManifestParser;
  private final PubRepositoryDataMigrationWriter pubMigrationWriter;
  private final TerraformRepositoryDataMigrationWriter terraformMigrationWriter;
  private final SwiftRepositoryDataMigrationWriter swiftMigrationWriter;
  private final AnsibleGalaxyRepositoryDataMigrationWriter ansibleMigrationWriter;
  private CondaRepositoryDataMigrationWriter condaMigrationWriter;
  private AptRepositoryDataMigrationWriter aptMigrationWriter;
  private AlpineRepositoryDataMigrationWriter alpineMigrationWriter;
  private RRepositoryDataMigrationWriter rMigrationWriter;
  private com.github.klboke.kkrepo.server.gitlfs.GitLfsMigrationWriter gitLfsMigrationWriter;

  @Autowired
  void setGitLfsMigrationWriter(com.github.klboke.kkrepo.server.gitlfs.GitLfsMigrationWriter writer) {
    this.gitLfsMigrationWriter = writer;
  }
  private ConanRepositoryDataMigrationWriter conanMigrationWriter;
  private HuggingFaceRegistryDao huggingFaceRegistry;
  private final TransientTransactionRetry transactionRetry;
  private final MavenPathParser mavenPathParser = new MavenPathParser();
  private AssetMetadataCache assetMetadataCache;
  private NpmGroupPackumentCache npmGroupPackumentCache;
  private GroupMemberAssetCache groupMemberAssetCache;

  @Autowired
  void setNpmMigrationCaches(AssetMetadataCache assetMetadataCache,
      NpmGroupPackumentCache npmGroupPackumentCache, GroupMemberAssetCache groupMemberAssetCache) {
    this.assetMetadataCache = assetMetadataCache;
    this.npmGroupPackumentCache = npmGroupPackumentCache;
    this.groupMemberAssetCache = groupMemberAssetCache;
  }

  RepositoryDataMigrationWriter(
      RepositoryDao repositoryDao,
      ComponentDao componentDao,
      AssetDao assetDao,
      BrowseNodeDao browseNodeDao,
      BlobStorageRegistry blobStorageRegistry,
      RepositoryIndexRebuildDao indexRebuildDao,
      DockerRegistryDao dockerRegistryDao,
      DockerManifestParser dockerManifestParser,
      PubRepositoryDataMigrationWriter pubMigrationWriter,
      TransientTransactionRetry transactionRetry) {
    this(
        repositoryDao,
        componentDao,
        assetDao,
        browseNodeDao,
        blobStorageRegistry,
        indexRebuildDao,
        dockerRegistryDao,
        dockerManifestParser,
        pubMigrationWriter,
        null,
        null,
        null,
        transactionRetry);
  }

  RepositoryDataMigrationWriter(
      RepositoryDao repositoryDao,
      ComponentDao componentDao,
      AssetDao assetDao,
      BrowseNodeDao browseNodeDao,
      BlobStorageRegistry blobStorageRegistry,
      RepositoryIndexRebuildDao indexRebuildDao,
      DockerRegistryDao dockerRegistryDao,
      DockerManifestParser dockerManifestParser,
      PubRepositoryDataMigrationWriter pubMigrationWriter,
      TerraformRepositoryDataMigrationWriter terraformMigrationWriter,
      TransientTransactionRetry transactionRetry) {
    this(
        repositoryDao,
        componentDao,
        assetDao,
        browseNodeDao,
        blobStorageRegistry,
        indexRebuildDao,
        dockerRegistryDao,
        dockerManifestParser,
        pubMigrationWriter,
        terraformMigrationWriter,
        null,
        null,
        transactionRetry);
  }

  RepositoryDataMigrationWriter(
      RepositoryDao repositoryDao,
      ComponentDao componentDao,
      AssetDao assetDao,
      BrowseNodeDao browseNodeDao,
      BlobStorageRegistry blobStorageRegistry,
      RepositoryIndexRebuildDao indexRebuildDao,
      DockerRegistryDao dockerRegistryDao,
      DockerManifestParser dockerManifestParser,
      PubRepositoryDataMigrationWriter pubMigrationWriter,
      TerraformRepositoryDataMigrationWriter terraformMigrationWriter,
      SwiftRepositoryDataMigrationWriter swiftMigrationWriter,
      TransientTransactionRetry transactionRetry) {
    this(
        repositoryDao,
        componentDao,
        assetDao,
        browseNodeDao,
        blobStorageRegistry,
        indexRebuildDao,
        dockerRegistryDao,
        dockerManifestParser,
        pubMigrationWriter,
        terraformMigrationWriter,
        swiftMigrationWriter,
        null,
        transactionRetry);
  }

  @Autowired
  RepositoryDataMigrationWriter(
      RepositoryDao repositoryDao,
      ComponentDao componentDao,
      AssetDao assetDao,
      BrowseNodeDao browseNodeDao,
      BlobStorageRegistry blobStorageRegistry,
      RepositoryIndexRebuildDao indexRebuildDao,
      DockerRegistryDao dockerRegistryDao,
      DockerManifestParser dockerManifestParser,
      PubRepositoryDataMigrationWriter pubMigrationWriter,
      TerraformRepositoryDataMigrationWriter terraformMigrationWriter,
      SwiftRepositoryDataMigrationWriter swiftMigrationWriter,
      AnsibleGalaxyRepositoryDataMigrationWriter ansibleMigrationWriter,
      TransientTransactionRetry transactionRetry) {
    this.repositoryDao = repositoryDao;
    this.componentDao = componentDao;
    this.assetDao = assetDao;
    this.browseNodeDao = browseNodeDao;
    this.blobStorageRegistry = blobStorageRegistry;
    this.indexRebuildDao = indexRebuildDao;
    this.dockerRegistryDao = dockerRegistryDao;
    this.dockerManifestParser = dockerManifestParser;
    this.pubMigrationWriter = pubMigrationWriter;
    this.terraformMigrationWriter = terraformMigrationWriter;
    this.swiftMigrationWriter = swiftMigrationWriter;
    this.ansibleMigrationWriter = ansibleMigrationWriter;
    this.transactionRetry = transactionRetry;
  }

  @Autowired(required = false)
  void setCondaMigrationWriter(CondaRepositoryDataMigrationWriter condaMigrationWriter) {
    this.condaMigrationWriter = condaMigrationWriter;
  }

  @Autowired(required = false)
  void setAptMigrationWriter(AptRepositoryDataMigrationWriter aptMigrationWriter) {
    this.aptMigrationWriter = aptMigrationWriter;
  }

  @Autowired(required = false)
  void setAlpineMigrationWriter(AlpineRepositoryDataMigrationWriter alpineMigrationWriter) {
    this.alpineMigrationWriter = alpineMigrationWriter;
  }

  @Autowired(required = false)
  void setRMigrationWriter(RRepositoryDataMigrationWriter rMigrationWriter) {
    this.rMigrationWriter = rMigrationWriter;
  }

  @Autowired(required = false)
  void setConanMigrationWriter(ConanRepositoryDataMigrationWriter conanMigrationWriter) {
    this.conanMigrationWriter = conanMigrationWriter;
  }

  @Autowired(required = false)
  void setHuggingFaceRegistry(HuggingFaceRegistryDao huggingFaceRegistry) {
    this.huggingFaceRegistry = huggingFaceRegistry;
  }

  NpmPackumentSnapshot captureNpmPackument(long repositoryId, String path) {
    return NpmPackumentSnapshot.of(assetDao.findAssetByPath(repositoryId, path));
  }

  WriteResult write(long targetRepositoryId, RepositoryDataMigrationAssetRecord source, InputStream body,
      String responseContentType, boolean validateSize) {
    return write(targetRepositoryId, source, body, responseContentType, validateSize, null);
  }

  WriteResult write(long targetRepositoryId, RepositoryDataMigrationAssetRecord source, InputStream body,
      String responseContentType, boolean validateSize, NpmPackumentSnapshot expectedPackument) {
    return write(targetRepositoryId, source, body, responseContentType, validateSize, expectedPackument, result -> { });
  }

  /** @param stored called in the transaction that stores the file. If it throws, the file is not stored */
  WriteResult write(long targetRepositoryId, RepositoryDataMigrationAssetRecord source, InputStream body,
      String responseContentType, boolean validateSize, NpmPackumentSnapshot expectedPackument,
      Consumer<WriteResult> stored) {
    if (RepositoryDataMigrationPaths.requiresRefresh(source.format(), source.sourcePath())
        && expectedPackument == null) {
      throw new IllegalArgumentException("Capture the npm packument before downloading its replacement");
    }
    RepositoryRecord repository = repositoryDao.findById(targetRepositoryId)
        .orElseThrow(() -> new IllegalArgumentException("target repository not found: " + targetRepositoryId));
    if (repository.format() == RepositoryFormat.OHPM) {
      throw new IllegalArgumentException("OHPM requires its independent import workflow");
    }
    if (repository.blobStoreId() == null) {
      throw new IllegalArgumentException("target repository has no blob store: " + repository.name());
    }
    BlobStorage storage = blobStorageRegistry.forBlobStoreId(repository.blobStoreId());
    if (repository.format() == RepositoryFormat.GITLFS) {
      var migrated = gitLfsMigrationWriter.write(repository, source, body);
      return new WriteResult(migrated.componentId(), migrated.assetId(), migrated.assetBlobId(), migrated.objectKey());
    }
    if (repository.format() == RepositoryFormat.PUB) {
      if (pubMigrationWriter == null) {
        throw new IllegalStateException("Pub migration writer is not configured");
      }
      PubRepositoryDataMigrationWriter.MigratedAsset migrated = pubMigrationWriter.write(
          repository, storage, source, body, responseContentType, validateSize);
      return new WriteResult(
          migrated.componentId(), migrated.assetId(), migrated.assetBlobId(), migrated.assetBlobObjectKey());
    }
    if (repository.format() == RepositoryFormat.TERRAFORM) {
      if (terraformMigrationWriter == null) {
        throw new IllegalStateException("Terraform migration writer is not configured");
      }
      TerraformRepositoryDataMigrationWriter.MigratedAsset migrated = terraformMigrationWriter.write(
          repository, source, body, responseContentType, validateSize);
      return new WriteResult(
          migrated.componentId(), migrated.assetId(), migrated.assetBlobId(), migrated.assetBlobObjectKey());
    }
    if (repository.format() == RepositoryFormat.SWIFT) {
      if (swiftMigrationWriter == null) {
        throw new IllegalStateException("Swift migration writer is not configured");
      }
      SwiftRepositoryDataMigrationWriter.MigratedAsset migrated = swiftMigrationWriter.write(
          repository, source, body, validateSize);
      return new WriteResult(
          migrated.componentId(), migrated.assetId(), migrated.assetBlobId(), migrated.assetBlobObjectKey());
    }
    if (repository.format() == RepositoryFormat.ANSIBLEGALAXY) {
      if (ansibleMigrationWriter == null) {
        throw new IllegalStateException("Ansible Galaxy migration writer is not configured");
      }
      AnsibleGalaxyRepositoryDataMigrationWriter.MigratedAsset migrated =
          ansibleMigrationWriter.write(repository, source, body, validateSize);
      return new WriteResult(
          migrated.componentId(), migrated.assetId(), migrated.assetBlobId(),
          migrated.assetBlobObjectKey());
    }
    if (repository.format() == RepositoryFormat.CONDA) {
      if (condaMigrationWriter == null) {
        throw new IllegalStateException("Conda migration writer is not configured");
      }
      CondaRepositoryDataMigrationWriter.MigratedAsset migrated = condaMigrationWriter.write(
          repository, source, body, responseContentType, validateSize);
      return new WriteResult(
          migrated.componentId(), migrated.assetId(), migrated.assetBlobId(),
          migrated.assetBlobObjectKey());
    }
    if (repository.format() == RepositoryFormat.APT) {
      if (aptMigrationWriter == null) {
        throw new IllegalStateException("APT migration writer is not configured");
      }
      AptRepositoryDataMigrationWriter.MigratedAsset migrated = aptMigrationWriter.write(
          repository, source, body, validateSize);
      return new WriteResult(
          migrated.componentId(), migrated.assetId(), migrated.assetBlobId(),
          migrated.assetBlobObjectKey());
    }
    if (repository.format() == RepositoryFormat.ALPINE) {
      if (alpineMigrationWriter == null) {
        throw new IllegalStateException("Alpine migration writer is not configured");
      }
      AlpineRepositoryDataMigrationWriter.MigratedAsset migrated = alpineMigrationWriter.write(
          repository, source, body, validateSize);
      return new WriteResult(
          migrated.componentId(), migrated.assetId(), migrated.assetBlobId(),
          migrated.assetBlobObjectKey());
    }
    if (repository.format() == RepositoryFormat.R) {
      if (rMigrationWriter == null) {
        throw new IllegalStateException("R migration writer is not configured");
      }
      RRepositoryDataMigrationWriter.MigratedAsset migrated = rMigrationWriter.write(
          repository, source, body, validateSize);
      return new WriteResult(
          migrated.componentId(), migrated.assetId(), migrated.assetBlobId(),
          migrated.assetBlobObjectKey());
    }
    if (repository.format() == RepositoryFormat.CONAN) {
      if (conanMigrationWriter == null) {
        throw new IllegalStateException("Conan migration writer is not configured");
      }
      ConanRepositoryDataMigrationWriter.MigratedAsset migrated = conanMigrationWriter.write(
          repository, source, body, responseContentType, validateSize);
      return new WriteResult(
          migrated.componentId(), migrated.assetId(), migrated.assetBlobId(),
          migrated.assetBlobObjectKey());
    }
    HuggingFaceMigrationIdentity huggingFaceIdentity = repository.format()
            == RepositoryFormat.HUGGINGFACE
        ? requireHuggingFaceMigrationIdentity(source)
        : null;
    DigestedUpload upload = uploadWithDigests(repository, storage, source, body, validateSize);
    Map<MavenPath, ChecksumUpload> checksumUploads = new LinkedHashMap<>();
    Map<MavenPath, WriteResult> checksumResults = new LinkedHashMap<>();
    try {
      validateHuggingFaceMigration(source, upload, huggingFaceIdentity);
      checksumUploads.putAll(generatedMavenChecksumUploads(repository, storage, source, upload.digests()));
      String contentType = firstNonBlank(source.contentType(), responseContentType);
      WriteResult result = transactionRetry.execute(
          "Persist migrated asset " + repository.name() + "/" + source.sourcePath(),
          () -> {
            if (repository.format() == RepositoryFormat.DOCKER && dockerRegistryDao != null) {
              dockerRegistryDao.lockRepositoryForMutation(repository.id());
            }
            WriteResult persisted = persist(
                repository, source, upload, contentType, null, expectedPackument, null, null);
            indexMigratedDockerAsset(repository, source, upload, contentType, persisted);
            projectMigratedHuggingFace(
                repository, source, upload, contentType, persisted, huggingFaceIdentity);
            // Recheck under the transaction's row locks after uploading, on every retry.
            Map<String, Long> sizes = new LinkedHashMap<>();
            checksumUploads.values().forEach(item -> {
              Digests digest = item.upload().digests();
              sizes.put(digest.sha256(), digest.size());
            });
            var reusable = sizes.isEmpty() ? Map.<String, AssetBlobRecord>of()
                : assetDao.findReusableBlobsBySha256(repository.blobStoreId(), sizes);
            Map<String, Long> siblings = new LinkedHashMap<>();
            for (Map.Entry<MavenPath, ChecksumUpload> entry : checksumUploads.entrySet()) {
              ChecksumUpload checksum = entry.getValue();
              WriteResult persistedChecksum = persist(
                  repository, checksum.source(), checksum.upload(), MavenContentType.CHECKSUM,
                  persisted.componentId(), null, reusable, null);
              siblings.put(checksum.source().sourcePath(), persistedChecksum.assetId());
              checksumResults.put(entry.getKey(), persistedChecksum);
            }
            if (!siblings.isEmpty()) {
              browseNodeDao.upsertSiblingAssets(repository.id(), siblings, persisted.componentId());
            }
            stored.accept(persisted);
            return persisted;
          });
      cleanupUnusedUploadedBlob(storage, repository.blobStoreId(), upload, result);
      for (Map.Entry<MavenPath, ChecksumUpload> entry : checksumUploads.entrySet()) {
        cleanupUnusedUploadedBlob(
            storage, repository.blobStoreId(), entry.getValue().upload(), checksumResults.get(entry.getKey()));
      }
      deleteTemp(upload);
      checksumUploads.values().forEach(checksum -> deleteTemp(checksum.upload()));
      return result;
    } catch (RuntimeException e) {
      cleanupUploadedBlob(storage, repository.blobStoreId(), upload);
      checksumUploads.values()
          .forEach(checksum -> cleanupUploadedBlob(storage, repository.blobStoreId(), checksum.upload()));
      deleteTemp(upload);
      checksumUploads.values().forEach(checksum -> deleteTemp(checksum.upload()));
      throw e;
    }
  }

  /**
   * A checksum file that is exactly a hex digest, but not the digest of the maven-metadata.xml on the target.
   *
   * @param payload the correct content, or null if one of the two files cannot be read
   * @param unreadable the path of the file that cannot be read, or null
   * @param failure the reason, or null
   */
  record OutdatedYumChecksum(AssetRecord document, AssetRecord checksum, byte[] payload, String unreadable, Exception failure) {}

  /** Files are read from storage only if the recorded digests do not prove that they agree. */
  List<OutdatedYumChecksum> findOutdatedYumChecksums(long repositoryId, Collection<String> paths) {
    List<String> documents = paths.stream().map(RepositoryDataMigrationPaths::yumMavenMetadataDocument)
        .filter(Objects::nonNull).distinct().toList();
    List<OutdatedYumChecksum> outdated = new ArrayList<>();
    for (int i = 0; i < documents.size(); i += YUM_DOCUMENTS_PER_QUERY) {
      List<String> group = documents.subList(i, Math.min(i + YUM_DOCUMENTS_PER_QUERY, documents.size()));
      Map<String, AssetRecord> assets = new HashMap<>(assetDao.findAssetsByPaths(repositoryId, group.stream()
          .flatMap(document -> Stream.concat(
              Stream.of(document), Stream.of(HashType.values()).map(type -> document + "." + type.ext())))
          .toList()));
      assets.values().removeIf(asset -> asset.assetBlobId() == null);
      Map<Long, AssetBlobRecord> blobs = assetDao.findBlobsByIds(
          assets.values().stream().map(AssetRecord::assetBlobId).toList());
      for (String path : group) {
        AssetRecord document = assets.get(path);
        AssetBlobRecord xml = document == null ? null : blobs.get(document.assetBlobId());
        if (xml == null) continue;
        for (HashType type : HashType.values()) {
          AssetRecord checksum = assets.get(path + "." + type.ext());
          AssetBlobRecord blob = checksum == null ? null : blobs.get(checksum.assetBlobId());
          MessageDigest digest = digest(type.javaAlgorithm());
          if (blob == null || blob.size() != digest.getDigestLength() * 2L) continue;
          String recorded = recordedDigest(xml, type);
          if (recorded != null && hex(digest("SHA-256").digest(ChecksumPayload.format(recorded))).equals(blob.sha256())) continue;
          String reading = checksum.path();
          try {
            String content = new String(readBlob(blob), StandardCharsets.ISO_8859_1);
            if (!BARE_DIGEST.matcher(content).matches()) continue;
            reading = path;
            byte[] payload = ChecksumPayload.format(
                recorded != null ? recorded : hex(digestBlob(xml, digest)));
            if (!content.equalsIgnoreCase(new String(payload, StandardCharsets.ISO_8859_1))) {
              outdated.add(new OutdatedYumChecksum(document, checksum, payload, null, null));
            }
          } catch (RuntimeException e) {
            log.warn("Cannot compare {} with its document", checksum.path(), e);
            outdated.add(new OutdatedYumChecksum(document, checksum, null, reading,
                new IllegalStateException("Cannot read " + reading + ": " + e.getMessage(), e)));
          }
        }
      }
    }
    return outdated;
  }

  /**
   * Makes the checksum files of a hosted Yum repository agree with their maven-metadata.xml.
   *
   * <p>Each job calls this after its last import of a repository. Thus the job that ends last sees the files of all
   * jobs and replicas. A proxy keeps the source bytes, because it refreshes each file at a different time.
   *
   * @param repaired called for each replaced file, in the transaction that replaces it
   * @return the files that could not be repaired or read
   */
  Map<String, Exception> repairYumChecksums(long repositoryId, Collection<String> paths,
      BiConsumer<String, WriteResult> repaired) {
    RepositoryRecord repository = repositoryDao.findById(repositoryId)
        .orElseThrow(() -> new IllegalArgumentException("target repository not found: " + repositoryId));
    Map<String, Exception> failures = new LinkedHashMap<>();
    if (repository.type() != RepositoryType.HOSTED) return failures;
    Collection<String> remaining = paths;
    for (int attempt = 0; attempt < YUM_REPAIR_ATTEMPTS && !remaining.isEmpty(); attempt++) {
      failures.clear();
      for (OutdatedYumChecksum item : findOutdatedYumChecksums(repositoryId, remaining)) {
        if (item.failure() != null) {
          failures.put(item.unreadable(), item.failure());
          continue;
        }
        try {
          repairYumChecksum(repository, item, repaired);
        } catch (StaleNpmPackumentException e) {
          // The next attempt reads both files again.
          failures.put(item.checksum().path(), new IllegalStateException(
              item.checksum().path() + " or its document changed during the repair", e));
        } catch (RuntimeException e) {
          failures.put(item.checksum().path(), e);
        }
      }
      remaining = List.copyOf(failures.keySet());
    }
    return failures;
  }

  private void repairYumChecksum(RepositoryRecord repository, OutdatedYumChecksum item,
      BiConsumer<String, WriteResult> repaired) {
    AssetRecord checksum = item.checksum();
    Digests digests = digestsOf(item.payload());
    BlobStorage storage = blobStorageRegistry.forBlobStoreId(repository.blobStoreId());
    var upload = new DigestedUpload(storage.put(repository.name(), checksum.path(),
        new ByteArrayInputStream(item.payload()), digests.size(), digests.sha256()), digests, null, true);
    try {
      WriteResult result = transactionRetry.execute("Repair checksum " + repository.name() + "/" + checksum.path(), () -> {
        // The document cannot change before the new checksum is committed. Both files are locked in the order of
        // their ids, as in a directory deletion.
        var locked = assetDao.findAssetsByIdsForUpdate(List.of(item.document().id(), checksum.id()));
        AssetRecord current = locked.get(checksum.id());
        if (current == null || !NpmPackumentSnapshot.of(Optional.of(item.document())).equals(NpmPackumentSnapshot.of(
            Optional.ofNullable(locked.get(item.document().id()))))) {
          throw new StaleNpmPackumentException();
        }
        WriteResult persisted = persist(repository, yumChecksumSource(checksum, digests.size()), upload,
            current.contentType(), current.componentId(), NpmPackumentSnapshot.of(Optional.of(checksum)),
            assetDao.findReusableBlobsBySha256(repository.blobStoreId(), Map.of(digests.sha256(), digests.size())),
            current);
        repaired.accept(checksum.path(), persisted);
        return persisted;
      });
      cleanupUnusedUploadedBlob(storage, repository.blobStoreId(), upload, result);
    } catch (RuntimeException e) {
      cleanupUploadedBlob(storage, repository.blobStoreId(), upload);
      throw e;
    }
  }

  private static RepositoryDataMigrationAssetRecord yumChecksumSource(AssetRecord checksum, long size) {
    return new RepositoryDataMigrationAssetRecord(null, 0, null, null, checksum.path(), checksum.pathHash(),
        checksum.format(), null, null, null, null, checksum.contentType(), size, null, null,
        checksum.lastDownloadedAt(), null, null, CREATED_BY, null, null, 0, null, null, null, null, null, null,
        Map.of(), null);
  }

  private static String recordedDigest(AssetBlobRecord blob, HashType type) {
    String known = switch (type) {
      case MD5 -> blob.md5();
      case SHA1 -> blob.sha1();
      case SHA256 -> blob.sha256();
      case SHA512 -> blob.attributes() != null && blob.attributes().get("sha512") instanceof String value
          ? value : null;
    };
    return known == null || known.isBlank() ? null : known;
  }

  private byte[] readBlob(AssetBlobRecord blob) {
    try (InputStream content = openBlob(blob)) {
      return content.readAllBytes();
    } catch (IOException e) {
      throw new UncheckedIOException("Failed to read blob " + blob.objectKey(), e);
    }
  }

  // A document has no size limit, thus it is not read into memory.
  private byte[] digestBlob(AssetBlobRecord blob, MessageDigest digest) {
    try (InputStream content = openBlob(blob)) {
      streamWithDigests(content, OutputStream.nullOutputStream(), digest);
      return digest.digest();
    } catch (IOException e) {
      throw new UncheckedIOException("Failed to read blob " + blob.objectKey(), e);
    }
  }

  private InputStream openBlob(AssetBlobRecord blob) {
    return blobStorageRegistry.forBlobStoreId(blob.blobStoreId()).get(BlobReferenceCodec.reference(
        blob.blobRef(), blob.objectKey(), blob.sha256(), blob.size()))
        .orElseThrow(() -> new IllegalStateException("Blob content is missing: " + blob.objectKey()));
  }

  private static Digests digestsOf(byte[] content) {
    return new Digests(
        hex(digest(HashType.MD5.javaAlgorithm()).digest(content)),
        hex(digest(HashType.SHA1.javaAlgorithm()).digest(content)),
        hex(digest(HashType.SHA256.javaAlgorithm()).digest(content)),
        hex(digest(HashType.SHA512.javaAlgorithm()).digest(content)), content.length);
  }

  private Map<MavenPath, ChecksumUpload> generatedMavenChecksumUploads(
      RepositoryRecord repository,
      BlobStorage storage,
      RepositoryDataMigrationAssetRecord source,
      Digests digests) {
    if (repository.format() != RepositoryFormat.MAVEN2) {
      return Map.of();
    }
    MavenPath mainPath = mavenPathParser.parsePath(source.sourcePath());
    if (!RepositoryDataMigrationPaths.shouldGenerateMavenChecksumSiblings(mainPath)) {
      return Map.of();
    }
    Map<GeneratedMavenChecksum, Digests> payloads = new LinkedHashMap<>();
    Map<String, Long> sizes = new LinkedHashMap<>();
    for (var checksum : generatedMavenChecksums(mainPath, digests)) {
      byte[] bytes = checksum.payload();
      Digests hashes = digestsOf(bytes);
      payloads.put(checksum, hashes);
      sizes.put(hashes.sha256(), hashes.size());
    }
    var existing = assetDao.findReusableBlobsBySha256(repository.blobStoreId(), sizes);
    Map<MavenPath, ChecksumUpload> uploads = new LinkedHashMap<>();
    try {
      for (var entry : payloads.entrySet()) {
        var checksum = entry.getKey();
        var hashes = entry.getValue();
        var previous = existing.get(hashes.sha256());
        String path = checksum.path().path();
        // The four tiny checksum payloads already live in memory.
        BlobReference ref = previous == null
            ? storage.put(repository.name(), path, new ByteArrayInputStream(checksum.payload()),
                hashes.size(), hashes.sha256())
            : BlobReferenceCodec.reference(previous.blobRef(), previous.objectKey(), previous.sha256(), previous.size());
        var staged = new DigestedUpload(ref, hashes, null, previous == null);
        uploads.put(checksum.path(), new ChecksumUpload(generatedChecksumSource(source, path, hashes.size()), staged));
      }
      return uploads;
    } catch (RuntimeException e) {
      uploads.values().forEach(checksum -> cleanupUploadedBlob(storage, repository.blobStoreId(), checksum.upload()));
      uploads.values().forEach(checksum -> deleteTemp(checksum.upload()));
      throw e;
    }
  }

  private static HuggingFaceMigrationIdentity requireHuggingFaceMigrationIdentity(
      RepositoryDataMigrationAssetRecord source) {
    String rawPath = source == null || source.sourcePath() == null
        ? "" : source.sourcePath().trim();
    while (rawPath.startsWith("/")) rawPath = rawPath.substring(1);
    HuggingFacePath parsed = new HuggingFacePathParser().parse(rawPath);
    if (parsed.kind() != HuggingFacePath.Kind.RESOLVE
        || !HuggingFacePathParser.isCommit(parsed.revision())) {
      throw new IllegalStateException(
          "Hugging Face migration requires a commit-pinned resolve asset: " + rawPath);
    }
    String commit = parsed.revision().toLowerCase(java.util.Locale.ROOT);
    String canonicalPath = parsed.repoId() + "/resolve/" + commit + "/" + parsed.filePath();
    if (!canonicalPath.equals(rawPath)) {
      throw new IllegalStateException(
          "Hugging Face migration path is not canonical: " + rawPath);
    }
    if (source.version() == null || !commit.equalsIgnoreCase(source.version())) {
      throw new IllegalStateException(
          "Hugging Face migration component version must be the full commit: " + rawPath);
    }
    int slash = parsed.repoId().indexOf('/');
    String expectedNamespace = slash < 0 ? null : parsed.repoId().substring(0, slash);
    String expectedName = slash < 0 ? parsed.repoId() : parsed.repoId().substring(slash + 1);
    if (!java.util.Objects.equals(blankToNull(source.namespace()), expectedNamespace)
        || !expectedName.equals(source.name())) {
      throw new IllegalStateException(
          "Hugging Face migration component identity disagrees with resolve path: " + rawPath);
    }
    return new HuggingFaceMigrationIdentity(
        parsed.repoId(), commit, parsed.filePath(),
        parsed.repoId() + "/" + commit + "/" + parsed.filePath());
  }

  private static void validateHuggingFaceMigration(
      RepositoryDataMigrationAssetRecord source,
      DigestedUpload upload,
      HuggingFaceMigrationIdentity identity) {
    if (identity == null) return;
    String expectedSha256 = sourceSha256(source.metadata());
    if (expectedSha256 == null) {
      throw new IllegalStateException(
          "Hugging Face migration requires a source SHA-256: " + source.sourcePath());
    }
    if (!expectedSha256.equalsIgnoreCase(upload.digests().sha256())) {
      throw new IllegalStateException(
          "Hugging Face migration checksum mismatch: " + source.sourcePath());
    }
  }

  private void projectMigratedHuggingFace(
      RepositoryRecord repository,
      RepositoryDataMigrationAssetRecord source,
      DigestedUpload upload,
      String contentType,
      WriteResult persisted,
      HuggingFaceMigrationIdentity identity) {
    if (identity == null) return;
    if (huggingFaceRegistry == null || persisted.componentId() == null) {
      throw new IllegalStateException("Hugging Face migration registry is not configured");
    }
    Instant observedAt = source.sourceLastUpdatedAt() == null
        ? Instant.now() : source.sourceLastUpdatedAt();
    HuggingFaceRegistryDao.ModelRevision revision = huggingFaceRegistry.upsertRevision(
        new HuggingFaceRegistryDao.ModelRevision(
            null, repository.id(), identity.repoId(), identity.commit(),
            persisted.componentId(), null, null, null, false, false, null, null, null,
            observedAt, Instant.now()));
    huggingFaceRegistry.upsertFileMetadata(new HuggingFaceRegistryDao.ModelFile(
        null, revision.id(), repository.id(), identity.repoId(), identity.commit(),
        identity.filePath(), persisted.assetId(), persisted.componentId(), null, null, null,
        upload.digests().size(), upload.digests().sha256(), contentType,
        HuggingFaceFileKind.classify(identity.filePath()).name(),
        HuggingFaceRegistryDao.FILE_READY, 0L, null, null, Instant.now()));
  }

  private static String sourceSha256(Object value) {
    Object found = findMetadataKey(value, "sha256");
    if (found == null) found = findMetadataKey(value, "sha-256");
    String text = found == null ? null : found.toString().trim();
    return text != null && text.matches("(?i)[0-9a-f]{64}") ? text : null;
  }

  private static Object findMetadataKey(Object value, String wanted) {
    if (value instanceof Map<?, ?> map) {
      String normalizedWanted = normalizedMetadataKey(wanted);
      for (Map.Entry<?, ?> entry : map.entrySet()) {
        if (entry.getKey() != null
            && normalizedMetadataKey(entry.getKey()).equals(normalizedWanted)) {
          return entry.getValue();
        }
      }
      for (Object child : map.values()) {
        Object found = findMetadataKey(child, wanted);
        if (found != null) return found;
      }
    } else if (value instanceof Iterable<?> iterable) {
      for (Object child : iterable) {
        Object found = findMetadataKey(child, wanted);
        if (found != null) return found;
      }
    }
    return null;
  }

  private static String normalizedMetadataKey(Object value) {
    return String.valueOf(value).replaceAll("[^A-Za-z0-9]", "")
        .toLowerCase(java.util.Locale.ROOT);
  }

  private static RepositoryDataMigrationAssetRecord generatedChecksumSource(
      RepositoryDataMigrationAssetRecord source,
      String checksumPath,
      long payloadSize) {
    LinkedHashMap<String, Object> metadata = new LinkedHashMap<>();
    metadata.put("source", "nexus-repository-data-migration");
    metadata.put("generatedFrom", source.sourcePath());
    putIfPresent(metadata, "generatedFromSourceAssetId", source.sourceAssetId());
    putIfPresent(metadata, "generatedFromSourceBlobRef", source.sourceBlobRef());
    return new RepositoryDataMigrationAssetRecord(
        null,
        source.repositoryJobId(),
        null,
        source.sourceComponentId(),
        checksumPath,
        null,
        source.format(),
        source.namespace(),
        source.name(),
        source.version(),
        "checksum",
        MavenContentType.CHECKSUM,
        payloadSize,
        null,
        source.sourceLastUpdatedAt(),
        source.sourceLastDownloadedAt(),
        source.sourceBlobCreatedAt(),
        source.sourceBlobUpdatedAt(),
        firstNonBlank(source.sourceCreatedBy(), CREATED_BY),
        source.sourceCreatedByIp(),
        null,
        0,
        null,
        null,
        null,
        null,
        null,
        null,
        Map.copyOf(metadata),
        source.discoveredAt());
  }

  private static List<GeneratedMavenChecksum> generatedMavenChecksums(MavenPath mainPath, Digests digests) {
    return generatedMavenChecksums(mainPath, digests.md5(), digests.sha1(), digests.sha256(), digests.sha512());
  }

  static List<GeneratedMavenChecksum> generatedMavenChecksums(
      MavenPath mainPath,
      String md5,
      String sha1,
      String sha256,
      String sha512) {
    return List.of(
        new GeneratedMavenChecksum(mainPath.hash(HashType.MD5), ChecksumPayload.format(md5)),
        new GeneratedMavenChecksum(mainPath.hash(HashType.SHA1), ChecksumPayload.format(sha1)),
        new GeneratedMavenChecksum(mainPath.hash(HashType.SHA256), ChecksumPayload.format(sha256)),
        new GeneratedMavenChecksum(mainPath.hash(HashType.SHA512), ChecksumPayload.format(sha512)));
  }

  private WriteResult persist(
      RepositoryRecord repository,
      RepositoryDataMigrationAssetRecord source,
      DigestedUpload upload,
      String contentType,
      Long componentIdOverride,
      NpmPackumentSnapshot expectedPackument,
      Map<String, AssetBlobRecord> checksumBlobs,
      AssetRecord repairedChecksum) {
    Instant now = Instant.now();
    Instant lastUpdatedAt = source.sourceLastUpdatedAt() == null ? now : source.sourceLastUpdatedAt();
    BlobReference ref = upload.reference();
    Digests digests = upload.digests();
    String blobRef = BlobReferenceCodec.format(ref);
    MigratedCargoMetadata cargoMetadata = repository.format() == RepositoryFormat.CARGO
        ? migratedCargoMetadata(source, upload)
        : null;

    String browsePath = repository.format() == RepositoryFormat.HUGGINGFACE
        ? requireHuggingFaceMigrationIdentity(source).browsePath()
        : source.sourcePath();
    if (checksumBlobs == null) {
      browseNodeDao.guardRootCreation(repository.id(), browsePath);
    }
    assetDao.prepareWrite(repository.id(), repository.format(), source.sourcePath());
    Optional<AssetRecord> existing = assetDao.findAssetByPath(repository.id(), source.sourcePath());
    if (expectedPackument != null) {
      // Recheck the durable blob binding after the row lock. A competing replica may have
      // committed newer metadata while this worker downloaded its response. Such a response
      // must be fetched again, never replayed by the transaction-only retry below.
      if (existing.isPresent()) existing = assetDao.findAssetByIdForUpdate(existing.get().id());
      if (!expectedPackument.equals(NpmPackumentSnapshot.of(existing))) {
        throw new StaleNpmPackumentException();
      }
    }
    Long previousBlobId = existing.map(AssetRecord::assetBlobId).orElse(null);

    AssetBlobRecord persistedBlob = checksumBlobs == null
        ? assetDao.findReusableBlobBySha256(repository.blobStoreId(), digests.sha256(), digests.size()).orElse(null)
        : checksumBlobs.get(digests.sha256());
    if (persistedBlob == null && !upload.uploaded()) {
      throw new IllegalStateException("Reusable blob disappeared during migration of " + source.sourcePath());
    }
    long blobId;
    if (persistedBlob == null) {
      Map<String, Object> blobAttributes = blobAttributes(digests);
      AssetBlobRecord blobRecord = new AssetBlobRecord(
          null,
          repository.blobStoreId(),
          blobRef,
          PersistenceHashes.blobRefHash(blobRef),
          ref.objectKey(),
          PersistenceHashes.objectKeyHash(ref.objectKey()),
          digests.sha1(),
          digests.sha256(),
          digests.md5(),
          digests.size(),
          contentType,
          firstNonBlank(source.sourceCreatedBy(), CREATED_BY),
          source.sourceCreatedByIp(),
          source.sourceBlobCreatedAt() == null ? now : source.sourceBlobCreatedAt(),
          source.sourceBlobUpdatedAt() == null ? now : source.sourceBlobUpdatedAt(),
          blobAttributes);
      persistedBlob = assetDao.insertBlobOrFindExisting(blobRecord);
      blobId = persistedBlob.id();
    } else {
      blobId = persistedBlob.id();
      updateReusableBlobAttributesIfNeeded(persistedBlob, digests);
    }

    Long componentId = componentIdOverride == null
        ? upsertComponent(repository, source, lastUpdatedAt, digests, cargoMetadata)
        : componentIdOverride;
    String kind = assetKind(repository.format(), source);
    Map<String, Object> attributes = assetAttributes(source, digests, cargoMetadata);
    if (repairedChecksum != null) {
      // Only the content changes.
      kind = repairedChecksum.kind();
      attributes = new LinkedHashMap<>(repairedChecksum.attributes());
      attributes.put("sha512", digests.sha512());
    }
    AssetRecord persistedAsset;
    if (existing.isPresent()) {
      persistedAsset = updateExistingAsset(existing.get(), componentId, blobId, kind, contentType,
          digests.size(), lastUpdatedAt, attributes);
    } else {
      AssetRecord record = new AssetRecord(
          null,
          repository.id(),
          componentId,
          blobId,
          repository.format(),
          source.sourcePath(),
          PersistenceHashes.pathHash(source.sourcePath()),
          fileName(source.sourcePath()),
          kind,
          contentType,
          digests.size(),
          source.sourceLastDownloadedAt(),
          lastUpdatedAt,
          attributes);
      OptionalLong insertedAssetId = assetDao.tryInsertAsset(record);
      if (insertedAssetId.isPresent()) {
        long assetId = insertedAssetId.getAsLong();
        persistedAsset = new AssetRecord(
            assetId, record.repositoryId(), record.componentId(), record.assetBlobId(),
            record.format(), record.path(), record.pathHash(), record.name(), record.kind(),
            record.contentType(), record.size(), record.lastDownloadedAt(), record.lastUpdatedAt(),
            record.attributes());
      } else {
        // Another first import may have won the unique insert after our absent-row read.
        if (expectedPackument != null) throw new StaleNpmPackumentException();
        AssetRecord prior = assetDao.findAssetByPath(repository.id(), source.sourcePath())
            .orElseThrow(() -> new IllegalStateException("Concurrent migrated asset insert won but row is not visible for "
                + repository.name() + "/" + source.sourcePath()));
        previousBlobId = prior.assetBlobId();
        persistedAsset = updateExistingAsset(prior, componentId, blobId, kind, contentType,
            digests.size(), lastUpdatedAt, attributes);
      }
    }

    if (previousBlobId != null && previousBlobId != blobId) {
      assetDao.markBlobDeletedIfUnreferenced(previousBlobId, "asset replaced by repository data migration");
    }
    if (checksumBlobs == null) {
      browseNodeDao.upsertMigratedPath(repository.id(), browsePath, persistedAsset.id(), componentId);
    }
    enqueueDerivedIndex(repository, source);
    if (assetMetadataCache != null) {
      assetMetadataCache.evictAfterCommit(repository.id(), source.sourcePath());
    }
    if (repository.format() == RepositoryFormat.NPM && assetMetadataCache != null) {
      var packageId = new NpmPathParser().parse(source.sourcePath()).packageId();
      if (packageId != null) {
        npmGroupPackumentCache.invalidateMemberPackageAfterCommit(repository.id(), packageId.id());
      }
      groupMemberAssetCache.invalidateMemberAfterCommit(repository.id());
    }
    return new WriteResult(componentId, persistedAsset.id(), persistedBlob.id(), persistedBlob.objectKey());
  }

  private void indexMigratedDockerAsset(
      RepositoryRecord repository,
      RepositoryDataMigrationAssetRecord source,
      DigestedUpload upload,
      String contentType,
      WriteResult persisted) {
    if (repository.format() != RepositoryFormat.DOCKER) {
      return;
    }
    dockerBlobMigrationTarget(source.sourcePath())
        .ifPresent(target -> validateMigratedDockerBlob(source, upload, target));
    dockerManifestMigrationTarget(source.sourcePath())
        .ifPresent(target -> indexMigratedDockerManifest(repository, source, upload, contentType, persisted, target));
  }

  private void validateMigratedDockerBlob(
      RepositoryDataMigrationAssetRecord source,
      DigestedUpload upload,
      DockerBlobMigrationTarget target) {
    if (!target.digest().isSha256()) {
      throw new IllegalStateException("Unsupported Docker blob digest algorithm for migrated asset "
          + source.sourcePath() + ": " + target.digest().algorithm());
    }
    if (!target.digest().hex().equals(upload.digests().sha256())) {
      throw new IllegalStateException("Docker blob digest mismatch for migrated asset " + source.sourcePath()
          + ": expected " + target.digest().value() + ", actual sha256:" + upload.digests().sha256());
    }
  }

  private void indexMigratedDockerManifest(
      RepositoryRecord repository,
      RepositoryDataMigrationAssetRecord source,
      DigestedUpload upload,
      String contentType,
      WriteResult persisted,
      DockerManifestMigrationTarget target) {
    byte[] body = readTemp(upload);
    DockerDigest digest = new DockerDigest("sha256", upload.digests().sha256());
    if (DockerPathParser.isDigestReference(target.reference())
        && !DockerDigest.parse(target.reference()).equals(digest)) {
      throw new IllegalStateException("Docker manifest digest mismatch for migrated asset " + source.sourcePath()
          + ": expected " + target.reference() + ", actual " + digest.value());
    }
    DockerManifestMetadata metadata = dockerManifestParser.parse(body, contentType);
    Map<String, Object> attributes = dockerManifestAttributes(source, digest, metadata);
    DockerManifestRecord manifest = dockerRegistryDao.upsertManifest(new DockerManifestRecord(
        null,
        repository.id(),
        target.imageName(),
        PersistenceHashes.sha256(target.imageName()),
        digest.algorithm(),
        digest.value(),
        PersistenceHashes.sha256(digest.value()),
        metadata.mediaType(),
        metadata.artifactType(),
        metadata.subjectDigest(),
        metadata.subjectDigest() == null ? null : PersistenceHashes.sha256(metadata.subjectDigest()),
        persisted.assetId(),
        upload.digests().size(),
        firstNonBlank(source.sourceCreatedBy(), CREATED_BY),
        source.sourceCreatedByIp(),
        null,
        attributes,
        null,
        null));
    dockerRegistryDao.replaceManifestReferences(manifest.id(), metadata.references().stream()
        .map(ref -> dockerManifestReference(manifest.id(), repository.id(), target.imageName(), ref))
        .toList());
    if (!DockerPathParser.isDigestReference(target.reference())) {
      DockerPathParser.validateTag(target.reference());
      dockerRegistryDao.upsertTag(new DockerTagRecord(
          null,
          repository.id(),
          target.imageName(),
          PersistenceHashes.sha256(target.imageName()),
          target.reference(),
          PersistenceHashes.sha256(target.reference()),
          manifest.id(),
          digest.value(),
          firstNonBlank(source.sourceCreatedBy(), CREATED_BY),
          source.sourceCreatedByIp(),
          null,
          null));
    }
  }

  private static DockerManifestReferenceRecord dockerManifestReference(
      long manifestId,
      long repositoryId,
      String imageName,
      DockerManifestDescriptor ref) {
    return new DockerManifestReferenceRecord(
        null,
        manifestId,
        repositoryId,
        imageName,
        ref.digest(),
        PersistenceHashes.sha256(ref.digest()),
        ref.kind(),
        ref.mediaType(),
        ref.size(),
        ref.platform(),
        ref.annotations());
  }

  private static Map<String, Object> dockerManifestAttributes(
      RepositoryDataMigrationAssetRecord source,
      DockerDigest digest,
      DockerManifestMetadata metadata) {
    LinkedHashMap<String, Object> attributes = new LinkedHashMap<>();
    attributes.put("source", "nexus-repository-data-migration");
    attributes.put("rawBytesDigest", digest.value());
    if (metadata.annotations() != null && !metadata.annotations().isEmpty()) {
      attributes.put("annotations", metadata.annotations());
    }
    putIfPresent(attributes, "sourceAssetId", source.sourceAssetId());
    putIfPresent(attributes, "sourceBlobRef", source.sourceBlobRef());
    return attributes;
  }

  private static byte[] readTemp(DigestedUpload upload) {
    try {
      return Files.readAllBytes(upload.tempFile());
    } catch (IOException e) {
      throw new UncheckedIOException("Failed to read staged Docker manifest", e);
    }
  }

  private Long upsertComponent(
      RepositoryRecord repository,
      RepositoryDataMigrationAssetRecord source,
      Instant lastUpdatedAt,
      Digests digests,
      MigratedCargoMetadata cargoMetadata) {
    if (repository.format() == RepositoryFormat.CARGO) {
      return upsertCargoComponent(repository, source, lastUpdatedAt, digests, cargoMetadata);
    }
    if (source.name() == null || source.name().isBlank()) {
      return null;
    }
    byte[] coordinateHash;
    if (repository.format() == RepositoryFormat.HUGGINGFACE) {
      HuggingFaceMigrationIdentity identity = requireHuggingFaceMigrationIdentity(source);
      coordinateHash = PersistenceHashes.sha256(
          "huggingface", identity.repoId(), identity.commit());
    } else {
      coordinateHash = PersistenceHashes.componentCoordinateHash(
          blankToNull(source.namespace()), source.name(), blankToNull(source.version()));
    }
    ComponentRecord component = new ComponentRecord(
        null,
        repository.id(),
        repository.format(),
        blankToNull(source.namespace()),
        source.name(),
        blankToNull(source.version()),
        componentKind(repository.format(), source),
        coordinateHash,
        componentAttributes(source),
        lastUpdatedAt);
    return componentDao.upsertReturningId(component);
  }

  private Long upsertCargoComponent(
      RepositoryRecord repository,
      RepositoryDataMigrationAssetRecord source,
      Instant lastUpdatedAt,
      Digests digests,
      MigratedCargoMetadata cargoMetadata) {
    if (cargoMetadata == null) {
      return null;
    }
    ComponentRecord component = new ComponentRecord(
        null,
        repository.id(),
        repository.format(),
        null,
        cargoMetadata.normalizedName(),
        cargoMetadata.versionKey(),
        "crate",
        PersistenceHashes.componentCoordinateHash(null, cargoMetadata.normalizedName(), cargoMetadata.versionKey()),
        cargoMetadata.componentAttributes(digests.sha256(), source.sourcePath(), migratedCargoYanked(source)),
        lastUpdatedAt);
    return componentDao.upsertReturningId(component);
  }

  private AssetRecord updateExistingAsset(
      AssetRecord prior,
      Long componentId,
      long blobId,
      String kind,
      String contentType,
      long size,
      Instant lastUpdatedAt,
      Map<String, Object> attributes) {
    Long effectiveComponentId = componentId == null ? prior.componentId() : componentId;
    assetDao.updateAssetBlobBindingAndMetadata(
        prior.id(), effectiveComponentId, blobId, kind, contentType, size, lastUpdatedAt, attributes);
    return new AssetRecord(
        prior.id(), prior.repositoryId(), effectiveComponentId, blobId, prior.format(), prior.path(),
        prior.pathHash(), prior.name(), kind, contentType, size, prior.lastDownloadedAt(),
        lastUpdatedAt, attributes);
  }

  // The checksum files are made to agree with this document. Thus it must be the file that the source recorded,
  // also if the job does not validate other files.
  private static void validateYumDocument(RepositoryDataMigrationAssetRecord source, Digests digests) {
    if (source.format() != RepositoryFormat.YUM
        || !source.sourcePath().equals(RepositoryDataMigrationPaths.yumMavenMetadataDocument(source.sourcePath()))) {
      return;
    }
    String sha256 = RepositoryDataMigrationWorker.blobSha256(source);
    if (source.size() != null && source.size() != digests.size()
        || sha256 != null && !sha256.equalsIgnoreCase(digests.sha256())) {
      throw new YumDocumentMismatchException(source, digests);
    }
  }

  private DigestedUpload uploadWithDigests(
      RepositoryRecord repository,
      BlobStorage storage,
      RepositoryDataMigrationAssetRecord source,
      InputStream body,
      boolean validateSize) {
    Path tempFile = null;
    try (InputStream input = body) {
      tempFile = TempBlobFiles.createTempFile(storage, "kkrepo-repository-migration-", ".blob");
      MessageDigest md5 = digest(HashType.MD5.javaAlgorithm());
      MessageDigest sha1 = digest(HashType.SHA1.javaAlgorithm());
      MessageDigest sha256 = digest(HashType.SHA256.javaAlgorithm());
      MessageDigest sha512 = digest(HashType.SHA512.javaAlgorithm());
      long size;
      try (OutputStream out = Files.newOutputStream(tempFile)) {
        size = streamWithDigests(input, out, md5, sha1, sha256, sha512);
      }
      Digests digests = new Digests(
          hex(md5.digest()),
          hex(sha1.digest()),
          hex(sha256.digest()),
          hex(sha512.digest()),
          size);
      validateYumDocument(source, digests);
      if (validateSize && source.size() != null && source.size() != size) {
        throw new IllegalStateException("Downloaded size mismatch for " + repository.name() + "/"
            + source.sourcePath() + ": expected " + source.size() + ", actual " + size);
      }
      AssetBlobRecord reusable = assetDao.findReusableBlobBySha256(repository.blobStoreId(), digests.sha256(), size)
          .orElse(null);
      if (reusable != null) {
        BlobReference reference = BlobReferenceCodec.reference(
            reusable.blobRef(), reusable.objectKey(), reusable.sha256(), reusable.size());
        return new DigestedUpload(reference, digests, tempFile, false);
      }
      BlobReference reference = storage.putFile(repository.name(), source.sourcePath(), tempFile, digests.sha256());
      return new DigestedUpload(reference, digests, tempFile, true);
    } catch (IOException e) {
      TempBlobFiles.deleteQuietly(tempFile);
      throw new UncheckedIOException("Failed to stage migrated blob for " + repository.name() + "/"
          + source.sourcePath(), e);
    } catch (RuntimeException e) {
      TempBlobFiles.deleteQuietly(tempFile);
      throw e;
    }
  }

  private static long streamWithDigests(InputStream in, OutputStream out, MessageDigest... digests)
      throws IOException {
    byte[] buffer = new byte[TempBlobFiles.responseBufferSize()];
    long size = 0;
    int read;
    while ((read = in.read(buffer)) >= 0) {
      out.write(buffer, 0, read);
      size += read;
      for (MessageDigest digest : digests) {
        digest.update(buffer, 0, read);
      }
    }
    return size;
  }

  private static MessageDigest digest(String algorithm) {
    try {
      return MessageDigest.getInstance(algorithm);
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(algorithm + " digest is not available", e);
    }
  }

  private static String hex(byte[] bytes) {
    return HexFormat.of().formatHex(bytes);
  }

  private void updateReusableBlobAttributesIfNeeded(AssetBlobRecord persistedBlob, Digests digests) {
    Map<String, Object> attributes = mergeReusableBlobAttributes(persistedBlob.attributes(), digests);
    if (attributes != null) {
      assetDao.updateBlobAttributes(persistedBlob.id(), attributes);
    }
  }

  private void cleanupUploadedBlob(BlobStorage storage, long blobStoreId, DigestedUpload upload) {
    if (upload == null || !upload.uploaded()) {
      return;
    }
    BlobTransactionCleanup.deleteIfUnreferenced(
        assetDao, storage, blobStoreId, upload.reference(), "repository data migration persist failure");
  }

  private void cleanupUnusedUploadedBlob(
      BlobStorage storage,
      long blobStoreId,
      DigestedUpload upload,
      WriteResult result) {
    if (upload == null || !upload.uploaded()) {
      return;
    }
    BlobTransactionCleanup.deleteIfNotReferencedByMetadata(
        assetDao, storage, blobStoreId, upload.reference(),
        result == null ? null : result.assetBlobObjectKey(), "repository data migration blob reuse");
  }

  private void deleteTemp(DigestedUpload upload) {
    if (upload != null && upload.tempFile() != null) {
      TempBlobFiles.deleteQuietly(upload.tempFile());
    }
  }

  static Map<String, Object> mergeReusableBlobAttributes(Map<String, Object> existing, Digests digests) {
    Map<String, Object> current = existing == null ? Map.of() : existing;
    if (current.get("sha512") != null || digests.sha512() == null) {
      return null;
    }
    LinkedHashMap<String, Object> attributes = new LinkedHashMap<>(current);
    attributes.put("sha512", digests.sha512());
    return attributes;
  }

  private static Map<String, Object> blobAttributes(Digests digests) {
    LinkedHashMap<String, Object> attributes = new LinkedHashMap<>();
    attributes.put("sha512", digests.sha512());
    attributes.put("source", "nexus-repository-data-migration");
    return Map.copyOf(attributes);
  }

  private static Map<String, Object> assetAttributes(
      RepositoryDataMigrationAssetRecord source,
      Digests digests,
      MigratedCargoMetadata cargoMetadata) {
    LinkedHashMap<String, Object> attributes = new LinkedHashMap<>();
    attributes.put("source", "nexus-repository-data-migration");
    putIfPresent(attributes, "sourceAssetId", source.sourceAssetId());
    putIfPresent(attributes, "sourceComponentId", source.sourceComponentId());
    putIfPresent(attributes, "sourceBlobRef", source.sourceBlobRef());
    putIfPresent(attributes, "sourceAssetKind", source.assetKind());
    attributes.put("sha512", digests.sha512());
    putIfPresent(attributes, "sourceAttributes",
        source.metadata() == null ? null : source.metadata().get("attributes"));
    putIfPresent(attributes, "sourceComponentAttributes",
        source.metadata() == null ? null : source.metadata().get("componentAttributes"));
    Map<String, Object> docker = dockerAssetAttributes(source, digests);
    if (!docker.isEmpty()) {
      attributes.put("docker", docker);
    }
    if (cargoMetadata != null) {
      attributes.put("cargo", cargoMetadata.assetAttributes());
      attributes.put("cratePath", source.sourcePath());
    }
    if (source.format() == RepositoryFormat.HUGGINGFACE) {
      HuggingFaceMigrationIdentity identity = requireHuggingFaceMigrationIdentity(source);
      attributes.put("huggingfaceRole", "model-file");
      attributes.put("repoId", identity.repoId());
      attributes.put("commit", identity.commit());
      attributes.put("filePath", identity.filePath());
      attributes.put("fileKind", HuggingFaceFileKind.classify(identity.filePath()).name());
      attributes.put("expectedSize", digests.size());
      attributes.put("private", false);
      attributes.put("gated", false);
    }
    return Map.copyOf(attributes);
  }

  private static Map<String, Object> dockerAssetAttributes(
      RepositoryDataMigrationAssetRecord source,
      Digests digests) {
    if (source.format() != RepositoryFormat.DOCKER) {
      return Map.of();
    }
    LinkedHashMap<String, Object> docker = new LinkedHashMap<>();
    docker.put("kind", dockerAssetKind(source.sourcePath()));
    dockerBlobMigrationTarget(source.sourcePath()).ifPresent(target -> {
      putIfPresent(docker, "imageName", target.imageName());
      docker.put("digest", target.digest().value());
    });
    dockerManifestMigrationTarget(source.sourcePath()).ifPresent(target -> {
      docker.put("imageName", target.imageName());
      docker.put("reference", target.reference());
      if (DockerPathParser.isDigestReference(target.reference())) {
        docker.put("digest", target.reference());
      } else {
        docker.put("rawBytesDigest", "sha256:" + digests.sha256());
      }
    });
    return Map.copyOf(docker);
  }

  private static Map<String, Object> componentAttributes(RepositoryDataMigrationAssetRecord source) {
    LinkedHashMap<String, Object> attributes = new LinkedHashMap<>();
    attributes.put("source", "nexus-repository-data-migration");
    putIfPresent(attributes, "sourceComponentId", source.sourceComponentId());
    if (source.metadata() != null && source.metadata().get("componentAttributes") != null) {
      attributes.put("sourceComponentAttributes", source.metadata().get("componentAttributes"));
    }
    if (source.format() == RepositoryFormat.HUGGINGFACE) {
      HuggingFaceMigrationIdentity identity = requireHuggingFaceMigrationIdentity(source);
      attributes.put("repoId", identity.repoId());
      attributes.put("commit", identity.commit());
      attributes.put("private", false);
      attributes.put("gated", false);
      attributes.put("browsePath", identity.repoId() + "/" + identity.commit());
    }
    return Map.copyOf(attributes);
  }

  private void enqueueDerivedIndex(RepositoryRecord repository, RepositoryDataMigrationAssetRecord source) {
    if (repository.format() == RepositoryFormat.HELM) {
      indexRebuildDao.enqueue(repository.id(), RepositoryIndexRebuildDao.HELM_INDEX);
      return;
    }
    if (repository.format() == RepositoryFormat.PYPI) {
      indexRebuildDao.enqueue(repository.id(), RepositoryIndexRebuildDao.PYPI_ROOT);
      if (source.name() != null && !source.name().isBlank()) {
        indexRebuildDao.enqueue(repository.id(), RepositoryIndexRebuildDao.PYPI_PROJECT, source.name());
      }
    }
  }

  private static String assetKind(RepositoryFormat format, RepositoryDataMigrationAssetRecord source) {
    return switch (format) {
      case MAVEN2 -> mavenAssetKind(source.sourcePath());
      case NPM -> source.sourcePath().endsWith(".tgz") ? "tarball" : "package-root";
      case PYPI -> pypiAssetKind(source.sourcePath());
      case HELM -> source.sourcePath().endsWith("index.yaml")
          ? "INDEX"
          : source.sourcePath().endsWith(".prov") ? "PROVENANCE" : "PACKAGE";
      case GO -> goAssetKind(source.sourcePath());
      case NUGET -> source.sourcePath().endsWith(".nupkg") ? "PACKAGE" : "ASSET";
      case RUBYGEMS -> source.sourcePath().endsWith(".gem") ? "PACKAGE" : "ASSET";
      case YUM -> source.sourcePath().endsWith(".rpm") ? "PACKAGE" : "METADATA";
      case DOCKER -> dockerAssetKind(source.sourcePath());
      case CARGO -> cargoAssetKind(source.sourcePath());
      case PUB -> source.sourcePath().endsWith(".tar.gz") ? "archive" : "metadata";
      case COMPOSER -> COMPOSER_PATHS.parse(source.sourcePath()).kind() == ComposerPath.Kind.DIST
              ? "composer-dist" : "composer-metadata";
      case TERRAFORM -> "terraform-asset";
      case SWIFT -> swiftAssetKind(source.sourcePath());
      case ANSIBLEGALAXY -> source.sourcePath().endsWith(".tar.gz")
          ? "ansible-collection" : "ansible-metadata";
      case CONDA -> source.sourcePath().endsWith(".conda")
              || source.sourcePath().endsWith(".tar.bz2")
          ? "conda-package" : "conda-metadata";
      case CONAN -> source.sourcePath().endsWith("conan_package.tgz")
              || source.sourcePath().endsWith("conan_package.txz")
              || source.sourcePath().endsWith("conan_package.tzst")
          ? "conan-package" : "conan-revision-file";
      case APT -> source.sourcePath().endsWith(".deb") ? "apt-package" : "apt-metadata";
      case ALPINE -> source.sourcePath().endsWith(".apk")
          ? "alpine-package" : "alpine-metadata";
      case R -> source.sourcePath().endsWith(".tar.gz")
          && source.sourcePath().startsWith("src/contrib/")
          ? "r-source-package" : "r-metadata";
      case GITLFS -> "gitlfs";
      case OHPM -> throw new IllegalArgumentException("OHPM requires its independent import workflow");
      case HUGGINGFACE -> "huggingface-model-file";
      case OPENVSX -> source.sourcePath().endsWith(".vsix") ? "openvsx-extension"
          : "openvsx-metadata";
      case RAW -> "asset";
    };
  }

  private static String pypiAssetKind(String path) {
    if ("simple/".equals(path)) {
      return "root-index";
    }
    if (path.startsWith("simple/")) {
      return "index";
    }
    // PEP 658 sidecars remain downloadable but are not distribution links in the Simple index.
    if (path.endsWith(".metadata")) {
      return "package-metadata";
    }
    return path.endsWith(".asc") ? "package-signature" : "package";
  }

  private static String componentKind(RepositoryFormat format, RepositoryDataMigrationAssetRecord source) {
    if (format == RepositoryFormat.MAVEN2) {
      return source.version() != null && source.version().endsWith("-SNAPSHOT") ? "snapshot" : "release";
    }
    if (format == RepositoryFormat.SWIFT) {
      return "swift-package-release";
    }
    if (format == RepositoryFormat.HUGGINGFACE) {
      return "model-revision";
    }
    if (format == RepositoryFormat.GO) {
      return "go-module";
    }
    return "package";
  }

  private static String swiftAssetKind(String path) {
    if (path == null) {
      return "swift-asset";
    }
    if (path.endsWith(".zip")) {
      return "swift-source-archive";
    }
    if (path.endsWith("Package.swift") || (path.contains("Package@swift-") && path.endsWith(".swift"))) {
      return "swift-manifest";
    }
    if (path.endsWith(".signature") || path.endsWith(".sig")) {
      return "swift-signature";
    }
    return "swift-metadata";
  }

  private static String mavenAssetKind(String path) {
    if (path == null) {
      return "artifact";
    }
    if (RepositoryDataMigrationPaths.isMavenChecksumPath(path)) {
      return "checksum";
    }
    if (path.endsWith(".pom")) {
      return "pom";
    }
    if (path.endsWith("maven-metadata.xml")) {
      return "metadata";
    }
    return "artifact";
  }

  private static String dockerAssetKind(String path) {
    if (path == null) {
      return "ASSET";
    }
    if (path.contains("/manifests/")) {
      return "MANIFEST";
    }
    if (path.contains("/blobs/")) {
      return "BLOB";
    }
    if (path.endsWith("/tags/list")) {
      return "TAGS";
    }
    return "ASSET";
  }

  private static String cargoAssetKind(String path) {
    if (path == null) {
      return "ASSET";
    }
    if (isCargoCrateAssetPath(path)) {
      return "crate";
    }
    if (path.endsWith("config.json")) {
      return "config";
    }
    return "index";
  }

  private static MigratedCargoMetadata migratedCargoMetadata(
      RepositoryDataMigrationAssetRecord source,
      DigestedUpload upload) {
    if (source == null || !isCargoCrateAssetPath(source.sourcePath())) {
      return null;
    }
    return MigratedCargoMetadata.fromCrate(upload.tempFile());
  }

  private static boolean isCargoCrateAssetPath(String path) {
    List<String> segments = normalizedSegments(path);
    if (segments.size() >= 4
        && "crates".equals(segments.get(0))
        && "download".equals(segments.get(3))) {
      return true;
    }
    return path != null && path.endsWith(".crate");
  }

  private static boolean migratedCargoYanked(RepositoryDataMigrationAssetRecord source) {
    Object componentAttributes = source.metadata() == null ? null : source.metadata().get("componentAttributes");
    if (componentAttributes instanceof Map<?, ?> componentMap) {
      Object entry = componentMap.get("indexEntry");
      if (entry instanceof Map<?, ?> entryMap && entryMap.get("yanked") != null) {
        return bool(entryMap.get("yanked"));
      }
      if (componentMap.get("yanked") != null) {
        return bool(componentMap.get("yanked"));
      }
    }
    Object sourceAttributes = source.metadata() == null ? null : source.metadata().get("attributes");
    if (sourceAttributes instanceof Map<?, ?> attributesMap) {
      Object nested = attributesMap.get("sourceAssetAttributes");
      if (nested instanceof Map<?, ?> nestedMap && nestedMap.get("yanked") != null) {
        return bool(nestedMap.get("yanked"));
      }
      if (attributesMap.get("yanked") != null) {
        return bool(attributesMap.get("yanked"));
      }
    }
    return false;
  }

  private static boolean bool(Object value) {
    if (value instanceof Boolean bool) {
      return bool;
    }
    return value != null && Boolean.parseBoolean(String.valueOf(value));
  }

  static Optional<DockerManifestMigrationTarget> dockerManifestMigrationTarget(String path) {
    List<String> segments = normalizedSegments(path);
    int manifest = rightSideEndpoint(segments, "manifests", 1);
    if (manifest <= 0) {
      return Optional.empty();
    }
    List<String> imageSegments = dockerImageSegments(segments, manifest);
    if (imageSegments.isEmpty()) {
      return Optional.empty();
    }
    String imageName = String.join("/", imageSegments);
    String reference = segments.get(manifest + 1);
    DockerPathParser.validateImageName(imageName);
    if (!DockerPathParser.isDigestReference(reference)) {
      DockerPathParser.validateTag(reference);
    }
    return Optional.of(new DockerManifestMigrationTarget(imageName, reference));
  }

  static Optional<DockerBlobMigrationTarget> dockerBlobMigrationTarget(String path) {
    List<String> segments = normalizedSegments(path);
    int blob = rightSideEndpoint(segments, "blobs", 1);
    if (blob <= 0) {
      return Optional.empty();
    }
    List<String> imageSegments = dockerImageSegments(segments, blob);
    String imageName = imageSegments.isEmpty() ? null : String.join("/", imageSegments);
    if (imageName != null) {
      DockerPathParser.validateImageName(imageName);
    }
    return Optional.of(new DockerBlobMigrationTarget(imageName, DockerDigest.parse(segments.get(blob + 1))));
  }

  private static int rightSideEndpoint(List<String> segments, String endpoint, int trailingSegments) {
    int index = segments.size() - trailingSegments - 1;
    return index > 0 && endpoint.equals(segments.get(index)) ? index : -1;
  }

  private static List<String> dockerImageSegments(List<String> segments, int endpointIndex) {
    if (endpointIndex <= 0) {
      return List.of();
    }
    int start = "v2".equals(segments.get(0)) ? 1 : 0;
    List<String> imageSegments = segments.subList(start, endpointIndex);
    if (imageSegments.size() == 1 && "-".equals(imageSegments.get(0))) {
      return List.of();
    }
    return imageSegments;
  }

  private static List<String> normalizedSegments(String path) {
    if (path == null || path.isBlank()) {
      return List.of();
    }
    String normalized = path.trim();
    while (normalized.startsWith("/")) normalized = normalized.substring(1);
    while (normalized.endsWith("/")) normalized = normalized.substring(0, normalized.length() - 1);
    if (normalized.isBlank()) {
      return List.of();
    }
    List<String> segments = new ArrayList<>();
    for (String segment : normalized.split("/")) {
      if (!segment.isBlank()) {
        // Nexus asset paths may encode an entire image name (team%2Fapp) as one component.
        // Decode once here; Docker's image, tag and digest validators enforce the resulting identity.
        segments.add(UriPathDecoder.decodeComponent(segment));
      }
    }
    return List.copyOf(segments);
  }

  private static String goAssetKind(String path) {
    if (path == null) {
      return "PACKAGE";
    }
    if (path.endsWith(".zip")) {
      return "PACKAGE";
    }
    if (path.endsWith(".info")) {
      return "INFO";
    }
    if (path.endsWith(".mod")) {
      return "MODULE";
    }
    if (path.endsWith("/@v/list")) {
      return "LIST";
    }
    return "ASSET";
  }

  private static String fileName(String path) {
    if (path == null || path.isBlank()) {
      return "";
    }
    int slash = path.lastIndexOf('/');
    String name = slash < 0 ? path : path.substring(slash + 1);
    return name.length() <= 512 ? name : name.substring(name.length() - 512);
  }

  private static String blankToNull(String value) {
    return value == null || value.isBlank() ? null : value;
  }

  private static String firstNonBlank(String first, String second) {
    if (first != null && !first.isBlank()) {
      return first;
    }
    return second == null || second.isBlank() ? null : second;
  }

  private static void putIfPresent(Map<String, Object> attributes, String key, Object value) {
    if (value != null) {
      attributes.put(key, value);
    }
  }

  record NpmPackumentSnapshot(Long assetId, Long assetBlobId) {
    static NpmPackumentSnapshot of(Optional<AssetRecord> asset) {
      return new NpmPackumentSnapshot(asset.map(AssetRecord::id).orElse(null),
          asset.map(AssetRecord::assetBlobId).orElse(null));
    }
  }

  // Deliberately not a TransientDataAccessException: retry must include a fresh source GET.
  static final class StaleNpmPackumentException extends RuntimeException {
    StaleNpmPackumentException() {
      super("npm packument changed during download; fetch source metadata again");
    }
  }

  static final class YumDocumentMismatchException extends IllegalStateException {
    YumDocumentMismatchException(RepositoryDataMigrationAssetRecord source, Digests actual) {
      super("Downloaded " + source.sourcePath() + " is not the file that the source recorded: expected "
          + (source.size() == null ? "unknown size" : source.size() + " bytes") + " with SHA-256 "
          + Objects.requireNonNullElse(RepositoryDataMigrationWorker.blobSha256(source), "unknown")
          + ", actual " + actual.size() + " bytes with SHA-256 " + actual.sha256());
    }

    private YumDocumentMismatchException(String message, Throwable cause) {
      super(message, cause);
    }

    YumDocumentMismatchException because(String reason) {
      return new YumDocumentMismatchException(getMessage() + ". " + reason, this);
    }
  }

  record WriteResult(Long componentId, long assetId, long assetBlobId, String assetBlobObjectKey) {
  }

  record Digests(String md5, String sha1, String sha256, String sha512, long size) {
  }

  record GeneratedMavenChecksum(MavenPath path, byte[] payload) {
  }

  private record ChecksumUpload(
      RepositoryDataMigrationAssetRecord source,
      DigestedUpload upload) {
  }

  private record DigestedUpload(
      BlobReference reference,
      Digests digests,
      Path tempFile,
      boolean uploaded) {
  }

  private record HuggingFaceMigrationIdentity(
      String repoId, String commit, String filePath, String browsePath) {
  }

  record DockerManifestMigrationTarget(String imageName, String reference) {
  }

  record DockerBlobMigrationTarget(String imageName, DockerDigest digest) {
  }
}
