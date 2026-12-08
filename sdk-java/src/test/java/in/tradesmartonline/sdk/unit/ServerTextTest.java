package in.tradesmartonline.sdk.unit;

import static org.assertj.core.api.Assertions.assertThat;

import in.tradesmartonline.sdk.impl.log.ServerText;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Server-controlled text made safe for a message or a log line (controls and bidi controls). The
 * characters are built from code points: the formatter turns a printable escape into the literal
 * character, and no control or bidi character may stand in the source.
 */
class ServerTextTest {

  private static final String ELLIPSIS = Character.toString(0x2026);

  private static String cp(int codePoint) {
    return Character.toString(codePoint);
  }

  @ParameterizedTest
  @ValueSource(
      ints = {
        0x0000, 0x001f, 0x007f, 0x009f, 0x202a, 0x202e, 0x2066, 0x2069, '\r', '\n', '\t', 0x001b
      })
  void eachControlAndBidiControlBecomesOneSpace(int control) {
    assertThat(ServerText.clean("a" + cp(control) + "b")).isEqualTo("a b");
  }

  @ParameterizedTest
  @ValueSource(ints = {0x0020, 0x00a0, 0x00a1, 0x2029, 0x2065, 0x206a, 0x2028, 0x00ff})
  void charactersJustOutsideTheRangesAreKept(int kept) {
    String text = "a" + cp(kept) + "b";
    assertThat(ServerText.clean(text)).isEqualTo(text);
  }

  @Test
  void nothingIsTrimmedOrCollapsed() {
    assertThat(ServerText.clean("  a\n\nb ")).isEqualTo("  a  b ");
  }

  @Test
  void limitsAreTheContractNumbers() {
    assertThat(ServerText.MESSAGE_LIMIT).isEqualTo(2000);
    assertThat(ServerText.VALUE_LIMIT).isEqualTo(500);
  }

  @Test
  void aLongTextIsCutToTheLimitAndEndsWithAnEllipsis() {
    assertThat(ServerText.clean("abcdef", 3)).isEqualTo("abc" + ELLIPSIS);
  }

  @Test
  void aTextAtTheLimitOrShorterIsNotCut() {
    assertThat(ServerText.clean("abc", 3)).isEqualTo("abc");
    assertThat(ServerText.clean("", 3)).isEmpty();
  }

  @Test
  void theCutCountsCodePointsAndNeverSplitsASurrogatePair() {
    String pair = cp(0x1f600);
    assertThat(ServerText.clean("ab" + pair + "cd", 3)).isEqualTo("ab" + pair + ELLIPSIS);
    assertThat(ServerText.clean("ab" + pair, 3)).isEqualTo("ab" + pair);
  }

  @Test
  void textIsCleanedBeforeItIsCut() {
    String text = "a" + cp(0x202e) + "b" + cp(0x202e) + "c";
    assertThat(ServerText.clean(text, 3)).isEqualTo("a b" + ELLIPSIS);
  }
}
