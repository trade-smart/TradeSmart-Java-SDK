package in.tradesmartonline.sdk.unit;

import static org.assertj.core.api.Assertions.assertThat;

import in.tradesmartonline.sdk.impl.types.Whitespace;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class WhitespaceTest {

  /** Python's str.isspace() set (Unicode Zs, or bidi class WS, B or S). */
  private static final int[] PYTHON_WHITESPACE = {
    0x09, 0x0A, 0x0B, 0x0C, 0x0D, 0x1C, 0x1D, 0x1E, 0x1F, 0x20, 0x85, 0xA0, 0x1680, 0x2000, 0x2001,
    0x2002, 0x2003, 0x2004, 0x2005, 0x2006, 0x2007, 0x2008, 0x2009, 0x200A, 0x2028, 0x2029, 0x202F,
    0x205F, 0x3000
  };

  @Test
  void isSpaceIsExactlyPythonsSet() {
    List<Integer> found = new ArrayList<>();
    for (int c = 0; c <= 0xFFFF; c++) {
      if (Whitespace.isSpace((char) c)) {
        found.add(c);
      }
    }
    List<Integer> expected = new ArrayList<>();
    for (int c : PYTHON_WHITESPACE) {
      expected.add(c);
    }
    assertThat(found).containsExactlyElementsOf(expected);
  }

  @Test
  void stripRemovesPythonWhitespaceAtBothEndsOnly() {
    String nbsp = String.valueOf((char) 0xA0);
    String nel = String.valueOf((char) 0x85);
    String narrow = String.valueOf((char) 0x202F);
    assertThat(Whitespace.strip(nbsp + " 12.5" + narrow + nel)).isEqualTo("12.5");
    assertThat(Whitespace.strip("a" + nbsp + "b")).isEqualTo("a" + nbsp + "b");
    assertThat(Whitespace.strip(nbsp + nel)).isEmpty();
    // Not whitespace in Python: zero-width space and the byte order mark.
    String zwsp = String.valueOf((char) 0x200B);
    String bom = String.valueOf((char) 0xFEFF);
    assertThat(Whitespace.strip(zwsp + "x" + bom)).isEqualTo(zwsp + "x" + bom);
  }

  @Test
  void isBlankMeansOnlyPythonWhitespace() {
    assertThat(Whitespace.isBlank("")).isTrue();
    assertThat(Whitespace.isBlank(" \t" + (char) 0xA0 + (char) 0x2007 + (char) 0x85)).isTrue();
    assertThat(Whitespace.isBlank(String.valueOf((char) 0x200B))).isFalse();
    assertThat(Whitespace.isBlank(" x ")).isFalse();
  }
}
