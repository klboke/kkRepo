package com.github.klboke.kkrepo.server.winget;

import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.protocol.winget.WingetException;
import com.github.klboke.kkrepo.protocol.winget.WingetManifest;
import com.github.klboke.kkrepo.protocol.winget.WingetPackage;
import com.github.klboke.kkrepo.protocol.winget.WingetSearchRequest;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/** Facade that applies repository type behavior for WinGet REST operations. */
@Service
public class WingetService {
  private static final Logger log = LoggerFactory.getLogger(WingetService.class);

  /** Sanity cap on the cursors followed for one proxy member per response, each covering pages. */
  static final int MAX_PROXY_MEMBER_CURSORS = 5;
  /**
   * Wall-clock budget for one group search request: bound the remote work spent on upstream pages
   * and continue in a follow-up request instead of running unbounded inside one response.
   */
  private static final long GROUP_TIME_BUDGET_NANOS = 5_000_000_000L;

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
   * return a token while more remain, and groups answer one bounded page at a time with a
   * resumable token while results remain.
   */
  public WingetSearchPage search(
      RepositoryRuntime runtime, WingetSearchRequest request, byte[] rawBody,
      WingetSearchCursor cursor, Integer limit) {
    return switch (runtime.type()) {
      case HOSTED -> hosted.search(runtime, request, cursor.offset(),
          limit == null ? WingetHostedService.SEARCH_PAGE_SIZE : limit);
      case PROXY -> proxy.search(runtime, request, rawBody, cursor, limit);
      case GROUP -> groupSearch(runtime, request, rawBody, cursor, limit);
    };
  }

  /**
   * A group manifest read is a member overlay: the first member wins per (version, channel) and
   * only successful member responses count. Members that miss or fail are probed through, so a
   * broken member cannot turn a missing package into a gateway error; a group whose members are
   * all offline still reports the degradation instead of an unverifiable miss.
   */
  private WingetManifest groupManifest(
      RepositoryRuntime group, String packageIdentifier, String packageVersion, String channel) {
    List<WingetManifest> manifests = new ArrayList<>();
    WingetException failure = null;
    for (RepositoryRuntime member : group.members()) {
      if (!member.online()) {
        // Offline members are skipped; the failure only matters when no member can answer.
        if (failure == null) {
          failure = WingetException.unavailable(
              "Group member " + member.name() + " is offline");
        }
        continue;
      }
      try {
        WingetManifest manifest = manifest(member, packageIdentifier, packageVersion, channel);
        if (!manifest.versions().isEmpty()) {
          manifests.add(manifest);
        }
      } catch (WingetException missing) {
        // A member's own failure must not take the overlay down: like the maven group (Nexus
        // semantics: only successful member responses count), keep probing and report the
        // definitive miss when nobody hosts the package.
        log.debug("WinGet group member {} failed: {}", member.name(), missing.getMessage());
      } catch (RuntimeException error) {
        log.debug("WinGet group member {} failed: {}", member.name(), error.getMessage());
      }
    }
    if (manifests.isEmpty()) {
      if (failure != null) {
        // Only an offline member is remembered as a failure: a degraded group must not answer
        // with a success that silently hides its offline members' catalogs.
        throw failure;
      }
      throw WingetException.notFound("Package manifest not found: " + packageIdentifier);
    }
    return WingetManifests.merge(packageIdentifier, manifests);
  }

  /**
   * Group search answers one bounded page per request. Members are visited in order (first member
   * precedence), each member is paged until the page fills, and a member failure is remembered:
   * usable results from healthy members are still returned, but when no usable result exists and
   * a member failed, the failure propagates instead of an empty answer.
   *
   * <p>The returned cursor is self-contained: it names the member to resume at, that member's own
   * cursor and the identifiers already returned, so another replica can serve the next page.
   */
  private WingetSearchPage groupSearch(
      RepositoryRuntime group, WingetSearchRequest request, byte[] rawBody,
      WingetSearchCursor cursor, Integer limit) {
    // An omitted MaximumResults keeps the public page at the member read's internal batch, so a
    // full internal batch is consumed per response instead of re-reading candidates page by page.
    int pageSize = limit == null ? WingetHostedService.SEARCH_PAGE_SIZE : limit;
    WingetSearchCursor.GroupState state = cursor.hasGroupState()
        ? WingetSearchCursor.GroupState.decode(cursor.groupState())
        : new WingetSearchCursor.GroupState();
    Map<String, WingetPackage> results = new LinkedHashMap<>();
    Set<String> seen = new LinkedHashSet<>(state.seen);
    WingetException failure = null;
    boolean more = false;
    int resumeIndex = members(group).size();
    String resumeCursor = null;
    long deadline = System.nanoTime() + GROUP_TIME_BUDGET_NANOS;
    List<RepositoryRuntime> members = members(group);

    for (int index = Math.min(state.memberIndex, Math.max(0, members.size() - 1));
        index < members.size() && !more; index++) {
      RepositoryRuntime member = members.get(index);
      if (!member.online()) {
        if (failure == null) {
          failure = WingetException.unavailable("Group member " + member.name() + " is offline");
        }
        continue;
      }
      WingetSearchCursor memberCursor = WingetSearchCursor.START;
      if (index == state.memberIndex && state.memberCursor != null) {
        memberCursor = WingetSearchCursor.decode(state.memberCursor, member.type());
      }
      int followedCursors = 0;
      boolean memberStarted = false;
      while (results.size() < pageSize && System.nanoTime() < deadline) {
        WingetSearchPage page;
        try {
          page = search(member, request, rawBody, memberCursor, pageSize - results.size());
        } catch (WingetException error) {
          if (error.status() == 404) {
            // A miss is a usable empty answer from this member, not a failure.
            break;
          }
          if (failure == null) {
            failure = error;
          }
          log.debug("WinGet group member {} search failed: {}", member.name(), error.getMessage());
          break;
        } catch (RuntimeException error) {
          if (failure == null) {
            failure = WingetException.upstream("WinGet group member " + member.name() + " failed");
          }
          log.debug("WinGet group member {} search failed: {}", member.name(), error.getMessage());
          break;
        }
        for (WingetPackage candidate : page.packages()) {
          mergeCandidate(results, seen, candidate);
        }
        memberStarted = true;
        if (results.size() >= pageSize || page.next() == null) {
          if (results.size() >= pageSize) {
            if (page.next() != null) {
              // The page filled while this member still has results: continue here.
              resumeIndex = index;
              resumeCursor = page.next().encode();
              more = true;
            } else if (index + 1 < members.size()) {
              // Members after this one are unvisited: let the next request visit them instead
              // of ending the result set without a way to continue.
              resumeIndex = index + 1;
              resumeCursor = null;
              more = true;
            }
          }
          break;
        }
        memberCursor = page.next();
        if (member.type() == RepositoryType.PROXY
            && ++followedCursors >= MAX_PROXY_MEMBER_CURSORS) {
          log.warn("WinGet group {} stops following member {} after {} cursors;"
                  + " the search resumes from the returned cursor",
              group.name(), member.name(), followedCursors);
          resumeIndex = index;
          resumeCursor = memberCursor.encode();
          more = true;
          break;
        }
      }
      if (results.size() < pageSize && !more && System.nanoTime() - deadline >= 0) {
        // Out of time with results still open in this member: resume instead of truncating.
        resumeIndex = index;
        resumeCursor = memberStarted ? memberCursor.encode() : null;
        more = true;
      }
    }
    state.memberIndex = more ? resumeIndex : members.size();
    state.memberCursor = more ? resumeCursor : null;
    state.seen.clear();
    state.seen.addAll(seen);
    if (!more && results.isEmpty() && failure != null) {
      // No member could produce a usable result and one of them failed: a group-wide upstream
      // failure is not a successful empty answer.
      throw failure;
    }
    WingetSearchCursor next = more ? WingetSearchCursor.group(state.encode()) : null;
    return new WingetSearchPage(new ArrayList<>(results.values()), next);
  }

  private static void mergeCandidate(
      Map<String, WingetPackage> results, Set<String> seen, WingetPackage candidate) {
    String key = candidate.packageIdentifier().toLowerCase(Locale.ROOT);
    WingetPackage existing = results.get(key);
    if (existing != null) {
      // Same package from another member: merge its versions under first-member precedence.
      results.put(key, mergePackage(existing, candidate));
      return;
    }
    if (seen.add(key)) {
      results.put(key, candidate);
    }
  }

  private static List<RepositoryRuntime> members(RepositoryRuntime group) {
    return group.members() == null ? List.of() : group.members();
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
