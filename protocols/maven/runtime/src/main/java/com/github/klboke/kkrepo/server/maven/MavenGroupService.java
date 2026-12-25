package com.github.klboke.kkrepo.server.maven;

import com.github.klboke.kkrepo.server.runtime.BlobStorageRegistry;
import com.github.klboke.kkrepo.server.runtime.RepositoryExceptions;
import com.github.klboke.kkrepo.server.runtime.RepositoryResponse;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import com.github.klboke.kkrepo.server.runtime.proxy.HttpRemoteFetcher;
import com.github.klboke.kkrepo.server.runtime.RepositoryGroupPolicy;
import com.github.klboke.kkrepo.core.BlobReference;
import com.github.klboke.kkrepo.core.BlobStorage;
import com.github.klboke.kkrepo.persistence.jdbc.api.AssetDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.AssetBlobRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.AssetRecord;
import com.github.klboke.kkrepo.protocol.maven.MavenContentType;
import com.github.klboke.kkrepo.protocol.maven.metadata.MavenMetadataMerger;
import com.github.klboke.kkrepo.protocol.maven.path.HashType;
import com.github.klboke.kkrepo.protocol.maven.path.MavenPath;
import com.github.klboke.kkrepo.protocol.maven.path.MavenPathParser;
import com.github.klboke.kkrepo.server.cache.AssetMetadataCache;
import com.github.klboke.kkrepo.server.cache.CachedAssetMetadata;
import com.github.klboke.kkrepo.server.cache.NexusCacheType;
import com.github.klboke.kkrepo.server.cache.NexusLikeCacheController;
import com.github.klboke.kkrepo.server.cache.NexusLikeCacheInfo;
import com.github.klboke.kkrepo.server.blob.BlobReferenceCodec;
import com.github.klboke.kkrepo.server.releaseage.ReleaseAgeDeniedException;
import com.github.klboke.kkrepo.server.runtime.RepositoryReadPolicy;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * Maven group facet — dispatches binary artifact requests to members in order (first 200 wins)
 * and merges {@code maven-metadata.xml} responses from all members into a unified document.
 * Group cache rows reference the winning member's blob. Merged metadata and artifact
 * references are both subject to the current request's routing policy.
 *
 * <p>Nested groups recurse through {@link #get} so member order is the depth-first order seen
 * during traversal — matches Nexus behavior.
 */
@Service
public class MavenGroupService {
  private static final Logger log = LoggerFactory.getLogger(MavenGroupService.class);
  /** Upper bound on merged group metadata age when a member proxy hides young versions. */
  private static final int RELEASE_AGE_GROUP_METADATA_TTL_MINUTES = 10;
  private final MavenHostedService hosted;
  private final MavenProxyService proxy;
  private final AssetDao assetDao;
  private final BlobStorageRegistry blobStorageRegistry;
  private final MavenAssetWriter writer;
  private final AssetMetadataCache assetMetadataCache;
  private final NexusLikeCacheController cacheController;
  private final RepositoryReadPolicy downloadPolicy;
  private final RepositoryGroupPolicy routingPolicy;
  private final MavenPathParser parser = new MavenPathParser();
  private final MavenMetadataMerger metadataMerger = new MavenMetadataMerger();

  public MavenGroupService(MavenHostedService hosted, MavenProxyService proxy,
      AssetDao assetDao, BlobStorageRegistry blobStorageRegistry, MavenAssetWriter writer,
      AssetMetadataCache assetMetadataCache,
      NexusLikeCacheController cacheController,
      RepositoryReadPolicy downloadPolicy,
      RepositoryGroupPolicy routingPolicy) {
    this.hosted = hosted;
    this.proxy = proxy;
    this.assetDao = assetDao;
    this.blobStorageRegistry = blobStorageRegistry;
    this.writer = writer;
    this.assetMetadataCache = assetMetadataCache;
    this.cacheController = cacheController;
    this.downloadPolicy = downloadPolicy;
    this.routingPolicy = routingPolicy;
  }

  public RepositoryResponse get(RepositoryRuntime group, MavenPath path, boolean headOnly) {
    return get(group, path, headOnly, new DispatchedRepositories(group.id()));
  }

  private RepositoryResponse get(
      RepositoryRuntime group, MavenPath path, boolean headOnly, DispatchedRepositories dispatched) {
    if (!group.isGroup()) {
      throw new IllegalStateException("MavenGroupService.get called on non-group " + group.name());
    }
    if (group.members().isEmpty()) {
      throw new RepositoryExceptions.NotFoundException(path.path());
    }
    if (parser.isDirectRepositoryMetadata(path)) {
      return path.isHash()
          ? mergedMetadataChecksum(group, path, headOnly, dispatched)
          : serveMergedMetadata(group, path, headOnly, dispatched);
    }
    return firstWin(group, path, headOnly, dispatched);
  }

  private RepositoryResponse firstWin(
      RepositoryRuntime group, MavenPath path, boolean headOnly, DispatchedRepositories dispatched) {
    Optional<CachedAssetMetadata> groupCached = cachedGroupContent(group, path, Instant.now());
    if (groupCached.isPresent()) {
      return serveGroupCached(
          dispatched.entryRepositoryId(), groupCached.get(), headOnly, path);
    }
    ReleaseAgeDeniedException quarantined = null;
    for (RepositoryRuntime member : group.members()) {
      if (dispatched.contains(member)) {
        continue;
      }
      dispatched.add(member);
      try {
        RepositoryResponse response = dispatch(member, path, headOnly, dispatched);
        cacheGroupContentFromMember(group, member, path);
        return response;
      } catch (RepositoryExceptions.NotFoundException ignored) {
        // try next member
      } catch (ReleaseAgeDeniedException denied) {
        // A later member (for example a hosted repository) may legitimately hold this artifact, so
        // keep probing. If nobody serves it, the quarantine is reported instead of a plain 404.
        if (quarantined == null) {
          quarantined = denied;
        }
      } catch (RepositoryExceptions.BadUpstreamException | HttpRemoteFetcher.RemoteRequestRejectedException e) {
        // Nexus group repositories only return successful member responses; keep probing.
      } catch (RepositoryExceptions.MethodNotAllowed ignored) {
        // member doesn't serve this kind of read; skip
      }
    }
    if (quarantined != null) {
      throw quarantined;
    }
    throw new RepositoryExceptions.NotFoundException(path.path());
  }

  private Optional<CachedAssetMetadata> cachedGroupContent(RepositoryRuntime group, MavenPath path, Instant now) {
    if (assetMetadataCache == null || parser.isRepositoryMetadata(path)) {
      return Optional.empty();
    }
    Optional<CachedAssetMetadata> cached = assetMetadataCache.find(
        group.id(),
        path.path(),
        () -> AssetMetadataCache.Loaded.from(
            assetDao.findAssetByPath(group.id(), path.path()), assetDao));
    if (cached.isEmpty()) {
      return Optional.empty();
    }
    if (isGroupCacheFresh(group, cached.get(), NexusCacheType.CONTENT,
        group.effectiveContentMaxAgeMinutesOrDefault(), now)) {
      return cached;
    }
    return Optional.empty();
  }

  private boolean isGroupCacheFresh(
      RepositoryRuntime group,
      CachedAssetMetadata snapshot,
      NexusCacheType type,
      int ttl,
      Instant now) {
    if (!LiteralPercentPaths.isTrusted(snapshot.path(), snapshot)) {
      return false;
    }
    Optional<NexusLikeCacheInfo> cacheInfo = NexusLikeCacheInfo.fromAttributes(snapshot.attributes());
    if (cacheController != null && cacheInfo.isPresent()) {
      return !cacheController.isStale(group.id(), type, cacheInfo.get(), ttl, now);
    }
    if (routingPolicy.isGroupFiltered(group.id())) {
      return false; // Legacy group cache entries lack a policy-scoped generation.
    }
    if (snapshot.lastUpdatedAt() == null) {
      return false;
    }
    if (ttl < 0) {
      return true;
    }
    return snapshot.lastUpdatedAt().plusSeconds(ttl * 60L).isAfter(now);
  }

  private void cacheGroupContentFromMember(RepositoryRuntime group, RepositoryRuntime member, MavenPath path) {
    if (assetMetadataCache == null || writer == null || path.isSubordinate() || parser.isRepositoryMetadata(path)) {
      return;
    }
    try {
      Optional<CachedAssetMetadata> memberSnapshot = assetMetadataCache.find(
          member.id(),
          path.path(),
          () -> AssetMetadataCache.Loaded.from(
              assetDao.findAssetByPath(member.id(), path.path()), assetDao));
      // Another request may replace a nested group's row after dispatch selected its response.
      // Only promote a source snapshot valid for this request's nested-group policy generation;
      // never stamp bytes selected under another projection with the outer group's current token.
      memberSnapshot.filter(snapshot -> member.isHosted()
              || LiteralPercentPaths.isTrusted(path.path(), snapshot))
          .filter(snapshot -> !member.isGroup()
              || isGroupCacheFresh(member, snapshot, NexusCacheType.CONTENT,
                  member.effectiveContentMaxAgeMinutesOrDefault(), Instant.now()))
          .ifPresent(snapshot -> writer.referenceCachedAsset(group, path, snapshot, "group", member.name()));
    } catch (RuntimeException e) {
      log.warn("Failed writing Maven group cache for group {} member {} path {}",
          group.name(), member.name(), path.path(), e);
    }
  }

  private RepositoryResponse dispatch(
      RepositoryRuntime member, MavenPath path, boolean headOnly, DispatchedRepositories dispatched) {
    return switch (member.type()) {
      case HOSTED -> hosted.get(member, path, headOnly);
      case PROXY -> proxy.get(member, path, headOnly);
      case GROUP -> get(member, path, headOnly, dispatched);
    };
  }

  private RepositoryResponse serveMergedMetadata(
      RepositoryRuntime group, MavenPath path, boolean headOnly, DispatchedRepositories dispatched) {
    MergedMetadata merged = mergedMetadata(group, path, dispatched);
    // Maven Resolver recognizes the Nexus group ETag and can validate this exact response
    // without a second request that might reach a replica with a different cached merge.
    String sha1 = knownDigest(merged, HashType.SHA1);
    String etag = sha1 == null ? null : "{SHA1{" + sha1 + "}}";
    return blobResponse(merged.blob(), merged.contentType(), etag, merged.lastModified(), headOnly, path);
  }

  /** {@code written} has the digests of a document that this request wrote, else it is null. */
  private record MergedMetadata(AssetBlobRecord blob, String contentType, Instant lastModified,
      MavenAssetWriter.Digests written) {
  }

  /** Selects the current merged document, after the freshness, routing and read-policy checks. */
  private MergedMetadata mergedMetadata(
      RepositoryRuntime group, MavenPath path, DispatchedRepositories dispatched) {
    Instant now = Instant.now();
    int ttl = group.effectiveMetadataMaxAgeMinutesOrDefault();
    if (containsMinimumReleaseAgeProxy(group)) {
      // A gated proxy member hides versions until they mature. Re-merge often so a version appears
      // in the group soon after it ages in, instead of waiting out the full metadata max age.
      ttl = ttl < 0 ? RELEASE_AGE_GROUP_METADATA_TTL_MINUTES
          : Math.min(ttl, RELEASE_AGE_GROUP_METADATA_TTL_MINUTES);
    }
    Optional<CachedAssetMetadata> cached = assetMetadataCache.find(
        group.id(),
        path.path(),
        () -> AssetMetadataCache.Loaded.from(
            assetDao.findAssetByPath(group.id(), path.path()), assetDao));
    if (cached.isPresent()
        && isGroupCacheFresh(group, cached.get(), NexusCacheType.METADATA, ttl, now)) {
      CachedAssetMetadata snapshot = cached.get();
      AssetBlobRecord blob = snapshot.toBlobRecord();
      if (blob == null) throw new RepositoryExceptions.NotFoundException(path.path());
      checkReadPolicy(snapshot.assetId(), blob, snapshot.repositoryId());
      return new MergedMetadata(blob, snapshot.contentType(), snapshot.lastUpdatedAt(), null);
    }
    List<byte[]> members = collectMemberMetadata(group, path, dispatched);
    if (members.isEmpty()) {
      if (cached.isPresent()) {
        // members lost their copies; drop the group's cached merge so we don't keep serving it
        long blobStoreId = requireBlobStore(group);
        BlobStorage storage = blobStorageRegistry.forBlobStoreId(blobStoreId);
        writer.deleteAsset(group, storage, path);
      }
      throw new RepositoryExceptions.NotFoundException(path.path());
    }
    byte[] merged = metadataMerger.merge(members, now);
    long blobStoreId = requireBlobStore(group);
    BlobStorage storage = blobStorageRegistry.forBlobStoreId(blobStoreId);
    MavenAssetWriter.Stored stored = writer.writeBytes(
        group, storage, blobStoreId, path, merged, MavenContentType.XML, "group", group.name());
    AssetRecord asset = stored.asset();
    checkReadPolicy(asset.id(), stored.blob(), asset.repositoryId());
    return new MergedMetadata(
        stored.blob(), asset.contentType(), asset.lastUpdatedAt(), stored.digests());
  }

  private void checkReadPolicy(long assetId, AssetBlobRecord blob, long repositoryId) {
    if (downloadPolicy != null) {
      downloadPolicy.beforeReadFromRepository(assetId, blob.id(), repositoryId);
    }
  }

  /**
   * A member's checksum describes the member's document, not the merged one, so it can be neither
   * forwarded nor merged. Derive it from the metadata this group serves.
   */
  private RepositoryResponse mergedMetadataChecksum(
      RepositoryRuntime group, MavenPath path, boolean headOnly, DispatchedRepositories dispatched) {
    MavenPath metadata = path.subordinateOf();
    MergedMetadata merged = mergedMetadata(group, metadata, dispatched);
    String checksum = knownDigest(merged, path.hashType());
    if (checksum == null) {
      checksum = computeDigest(merged.blob(), path.hashType(), metadata);
    }
    byte[] body = checksum.getBytes(StandardCharsets.US_ASCII);
    return RepositoryResponse.bytes(200, body, "text/plain",
        HexFormat.of().formatHex(messageDigest(HashType.SHA1).digest(body)), merged.lastModified(), headOnly);
  }

  private static String knownDigest(MergedMetadata merged, HashType type) {
    AssetBlobRecord blob = merged.blob();
    MavenAssetWriter.Digests written = merged.written();
    if (written != null) {
      return switch (type) {
        case MD5 -> written.md5();
        case SHA1 -> written.sha1();
        case SHA256 -> written.sha256();
        case SHA512 -> written.sha512();
      };
    }
    String digest = switch (type) {
      case MD5 -> blob.md5();
      case SHA1 -> blob.sha1();
      case SHA256 -> blob.sha256();
      case SHA512 -> blob.attributes() == null ? null : text(blob.attributes().get("sha512"));
    };
    return digest == null || digest.isBlank() ? null : digest;
  }

  /** Rows written by an older version can lack a digest. */
  private String computeDigest(AssetBlobRecord blob, HashType type, MavenPath path) {
    MessageDigest digest = messageDigest(type);
    try (InputStream body = new DigestInputStream(openBlob(blob, path), digest)) {
      body.transferTo(OutputStream.nullOutputStream());
    } catch (IOException e) {
      throw new IllegalStateException("Failed to compute the " + type.ext() + " of " + path.path(), e);
    }
    return HexFormat.of().formatHex(digest.digest());
  }

  private static MessageDigest messageDigest(HashType type) {
    try {
      return MessageDigest.getInstance(type.javaAlgorithm());
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  private static boolean containsMinimumReleaseAgeProxy(RepositoryRuntime runtime) {
    if (runtime.minimumReleaseAgeEnabled()) {
      return true;
    }
    for (RepositoryRuntime member : runtime.members()) {
      if (containsMinimumReleaseAgeProxy(member)) {
        return true;
      }
    }
    return false;
  }

  private List<byte[]> collectMemberMetadata(
      RepositoryRuntime group, MavenPath path, DispatchedRepositories dispatched) {
    List<byte[]> result = new ArrayList<>(group.members().size());
    for (RepositoryRuntime member : group.members()) {
      if (dispatched.contains(member)) {
        continue;
      }
      dispatched.add(member);
      InputStream body = null;
      try {
        RepositoryResponse response = dispatch(member, path, false, dispatched);
        if (!response.hasBody()) {
          continue;
        }
        body = response.body();
        if (body != null) result.add(body.readAllBytes());
      } catch (RepositoryExceptions.NotFoundException | RepositoryExceptions.BadUpstreamException
          | RepositoryExceptions.MethodNotAllowed | HttpRemoteFetcher.RemoteRequestRejectedException ignored) {
        // member doesn't have it / is down; skip
      } catch (IOException e) {
        throw new IllegalStateException("Failed reading metadata from member " + member.name(), e);
      } finally {
        if (body != null) {
          try { body.close(); } catch (IOException ignored) {}
        }
      }
    }
    return result;
  }

  private RepositoryResponse serveGroupCached(
      long entryRepositoryId,
      CachedAssetMetadata snapshot,
      boolean headOnly,
      MavenPath path) {
    AssetBlobRecord blob = snapshot.toBlobRecord();
    if (blob == null) throw new RepositoryExceptions.NotFoundException(path.path());
    if (downloadPolicy != null) {
      GroupCacheSource source = groupCacheSource(snapshot);
      downloadPolicy.beforeGroupCacheRead(new RepositoryReadPolicy.GroupCacheRead(
          source.assetId(),
          blob.id(),
          source.repositoryId(),
          snapshot.format(),
          source.path(),
          snapshot.kind(),
          snapshot.contentType(),
          blob.size(),
          entryRepositoryId));
    }
    return blobResponse(blob, snapshot.contentType(), blob.sha1(), snapshot.lastUpdatedAt(), headOnly, path);
  }

  private RepositoryResponse blobResponse(
      AssetBlobRecord blob, String contentType, String etag, Instant lastModified, boolean headOnly, MavenPath path) {
    if (headOnly) {
      return RepositoryResponse.noBody(200, blob.size(), contentType, etag, lastModified);
    }
    return RepositoryResponse.ok(
        () -> openBlob(blob, path), blob.size(), contentType, etag, lastModified);
  }

  private InputStream openBlob(AssetBlobRecord blob, MavenPath path) {
    return blobStorageRegistry.forBlobStoreId(blob.blobStoreId()).get(
        BlobReferenceCodec.reference(blob.blobRef(), blob.objectKey(), blob.sha256(), blob.size()))
        .orElseThrow(() -> new RepositoryExceptions.NotFoundException(path.path()));
  }

  /**
   * Resolves legacy group-cache rows while keeping current rows on the zero-extra-query path.
   *
   * <p>Current writers persist a flattened {@code sourceAssetId}. Rows written by an earlier
   * version only carry repository/path, so follow that bounded chain until the concrete member is
   * reached. A missing or cyclic legacy reference safely falls back to the last visible asset.
   */
  private GroupCacheSource groupCacheSource(CachedAssetMetadata snapshot) {
    long currentAssetId = snapshot.assetId();
    long currentRepositoryId = snapshot.repositoryId();
    String currentPath = snapshot.path();
    Map<String, Object> attributes = snapshot.attributes();
    Set<Long> visited = new HashSet<>();
    visited.add(currentAssetId);
    for (int depth = 0; depth < 16; depth++) {
      Long repositoryId = positiveLong(attribute(attributes, "sourceRepositoryId"));
      String sourcePath = text(attribute(attributes, "sourcePath"));
      if (repositoryId == null || sourcePath == null || sourcePath.isBlank()) {
        return new GroupCacheSource(currentAssetId, currentRepositoryId, currentPath);
      }
      Long flattened = positiveLong(attribute(attributes, "sourceAssetId"));
      if (flattened != null) {
        return new GroupCacheSource(flattened, repositoryId, sourcePath);
      }
      if (assetDao == null) {
        return new GroupCacheSource(currentAssetId, repositoryId, sourcePath);
      }
      Optional<AssetRecord> source = assetDao.findAssetByPath(repositoryId, sourcePath);
      if (source.isEmpty() || !visited.add(source.get().id())) {
        return new GroupCacheSource(currentAssetId, repositoryId, sourcePath);
      }
      currentAssetId = source.get().id();
      currentRepositoryId = source.get().repositoryId();
      currentPath = source.get().path();
      attributes = source.get().attributes();
    }
    return new GroupCacheSource(currentAssetId, currentRepositoryId, currentPath);
  }

  private static Object attribute(Map<String, Object> attributes, String name) {
    return attributes == null ? null : attributes.get(name);
  }

  private static Long positiveLong(Object value) {
    if (value instanceof Number number) {
      long parsed = number.longValue();
      return parsed > 0 ? parsed : null;
    }
    if (value == null) return null;
    try {
      long parsed = Long.parseLong(value.toString());
      return parsed > 0 ? parsed : null;
    } catch (NumberFormatException ignored) {
      return null;
    }
  }

  private static String text(Object value) {
    return value == null ? null : value.toString();
  }

  private record GroupCacheSource(long assetId, long repositoryId, String path) {}

  private long requireBlobStore(RepositoryRuntime runtime) {
    Long id = runtime.blobStoreId();
    if (id == null) {
      throw new IllegalStateException("Group " + runtime.name() + " has no blob store assigned");
    }
    return id;
  }

  private static final class DispatchedRepositories {
    private final long entryRepositoryId;
    private final Set<Long> repositoryIds = new HashSet<>();

    private DispatchedRepositories(long entryRepositoryId) {
      this.entryRepositoryId = entryRepositoryId;
    }

    long entryRepositoryId() {
      return entryRepositoryId;
    }

    boolean contains(RepositoryRuntime runtime) {
      return repositoryIds.contains(runtime.id());
    }

    void add(RepositoryRuntime runtime) {
      repositoryIds.add(runtime.id());
    }
  }

  // workaround: ByteArrayOutputStream import retained for potential future capture path
  @SuppressWarnings("unused")
  private static byte[] drain(InputStream in) throws IOException {
    try (ByteArrayOutputStream out = new ByteArrayOutputStream()) {
      in.transferTo(out);
      return out.toByteArray();
    }
  }
}
