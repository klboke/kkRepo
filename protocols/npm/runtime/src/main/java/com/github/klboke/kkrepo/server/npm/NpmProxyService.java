package com.github.klboke.kkrepo.server.npm;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.klboke.kkrepo.core.BlobStorage;
import com.github.klboke.kkrepo.persistence.jdbc.api.AssetDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.NpmReleaseIndexDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.PersistenceHashes;
import com.github.klboke.kkrepo.persistence.jdbc.api.ProxyStateDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.AssetRecord;
import com.github.klboke.kkrepo.protocol.npm.NpmMinimumReleaseAge;
import com.github.klboke.kkrepo.protocol.npm.NpmMetadata;
import com.github.klboke.kkrepo.protocol.npm.NpmPackageId;
import com.github.klboke.kkrepo.protocol.npm.NpmPath;
import com.github.klboke.kkrepo.server.cache.AssetMetadataCache;
import com.github.klboke.kkrepo.server.cache.CachedAssetMetadata;
import com.github.klboke.kkrepo.server.cache.NexusCacheType;
import com.github.klboke.kkrepo.server.cache.NexusLikeCacheController;
import com.github.klboke.kkrepo.server.cache.NexusLikeCacheInfo;
import com.github.klboke.kkrepo.server.proxy.PackageIntegrity;
import com.github.klboke.kkrepo.server.runtime.BlobStorageRegistry;
import com.github.klboke.kkrepo.server.runtime.proxy.HttpRemoteFetcher;
import com.github.klboke.kkrepo.server.runtime.RepositoryResponse;
import com.github.klboke.kkrepo.server.runtime.proxy.ProxyNegativeCache;
import com.github.klboke.kkrepo.server.runtime.proxy.RemoteUrlBuilder;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import com.github.klboke.kkrepo.server.runtime.proxy.UpstreamBodyReadException;
import com.github.klboke.kkrepo.server.runtime.proxy.RepositoryOutboundBlock.Blocked;
import com.github.klboke.kkrepo.server.proxy.ProxyRequestAudit;
import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Supplier;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

@Service
public class NpmProxyService {
  @org.springframework.beans.factory.annotation.Autowired
  private com.github.klboke.kkrepo.server.proxy.ProgressiveProxyService streaming;

  private static final long[] BACKOFF_SECONDS = {30, 60, 120, 300, 600, 1800};
  private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};
  private static final String FULL_METADATA_ATTRIBUTE = "npmFullMetadata";
  private static final String COMPLETE_PUBLISH_TIMES_ATTRIBUTE = "npmCompletePublishTimes";
  static final String POLICY_VALID_UNTIL_CONTEXT = "npm.minimumReleaseAgeValidUntil";

  private final AssetDao assetDao;
  private final BlobStorageRegistry blobStorageRegistry;
  private final NpmAssetWriter writer;
  private final ProxyStateDao proxyStateDao;
  private final HttpRemoteFetcher fetcher;
  private final NpmHostedService hosted;
  private final ObjectMapper mapper;
  private final ProxyNegativeCache negativeCache;
  private final AssetMetadataCache assetMetadataCache;
  private final NexusLikeCacheController cacheController;
  private final NpmReleaseAgeCache releaseAgeCache;
  private final NpmReleaseIndexDao releaseIndexDao;
  private final Clock clock;

  @Autowired
  public NpmProxyService(
      AssetDao assetDao,
      BlobStorageRegistry blobStorageRegistry,
      NpmAssetWriter writer,
      ProxyStateDao proxyStateDao,
      HttpRemoteFetcher fetcher,
      NpmHostedService hosted,
      ObjectMapper mapper,
      ProxyNegativeCache negativeCache,
      AssetMetadataCache assetMetadataCache,
      NexusLikeCacheController cacheController,
      NpmReleaseAgeCache releaseAgeCache,
      NpmReleaseIndexDao releaseIndexDao) {
    this(assetDao, blobStorageRegistry, writer, proxyStateDao, fetcher, hosted, mapper,
        negativeCache, assetMetadataCache, cacheController, releaseAgeCache, releaseIndexDao,
        Clock.systemUTC());
  }

  /** Compatibility constructor for focused tests and subclasses that never enable the policy. */
  NpmProxyService(
      AssetDao assetDao,
      BlobStorageRegistry blobStorageRegistry,
      NpmAssetWriter writer,
      ProxyStateDao proxyStateDao,
      HttpRemoteFetcher fetcher,
      NpmHostedService hosted,
      ObjectMapper mapper,
      ProxyNegativeCache negativeCache,
      AssetMetadataCache assetMetadataCache,
      NexusLikeCacheController cacheController) {
    this(assetDao, blobStorageRegistry, writer, proxyStateDao, fetcher, hosted, mapper,
        negativeCache, assetMetadataCache, cacheController,
        new NpmReleaseAgeCache(10000, 16L * 1024 * 1024, 30), null,
        Clock.systemUTC());
  }

  NpmProxyService(
      AssetDao assetDao,
      BlobStorageRegistry blobStorageRegistry,
      NpmAssetWriter writer,
      ProxyStateDao proxyStateDao,
      HttpRemoteFetcher fetcher,
      NpmHostedService hosted,
      ObjectMapper mapper,
      ProxyNegativeCache negativeCache,
      AssetMetadataCache assetMetadataCache,
      NexusLikeCacheController cacheController,
      Clock clock) {
    this(assetDao, blobStorageRegistry, writer, proxyStateDao, fetcher, hosted, mapper,
        negativeCache, assetMetadataCache, cacheController,
        new NpmReleaseAgeCache(10000, 16L * 1024 * 1024, 30), null, clock);
  }

  NpmProxyService(
      AssetDao assetDao,
      BlobStorageRegistry blobStorageRegistry,
      NpmAssetWriter writer,
      ProxyStateDao proxyStateDao,
      HttpRemoteFetcher fetcher,
      NpmHostedService hosted,
      ObjectMapper mapper,
      ProxyNegativeCache negativeCache,
      AssetMetadataCache assetMetadataCache,
      NexusLikeCacheController cacheController,
      NpmReleaseAgeCache releaseAgeCache,
      Clock clock) {
    this(assetDao, blobStorageRegistry, writer, proxyStateDao, fetcher, hosted, mapper,
        negativeCache, assetMetadataCache, cacheController, releaseAgeCache, null, clock);
  }

  NpmProxyService(
      AssetDao assetDao,
      BlobStorageRegistry blobStorageRegistry,
      NpmAssetWriter writer,
      ProxyStateDao proxyStateDao,
      HttpRemoteFetcher fetcher,
      NpmHostedService hosted,
      ObjectMapper mapper,
      ProxyNegativeCache negativeCache,
      AssetMetadataCache assetMetadataCache,
      NexusLikeCacheController cacheController,
      NpmReleaseAgeCache releaseAgeCache,
      NpmReleaseIndexDao releaseIndexDao,
      Clock clock) {
    this.assetDao = assetDao;
    this.blobStorageRegistry = blobStorageRegistry;
    this.writer = writer;
    this.proxyStateDao = proxyStateDao;
    this.fetcher = fetcher;
    this.hosted = hosted;
    this.mapper = mapper;
    this.negativeCache = negativeCache;
    this.assetMetadataCache = assetMetadataCache;
    this.cacheController = cacheController;
    this.releaseAgeCache = releaseAgeCache == null
        ? new NpmReleaseAgeCache(10000, 16L * 1024 * 1024, 30)
        : releaseAgeCache;
    this.releaseIndexDao = releaseIndexDao;
    this.clock = clock == null ? Clock.systemUTC() : clock;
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
    if (!runtime.isProxy()) {
      throw new IllegalStateException("NpmProxyService.get called on non-proxy " + runtime.name());
    }
    return switch (path.kind()) {
      case PACKAGE_ROOT, PACKAGE_VERSION -> getPackage(runtime, path.packageId(), repositoryBaseUrl, headOnly, variant);
      // Revision suffixes belong to hosted DELETE routes; in proxy GET/HEAD they are URL data.
      case TARBALL -> getTarball(runtime, path.packageId(), path.readTarballName(), path.rawPath(), headOnly);
      case DIST_TAGS -> getDistTags(runtime, path.packageId(), headOnly);
      default -> throw new NpmExceptions.NpmNotFoundException(path.rawPath());
    };
  }

  public Map<String, Object> search(RepositoryRuntime runtime, String keyword, int limit) {
    if (!runtime.isProxy()) {
      throw new IllegalStateException("NpmProxyService.search called on non-proxy " + runtime.name());
    }
    String text = keyword == null ? "" : keyword;
    String url = RemoteUrlBuilder.repositoryPathWithQueryString(
        runtime.proxyRemoteUrl(),
        "-/v1/search",
        "text=" + URLEncoder.encode(text, StandardCharsets.UTF_8)
            + "&size=" + Math.max(1, limit));
    Instant now = clock.instant();
    HttpRemoteFetcher.Request req = new HttpRemoteFetcher.Request(
        url, null, null, null, false)
        .withTimeoutProfile(HttpRemoteFetcher.TimeoutProfile.SEARCH)
        .withRepositoryForContent(runtime);
    try {
      return fetcher.fetchWithBodyRetry(req, "-/v1/search", result -> {
        int status = result.status();
        if (status >= 200 && status < 300) {
          proxyStateDao.recordSuccess(runtime.id(), now);
          return mapper.readValue(UpstreamBodyReadException.readAllBytes(result.body()), MAP_TYPE);
        }
        // A denied search query says nothing about package downloads. Keep the existing client error.
        if (status == 403) {
          throw new NpmExceptions.BadUpstreamException("Upstream search returned 403");
        }
        handleFailure(runtime, Optional.empty(), "Upstream search returned " + status, now);
        return Map.of("objects", List.of(), "total", 0, "time", "0ms");
      });
    } catch (Blocked blocked) {
      return Map.of("objects", List.of(), "total", 0, "time", "0ms");
    } catch (IOException e) {
      handleFailure(runtime, Optional.empty(), "Upstream search IO error: " + e.getMessage(), now);
      return Map.of("objects", List.of(), "total", 0, "time", "0ms");
    }
  }

  public RepositoryResponse getPackage(
      RepositoryRuntime runtime,
      NpmPackageId packageId,
      String repositoryBaseUrl,
      boolean headOnly) {
    return getPackage(runtime, packageId, repositoryBaseUrl, headOnly, NpmPackumentVariant.FULL);
  }

  public RepositoryResponse getPackage(
      RepositoryRuntime runtime,
      NpmPackageId packageId,
      String repositoryBaseUrl,
      boolean headOnly,
      NpmPackumentVariant variant) {
    if (runtime.minimumReleaseAgeEnabled()) {
      PolicyPackage resolved = resolvePolicyPackage(runtime, packageId, clock.instant());
      return policyPackageResponse(runtime, packageId, repositoryBaseUrl, resolved, headOnly, variant);
    }
    String path = packageId.id();
    Optional<CachedAssetMetadata> cached = lookupCached(runtime, path);
    Instant now = clock.instant();
    if (cached.isPresent()
        && isFresh(runtime, cached.get(), runtime.metadataMaxAgeMinutesOrDefault(), now, NexusCacheType.METADATA)) {
      return hosted.getPackage(runtime, packageId, repositoryBaseUrl, headOnly, variant);
    }
    boolean miss = negativeCache.isNotFoundCached(runtime, path);
    if (miss && cached.isEmpty()) {
      throw new NpmExceptions.NpmNotFoundException("Package '" + packageId.id() + "' not found");
    }
    if (miss || proxyStateDao.isBlocked(runtime.id(), now)) {
      if (cached.isPresent()) return hosted.getPackage(runtime, packageId, repositoryBaseUrl, headOnly, variant);
      throw new NpmExceptions.BadUpstreamException("Upstream temporarily blocked: " + runtime.proxyRemoteUrl());
    }
    PackageFetch fetched = fetchAndCachePackage(runtime, packageId, repositoryBaseUrl, cached, headOnly, variant, now);
    return fetched.response() == null
        ? hosted.getPackage(runtime, packageId, repositoryBaseUrl, headOnly, variant) : fetched.response();
  }

  public RepositoryResponse getDistTags(RepositoryRuntime runtime, NpmPackageId packageId, boolean headOnly) {
    if (runtime.minimumReleaseAgeEnabled()) {
      PolicyPackage resolved = resolvePolicyPackage(runtime, packageId, clock.instant());
      byte[] bytes = releaseAgeCache.response(
          resolved.metadata(),
          runtime.minimumReleaseAgeMinutesOrDefault(),
          resolved.analysis(),
          resolved.evaluatedAt(),
          "dist-tags",
          "",
          () -> NpmResponseSupport.write(
              mapper,
              resolved.analysis().filteredDistTags(
                  resolved.root().get(), resolved.evaluatedAt())));
      return RepositoryResponse.bytes(
          200, bytes, NpmResponseSupport.JSON, null, resolved.lastModified(), headOnly);
    }
    getPackage(runtime, packageId, runtime.name(), true);
    return hosted.getDistTags(runtime, packageId, headOnly);
  }

  public RepositoryResponse getTarball(
      RepositoryRuntime runtime,
      NpmPackageId packageId,
      String tarballName,
      boolean headOnly) {
    return getTarball(runtime, packageId, tarballName, packageId.tarballPath(tarballName), headOnly);
  }

  private RepositoryResponse getTarball(
      RepositoryRuntime runtime,
      NpmPackageId packageId,
      String tarballName,
      String rawPath,
      boolean headOnly) {
    if (runtime.minimumReleaseAgeEnabled()) {
      enforceTarballReleaseAge(runtime, packageId, tarballName, clock.instant());
    }
    String path = packageId.tarballPath(tarballName);
    com.github.klboke.kkrepo.server.proxy.ProgressiveProxyService.enableRanges(runtime, path);
    Optional<CachedAssetMetadata> cached = lookupCached(runtime, path);
    Instant now = clock.instant();
    if (cached.isPresent()
        && isFresh(runtime, cached.get(), runtime.contentMaxAgeMinutesOrDefault(), now, NexusCacheType.CONTENT)) {
      return hosted.getTarball(runtime, packageId, tarballName, headOnly);
    }
    boolean miss = negativeCache.isNotFoundCached(runtime, path);
    if (miss && cached.isEmpty()) {
      throw new NpmExceptions.NpmNotFoundException(
          "Tarball '" + tarballName + "' in package '" + packageId.id() + "' not found");
    }
    if (miss || proxyStateDao.isBlocked(runtime.id(), now)) {
      if (cached.isPresent()) return hosted.getTarball(runtime, packageId, tarballName, headOnly);
      throw new NpmExceptions.BadUpstreamException("Upstream temporarily blocked: " + runtime.proxyRemoteUrl());
    }
    RepositoryResponse response = fetchAndCacheTarball(runtime, packageId, tarballName, rawPath, cached, headOnly, now);
    if (response != null) return response;
    return hosted.getTarball(runtime, packageId, tarballName, headOnly);
  }

  private PolicyPackage resolvePolicyPackage(
      RepositoryRuntime runtime,
      NpmPackageId packageId,
      Instant now) {
    String path = packageId.id();
    Optional<CachedAssetMetadata> cached = lookupCached(runtime, path);
    int minimumAge = runtime.minimumReleaseAgeMinutesOrDefault();
    Instant lastVerifiedAt = cached.map(CachedAssetMetadata::lastUpdatedAt).orElse(null);
    Instant cachedEvaluationTime = safeEvaluationTime(lastVerifiedAt, now);

    PolicyPackage cachedPolicy = null;
    if (cached.isPresent()
        && isFresh(runtime, cached.get(), runtime.metadataMaxAgeMinutesOrDefault(), now,
            NexusCacheType.METADATA)) {
      cachedPolicy = cachedPolicy(cached.get(), minimumAge, cachedEvaluationTime);
      boolean verifiedFull = isFullMetadataVerified(cached.get())
          || cachedPolicy.analysis().hasCompletePublishTimes();
      if (verifiedFull
          && !cachedPolicy.analysis().crossedMaturityBoundary(lastVerifiedAt, now)) {
        return cachedPolicy;
      }
    }

    boolean miss = negativeCache.isNotFoundCached(runtime, path);
    if (miss && cached.isEmpty()) {
      throw new NpmExceptions.NpmNotFoundException("Package '" + packageId.id() + "' not found");
    }
    if (miss || proxyStateDao.isBlocked(runtime.id(), now)) {
      if (cached.isPresent()) {
        return cachedPolicy == null
            ? cachedPolicy(cached.get(), minimumAge, cachedEvaluationTime)
            : cachedPolicy;
      }
      throw new NpmExceptions.BadUpstreamException(
          "Upstream temporarily blocked: " + runtime.proxyRemoteUrl());
    }
    return fetchPolicyPackage(runtime, packageId, cached, cachedPolicy, now);
  }

  private PolicyPackage fetchPolicyPackage(
      RepositoryRuntime runtime,
      NpmPackageId packageId,
      Optional<CachedAssetMetadata> cached,
      PolicyPackage alreadyLoadedPolicy,
      Instant now) {
    String url = buildRemoteUrl(runtime.proxyRemoteUrl(), remotePackagePath(packageId));
    boolean requestFullMetadata = cached.isEmpty()
        || !(isFullMetadataVerified(cached.get())
            || (alreadyLoadedPolicy != null
                && alreadyLoadedPolicy.analysis().hasCompletePublishTimes()));
    Conditional conditional = requestFullMetadata
        ? new Conditional(null, null)
        : conditional(cached);
    HttpRemoteFetcher.Request req = new HttpRemoteFetcher.Request(
        url, conditional.etag(), conditional.lastModified(), null, false)
        .withTimeoutProfile(HttpRemoteFetcher.TimeoutProfile.METADATA)
        .withAccept("application/json")
        .withRepositoryForContent(runtime);
    Instant priorVerification = cached.map(CachedAssetMetadata::lastUpdatedAt).orElse(null);
    Instant priorEvaluationTime = safeEvaluationTime(priorVerification, now);
    int minimumAge = runtime.minimumReleaseAgeMinutesOrDefault();
    String negativeToken = negativeCache.captureToken(runtime);
    try {
      return fetcher.fetchWithBodyRetry(req, packageId.id(), result -> {
        int status = result.status();
        if (status == 304 && cached.isPresent()) {
          Map<String, Object> attributes = refreshedAttributes(
              runtime, cached.get(), NexusCacheType.METADATA, now);
          if (attributes == null) {
            assetDao.touchAssetLastUpdated(cached.get().assetId(), now);
          } else {
            assetDao.touchAssetLastUpdatedAndAttributes(cached.get().assetId(), now, attributes);
          }
          assetMetadataCache.touchVerified(runtime.id(), packageId.id(), now, attributes);
          proxyStateDao.recordSuccess(runtime.id(), now);
          negativeCache.invalidate(runtime, packageId.id());
          PolicyPackage policy = alreadyLoadedPolicy == null
              ? cachedPolicy(cached.get(), minimumAge, priorEvaluationTime)
              : alreadyLoadedPolicy;
          CachedAssetMetadata refreshed = attributes == null
              ? cached.get().withLastUpdatedAt(now)
              : cached.get().withLastUpdatedAtAndAttributes(now, attributes);
          return new PolicyPackage(
              refreshed, policy.root(), policy.analysis(), now, now, true);
        }
        if (status >= 200 && status < 300) {
          negativeCache.invalidate(runtime, packageId.id());
          CachedPackage stored = persistPackage(runtime, packageId, result, now, minimumAge);
          return new PolicyPackage(
              stored.metadata(),
              PackageRootHolder.loaded(stored.packageRoot()),
              stored.analysis(),
              stored.lastModified(),
              now, true);
        }
        if (pathMiss(runtime, packageId.id(), result, negativeToken, cached.isPresent(), now)) {
          if (cached.isPresent()) {
            return alreadyLoadedPolicy == null
                ? cachedPolicy(cached.get(), minimumAge, priorEvaluationTime)
                : alreadyLoadedPolicy;
          }
          throw new NpmExceptions.NpmNotFoundException(
              "Package '" + packageId.id() + "' not found");
        }
        handleFailure(runtime, cached, "Upstream returned " + status, now);
        if (cached.isPresent()) {
          return alreadyLoadedPolicy == null
              ? cachedPolicy(cached.get(), minimumAge, priorEvaluationTime)
              : alreadyLoadedPolicy;
        }
        throw new NpmExceptions.BadUpstreamException("Upstream returned " + status);
      });
    } catch (Blocked blocked) {
      if (cached.isEmpty()) throw new NpmExceptions.NpmNotFoundException(packageId.id());
      return alreadyLoadedPolicy == null
          ? cachedPolicy(cached.get(), minimumAge, priorEvaluationTime)
          : alreadyLoadedPolicy;
    } catch (IOException e) {
      handleFailure(runtime, cached, "Upstream IO error: " + e.getMessage(), now);
      if (cached.isPresent()) {
        return alreadyLoadedPolicy == null
            ? cachedPolicy(cached.get(), minimumAge, priorEvaluationTime)
            : alreadyLoadedPolicy;
      }
      throw new NpmExceptions.BadUpstreamException("Upstream IO error: " + e.getMessage());
    }
  }

  private RepositoryResponse policyPackageResponse(
      RepositoryRuntime runtime,
      NpmPackageId packageId,
      String repositoryBaseUrl,
      PolicyPackage resolved,
      boolean headOnly,
      NpmPackumentVariant variant) {
    byte[] bytes = releaseAgeCache.response(
        resolved.metadata(),
        runtime.minimumReleaseAgeMinutesOrDefault(),
        resolved.analysis(),
        resolved.evaluatedAt(),
        "package-" + variant.name(),
        repositoryBaseUrl,
        () -> NpmPackumentResponseWriter.write(
            mapper,
            resolved.root().get(),
            resolved.analysis(),
            resolved.evaluatedAt(),
            variant,
            packageId,
            repositoryBaseUrl));
    RepositoryResponse response = RepositoryResponse.bytes(
        200, bytes, NpmResponseSupport.JSON, null, resolved.lastModified(), headOnly);
    return response.withInternalAttribute(NpmGroupPackumentCache.SOURCE, resolved.metadata())
        .withInternalAttribute(POLICY_VALID_UNTIL_CONTEXT,
            resolved.analysis().nextMaturityAfter(resolved.evaluatedAt()).orElse(null));
  }

  private void enforceTarballReleaseAge(
      RepositoryRuntime runtime,
      NpmPackageId packageId,
      String tarballName,
      Instant now) {
    if (tryEnforceIndexedTarballReleaseAge(runtime, packageId, tarballName, now)) {
      return;
    }
    PolicyPackage resolved = resolvePolicyPackage(runtime, packageId, now);
    List<String> versions = resolved.analysis().versionsForTarball(tarballName);
    enforceTarballVersions(
        packageId,
        tarballName,
        resolved.analysis(),
        resolved.evaluatedAt(),
        versions);
  }

  private void enforceTarballVersions(
      NpmPackageId packageId,
      String tarballName,
      NpmMinimumReleaseAge.Analysis analysis,
      Instant evaluatedAt,
      List<String> versions) {
    if (versions.isEmpty()) {
      throw new NpmExceptions.ReleaseAgeDenied(
          "Tarball '" + tarballName + "' is blocked by minimumReleaseAge because its version "
              + "cannot be verified from upstream package metadata");
    }
    String blockedVersion = null;
    NpmMinimumReleaseAge.Eligibility blocked = null;
    for (String version : versions) {
      NpmMinimumReleaseAge.Eligibility eligibility = analysis.eligibility(version, evaluatedAt);
      if (eligibility.eligible()) {
        // The local tarball URL is exposed by this visible version. Other hidden versions may
        // legally reuse the same filename, so they must not make the shared URL unavailable.
        return;
      }
      if (blocked == null || earlierAvailability(eligibility, blocked)) {
        blockedVersion = version;
        blocked = eligibility;
      }
    }
    String available = blocked == null || blocked.availableAt() == null
        ? "unknown (missing or invalid publish time)"
        : blocked.availableAt().toString();
    throw new NpmExceptions.ReleaseAgeDenied(
        "Tarball '" + tarballName + "' for " + packageId.id() + "@" + blockedVersion
            + " is blocked by minimumReleaseAge until " + available);
  }

  private static boolean earlierAvailability(
      NpmMinimumReleaseAge.Eligibility candidate,
      NpmMinimumReleaseAge.Eligibility current) {
    return candidate.availableAt() != null
        && (current.availableAt() == null
            || candidate.availableAt().isBefore(current.availableAt()));
  }

  private boolean tryEnforceIndexedTarballReleaseAge(
      RepositoryRuntime runtime,
      NpmPackageId packageId,
      String tarballName,
      Instant now) {
    if (releaseIndexDao == null) {
      return false;
    }
    Optional<CachedAssetMetadata> cached = lookupCached(runtime, packageId.id());
    if (cached.isEmpty() || cached.get().blob() == null
        || !isFresh(runtime, cached.get(), runtime.metadataMaxAgeMinutesOrDefault(), now,
            NexusCacheType.METADATA)) {
      return false;
    }

    CachedAssetMetadata metadata = cached.get();
    Instant publishedAfterExclusive = null;
    Instant publishedAtOrBefore = null;
    if (metadata.lastUpdatedAt() != null && now != null && now.isAfter(metadata.lastUpdatedAt())) {
      try {
        Duration minimumAge = Duration.ofMinutes(runtime.minimumReleaseAgeMinutesOrDefault());
        publishedAfterExclusive = metadata.lastUpdatedAt().minus(minimumAge);
        publishedAtOrBefore = now.minus(minimumAge);
      } catch (ArithmeticException | DateTimeException e) {
        return false;
      }
    }

    Optional<NpmReleaseIndexDao.TarballPolicy> indexed = releaseIndexDao.findTarballPolicy(
        metadata.assetId(),
        metadata.blob().id(),
        tarballName,
        publishedAfterExclusive,
        publishedAtOrBefore);
    if (indexed.isEmpty()) {
      // One-time upgrade path for package roots written before the durable index existed.
      backfillLegacyReleaseIndex(metadata, runtime.minimumReleaseAgeMinutesOrDefault());
      indexed = releaseIndexDao.findTarballPolicy(
          metadata.assetId(),
          metadata.blob().id(),
          tarballName,
          publishedAfterExclusive,
          publishedAtOrBefore);
    }
    if (indexed.isEmpty() || !(isFullMetadataVerified(metadata)
        || indexed.get().status().completePublishTimes())) {
      return false;
    }
    if (indexed.get().maturityBoundaryCrossed()) {
      return false;
    }
    if (indexed.get().releases().isEmpty() && indexed.get().status().releaseCount() > 0) {
      // A legacy basename lockfile can alias a nested filename only when no other path competes.
      // Full snapshot analysis retains separate identities and resolves that alias unambiguously.
      return false;
    }
    enforceIndexedTarballRows(
        runtime,
        packageId,
        tarballName,
        safeEvaluationTime(metadata.lastUpdatedAt(), now),
        indexed.get().releases());
    return true;
  }

  private void backfillLegacyReleaseIndex(CachedAssetMetadata metadata, int minimumAge) {
    Map<String, Object> packageRoot = hosted.packageRoot(metadata)
        .orElseThrow(() -> new IllegalStateException(
            "Cached npm package root blob is missing for " + metadata.path()));
    NpmMinimumReleaseAge.ReleaseIndex releaseIndex = NpmMinimumReleaseAge.index(packageRoot);
    backfillReleaseIndex(metadata, releaseIndex);
    releaseAgeCache.remember(
        metadata, minimumAge, NpmMinimumReleaseAge.analyze(releaseIndex, minimumAge));
  }

  private void enforceIndexedTarballRows(
      RepositoryRuntime runtime,
      NpmPackageId packageId,
      String tarballName,
      Instant evaluatedAt,
      List<NpmReleaseIndexDao.Release> rows) {
    if (rows.isEmpty()) {
      throw new NpmExceptions.ReleaseAgeDenied(
          "Tarball '" + tarballName + "' is blocked by minimumReleaseAge because its version "
              + "cannot be verified from upstream package metadata");
    }
    NpmMinimumReleaseAge.Analysis analysis = NpmMinimumReleaseAge.analyze(
        toReleaseIndex(rows), runtime.minimumReleaseAgeMinutesOrDefault());
    enforceTarballVersions(
        packageId,
        tarballName,
        analysis,
        evaluatedAt,
        rows.stream().map(NpmReleaseIndexDao.Release::version).toList());
  }

  Optional<Instant> nextPolicyTransition(
      RepositoryRuntime runtime,
      NpmPackageId packageId,
      Instant now) {
    if (!runtime.minimumReleaseAgeEnabled()) {
      return Optional.empty();
    }
    PolicyPackage resolved = resolvePolicyPackage(runtime, packageId, now);
    return resolved.analysis().nextMaturityAfter(resolved.evaluatedAt());
  }

  private PolicyPackage cachedPolicy(
      CachedAssetMetadata metadata,
      int minimumAge,
      Instant evaluatedAt) {
    PackageRootHolder root = new PackageRootHolder(() -> hosted.packageRoot(metadata)
        .orElseThrow(() -> new IllegalStateException(
            "Cached npm package root blob is missing for " + metadata.path())));
    NpmMinimumReleaseAge.Analysis analysis = releaseAgeCache.analysis(
        metadata, minimumAge, () -> loadIndexedAnalysis(metadata, minimumAge, root));
    return new PolicyPackage(metadata, root, analysis, metadata.lastUpdatedAt(), evaluatedAt, false);
  }

  private NpmMinimumReleaseAge.Analysis loadIndexedAnalysis(
      CachedAssetMetadata metadata,
      int minimumAge,
      PackageRootHolder root) {
    if (releaseIndexDao != null && metadata.blob() != null) {
      Optional<NpmReleaseIndexDao.Snapshot> snapshot = releaseIndexDao.findSnapshot(
          metadata.assetId(), metadata.blob().id());
      if (snapshot.isPresent()) {
        return NpmMinimumReleaseAge.analyze(toReleaseIndex(snapshot.get().releases()), minimumAge);
      }
    }

    NpmMinimumReleaseAge.ReleaseIndex releaseIndex = NpmMinimumReleaseAge.index(root.get());
    backfillReleaseIndex(metadata, releaseIndex);
    return NpmMinimumReleaseAge.analyze(releaseIndex, minimumAge);
  }

  private void backfillReleaseIndex(
      CachedAssetMetadata metadata,
      NpmMinimumReleaseAge.ReleaseIndex releaseIndex) {
    if (releaseIndexDao == null || metadata == null || metadata.blob() == null) {
      return;
    }
    releaseIndexDao.replaceIfCurrent(
        metadata.assetId(),
        metadata.blob().id(),
        releaseIndex.releases().stream()
            .allMatch(release -> release.invalidReason() == null),
        toReleaseRows(releaseIndex),
        clock.instant());
  }

  private static NpmMinimumReleaseAge.ReleaseIndex toReleaseIndex(
      List<NpmReleaseIndexDao.Release> rows) {
    return new NpmMinimumReleaseAge.ReleaseIndex(rows.stream()
        .map(row -> new NpmMinimumReleaseAge.IndexedRelease(
            row.version(), row.publishedAt(), row.invalidReason(), row.tarballName()))
        .toList());
  }

  private static List<NpmReleaseIndexDao.Release> toReleaseRows(
      NpmMinimumReleaseAge.ReleaseIndex releaseIndex) {
    java.util.ArrayList<NpmReleaseIndexDao.Release> rows = new java.util.ArrayList<>();
    int ordinal = 0;
    for (NpmMinimumReleaseAge.IndexedRelease release : releaseIndex.releases()) {
      rows.add(new NpmReleaseIndexDao.Release(
          ordinal++, release.version(), release.publishedAt(), release.invalidReason(),
          release.tarballName()));
    }
    return List.copyOf(rows);
  }

  private static boolean isFullMetadataVerified(CachedAssetMetadata metadata) {
    if (metadata == null || metadata.blob() == null || metadata.blob().attributes() == null) {
      return false;
    }
    Object value = metadata.blob().attributes().get(FULL_METADATA_ATTRIBUTE);
    return value != null && Boolean.parseBoolean(value.toString());
  }

  private static Instant safeEvaluationTime(Instant lastVerifiedAt, Instant now) {
    if (lastVerifiedAt == null || now == null) {
      return null;
    }
    return lastVerifiedAt.isBefore(now) ? lastVerifiedAt : now;
  }

  private record PolicyPackage(
      CachedAssetMetadata metadata,
      PackageRootHolder root,
      NpmMinimumReleaseAge.Analysis analysis,
      Instant lastModified,
      Instant evaluatedAt,
      boolean revalidated) {
  }

  private static final class PackageRootHolder {
    private Supplier<Map<String, Object>> loader;
    private Map<String, Object> value;

    private PackageRootHolder(Supplier<Map<String, Object>> loader) {
      this.loader = loader;
    }

    static PackageRootHolder loaded(Map<String, Object> value) {
      PackageRootHolder holder = new PackageRootHolder(null);
      holder.value = Objects.requireNonNull(value, "value");
      return holder;
    }

    synchronized Map<String, Object> get() {
      if (value == null) {
        value = Objects.requireNonNull(loader.get(), "package root loader returned null");
        loader = null;
      }
      return value;
    }
  }

  private RepositoryResponse tarballResponseFromStored(NpmAssetWriter.Stored stored, boolean headOnly) {
    try {
      hosted.beforeRead(
          stored.asset().id(), stored.blob().id(), stored.asset().repositoryId());
      if (headOnly) {
        stored.discardBody();
        return RepositoryResponse.noBody(200, stored.blob().size(), stored.asset().contentType(),
            stored.blob().sha1(), stored.asset().lastUpdatedAt());
      }
      return RepositoryResponse.ok(stored.openBody(), stored.blob().size(), stored.asset().contentType(),
          stored.blob().sha1(), stored.asset().lastUpdatedAt());
    } catch (RuntimeException e) {
      stored.discardBody();
      throw e;
    }
  }

  /** A successful cached response does not imply that upstream metadata was revalidated. */
  private record PackageFetch(RepositoryResponse response, boolean revalidated) {}

  private PackageFetch fetchAndCachePackage(
      RepositoryRuntime runtime,
      NpmPackageId packageId,
      String repositoryBaseUrl,
      Optional<CachedAssetMetadata> cached,
      boolean headOnly,
      NpmPackumentVariant variant,
      Instant now) {
    String url = buildRemoteUrl(runtime.proxyRemoteUrl(), remotePackagePath(packageId));
    Conditional conditional = conditional(cached);
    HttpRemoteFetcher.Request req = new HttpRemoteFetcher.Request(
        url, conditional.etag(), conditional.lastModified(), null, false)
        .withTimeoutProfile(HttpRemoteFetcher.TimeoutProfile.METADATA)
        .withRepositoryForContent(runtime);
    String negativeToken = negativeCache.captureToken(runtime);
    try {
      return fetcher.fetchWithBodyRetry(req, packageId.id(), result -> {
        int status = result.status();
        if (status == 304 && cached.isPresent()) {
          Map<String, Object> attributes = refreshedAttributes(runtime, cached.get(), NexusCacheType.METADATA, now);
          if (attributes == null) {
            assetDao.touchAssetLastUpdated(cached.get().assetId(), now);
          } else {
            assetDao.touchAssetLastUpdatedAndAttributes(cached.get().assetId(), now, attributes);
          }
          assetMetadataCache.touchVerified(runtime.id(), packageId.id(), now, attributes);
          proxyStateDao.recordSuccess(runtime.id(), now);
          negativeCache.invalidate(runtime, packageId.id());
          return new PackageFetch(null, true);
        }
        if (status >= 200 && status < 300) {
          negativeCache.invalidate(runtime, packageId.id());
          CachedPackage stored = persistPackage(runtime, packageId, result, now);
          return new PackageFetch(packageResponse(packageId, repositoryBaseUrl, stored, headOnly, variant), true);
        }
        if (pathMiss(runtime, packageId.id(), result, negativeToken, cached.isPresent(), now)) {
          if (cached.isPresent()) {
            return new PackageFetch(hosted.getPackage(runtime, packageId, repositoryBaseUrl, headOnly, variant), false);
          }
          throw new NpmExceptions.NpmNotFoundException("Package '" + packageId.id() + "' not found");
        }
        handleFailure(runtime, cached, "Upstream returned " + status, now);
        return new PackageFetch(null, false);
      });
    } catch (Blocked blocked) {
      return new PackageFetch(null, false);
    } catch (IOException e) {
      handleFailure(runtime, cached, "Upstream IO error: " + e.getMessage(), now);
      return new PackageFetch(null, false);
    }
  }

  private CachedPackage persistPackage(
      RepositoryRuntime runtime,
      NpmPackageId packageId,
      HttpRemoteFetcher.Result result,
      Instant now) throws IOException {
    return persistPackage(runtime, packageId, result, now, null);
  }

  private CachedPackage persistPackage(
      RepositoryRuntime runtime,
      NpmPackageId packageId,
      HttpRemoteFetcher.Result result,
      Instant now,
      Integer minimumReleaseAgeMinutes) throws IOException {
    String contentType = result.contentType();
    if (contentType != null && contentType.toLowerCase(Locale.ROOT).startsWith("text/html")) {
      throw new NpmExceptions.NpmNotFoundException("Package '" + packageId.id() + "' not found");
    }
    byte[] packageBytes = UpstreamBodyReadException.readAllBytes(result.body());
    Map<String, Object> packageRoot = mapper.readValue(packageBytes, MAP_TYPE);
    long blobStoreId = requireBlobStore(runtime);
    BlobStorage storage = blobStorageRegistry.forBlobStoreId(blobStoreId);
    Map<String, String> extras = remoteAttributes(result);
    NpmMinimumReleaseAge.ReleaseIndex releaseIndex = minimumReleaseAgeMinutes == null
        ? null
        : NpmMinimumReleaseAge.index(packageRoot);
    NpmMinimumReleaseAge.Analysis analysis = releaseIndex == null
        ? null
        : NpmMinimumReleaseAge.analyze(releaseIndex, minimumReleaseAgeMinutes);
    if (analysis != null) {
      extras.put(FULL_METADATA_ATTRIBUTE, Boolean.TRUE.toString());
      extras.put(
          COMPLETE_PUBLISH_TIMES_ATTRIBUTE,
          Boolean.toString(analysis.hasCompletePublishTimes()));
    }
    NpmAssetWriter.Stored stored = releaseIndex == null
        ? writer.writePackageRoot(runtime, storage, blobStoreId, packageId,
            packageBytes, "proxy", ProxyRequestAudit.currentClientIp(), extras)
        : writer.writePackageRoot(runtime, storage, blobStoreId, packageId,
            packageBytes, "proxy", ProxyRequestAudit.currentClientIp(), extras, releaseIndex);
    updateCacheInfo(runtime, stored.asset(), NexusCacheType.METADATA, now);
    proxyStateDao.recordSuccess(runtime.id(), now);
    CachedAssetMetadata metadata = CachedAssetMetadata.of(stored.asset(), stored.blob());
    if (analysis != null) {
      releaseAgeCache.remember(metadata, minimumReleaseAgeMinutes, analysis);
    }
    return new CachedPackage(packageRoot, stored.asset().lastUpdatedAt(), metadata, analysis);
  }

  private RepositoryResponse packageResponse(
      NpmPackageId packageId,
      String repositoryBaseUrl,
      CachedPackage stored,
      boolean headOnly,
      NpmPackumentVariant variant) {
    byte[] bytes = NpmPackumentResponseWriter.write(
        mapper,
        stored.packageRoot(),
        null,
        null,
        variant,
        packageId,
        repositoryBaseUrl);
    return RepositoryResponse.bytes(200, bytes, NpmResponseSupport.JSON, null, stored.lastModified(), headOnly)
        .withInternalAttribute(NpmGroupPackumentCache.SOURCE, stored.metadata());
  }

  private record CachedPackage(
      Map<String, Object> packageRoot,
      Instant lastModified,
      CachedAssetMetadata metadata,
      NpmMinimumReleaseAge.Analysis analysis) {
    private CachedPackage(Map<String, Object> packageRoot, Instant lastModified) {
      this(packageRoot, lastModified, null, null);
    }
  }

  /** Load shared metadata for the stateless resolver; stale responses are not URL revalidation. */
  private Optional<Map<String, Object>> tarballMetadata(RepositoryRuntime runtime, NpmPackageId packageId) {
    Optional<CachedAssetMetadata> metadata = lookupCached(runtime, packageId.id());
    Instant now = clock.instant();
    if (metadata.isPresent() && isFresh(runtime, metadata.get(),
        runtime.metadataMaxAgeMinutesOrDefault(), now, NexusCacheType.METADATA)) {
      return hosted.packageRoot(runtime, packageId);
    }
    try {
      if (runtime.minimumReleaseAgeEnabled()) {
        PolicyPackage resolved = resolvePolicyPackage(runtime, packageId, now);
        return resolved.revalidated() || isFresh(runtime, resolved.metadata(),
            runtime.metadataMaxAgeMinutesOrDefault(), now, NexusCacheType.METADATA)
            ? Optional.of(resolved.root().get()) : Optional.empty();
      }
      if (negativeCache.isNotFoundCached(runtime, packageId.id()) || proxyStateDao.isBlocked(runtime.id(), now)) {
        return Optional.empty();
      }
      PackageFetch fetched = fetchAndCachePackage(runtime, packageId, runtime.name(), metadata,
          true, NpmPackumentVariant.FULL, now);
      if (!fetched.revalidated()) return Optional.empty();
    } catch (NpmExceptions.NpmNotFoundException | NpmExceptions.BadUpstreamException unavailableMetadata) {
      return Optional.empty();
    }
    return hosted.packageRoot(runtime, packageId);
  }

  private RepositoryResponse fetchAndCacheTarball(
      RepositoryRuntime runtime,
      NpmPackageId packageId,
      String tarballName,
      String rawPath,
      Optional<CachedAssetMetadata> cached,
      boolean headOnly,
      Instant now) {
    NpmTarballResolver.Download download = NpmTarballResolver.resolve(
        runtime.proxyRemoteUrl(), packageId, tarballName, rawPath,
        tarballMetadata(runtime, packageId).orElse(null));
    String url = download.upstreamUrl();
    String sourceHash = java.util.HexFormat.of().formatHex(PersistenceHashes.sha256(url));
    boolean sameSource = cached.filter(asset -> asset.blob() != null)
        .map(asset -> sourceHash.equals(stringAttr(asset.blob().attributes(), "npmTarballSourceUrlHash")))
        .orElse(false);
    Conditional conditional = sameSource ? conditional(cached) : new Conditional(null, null);
    boolean conditionalRequest = conditional.etag() != null || conditional.lastModified() != null;
    HttpRemoteFetcher.Request req;
    try {
      req = new HttpRemoteFetcher.Request(url, conditional.etag(), conditional.lastModified(), null, false)
          .withTimeoutProfile(HttpRemoteFetcher.TimeoutProfile.CONTENT)
          .withRepositoryRedirectBoundary(runtime);
    } catch (com.github.klboke.kkrepo.server.runtime.security.SecurityValidationException denied) {
      throw new NpmExceptions.BadUpstreamException(denied.getMessage());
    }
    String negativeToken = negativeCache.captureToken(runtime);
    try {
      return com.github.klboke.kkrepo.server.proxy.ProgressiveProxyService.fetchPackage(
          streaming, fetcher, req, download.assetPath(), runtime,
          !headOnly && cached.isEmpty(), download.digest(), null, result -> {
        int status = result.status();
        if (status == 304 && !conditionalRequest) {
          throw new NpmExceptions.BadUpstreamException("Unsolicited tarball not-modified response");
        }
        if (status == 304 && cached.isPresent()) {
          Map<String, Object> attributes = refreshedAttributes(runtime, cached.get(), NexusCacheType.CONTENT, now);
          if (attributes == null) {
            assetDao.touchAssetLastUpdated(cached.get().assetId(), now);
          } else {
            assetDao.touchAssetLastUpdatedAndAttributes(cached.get().assetId(), now, attributes);
          }
          assetMetadataCache.touchVerified(runtime.id(), packageId.tarballPath(tarballName), now, attributes);
          proxyStateDao.recordSuccess(runtime.id(), now);
          negativeCache.invalidate(runtime, packageId.tarballPath(tarballName));
          return null;
        }
        if (status >= 200 && status < 300) {
          negativeCache.invalidate(runtime, packageId.tarballPath(tarballName));
          return tarballResponseFromStored(
              persistTarball(runtime, packageId, tarballName, result, sourceHash, download.digest(),
                  !headOnly, now), headOnly);
        }
        if (pathMiss(runtime, packageId.tarballPath(tarballName), result, negativeToken, cached.isPresent(), now)) {
          if (cached.isPresent()) {
            return null;
          }
          throw new NpmExceptions.NpmNotFoundException(
              "Tarball '" + tarballName + "' in package '" + packageId.id() + "' not found");
        }
        handleFailure(runtime, cached, "Upstream returned " + status, now);
        return null;
      });
    } catch (PackageIntegrity.InvalidPackage invalid) {
      if (cached.isPresent()) return null;
      throw new NpmExceptions.BadUpstreamException(invalid.getMessage());
    } catch (Blocked blocked) {
      return null;
    } catch (IOException e) {
      handleFailure(runtime, cached, "Upstream IO error: " + e.getMessage(), now);
      return null;
    }
  }

  private NpmAssetWriter.Stored persistTarball(
      RepositoryRuntime runtime,
      NpmPackageId packageId,
      String tarballName,
      HttpRemoteFetcher.Result result,
      String sourceHash,
      PackageIntegrity.Digest expected,
      boolean keepResponseFile,
      Instant now) {
    String contentType = result.contentType();
    if (contentType != null && contentType.toLowerCase(Locale.ROOT).startsWith("text/html")) {
      throw new NpmExceptions.NpmNotFoundException(
          "Tarball '" + tarballName + "' in package '" + packageId.id() + "' not found");
    }
    long blobStoreId = requireBlobStore(runtime);
    BlobStorage storage = blobStorageRegistry.forBlobStoreId(blobStoreId);
    Map<String, String> attributes = remoteAttributes(result);
    // Bind validators without storing signed query tokens or disabling normal blob deduplication.
    if (!attributes.isEmpty()) attributes.put("npmTarballSourceUrlHash", sourceHash);
    NpmAssetWriter.Stored stored = writer.writeTarball(runtime, storage, blobStoreId, packageId,
        inferVersion(packageId, tarballName), tarballName, result.body(),
        contentType, "proxy", ProxyRequestAudit.currentClientIp(), attributes, keepResponseFile, expected);
    updateCacheInfo(runtime, stored.asset(), NexusCacheType.CONTENT, now);
    proxyStateDao.recordSuccess(runtime.id(), now);
    return stored;
  }

  private boolean pathMiss(RepositoryRuntime runtime, String path, HttpRemoteFetcher.Result result,
      String token, boolean cached, Instant now) {
    int status = result.status();
    if (status == 403) {
      // All npm upstream fetches use GET, even when the client only wants headers.
      negativeCache.rememberRefused(runtime, path, token, false, result.header("Retry-After"), clock.instant());
      return true;
    }
    if (status != 404 && status != 410) {
      return false;
    }
    proxyStateDao.recordSuccess(runtime.id(), now);
    if (status == 404 && !cached) {
      negativeCache.rememberNotFound(runtime, path, token);
    }
    return true;
  }

  private void handleFailure(RepositoryRuntime runtime, Optional<CachedAssetMetadata> cached, String error, Instant now) {
    int failCount = proxyStateDao.loadState(runtime.id())
        .map(ProxyStateDao.ProxyRemoteState::failCount).orElse(0);
    long block = runtime.autoBlockOrDefault()
        ? BACKOFF_SECONDS[Math.min(failCount, BACKOFF_SECONDS.length - 1)]
        : 0;
    proxyStateDao.recordFailure(runtime.id(), block, error, now);
    if (cached.isPresent()) {
      return;
    }
    throw new NpmExceptions.BadUpstreamException(error);
  }

  private boolean isFresh(
      RepositoryRuntime runtime,
      CachedAssetMetadata snapshot,
      int ttlMinutes,
      Instant now,
      NexusCacheType type) {
    Optional<NexusLikeCacheInfo> cacheInfo = NexusLikeCacheInfo.fromAttributes(snapshot.attributes());
    if (cacheController != null && cacheInfo.isPresent()) {
      return !cacheController.isStale(runtime.id(), type, cacheInfo.get(), ttlMinutes, now);
    }
    if (snapshot.lastUpdatedAt() == null) return false;
    if (ttlMinutes < 0) return true;
    return snapshot.lastUpdatedAt().plusSeconds(ttlMinutes * 60L).isAfter(now);
  }

  private Conditional conditional(Optional<CachedAssetMetadata> cached) {
    if (cached.isEmpty() || cached.get().blob() == null) {
      return new Conditional(null, null);
    }
    String etag = stringAttr(cached.get().blob().attributes(), "remoteEtag");
    Instant lastModified = null;
    String lm = stringAttr(cached.get().blob().attributes(), "remoteLastModified");
    if (lm != null) {
      try { lastModified = Instant.parse(lm); } catch (RuntimeException ignored) {}
    }
    return new Conditional(etag, lastModified);
  }

  private Map<String, String> remoteAttributes(HttpRemoteFetcher.Result result) {
    Map<String, String> extras = new HashMap<>();
    if (result.etag() != null) extras.put("remoteEtag", result.etag());
    if (result.lastModified() != null) extras.put("remoteLastModified", result.lastModified().toString());
    return extras;
  }

  private Optional<CachedAssetMetadata> lookupCached(RepositoryRuntime runtime, String path) {
    return assetMetadataCache.find(
        runtime.id(), path,
        () -> AssetMetadataCache.Loaded.from(assetDao.findAssetByPath(runtime.id(), path), assetDao));
  }

  private void updateCacheInfo(
      RepositoryRuntime runtime,
      AssetRecord asset,
      NexusCacheType type,
      Instant now) {
    if (cacheController == null || asset == null) {
      return;
    }
    Map<String, Object> attrs = new HashMap<>(asset.attributes() == null ? Map.of() : asset.attributes());
    Map<String, Object> refreshed =
        NexusLikeCacheInfo.applyToAttributes(attrs, cacheController.current(runtime.id(), type, now));
    assetDao.updateAssetAttributes(asset.id(), refreshed);
  }

  private Map<String, Object> refreshedAttributes(
      RepositoryRuntime runtime,
      CachedAssetMetadata snapshot,
      NexusCacheType type,
      Instant now) {
    if (cacheController == null) {
      return null;
    }
    Map<String, Object> attrs = new HashMap<>(snapshot.attributes() == null ? Map.of() : snapshot.attributes());
    return NexusLikeCacheInfo.applyToAttributes(attrs, cacheController.current(runtime.id(), type, now));
  }

  private String inferVersion(NpmPackageId packageId, String tarballName) {
    tarballName = NpmMetadata.extractTarballName(tarballName);
    String prefix = packageId.name() + "-";
    if (tarballName.startsWith(prefix) && tarballName.endsWith(".tgz")) {
      return tarballName.substring(prefix.length(), tarballName.length() - ".tgz".length());
    }
    return "";
  }

  private long requireBlobStore(RepositoryRuntime runtime) {
    Long id = runtime.blobStoreId();
    if (id == null) {
      throw new IllegalStateException("Proxy " + runtime.name() + " has no blob store assigned");
    }
    return id;
  }

  private String remotePackagePath(NpmPackageId packageId) {
    if (packageId.scope() == null) {
      return packageId.name();
    }
    return "@" + packageId.scope() + "%2F" + packageId.name();
  }

  private static String buildRemoteUrl(String base, String path) {
    return RemoteUrlBuilder.repositoryPathString(base, path);
  }

  private static String stringAttr(Map<String, Object> attrs, String key) {
    if (attrs == null) return null;
    Object v = attrs.get(key);
    return v == null ? null : v.toString();
  }

  private record Conditional(String etag, Instant lastModified) {}
}
