package in.tradesmartonline.sdk.unit;

import static org.assertj.core.api.Assertions.assertThat;

import in.tradesmartonline.sdk.cli.CallbackServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** The two checks the login callback runs before it can claim the single code. */
class CallbackChecksTest {

  @ParameterizedTest
  @ValueSource(
      strings = {
        "127.0.0.1:8080",
        "localhost:8080",
        "LOCALHOST:8080",
        "[::1]:8080",
        "localhost",
        "127.0.0.1",
        "0.0.0.0:8080",
        "localhost:1",
        "localhost:65535"
      })
  void aLoopbackOrListenHostIsAllowed(String host) {
    assertThat(CallbackServer.hostAllowed(host, "0.0.0.0")).isTrue();
  }

  @Test
  void theListenHostIsAllowed() {
    assertThat(CallbackServer.hostAllowed("10.1.2.3:9", "10.1.2.3")).isTrue();
    assertThat(CallbackServer.hostAllowed("10.1.2.3", "10.1.2.3")).isTrue();
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "127.0.0.1.evil.test:8080",
        "example.com",
        "example.com:8080",
        "localhost:notaport",
        "localhost:123456",
        "localhost:",
        "localhost evil",
        "local host",
        "[::1",
        "10.1.2.3:9",
        ""
      })
  void anyOtherHostIsRefused(String host) {
    assertThat(CallbackServer.hostAllowed(host, "127.0.0.1")).isFalse();
  }

  @Test
  void aPortInNonAsciiDigitsIsRefused() {
    String port = Character.toString(0x663) + Character.toString(0x664);
    assertThat(CallbackServer.hostAllowed("localhost:" + port, "127.0.0.1")).isFalse();
  }

  @Test
  void aMissingHostIsRefused() {
    assertThat(CallbackServer.hostAllowed(null, "127.0.0.1")).isFalse();
  }

  @Test
  void anImageOrAFetchIsNotANavigation() {
    assertThat(CallbackServer.notANavigation("cors", null)).isTrue();
    assertThat(CallbackServer.notANavigation(null, "image")).isTrue();
    assertThat(CallbackServer.notANavigation("no-cors", "script")).isTrue();
    assertThat(CallbackServer.notANavigation("navigate", "image")).isTrue();
    assertThat(CallbackServer.notANavigation("cors", "document")).isTrue();
  }

  @Test
  void aPageLoadOrNoHeadersIsAccepted() {
    assertThat(CallbackServer.notANavigation("navigate", "document")).isFalse();
    assertThat(CallbackServer.notANavigation(" Navigate ", " DOCUMENT ")).isFalse();
    assertThat(CallbackServer.notANavigation("navigate", null)).isFalse();
    assertThat(CallbackServer.notANavigation(null, "document")).isFalse();
    assertThat(CallbackServer.notANavigation(null, null)).isFalse();
  }
}
