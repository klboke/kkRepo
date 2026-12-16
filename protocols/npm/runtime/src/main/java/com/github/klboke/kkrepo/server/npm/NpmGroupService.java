package com.github.klboke.kkrepo.server.npm;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.klboke.kkrepo.core.BlobStorage;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.AssetBlobRecord;
import com.github.klboke.kkrepo.protocol.npm.NpmMetadata;
import com.github.klboke.kkrepo.protocol.npm.NpmPackageId;
import com.github.klboke.kkrepo.protocol.npm.NpmPath;
import com.github.klboke.kkrepo.server.blob.BlobReferenceCodec;
import com.github.klboke.kkrepo.server.cache.CachedAssetMetadata;
import com.github.klboke.kkrepo.server.cache.GroupMemberAssetCache;
import com.github.klboke.kkrepo.server.cache.NexusCacheType;
import com.github.klboke.kkrepo.server.runtime.BlobStorageRegistry;
import com.github.klboke.kkrepo.server.runtime.RepositoryResponse;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import java.io.IOException;
import java.io.InputStream;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.stereotype.Service;

@Service
public class NpmGroupService {
  private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};

  private final NpmHostedService hosted;
  private final NpmProxyService proxy;
  private final ObjectMapper mapper;
  private final NpmGroupPackumentCache packumentCache;
  private final GroupMemberAssetCache groupMemberAssetCache;
  private final BlobStorageRegistry blobStorageRegistry;
  private final NpmAssetWriter writer;

  public NpmGroupService(
      NpmHostedService hosted,
      NpmProxyService proxy,
      ObjectMapper mapper,
      NpmGroupPackumentCache packumentCache,
      GroupMemberAssetCache groupMemberAssetCache,
      BlobStorageRegistry blobStorageRegistry,
      NpmAssetWriter writer) {
    this.hosted = hosted;
    this.proxy = proxy;
    this.mapper = mapper;
    this.packumentCache = packumentCache;
    this.groupMemberAssetCache = groupMemberAssetCache;
    this.blobStorageRegistry = blobStorageRegistry;
    this.writer = writer;
  }

  public RepositoryResponse get(RepositoryRuntime group, NpmPath path, String repositoryBaseUrl, boolean headOnly) {
    return get(group, path, repositoryBaseUrl, headOnly, NpmPackumentVariant.FULL);
  }

  public RepositoryResponse get(
      RepositoryRuntime group,
      NpmPath path,
      String repositoryBaseUrl,
      boolean headOnly,
      NpmPackumentVariant variant) {
    if (!group.isGroup()) {
      throw new IllegalStateException("NpmGroupService.get called on non-group " + group.name());
    }
    if (group.members().isEmpty()) {
      throw new NpmExceptions.NpmNotFoundException(path.rawPath());
    }
    return switch (path.kind()) {
      case PACKAGE_ROOT, PACKAGE_VERSION -> getMergedPackageRoot(group, path.packageId(), repositoryBaseUrl, headOnly,
          variant);
      case TARBALL -> firstWin(group, path, repositoryBaseUrl, headOnly);
      case DIST_TAGS -> getMergedDistTags(group, path.packageId(), headOnly);
      default -> throw new NpmExceptions.NpmNotFoundException(path.rawPath());
    };
  }

  private RepositoryResponse getMergedPackageRoot(
      RepositoryRuntime group,
      NpmPackageId packageId,
      String repositoryBaseUrl,
      boolean headOnly,
      NpmPackumentVariant variant) {
    Instant now = Instant.now();
    Optional<PackageRootContent<byte[]>> cached = loadCachedPackageRoot(
        group, packageId, variant, now, in -> NpmPackumentResponseWriter.writeCached(
            mapper, in, variant, packageId, repositoryBaseUrl));
    if (cached.isPresent()) {
      var content = cached.get();
      return packageRootResponse(
          content.value(), content.lastModified(), headOnly, content.minimumReleaseAgeValidUntil())
          .withInternalAttribute(NpmGroupPackumentCache.SOURCE, content.source());
    }
    var content = buildPackageRoot(group, packageId, variant, now);
    byte[] bytes = NpmPackumentResponseWriter.write(
        mapper, content.value(), null, null, variant, packageId, repositoryBaseUrl);
    return packageRootResponse(
        bytes, content.lastModified(), headOnly, content.minimumReleaseAgeValidUntil())
        .withInternalAttribute(NpmGroupPackumentCache.SOURCE, content.source());
  }

  private PackageRootContent<Map<String, Object>> buildPackageRoot(
      RepositoryRuntime group,
      NpmPackageId packageId,
      NpmPackumentVariant variant,
      Instant now) {
    MergedPackageRoot merged = mergePackageRoot(
        group,
        packageId,
        containsMinimumReleaseAgeProxy(group),
        variant);
    CachedAssetMetadata source = null;
    if (packumentCache != null && packumentCache.enabled()) {
      NpmAssetWriter.Stored stored = storePackageRoot(
          group, packageId, variant, merged, now);
      if (stored != null) source = CachedAssetMetadata.of(stored.asset(), stored.blob());
    }
    return new PackageRootContent<>(
        merged.packageRoot(), source == null ? now : source.lastUpdatedAt(),
        merged.minimumReleaseAgeValidUntil(), source);
  }

  private <T> Optional<PackageRootContent<T>> loadCachedPackageRoot(
      RepositoryRuntime group,
      NpmPackageId packageId,
      NpmPackumentVariant variant,
      Instant now,
      PackumentReader<T> reader) {
    if (packumentCache == null) {
      return Optional.empty();
    }
    Optional<CachedAssetMetadata> fresh = packumentCache.findFresh(group, packageId, variant, now);
    if (fresh.isEmpty()) {
      return Optional.empty();
    }
    CachedAssetMetadata cached = fresh.get();
    AssetBlobRecord blob = cached.toBlobRecord();
    if (blob == null) {
      return Optional.empty();
    }
    BlobStorage storage = blobStorageRegistry.forBlobStoreId(blob.blobStoreId());
    try (InputStream in = storage.get(BlobReferenceCodec.reference(
        blob.blobRef(), blob.objectKey(), blob.sha256(), blob.size())).orElse(null)) {
      if (in == null) {
        return Optional.empty();
      }
      return Optional.of(new PackageRootContent<>(
          reader.read(in),
          cached.lastUpdatedAt(),
          packumentCache.minimumReleaseAgeValidUntil(cached), cached));
    } catch (IOException e) {
      throw new IllegalStateException(
          "Failed reading cached npm group package root "
              + group.name() + "/" + variant.cachePath(packageId), e);
    }
  }

  private NpmAssetWriter.Stored storePackageRoot(
      RepositoryRuntime group,
      NpmPackageId packageId,
      NpmPackumentVariant variant,
      MergedPackageRoot merged,
      Instant now) {
    long blobStoreId = requireBlobStore(group);
    BlobStorage storage = blobStorageRegistry.forBlobStoreId(blobStoreId);
    return writer.writePackageRootCache(
        group,
        storage,
        blobStoreId,
        packageId,
        variant,
        merged.bytes(),
        "group",
        group.name(),
        Map.of(),
        packumentCache.freshAttributes(group, now, variant, merged.minimumReleaseAgeValidUntil()),
        variant == NpmPackumentVariant.FULL,
        merged.sourceBlobs());
  }

  private MergedPackageRoot mergePackageRoot(
      RepositoryRuntime group,
      NpmPackageId packageId,
      boolean policyAware,
      NpmPackumentVariant variant) {
    List<Map<String, Object>> roots = new ArrayList<>();
    Map<Long, Long> sourceBlobs = new LinkedHashMap<>();
    Instant minimumReleaseAgeValidUntil = null;
    for (RepositoryRuntime member : group.members()) {
      try {
        RepositoryResponse response = dispatch(member,
            new NpmPath(NpmPath.Kind.PACKAGE_ROOT, packageId.id(), packageId, null, null, null, null),
            // Cache a neutral projection. External context paths may themselves contain /-/;
            // only the final response writer should introduce the request's base URL.
            "npm", false, variant);
        try (InputStream body = response.body()) {
          if (body != null) {
            roots.add(mapper.readValue(body, MAP_TYPE));
            if (response.internalAttribute(NpmGroupPackumentCache.SOURCE) instanceof CachedAssetMetadata source) {
              sourceBlobs.put(source.assetId(), source.blobId());
            }
            if (policyAware) {
              Object rawValidUntil = response.internalAttribute(
                  NpmProxyService.POLICY_VALID_UNTIL_CONTEXT);
              Instant memberValidUntil = rawValidUntil instanceof Instant instant
                  ? instant
                  : null;
              if (memberValidUntil != null
                  && (minimumReleaseAgeValidUntil == null
                      || memberValidUntil.isBefore(minimumReleaseAgeValidUntil))) {
                minimumReleaseAgeValidUntil = memberValidUntil;
              }
            }
          }
        }
      } catch (NpmExceptions.NpmNotFoundException | NpmExceptions.BadUpstreamException
          | NpmExceptions.MethodNotAllowed ignored) {
        // member miss/down; try the next member
      } catch (IOException e) {
        throw new IllegalStateException("Failed reading npm metadata from group member", e);
      }
    }
    if (roots.isEmpty()) {
      throw new NpmExceptions.NpmNotFoundException("Package '" + packageId.id() + "' not found");
    }
    Map<String, Object> merged = roots.size() == 1 ? roots.get(0) : NpmMetadata.merge(roots);
    return new MergedPackageRoot(
        merged, NpmResponseSupport.write(mapper, merged), minimumReleaseAgeValidUntil, sourceBlobs);
  }

  private static RepositoryResponse packageRootResponse(
      byte[] bytes,
      Instant lastModified,
      boolean headOnly,
      Instant minimumReleaseAgeValidUntil) {
    RepositoryResponse response = RepositoryResponse.bytes(
        200, bytes, NpmResponseSupport.JSON, null, lastModified, headOnly);
    return response.withInternalAttribute(
        NpmProxyService.POLICY_VALID_UNTIL_CONTEXT, minimumReleaseAgeValidUntil);
  }

  private RepositoryResponse getMergedDistTags(RepositoryRuntime group, NpmPackageId packageId, boolean headOnly) {
    Instant now = Instant.now();
    var packageRoot = loadCachedPackageRoot(group, packageId, NpmPackumentVariant.FULL, now,
        in -> mapper.readValue(in, MAP_TYPE))
        .orElseGet(() -> buildPackageRoot(group, packageId, NpmPackumentVariant.FULL, now));
    byte[] bytes = NpmResponseSupport.write(mapper, NpmMetadata.distTags(packageRoot.value()));
    return RepositoryResponse.bytes(
        200, bytes, NpmResponseSupport.JSON, null, packageRoot.lastModified(), headOnly);
  }

  private RepositoryResponse firstWin(
      RepositoryRuntime group,
      NpmPath path,
      String repositoryBaseUrl,
      boolean headOnly) {
    NpmExceptions.ReleaseAgeDenied releaseAgeDenied = null;
    NexusCacheType cacheType = NexusCacheType.CONTENT;
    String cachePath = groupMemberCachePath(path);
    Optional<Long> cachedMemberId = groupMemberAssetCache == null
        ? Optional.empty()
        : groupMemberAssetCache.get(group, cachePath, cacheType);
    if (cachedMemberId.isPresent()) {
      RepositoryRuntime cachedMember = group.members().stream()
          .filter(member -> member.id() == cachedMemberId.get())
          .findFirst()
          .orElse(null);
      if (cachedMember != null) {
        try {
          return dispatch(cachedMember, path, repositoryBaseUrl, headOnly);
        } catch (NpmExceptions.ReleaseAgeDenied denied) {
          releaseAgeDenied = denied;
          groupMemberAssetCache.evict(group, cachePath, cacheType);
        } catch (NpmExceptions.NpmNotFoundException | NpmExceptions.BadUpstreamException
            | NpmExceptions.MethodNotAllowed ignored) {
          groupMemberAssetCache.evict(group, cachePath, cacheType);
        }
      }
    }
    for (RepositoryRuntime member : group.members()) {
      try {
        RepositoryResponse response = dispatch(member, path, repositoryBaseUrl, headOnly);
        if (groupMemberAssetCache != null) {
          groupMemberAssetCache.put(group, cachePath, cacheType, member.id());
        }
        return response;
      } catch (NpmExceptions.ReleaseAgeDenied denied) {
        if (releaseAgeDenied == null) {
          releaseAgeDenied = denied;
        }
      } catch (NpmExceptions.NpmNotFoundException ignored) {
      } catch (NpmExceptions.BadUpstreamException e) {
        // Nexus group repositories only return successful member responses; keep probing.
      } catch (NpmExceptions.MethodNotAllowed ignored) {
      }
    }
    if (releaseAgeDenied != null) {
      throw releaseAgeDenied;
    }
    throw new NpmExceptions.NpmNotFoundException(path.rawPath());
  }

  private static boolean containsMinimumReleaseAgeProxy(RepositoryRuntime runtime) {
    if (runtime == null) {
      return false;
    }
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

  private static String groupMemberCachePath(NpmPath path) {
    if (path.kind() == NpmPath.Kind.TARBALL && path.packageId() != null && path.tarballName() != null) {
      return path.assetPath();
    }
    return path.rawPath();
  }

  private RepositoryResponse dispatch(
      RepositoryRuntime member,
      NpmPath path,
      String repositoryBaseUrl,
      boolean headOnly) {
    return dispatch(member, path, repositoryBaseUrl, headOnly, NpmPackumentVariant.FULL);
  }

  private RepositoryResponse dispatch(
      RepositoryRuntime member,
      NpmPath path,
      String repositoryBaseUrl,
      boolean headOnly,
      NpmPackumentVariant variant) {
    return switch (member.type()) {
      case HOSTED -> variant == NpmPackumentVariant.FULL
          ? hosted.get(member, path, repositoryBaseUrl, headOnly)
          : hosted.get(member, path, repositoryBaseUrl, headOnly, variant);
      case PROXY -> variant == NpmPackumentVariant.FULL
          ? proxy.get(member, path, repositoryBaseUrl, headOnly)
          : proxy.get(member, path, repositoryBaseUrl, headOnly, variant);
      case GROUP -> variant == NpmPackumentVariant.FULL
          ? get(member, path, repositoryBaseUrl, headOnly)
          : get(member, path, repositoryBaseUrl, headOnly, variant);
    };
  }

  private static long requireBlobStore(RepositoryRuntime runtime) {
    if (runtime.blobStoreId() == null) {
      throw new IllegalStateException("Repository has no blob store: " + runtime.name());
    }
    return runtime.blobStoreId();
  }

  private record MergedPackageRoot(
      Map<String, Object> packageRoot,
      byte[] bytes,
      Instant minimumReleaseAgeValidUntil,
      Map<Long, Long> sourceBlobs) {
  }

  @FunctionalInterface
  private interface PackumentReader<T> {
    T read(InputStream input) throws IOException;
  }

  private record PackageRootContent<T>(
      T value,
      Instant lastModified,
      Instant minimumReleaseAgeValidUntil,
      CachedAssetMetadata source) {
  }
}
