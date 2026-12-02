package com.github.klboke.kkrepo.protocol.maven.metadata;

import java.util.Comparator;
import java.util.HashMap;
import java.util.function.Function;
import java.util.regex.Pattern;
import org.apache.maven.artifact.versioning.ComparableVersion;

/**
 * Nexus-compatible string version comparator.
 *
 * <p>Nexus sorts Maven metadata versions by treating version-looking strings as Maven versions,
 * placing non-version strings first, then version strings in Maven order.
 */
public final class MavenVersionComparator implements Comparator<String> {
  public static final MavenVersionComparator INSTANCE = new MavenVersionComparator();

  private static final Pattern VERSION_RE =
      Pattern.compile("^\\d+([._-][0-9a-z]+)*$", Pattern.CASE_INSENSITIVE);

  private MavenVersionComparator() {}

  /** A single bounded ranking pass may compare the same version many times. */
  public static Comparator<String> forBatch() {
    var versions = new HashMap<String, ComparableVersion>();
    Function<String, ComparableVersion> parse = text -> versions.computeIfAbsent(text, ComparableVersion::new);
    return (left, right) -> compare(left, right, parse);
  }

  @Override
  public int compare(String left, String right) {
    return compare(left, right, ComparableVersion::new);
  }

  private static int compare(String left, String right,
      Function<String, ComparableVersion> parse) {
    if (left == null && right == null) return 0;
    if (left == null) return -1;
    if (right == null) return 1;
    boolean leftVersion = isVersionLike(left);
    boolean rightVersion = isVersionLike(right);
    if (leftVersion ^ rightVersion) {
      return leftVersion ? 1 : -1;
    }
    if (leftVersion) {
      return parse.apply(left).compareTo(parse.apply(right));
    }
    return left.compareTo(right);
  }

  private static boolean isVersionLike(String version) {
    return VERSION_RE.matcher(version).matches();
  }
}
