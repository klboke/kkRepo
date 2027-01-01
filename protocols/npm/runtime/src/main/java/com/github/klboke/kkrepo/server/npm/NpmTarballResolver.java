package com.github.klboke.kkrepo.server.npm;

import com.github.klboke.kkrepo.protocol.npm.NpmMetadata;
import com.github.klboke.kkrepo.protocol.npm.NpmPackageId;
import com.github.klboke.kkrepo.protocol.npm.NpmTarballCompatibility;
import com.github.klboke.kkrepo.server.proxy.PackageIntegrity;
import com.github.klboke.kkrepo.server.runtime.proxy.RemoteUrlBuilder;
import java.net.URI;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Stateless npm tarball resolution from a shared raw packument snapshot.
 * Performs no I/O, cache lookup, host authorization, or credential handling. The proxy obtains
 * metadata and downloads the result through the common outbound HTTP policy on every replica.
 */
final class NpmTarballResolver {
  private NpmTarballResolver() {}

  enum Source { DECLARED_URL, LEGACY_BASENAME, REQUEST_PATH_FALLBACK }

  record Download(String upstreamUrl, String assetPath, Source source, PackageIntegrity.Digest digest) {}

  static Download resolve(
      String remoteBaseUrl,
      NpmPackageId packageId,
      String requestedIdentity,
      String rawRequestPath,
      Map<String, Object> packageRoot) {
    Map<String, List<Map<?, ?>>> identities = declarations(packageRoot);
    boolean exact = identities.containsKey(requestedIdentity);
    String identity = exact ? requestedIdentity
        : NpmTarballCompatibility.legacyBasenameAlias(identities.keySet(), requestedIdentity);
    String assetPath = packageId.tarballPath(requestedIdentity);
    if (identity == null) {
      return switch (NpmTarballCompatibility.fallback(identities.keySet(), requestedIdentity)) {
        case REQUEST_PATH -> new Download(
            RemoteUrlBuilder.repositoryPathString(remoteBaseUrl, rawRequestPath),
            assetPath, Source.REQUEST_PATH_FALLBACK, null);
        case UNDECLARED_PATH -> throw new NpmExceptions.NpmNotFoundException(
            "Tarball path is not declared for " + packageId.id());
        case AMBIGUOUS_BASENAME -> throw ambiguous(packageId);
      };
    }
    List<Map<?, ?>> declarations = identities.get(identity);
    String url = (String) declarations.getFirst().get(NpmMetadata.TARBALL);
    PackageIntegrity.Digest digest = null;
    for (var dist : declarations) {
      if (!url.equals(dist.get(NpmMetadata.TARBALL))) throw ambiguous(packageId);
      var candidate = expectedDigest(dist);
      if (candidate == null) continue;
      if (digest != null && !digest.equals(candidate)) throw ambiguous(packageId);
      digest = candidate;
    }
    return new Download(declaredUrl(remoteBaseUrl, url, packageId), assetPath,
        exact ? Source.DECLARED_URL : Source.LEGACY_BASENAME, digest);
  }

  // Only inspect the matched dist, including a legacy basename alias. Do not parse hashes
  // for every version in a large packument or attach one to an undeclared fallback URL.
  private static PackageIntegrity.Digest expectedDigest(Map<?, ?> dist) {
    if (dist.get("integrity") instanceof String sri) {
      String[] tokens = sri.strip().split("\\s+");
      for (String algorithm : List.of("SHA-512", "SHA-384", "SHA-256", "SHA-1")) {
        String prefix = algorithm.toLowerCase(Locale.ROOT).replace("-", "") + "-";
        Set<String> hashes = new LinkedHashSet<>();
        for (String token : tokens) {
          if (!token.startsWith(prefix)) continue;
          int end = token.indexOf('?');
          try {
            byte[] digest = Base64.getDecoder().decode(
                token.substring(prefix.length(), end < 0 ? token.length() : end));
            hashes.add(HexFormat.of().formatHex(digest));
          } catch (IllegalArgumentException malformed) {
            throw new NpmExceptions.BadUpstreamException("Malformed upstream tarball integrity");
          }
        }
        if (!hashes.isEmpty()) return new PackageIntegrity.Digest(algorithm, hashes);
      }
    }
    if (dist.get(NpmMetadata.SHASUM) instanceof String sha1 && !sha1.isBlank()) {
      return new PackageIntegrity.Digest("SHA-1", Set.of(sha1.strip().toLowerCase(Locale.ROOT)));
    }
    return null;
  }

  private static Map<String, List<Map<?, ?>>> declarations(Map<String, Object> packageRoot) {
    Map<String, List<Map<?, ?>>> identities = new LinkedHashMap<>();
    if (packageRoot == null || !(packageRoot.get(NpmMetadata.VERSIONS) instanceof Map<?, ?> versions)) {
      return identities;
    }
    for (Object value : versions.values()) {
      if (!(value instanceof Map<?, ?> version)
          || !(version.get(NpmMetadata.DIST) instanceof Map<?, ?> dist)
          || !(dist.get(NpmMetadata.TARBALL) instanceof String url)) continue;
      String identity = NpmMetadata.canonicalTarballName(url);
      if (identity != null) identities.computeIfAbsent(identity, ignored -> new ArrayList<>()).add(dist);
    }
    return identities;
  }

  private static String declaredUrl(String remoteBaseUrl, String declared, NpmPackageId packageId) {
    try {
      URI target = RemoteUrlBuilder.repositoryBase(remoteBaseUrl).resolve(declared);
      if (target.getHost() == null || target.getUserInfo() != null || target.getFragment() != null
          || !("https".equalsIgnoreCase(target.getScheme()) || "http".equalsIgnoreCase(target.getScheme()))) {
        throw new IllegalArgumentException("Invalid upstream tarball URL");
      }
      return target.toString();
    } catch (IllegalArgumentException invalid) {
      throw new NpmExceptions.BadUpstreamException("Invalid upstream tarball URL for " + packageId.id());
    }
  }

  private static NpmExceptions.BadUpstreamException ambiguous(NpmPackageId packageId) {
    return new NpmExceptions.BadUpstreamException("Ambiguous upstream tarball URL for " + packageId.id());
  }
}
