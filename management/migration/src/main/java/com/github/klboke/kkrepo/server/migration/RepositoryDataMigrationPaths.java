package com.github.klboke.kkrepo.server.migration;

import static com.github.klboke.kkrepo.protocol.maven.MavenConstants.METADATA_FILENAME;

import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.protocol.maven.path.HashType;
import com.github.klboke.kkrepo.protocol.npm.NpmPath;
import com.github.klboke.kkrepo.protocol.npm.NpmPathParser;
import com.github.klboke.kkrepo.protocol.maven.path.MavenPath;
import com.github.klboke.kkrepo.protocol.huggingface.HuggingFacePath;
import com.github.klboke.kkrepo.protocol.huggingface.HuggingFacePathParser;
import com.github.klboke.kkrepo.server.pub.PubRepositoryDataMigrationWriter;
import com.github.klboke.kkrepo.server.r.RRepositoryDataMigrationWriter;
import com.github.klboke.kkrepo.server.ansible.AnsibleGalaxyRepositoryDataMigrationWriter;
import com.github.klboke.kkrepo.server.alpine.AlpineRepositoryDataMigrationWriter;
import com.github.klboke.kkrepo.server.apt.AptRepositoryDataMigrationWriter;
import com.github.klboke.kkrepo.server.conda.CondaRepositoryDataMigrationWriter;
import com.github.klboke.kkrepo.server.conan.ConanRepositoryDataMigrationWriter;
import com.github.klboke.kkrepo.server.swift.SwiftRepositoryDataMigrationWriter;
import com.github.klboke.kkrepo.server.terraform.TerraformRepositoryDataMigrationWriter;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

final class RepositoryDataMigrationPaths {
  private static final List<String> MAVEN_CHECKSUM_SUFFIXES = List.of(".md5", ".sha1", ".sha256", ".sha512");

  private RepositoryDataMigrationPaths() {
  }

  static boolean requiresRefresh(RepositoryFormat format, String path) {
    // A packument has a stable path but changes whenever versions or dist-tags change.
    // Source blob checksums/lengths cannot identify its generated HTTP representation.
    // The Maven and Yum indexes have the same property: a later run must copy them again, or the
    // packages that it adds stay invisible to version ranges, snapshots and dnf.
    return switch (format) {
      case NPM -> new NpmPathParser().parse(path).kind() == NpmPath.Kind.PACKAGE_ROOT;
      case MAVEN2 -> path.endsWith("/" + METADATA_FILENAME);
      case YUM -> path.startsWith("repodata/") || path.contains("/repodata/") || isYumMavenMetadata(path);
      default -> false;
    };
  }

  // Permissive Yum repositories store the XML and its checksum files as separate files.
  private static boolean isYumMavenMetadata(String path) {
    int nameStart = path.lastIndexOf('/') + 1;
    if (!path.startsWith(METADATA_FILENAME, nameStart)) {
      return false;
    }
    int suffixStart = nameStart + METADATA_FILENAME.length();
    return path.length() == suffixStart
        || MAVEN_CHECKSUM_SUFFIXES.contains(path.substring(suffixStart).toLowerCase(Locale.ROOT));
  }

  static boolean isYumMavenMetadataDocument(RepositoryFormat format, String path) {
    return format == RepositoryFormat.YUM && path.substring(path.lastIndexOf('/') + 1).equals(METADATA_FILENAME);
  }

  /**
   * The document and algorithm of a Yum checksum file that generation reproduces, otherwise null.
   * Another spelling of the suffix, or a length other than the bare digest, must be copied verbatim.
   * Generation writes the digest in lowercase, also if the source file has uppercase digits.
   */
  static YumMetadataChecksum yumMetadataChecksum(RepositoryFormat format, String path, Long size) {
    if (size == null) return null;
    for (HashType type : HashType.values()) {
      String suffix = "." + type.ext();
      if (path.endsWith(suffix) && size == hexLength(type)) {
        String document = path.substring(0, path.length() - suffix.length());
        return isYumMavenMetadataDocument(format, document) ? new YumMetadataChecksum(document, type) : null;
      }
    }
    return null;
  }

  static List<String> yumMetadataChecksumPaths(String document) {
    return Stream.of(HashType.values()).map(type -> document + "." + type.ext()).toList();
  }

  /** The types of the files, by path and size, that generation reproduces. */
  static Set<HashType> yumMetadataChecksumTypes(Map<String, Long> sizes) {
    Set<HashType> types = EnumSet.noneOf(HashType.class);
    sizes.forEach((path, size) -> {
      var checksum = yumMetadataChecksum(RepositoryFormat.YUM, path, size);
      if (checksum != null) types.add(checksum.type());
    });
    return types;
  }

  private static int hexLength(HashType type) {
    return switch (type) {
      case MD5 -> 32;
      case SHA1 -> 40;
      case SHA256 -> 64;
      case SHA512 -> 128;
    };
  }

  record YumMetadataChecksum(String documentPath, HashType type) {
  }

  static boolean shouldDiscoverAsset(RepositoryFormat format, String path) {
    if (path == null || path.isBlank()) {
      return false;
    }
    if (format == RepositoryFormat.MAVEN2) {
      return !isMavenChecksumPath(path);
    }
    if (format == RepositoryFormat.DOCKER) {
      return path.contains("/manifests/") || path.contains("/blobs/");
    }
    if (format == RepositoryFormat.PUB) {
      return PubRepositoryDataMigrationWriter.isMigratablePubPath(path);
    }
    if (format == RepositoryFormat.TERRAFORM) {
      return TerraformRepositoryDataMigrationWriter.isMigratableTerraformPath(path);
    }
    if (format == RepositoryFormat.SWIFT) {
      return SwiftRepositoryDataMigrationWriter.isMigratableSwiftPath(path);
    }
    if (format == RepositoryFormat.ANSIBLEGALAXY) {
      return AnsibleGalaxyRepositoryDataMigrationWriter.isMigratableAnsiblePath(path);
    }
    if (format == RepositoryFormat.CONDA) {
      return CondaRepositoryDataMigrationWriter.isMigratableCondaPath(path);
    }
    if (format == RepositoryFormat.APT) {
      return AptRepositoryDataMigrationWriter.isMigratableAptPath(path);
    }
    if (format == RepositoryFormat.ALPINE) {
      return AlpineRepositoryDataMigrationWriter.isMigratableAlpinePath(path);
    }
    if (format == RepositoryFormat.R) {
      return RRepositoryDataMigrationWriter.isMigratableRPath(path);
    }
    if (format == RepositoryFormat.CONAN) {
      return ConanRepositoryDataMigrationWriter.isMigratableConanPath(path);
    }
    if (format == RepositoryFormat.HUGGINGFACE) {
      HuggingFacePath parsed = new HuggingFacePathParser().parse(path);
      return parsed.kind() == HuggingFacePath.Kind.RESOLVE
          && HuggingFacePathParser.isCommit(parsed.revision());
    }
    return true;
  }

  static boolean shouldGenerateMavenChecksumSiblings(MavenPath path) {
    return path != null
        && !path.isHash()
        && !isMavenChecksumPath(path.path());
  }

  static boolean isMavenChecksumPath(String path) {
    if (path == null || path.isBlank()) {
      return false;
    }
    String normalized = path.toLowerCase(Locale.ROOT);
    for (String suffix : MAVEN_CHECKSUM_SUFFIXES) {
      if (normalized.endsWith(suffix)) {
        return true;
      }
    }
    return false;
  }
}
