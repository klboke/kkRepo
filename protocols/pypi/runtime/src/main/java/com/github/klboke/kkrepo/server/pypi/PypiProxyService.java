package com.github.klboke.kkrepo.server.pypi;

import com.github.klboke.kkrepo.cache.LocalCache;
import com.github.klboke.kkrepo.cache.LocalCacheFactory;
import com.github.klboke.kkrepo.core.BlobStorage;
import com.github.klboke.kkrepo.persistence.jdbc.api.AssetDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.ProxyStateDao;
import com.github.klboke.kkrepo.protocol.pypi.PypiExceptions;
import com.github.klboke.kkrepo.protocol.pypi.PypiIndex;
import com.github.klboke.kkrepo.protocol.pypi.PypiLink;
import com.github.klboke.kkrepo.protocol.pypi.PypiPaths;
import com.github.klboke.kkrepo.protocol.pypi.PypiRemoteIndexPath;
import com.github.klboke.kkrepo.server.cache.AssetMetadataCache;
import com.github.klboke.kkrepo.server.cache.CachedAssetMetadata;
import com.github.klboke.kkrepo.server.cache.NexusCacheType;
import com.github.klboke.kkrepo.server.cache.NexusLikeCacheController;
import com.github.klboke.kkrepo.server.cache.NexusLikeCacheInfo;
import com.github.klboke.kkrepo.server.proxy.PackageIntegrity;
import com.github.klboke.kkrepo.server.proxy.ProgressiveProxyService;
import com.github.klboke.kkrepo.server.runtime.BlobStorageRegistry;
import com.github.klboke.kkrepo.server.runtime.RepositoryResponse;
import com.github.klboke.kkrepo.server.runtime.proxy.HttpRemoteFetcher;
import com.github.klboke.kkrepo.server.runtime.proxy.ProxyNegativeCache;
import com.github.klboke.kkrepo.server.runtime.proxy.RemoteUrlBuilder;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import com.github.klboke.kkrepo.server.runtime.proxy.UpstreamBodyReadException;
import com.github.klboke.kkrepo.server.proxy.ProxyRequestAudit;
import com.github.klboke.kkrepo.server.runtime.proxy.RepositoryOutboundBlock.Blocked;
import com.github.klboke.kkrepo.server.releaseage.MinimumReleaseAge;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

/**
 * PyPI proxy.
 *
 * <p>Minimum release age (quarantine): when {@code proxy.minimumReleaseAgeMinutes > 0} the project
 * index is fetched as PEP 691 JSON so each file's PEP 700 {@code upload-time} is known. The stored
 * copy keeps every file with a {@code data-upload-time} attribute (marked by the {@code uploadTimes}
 * asset attribute); files younger than the cooldown are removed each time the index is served, so a
 * file appears as soon as it matures instead of when the cached page expires. Direct downloads of
 * quarantined files, and of files whose upload time is unknown, get 403. Upstreams that do not
 * publish upload times (Nexus, Artifactory) fail closed with 502 rather than silently serving
 * unfiltered content. Everything is derived from shared state; the node-local {@code publishTimes}
 * cache only avoids re-parsing the index and holds immutable timestamps, so replicas agree.
 */
@Service
public class PypiProxyService {
  @org.springframework.beans.factory.annotation.Autowired
  private ProgressiveProxyService streaming;

  private static final Logger log = LoggerFactory.getLogger(PypiProxyService.class);
  private static final long[] BACKOFF_SECONDS = {30, 60, 120, 300, 600, 1800};
  private static final String SIMPLE_JSON = "application/vnd.pypi.simple.v1+json";
  private static final String UPLOAD_TIMES_ATTRIBUTE = "uploadTimes";

  private final AssetDao assetDao;
  private final BlobStorageRegistry blobStorageRegistry;
  private final PypiAssetWriter writer;
  private final PypiAssetReader reader;
  private final ProxyStateDao proxyStateDao;
  private final HttpRemoteFetcher fetcher;
  private final ProxyNegativeCache negativeCache;
  private final AssetMetadataCache assetMetadataCache;
  private final NexusLikeCacheController cacheController;
  private final PypiRepositorySettings repositorySettings;
  private final Clock clock;
  private final LocalCache<String, Instant> publishTimes = LocalCacheFactory.standard()
      .<String, Instant>builder("pypi-release-age-publish-times")
      .maximumSize(200_000)
      .expireAfterWrite(Duration.ofHours(6))
      .build();

  @Autowired
  public PypiProxyService(
      AssetDao assetDao,
      BlobStorageRegistry blobStorageRegistry,
      PypiAssetWriter writer,
      PypiAssetReader reader,
      ProxyStateDao proxyStateDao,
      HttpRemoteFetcher fetcher,
      ProxyNegativeCache negativeCache,
      AssetMetadataCache assetMetadataCache,
      NexusLikeCacheController cacheController,
      PypiRepositorySettings repositorySettings) {
    this(assetDao, blobStorageRegistry, writer, reader, proxyStateDao, fetcher, negativeCache,
        assetMetadataCache, cacheController, repositorySettings, Clock.systemUTC());
  }

  PypiProxyService(
      AssetDao assetDao,
      BlobStorageRegistry blobStorageRegistry,
      PypiAssetWriter writer,
      PypiAssetReader reader,
      ProxyStateDao proxyStateDao,
      HttpRemoteFetcher fetcher,
      ProxyNegativeCache negativeCache,
      AssetMetadataCache assetMetadataCache,
      NexusLikeCacheController cacheController,
      PypiRepositorySettings repositorySettings,
      Clock clock) {
    this.clock = clock;
    this.assetDao = assetDao;
    this.blobStorageRegistry = blobStorageRegistry;
    this.writer = writer;
    this.reader = reader;
    this.proxyStateDao = proxyStateDao;
    this.fetcher = fetcher;
    this.negativeCache = negativeCache;
    this.assetMetadataCache = assetMetadataCache;
    this.cacheController = cacheController;
    this.repositorySettings = repositorySettings;
  }

  public RepositoryResponse getRootIndex(RepositoryRuntime runtime, boolean headOnly) {
    return getIndexAsset(runtime, PypiPaths.INDEX_PREFIX, null, "root-index", headOnly, false);
  }

  public RepositoryResponse getIndex(RepositoryRuntime runtime, String projectName, boolean headOnly) {
    String normalized = PypiPaths.normalizeName(projectName);
    if (runtime.minimumReleaseAgeEnabled()) {
      return filteredIndex(runtime, normalized, headOnly);
    }
    return getIndexAsset(
        runtime, PypiPaths.indexPath(normalized), normalized, "index", headOnly, false);
  }

  public RepositoryResponse getPackage(RepositoryRuntime runtime, String path, boolean headOnly) {
    ensureProxy(runtime);
    if (runtime.minimumReleaseAgeEnabled()) {
      // Decide before the cache lookup so files cached before the policy was enabled are gated too.
      enforcePackageAge(runtime, path);
    }
    Optional<CachedAssetMetadata> cached = lookupCached(runtime, path);
    Instant now = Instant.now();
    NexusCacheType cacheType = cacheType(path);
    if (cached.isPresent()
        && isFresh(runtime, cached.get(), runtime.contentMaxAgeMinutesOrDefault(), now, cacheType)) {
      return reader.serveSnapshot(cached.get(), headOnly, path);
    }
    if (negativeCache.isNotFoundCached(runtime, path)) {
      throw new PypiExceptions.PypiNotFoundException(path);
    }
    if (proxyStateDao.isBlocked(runtime.id(), now)) {
      if (cached.isPresent()) return reader.serveSnapshot(cached.get(), headOnly, path);
      throw temporarilyBlocked(runtime, path);
    }

    String projectName = PypiPaths.packageNameFromPath(path);
    String filename = PypiPaths.fileName(path);
    Download download;
    try {
      download = resolvePackageUrl(runtime, projectName, filename);
    } catch (Blocked blocked) {
      return reader.serveSnapshot(cached.orElseThrow(() -> new PypiExceptions.PypiNotFoundException(path)),
          headOnly, path);
    } catch (PypiExceptions.PypiNotFoundException e) {
      proxyStateDao.recordSuccess(runtime.id(), now);
      if (cached.isPresent()) return reader.serveSnapshot(cached.get(), headOnly, path);
      throw e;
    } catch (PypiExceptions.BadUpstreamException e) {
      return handleUpstreamFailure(runtime, path, cached, headOnly, e.getMessage(), now);
    }
    return fetchAndCachePackage(runtime, path, download, cached, headOnly, now);
  }

  private Optional<CachedAssetMetadata> lookupCached(RepositoryRuntime runtime, String path) {
    return assetMetadataCache.find(
        runtime.id(), path,
        () -> AssetMetadataCache.Loaded.from(assetDao.findAssetByPath(runtime.id(), path), assetDao));
  }

  private RepositoryResponse getIndexAsset(
      RepositoryRuntime runtime, String path, String projectName, String kind, boolean headOnly,
      boolean withUploadTimes) {
    return getIndexAsset(runtime, path, projectName, kind, headOnly, withUploadTimes, false);
  }

  /**
   * {@code forceRefresh} ignores the stored copy entirely (no fresh-serve, no conditional request)
   * and reloads the page from the upstream.
   */
  private RepositoryResponse getIndexAsset(
      RepositoryRuntime runtime, String path, String projectName, String kind, boolean headOnly,
      boolean withUploadTimes, boolean forceRefresh) {
    ensureProxy(runtime);
    Optional<CachedAssetMetadata> cached = forceRefresh
        ? Optional.empty()
        : lookupCached(runtime, path);
    if (withUploadTimes && cached.isPresent()
        && !"true".equals(stringAttr(cached.get().attributes(), UPLOAD_TIMES_ATTRIBUTE))) {
      // Cached before the policy was enabled: it has no upload times, so refetch instead of
      // serving (or revalidating) it.
      cached = Optional.empty();
    }
    final Optional<CachedAssetMetadata> cachedIndex = cached;
    Instant now = Instant.now();
    if (cachedIndex.isPresent()
        && isFresh(runtime, cachedIndex.get(), runtime.metadataMaxAgeMinutesOrDefault(), now, NexusCacheType.METADATA)) {
      return reader.serveSnapshot(cachedIndex.get(), headOnly, path);
    }
    if (negativeCache.isNotFoundCached(runtime, path)) {
      throw new PypiExceptions.PypiNotFoundException(path);
    }
    if (proxyStateDao.isBlocked(runtime.id(), now)) {
      if (cachedIndex.isPresent()) return reader.serveSnapshot(cachedIndex.get(), headOnly, path);
      throw temporarilyBlocked(runtime, path);
    }

    String url = upstreamIndexUrl(runtime, projectName);
    String etag = null;
    Instant lastModified = null;
    if (cachedIndex.isPresent() && cachedIndex.get().blob() != null) {
      Map<String, Object> attrs = cachedIndex.get().blob().attributes();
      etag = stringAttr(attrs, "remoteEtag");
      lastModified = instantAttr(attrs, "remoteLastModified");
    }
    HttpRemoteFetcher.Request req = new HttpRemoteFetcher.Request(
        url, etag, lastModified, null, false)
        .withTimeoutProfile(HttpRemoteFetcher.TimeoutProfile.METADATA)
        .withRepositoryForContent(runtime);
    if (withUploadTimes) {
      req = req.withAccept(SIMPLE_JSON);
    }
    String negativeToken = negativeCache.captureToken(runtime);
    try {
      return fetcher.fetchWithBodyRetry(req, path, result -> {
        int status = result.status();
        if (status == 304 && cachedIndex.isPresent()) {
          Map<String, Object> attributes = refreshedAttributes(runtime, cachedIndex.get(), NexusCacheType.METADATA, now);
          if (attributes == null) {
            assetDao.touchAssetLastUpdated(cachedIndex.get().assetId(), now);
          } else {
            assetDao.touchAssetLastUpdatedAndAttributes(cachedIndex.get().assetId(), now, attributes);
          }
          assetMetadataCache.touchVerified(runtime.id(), path, now, attributes);
          proxyStateDao.recordSuccess(runtime.id(), now);
          negativeCache.invalidate(runtime, path);
          return reader.serveSnapshot(cachedIndex.get(), headOnly, path);
        }
        if (status >= 200 && status < 300) {
          negativeCache.invalidate(runtime, path);
          byte[] upstream = UpstreamBodyReadException.readAllBytes(result.body());
          String transformed = withUploadTimes
              ? transformJsonIndex(projectName, result.contentType(),
                  new String(upstream, StandardCharsets.UTF_8))
              : transformIndex(kind, projectName, new String(upstream, StandardCharsets.UTF_8));
          PypiAssetWriter.Stored stored = writer.write(
              runtime,
              blobStorage(runtime),
              requireBlobStore(runtime),
              path,
              new ByteArrayInputStream(transformed.getBytes(StandardCharsets.UTF_8)),
              "text/html",
              kind,
              null,
              cacheAttributes(runtime, NexusCacheType.METADATA, now, indexAttributes(projectName, withUploadTimes)),
              remoteAttrs(result),
              "proxy",
              ProxyRequestAudit.currentClientIp(),
              !headOnly);
          proxyStateDao.recordSuccess(runtime.id(), now);
          return responseFromStored(stored, headOnly);
        }
        if (status == 404 || status == 410) {
          proxyStateDao.recordSuccess(runtime.id(), now);
          if (cachedIndex.isPresent()) {
            return reader.serveSnapshot(cachedIndex.get(), headOnly, path);
          }
          if (status == 404) negativeCache.rememberNotFound(runtime, path, negativeToken);
          throw new PypiExceptions.PypiNotFoundException(path);
        }
        return handleUpstreamFailure(runtime, path, cachedIndex, headOnly,
            "Upstream returned " + status, now);
      });
    } catch (Blocked blocked) {
      return reader.serveSnapshot(cachedIndex.orElseThrow(() -> new PypiExceptions.PypiNotFoundException(path)),
          headOnly, path);
    } catch (IOException e) {
      return handleUpstreamFailure(runtime, path, cachedIndex, headOnly,
          "Upstream IO error: " + e.getMessage(), now);
    }
  }

  private static Map<String, Object> indexAttributes(String projectName, boolean withUploadTimes) {
    Map<String, Object> attributes = new LinkedHashMap<>();
    if (projectName != null) attributes.put("name", projectName);
    if (withUploadTimes) attributes.put(UPLOAD_TIMES_ATTRIBUTE, "true");
    return attributes;
  }

  /** Project page from a PEP 691 JSON response; keeps each file's upload time for later filtering. */
  private String transformJsonIndex(String projectName, String contentType, String body) {
    if (contentType == null || !contentType.toLowerCase(java.util.Locale.ROOT).contains("json")) {
      throw new PypiExceptions.BadUpstreamException(
          "Upstream does not provide the PEP 691/700 JSON simple index, so the minimum release age "
              + "cannot be enforced; use an upstream that publishes upload-time (for example pypi.org)");
    }
    List<PypiLink> links;
    try {
      links = PypiIndex.parseJson(body);
    } catch (IOException e) {
      throw new PypiExceptions.BadUpstreamException("Unreadable JSON simple index: " + e.getMessage(), e);
    }
    if (!PypiIndex.validatesForProject(projectName, links)) {
      throw new PypiExceptions.PypiNotFoundException(projectName);
    }
    return PypiIndex.buildProject(
        projectName,
        PypiIndex.rewriteProjectLinks(PypiPaths.normalizeName(projectName), links),
        true);
  }

  // ---- minimum release age -------------------------------------------------------------------

  /** Serves the project page with files younger than the cooldown (or of unknown age) removed. */
  private RepositoryResponse filteredIndex(RepositoryRuntime runtime, String normalized, boolean headOnly) {
    List<PypiLink> links = indexLinksWithUploadTimes(runtime, normalized);
    int minutes = runtime.minimumReleaseAgeMinutesOrDefault();
    Instant now = clock.instant();
    List<PypiLink> kept = links.stream()
        .filter(link -> MinimumReleaseAge.eligible(link.uploadTime(), minutes, now))
        .toList();
    if (kept.isEmpty() && !links.isEmpty()) {
      throw new PypiExceptions.PypiNotFoundException(normalized);
    }
    byte[] html = PypiIndex.buildProject(normalized, kept, false).getBytes(StandardCharsets.UTF_8);
    String etag = sha256(html);
    return RepositoryResponse.bytes(200, html, "text/html", etag, now, headOnly);
  }

  private void enforcePackageAge(RepositoryRuntime runtime, String path) {
    String projectName = PypiPaths.packageNameFromPath(path);
    if (projectName == null || projectName.isBlank()) {
      return; // not a project file path; the normal flow answers 404
    }
    String filename = PypiPaths.fileName(path);
    String rootFilename = filename.endsWith(".asc")
        ? filename.substring(0, filename.length() - 4)
        : filename;
    String normalized = PypiPaths.normalizeName(projectName);
    String key = publishKey(indexIdentity(runtime, normalized), rootFilename);
    Instant published = publishTimes.getIfPresent(key);
    if (published == null) {
      published = uploadTimeFromIndex(runtime, normalized, rootFilename, filename, false);
      if (published == null) {
        // The page lists the file but carries no upload time for it. The stored page can be stale or
        // incomplete (cached before the policy was enabled, another node's state, an interrupted
        // refresh), so reload it from the upstream once before failing closed.
        published = uploadTimeFromIndex(runtime, normalized, rootFilename, filename, true);
        if (published == null) {
          log.warn(
              "PyPI release age: {} lists {} for project {} without an upload time even after "
                  + "reloading the index (pypi.indexPath={}); denying the download",
              runtime.name(), rootFilename, normalized, repositorySettings.get(runtime).indexPath());
        }
      }
    }
    MinimumReleaseAge.require(
        "PyPI file " + rootFilename, published, runtime.minimumReleaseAgeMinutesOrDefault(),
        clock.instant());
  }

  /**
   * Upload time of {@code rootFilename} straight from the project page's own entry (never read back
   * from the node-local cache), or null when the page lists the file without a time.
   *
   * @throws PypiExceptions.PypiNotFoundException when the page does not list the file at all
   */
  private Instant uploadTimeFromIndex(
      RepositoryRuntime runtime, String normalized, String rootFilename, String requestedFilename,
      boolean forceRefresh) {
    PypiLink match = indexLinksWithUploadTimes(runtime, normalized, forceRefresh).stream()
        .filter(link -> rootFilename.equals(link.file()))
        .findFirst()
        .orElseThrow(() -> new PypiExceptions.PypiNotFoundException(requestedFilename));
    return match.uploadTime();
  }

  /** The cached project page (refetched if needed) with every file and its upload time. */
  private List<PypiLink> indexLinksWithUploadTimes(RepositoryRuntime runtime, String normalized) {
    return indexLinksWithUploadTimes(runtime, normalized, false);
  }

  private List<PypiLink> indexLinksWithUploadTimes(
      RepositoryRuntime runtime, String normalized, boolean forceRefresh) {
    RepositoryResponse raw = loadProjectIndex(runtime, normalized, forceRefresh);
    String html;
    try (InputStream body = raw.body()) {
      html = new String(body == null ? new byte[0] : body.readAllBytes(), StandardCharsets.UTF_8);
    } catch (IOException e) {
      throw new PypiExceptions.BadUpstreamException("Failed reading cached index: " + e.getMessage(), e);
    }
    List<PypiLink> links = PypiIndex.parse(html);
    String indexIdentity = indexIdentity(runtime, normalized);
    for (PypiLink link : links) {
      if (link.uploadTime() != null) {
        publishTimes.put(publishKey(indexIdentity, link.file()), link.uploadTime());
      }
    }
    return links;
  }

  /** The raw project page including upload times; a seam so tests can script what a load returns. */
  RepositoryResponse loadProjectIndex(RepositoryRuntime runtime, String normalized, boolean forceRefresh) {
    return getIndexAsset(
        runtime, PypiPaths.indexPath(normalized), normalized, "index", false, true, forceRefresh);
  }

  /**
   * The upstream index a project's upload times are read from: base URL <em>and</em> the separately
   * configurable {@code pypi.indexPath}. Either can be edited without any signal reaching this
   * node-local cache, and a timestamp learned from the former index must never answer for the new
   * one (a warm node would otherwise admit what a cold node, which re-reads the index, rejects).
   */
  private String indexIdentity(RepositoryRuntime runtime, String normalized) {
    return runtime.id() + "|" + upstreamIndexUrl(runtime, normalized);
  }

  private static String publishKey(String indexIdentity, String file) {
    return indexIdentity + "|" + file;
  }

  private static String sha256(byte[] bytes) {
    try {
      return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  private RepositoryResponse fetchAndCachePackage(
      RepositoryRuntime runtime, String path, Download download, Optional<CachedAssetMetadata> cached,
      boolean headOnly, Instant now) {
    String url = download.url();
    String etag = null;
    Instant lastModified = null;
    if (cached.isPresent() && cached.get().blob() != null) {
      Map<String, Object> attrs = cached.get().blob().attributes();
      etag = stringAttr(attrs, "remoteEtag");
      lastModified = instantAttr(attrs, "remoteLastModified");
    }
    HttpRemoteFetcher.Request req = new HttpRemoteFetcher.Request(
        url, etag, lastModified, null, false)
        .withTimeoutProfile(HttpRemoteFetcher.TimeoutProfile.CONTENT)
        .withRepositoryForContent(runtime);
    String negativeToken = negativeCache.captureToken(runtime);
    try {
      return ProgressiveProxyService.fetchPackage(
          streaming, fetcher, req, path, runtime,
          !headOnly && cached.isEmpty() && !path.endsWith(".asc"), download.digest(), null, result -> {
        int status = result.status();
        if (status == 304 && cached.isPresent()) {
          NexusCacheType cacheType = cacheType(path);
          Map<String, Object> attributes = refreshedAttributes(runtime, cached.get(), cacheType, now);
          if (attributes == null) {
            assetDao.touchAssetLastUpdated(cached.get().assetId(), now);
          } else {
            assetDao.touchAssetLastUpdatedAndAttributes(cached.get().assetId(), now, attributes);
          }
          assetMetadataCache.touchVerified(runtime.id(), path, now, attributes);
          proxyStateDao.recordSuccess(runtime.id(), now);
          negativeCache.invalidate(runtime, path);
          return reader.serveSnapshot(cached.get(), headOnly, path);
        }
        if (status >= 200 && status < 300) {
          negativeCache.invalidate(runtime, path);
          PypiAssetWriter.PackageCoordinate coordinate = coordinateFromPackagePath(path);
          String kind = path.endsWith(".asc") ? "package-signature" : "package";
          Map<String, Object> attrs = new LinkedHashMap<>();
          attrs.put("name", coordinate.originalName());
          attrs.put("normalizedName", coordinate.normalizedName());
          attrs.put("version", coordinate.version());
          attrs.put("remoteUrl", url);
          NexusCacheType cacheType = cacheType(path);
          PypiAssetWriter.Stored stored = writer.write(
              runtime,
              blobStorage(runtime),
              requireBlobStore(runtime),
              path,
              result.body(),
              result.contentType(),
              kind,
              coordinate,
              cacheAttributes(runtime, cacheType, now, attrs),
              remoteAttrs(result),
              "proxy",
              ProxyRequestAudit.currentClientIp(),
              !headOnly, download.digest());
          proxyStateDao.recordSuccess(runtime.id(), now);
          return responseFromStored(stored, headOnly);
        }
        if (status == 404 || status == 410) {
          proxyStateDao.recordSuccess(runtime.id(), now);
          if (cached.isPresent()) {
            return reader.serveSnapshot(cached.get(), headOnly, path);
          }
          if (status == 404) negativeCache.rememberNotFound(runtime, path, negativeToken);
          throw new PypiExceptions.PypiNotFoundException(path);
        }
        return handleUpstreamFailure(runtime, path, cached, headOnly,
            "Upstream returned " + status, now);
      });
    } catch (PackageIntegrity.InvalidPackage invalid) {
      if (cached.isPresent()) return reader.serveSnapshot(cached.get(), headOnly, path);
      throw new PypiExceptions.BadUpstreamException(invalid.getMessage(), invalid);
    } catch (Blocked blocked) {
      return reader.serveSnapshot(cached.orElseThrow(() -> new PypiExceptions.PypiNotFoundException(path)),
          headOnly, path);
    } catch (IOException e) {
      return handleUpstreamFailure(runtime, path, cached, headOnly,
          "Upstream IO error: " + e.getMessage(), now);
    }
  }

  private String transformIndex(String kind, String projectName, String html) {
    List<PypiLink> links = PypiIndex.parse(html);
    if ("root-index".equals(kind)) {
      return PypiIndex.buildRoot(PypiIndex.rewriteRootLinks(links));
    }
    if (!PypiIndex.validatesForProject(projectName, links)) {
      throw new PypiExceptions.PypiNotFoundException(projectName);
    }
    return PypiIndex.buildProject(
        projectName,
        PypiIndex.rewriteProjectLinks(PypiPaths.normalizeName(projectName), links));
  }

  private RepositoryResponse responseFromStored(PypiAssetWriter.Stored stored, boolean headOnly) {
    try {
      reader.beforeRead(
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

  record Download(String url, PackageIntegrity.Digest digest) {}

  private Download resolvePackageUrl(RepositoryRuntime runtime, String projectName, String filename)
      throws Blocked {
    if (projectName == null || projectName.isBlank()) {
      throw new PypiExceptions.PypiNotFoundException(filename);
    }
    String upstreamIndexPath = upstreamIndexPath(
        repositorySettings.get(runtime).indexPath(), projectName);
    List<PypiLink> links = fetchRemoteProjectLinks(runtime, projectName, upstreamIndexPath);
    String rootFilename = filename.endsWith(".asc")
        ? filename.substring(0, filename.length() - 4)
        : filename;
    PypiLink match = links.stream()
        .filter(link -> rootFilename.equals(link.file()))
        .findFirst()
        .orElseThrow(() -> new PypiExceptions.PypiNotFoundException(filename));
    return download(RemoteUrlBuilder.repositoryPath(runtime.proxyRemoteUrl(), upstreamIndexPath),
        match.href(), filename.endsWith(".asc"));
  }

  static Download download(URI base, String href, boolean signature) {
    int hashIdx = href.indexOf('#');
    String fragment = hashIdx < 0 ? "" : href.substring(hashIdx + 1);
    String target = hashIdx < 0 ? href : href.substring(0, hashIdx);
    if (signature) {
      // A detached signature is a separate file and never inherits the distribution's hash.
      int query = target.indexOf('?');
      target = query < 0 ? target + ".asc" : target.substring(0, query) + ".asc" + target.substring(query);
    }
    String sha256 = !signature && fragment.regionMatches(true, 0, "sha256=", 0, 7)
        ? fragment.substring(7) : null;
    return new Download(base.resolve(target).toString(), PackageIntegrity.sha256(sha256));
  }

  private List<PypiLink> fetchRemoteProjectLinks(
      RepositoryRuntime runtime, String projectName, String upstreamIndexPath) throws Blocked {
    String path = PypiPaths.indexPath(projectName);
    HttpRemoteFetcher.Request req = HttpRemoteFetcher.Request.get(
        buildRemoteUrl(runtime.proxyRemoteUrl(), upstreamIndexPath))
        .withTimeoutProfile(HttpRemoteFetcher.TimeoutProfile.METADATA)
        .withRepositoryForContent(runtime);
    try {
      return fetcher.fetchWithBodyRetry(req, path, result -> {
        if (result.status() == 404 || result.status() == 410) {
          throw new PypiExceptions.PypiNotFoundException(projectName);
        }
        if (result.status() < 200 || result.status() >= 300) {
          throw new PypiExceptions.BadUpstreamException("Upstream returned " + result.status());
        }
        String body = new String(UpstreamBodyReadException.readAllBytes(result.body()), StandardCharsets.UTF_8);
        List<PypiLink> links = result.contentType() != null
            && result.contentType().toLowerCase(java.util.Locale.ROOT).contains("json")
            ? PypiIndex.parseJson(body) : PypiIndex.parse(body);
        if (!PypiIndex.validatesForProject(projectName, links)) {
          throw new PypiExceptions.PypiNotFoundException(projectName);
        }
        return links;
      });
    } catch (Blocked blocked) {
      throw blocked;
    } catch (IOException e) {
      throw new PypiExceptions.BadUpstreamException("Upstream IO error: " + e.getMessage(), e);
    }
  }

  private RepositoryResponse handleUpstreamFailure(RepositoryRuntime runtime, String path,
      Optional<CachedAssetMetadata> cached, boolean headOnly, String error, Instant now) {
    int failCount = proxyStateDao.loadState(runtime.id())
        .map(ProxyStateDao.ProxyRemoteState::failCount).orElse(0);
    long block = runtime.autoBlockOrDefault()
        ? BACKOFF_SECONDS[Math.min(failCount, BACKOFF_SECONDS.length - 1)]
        : 0;
    log.warn(
        "PyPI proxy upstream request failed: repository={} path={} failCount={} blockSeconds={} error={}",
        runtime.name(), proxyLogValue(path), failCount + 1, block, proxyLogValue(error));
    proxyStateDao.recordFailure(runtime.id(), block, error, now);
    if (cached.isPresent()) return reader.serveSnapshot(cached.get(), headOnly, path);
    throw new PypiExceptions.BadUpstreamException(error);
  }

  private PypiExceptions.BadUpstreamException temporarilyBlocked(
      RepositoryRuntime runtime, String path) {
    if (log.isDebugEnabled()) {
      Optional<ProxyStateDao.ProxyRemoteState> state = proxyStateDao.loadState(runtime.id());
      if (state.isPresent()) {
        ProxyStateDao.ProxyRemoteState blocked = state.orElseThrow();
        log.debug(
            "PyPI proxy request skipped while upstream is blocked: repository={} path={} "
                + "failCount={} blockedUntil={} lastFailureAt={} lastError={}",
            runtime.name(),
            proxyLogValue(path),
            blocked.failCount(),
            blocked.blockedUntil(),
            blocked.lastFailureAt(),
            proxyLogValue(blocked.lastError()));
      } else {
        log.debug(
            "PyPI proxy request skipped while upstream is blocked: repository={} path={} state=unavailable",
            runtime.name(), proxyLogValue(path));
      }
    }
    return new PypiExceptions.BadUpstreamException(
        "Upstream temporarily blocked: " + runtime.proxyRemoteUrl());
  }

  private static String proxyLogValue(String value) {
    if (value == null || value.isBlank()) return "-";
    String normalized = value.replaceAll("[\\p{Cntrl}]", " ");
    return normalized.length() <= 1024 ? normalized : normalized.substring(0, 1024);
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

  private PypiAssetWriter.PackageCoordinate coordinateFromPackagePath(String path) {
    String name = PypiPaths.packageNameFromPath(path);
    String version = PypiPaths.versionFromPath(path);
    String filename = PypiPaths.fileName(path);
    String originalName = name.isBlank() ? PypiPaths.nameFromFilename(filename) : name;
    if (version.isBlank()) {
      version = PypiPaths.versionFromFilename(filename);
    }
    return new PypiAssetWriter.PackageCoordinate(
        originalName, PypiPaths.normalizeName(originalName), version, null);
  }

  private Map<String, String> remoteAttrs(HttpRemoteFetcher.Result result) {
    Map<String, String> attrs = new HashMap<>();
    if (result.etag() != null) attrs.put("remoteEtag", result.etag());
    if (result.lastModified() != null) attrs.put("remoteLastModified", result.lastModified().toString());
    return attrs;
  }

  private Map<String, Object> cacheAttributes(
      RepositoryRuntime runtime,
      NexusCacheType type,
      Instant now,
      Map<String, Object> base) {
    Map<String, Object> attrs = new LinkedHashMap<>(base == null ? Map.of() : base);
    if (cacheController == null) {
      return attrs;
    }
    return NexusLikeCacheInfo.applyToAttributes(attrs, cacheController.current(runtime.id(), type, now));
  }

  private Map<String, Object> refreshedAttributes(
      RepositoryRuntime runtime,
      CachedAssetMetadata snapshot,
      NexusCacheType type,
      Instant now) {
    if (cacheController == null) {
      return null;
    }
    return NexusLikeCacheInfo.applyToAttributes(
        snapshot.attributes() == null ? Map.of() : snapshot.attributes(),
        cacheController.current(runtime.id(), type, now));
  }

  private void ensureProxy(RepositoryRuntime runtime) {
    if (!runtime.isProxy()) {
      throw new IllegalStateException("PypiProxyService called on non-proxy " + runtime.name());
    }
  }

  private BlobStorage blobStorage(RepositoryRuntime runtime) {
    return blobStorageRegistry.forBlobStoreId(requireBlobStore(runtime));
  }

  private long requireBlobStore(RepositoryRuntime runtime) {
    Long id = runtime.blobStoreId();
    if (id == null) {
      throw new IllegalStateException("PyPI proxy " + runtime.name() + " has no blob store assigned");
    }
    return id;
  }

  private static NexusCacheType cacheType(String path) {
    return path != null && path.endsWith(".asc") ? NexusCacheType.METADATA : NexusCacheType.CONTENT;
  }

  private static String buildRemoteUrl(String base, String path) {
    return RemoteUrlBuilder.repositoryPathString(base, path);
  }

  private String upstreamIndexUrl(RepositoryRuntime runtime, String projectName) {
    return buildRemoteUrl(runtime.proxyRemoteUrl(), upstreamIndexPath(
        repositorySettings.get(runtime).indexPath(), projectName));
  }

  private static String upstreamIndexPath(String configured, String projectName) {
    String normalizedProject = projectName == null ? null : PypiPaths.normalizeName(projectName);
    return PypiRemoteIndexPath.upstreamPath(configured, normalizedProject);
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
}
