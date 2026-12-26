package com.github.klboke.kkrepo.server.winget;

import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.protocol.winget.WingetException;
import com.github.klboke.kkrepo.protocol.winget.WingetManifest;
import com.github.klboke.kkrepo.protocol.winget.WingetPackage;
import com.github.klboke.kkrepo.protocol.winget.WingetSearchRequest;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/** Facade that applies repository type behavior for WinGet REST operations. */
@Service
public class WingetService {
  private static final Logger log = LoggerFactory.getLogger(WingetService.class);

  /** Sanity cap on the cursors followed for one proxy member, each covering several pages. */
  private static final int MAX_PROXY_MEMBER_CURSORS = 100;

  private final WingetHostedService hosted;
  private final WingetProxyService proxy;

  public WingetService(WingetHostedService hosted, WingetProxyService proxy) {
    this.hosted = hosted;
    this.proxy = proxy;
  }

  public WingetManifest publish(RepositoryRuntime runtime, WingetManifest manifest) {
    requireHosted(runtime, "publish");
    return hosted.publish(runtime, manifest);
  }

  public WingetManifest replace(RepositoryRuntime runtime, WingetManifest manifest) {
    requireHosted(runtime, "replace");
    return hosted.replace(runtime, manifest);
  }

  public int delete(
      RepositoryRuntime runtime, String packageIdentifier, String packageVersion, String channel) {
    requireHosted(runtime, "delete");
    return hosted.delete(runtime, packageIdentifier, packageVersion, channel);
  }

  public WingetManifest manifest(
      RepositoryRuntime runtime, String packageIdentifier, String packageVersion, String channel) {
    return switch (runtime.type()) {
      case HOSTED -> hosted.manifest(runtime, packageIdentifier, packageVersion, channel);
      case PROXY -> proxy.manifest(runtime, packageIdentifier, packageVersion, channel);
      case GROUP -> groupManifest(runtime, packageIdentifier, packageVersion, channel);
    };
  }

  /**
   * {@code limit} is the client-supplied {@code MaximumResults} total; {@code null} means the
   * client omitted it, so the search must not stop at the default page size: hosted repositories
   * page with a continuation token, proxies aggregate several upstream pages per response and
   * return a token while more remain, and groups follow the cursors of every member.
   */
  public WingetSearchPage search(
      RepositoryRuntime runtime, WingetSearchRequest request, byte[] rawBody,
      WingetSearchCursor cursor, Integer limit) {
    return switch (runtime.type()) {
      case HOSTED -> hosted.search(runtime, request, cursor.offset(),
          limit == null ? WingetSearchRequest.DEFAULT_MAXIMUM_RESULTS : limit);
      case PROXY -> proxy.search(runtime, request, rawBody, cursor.upstreamToken(), limit);
      case GROUP -> groupSearch(runtime, request, rawBody, limit);
    };
  }

  private WingetManifest groupManifest(
      RepositoryRuntime group, String packageIdentifier, String packageVersion, String channel) {
    List<WingetManifest> manifests = new ArrayList<>();
    for (RepositoryRuntime member : group.members()) {
      try {
        WingetManifest manifest = manifest(member, packageIdentifier, packageVersion, channel);
        if (!manifest.versions().isEmpty()) {
          manifests.add(manifest);
        }
      } catch (WingetException missing) {
        if (missing.status() != 404) {
          log.debug("WinGet group member {} failed: {}", member.name(), missing.getMessage());
        }
      }
    }
    if (manifests.isEmpty()) {
      throw WingetException.notFound("Package manifest not found: " + packageIdentifier);
    }
    return WingetManifests.merge(packageIdentifier, manifests);
  }

  private WingetSearchPage groupSearch(
      RepositoryRuntime group, WingetSearchRequest request, byte[] rawBody, Integer limit) {
    Map<String, WingetPackage> packages = new LinkedHashMap<>();
    for (RepositoryRuntime member : group.members()) {
      // Members page their own results: follow the member cursor so an unbounded search sees
      // every package, not just the first member page.
      WingetSearchCursor cursor = WingetSearchCursor.START;
      int proxyCursors = 0;
      while (true) {
        WingetSearchPage page;
        try {
          page = search(member, request, rawBody, cursor, limit);
        } catch (RuntimeException failure) {
          log.debug("WinGet group member {} search failed: {}", member.name(), failure.getMessage());
          break;
        }
        for (WingetPackage candidate : page.packages()) {
          packages.merge(candidate.packageIdentifier().toLowerCase(Locale.ROOT), candidate,
              WingetService::mergePackage);
        }
        cursor = page.next();
        if ((limit != null && packages.size() >= limit) || cursor == null) {
          break;
        }
        if (cursor.upstreamToken() != null && ++proxyCursors >= MAX_PROXY_MEMBER_CURSORS) {
          log.warn("WinGet group {} stopped following member {} after {} upstream cursors",
              group.name(), member.name(), proxyCursors);
          break;
        }
      }
      if (limit != null && packages.size() >= limit) break;
    }
    List<WingetPackage> results = new ArrayList<>(packages.values());
    if (limit != null && results.size() > limit) {
      results = new ArrayList<>(results.subList(0, limit));
    }
    return new WingetSearchPage(results, null);
  }

  private static WingetPackage mergePackage(WingetPackage first, WingetPackage second) {
    List<com.github.klboke.kkrepo.protocol.winget.WingetVersionSummary> versions =
        new ArrayList<>(first.versions());
    Map<String, Boolean> seen = new LinkedHashMap<>();
    for (var version : first.versions()) {
      seen.put(version.packageVersion() + '\u0000' + version.channel(), Boolean.TRUE);
    }
    for (var version : second.versions()) {
      if (seen.putIfAbsent(version.packageVersion() + '\u0000' + version.channel(), Boolean.TRUE) == null) {
        versions.add(version);
      }
    }
    return new WingetPackage(first.packageIdentifier(),
        first.packageName().isBlank() ? second.packageName() : first.packageName(),
        first.publisher().isBlank() ? second.publisher() : first.publisher(), versions);
  }

  private static void requireHosted(RepositoryRuntime runtime, String operation) {
    if (runtime.type() != RepositoryType.HOSTED) {
      throw WingetException.methodNotAllowed(
          "WinGet " + operation + " is only supported on hosted repositories");
    }
  }
}
