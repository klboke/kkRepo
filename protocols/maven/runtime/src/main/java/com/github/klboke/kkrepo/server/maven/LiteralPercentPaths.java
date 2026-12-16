package com.github.klboke.kkrepo.server.maven;

import com.github.klboke.kkrepo.server.cache.CachedAssetMetadata;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Cached Maven paths that contain a literal {@code %XX} after decoding.
 *
 * <p>Releases that did not decode request paths stored the upstream file {@code a+b.jar} under
 * {@code a%2Bb.jar}, which now names another upstream file. A proxy or group entry under such a path
 * is therefore a cache miss until this release has written it. The mark is the id of the blob it
 * wrote: an older replica that replaces the bytes keeps the other asset attributes.
 */
final class LiteralPercentPaths {
  private static final String VERIFIED_BLOB = "literalPercentBlobId";
  private static final Pattern ESCAPE = Pattern.compile("%[0-9A-Fa-f]{2}");

  private LiteralPercentPaths() {
  }

  static void mark(Map<String, Object> attributes, String path, Long blobId) {
    if (matches(path)) {
      attributes.put(VERIFIED_BLOB, blobId);
    }
  }

  static boolean isTrusted(String path, CachedAssetMetadata entry) {
    if (!matches(path)) {
      return true;
    }
    return entry.attributes() != null && entry.blobId() != null
        && entry.attributes().get(VERIFIED_BLOB) instanceof Number blobId
        && blobId.longValue() == entry.blobId();
  }

  private static boolean matches(String path) {
    return path != null && path.indexOf('%') >= 0 && ESCAPE.matcher(path).find();
  }
}
