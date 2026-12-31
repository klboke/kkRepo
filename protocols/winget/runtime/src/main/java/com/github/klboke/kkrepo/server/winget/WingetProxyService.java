package com.github.klboke.kkrepo.server.winget;

import static com.github.klboke.kkrepo.protocol.winget.WingetProtocol.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.github.klboke.kkrepo.cache.SharedCache;
import java.time.Duration;
import com.github.klboke.kkrepo.protocol.winget.WingetManifest;
import com.github.klboke.kkrepo.protocol.winget.WingetSearch;
import com.github.klboke.kkrepo.server.coordination.FencedLeaseManager.Lease;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import com.github.klboke.kkrepo.server.runtime.metrics.KkRepoMetrics;
import com.github.klboke.kkrepo.server.runtime.proxy.HttpRemoteFetcher;
import com.github.klboke.kkrepo.server.runtime.proxy.HttpRemoteFetcher.Request;
import com.github.klboke.kkrepo.server.runtime.proxy.HttpRemoteFetcher.Result;
import com.github.klboke.kkrepo.server.runtime.proxy.HttpRemoteFetcher.TimeoutProfile;
import com.github.klboke.kkrepo.server.runtime.proxy.ProxyNegativeCache;
import java.io.IOException;
import com.github.klboke.kkrepo.server.runtime.RepositoryResponse;
import com.github.klboke.kkrepo.server.blob.TempBlobFiles;
import com.github.klboke.kkrepo.protocol.winget.WingetInstaller;
import com.github.klboke.kkrepo.protocol.winget.WingetResource;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Set;
import java.util.function.Function;
import org.springframework.stereotype.Service;
import org.springframework.web.util.UriUtils;

@Service
public class WingetProxyService {
  private final HttpRemoteFetcher http;
  private final WingetAssets assets;
  private final SharedCache cache;
  private final ProxyNegativeCache negatives;
  private final KkRepoMetrics metrics;
  private final WingetFetch fills;

  public WingetProxyService(HttpRemoteFetcher http, WingetAssets assets, SharedCache cache, ProxyNegativeCache negatives,
      KkRepoMetrics metrics, WingetFetch fills) {
    this.http = http;
    this.assets = assets;
    this.cache = cache;
    this.negatives = negatives;
    this.metrics = metrics;
    this.fills = fills;
  }

  static String digest(String value) {
    try {
      return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
          .digest(value.getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  static Failure unavailable() { return new Failure(502, "WinGet source unavailable or incompatible"); }
  static Failure budget() { return new Failure(503, "WinGet query budget exceeded. Narrow the search."); }

  private static String encode(String value) {
    return UriUtils.encode(value, StandardCharsets.UTF_8);
  }

  private static Request request(RepositoryRuntime repo, String path) {
    return Request.get(repo.proxyRemoteUrl().replaceFirst("/+$", "") + "/" + path)
        .withRepository(repo).withAccept("application/json");
  }

  public void discover(RepositoryRuntime repo, String revision) {
    metadata(repo, revision, "", null, null, "information", false, data -> {
      text(data, "SourceIdentifier", 256);
      boolean common = false;
      for (var version : data.path("ServerSupportedVersions")) if (VERSION.equals(version.asText())) common = true;
      if (!common || data.hasNonNull("SourceAgreements")
          || !data.path("RequiredPackageMatchFields").isEmpty() || !data.path("RequiredQueryParameters").isEmpty()
          || (data.hasNonNull("Authentication") && !"none".equalsIgnoreCase(
              data.path("Authentication").path("AuthenticationType").asText()))) throw unavailable();
      for (var field : data.path("UnsupportedPackageMatchFields")) {
        if (!Set.of("Market", "NormalizedPackageNameAndPublisher").contains(field.asText())) throw unavailable();
      }
      for (var param : data.path("UnsupportedQueryParameters")) {
        if (!param.asText().equals("Channel")) throw unavailable();
      }
      return data;
    });
  }

  public ObjectNode manifest(RepositoryRuntime repo, String revision, String id, String version, String market) {
    return manifest(repo, revision, id, version, market, false);
  }

  private ObjectNode manifest(RepositoryRuntime repo, String revision, String id, String version, String market,
      boolean revalidate) {
    String path = "packageManifests/" + encode(id) + (version == null ? "" : "?Version=" + encode(version))
        + (market == null ? "" : (version == null ? "?" : "&") + "Market=" + market);
    return metadata(repo, revision, id, version, market, path, revalidate, data -> {
      String returned = WingetManifest.validate(data, false, false);
      if (!key(id).equals(key(returned))) throw unavailable();
      return WingetManifest.select(data, version, market);
    });
  }

  private ObjectNode metadata(RepositoryRuntime repo, String revision, String id, String version, String market, String path,
      boolean revalidate, Function<ObjectNode, ObjectNode> validate) {
    String cacheKey = digest(repo.id() + "\n" + revision + "\n" + VERSION + "\n" + repo.proxyRemoteUrl() + "\n" + path);
    int minutes = repo.metadataMaxAgeMinutesOrDefault();
    String negativePath = "winget/" + cacheKey;
    boolean discovery = id.isEmpty();
    if (minutes != 0 && discovery && cache.getString("winget-information", cacheKey).isPresent()) return null;
    if (minutes != 0 && !discovery) {
      class Lookup {
        WingetAssets.Cached prior;

        WingetAssets.Cached hit() {
          // Null means unresolved to the lease manager. A confirmed miss completes
          // this lookup too, including after another caller filled the per-node cache.
          if (!revalidate && negatives.isNotFoundCached(repo, negativePath)) {
            return new WingetAssets.Cached(null, null, 0, 0);
          }
          prior = assets.cached(repo.id(), id, version, market, cacheKey);
          if (revalidate || prior == null || prior.expiresAt() <= System.currentTimeMillis()) return null;
          metrics.recordProxyCacheEvent(repo, "hit");
          return prior;
        }
      }
      var lookup = new Lookup();
      var hit = lookup.hit();
      if (hit != null) return hit.data();
      return fills.fill(repo.id(), "winget-manifest/" + cacheKey, lookup::hit,
          lease -> fetchMetadata(repo, revision, id, version, market, path, validate, cacheKey, lookup.prior, lease),
          result -> result.ttlSeconds() == 0,
          () -> fetchMetadata(repo, revision, id, version, market, path, validate, cacheKey, null, null)).data();
    }
    return fetchMetadata(repo, revision, id, version, market, path, validate, cacheKey, null, null).data();
  }

  private WingetAssets.Cached fetchMetadata(RepositoryRuntime repo, String revision, String id, String version, String market,
      String path, Function<ObjectNode, ObjectNode> validate, String cacheKey, WingetAssets.Cached prior, Lease lease) {
    int minutes = repo.metadataMaxAgeMinutesOrDefault();
    boolean discovery = id.isEmpty();
    String negativePath = "winget/" + cacheKey;
    if (!id.isEmpty()) metrics.recordProxyCacheEvent(repo, minutes == 0 ? "bypass" : "miss");
    var req = request(repo, path).withTimeoutProfile(TimeoutProfile.METADATA);
    if (prior != null && prior.validator() != null) req = req.withConditional(prior.validator(), null);
    var negativeToken = negatives.captureToken(repo);
    WingetAssets.Cached fresh;
    ObjectNode data;
    try (var response = http.fetchRest(req, VERSION, null)) {
      String etag = response.etag();
      long ttl = minutes < 0 ? 31536000L : minutes * 60L;
      if (response.status() == 304 && prior != null && prior.validator() != null) {
        if (etag != null && !etag.equals(prior.validator())) throw unavailable();
        etag = prior.validator();
        data = prior.data();
        if (response.header("Cache-Control") == null) ttl = Math.min(ttl, prior.ttlSeconds());
      } else if (!id.isEmpty() && (response.status() == 204 || response.status() == 404)) {
        data = null;
      } else {
        var body = response(response, MAX_BYTES);
        if (!body.path("Data").isObject() || !body.path("ContinuationToken").asText("").isEmpty()) throw unavailable();
        data = validate.apply((ObjectNode) body.get("Data"));
      }
      if (data == null) {
        ttl = Math.min(ttl, negatives.effectiveTtlMinutes(repo) * 60L);
        etag = null;
      }
      ttl = lifetime(response, ttl, repo.respectUpstreamCacheControl());
      if (etag != null && (etag.length() > 512 || etag.isBlank() || etag.contains("\""))) etag = null;
      fresh = new WingetAssets.Cached(data, etag, ttl,
          System.currentTimeMillis() + ttl * 1000);
    } catch (IOException | RuntimeException e) {
      throw unavailable();
    }
    if (minutes != 0 && discovery && fresh.ttlSeconds() > 0) {
      cache.putString("winget-information", cacheKey, "ok", Duration.ofSeconds(fresh.ttlSeconds()));
    } else if (lease != null) {
      if (market != null && data != null && fresh.ttlSeconds() > 0) {
        primeFullManifest(repo, revision, id, version, data);
      }
      assets.publish(lease, repo, revision, id, version, market, cacheKey, fresh);
      if (data == null && fresh.ttlSeconds() > 0) {
        negatives.rememberNotFound(repo, negativePath, negativeToken, Duration.ofSeconds(fresh.ttlSeconds()));
      } else negatives.invalidate(repo, negativePath);
    }
    return fresh;
  }

  /** A market-first request may need one unfiltered lookup, only when filling the market cache. */
  private void primeFullManifest(RepositoryRuntime repo, String revision, String id, String version, ObjectNode market) {
    var eligible = WingetInstaller.files(market).stream()
        .filter(file -> installerRequest(repo, file) != null).toList();
    if (eligible.isEmpty() || assets.availableInstallers(repo, eligible).size() == eligible.size()) return;
    try {
      // A fresh market response can include versions published after the last unfiltered
      // lookup. Revalidate that lookup once, even if its old batch has not expired.
      manifest(repo, revision, id, version, null, true);
    } catch (Failure failure) {
      // A valid market response can still use its publisher URLs if the full lookup fails.
      if (failure.status != 502) throw failure;
    }
  }

  /** Apply the same remote-origin and redirect rules as the other package clients. */
  static Request installerRequest(RepositoryRuntime repo, WingetInstaller entry) {
    var uri = java.net.URI.create(entry.url());
    if (uri.getFragment() != null || !uri.normalize().equals(uri)) return null;
    String source = repo.proxyRemoteUrl().replaceFirst("/+$", "") + "/";
    if (uri.getRawQuery() != null) {
      // A kkRepo group binds its installer to the selected digest. Accept only that
      // exact download path on the configured source, never arbitrary query URLs.
      String prefix = source + UriUtils.encodePath(entry.path(), StandardCharsets.UTF_8) + "?sha256=";
      if (!entry.url().startsWith(prefix)
          || !entry.sha256().equalsIgnoreCase(entry.url().substring(prefix.length()))) return null;
    }
    if (!entry.url().startsWith(source) && !"https".equalsIgnoreCase(uri.getScheme())) return null;
    try {
      return Request.get(entry.url()).withTimeoutProfile(TimeoutProfile.CONTENT).withRepositoryRedirectBoundary(repo);
    } catch (IllegalArgumentException | com.github.klboke.kkrepo.server.runtime.security.SecurityValidationException denied) {
      return null;
    }
  }

  RepositoryResponse installer(RepositoryRuntime repo, WingetInstaller entry, boolean head) {
    Request request = installerRequest(repo, entry);
    if (request == null) throw WingetResource.missing();
    String token = assets.contentGeneration(repo);
    int minutes = repo.contentMaxAgeMinutesOrDefault();
    if (minutes == 0) return fetchInstaller(repo, entry, head, request, token, null);
    if (assets.freshFile(repo, entry, token)) return assets.downloadInstaller(repo, entry, head);
    String key = "winget-installer/" + digest(token + "\n" + entry.path() + "\n" + entry.sha256());
    return fills.fill(repo.id(), key,
        () -> assets.freshFile(repo, entry, token) ? assets.downloadInstaller(repo, entry, head) : null,
        lease -> fetchInstaller(repo, entry, head, request, token, lease));
  }

  private RepositoryResponse fetchInstaller(RepositoryRuntime repo, WingetInstaller entry, boolean head,
      Request request, String token, Lease lease) {
    int minutes = repo.contentMaxAgeMinutesOrDefault();
    try (var response = http.fetch(request)) {
      if (response.status() != 200) throw unavailable();
      long ttl = lifetime(response, minutes < 0 ? 31536000L : minutes * 60L, repo.respectUpstreamCacheControl());
      if (ttl == 0 && lease != null) lease.close(); // Private bytes cannot satisfy other callers.
      var upload = assets.stage(repo, response.body());
      boolean temporary = false;
      try {
        if (!entry.sha256().equalsIgnoreCase(upload.digests().sha256())) {
          throw new Failure(502, "Upstream installer SHA-256 mismatch");
        }
        if (ttl == 0) {
          if (head) return RepositoryResponse.noBody(200, upload.digests().size(), "application/octet-stream", null, null);
          var stream = TempBlobFiles.openDeleteOnClose(upload.file());
          temporary = true;
          return RepositoryResponse.ok(stream, upload.digests().size(), "application/octet-stream", null, null)
              .withHeader("Cache-Control", "no-store");
        }
        try (var prepared = assets.prepare(repo, entry.path(), upload)) {
          assets.cacheFile(lease, repo, token, entry, prepared, ttl);
        }
      } finally {
        if (!temporary) TempBlobFiles.deleteQuietly(upload.file());
      }
    } catch (IOException failure) {
      throw unavailable();
    }
    return assets.downloadInstaller(repo, entry, head);
  }

  private static long lifetime(Result response, long seconds, boolean respectUpstream) {
    String controls = response.header("Cache-Control");
    if (response.header("Vary") != null && response.header("Vary").contains("*")) return 0;
    // Never share a private representation, even when the operator chooses repository freshness.
    if (!respectUpstream) {
      if (controls != null) {
        for (String directive : controls.split(",")) {
          if ("private".equalsIgnoreCase(directive.split("=", 2)[0].trim())) return 0;
        }
      }
      return seconds;
    }
    if (response.header("Expires") != null && (controls == null
        || !controls.toLowerCase(Locale.ROOT).contains("max-age"))) {
      try {
        long expiry = java.time.ZonedDateTime.parse(response.header("Expires"),
            java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME).toEpochSecond();
        seconds = Math.min(seconds, Math.max(0, expiry - java.time.Instant.now().getEpochSecond()));
      } catch (java.time.DateTimeException invalid) {
        return 0;
      }
    }
    if (controls != null) {
      for (String directive : controls.toLowerCase(Locale.ROOT).split(",")) {
        String[] pair = directive.trim().split("=", 2);
        switch (pair[0].trim()) {
          case "no-store", "no-cache", "private" -> { return 0; }
          case "max-age", "s-maxage" -> {
            if (pair.length != 2) return 0;
            seconds = Math.min(seconds, nonNegative(pair[1].trim().replace("\"", "")));
          }
          default -> { }
        }
      }
    }
    String age = response.header("Age");
    return Math.max(0, seconds - (age == null ? 0 : nonNegative(age)));
  }

  private static long nonNegative(String value) {
    try { return Math.max(0, Long.parseLong(value)); }
    catch (NumberFormatException e) { return 0; }
  }

  private static ObjectNode response(Result result, int limit) throws IOException {
    if (result.status() != 200 || result.contentType() == null
        || !result.contentType().toLowerCase(Locale.ROOT).split(";", 2)[0].trim().equals("application/json")) {
      throw unavailable();
    }
    byte[] data = result.body().readNBytes(limit + 1);
    if (data.length > limit) throw budget();
    return parse(data);
  }

  /** One budget spans every remote member in the group, including empty/cyclic upstream pages. */
  static final class Budget {
    private final long start = System.nanoTime();
    private int pages;
    private int remaining = 8 * 1024 * 1024;
    private long expires = Long.MAX_VALUE;

    // Reuse only explicitly fresh search responses, for the lifetime of this traversal.
    private void observe(RepositoryRuntime repo, Result page) {
      int minutes = repo.metadataMaxAgeMinutesOrDefault();
      String controls = page.header("Cache-Control");
      if (minutes == 0 || (repo.respectUpstreamCacheControl() && page.header("Expires") == null
          && (controls == null || !controls.toLowerCase(Locale.ROOT).contains("max-age=")))) {
        expires = 0;
        return;
      }
      long ttl = lifetime(page, minutes < 0 ? 300 : Math.min(300, minutes * 60L), repo.respectUpstreamCacheControl());
      expires = Math.min(expires, System.currentTimeMillis() + ttl * 1000);
    }

    long expires() { return pages == 0 ? 0 : expires; }

    void check() {
      if (System.nanoTime() - start > 30_000_000_000L || remaining < 0 || pages > 64) throw budget();
    }
  }

  ObjectNode search(RepositoryRuntime repo, byte[] query, Budget budget) {
    ObjectNode summaries = object();
    var tokens = new HashSet<String>();
    String cursor = null;
    var post = request(repo, "manifestSearch").withTimeoutProfile(TimeoutProfile.SEARCH)
        .withBody("application/json", query);
    do {
      budget.pages++;
      budget.check();
      try (Result result = http.fetchRest(post, VERSION, cursor)) {
        budget.observe(repo, result);
        if (result.status() == 204) break;
        ObjectNode body = response(result, Math.min(MAX_BYTES, budget.remaining));
        budget.remaining -= bytes(body).length;
        budget.check();
        if (!body.path("Data").isArray()) throw unavailable();
        for (JsonNode row : body.get("Data")) {
          ObjectNode item = WingetSearch.summary(row);
          String id = key(item.get("PackageIdentifier").asText());
          if (summaries.has(id)) WingetManifest.merge((ObjectNode) summaries.get(id), item);
          else summaries.set(id, item);
        }
        if (body.hasNonNull("ContinuationToken") && !body.get("ContinuationToken").isTextual()) throw unavailable();
        cursor = body.path("ContinuationToken").asText("");
        if (cursor.length() > 4096 || !tokens.add(cursor)) throw unavailable();
      } catch (Failure e) {
        if (e.status == 503) throw e;
        throw unavailable();
      } catch (IOException | RuntimeException e) {
        throw unavailable();
      }
    } while (!cursor.isBlank());
    return summaries;
  }
}
