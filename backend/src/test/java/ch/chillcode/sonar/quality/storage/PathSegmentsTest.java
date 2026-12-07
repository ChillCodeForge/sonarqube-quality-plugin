package ch.chillcode.sonar.quality.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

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
    "A\\B, A_5cB"
  })
  void escapesEverythingOutsideLettersDigitsDotAndHyphen(String value, String segment) {
    assertEquals(segment, PathSegments.escape(value));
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
