package in.tradesmartonline.sdk.impl.stream;

import static org.assertj.core.api.Assertions.assertThat;

import in.tradesmartonline.sdk.impl.log.CapturedLog;
import in.tradesmartonline.sdk.models.UnknownMessage;
import org.junit.jupiter.api.Test;

/**
 * §9.2 "inbound parsing never throws": a model parser that fails with an unexpected exception (not
 * a model failure) still gives {@code UnknownMessage}, with one WARNING that names only the
 * exception type. In this package to reach {@link Protocol}'s parser seam.
 */
class ProtocolFailureTest {

  @Test
  void anUnexpectedParserFailureGivesUnknownMessageAndOneWarningNamingTheType() {
    CapturedLog captured = CapturedLog.create("tradesmart.stream");

    Protocol.Inbound inbound =
        Protocol.parse(
            "{\"t\":\"tf\",\"e\":\"NSE\",\"tk\":\"22\",\"lp\":\"SECRETVALUE\"}",
            captured.log(),
            (wire, ctx) -> {
              throw new IllegalStateException("broken with SECRETVALUE");
            });

    assertThat(inbound.message()).isInstanceOf(UnknownMessage.class);
    assertThat(inbound.message().t()).isEqualTo("tf");
    assertThat(inbound.message().raw()).containsEntry("lp", "SECRETVALUE");
    assertThat(inbound.wire()).isNotNull();
    assertThat(captured.messages("WARN"))
        .containsExactly(
            "Unparseable \"tf\" stream message delivered as UnknownMessage: IllegalStateException");
    assertThat(captured.anyContains("SECRETVALUE")).isFalse();
  }
}
