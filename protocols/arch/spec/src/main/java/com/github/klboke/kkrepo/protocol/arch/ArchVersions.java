package com.github.klboke.kkrepo.protocol.arch;

import java.math.BigInteger;
import java.util.Comparator;

/**
 * pacman {@code vercmp} ordering for cleanup and latest-package selection.
 *
 * <p>Follows the epoch/pkgver/pkgrel model and the segment rules documented in {@code vercmp(8)}:
 * {@code 1.0a < 1.0rc < 1.0 < 1.0.a < 1.0.1}. Two differences keep this a total order, which
 * sorting needs: a missing {@code pkgrel} ranks as {@code 0} instead of matching any release, and
 * separators are compared before the end of a version is considered.
 *
 * <p>Cleanup passes component versions, which carry a trailing {@code @<architecture>}. The suffix
 * is compared with the {@code pkgrel}, so it only separates otherwise equal versions.
 */
public final class ArchVersions {
  public static final Comparator<String> COMPARATOR = ArchVersions::compare;

  private ArchVersions() {
  }

  public static int compare(String left, String right) {
    if (left == null && right == null) return 0;
    if (left == null) return -1;
    if (right == null) return 1;
    String[] a = splitVersion(left);
    String[] b = splitVersion(right);
    int epoch = new BigInteger(a[0]).compareTo(new BigInteger(b[0]));
    if (epoch != 0) return epoch;
    int version = compareSegments(a[1], b[1]);
    return version != 0 ? version : compareSegments(a[2], b[2]);
  }

  private static String[] splitVersion(String value) {
    String normalized = value.trim();
    String epoch = "0";
    int colon = normalized.indexOf(':');
    if (colon > 0) {
      epoch = digits(normalized.substring(0, colon));
      normalized = normalized.substring(colon + 1);
    }
    String rel = "0";
    int dash = normalized.lastIndexOf('-');
    if (dash > 0) {
      rel = normalized.substring(dash + 1);
      normalized = normalized.substring(0, dash);
    }
    return new String[] {epoch, normalized, rel};
  }

  private static String digits(String value) {
    String digits = value.substring(0, runEnd(value, 0, true));
    return digits.isEmpty() ? "0" : digits;
  }

  private static int compareSegments(String left, String right) {
    int i = 0;
    int j = 0;
    while (i < left.length() || j < right.length()) {
      int leftStart = segmentStart(left, i);
      int rightStart = segmentStart(right, j);
      // 1.0.a is newer than 1.0a: more separators win before the segments are compared.
      int separators = Integer.compare(leftStart - i, rightStart - j);
      if (separators != 0) return separators;
      if (leftStart == left.length() || rightStart == right.length()) {
        // An alphabetic continuation marks a pre-release, any other one a newer version.
        if (rightStart < right.length()) return isDigit(right.charAt(rightStart)) ? -1 : 1;
        if (leftStart < left.length()) return isDigit(left.charAt(leftStart)) ? 1 : -1;
        return 0;
      }
      boolean numeric = isDigit(left.charAt(leftStart));
      if (numeric != isDigit(right.charAt(rightStart))) return numeric ? 1 : -1;
      i = runEnd(left, leftStart, numeric);
      j = runEnd(right, rightStart, numeric);
      String a = left.substring(leftStart, i);
      String b = right.substring(rightStart, j);
      int segment = numeric
          ? new BigInteger(a).compareTo(new BigInteger(b)) : Integer.signum(a.compareTo(b));
      if (segment != 0) return segment;
    }
    return 0;
  }

  private static int segmentStart(String value, int from) {
    int index = from;
    while (index < value.length()
        && !isDigit(value.charAt(index)) && !isAlphabetic(value.charAt(index))) index++;
    return index;
  }

  private static int runEnd(String value, int from, boolean numeric) {
    int index = from;
    while (index < value.length()
        && (numeric ? isDigit(value.charAt(index)) : isAlphabetic(value.charAt(index)))) index++;
    return index;
  }

  private static boolean isDigit(char value) {
    return value >= '0' && value <= '9';
  }

  private static boolean isAlphabetic(char value) {
    return value >= 'a' && value <= 'z' || value >= 'A' && value <= 'Z';
  }
}
