package com.github.klboke.kkrepo.server.winget;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.klboke.kkrepo.persistence.jdbc.api.WingetDao;
import com.github.klboke.kkrepo.protocol.winget.WingetException;
import com.github.klboke.kkrepo.protocol.winget.WingetManifest;
import com.github.klboke.kkrepo.protocol.winget.WingetManifestParser;
import com.github.klboke.kkrepo.protocol.winget.WingetPackage;
import com.github.klboke.kkrepo.protocol.winget.WingetProtocol;
import com.github.klboke.kkrepo.protocol.winget.WingetSearchRequest;
import com.github.klboke.kkrepo.server.runtime.proxy.HttpRemoteFetcher;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/** Read-through WinGet proxy. Upstream manifests are cached in the shared metadata store. */
@Service
public class WingetProxyService {
  private static final Logger log = LoggerFactory.getLogger(WingetProxyService.class);

  /** Upstream search pages consumed for one client request before returning a cursor. */
  static final int MAX_UPSTREAM_PAGES = 10;

  private final WingetDao dao;
  private final WingetHostedService hosted;
  private final HttpRemoteFetcher fetcher;
  private final ObjectMapper mapper;
  private final WingetManifestParser parser = new WingetManifestParser();

  public WingetProxyService(
      WingetDao dao, WingetHostedService hosted, HttpRemoteFetcher fetcher, ObjectMapper mapper) {
    this.dao = dao;
    this.hosted = hosted;
    this.fetcher = fetcher;
    this.mapper = mapper;
  }

  public WingetManifest manifest(
      RepositoryRuntime runtime, String packageIdentifier, String packageVersion, String channel) {
    List<WingetDao.ManifestRecord> cached = dao.listByPackage(runtime.id(), packageIdentifier);
    if (!cached.isEmpty() && fresh(cached, runtime.contentMaxAgeMinutesOrDefault())) {
      return WingetManifests.filter(
          hosted.manifestFromRows(packageIdentifier, cached, packageVersion, channel),
          packageVersion, channel);
    }
    boolean filtered = (packageVersion != null && !packageVersion.isBlank())
        || (channel != null && !channel.isBlank());
    try {
      WingetManifest fetched = fetchManifest(runtime, packageIdentifier, packageVersion, channel);
      if (!filtered) {
        cache(runtime, fetched);
      }
      return WingetManifests.filter(fetched, packageVersion, channel);
    } catch (WingetUpstreamAbsent absent) {
      // The upstream explicitly reported the package absent: never fall back to stale cache.
      // Invalidate the cache state the answer covers; a version-filtered miss must not discard
      // unrelated versions.
      invalidateAbsent(runtime, packageIdentifier, packageVersion, channel, filtered);
      throw WingetException.notFound("Package manifest not found: " + packageIdentifier);
    } catch (IOException | RuntimeException failure) {
      if (!cached.isEmpty()) {
        log.warn("Serving stale WinGet proxy cache for {} after upstream failure: {}",
            packageIdentifier, failure.toString());
        return WingetManifests.filter(
            hosted.manifestFromRows(packageIdentifier, cached, packageVersion, channel),
            packageVersion, channel);
      }
      if (failure instanceof WingetException winget) throw winget;
      throw WingetException.upstream("WinGet upstream is unavailable");
    }
  }

  private void invalidateAbsent(
      RepositoryRuntime runtime, String packageIdentifier, String packageVersion,
      String channel, boolean filtered) {
    try {
      if (filtered) {
        if (packageVersion != null && !packageVersion.isBlank()) {
          dao.deleteVersion(runtime.id(), packageIdentifier, packageVersion, channel);
        } else if (channel != null && !channel.isBlank()) {
          // A channel-only absence removes exactly the absent channel's rows: serving them
          // again after an upstream hiccup would resurrect a version the source no longer
          // has, while rows of other channels stay untouched.
          dao.deleteChannel(runtime.id(), packageIdentifier, channel);
        }
      } else {
        dao.deletePackage(runtime.id(), packageIdentifier);
      }
    } catch (RuntimeException failure) {
      log.warn("WinGet proxy could not invalidate cache state for {}: {}",
          packageIdentifier, failure.toString());
    }
  }

  /**
   * The upstream answer is valid even when it cannot be stored: replicas caching the same package
   * concurrently can hit the unique key or a deadlock, which must not fail the client's read.
   */
  private void cache(RepositoryRuntime runtime, WingetManifest fetched) {
    try {
      hosted.cache(runtime, fetched);
    } catch (RuntimeException failure) {
      log.warn("WinGet proxy could not cache {}: {}",
          fetched.packageIdentifier(), failure.toString());
    }
  }

  /**
   * Aggregates the upstream pages needed to satisfy the client's {@code MaximumResults} into one
   * page, resuming at {@code start} when the client continues an earlier search. The upstream
   * reference pages its search
   * results with a JSON {@code ContinuationToken} property that Microsoft's client echoes back as
   * a request header; the proxy forwards that opaque token on each next upstream request, so
   * packages on later upstream pages stay visible instead of being truncated after page one.
   *
   * <p>{@code limit} is the client-supplied total limit: {@code null} means the client omitted
   * {@code MaximumResults}, and the proxy then follows every upstream page instead of stopping at
   * the default page size. When the limit cuts a response short inside an upstream page, the
   * cursor keeps the unconsumed remainder of that page (the page's own token plus the number of
   * its leading packages already emitted), so the tail of a page — including the final upstream
   * page — is never dropped. After {@link #MAX_UPSTREAM_PAGES} pages the response carries a
   * cursor holding the next upstream token, so a large catalog is never truncated. An upstream
   * 204 is the WinGet REST contract's "success, no matches" and returns an empty page before any
   * cache fallback.
   */
  public WingetSearchPage search(
      RepositoryRuntime runtime, WingetSearchRequest request, byte[] requestBody,
      WingetSearchCursor start, Integer limit) {
    String url = base(runtime) + "/" + WingetProtocol.UPSTREAM_MANIFEST_SEARCH_PATH;
    List<WingetPackage> packages = new ArrayList<>();
    java.util.Set<String> identifiers = new java.util.LinkedHashSet<>();
    String upstreamToken = start.upstreamToken();
    int skip = start.pageSkip();
    java.util.Set<String> usedTokens = new java.util.HashSet<>();
    int pages = 0;
    try {
      while (true) {
        String pageToken = upstreamToken;
        HttpRemoteFetcher.Request remote = new HttpRemoteFetcher.Request(
            url, null, null, null, HttpRemoteFetcher.TimeoutProfile.METADATA, false,
            runtime.name(), "WINGET")
            .withRepositoryForContent(runtime)
            .withAccept(WingetProtocol.MEDIA_TYPE)
            .withBody(WingetProtocol.MEDIA_TYPE, requestBody);
        if (pageToken != null) {
          usedTokens.add(pageToken);
          remote = remote.withExtraHeaders(java.util.Map.of("ContinuationToken", pageToken));
        }
        try (HttpRemoteFetcher.Result result = fetcher.fetch(remote)) {
          if (result.status() == 404) {
            if (pages == 0 && skip == 0) {
              return WingetSearchPage.empty();
            }
            // The upstream answered this page definitively: no further results exist, so no
            // cursor may leak from an earlier page.
            upstreamToken = null;
            break;
          }
          if (result.status() < 200 || result.status() >= 300) {
            throw WingetException.upstream("WinGet upstream search returned HTTP " + result.status());
          }
          // 204 is a successful search with no matches: return before parsing an empty body and
          // before treating it as an upstream failure that would trigger the stale-cache fallback.
          if (result.status() == 204) {
            if (pages == 0 && skip == 0) {
              return WingetSearchPage.empty();
            }
            upstreamToken = null;
            break;
          }
          byte[] body = upstreamBody(result);
          JsonNode root = mapper.readTree(body);
          // Unstable upstream pagination can repeat a package across pages; the client contract
          // expects distinct identifiers.
          List<WingetPackage> pagePackages = WingetJson.packages(root);
          // Positions of this page already emitted by an earlier response (the incoming cursor's
          // skip) stay consumed: the remainder is resumed positionally, duplicates included.
          int appliedSkip = skip;
          if (skip > 0) {
            // Resume position inside the page addressed by the cursor: drop the packages the
            // earlier response already emitted, then continue normally from this page's tail.
            if (skip >= pagePackages.size()) {
              skip -= pagePackages.size();
              pagePackages = List.of();
            } else {
              pagePackages = pagePackages.subList(skip, pagePackages.size());
              skip = 0;
            }
          }
          int unconsumed = 0;
          int consumed = 0;
          for (WingetPackage pkg : pagePackages) {
            if (limit != null && packages.size() >= limit) {
              unconsumed++;
              continue;
            }
            consumed++;
            if (identifiers.add(pkg.packageIdentifier().toLowerCase(java.util.Locale.ROOT))) {
              packages.add(pkg);
            }
          }
          String next = root.path("ContinuationToken").asText(null);
          upstreamToken = next == null || next.isBlank() || usedTokens.contains(next)
              ? null : next;
          if (limit != null && packages.size() >= limit && unconsumed > 0) {
            // The response is full but this page still holds candidates: keep a resumable
            // position inside the page instead of dropping its remainder. The position counts
            // every evaluated package of the page, duplicates included, so a repeated page is
            // skipped exactly up to the first package this response did not emit.
            return new WingetSearchPage(limited(packages, limit),
                WingetSearchCursor.upstreamSkip(appliedSkip + consumed, pageToken));
          }
        }
        pages++;
        if (upstreamToken == null || (limit != null && packages.size() >= limit)) {
          break;
        }
        if (pages >= MAX_UPSTREAM_PAGES) {
          return new WingetSearchPage(packages, WingetSearchCursor.upstream(upstreamToken));
        }
      }
      // MaximumResults bounds one response, not the whole search: while the upstream still has a
      // page, the response carries its token so the client can continue.
      return new WingetSearchPage(limited(packages, limit),
          upstreamToken != null ? WingetSearchCursor.upstream(upstreamToken) : null);
    } catch (IOException | RuntimeException failure) {
      log.warn("WinGet proxy search failed; trying cached manifests: {}", failure.toString());
      // Pages fetched before the failure are fresh results: serve them rather than falling back
      // to the stale cache. The cache only covers a failure before the first page.
      if (pages > 0 && !packages.isEmpty()) {
        return new WingetSearchPage(limited(packages, limit), null);
      }
      WingetSearchPage cached = searchCache(runtime, request, start, limit);
      if (cached != null && (!cached.packages().isEmpty() || start.cacheOffset() >= 0)) {
        // The cached catalog carries the remaining position (a cache offset cursor), so a
        // continuation request resumes where the fallback page stopped instead of restarting
        // at the first match — on this replica or on another one.
        return cached;
      }
      if (failure instanceof WingetException winget) throw winget;
      throw WingetException.upstream("WinGet upstream search is unavailable");
    }
  }

  /**
   * Searches the cached catalog when the upstream is unreachable. A fresh search starts at the
   * first match and pages with a cache-offset cursor while more cached results remain; a
   * continuation of an earlier fallback page resumes at the offset that cursor carries. A cursor
   * that names an upstream position cannot be translated into cache positions, so it is not
   * fallback-paged — the caller reports the upstream failure instead of an answer that would
   * silently restart the member's catalog.
   */
  private WingetSearchPage searchCache(
      RepositoryRuntime runtime, WingetSearchRequest request,
      WingetSearchCursor start, Integer limit) {
    boolean cacheMode = start.cacheOffset() >= 0;
    if (!cacheMode && (start.upstreamToken() != null || start.pageSkip() != 0)) {
      return null;
    }
    int offset = cacheMode ? start.cacheOffset() : 0;
    if (limit != null) {
      WingetSearchPage page = hosted.search(runtime, request, offset, limit);
      WingetSearchCursor next = page.next() == null
          ? null : WingetSearchCursor.cacheOffset(page.next().offset());
      return new WingetSearchPage(page.packages(), next);
    }
    // An unbounded client search must be able to see the whole cached catalog, so page through
    // the hosted store the same way a hosted repository does.
    List<WingetPackage> cached = new ArrayList<>();
    WingetSearchCursor cursor = WingetSearchCursor.offset(offset);
    while (cursor != null) {
      WingetSearchPage batch = hosted.search(runtime, request, cursor.offset(),
          WingetSearchRequest.MAXIMUM_RESULTS_LIMIT);
      cached.addAll(batch.packages());
      cursor = batch.next();
    }
    return new WingetSearchPage(cached, null);
  }

  private static List<WingetPackage> limited(List<WingetPackage> packages, Integer limit) {
    if (limit == null || packages.size() <= limit) {
      return packages;
    }
    return packages.subList(0, limit);
  }

  private WingetManifest fetchManifest(
      RepositoryRuntime runtime, String packageIdentifier, String packageVersion, String channel)
      throws IOException {
    StringBuilder url = new StringBuilder(base(runtime))
        .append('/').append(WingetProtocol.UPSTREAM_PACKAGE_MANIFESTS_PATH)
        .append('/').append(encode(packageIdentifier));
    List<String> query = new ArrayList<>();
    if (packageVersion != null && !packageVersion.isBlank()) {
      query.add("Version=" + encode(packageVersion));
    }
    if (channel != null && !channel.isBlank()) {
      query.add("Channel=" + encode(channel));
    }
    if (!query.isEmpty()) {
      url.append('?').append(String.join("&", query));
    }
    HttpRemoteFetcher.Request remote = new HttpRemoteFetcher.Request(
        url.toString(), null, null, null, HttpRemoteFetcher.TimeoutProfile.METADATA, false,
        runtime.name(), "WINGET")
        .withRepositoryForContent(runtime)
        .withAccept(WingetProtocol.MEDIA_TYPE);
    try (HttpRemoteFetcher.Result result = fetcher.fetch(remote)) {
      // WinGet clients read 204 like 404: the source has no manifest for this identifier.
      if (result.status() == 404 || result.status() == 204) {
        throw new WingetUpstreamAbsent();
      }
      if (result.status() < 200 || result.status() >= 300) {
        throw WingetException.upstream("WinGet upstream returned HTTP " + result.status());
      }
      WingetManifest manifest = parseUpstream(mapper.readTree(upstreamBody(result)));
      if (!manifest.packageIdentifier().equalsIgnoreCase(packageIdentifier)) {
        throw WingetException.upstream(
            "WinGet upstream returned a manifest for a different package identifier");
      }
      return manifest;
    }
  }

  /** An invalid upstream manifest is an upstream failure, not a bad client request. */
  private WingetManifest parseUpstream(JsonNode root) {
    try {
      return parser.parse(WingetJson.data(root));
    } catch (WingetException invalid) {
      throw WingetException.upstream(
          "WinGet upstream returned an invalid manifest: " + invalid.getMessage());
    }
  }

  private static byte[] upstreamBody(HttpRemoteFetcher.Result result) throws IOException {
    try {
      return WingetJson.readBody(result.body());
    } catch (WingetException tooLarge) {
      throw WingetException.upstream("WinGet upstream response exceeds the size limit");
    }
  }

  private static boolean fresh(List<WingetDao.ManifestRecord> rows, int ttlMinutes) {
    Instant newest = rows.stream()
        .map(WingetDao.ManifestRecord::updatedAt)
        .max(Instant::compareTo)
        .orElse(Instant.EPOCH);
    return newest.plusSeconds(Math.max(0, ttlMinutes) * 60L).isAfter(Instant.now());
  }

  /**
   * The configured remote URL is the WinGet source URL a client would use as its source, so the
   * protocol endpoints are appended to it as-is: a source of {@code https://example.test/catalog}
   * is queried at {@code https://example.test/catalog/packageManifests/{id}}, and a source already
   * ending in {@code /api} keeps its layout.
   */
  private static String base(RepositoryRuntime runtime) {
    String remote = runtime.proxyRemoteUrl();
    if (remote == null || remote.isBlank()) {
      throw WingetException.unavailable("WinGet proxy remote URL is not configured");
    }
    return remote.endsWith("/") ? remote.substring(0, remote.length() - 1) : remote;
  }

  private static String encode(String value) {
    return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
  }
}
