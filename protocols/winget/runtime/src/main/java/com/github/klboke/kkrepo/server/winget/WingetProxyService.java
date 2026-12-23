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

  /** Sanity cap on upstream search pages consumed for one client request. */
  private static final int MAX_UPSTREAM_PAGES = 10;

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
        hosted.cache(runtime, fetched);
      }
      return WingetManifests.filter(fetched, packageVersion, channel);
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

  /**
   * Aggregates the upstream pages needed to satisfy the client's {@code MaximumResults}, then
   * returns them as one page with no continuation token. The upstream reference pages its search
   * results with a JSON {@code ContinuationToken} property that Microsoft's client echoes back as
   * a request header; the proxy forwards that opaque token on each next upstream request, so
   * packages on later upstream pages stay visible instead of being truncated after page one.
   *
   * <p>{@code limit} is the client-supplied total limit: {@code null} means the client omitted
   * {@code MaximumResults}, and the proxy then follows every upstream page (bounded only by
   * {@link #MAX_UPSTREAM_PAGES}) instead of stopping at the default page size. An upstream 204 is
   * the WinGet REST contract's "success, no matches" and returns an empty page before any cache
   * fallback.
   */
  public WingetSearchPage search(
      RepositoryRuntime runtime, WingetSearchRequest request, byte[] requestBody, Integer limit) {
    String url = base(runtime) + "/" + WingetProtocol.UPSTREAM_MANIFEST_SEARCH_PATH;
    List<WingetPackage> packages = new ArrayList<>();
    java.util.Set<String> identifiers = new java.util.LinkedHashSet<>();
    String upstreamToken = null;
    int pages = 0;
    try {
      while (true) {
        HttpRemoteFetcher.Request remote = new HttpRemoteFetcher.Request(
            url, null, null, null, HttpRemoteFetcher.TimeoutProfile.METADATA, false,
            runtime.name(), "WINGET")
            .withRepositoryForContent(runtime)
            .withAccept(WingetProtocol.MEDIA_TYPE)
            .withBody(WingetProtocol.MEDIA_TYPE, requestBody);
        if (upstreamToken != null) {
          remote = remote.withExtraHeaders(java.util.Map.of("ContinuationToken", upstreamToken));
        }
        try (HttpRemoteFetcher.Result result = fetcher.fetch(remote)) {
          if (result.status() == 404) {
            if (pages == 0) {
              return WingetSearchPage.empty();
            }
            break;
          }
          if (result.status() < 200 || result.status() >= 300) {
            throw WingetException.upstream("WinGet upstream search returned HTTP " + result.status());
          }
          // 204 is a successful search with no matches: return before parsing an empty body and
          // before treating it as an upstream failure that would trigger the stale-cache fallback.
          if (result.status() == 204) {
            if (pages == 0) {
              return WingetSearchPage.empty();
            }
            break;
          }
          byte[] body = WingetJson.readBody(result.body());
          JsonNode root = mapper.readTree(body);
          // Unstable upstream pagination can repeat a package across pages; the client contract
          // expects distinct identifiers.
          for (WingetPackage pkg : WingetJson.packages(root)) {
            if (identifiers.add(pkg.packageIdentifier().toLowerCase(java.util.Locale.ROOT))) {
              packages.add(pkg);
            }
          }
          String next = root.path("ContinuationToken").asText(null);
          upstreamToken = next == null || next.isBlank() || next.equals(upstreamToken)
              ? null : next;
        }
        pages++;
        if (upstreamToken == null || pages >= MAX_UPSTREAM_PAGES) {
          break;
        }
        if (limit != null && packages.size() >= limit) {
          break;
        }
      }
      return new WingetSearchPage(limited(packages, limit), null);
    } catch (IOException | RuntimeException failure) {
      log.warn("WinGet proxy search failed; trying cached manifests: {}", failure.toString());
      // Pages fetched before the failure are fresh results: serve them rather than falling back
      // to the stale cache. The cache only covers a failure before the first page.
      if (pages > 0 && !packages.isEmpty()) {
        return new WingetSearchPage(limited(packages, limit), null);
      }
      WingetSearchPage cached = searchCache(runtime, request, limit);
      if (!cached.packages().isEmpty()) {
        return new WingetSearchPage(cached.packages(), null);
      }
      if (failure instanceof WingetException winget) throw winget;
      throw WingetException.upstream("WinGet upstream search is unavailable");
    }
  }

  private WingetSearchPage searchCache(
      RepositoryRuntime runtime, WingetSearchRequest request, Integer limit) {
    if (limit != null) {
      return hosted.searchCached(runtime, request, limit);
    }
    // An unbounded client search must be able to see the whole cached catalog, so page through
    // the hosted store the same way a hosted repository does.
    List<WingetPackage> cached = new ArrayList<>();
    java.util.Set<String> identifiers = new java.util.LinkedHashSet<>();
    int offset = 0;
    for (int page = 0; page < MAX_UPSTREAM_PAGES; page++) {
      WingetSearchPage batch = hosted.search(runtime, request, offset,
          WingetSearchRequest.DEFAULT_MAXIMUM_RESULTS);
      for (WingetPackage pkg : batch.packages()) {
        if (identifiers.add(pkg.packageIdentifier().toLowerCase(java.util.Locale.ROOT))) {
          cached.add(pkg);
        }
      }
      if (batch.nextOffset() == null) {
        break;
      }
      offset = batch.nextOffset();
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
      if (result.status() == 404) {
        throw WingetException.notFound("Package manifest not found: " + packageIdentifier);
      }
      if (result.status() < 200 || result.status() >= 300) {
        throw WingetException.upstream("WinGet upstream returned HTTP " + result.status());
      }
      JsonNode root = mapper.readTree(WingetJson.readBody(result.body()));
      WingetManifest manifest = parser.parse(WingetJson.data(root));
      if (!manifest.packageIdentifier().equalsIgnoreCase(packageIdentifier)) {
        throw WingetException.upstream(
            "WinGet upstream returned a manifest for a different package identifier");
      }
      return manifest;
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
