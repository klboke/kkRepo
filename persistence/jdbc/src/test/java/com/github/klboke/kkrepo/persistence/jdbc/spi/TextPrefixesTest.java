package com.github.klboke.kkrepo.persistence.jdbc.spi;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import org.junit.jupiter.api.Test;

class TextPrefixesTest {

  @Test
  void successorBoundsEveryStringWithThePrefixInCodePointOrder() {
    assertEquals("abd", TextPrefixes.successor("abc"));
    assertEquals("acme0", TextPrefixes.successor("acme/"));
    assertEquals("a", TextPrefixes.successor("a퟿"));
    assertEquals("b", TextPrefixes.successor("a" + Character.toString(Character.MAX_CODE_POINT)));
    assertNull(TextPrefixes.successor(Character.toString(Character.MAX_CODE_POINT)));
    assertNull(TextPrefixes.successor(""));
  }

  @Test
  void lengthsAndTruncationCountCodePointsLikeSqlLeft() {
    String clef = "𝄞";
    assertEquals(3, TextPrefixes.codePointLength("a" + clef + "b"));
    assertEquals("a" + clef, TextPrefixes.leftCodePoints("a" + clef + "b", 2));
    assertEquals("ab", TextPrefixes.leftCodePoints("ab", 191));
  }

  @Test
  void likePrefixPatternEscapesWildcardsAndTheEscapeCharacter() {
    assertEquals("x!%y!_z!!%", TextPrefixes.likePrefixPattern("x%y_z!"));
    assertEquals("acme-widget/%", TextPrefixes.likePrefixPattern("acme-widget/"));
  }
}
