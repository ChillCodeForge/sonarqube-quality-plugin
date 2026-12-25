package ch.chillcode.sonar.quality.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class PathSegmentsTest {

  @ParameterizedTest
  @CsvSource({
    "a:b, a_3ab",
    "a_b, a_5fb",
    "a_3ab, a_5f3ab",
    "plain-key.1, plain-key.1",
    "feature/x, feature_2fx",
    "feature_x, feature_5fx",
    "release/1.0, release_2f1.0",
    "fé, f_c3_a9",
    "'a b', a_20b",
    "a%2Fb, a_252Fb",
    "../x, .._2fx",
    "A\\B, A_5cB",
    "a@b, a_40b",
    "@mutation-reports, _40mutation-reports"
  })
  void escapesEverythingOutsideLettersDigitsDotAndHyphen(String value, String segment) {
    assertEquals(segment, PathSegments.escape(value));
  }

  @ParameterizedTest
  @ValueSource(strings = {"a\uD800", "a\uDC00", "\uDC00\uD800", "a\uD800b", "\uD83D"})
  void refusesALoneSurrogate(String value) {
    assertThrows(IllegalArgumentException.class, () -> PathSegments.escape(value));
  }

  @Test
  void encodesASurrogatePairAsItsFourUtf8Bytes() {
    assertEquals("a_f0_9f_98_80", PathSegments.escape("a\uD83D\uDE00"));
    assertEquals("a_3f", PathSegments.escape("a?"));
  }

  /** Every well-formed string decodes back from its segment, so no two share one. */
  @Test
  void roundTripsRandomWellFormedUnicode() {
    Random random = new Random(93);
    int[] interesting = {'_', '.', '-', '@', '/', ':', '?', 'a', 'Z', '0', 0x7f, 0x80, 0x10ffff};
    for (int round = 0; round < 5_000; round++) {
      StringBuilder value = new StringBuilder();
      int length = random.nextInt(12);
      for (int i = 0; i < length; i++) {
        int codePoint;
        if (random.nextBoolean()) {
          codePoint = interesting[random.nextInt(interesting.length)];
        } else {
          do {
            codePoint = random.nextInt(Character.MAX_CODE_POINT + 1);
          } while (codePoint >= Character.MIN_SURROGATE && codePoint <= Character.MAX_SURROGATE);
        }
        value.appendCodePoint(codePoint);
      }
      String segment = PathSegments.escape(value.toString());
      assertTrue(segment.matches("[A-Za-z0-9._-]*"), segment);
      assertEquals(value.toString(), decode(segment), segment);
    }
  }

  /** The inverse of {@link PathSegments#escape}. */
  private static String decode(String segment) {
    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    int i = 0;
    while (i < segment.length()) {
      char c = segment.charAt(i);
      if (c == '_') {
        bytes.write(Integer.parseInt(segment.substring(i + 1, i + 3), 16));
        i += 3;
      } else {
        bytes.write(c);
        i++;
      }
    }
    return bytes.toString(StandardCharsets.UTF_8);
  }

  @Test
  void keepsTheMaximumSegmentLengthOfCommonFileSystems() {
    assertEquals(255, PathSegments.MAX_LENGTH);
  }

  @Test
  void neverMapsTwoValuesToOneSegment() {
    List<String> values =
        List.of(
            "a:b",
            "a_b",
            "a_3ab",
            "a_5fb",
            "a/b",
            "a_2fb",
            "a-b",
            "a.b",
            "a b",
            "a_20b",
            "ab",
            "a__b",
            "a_:b",
            "a:_b",
            "feature/x",
            "feature_x",
            "feature_2fx",
            "é",
            "_c3_a9",
            "_");
    Map<String, String> seen = new HashMap<>();
    for (String value : values) {
      String segment = PathSegments.escape(value);
      String previous = seen.put(segment, value);
      assertEquals(null, previous, value + " and " + previous + " share " + segment);
      assertTrue(segment.matches("[A-Za-z0-9._-]*"), segment);
    }
  }
}
