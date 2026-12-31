package com.github.klboke.kkrepo.server.proxy;

import com.github.klboke.kkrepo.server.blob.BufferedUpload;
import java.io.IOException;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Locale;
import java.util.Set;
import java.util.zip.ZipFile;

/** Request-scoped checks against the upstream declaration, before any blob reuse or publication. */
public final class PackageIntegrity {
  private PackageIntegrity() {}

  public static final class InvalidPackage extends RuntimeException {
    private InvalidPackage(String message, Throwable cause) {
      super(message, cause);
    }
  }

  // A streaming ZIP reader can reach EOF successfully even when the central directory is missing.
  // Open the directory without extracting entries or inflating the package.
  public static void checkZip(Path file) {
    try (ZipFile ignored = new ZipFile(file.toFile())) {
      // Opening the archive validates its central directory.
    } catch (IOException invalid) {
      throw new InvalidPackage("Invalid upstream ZIP directory", invalid);
    }
  }

  public static Digest sha256(String hex) {
    return hex == null || hex.isBlank() ? null : new Digest("SHA-256", Set.of(hex.toLowerCase(Locale.ROOT)));
  }

  /** Multiple SRI alternatives of the same strength may describe the same tarball. */
  public record Digest(String algorithm, Set<String> expectedHex) {
    public Digest {
      expectedHex = Set.copyOf(expectedHex);
    }

    public MessageDigest newDigest() {
      try {
        return MessageDigest.getInstance(algorithm);
      } catch (NoSuchAlgorithmException impossible) {
        throw new IllegalStateException(impossible);
      }
    }

    public void verify(BufferedUpload.Digests digests) {
      verify(switch (algorithm) {
        case "SHA-512" -> digests.sha512();
        case "SHA-256" -> digests.sha256();
        case "SHA-1" -> digests.sha1();
        default -> throw new IllegalArgumentException("Unsupported digest " + algorithm);
      });
    }

    public void verify(String hex) {
      if (hex == null || !expectedHex.contains(hex)) {
        throw new InvalidPackage("Upstream " + algorithm + " mismatch", null);
      }
    }
  }
}
