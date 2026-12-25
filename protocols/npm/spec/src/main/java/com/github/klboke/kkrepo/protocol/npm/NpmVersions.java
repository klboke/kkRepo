package com.github.klboke.kkrepo.protocol.npm;

import java.util.Arrays;
import java.util.Comparator;
import java.util.Optional;

/** Selection of a replacement npm dist-tag when the current latest tarball is deleted. */
public final class NpmVersions {
  private static final int MAX_VERSION_LENGTH = 256;

  private record Candidate(String version, int major, int minor, int patch, String[] prerelease) {}

  // Nexus 3.97 prefers any stable release, then applies SemVer precedence within each group.
  private static final Comparator<Candidate> LATEST = Comparator
      .comparing((Candidate c) -> c.prerelease() == null)
      .thenComparingInt(Candidate::major)
      .thenComparingInt(Candidate::minor)
      .thenComparingInt(Candidate::patch)
      .thenComparing(Candidate::prerelease, (a, b) -> Arrays.compare(a, b, NpmVersions::compareIdentifier));

  private NpmVersions() {}

  public static Optional<String> latestAfterDeletion(Iterable<String> versions) {
    Candidate best = null;
    for (String version : versions) {
      Candidate candidate = parse(version);
      // Keep the original key, including build metadata, and the first key on a tie.
      if (candidate != null && (best == null || LATEST.compare(candidate, best) > 0)) best = candidate;
    }
    return Optional.ofNullable(best).map(Candidate::version);
  }

  private static Candidate parse(String version) {
    // Bound parsing to node-semver's maximum input length, even for imported metadata.
    if (version.length() > MAX_VERSION_LENGTH) return null;
    int first = version.indexOf('.');
    int second = version.indexOf('.', first + 1);
    if (first < 1 || second < 0) return null;

    // A hyphen in build metadata does not make a release a prerelease.
    int build = version.indexOf('+', second + 1);
    int end = build < 0 ? version.length() : build;
    int dash = version.indexOf('-', second + 1, end);
    int major = number(version, 0, first);
    int minor = number(version, first + 1, second);
    int patch = number(version, second + 1, dash < 0 ? end : dash);
    if (major < 0 || minor < 0 || patch < 0) return null;

    if (build >= 0 && !validIdentifiers(version.substring(build + 1).split("\\.", -1), false)) return null;
    String[] pre = dash < 0 ? null : version.substring(dash + 1, end).split("\\.", -1);
    if (pre != null && !validIdentifiers(pre, true)) return null;
    return new Candidate(version, major, minor, patch, pre);
  }

  // Nexus requires core numbers to fit in a signed 32-bit integer.
  private static int number(String version, int start, int end) {
    if (start == end || (end - start > 1 && version.charAt(start) == '0')) return -1;
    long result = 0;
    for (int i = start; i < end; i++) {
      int digit = version.charAt(i) - '0';
      if (digit < 0 || digit > 9) return -1;
      result = result * 10 + digit;
      if (result > Integer.MAX_VALUE) return -1;
    }
    return (int) result;
  }

  private static boolean validIdentifiers(String[] identifiers, boolean prerelease) {
    for (String id : identifiers) {
      if (id.isEmpty()) return false;
      for (int i = 0; i < id.length(); i++) {
        char c = id.charAt(i);
        if (c > 127 || (c != '-' && !Character.isLetterOrDigit(c))) return false;
      }
      if (prerelease && id.length() > 1 && id.charAt(0) == '0' && numeric(id)) return false;
    }
    return true;
  }

  private static boolean numeric(String id) {
    for (int i = 0; i < id.length(); i++) {
      if (!Character.isDigit(id.charAt(i))) return false;
    }
    return true;
  }

  private static int compareIdentifier(String left, String right) {
    boolean leftNumber = numeric(left);
    boolean rightNumber = numeric(right);
    if (leftNumber != rightNumber) return leftNumber ? -1 : 1;
    // Numeric identifiers have no leading zeroes and can exceed the range of a long.
    if (leftNumber && left.length() != right.length()) return Integer.compare(left.length(), right.length());
    return left.compareTo(right);
  }
}
