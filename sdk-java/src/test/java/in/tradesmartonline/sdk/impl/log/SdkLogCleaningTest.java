package in.tradesmartonline.sdk.impl.log;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** A log line never carries a control or bidi control character (server text in a value). */
class SdkLogCleaningTest {

  // Built from code points: the formatter turns a printable escape into the literal character, and
  // no bidi control may stand in the source.
  private static final String RLO = Character.toString(0x202e);
  private static final String LRI = Character.toString(0x2066);

  @Test
  void aBidiControlInAContextValueIsWrittenAsASpace() {
    CapturedLog captured = CapturedLog.create("tradesmart");
    captured.log().info("rejected: {}", "bad" + RLO + "order");
    assertThat(captured.messages("INFO")).containsExactly("rejected: bad order");
  }

  @Test
  void aControlCharacterInTheMessageItselfIsWrittenAsASpace() {
    CapturedLog captured = CapturedLog.create("tradesmart.orders");
    captured.log().warn("line one\nline two" + LRI);
    assertThat(captured.messages("WARN")).containsExactly("line one line two ");
  }

  @Test
  void aControlInsideANestedValueIsCleanedToo() {
    CapturedLog captured = CapturedLog.create("tradesmart.transport");
    captured.log().debug("body {}", Map.of("k", List.of("a\r\nb")));
    assertThat(captured.messages("DEBUG")).containsExactly("body {k=[a  b]}");
  }

  @Test
  void aValueIsRedactedThenCleanedAndNeverCut() {
    CapturedLog captured = CapturedLog.create("tradesmart");
    String longValue = "x".repeat(5000);
    captured.log().error("{} code=SECRET {}", "a\u0000b", longValue);
    assertThat(captured.messages("ERROR")).containsExactly("a b code=*** " + longValue);
  }

  @Test
  void aBearerTokenSplitByAnEscapeIsMaskedAfterCleaning() {
    CapturedLog captured = CapturedLog.create("tradesmart");
    captured.log().warn("auth " + "Bearer" + Character.toString(0x1b) + "tok123 end");
    captured.log().warn("auth {}", "Bearer" + Character.toString(0x1b) + "tok123 end");
    assertThat(captured.messages("WARN")).hasSize(2);
    assertThat(captured.messages("WARN")).allSatisfy(m -> assertThat(m).doesNotContain("tok123"));
  }

  @Test
  void aQuotedKeyWithAControlBeforeItsColonIsMaskedAfterCleaning() {
    CapturedLog captured = CapturedLog.create("tradesmart");
    captured.log().warn("body {}", "{\"code\"" + Character.toString(1) + ":\"v\"}");
    assertThat(captured.messages("WARN")).hasSize(1);
    assertThat(captured.messages("WARN").get(0)).doesNotContain("\"v\"").contains("***");
  }

  @Test
  void theSlf4jSinkWritesTheSameCleanedText() {
    assertThat(Slf4jSink.format("v={}", new Object[] {"a" + RLO + "b"})).isEqualTo("v=a b");
  }
}
