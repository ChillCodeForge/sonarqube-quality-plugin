package ch.chillcode.sonar.quality.storage;

import java.nio.charset.StandardCharsets;

/**
 * Injective file-name encoding for values that become one directory name, such as a project key or
 * a branch name. Letters, digits, {@code .} and {@code -} stay as they are; every other UTF-8 byte,
 * {@code _} included, becomes {@code _} plus two lowercase hex digits. For SonarQube's project key
 * alphabet that is {@code _} → {@code _5f} and {@code :} → {@code _3a}.
 *
 * <p>Because {@code _} only ever starts an escape, two different values never share a segment (a
 * plain replacement would map {@code a:b} and {@code a_b}, or {@code feature/x} and {@code
 * feature_x}, to one directory). Callers still refuse empty and dot-only values and segments longer
 * than {@link #MAX_LENGTH}.
 *
 * <p>Only well-formed UTF-16 is encoded: a lone surrogate has no UTF-8 form (Java would write it as
 * {@code ?}, the same bytes as a real {@code ?}), so it is refused.
 */
public final class PathSegments {

  /** Longest file name common file systems (ext4, xfs, btrfs) accept, in bytes. */
  public static final int MAX_LENGTH = 255;

  private PathSegments() {}

  /**
   * The segment of {@code value}.
   *
   * @throws IllegalArgumentException when {@code value} holds a lone UTF-16 surrogate
   */
  public static String escape(String value) {
    if (value.codePoints().anyMatch(PathSegments::isSurrogate)) {
      throw new IllegalArgumentException("The value is not well-formed Unicode (lone surrogate)");
    }
    StringBuilder segment = new StringBuilder(value.length());
    for (byte b : value.getBytes(StandardCharsets.UTF_8)) {
      int c = b & 0xff;
      if ((c >= 'a' && c <= 'z')
          || (c >= 'A' && c <= 'Z')
          || (c >= '0' && c <= '9')
          || c == '.'
          || c == '-') {
        segment.append((char) c);
      } else {
        segment
            .append('_')
            .append(Character.forDigit(c >> 4, 16))
            .append(Character.forDigit(c & 0xf, 16));
      }
    }
    return segment.toString();
  }

  /** A code point that is half of a surrogate pair: what codePoints() yields for a lone half. */
  private static boolean isSurrogate(int codePoint) {
    return codePoint >= Character.MIN_SURROGATE && codePoint <= Character.MAX_SURROGATE;
  }
}
