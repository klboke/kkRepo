package com.github.klboke.kkrepo.server.raw;

import com.github.klboke.kkrepo.core.BlobStorage;
import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.persistence.jdbc.api.AssetDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.PersistenceHashes;
import com.github.klboke.kkrepo.persistence.jdbc.api.ProxyStateDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.ComponentRecord;
import com.github.klboke.kkrepo.server.cache.AssetMetadataCache;
import com.github.klboke.kkrepo.server.cache.CachedAssetMetadata;
import com.github.klboke.kkrepo.server.cache.NexusCacheType;
import com.github.klboke.kkrepo.server.cache.NexusLikeCacheController;
import com.github.klboke.kkrepo.server.cache.NexusLikeCacheInfo;
import com.github.klboke.kkrepo.server.proxy.PackageIntegrity;
import com.github.klboke.kkrepo.server.runtime.BlobStorageRegistry;
import com.github.klboke.kkrepo.server.runtime.proxy.HttpRemoteFetcher;
import com.github.klboke.kkrepo.server.runtime.RepositoryExceptions;
import com.github.klboke.kkrepo.server.runtime.RepositoryResponse;
import com.github.klboke.kkrepo.server.runtime.proxy.ProxyNegativeCache;
import com.github.klboke.kkrepo.server.runtime.proxy.RemoteUrlBuilder;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import com.github.klboke.kkrepo.server.runtime.proxy.RepositoryOutboundBlock.Blocked;
import com.github.klboke.kkrepo.server.proxy.ProxyRequestAudit;
import java.io.IOException;
import java.io.InputStream;
import java.time.Instant;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.function.UnaryOperator;
import org.springframework.stereotype.Service;

@Service
public class RawProxyService {
  @org.springframework.beans.factory.annotation.Autowired
  private com.github.klboke.kkrepo.server.proxy.ProgressiveProxyService streaming;

  private static final long[] BACKOFF_SECONDS = {30, 60, 120, 300, 600, 1800};
  static final String REMOTE_SOURCE_FINGERPRINT = "remoteSourceFingerprint";

  private final AssetDao assetDao;
  private final BlobStorageRegistry blobStorageRegistry;
  private final RawAssetWriter writer;
  private final RawAssetReader reader;
  private final ProxyStateDao proxyStateDao;
  private final HttpRemoteFetcher fetcher;
  private final ProxyNegativeCache negativeCache;
  private final AssetMetadataCache assetMetadataCache;
  private NexusLikeCacheController tokens;

  @org.springframework.beans.factory.annotation.Autowired
  void setTokens(NexusLikeCacheController tokens) {
    this.tokens = tokens;
  }

  public RawProxyService(
      AssetDao assetDao,
      BlobStorageRegistry blobStorageRegistry,
      RawAssetWriter writer,
      RawAssetReader reader,
      ProxyStateDao proxyStateDao,
      HttpRemoteFetcher fetcher,
      ProxyNegativeCache negativeCache,
      AssetMetadataCache assetMetadataCache) {
    this.assetDao = assetDao;
    this.blobStorageRegistry = blobStorageRegistry;
    this.writer = writer;
    this.reader = reader;
    this.proxyStateDao = proxyStateDao;
    this.fetcher = fetcher;
    this.negativeCache = negativeCache;
    this.assetMetadataCache = assetMetadataCache;
  }

  public RepositoryResponse get(RepositoryRuntime runtime, String rawPath, boolean headOnly) {
    ensureProxy(runtime);
    if (RawHostedService.isDirectoryRequest(rawPath)) {
      return getIndex(runtime, rawPath, headOnly);
    }
    String path = RawHostedService.normalizeAssetPath(rawPath);
    return getAsset(runtime, path, headOnly);
  }

  private RepositoryResponse getIndex(RepositoryRuntime runtime, String rawPath, boolean headOnly) {
    String base = RawHostedService.normalizeDirectoryPath(rawPath);
    String directoryPath = base.isEmpty() ? "." : base + "/.";
    try {
      // Nexus represents a directory page as '.' rather than aliasing index.html.
      // Use the normal durable asset pipeline so cache TTL, validators, deletion,
      // download policy and shared invalidation continue to work across replicas.
      return getAsset(runtime, directoryPath, base.isEmpty() ? "" : base + "/", headOnly);
    } catch (RepositoryExceptions.NotFoundException ignored) {
      // Nexus tries explicit index files only after the directory URL is not found.
    }
    RepositoryExceptions.BadUpstreamException lastUpstream = null;
    for (String candidate : RawHostedService.indexCandidates(base)) {
      try {
        return getAsset(runtime, candidate, headOnly);
      } catch (RepositoryExceptions.NotFoundException ignored) {
        // Try index.htm after index.html, then report the Nexus raw browse-style 404.
      } catch (RepositoryExceptions.BadUpstreamException e) {
        lastUpstream = e;
      }
    }
    if (lastUpstream != null) throw lastUpstream;
    throw new RepositoryExceptions.NotFoundException("You can't browse this way");
  }

  public RepositoryResponse getAsset(RepositoryRuntime runtime, String path, boolean headOnly) {
    return getAsset(runtime, path, path, headOnly);
  }

  public RepositoryResponse getAsset(RepositoryRuntime runtime, String path, String remotePath, boolean headOnly) {
    String remoteUrl = buildRemoteUrl(runtime.proxyRemoteUrl(), remotePath);
    if (progressiveArtifact(runtime, path)) {
      com.github.klboke.kkrepo.server.proxy.ProgressiveProxyService.enableRanges(runtime, path);
    }
    String sourceFingerprint = remoteSourceFingerprint(runtime, remoteUrl);
    Optional<CachedAssetMetadata> cached = sourceCompatible(
        lookupCached(runtime, path), sourceFingerprint, runtime, remoteUrl);
    Instant now = Instant.now();
    if (cached.isPresent() && isFresh(cached.get(), runtime.contentMaxAgeMinutesOrDefault(), now)
        && (runtime.format() != RepositoryFormat.NUGET || canRevalidate(runtime, cached, sourceFingerprint))) {
      return reader.serveSnapshot(cached.get(), headOnly, path, runtime.rawContentDispositionOrDefault());
    }
    if (negativeCache.isNotFoundCached(runtime, negativeCachePath(runtime, path, sourceFingerprint))) {
      throw new RepositoryExceptions.NotFoundException(path);
    }
    if (proxyStateDao.isBlocked(runtime.id(), now)) {
      if (cached.isPresent()) {
        return reader.serveSnapshot(cached.get(), headOnly, path, runtime.rawContentDispositionOrDefault());
      }
      throw new RepositoryExceptions.BadUpstreamException("Upstream temporarily blocked");
    }
    return fetchAndCache(
        runtime, path, remoteUrl, sourceFingerprint, cached, headOnly, now);
  }

  public RepositoryResponse getAssetFromUrl(RepositoryRuntime runtime, String path, String remoteUrl, boolean headOnly) {
    return getAssetFromUrl(
        runtime, path, remoteUrl, runtime.contentMaxAgeMinutesOrDefault(),
        HttpRemoteFetcher.TimeoutProfile.CONTENT, ComponentBinding.perAsset(), headOnly);
  }

  /** Offline upgrade fallback before any service index was cached; still applies download policy. */
  public Optional<RepositoryResponse> getLegacyNugetAsset(RepositoryRuntime runtime, String path, boolean headOnly) {
    if (runtime.format() != RepositoryFormat.NUGET) return Optional.empty();
    return lookupCached(runtime, path)
        .filter(cached -> cached.blob() != null && isLegacyNugetSource(runtime,
            stringAttr(cached.blob().attributes(), REMOTE_SOURCE_FINGERPRINT)))
        .map(cached -> reader.serveSnapshot(cached, headOnly, path, runtime.rawContentDispositionOrDefault()));
  }

  public RepositoryResponse getAssetFromUrlWithComponent(
      RepositoryRuntime runtime,
      String path,
      String remoteUrl,
      ComponentRecord component,
      boolean headOnly) {
    return getAssetFromUrl(
        runtime, path, remoteUrl, runtime.contentMaxAgeMinutesOrDefault(),
        HttpRemoteFetcher.TimeoutProfile.CONTENT, ComponentBinding.explicit(component), headOnly);
  }

  /**
   * Serves content pinned by a metadata response for the lifetime of that metadata snapshot.
   * The content still uses the large-body timeout profile when it eventually needs refreshing.
   */
  public RepositoryResponse getPinnedAssetFromUrl(
      RepositoryRuntime runtime, String path, String remoteUrl, boolean headOnly) {
    return getAssetFromUrl(
        runtime, path, remoteUrl, runtime.metadataMaxAgeMinutesOrDefault(),
        HttpRemoteFetcher.TimeoutProfile.CONTENT, ComponentBinding.perAsset(), headOnly);
  }

  /**
   * Caches a package for the content age and lets the format bind its verified component and
   * Browse path. Replacing the bytes must not insert a second, raw Browse path for that asset.
   */
  public RepositoryResponse getAssetFromUrlHidden(
      RepositoryRuntime runtime, String path, String remoteUrl, boolean headOnly) {
    return getAssetFromUrl(
        runtime, path, remoteUrl, runtime.contentMaxAgeMinutesOrDefault(),
        HttpRemoteFetcher.TimeoutProfile.CONTENT, ComponentBinding.hidden(), "", headOnly);
  }

  /**
   * Caches immutable protocol content without inventing a generic component coordinate.
   *
   * <p>Formats whose exact component identity comes from a large remote index can return the
   * bytes first and attach the component projection after that index has been processed.
   */
  public RepositoryResponse getPinnedAssetFromUrlUnindexed(
      RepositoryRuntime runtime, String path, String remoteUrl, boolean headOnly) {
    return getAssetFromUrl(
        runtime, path, remoteUrl, runtime.metadataMaxAgeMinutesOrDefault(),
        HttpRemoteFetcher.TimeoutProfile.CONTENT, ComponentBinding.none(), "", headOnly);
  }

  public RepositoryResponse getPinnedAssetFromUrlWithComponent(
      RepositoryRuntime runtime,
      String path,
      String remoteUrl,
      ComponentRecord component,
      boolean headOnly) {
    return getAssetFromUrl(
        runtime, path, remoteUrl, runtime.metadataMaxAgeMinutesOrDefault(),
        HttpRemoteFetcher.TimeoutProfile.CONTENT, ComponentBinding.explicit(component), headOnly);
  }

  /**
   * Caches a protocol asset at its canonical repository path while indexing an independent
   * logical path for Browse. The two paths intentionally differ for formats such as Conda whose
   * Nexus component tree is richer than the client-facing download layout.
   */
  public RepositoryResponse getPinnedAssetFromUrlWithComponentAtBrowsePath(
      RepositoryRuntime runtime,
      String path,
      String remoteUrl,
      ComponentRecord component,
      String browsePath,
      boolean headOnly) {
    return getAssetFromUrl(
        runtime, path, remoteUrl, runtime.metadataMaxAgeMinutesOrDefault(),
        HttpRemoteFetcher.TimeoutProfile.CONTENT, ComponentBinding.explicit(component),
        browsePath, headOnly);
  }

  public RepositoryResponse getMetadataFromUrl(
      RepositoryRuntime runtime, String path, String remoteUrl, boolean headOnly) {
    return getAssetFromUrl(
        runtime, path, remoteUrl, runtime.metadataMaxAgeMinutesOrDefault(),
        HttpRemoteFetcher.TimeoutProfile.METADATA, ComponentBinding.perAsset(), headOnly);
  }

  public RepositoryResponse getMetadataFromUrlUnindexed(
      RepositoryRuntime runtime, String path, String remoteUrl, boolean headOnly) {
    return getAssetFromUrl(
        runtime, path, remoteUrl, runtime.metadataMaxAgeMinutesOrDefault(),
        HttpRemoteFetcher.TimeoutProfile.METADATA, ComponentBinding.none(), headOnly);
  }

  /** Caches protocol discovery state without creating a component or Browse node. */
  public RepositoryResponse getMetadataFromUrlHidden(
      RepositoryRuntime runtime, String path, String remoteUrl, boolean headOnly) {
    return getAssetFromUrl(
        runtime, path, remoteUrl, runtime.metadataMaxAgeMinutesOrDefault(),
        HttpRemoteFetcher.TimeoutProfile.METADATA, ComponentBinding.hidden(), "", headOnly);
  }

  /** Validates bounded protocol metadata before publishing it to the durable cache. */
  public RepositoryResponse getMetadataFromUrlHidden(
      RepositoryRuntime runtime, String path, String remoteUrl, boolean headOnly,
      String validationId, UnaryOperator<InputStream> validator) {
    return getAssetFromUrl(runtime, path, remoteUrl, runtime.metadataMaxAgeMinutesOrDefault(),
        HttpRemoteFetcher.TimeoutProfile.METADATA,
        new ComponentBinding(ComponentMode.HIDDEN, null, new MetadataValidation(validationId, validator)), "", headOnly);
  }

  /** A durable discovery hint, rebuilt through the watermark-coordinated metadata cache. */
  public boolean hasValidatedMetadataFromUrlHidden(
      RepositoryRuntime runtime, String path, String remoteUrl, String validationId) {
    String fingerprint = remoteSourceFingerprint(runtime, remoteUrl);
    // Even a stale validated document proves successful discovery. The subsequent
    // ordinary metadata read still applies its TTL, refresh and outage fallback.
    // Legacy or unvalidated bytes must never establish a discovery-mode decision.
    return lookupCached(runtime, path).filter(snapshot -> snapshot.blob() != null
        && validationId.equals(stringAttr(snapshot.blob().attributes(), "metadataValidation"))
        && fingerprint.equals(stringAttr(snapshot.blob().attributes(), REMOTE_SOURCE_FINGERPRINT))).isPresent();
  }

  public RepositoryResponse getMetadataFromUrlWithComponent(
      RepositoryRuntime runtime,
      String path,
      String remoteUrl,
      ComponentRecord component,
      boolean headOnly) {
    return getAssetFromUrl(
        runtime, path, remoteUrl, runtime.metadataMaxAgeMinutesOrDefault(),
        HttpRemoteFetcher.TimeoutProfile.METADATA, ComponentBinding.explicit(component), headOnly);
  }

  private RepositoryResponse getAssetFromUrl(
      RepositoryRuntime runtime, String path, String remoteUrl, int maxAgeMinutes,
      HttpRemoteFetcher.TimeoutProfile timeoutProfile,
      ComponentBinding componentBinding,
      boolean headOnly) {
    return getAssetFromUrl(
        runtime, path, remoteUrl, maxAgeMinutes, timeoutProfile, componentBinding, path, headOnly);
  }

  private RepositoryResponse getAssetFromUrl(
      RepositoryRuntime runtime, String path, String remoteUrl, int maxAgeMinutes,
      HttpRemoteFetcher.TimeoutProfile timeoutProfile,
      ComponentBinding componentBinding,
      String browsePath,
      boolean headOnly) {
    if (timeoutProfile == HttpRemoteFetcher.TimeoutProfile.CONTENT && progressiveArtifact(runtime, path)) {
      com.github.klboke.kkrepo.server.proxy.ProgressiveProxyService.enableRanges(runtime, path);
    }
    String sourceFingerprint = remoteSourceFingerprint(runtime, remoteUrl);
    Optional<CachedAssetMetadata> cached = sourceCompatible(
        lookupCached(runtime, path), sourceFingerprint, runtime, remoteUrl)
        .filter(snapshot -> validCachedMetadata(runtime, path, snapshot, componentBinding.validation()));
    Instant now = Instant.now();
    if (cached.isPresent() && isFresh(cached.get(), maxAgeMinutes, now)
        && (runtime.format() != RepositoryFormat.NUGET || canRevalidate(runtime, cached, sourceFingerprint))) {
      return reader.serveSnapshot(cached.get(), headOnly, path, runtime.rawContentDispositionOrDefault());
    }
    if (negativeCache.isNotFoundCached(runtime, negativeCachePath(runtime, path, sourceFingerprint))) {
      throw new RepositoryExceptions.NotFoundException(path);
    }
    if (proxyStateDao.isBlocked(runtime.id(), now)) {
      if (cached.isPresent()) {
        return reader.serveSnapshot(cached.get(), headOnly, path, runtime.rawContentDispositionOrDefault());
      }
      throw new RepositoryExceptions.BadUpstreamException("Upstream temporarily blocked");
    }
    return fetchAndCacheUrl(
        runtime, path, remoteUrl, sourceFingerprint, cached, headOnly, now, timeoutProfile,
        componentBinding, browsePath);
  }

  private boolean validCachedMetadata(
      RepositoryRuntime runtime, String path, CachedAssetMetadata snapshot, MetadataValidation validation) {
    if (validation == null || (snapshot.blob() != null
        && validation.id().equals(stringAttr(snapshot.blob().attributes(), "metadataValidation")))) return true;
    // Old unvalidated entries may be malformed. Treat them as misses, without deleting a
    // concurrent replica's replacement. A successful write uses the normal shared invalidation.
    try (InputStream body = reader.serveSnapshot(snapshot, false, path, runtime.rawContentDispositionOrDefault()).body();
         InputStream checked = validation.validator().apply(body)) {
      return true;
    } catch (RepositoryExceptions.BadUpstreamException | RepositoryExceptions.NotFoundException | IOException invalid) {
      return false;
    }
  }

  private Optional<CachedAssetMetadata> lookupCached(RepositoryRuntime runtime, String path) {
    return assetMetadataCache.find(
        runtime.id(), path,
        () -> AssetMetadataCache.Loaded.from(assetDao.findAssetByPath(runtime.id(), path), assetDao));
  }

  private RepositoryResponse fetchAndCache(
      RepositoryRuntime runtime,
      String path,
      String remoteUrl,
      String sourceFingerprint,
      Optional<CachedAssetMetadata> cached,
      boolean headOnly,
      Instant now) {
    String etag = null;
    Instant lastModified = null;
    if (canRevalidate(runtime, cached, sourceFingerprint)) {
      Map<String, Object> attrs = cached.get().blob().attributes();
      etag = stringAttr(attrs, "remoteEtag");
      lastModified = instantAttr(attrs, "remoteLastModified");
    }
    HttpRemoteFetcher.Request req = new HttpRemoteFetcher.Request(
        remoteUrl, etag, lastModified, null, false)
        .withTimeoutProfile(HttpRemoteFetcher.TimeoutProfile.CONTENT)
        .withRepositoryForContent(runtime);
    return fetchAndCache(
        runtime, path, sourceFingerprint, cached, headOnly, now, req,
        ComponentBinding.perAsset(), path);
  }

  private RepositoryResponse fetchAndCacheUrl(
      RepositoryRuntime runtime,
      String path,
      String remoteUrl,
      String sourceFingerprint,
      Optional<CachedAssetMetadata> cached,
      boolean headOnly,
      Instant now,
      HttpRemoteFetcher.TimeoutProfile timeoutProfile,
      ComponentBinding componentBinding,
      String browsePath) {
    String etag = null;
    Instant lastModified = null;
    if (canRevalidate(runtime, cached, sourceFingerprint)) {
      Map<String, Object> attrs = cached.get().blob().attributes();
      etag = stringAttr(attrs, "remoteEtag");
      lastModified = instantAttr(attrs, "remoteLastModified");
    }
    HttpRemoteFetcher.Request req = cachePopulationRequest(
        runtime, remoteUrl, etag, lastModified).withTimeoutProfile(timeoutProfile);
    return fetchAndCache(
        runtime, path, sourceFingerprint, cached, headOnly, now, req, componentBinding,
        browsePath);
  }

  static HttpRemoteFetcher.Request cachePopulationRequest(
      RepositoryRuntime runtime,
      String remoteUrl,
      String etag,
      Instant lastModified) {
    // Even when the client requested HEAD, an uncached proxy asset must be fetched with GET so
    // the cache is populated with the complete body. headOnly is applied only to the response
    // returned after persistence; forwarding HEAD upstream would create a zero-byte cached blob.
    return new HttpRemoteFetcher.Request(
        remoteUrl, etag, lastModified, null, false)
        .withTimeoutProfile(HttpRemoteFetcher.TimeoutProfile.CONTENT)
        .withRepositoryForContent(runtime);
  }

  private RepositoryResponse fetchAndCache(
      RepositoryRuntime runtime,
      String path,
      String sourceFingerprint,
      Optional<CachedAssetMetadata> cached,
      boolean headOnly,
      Instant now,
      HttpRemoteFetcher.Request req,
      ComponentBinding componentBinding,
      String browsePath) {
    // Capture before I/O. A late response must not publish in a newer generation.
    var verification = tokens == null ? null : tokens.current(runtime.id(), NexusCacheType.CONTENT, now);
    String negativeToken = verification == null ? negativeCache.captureToken(runtime) : verification.cacheToken();
    try {
      RepositoryResponse response = com.github.klboke.kkrepo.server.proxy.ProgressiveProxyService.fetchArtifact(
          streaming, fetcher, req, path, runtime,
          !headOnly && cached.isEmpty() && componentBinding.validation() == null
              && req.timeoutProfile() == HttpRemoteFetcher.TimeoutProfile.CONTENT
              && progressiveArtifact(runtime, path),
          null, RawAssetWriter.isNugetPackage(runtime, path) ? PackageIntegrity::checkZip : null, result -> {
        int status = result.status();
        if (status == 304 && cached.isPresent()
            && (runtime.format() != RepositoryFormat.NUGET || canRevalidate(runtime, cached, sourceFingerprint))) {
          if (verification == null) {
            assetDao.touchAssetLastUpdated(cached.get().assetId(), now);
            assetMetadataCache.touchVerified(runtime.id(), path, now);
          } else {
            var attributes = NexusLikeCacheInfo.applyToAttributes(cached.get().attributes(), verification);
            assetDao.touchAssetLastUpdatedAndAttributes(cached.get().assetId(), now, attributes);
            assetMetadataCache.touchVerified(runtime.id(), path, now, attributes);
          }
          proxyStateDao.recordSuccess(runtime.id(), now);
          negativeCache.invalidate(runtime, negativeCachePath(runtime, path, sourceFingerprint));
          return reader.serveSnapshot(cached.get(), headOnly, path, runtime.rawContentDispositionOrDefault());
        }
        if (status >= 200 && status < 300) {
          negativeCache.invalidate(runtime, negativeCachePath(runtime, path, sourceFingerprint));
          RawAssetWriter.Stored stored;
          try {
            stored = persist(runtime, path, result, sourceFingerprint, componentBinding, browsePath, verification);
          } catch (RepositoryExceptions.BadUpstreamException invalid) {
            if (componentBinding.validation() != null) {
              return handleUpstreamFailure(runtime, path, cached, headOnly,
                  "Invalid upstream metadata", now);
            }
            throw invalid;
          }
          try {
            proxyStateDao.recordSuccess(runtime.id(), now);
            if (headOnly) {
              stored.discardBody();
              return reader.serve(stored.asset(), true, path, runtime.rawContentDispositionOrDefault());
            }
            reader.beforeRead(
                stored.asset().id(), stored.blob().id(), stored.asset().repositoryId());
            return RepositoryResponse.ok(stored.openBody(), stored.blob().size(), stored.asset().contentType(),
                stored.blob().sha1(), stored.asset().lastUpdatedAt())
                .withHeader("Content-Disposition",
                    runtime.rawContentDispositionOrDefault().toLowerCase(Locale.ROOT));
          } catch (RuntimeException e) {
            stored.discardBody();
            throw e;
          }
        }
        if (status == 404 || status == 410) {
          proxyStateDao.recordSuccess(runtime.id(), now);
          // A definitive miss is not an outage. Legacy bytes do not prove that this
          // newly discovered source ever contained the package.
          if (cached.isPresent()
              && (runtime.format() != RepositoryFormat.NUGET || canRevalidate(runtime, cached, sourceFingerprint))) {
            return reader.serveSnapshot(cached.get(), headOnly, path, runtime.rawContentDispositionOrDefault());
          }
          if (status == 404) {
            negativeCache.rememberNotFound(runtime, negativeCachePath(runtime, path, sourceFingerprint), negativeToken);
          }
          throw new RepositoryExceptions.NotFoundException(path);
        }
        return handleUpstreamFailure(runtime, path, cached, headOnly,
            "Upstream returned " + status, now);
      });
      if (streaming != null && runtime.streamingEnabled()) {
        response.withHeader("Content-Disposition", runtime.rawContentDispositionOrDefault().toLowerCase(Locale.ROOT));
      }
      return response;
    } catch (PackageIntegrity.InvalidPackage invalid) {
      if (cached.isPresent()) {
        return reader.serveSnapshot(cached.get(), headOnly, path, runtime.rawContentDispositionOrDefault());
      }
      throw new RepositoryExceptions.BadUpstreamException(invalid.getMessage(), invalid);
    } catch (Blocked blocked) {
      return reader.serveSnapshot(cached.orElseThrow(() -> new RepositoryExceptions.NotFoundException(path)),
          headOnly, path, runtime.rawContentDispositionOrDefault());
    } catch (IOException e) {
      // Transport exception messages can contain signed upstream URLs. Keep their
      // diagnostic category, but never return the message to repository readers.
      return handleUpstreamFailure(runtime, path, cached, headOnly,
          "Upstream IO error: " + e.getClass().getSimpleName(), now);
    }
  }

  private static boolean progressiveArtifact(RepositoryRuntime runtime, String path) {
    String lower = path.toLowerCase(Locale.ROOT);
    return switch (runtime.format()) {
      case RAW -> !lower.endsWith("/.") && !lower.equals(".");
      case APT -> lower.endsWith(".deb");
      case YUM -> lower.endsWith(".rpm");
      case CONDA -> lower.endsWith(".conda") || lower.endsWith(".tar.bz2");
      case NUGET -> RawAssetWriter.isNugetPackage(runtime, path);
      case RUBYGEMS -> lower.endsWith(".gem");
      // These adapters own archive/signature/identity validation outside this raw call.
      default -> false;
    };
  }

  private RawAssetWriter.Stored persist(
      RepositoryRuntime runtime,
      String path,
      HttpRemoteFetcher.Result result,
      String sourceFingerprint,
      ComponentBinding componentBinding,
      String browsePath,
      NexusLikeCacheInfo verification) {
    Map<String, Object> extras = new HashMap<>();
    if (verification != null) extras.put(NexusLikeCacheInfo.ATTR_CACHE, verification);
    extras.put(REMOTE_SOURCE_FINGERPRINT, sourceFingerprint);
    InputStream body = result.body();
    if (componentBinding.validation() != null) {
      body = componentBinding.validation().validator().apply(body);
      extras.put("metadataValidation", componentBinding.validation().id());
    }
    if (result.etag() != null) extras.put("remoteEtag", result.etag());
    if (result.lastModified() != null) extras.put("remoteLastModified", result.lastModified().toString());
    String clientIp = ProxyRequestAudit.currentClientIp();
    return switch (componentBinding.mode()) {
      case PER_ASSET -> writer.write(
          runtime, blobStorage(runtime), requireBlobStore(runtime), path, body,
          result.contentType(), extras, "proxy", clientIp, true);
      case NONE -> writer.writeUnindexed(
          runtime, blobStorage(runtime), requireBlobStore(runtime), path, body,
          result.contentType(), extras, "proxy", clientIp, true);
      case HIDDEN -> writer.writeHidden(
          runtime, blobStorage(runtime), requireBlobStore(runtime), path, body,
          result.contentType(), extras, "proxy", clientIp, true);
      case EXPLICIT -> writer.writeWithComponentAtBrowsePath(
          runtime, blobStorage(runtime), requireBlobStore(runtime), path, body,
          result.contentType(), extras, "proxy", clientIp,
          componentBinding.component(), browsePath, true);
    };
  }

  private RepositoryResponse handleUpstreamFailure(
      RepositoryRuntime runtime,
      String path,
      Optional<CachedAssetMetadata> cached,
      boolean headOnly,
      String error,
      Instant now) {
    // Conan's bounded credential refresh owns an uncached 401; do not open the repository
    // circuit breaker before that expected authentication retry can run.
    if (runtime.format() == RepositoryFormat.CONAN && cached.isEmpty() && "Upstream returned 401".equals(error)) {
      throw new RepositoryExceptions.UpstreamUnauthorizedException();
    }
    int failCount = proxyStateDao.loadState(runtime.id())
        .map(ProxyStateDao.ProxyRemoteState::failCount).orElse(0);
    long block = runtime.autoBlockOrDefault()
        ? BACKOFF_SECONDS[Math.min(failCount, BACKOFF_SECONDS.length - 1)]
        : 0;
    proxyStateDao.recordFailure(runtime.id(), block, error, now);
    if (cached.isPresent()) {
      return reader.serveSnapshot(cached.get(), headOnly, path, runtime.rawContentDispositionOrDefault());
    }
    throw new RepositoryExceptions.BadUpstreamException(error);
  }

  private boolean isFresh(CachedAssetMetadata snapshot, int ttlMinutes, Instant now) {
    if (snapshot.lastUpdatedAt() == null) return false;
    if (tokens != null) {
      var info = NexusLikeCacheInfo.fromAttributes(snapshot.attributes()).orElseGet(() ->
          new NexusLikeCacheInfo(snapshot.lastUpdatedAt(), "0", NexusCacheType.CONTENT));
      return !tokens.isStale(snapshot.repositoryId(), NexusCacheType.CONTENT, info, ttlMinutes, now);
    }
    if (ttlMinutes < 0) return true;
    return snapshot.lastUpdatedAt().plusSeconds(ttlMinutes * 60L).isAfter(now);
  }

  private static boolean canRevalidate(
      RepositoryRuntime runtime, Optional<CachedAssetMetadata> cached, String expectedFingerprint) {
    // Legacy NuGet entries remain an offline fallback, but their validators belong to
    // the previously guessed URL. Only a full response can establish the discovered source.
    return cached.isPresent() && cached.get().blob() != null
        && (runtime.format() != RepositoryFormat.NUGET || expectedFingerprint.equals(
            stringAttr(cached.get().blob().attributes(), REMOTE_SOURCE_FINGERPRINT)));
  }

  /**
   * Rejects a cache entry written for another configured upstream. Entries created before source
   * fingerprints were introduced remain usable and acquire a fingerprint on their next 200
   * refresh, avoiding a fleet-wide cold-cache event during upgrades.
   */
  private static Optional<CachedAssetMetadata> sourceCompatible(
      Optional<CachedAssetMetadata> cached,
      String expectedFingerprint,
      RepositoryRuntime runtime, String remoteUrl) {
    if (cached.isEmpty() || cached.get().blob() == null) {
      return cached;
    }
    String actual = stringAttr(
        cached.get().blob().attributes(), REMOTE_SOURCE_FINGERPRINT);
    if (expectedFingerprint.equals(actual)) return cached;
    // An old canonical entry cannot prove which opaque query representation it held.
    // Require the complete source identity even for stale fallback on query-bearing URLs.
    if (runtime.format() == RepositoryFormat.NUGET && remoteUrl.contains("?")) return Optional.empty();
    if (actual == null) return cached;
    // Before resource discovery, NuGet used the configured index alone as its identity.
    // Keep those entries usable during an offline upgrade; a later 200 refresh records
    // the discovered resource. Reconfigured indexes must still reject the old entry.
    if (isLegacyNugetSource(runtime, actual)) {
      return cached;
    }
    return Optional.empty();
  }

  private static boolean isLegacyNugetSource(RepositoryRuntime runtime, String actual) {
    return runtime.format() == RepositoryFormat.NUGET && (actual == null || (runtime.proxyRemoteUrl() != null
        && actual.equals(HexFormat.of().formatHex(
            PersistenceHashes.sha256("raw-proxy-source-v1", runtime.proxyRemoteUrl())))));
  }

  static String remoteSourceFingerprint(RepositoryRuntime runtime, String remoteUrl) {
    String configuredSource = runtime == null ? null : runtime.proxyRemoteUrl();
    String source = configuredSource == null || configuredSource.isBlank()
        ? remoteUrl
        : configuredSource;
    if (runtime != null && runtime.format() == RepositoryFormat.NUGET) {
      // Both resource moves and opaque queries can change content. Keep the complete
      // request URL; do not guess which query parameters are only rotating credentials.
      return HexFormat.of().formatHex(PersistenceHashes.sha256("nuget-resource-v1", source + "\n" + remoteUrl));
    }
    return HexFormat.of().formatHex(
        PersistenceHashes.sha256("raw-proxy-source-v1", source));
  }

  private static String negativeCachePath(RepositoryRuntime runtime, String path, String sourceFingerprint) {
    // Discovered NuGet URLs must not inherit misses for the old guessed URL or a replaced endpoint.
    return runtime.format() == RepositoryFormat.NUGET ? path + "@source:" + sourceFingerprint : path;
  }

  private void ensureProxy(RepositoryRuntime runtime) {
    if (!runtime.isProxy()) {
      throw new RepositoryExceptions.MethodNotAllowed("Operation is only valid on proxy raw repositories");
    }
  }

  private BlobStorage blobStorage(RepositoryRuntime runtime) {
    return blobStorageRegistry.forBlobStoreId(requireBlobStore(runtime));
  }

  private long requireBlobStore(RepositoryRuntime runtime) {
    Long id = runtime.blobStoreId();
    if (id == null) {
      throw new IllegalStateException("Raw proxy " + runtime.name() + " has no blob store assigned");
    }
    return id;
  }

  private static String buildRemoteUrl(String base, String path) {
    return RemoteUrlBuilder.repositoryPathString(base, path);
  }

  private static String stringAttr(Map<String, Object> attrs, String key) {
    if (attrs == null) return null;
    Object v = attrs.get(key);
    return v == null ? null : v.toString();
  }

  private static Instant instantAttr(Map<String, Object> attrs, String key) {
    String value = stringAttr(attrs, key);
    if (value == null) return null;
    try {
      return Instant.parse(value);
    } catch (RuntimeException ignored) {
      return null;
    }
  }

  private enum ComponentMode {
    PER_ASSET,
    NONE,
    HIDDEN,
    EXPLICIT
  }

  private record MetadataValidation(String id, UnaryOperator<InputStream> validator) {}

  private record ComponentBinding(ComponentMode mode, ComponentRecord component, MetadataValidation validation) {
    private static ComponentBinding perAsset() {
      return new ComponentBinding(ComponentMode.PER_ASSET, null, null);
    }

    private static ComponentBinding none() {
      return new ComponentBinding(ComponentMode.NONE, null, null);
    }

    private static ComponentBinding hidden() {
      return new ComponentBinding(ComponentMode.HIDDEN, null, null);
    }

    private static ComponentBinding explicit(ComponentRecord component) {
      if (component == null) {
        throw new IllegalArgumentException("Explicit component is required");
      }
      return new ComponentBinding(ComponentMode.EXPLICIT, component, null);
    }
  }
}
