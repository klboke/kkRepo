package com.github.klboke.kkrepo.server.winget;

import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.protocol.winget.WingetException;
import com.github.klboke.kkrepo.protocol.winget.WingetManifest;
import com.github.klboke.kkrepo.protocol.winget.WingetPackage;
import com.github.klboke.kkrepo.protocol.winget.WingetSearch;
import com.github.klboke.kkrepo.protocol.winget.WingetSearchRequest;
import com.github.klboke.kkrepo.protocol.winget.WingetVersion;
import com.github.klboke.kkrepo.protocol.winget.WingetVersionSummary;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.zip.Adler32;
import java.util.zip.CRC32;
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
   * Package-visible and volatile so tests can shrink it.
   */
  static final long GROUP_TIME_BUDGET_NANOS = 5_000_000_000L;
  static volatile long groupTimeBudgetNanos = GROUP_TIME_BUDGET_NANOS;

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
   * only successful member responses count. Members that miss are probed through, so a broken
   * member cannot turn a missing package into a gateway error; a group whose members all failed
   * without a single definitive miss still reports the degradation instead of an unverifiable
   * miss.
   */
  private WingetManifest groupManifest(
      RepositoryRuntime group, String packageIdentifier, String packageVersion, String channel) {
    List<WingetManifest> manifests = new ArrayList<>();
    WingetException failure = null;
    boolean definitiveMiss = false;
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
        } else {
          // A member answered "no such manifest for this filter": usable absence evidence.
          definitiveMiss = true;
        }
      } catch (WingetException error) {
        if (error.status() == 404) {
          // A member's definitive miss is usable absence evidence: like the maven group (Nexus
          // semantics: only successful member responses count), keep probing and report the
          // miss when nobody hosts the package.
          definitiveMiss = true;
        } else if (failure == null) {
          // An upstream failure is remembered but must not take the overlay down while other
          // members can still answer.
          failure = error;
        }
        log.debug("WinGet group member {} failed: {}", member.name(), error.getMessage());
      } catch (RuntimeException error) {
        if (failure == null) {
          failure = WingetException.upstream("WinGet group member " + member.name() + " failed");
        }
        log.debug("WinGet group member {} failed: {}", member.name(), error.getMessage());
      }
    }
    if (!manifests.isEmpty()) {
      // Healthy partial results are retained even when another member failed.
      return WingetManifests.merge(packageIdentifier, manifests);
    }
    if (definitiveMiss) {
      // At least one healthy member answered the question definitively: the package is absent.
      throw WingetException.notFound("Package manifest not found: " + packageIdentifier);
    }
    if (failure != null) {
      // No member produced a usable result and none gave a definitive miss: an all-failed group
      // is not a successful empty answer.
      throw failure;
    }
    throw WingetException.notFound("Package manifest not found: " + packageIdentifier);
  }

  /**
   * Group search answers one bounded page per request. Members are visited in order and each
   * candidate is emitted exactly once with the complete matching version set: the traversing
   * member's own versions plus every other member's stored versions of the same identifier. A
   * candidate that an earlier member already emitted (its catalog holds the identifier and its
   * search index matches the request) is suppressed, so late pages and later members cannot
   * duplicate an identifier or drop a version at a page boundary.
   *
   * <p>Member failures are remembered: usable results from healthy members are still returned,
   * but when no usable result exists and a member failed, the failure propagates instead of an
   * empty answer. The returned cursor is self-contained — the member to resume at, that member's
   * own cursor, how many of its candidates the earlier response already emitted, and bounded
   * fingerprints of returned identifiers — so another replica can serve the next page.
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
    WingetException failure = null;
    boolean more = false;
    int resumeIndex = members(group).size();
    String resumeCursor = null;
    int resumeSkip = 0;
    long deadline = System.nanoTime() + groupTimeBudgetNanos;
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
      if (System.nanoTime() >= deadline) {
        // Out of time before this unvisited member starts: resume here instead of ending the
        // result set or reopening an exhausted member.
        resumeIndex = index;
        resumeCursor = null;
        resumeSkip = 0;
        more = true;
        break;
      }
      WingetSearchCursor memberCursor = WingetSearchCursor.START;
      if (index == state.memberIndex && state.memberCursor != null) {
        memberCursor = WingetSearchCursor.decode(state.memberCursor, member.type());
      }
      int skipCandidates = index == state.memberIndex ? state.candidateSkip : 0;
      int followedCursors = 0;
      boolean memberHasMore = false;
      while (results.size() < pageSize && System.nanoTime() < deadline) {
        WingetSearchCursor pageStart = memberCursor;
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
        List<WingetPackage> candidates = page.packages();
        // Positions of this page already emitted by an earlier response (the incoming state's
        // candidate skip) stay consumed: the remainder is resumed positionally.
        int from = Math.min(skipCandidates, candidates.size());
        skipCandidates = 0;
        List<WingetPackage> remaining = candidates.subList(from, candidates.size());
        int emitted = 0;
        boolean cut = false;
        // When the fetch itself ran past the deadline, re-deriving the page in a follow-up
        // request would pay the same slow fetch again: finish this page's resolutions instead
        // of cutting (the deadline check between fetches stays in the while condition).
        boolean fetchOverran = System.nanoTime() >= deadline;
        for (WingetPackage candidate : remaining) {
          if (!fetchOverran && System.nanoTime() >= deadline) {
            // Out of time inside the page: remember how many of the page's candidates the next
            // response must re-derive and skip, instead of dropping the tail.
            cut = true;
            break;
          }
          emit(group, members, index, candidate, request, state, results);
          emitted++;
        }
        if (cut) {
          resumeIndex = index;
          // The re-derived page reproduces the full candidate list, including the part the
          // incoming skip had already consumed. The member's start cursor travels as-is; a
          // fresh START position travels as "no cursor" because its encoding is type-specific.
          resumeCursor = pageStart == WingetSearchCursor.START ? null : pageStart.encode();
          resumeSkip = from + emitted;
          more = true;
          memberHasMore = true;
          break;
        }
        boolean pageFilled = results.size() >= pageSize;
        if (page.next() != null) {
          memberCursor = page.next();
          memberHasMore = true;
          // Bound the remote work for one member per response, whether the page filled or not:
          // each followed cursor costs up to MAX_UPSTREAM_PAGES upstream pages.
          if (++followedCursors >= MAX_PROXY_MEMBER_CURSORS) {
            log.warn("WinGet group {} stops following member {} after {} cursors;"
                    + " the search resumes from the returned cursor",
                group.name(), member.name(), followedCursors);
            resumeIndex = index;
            resumeCursor = memberCursor.encode();
            resumeSkip = 0;
            more = true;
            break;
          }
          if (pageFilled) {
            // The page filled while this member still holds results: continue here.
            resumeIndex = index;
            resumeCursor = memberCursor.encode();
            resumeSkip = 0;
            more = true;
            break;
          }
          continue;
        }
        memberHasMore = false;
        if (pageFilled && index + 1 < members.size()) {
          // The page filled exactly when this member was exhausted: members after it are
          // unvisited, so let the next request visit them instead of ending the result set.
          resumeIndex = index + 1;
          resumeCursor = null;
          resumeSkip = 0;
          more = true;
          break;
        }
        // The member is exhausted and the page is not full: move on to the next member.
        break;
      }
      if (!more && memberHasMore && results.size() >= pageSize) {
        // Filled outside the loop while the member still holds results.
        resumeIndex = index;
        resumeCursor = memberCursor.encode();
        resumeSkip = 0;
        more = true;
      } else if (!more && memberHasMore && System.nanoTime() - deadline >= 0) {
        // Out of time with results still open in this member: resume instead of truncating.
        resumeIndex = index;
        resumeCursor = memberCursor.encode();
        resumeSkip = 0;
        more = true;
      }
    }
    state.memberIndex = more ? resumeIndex : members.size();
    state.memberCursor = more ? resumeCursor : null;
    state.candidateSkip = more ? resumeSkip : 0;
    if (!more && results.isEmpty() && failure != null) {
      // No member could produce a usable result and one of them failed: a group-wide upstream
      // failure is not a successful empty answer.
      throw failure;
    }
    WingetSearchCursor next = null;
    if (more) {
      String encoded = state.encode();
      if (encoded.length() > WingetSearchCursor.MAX_TOKEN_CHARS) {
        // The token must stay header-sized: the fingerprints are a repeat guard, the position is
        // not, so drop them rather than emit a token the client cannot echo back.
        encoded = state.encode(false);
      }
      next = WingetSearchCursor.group(encoded);
    }
    return new WingetSearchPage(new ArrayList<>(results.values()), next);
  }

  /**
   * Emits one candidate identifier with the complete version set. Versions are merged in member
   * order (first member wins on identity, name and publisher); other members are read per
   * identifier so versions published there still reach the entry even when they only surface in
   * a later page. A candidate an earlier member already emitted is suppressed.
   */
  private void emit(
      RepositoryRuntime group, List<RepositoryRuntime> members, int emittingIndex,
      WingetPackage candidate, WingetSearchRequest request,
      WingetSearchCursor.GroupState state, Map<String, WingetPackage> results) {
    String key = candidate.packageIdentifier().toLowerCase(Locale.ROOT);
    long fingerprint = fingerprint(key);
    if (state.seen.contains(fingerprint)) {
      return;
    }
    List<WingetPackage> contributions = new ArrayList<>();
    for (int index = 0; index < members.size(); index++) {
      if (index == emittingIndex) {
        contributions.add(candidate);
        continue;
      }
      RepositoryRuntime member = members.get(index);
      if (!member.online()) {
        continue;
      }
      WingetManifest manifest = memberManifestQuietly(member, candidate.packageIdentifier());
      if (manifest == null || manifest.versions().isEmpty()) {
        continue;
      }
      if (index < emittingIndex && wouldEmit(manifest, request)) {
        // An earlier member's catalog holds this identifier and its search matches the request,
        // so its traversal already returned (or will return) the merged entry: skip the repeat.
        // The fingerprint is not remembered here — the earlier member's own emission records it.
        return;
      }
      contributions.add(packageOf(manifest));
    }
    remember(state, fingerprint);
    // Contributions are in member order: first member wins on identity, name and publisher.
    WingetPackage merged = contributions.getFirst();
    for (int index = 1; index < contributions.size(); index++) {
      merged = mergePackage(merged, contributions.get(index));
    }
    WingetPackage existing = results.get(key);
    results.put(key, existing == null ? merged : mergePackage(existing, merged));
  }

  private static void remember(WingetSearchCursor.GroupState state, long fingerprint) {
    if (state.seen.size() >= WingetSearchCursor.GROUP_SEEN_LIMIT) {
      state.seen.remove(0);
    }
    state.seen.add(fingerprint);
  }

  /** Stable 64-bit fingerprint of a package identifier, bounded replacement for a seen list. */
  private static long fingerprint(String value) {
    byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
    CRC32 crc = new CRC32();
    crc.update(bytes);
    Adler32 adler = new Adler32();
    adler.update(bytes);
    return ((long) crc.getValue() << 32) | adler.getValue();
  }

  /** The member's full manifest for one identifier, or null when it does not host it. */
  private WingetManifest memberManifestQuietly(RepositoryRuntime member, String packageIdentifier) {
    try {
      return manifest(member, packageIdentifier, null, null);
    } catch (WingetException missing) {
      return null;
    } catch (RuntimeException failure) {
      log.debug("WinGet group member {} lookup failed: {}", member.name(), failure.getMessage());
      return null;
    }
  }

  /** True when the member's search would have returned the identifier for this request. */
  private static boolean wouldEmit(WingetManifest manifest, WingetSearchRequest request) {
    for (WingetVersion version : manifest.versions()) {
      if (WingetSearch.matches(version.index(), request)) {
        return true;
      }
    }
    return false;
  }

  /** A search-shaped package built from the member's stored manifest versions. */
  private static WingetPackage packageOf(WingetManifest manifest) {
    List<WingetVersionSummary> summaries = new ArrayList<>(manifest.versions().size());
    String packageName = "";
    String publisher = "";
    for (WingetVersion version : manifest.versions()) {
      if (packageName.isBlank()) {
        packageName = version.index().packageName();
        publisher = version.index().publisher();
      }
      summaries.add(version.index().summary());
    }
    return new WingetPackage(manifest.packageIdentifier(), packageName, publisher, summaries);
  }

  private static List<RepositoryRuntime> members(RepositoryRuntime group) {
    return group.members() == null ? List.of() : group.members();
  }

  private static WingetPackage mergePackage(WingetPackage first, WingetPackage second) {
    List<WingetVersionSummary> versions = new ArrayList<>(first.versions());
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
