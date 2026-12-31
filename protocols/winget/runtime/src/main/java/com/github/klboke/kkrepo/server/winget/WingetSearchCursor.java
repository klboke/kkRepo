package com.github.klboke.kkrepo.server.winget;

import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.protocol.winget.WingetException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;

/**
 * Position of the next search page. Hosted repositories continue at an identifier offset, proxies
 * at the opaque token of the next upstream page — or, after a response was cut short inside an
 * upstream page, at that page plus the number of its leading packages already emitted, so the
 * unconsumed remainder of the page (including the final upstream page) stays retrievable. A
 * proxy serving its cached catalog after an upstream outage continues at a cache offset
 * ({@code oc:}), so the fallback keeps a resumable position instead of restarting at the first
 * match. The cursor travels in {@code ContinuationToken}, so any replica can serve the next
 * page. Groups carry a compact self-contained state payload: the member position to resume at,
 * that member's own cursor, how many of that member's already-derived candidates were emitted,
 * and bounded identifier fingerprints of what was returned, so a different replica can serve the
 * continuation without repeating results. The encoded token must stay small enough to travel in
 * an HTTP header (the Microsoft client echoes it back as a request header).
 */
public record WingetSearchCursor(
    int offset, String upstreamToken, int pageSkip, int cacheOffset, String groupState) {
  public static final WingetSearchCursor START = new WingetSearchCursor(0, null, 0, -1, null);
  private static final int MAX_OFFSET = 1_000_000;
  private static final int MAX_PAGE_SKIP = 100_000;
  private static final String OFFSET_PREFIX = "o:";
  private static final String UPSTREAM_PREFIX = "u:";
  private static final String SKIP_PREFIX = "k:";
  private static final String CACHE_PREFIX = "oc:";
  private static final String GROUP_PREFIX = "g:";
  /**
   * Bounds the group token: at most this many identifier fingerprints of already-returned
   * packages travel in the cursor (they suppress repeats a resumed traversal would otherwise
   * re-emit); older ones rely on the structural per-identifier resolution instead.
   */
  static final int GROUP_SEEN_LIMIT = 64;
  /** Hard ceiling for one encoded continuation token (the client echoes it as a header). */
  static final int MAX_TOKEN_CHARS = 4_000;
  private static final ObjectMapper JSON = new ObjectMapper();

  public WingetSearchCursor(int offset, String upstreamToken) {
    this(offset, upstreamToken, 0, -1, null);
  }

  static WingetSearchCursor offset(int offset) {
    return new WingetSearchCursor(offset, null, 0, -1, null);
  }

  static WingetSearchCursor upstream(String token) {
    return new WingetSearchCursor(0, token, 0, -1, null);
  }

  /** Continues {@code skip} packages into the page addressed by {@code token} (null = first). */
  static WingetSearchCursor upstreamSkip(int skip, String token) {
    return new WingetSearchCursor(0, token, Math.max(0, skip), -1, null);
  }

  /** Continues a cached-catalog fallback at the hosted store offset the previous page reached. */
  static WingetSearchCursor cacheOffset(int offset) {
    return new WingetSearchCursor(0, null, 0, Math.max(0, offset), null);
  }

  public static WingetSearchCursor group(String encodedState) {
    return new WingetSearchCursor(0, null, 0, -1, encodedState);
  }

  /** True when a group cursor exists in a stored (decoded) form that cannot be re-encoded. */
  boolean hasGroupState() {
    return groupState != null;
  }

  /** True when the cursor is a plain hosted identifier offset (short, safe to mirror). */
  public boolean isHostedOffset() {
    return upstreamToken == null && pageSkip == 0 && cacheOffset < 0 && groupState == null;
  }

  public String encode() {
    String value;
    if (groupState != null) {
      value = GROUP_PREFIX + groupState;
    } else if (cacheOffset >= 0) {
      value = CACHE_PREFIX + Math.min(cacheOffset, MAX_OFFSET);
    } else if (pageSkip > 0) {
      value = SKIP_PREFIX + Math.min(pageSkip, MAX_PAGE_SKIP) + ":"
          + (upstreamToken == null ? "" : upstreamToken);
    } else if (upstreamToken != null) {
      value = UPSTREAM_PREFIX + upstreamToken;
    } else {
      value = OFFSET_PREFIX + offset;
    }
    return Base64.getUrlEncoder().withoutPadding()
        .encodeToString(value.getBytes(StandardCharsets.UTF_8));
  }

  /** Decodes a client token. Groups only accept tokens they issued themselves. */
  public static WingetSearchCursor decode(String token, RepositoryType type) {
    if (token == null) {
      return START;
    }
    try {
      String decoded = new String(Base64.getUrlDecoder().decode(token), StandardCharsets.UTF_8);
      if (type == RepositoryType.GROUP) {
        if (decoded.startsWith(GROUP_PREFIX)) {
          return new WingetSearchCursor(0, null, 0, -1,
              decoded.substring(GROUP_PREFIX.length()));
        }
        throw WingetException.badRequest("ContinuationToken is not valid");
      }
      if (type == RepositoryType.HOSTED && decoded.startsWith(OFFSET_PREFIX)) {
        int offset = Integer.parseInt(decoded.substring(OFFSET_PREFIX.length()));
        return offset(Math.max(0, Math.min(MAX_OFFSET, offset)));
      }
      if (type == RepositoryType.PROXY && decoded.startsWith(CACHE_PREFIX)) {
        int offset = Integer.parseInt(decoded.substring(CACHE_PREFIX.length()));
        if (offset >= 0) {
          return cacheOffset(Math.min(offset, MAX_OFFSET));
        }
      }
      if (type == RepositoryType.PROXY && decoded.startsWith(SKIP_PREFIX)) {
        int colon = decoded.indexOf(':', SKIP_PREFIX.length());
        int skip = Integer.parseInt(decoded.substring(SKIP_PREFIX.length(), colon));
        String upstream = decoded.substring(colon + 1);
        if (skip >= 0 && upstream.chars().noneMatch(Character::isISOControl)) {
          return upstreamSkip(Math.min(skip, MAX_PAGE_SKIP), upstream.isEmpty() ? null : upstream);
        }
      }
      if (type == RepositoryType.PROXY && decoded.startsWith(UPSTREAM_PREFIX)) {
        String upstream = decoded.substring(UPSTREAM_PREFIX.length());
        // The value becomes an upstream request header, so a forged token must not carry controls.
        if (!upstream.isBlank() && upstream.chars().noneMatch(Character::isISOControl)) {
          return upstream(upstream);
        }
      }
    } catch (IllegalArgumentException invalid) {
      // Reported below with the other malformed tokens.
    }
    throw WingetException.badRequest("ContinuationToken is not valid");
  }

  /** Mutable state of one in-flight group traversal, encoded into the continuation token. */
  static final class GroupState {
    int memberIndex;
    /** Encoded cursor of the member to resume, or null to start the member from its first page. */
    String memberCursor;
    /**
     * How many candidates the member's next page is expected to re-derive that the earlier
     * response already emitted: they are skipped instead of being returned twice.
     */
    int candidateSkip;
    /** Fingerprints of identifiers already returned, oldest first, bounded by the token size. */
    final List<Long> seen = new ArrayList<>();

    String encode() {
      return encode(true);
    }

    /** Encodes the state; when {@code withSeen} is false the fingerprint list is dropped. */
    String encode(boolean withSeen) {
      ObjectNode root = JSON.createObjectNode();
      root.put("m", memberIndex);
      if (memberCursor != null) {
        root.put("c", memberCursor);
      }
      if (candidateSkip > 0) {
        root.put("k", candidateSkip);
      }
      if (withSeen && !seen.isEmpty()) {
        ArrayNode hashes = root.putArray("h");
        seen.stream().limit(GROUP_SEEN_LIMIT).forEach(hashes::add);
      }
      return Base64.getUrlEncoder().withoutPadding()
          .encodeToString(root.toString().getBytes(StandardCharsets.UTF_8));
    }

    static GroupState decode(String stored) {
      try {
        String json = new String(Base64.getUrlDecoder().decode(stored), StandardCharsets.UTF_8);
        JsonNode root = JSON.readTree(json);
        if (!root.isObject() || !root.path("m").isInt()) {
          throw WingetException.badRequest("ContinuationToken is not valid");
        }
        GroupState state = new GroupState();
        state.memberIndex = Math.max(0, root.path("m").asInt());
        String cursor = root.path("c").asText(null);
        state.memberCursor = cursor == null || cursor.isBlank() ? null : cursor;
        state.candidateSkip = Math.max(0, root.path("k").asInt(0));
        if (root.path("h").isArray()) {
          for (JsonNode hash : root.path("h")) {
            if (hash.canConvertToLong() && state.seen.size() < GROUP_SEEN_LIMIT) {
              state.seen.add(hash.asLong());
            }
          }
        }
        return state;
      } catch (IllegalArgumentException invalid) {
        throw WingetException.badRequest("ContinuationToken is not valid");
      } catch (com.fasterxml.jackson.core.JsonProcessingException invalid) {
        throw WingetException.badRequest("ContinuationToken is not valid");
      }
    }
  }
}
