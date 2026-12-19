package com.github.klboke.kkrepo.protocol.npm;

import com.github.klboke.kkrepo.core.http.UriPathDecoder;

/** Classifies npm login and logout paths for both routing and request filtering. */
public final class NpmTokenPaths {
  private NpmTokenPaths() {}

  public static boolean isLoginPath(String rawPath) {
    return normalizedPath(rawPath).startsWith("-/user/org.couchdb.user:");
  }

  public static boolean isWebLoginPath(String rawPath) {
    return "-/v1/login".equals(normalizedPath(rawPath));
  }

  public static boolean isLogoutPath(String rawPath) {
    return normalizedPath(rawPath).startsWith("-/user/token/");
  }

  public static boolean isTokenPath(String rawPath) {
    return isLoginPath(rawPath) || isWebLoginPath(rawPath) || isLogoutPath(rawPath);
  }

  private static String normalizedPath(String rawPath) {
    String path;
    try {
      // Only classify the endpoint here. The username/token suffix is opaque and may include
      // encoded separators; authentication validates the actual credentials separately.
      path = UriPathDecoder.decodeComponent(rawPath == null ? "" : rawPath);
    } catch (IllegalArgumentException e) {
      return ""; // Malformed paths must never be recognized as an authentication endpoint.
    }
    while (path.startsWith("/")) {
      path = path.substring(1);
    }
    return path;
  }
}
