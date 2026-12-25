package com.github.klboke.kkrepo.server.winget;

import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.protocol.winget.WingetException;
import java.nio.charset.StandardCharsets;
import java.util.Base64;

/**
 * Position of the next search page. Hosted repositories continue at an identifier offset, proxies
 * at the opaque token of the next upstream page. The cursor travels in {@code ContinuationToken},
 * so any replica can serve the next page.
 */
public record WingetSearchCursor(int offset, String upstreamToken) {
  public static final WingetSearchCursor START = new WingetSearchCursor(0, null);
  private static final int MAX_OFFSET = 1_000_000;
  private static final String OFFSET_PREFIX = "o:";
  private static final String UPSTREAM_PREFIX = "u:";

  static WingetSearchCursor offset(int offset) {
    return new WingetSearchCursor(offset, null);
  }

  static WingetSearchCursor upstream(String token) {
    return new WingetSearchCursor(0, token);
  }

  public String encode() {
    String value = upstreamToken == null ? OFFSET_PREFIX + offset : UPSTREAM_PREFIX + upstreamToken;
    return Base64.getUrlEncoder().withoutPadding()
        .encodeToString(value.getBytes(StandardCharsets.UTF_8));
  }

  /** Decodes a client token. Groups never issue one, so they always start from the first page. */
  public static WingetSearchCursor decode(String token, RepositoryType type) {
    if (token == null || type == RepositoryType.GROUP) {
      return START;
    }
    try {
      String decoded = new String(Base64.getUrlDecoder().decode(token), StandardCharsets.UTF_8);
      if (type == RepositoryType.HOSTED && decoded.startsWith(OFFSET_PREFIX)) {
        int offset = Integer.parseInt(decoded.substring(OFFSET_PREFIX.length()));
        return offset(Math.max(0, Math.min(MAX_OFFSET, offset)));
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
}
