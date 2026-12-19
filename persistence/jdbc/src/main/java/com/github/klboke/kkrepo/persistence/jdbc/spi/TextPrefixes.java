package com.github.klboke.kkrepo.persistence.jdbc.spi;

/** Code-point helpers for index-backed text prefix predicates. */
public final class TextPrefixes {
  private TextPrefixes() {}

  /** Number of Unicode code points, the unit of SQL {@code LEFT()} on both backends. */
  public static int codePointLength(String value) {
    return value.codePointCount(0, value.length());
  }

  /** The first {@code count} code points of {@code value}. */
  public static String leftCodePoints(String value, int count) {
    if (codePointLength(value) <= count) {
      return value;
    }
    return value.substring(0, value.offsetByCodePoints(0, count));
  }

  /**
   * The smallest string greater, in code-point order, than every string starting with
   * {@code prefix}, or null when no such bound exists. Code-point order is the byte order of UTF-8
   * and therefore the order of a {@code "C"} collation.
   */
  public static String successor(String prefix) {
    int[] codePoints = prefix.codePoints().toArray();
    for (int index = codePoints.length - 1; index >= 0; index--) {
      int next = codePoints[index] + 1;
      if (next >= Character.MIN_SURROGATE && next <= Character.MAX_SURROGATE) {
        next = Character.MAX_SURROGATE + 1;
      }
      if (next <= Character.MAX_CODE_POINT) {
        return new String(codePoints, 0, index) + Character.toString(next);
      }
    }
    return null;
  }

  /** {@code value} escaped for {@code LIKE ... ESCAPE '!'}, followed by {@code %}. */
  public static String likePrefixPattern(String value) {
    StringBuilder pattern = new StringBuilder(value.length() + 1);
    for (int index = 0; index < value.length(); index++) {
      char character = value.charAt(index);
      if (character == '!' || character == '%' || character == '_') {
        pattern.append('!');
      }
      pattern.append(character);
    }
    return pattern.append('%').toString();
  }
}
