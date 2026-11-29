package in.tradesmartonline.sdk.impl.stream;

import static org.assertj.core.api.Assertions.assertThat;

import in.tradesmartonline.sdk.impl.log.CapturedLog;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

/** The backlog's control entries: a barrier (connection events) and a signal (chain updates). */
class BacklogTest {

  private final CapturedLog log = CapturedLog.create("tradesmart.stream");

  private static String feed(String lastPrice) {
    return "{\"t\":\"tf\",\"e\":\"NSE\",\"tk\":\"22\",\"lp\":\"" + lastPrice + "\"}";
  }

  private void put(Backlog<String> backlog, String frame) {
    Protocol.Inbound inbound = Protocol.parse(frame, log.log());
    backlog.put(inbound.message(), inbound.wire());
  }

  private static @Nullable Object lastPrice(Backlog.Item<String> item) {
    Map<String, @Nullable Object> wire = ((Backlog.Delivery<String>) item).wire();
    assertThat(wire).isNotNull();
    return wire.get("lp");
  }

  @Test
  void aFeedMergesAcrossASignal() {
    Backlog<String> backlog = new Backlog<>(1, log.log());
    put(backlog, feed("1.00"));
    backlog.putSignal("chain");
    put(backlog, feed("2.00"));

    assertThat(backlog.size()).isEqualTo(2);
    assertThat(backlog.merged()).isEqualTo(1);
    List<Backlog.Item<String>> items = backlog.drain();
    assertThat(lastPrice(items.get(0))).isEqualTo("2.00");
    assertThat(items.get(1)).isEqualTo(new Backlog.Control<>("chain"));
  }

  @Test
  void nothingMergesAcrossAControlEntry() {
    Backlog<String> backlog = new Backlog<>(1, log.log());
    put(backlog, feed("1.00"));
    backlog.putControl("connect");
    put(backlog, feed("2.00"));

    assertThat(backlog.size()).isEqualTo(3);
    assertThat(backlog.merged()).isZero();
    List<Backlog.Item<String>> items = backlog.drain();
    assertThat(lastPrice(items.get(0))).isEqualTo("1.00");
    assertThat(items.get(1)).isEqualTo(new Backlog.Control<>("connect"));
    assertThat(lastPrice(items.get(2))).isEqualTo("2.00");
  }
}
