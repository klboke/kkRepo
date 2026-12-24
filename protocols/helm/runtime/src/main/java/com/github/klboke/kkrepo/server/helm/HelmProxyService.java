package com.github.klboke.kkrepo.server.helm;

import com.github.klboke.kkrepo.core.BlobStorage;
import com.github.klboke.kkrepo.persistence.jdbc.api.AssetDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.ProxyStateDao;
import com.github.klboke.kkrepo.protocol.helm.HelmAssetKind;
import com.github.klboke.kkrepo.protocol.helm.HelmIndex;
import com.github.klboke.kkrepo.server.cache.AssetMetadataCache;
import com.github.klboke.kkrepo.server.cache.CachedAssetMetadata;
import com.github.klboke.kkrepo.server.runtime.BlobStorageRegistry;
import com.github.klboke.kkrepo.server.runtime.proxy.HttpRemoteFetcher;
import com.github.klboke.kkrepo.server.runtime.RepositoryExceptions;
import com.github.klboke.kkrepo.server.runtime.RepositoryResponse;
import com.github.klboke.kkrepo.server.runtime.proxy.ProxyNegativeCache;
import com.github.klboke.kkrepo.server.runtime.proxy.RemoteUrlBuilder;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import com.github.klboke.kkrepo.server.runtime.proxy.UpstreamBodyReadException;
import com.github.klboke.kkrepo.server.runtime.proxy.RepositoryOutboundBlock.Blocked;
import com.github.klboke.kkrepo.server.proxy.ProxyRequestAudit;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import org.springframework.stereotype.Service;

@Service
public class HelmProxyService {
  @org.springframework.beans.factory.annotation.Autowired
  private com.github.klboke.kkrepo.server.proxy.ProgressiveProxyService streaming;

  private static final long[] BACKOFF_SECONDS = {30, 60, 120, 300, 600, 1800};
  static final String INDEX_AUTHORITATIVE_ATTRIBUTE =
      HelmProxyService.class.getName() + ".indexAuthoritative";
  static final String INDEX_FRESH_UNTIL_ATTRIBUTE =
      HelmProxyService.class.getName() + ".indexFreshUntil";
  static final String PROXY_CONFIGURATION_ATTRIBUTE = "helmProxyConfiguration";

  private final AssetDao assetDao;
  private final BlobStorageRegistry blobStorageRegistry;
  private final HelmAssetWriter writer;
  private final HelmAssetReader reader;
  private final ProxyStateDao proxyStateDao;
  private final HttpRemoteFetcher fetcher;
  private final ProxyNegativeCache negativeCache;
  private final AssetMetadataCache assetMetadataCache;

  public HelmProxyService(
      AssetDao assetDao,
      BlobStorageRegistry blobStorageRegistry,
      HelmAssetWriter writer,
      HelmAssetReader reader,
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
    String path = HelmHostedService.normalizePath(rawPath);
    HelmAssetKind kind = readableKind(path);
    if (kind == HelmAssetKind.INDEX) {
      return getIndex(runtime, headOnly);
    }
    if (kind != HelmAssetKind.PACKAGE && kind != HelmAssetKind.PROVENANCE) {
      throw new RepositoryExceptions.NotFoundException(path);
    }
    return getPackage(runtime, path, kind, headOnly);
  }

  /**
   * Reads the proxy index from its current database binding before applying normal proxy
   * freshness rules.
   *
   * <p>Group index generation uses this path so an older replica's committed index refresh cannot
   * be hidden by a stale node-local metadata snapshot when that writer's best-effort cache
   * eviction failed. The group generation fence then brackets bytes loaded from the same durable
   * asset binding it fingerprints.
   */
  RepositoryResponse getIndexForGroup(RepositoryRuntime runtime, boolean headOnly) {
    ensureProxy(runtime);
    return getIndex(runtime, headOnly, true);
  }

  private RepositoryResponse getIndex(RepositoryRuntime runtime, boolean headOnly) {
    return getIndex(runtime, headOnly, false);
  }

  private RepositoryResponse getIndex(
      RepositoryRuntime runtime, boolean headOnly, boolean loadDurableBinding) {
    Optional<CachedAssetMetadata> cached = lookupCached(
        runtime, HelmHostedService.INDEX_PATH, loadDurableBinding);
    Instant now = Instant.now();
    if (cached.isPresent() && isFresh(cached.get(), runtime.metadataMaxAgeMinutesOrDefault(), now)) {
      return authoritativeIndexResponse(
          reader.serveSnapshot(cached.get(), headOnly, HelmHostedService.INDEX_PATH),
          runtime.metadataMaxAgeMinutesOrDefault(),
          cached.get().lastUpdatedAt());
    }
    if (negativeCache.isNotFoundCached(runtime, HelmHostedService.INDEX_PATH)) {
      throw new RepositoryExceptions.NotFoundException(HelmHostedService.INDEX_PATH);
    }
    if (proxyStateDao.isBlocked(runtime.id(), now)) {
      if (cached.isPresent()) {
        return staleIndexResponse(
            reader.serveSnapshot(cached.get(), headOnly, HelmHostedService.INDEX_PATH));
      }
      throw new RepositoryExceptions.BadUpstreamException("Upstream temporarily blocked: " + runtime.proxyRemoteUrl());
    }
    return fetchAndCacheIndex(runtime, cached, headOnly, now);
  }

  private RepositoryResponse getPackage(
      RepositoryRuntime runtime, String path, HelmAssetKind kind, boolean headOnly) {
    if (kind == HelmAssetKind.PACKAGE) com.github.klboke.kkrepo.server.proxy.ProgressiveProxyService.enableRanges(runtime, path);
    Optional<CachedAssetMetadata> cached = lookupCached(runtime, path);
    Instant now = Instant.now();
    if (cached.isPresent() && isFresh(cached.get(), runtime.contentMaxAgeMinutesOrDefault(), now)) {
      return reader.serveSnapshot(cached.get(), headOnly, path);
    }
    if (negativeCache.isNotFoundCached(runtime, path)) {
      throw new RepositoryExceptions.NotFoundException(path);
    }
    if (proxyStateDao.isBlocked(runtime.id(), now)) {
      if (cached.isPresent()) return reader.serveSnapshot(cached.get(), headOnly, path);
      throw new RepositoryExceptions.BadUpstreamException("Upstream temporarily blocked: " + runtime.proxyRemoteUrl());
    }
    String remoteUrl = resolvePackageRemoteUrl(runtime, path, now);
    return fetchAndCachePackage(runtime, path, kind, remoteUrl, cached, headOnly, now);
  }

  private Optional<CachedAssetMetadata> lookupCached(RepositoryRuntime runtime, String path) {
    return lookupCached(runtime, path, false);
  }

  private Optional<CachedAssetMetadata> lookupCached(
      RepositoryRuntime runtime, String path, boolean loadDurableBinding) {
    Optional<CachedAssetMetadata> cached = loadCached(runtime, path, loadDurableBinding);
    if (cached.isEmpty()) return Optional.empty();
    CachedAssetMetadata snapshot = cached.orElseThrow();
    String expected = configurationFingerprint(runtime);
    String recorded = stringAttr(snapshot.attributes(), PROXY_CONFIGURATION_ATTRIBUTE);
    if (expected.equals(recorded)) return Optional.of(snapshot);
    if (recorded != null || !hasLegacyProxyCacheShape(snapshot, path)) {
      return Optional.empty();
    }

    // Assets written before the configuration fingerprint was introduced carry only remoteUrls
    // (index) or remoteUrl (content). V51 creates an upgrade fence only for repositories whose
    // durable row has never changed since creation; a pre-migration configuration change therefore
    // makes every unversioned row ineligible. The conditional update also requires the repository
    // snapshot to remain current and the asset's database-generated update timestamp to predate
    // migration activation, rejecting changes and old-replica writes without trusting JVM clocks.
    int bound = assetDao.bindLegacyHelmProxyCacheConfiguration(
        snapshot.assetId(), runtime.id(), PROXY_CONFIGURATION_ATTRIBUTE, expected);
    // Reload even after winning the bind: an older replica may have concurrently refreshed other
    // attributes before our key-level update, so the stale hot snapshot is never authoritative.
    if (bound > 0) {
      assetMetadataCache.evict(runtime.id(), path);
    } else {
      // The durable row did not change. Drop only this request's stale read-through snapshot;
      // advancing the repository watermark on every rejected legacy row would amplify outages.
      assetMetadataCache.evictEntry(runtime.id(), path);
    }
    return loadCached(runtime, path, loadDurableBinding).filter(reloaded -> expected.equals(
        stringAttr(reloaded.attributes(), PROXY_CONFIGURATION_ATTRIBUTE)));
  }

  private Optional<CachedAssetMetadata> loadCached(RepositoryRuntime runtime, String path) {
    return loadCached(runtime, path, false);
  }

  private Optional<CachedAssetMetadata> loadCached(
      RepositoryRuntime runtime, String path, boolean loadDurableBinding) {
    if (loadDurableBinding) {
      return AssetMetadataCache.Loaded.from(
              assetDao.findAssetByPath(runtime.id(), path), assetDao)
          .map(loaded -> CachedAssetMetadata.of(loaded.asset(), loaded.blob()));
    }
    return assetMetadataCache.find(
        runtime.id(), path,
        () -> AssetMetadataCache.Loaded.from(assetDao.findAssetByPath(runtime.id(), path), assetDao));
  }

  private static boolean hasLegacyProxyCacheShape(
      CachedAssetMetadata snapshot, String path) {
    Map<String, Object> attributes = snapshot.attributes();
    if (attributes == null) return false;
    String remoteUrl = stringAttr(attributes, "remoteUrl");
    return HelmHostedService.INDEX_PATH.equals(path)
        ? attributes.get("remoteUrls") instanceof Map<?, ?>
        : remoteUrl != null && !remoteUrl.isBlank();
  }

  private RepositoryResponse fetchAndCacheIndex(
      RepositoryRuntime runtime, Optional<CachedAssetMetadata> cached, boolean headOnly, Instant now) {
    String etag = null;
    Instant lastModified = null;
    if (cached.isPresent() && cached.get().blob() != null) {
      Map<String, Object> attrs = cached.get().blob().attributes();
      etag = stringAttr(attrs, "remoteEtag");
      lastModified = instantAttr(attrs, "remoteLastModified");
    }
    HttpRemoteFetcher.Request req = new HttpRemoteFetcher.Request(
        buildRemoteUrl(runtime.proxyRemoteUrl(), HelmHostedService.INDEX_PATH),
        etag,
        lastModified,
        null,
        false)
        .withTimeoutProfile(HttpRemoteFetcher.TimeoutProfile.METADATA)
        .withRepositoryForContent(runtime);
    String negativeToken = negativeCache.captureToken(runtime);
    try {
      return fetcher.fetchWithBodyRetry(req, HelmHostedService.INDEX_PATH, result -> {
        int status = result.status();
        if (status == 304 && cached.isPresent()) {
          assetDao.touchAssetLastUpdated(cached.get().assetId(), now);
          assetMetadataCache.touchVerified(runtime.id(), HelmHostedService.INDEX_PATH, now);
          proxyStateDao.recordSuccess(runtime.id(), now);
          negativeCache.invalidate(runtime, HelmHostedService.INDEX_PATH);
          return authoritativeIndexResponse(
              reader.serveSnapshot(cached.get(), headOnly, HelmHostedService.INDEX_PATH),
              runtime.metadataMaxAgeMinutesOrDefault(),
              now);
        }
        if (status >= 200 && status < 300) {
          negativeCache.invalidate(runtime, HelmHostedService.INDEX_PATH);
          long blobStoreId = requireBlobStore(runtime);
          BlobStorage storage = blobStorageRegistry.forBlobStoreId(blobStoreId);
          RepositoryResponse response;
          try {
            HelmAssetWriter.Stored stored = cacheIndex(
                runtime, storage, blobStoreId, result, !headOnly);
            response = responseFromStored(stored, headOnly);
          } catch (IllegalArgumentException | UpstreamBodyReadException e) {
            throw e;
          } catch (RuntimeException e) {
            return handleIndexLocalCacheFailure(
                cached,
                headOnly,
                "Failed caching upstream Helm index: " + e.getMessage());
          }
          proxyStateDao.recordSuccess(runtime.id(), now);
          return authoritativeIndexResponse(
              response,
              runtime.metadataMaxAgeMinutesOrDefault(),
              now);
        }
        if (status == 404 || status == 410) {
          proxyStateDao.recordSuccess(runtime.id(), now);
          if (cached.isPresent()) {
            return staleIndexResponse(
                reader.serveSnapshot(cached.get(), headOnly, HelmHostedService.INDEX_PATH));
          }
          if (status == 404) negativeCache.rememberNotFound(runtime, HelmHostedService.INDEX_PATH, negativeToken);
          throw new RepositoryExceptions.NotFoundException(HelmHostedService.INDEX_PATH);
        }
        return handleIndexUpstreamFailure(runtime, cached, headOnly,
            "Upstream returned " + status, now);
      });
    } catch (IllegalArgumentException e) {
      return handleIndexUpstreamFailure(runtime, cached, headOnly,
          "Invalid upstream Helm index: " + e.getMessage(), now);
    } catch (Blocked blocked) {
      String path = HelmHostedService.INDEX_PATH;
      return staleIndexResponse(reader.serveSnapshot(
          cached.orElseThrow(() -> new RepositoryExceptions.NotFoundException(path)), headOnly, path));
    } catch (IOException e) {
      return handleIndexUpstreamFailure(runtime, cached, headOnly,
          "Upstream IO error: " + e.getMessage(), now);
    }
  }

  private HelmAssetWriter.Stored cacheIndex(
      RepositoryRuntime runtime,
      BlobStorage storage,
      long blobStoreId,
      HttpRemoteFetcher.Result result,
      boolean keepResponseFile)
      throws IOException {
    byte[] upstream = UpstreamBodyReadException.readAllBytes(result.body());
    HelmIndex.RewriteResult rewritten = HelmIndex.rewriteProxyIndex(upstream, runtime.proxyRemoteUrl());
    Map<String, Object> attrs = new LinkedHashMap<>();
    attrs.put("remoteUrls", rewritten.remoteUrlsByLocalPath());
    attrs.put(PROXY_CONFIGURATION_ATTRIBUTE, configurationFingerprint(runtime));
    return writer.writeBytes(
        runtime,
        storage,
        blobStoreId,
        HelmHostedService.INDEX_PATH,
        rewritten.body(),
        HelmIndex.CONTENT_TYPE,
        HelmAssetKind.INDEX,
        null,
        attrs,
        remoteAttrs(result),
        "proxy",
        ProxyRequestAudit.currentClientIp(),
        keepResponseFile);
  }

  private RepositoryResponse fetchAndCachePackage(
      RepositoryRuntime runtime,
      String path,
      HelmAssetKind kind,
      String remoteUrl,
      Optional<CachedAssetMetadata> cached,
      boolean headOnly,
      Instant now) {
    String etag = null;
    Instant lastModified = null;
    if (cached.isPresent() && cached.get().blob() != null) {
      Map<String, Object> attrs = cached.get().blob().attributes();
      etag = stringAttr(attrs, "remoteEtag");
      lastModified = instantAttr(attrs, "remoteLastModified");
    }
    HttpRemoteFetcher.Request req = new HttpRemoteFetcher.Request(
        remoteUrl, etag, lastModified, null, false)
        .withTimeoutProfile(HttpRemoteFetcher.TimeoutProfile.CONTENT)
        .withRepositoryForContent(runtime);
    String negativeToken = negativeCache.captureToken(runtime);
    try {
      return com.github.klboke.kkrepo.server.proxy.ProgressiveProxyService.fetchArtifact(
          streaming, fetcher, req, path, runtime,
          !headOnly && cached.isEmpty() && kind == HelmAssetKind.PACKAGE,
          null, writer::validateProgressiveChart, result -> {
        int status = result.status();
        if (status == 304 && cached.isPresent()) {
          assetDao.touchAssetLastUpdated(cached.get().assetId(), now);
          assetMetadataCache.touchVerified(runtime.id(), path, now);
          proxyStateDao.recordSuccess(runtime.id(), now);
          negativeCache.invalidate(runtime, path);
          return reader.serveSnapshot(cached.get(), headOnly, path);
        }
        if (status >= 200 && status < 300) {
          negativeCache.invalidate(runtime, path);
          Map<String, Object> attrs = new LinkedHashMap<>();
          attrs.put("remoteUrl", remoteUrl);
          attrs.put(PROXY_CONFIGURATION_ATTRIBUTE, configurationFingerprint(runtime));
          long blobStoreId = requireBlobStore(runtime);
          BlobStorage storage = blobStorageRegistry.forBlobStoreId(blobStoreId);
          RepositoryResponse response;
          try {
            HelmAssetWriter.Stored stored = writer.write(
                runtime,
                storage,
                blobStoreId,
                path,
                result.body(),
                result.contentType(),
                kind,
                null,
                attrs,
                remoteAttrs(result),
                "proxy",
                ProxyRequestAudit.currentClientIp(),
                !headOnly);
            response = responseFromStored(stored, headOnly);
          } catch (IllegalArgumentException | UpstreamBodyReadException e) {
            throw e;
          } catch (RuntimeException e) {
            return handleLocalCacheFailure(
                path,
                cached,
                headOnly,
                "Failed caching upstream Helm content: " + e.getMessage());
          }
          proxyStateDao.recordSuccess(runtime.id(), now);
          return response;
        }
        if (status == 404 || status == 410) {
          proxyStateDao.recordSuccess(runtime.id(), now);
          if (cached.isPresent()) {
            return reader.serveSnapshot(cached.get(), headOnly, path);
          }
          if (status == 404) negativeCache.rememberNotFound(runtime, path, negativeToken);
          throw new RepositoryExceptions.NotFoundException(path);
        }
        return handleUpstreamFailure(runtime, path, cached, headOnly,
            "Upstream returned " + status, now);
      });
    } catch (IllegalArgumentException e) {
      return handleUpstreamFailure(runtime, path, cached, headOnly,
          "Invalid upstream Helm chart: " + e.getMessage(), now);
    } catch (Blocked blocked) {
      return reader.serveSnapshot(cached.orElseThrow(() -> new RepositoryExceptions.NotFoundException(path)),
          headOnly, path);
    } catch (IOException e) {
      return handleUpstreamFailure(runtime, path, cached, headOnly,
          "Upstream IO error: " + e.getMessage(), now);
    }
  }

  private String resolvePackageRemoteUrl(RepositoryRuntime runtime, String path, Instant now) {
    CachedAssetMetadata index = ensureIndexCached(runtime, now);
    String fromIndex = remoteUrlFromIndexAttributes(index, path);
    if (fromIndex != null && !fromIndex.isBlank()) {
      return fromIndex;
    }
    return buildRemoteUrl(runtime.proxyRemoteUrl(), path);
  }

  private RepositoryResponse responseFromStored(HelmAssetWriter.Stored stored, boolean headOnly) {
    try {
      reader.beforeRead(
          stored.asset().id(), stored.blob().id(), stored.asset().repositoryId());
      if (headOnly) {
        stored.discardBody();
        return RepositoryResponse.noBody(200, stored.blob().size(), stored.asset().contentType(),
            stored.blob().sha1(), stored.asset().lastUpdatedAt())
            .withInternalAttribute(HelmAssetReader.SHA256_ATTRIBUTE, stored.blob().sha256());
      }
      return RepositoryResponse.ok(stored.openBody(), stored.blob().size(), stored.asset().contentType(),
          stored.blob().sha1(), stored.asset().lastUpdatedAt())
          .withInternalAttribute(HelmAssetReader.SHA256_ATTRIBUTE, stored.blob().sha256());
    } catch (RuntimeException e) {
      stored.discardBody();
      throw e;
    }
  }

  private CachedAssetMetadata ensureIndexCached(RepositoryRuntime runtime, Instant now) {
    Optional<CachedAssetMetadata> cached = lookupCached(runtime, HelmHostedService.INDEX_PATH);
    if (cached.isPresent() && isFresh(cached.get(), runtime.metadataMaxAgeMinutesOrDefault(), now)) {
      return cached.get();
    }
    if (proxyStateDao.isBlocked(runtime.id(), now)) {
      return cached.orElseThrow(() -> new RepositoryExceptions.BadUpstreamException(
          "Upstream temporarily blocked: " + runtime.proxyRemoteUrl()));
    }
    fetchAndCacheIndex(runtime, cached, true, now);
    return lookupCached(runtime, HelmHostedService.INDEX_PATH)
        .orElseThrow(() -> new RepositoryExceptions.NotFoundException(HelmHostedService.INDEX_PATH));
  }

  private static HelmAssetKind readableKind(String path) {
    try {
      return HelmAssetKind.fromPath(path);
    } catch (IllegalArgumentException e) {
      throw new RepositoryExceptions.NotFoundException(path);
    }
  }

  @SuppressWarnings("unchecked")
  private String remoteUrlFromIndexAttributes(CachedAssetMetadata index, String path) {
    Object raw = index.attributes() == null ? null : index.attributes().get("remoteUrls");
    if (!(raw instanceof Map<?, ?> map)) {
      return null;
    }
    String exact = mappedRemoteUrl(map, path);
    if (exact != null) return exact;
    if (path.toLowerCase(java.util.Locale.ROOT).endsWith(".tgz.prov")) {
      String chartRemote = mappedRemoteUrl(map, path.substring(0, path.length() - 5));
      if (chartRemote != null) return HelmIndex.provenanceUrlForChart(chartRemote);
    }
    return null;
  }

  private static String mappedRemoteUrl(Map<?, ?> remoteUrls, String path) {
    Object exact = remoteUrls.get(path);
    if (exact != null) return exact.toString();
    Object byFile = remoteUrls.get(fileName(path));
    return byFile == null ? null : byFile.toString();
  }

  private RepositoryResponse handleUpstreamFailure(RepositoryRuntime runtime, String path,
      Optional<CachedAssetMetadata> cached, boolean headOnly, String error, Instant now) {
    int failCount = proxyStateDao.loadState(runtime.id())
        .map(ProxyStateDao.ProxyRemoteState::failCount).orElse(0);
    long block = runtime.autoBlockOrDefault()
        ? BACKOFF_SECONDS[Math.min(failCount, BACKOFF_SECONDS.length - 1)]
        : 0;
    proxyStateDao.recordFailure(runtime.id(), block, error, now);
    if (cached.isPresent()) return reader.serveSnapshot(cached.get(), headOnly, path);
    throw new RepositoryExceptions.BadUpstreamException(error);
  }

  private RepositoryResponse handleIndexUpstreamFailure(
      RepositoryRuntime runtime,
      Optional<CachedAssetMetadata> cached,
      boolean headOnly,
      String error,
      Instant now) {
    return staleIndexResponse(handleUpstreamFailure(
        runtime, HelmHostedService.INDEX_PATH, cached, headOnly, error, now));
  }

  private RepositoryResponse handleLocalCacheFailure(
      String path,
      Optional<CachedAssetMetadata> cached,
      boolean headOnly,
      String error) {
    if (cached.isPresent()) {
      return reader.serveSnapshot(cached.get(), headOnly, path);
    }
    throw new RepositoryExceptions.BadUpstreamException(error);
  }

  private RepositoryResponse handleIndexLocalCacheFailure(
      Optional<CachedAssetMetadata> cached, boolean headOnly, String error) {
    return staleIndexResponse(handleLocalCacheFailure(
        HelmHostedService.INDEX_PATH, cached, headOnly, error));
  }

  private static RepositoryResponse staleIndexResponse(RepositoryResponse response) {
    return response
        .withInternalAttribute(INDEX_AUTHORITATIVE_ATTRIBUTE, false)
        .withInternalAttribute(INDEX_FRESH_UNTIL_ATTRIBUTE, null);
  }

  private static RepositoryResponse authoritativeIndexResponse(
      RepositoryResponse response, int ttlMinutes, Instant verifiedAt) {
    if (ttlMinutes < 0 || verifiedAt == null) return response;
    return response.withInternalAttribute(
        INDEX_FRESH_UNTIL_ATTRIBUTE,
        verifiedAt.plusSeconds(ttlMinutes * 60L));
  }

  private boolean isFresh(CachedAssetMetadata snapshot, int ttlMinutes, Instant now) {
    if (snapshot.lastUpdatedAt() == null) return false;
    if (ttlMinutes < 0) return true;
    return snapshot.lastUpdatedAt().plusSeconds(ttlMinutes * 60L).isAfter(now);
  }

  private Map<String, String> remoteAttrs(HttpRemoteFetcher.Result result) {
    Map<String, String> attrs = new HashMap<>();
    if (result.etag() != null) attrs.put("remoteEtag", result.etag());
    if (result.lastModified() != null) attrs.put("remoteLastModified", result.lastModified().toString());
    return attrs;
  }

  private void ensureProxy(RepositoryRuntime runtime) {
    if (!runtime.isProxy()) {
      throw new RepositoryExceptions.MethodNotAllowed("Operation is only valid on proxy Helm repositories");
    }
  }

  private long requireBlobStore(RepositoryRuntime runtime) {
    Long id = runtime.blobStoreId();
    if (id == null) {
      throw new IllegalStateException("Helm proxy " + runtime.name() + " has no blob store assigned");
    }
    return id;
  }

  private static String buildRemoteUrl(String base, String path) {
    return RemoteUrlBuilder.repositoryPathString(base, path);
  }

  private static String fileName(String path) {
    int slash = path.lastIndexOf('/');
    return slash < 0 ? path : path.substring(slash + 1);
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

  static String configurationFingerprint(RepositoryRuntime runtime) {
    StringBuilder material = new StringBuilder();
    appendFingerprintField(material, runtime.proxyRemoteUrl());
    appendFingerprintField(material, runtime.proxyRemoteUsername());
    appendFingerprintField(material, runtime.proxyRemotePassword());
    appendFingerprintField(material, runtime.proxyRemoteBearerToken());
    appendFingerprintField(
        material, runtime.outboundProxy() == null ? null : runtime.outboundProxy().cacheKey());
    runtime.allowedRedirectHosts().stream().sorted()
        .forEach(host -> appendFingerprintField(material, host));
    try {
      byte[] digest = MessageDigest.getInstance("SHA-256")
          .digest(material.toString().getBytes(StandardCharsets.UTF_8));
      return java.util.HexFormat.of().formatHex(digest);
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 is required by the JRE", e);
    }
  }

  private static void appendFingerprintField(StringBuilder material, String value) {
    String normalized = value == null ? "" : value;
    material.append(normalized.length()).append(':').append(normalized).append(';');
  }
}
