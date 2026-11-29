package in.tradesmartonline.sdk.conformance;

import static org.assertj.core.api.Assertions.assertThat;

import in.tradesmartonline.sdk.impl.stream.Protocol;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * {@code ws_connect_ack.json}: which {@code s} of the {@code ak} acknowledgement accepts the
 * connection (sdk-behaviour.md §9.1 step 5): trimmed, {@code ok} in any case.
 */
class WsConnectAckVectorsTest {

  static Stream<Arguments> cases() {
    return VectorFiles.load("ws_connect_ack.json").cases().stream()
        .map(c -> Arguments.of(c.name(), c));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("cases")
  void vector(String name, VectorFiles.VectorCase c) {
    Map<?, ?> input = (Map<?, ?>) c.input();
    Map<?, ?> expected = (Map<?, ?>) c.expected();
    assertThat(input).isNotNull();
    assertThat(expected).isNotNull();
    assertThat(Protocol.ackAccepted((String) input.get("s"))).isEqualTo(expected.get("accepted"));
  }
}
