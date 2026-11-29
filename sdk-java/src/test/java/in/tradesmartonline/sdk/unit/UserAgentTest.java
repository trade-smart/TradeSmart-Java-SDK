package in.tradesmartonline.sdk.unit;

import static org.assertj.core.api.Assertions.assertThat;

import in.tradesmartonline.sdk.ClientConfig;
import in.tradesmartonline.sdk.impl.wire.UserAgent;
import org.junit.jupiter.api.Test;

/** The one User-Agent helper shared by the REST transport and the stream handshake (§3.1). */
class UserAgentTest {

  @Test
  void theDefaultIsTheSdkToken() {
    assertThat(UserAgent.of(ClientConfig.defaults())).isEqualTo("tradesmart-java/2.1.0");
  }

  @Test
  void aConfiguredValueGetsTheTokenAppended() {
    assertThat(UserAgent.of(ClientConfig.builder().userAgent("my-app/1.0").build()))
        .isEqualTo("my-app/1.0 tradesmart-java/2.1.0");
  }

  @Test
  void aValueAlreadyHoldingTheTokenIsKept() {
    assertThat(UserAgent.of(ClientConfig.builder().userAgent("x tradesmart-java/2.1.0 y").build()))
        .isEqualTo("x tradesmart-java/2.1.0 y");
  }
}
