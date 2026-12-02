package com.github.klboke.kkrepo.protocol.pypi;

import java.math.BigInteger;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/** PEP 440 version precedence, including normalized spelling and local version identifiers. */
public final class PypiVersions {
  private static final Pattern VERSION = Pattern.compile(
      "^v?(?:(\\d+)!)?(\\d+(?:\\.\\d+)*)"
          + "(?:[-_.]?(a|alpha|b|beta|preview|pre|c|rc)[-_.]?(\\d+)?)?"
          + "(?:-(\\d+)|[-_.]?(post|rev|r)[-_.]?(\\d+)?)?"
          + "(?:[-_.]?(dev)[-_.]?(\\d+)?)?(?:\\+([a-z0-9]+(?:[-_.][a-z0-9]+)*))?$");

  private PypiVersions() {}

  public static boolean isPrerelease(String version) {
    Version parsed = parse(version);
    return parsed.stage < 3 || parsed.dev != null;
  }

  public static int compare(String left, String right) {
    Version a = parse(left);
    Version b = parse(right);
    int result = a.epoch.compareTo(b.epoch);
    for (int i = 0; result == 0 && i < Math.max(a.release.size(), b.release.size()); i++) {
      result = part(a.release, i).compareTo(part(b.release, i));
    }
    if (result == 0) result = Integer.compare(a.stage, b.stage);
    if (result == 0) result = a.pre.compareTo(b.pre);
    if (result == 0) result = java.util.Comparator.nullsFirst(BigInteger::compareTo).compare(a.post, b.post);
    if (result == 0) result = java.util.Comparator.nullsLast(BigInteger::compareTo).compare(a.dev, b.dev);
    for (int i = 0; result == 0 && i < Math.min(a.local.size(), b.local.size()); i++) {
      String x = a.local.get(i);
      String y = b.local.get(i);
      boolean xn = x.chars().allMatch(Character::isDigit);
      boolean yn = y.chars().allMatch(Character::isDigit);
      if (xn && yn) result = number(x).compareTo(number(y));
      else if (xn != yn) result = Boolean.compare(xn, yn);
      else result = x.compareTo(y);
    }
    return result != 0 ? result : Integer.compare(a.local.size(), b.local.size());
  }

  private static Version parse(String raw) {
    var m = VERSION.matcher(raw == null ? "" : raw.trim().toLowerCase(Locale.ROOT));
    if (!m.matches()) throw new IllegalArgumentException("Invalid PEP 440 version: " + raw);
    BigInteger post = m.group(5) != null ? number(m.group(5))
        : m.group(6) != null ? number(m.group(7)) : null;
    BigInteger dev = m.group(8) != null ? number(m.group(9)) : null;
    int stage = switch (m.group(3)) {
      case null -> post == null && dev != null ? -1 : 3;
      case "a", "alpha" -> 0;
      case "b", "beta" -> 1;
      default -> 2;
    };
    return new Version(number(m.group(1)), Arrays.stream(m.group(2).split("\\."))
        .map(PypiVersions::number).toList(), stage, number(m.group(4)), post, dev,
        m.group(10) == null ? List.of() : List.of(m.group(10).split("[-_.]")));
  }

  private static BigInteger number(String value) {
    return value == null ? BigInteger.ZERO : new BigInteger(value);
  }

  private static BigInteger part(List<BigInteger> parts, int i) {
    return i < parts.size() ? parts.get(i) : BigInteger.ZERO;
  }

  private record Version(BigInteger epoch, List<BigInteger> release, int stage, BigInteger pre,
      BigInteger post, BigInteger dev, List<String> local) {}
}
