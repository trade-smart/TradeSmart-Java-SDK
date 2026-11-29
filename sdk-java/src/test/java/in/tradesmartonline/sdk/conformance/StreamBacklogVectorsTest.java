package in.tradesmartonline.sdk.conformance;

import static org.assertj.core.api.Assertions.assertThat;

import in.tradesmartonline.sdk.impl.json.JsonNumber;
import in.tradesmartonline.sdk.impl.json.JsonWriter;
import in.tradesmartonline.sdk.impl.log.CapturedLog;
import in.tradesmartonline.sdk.impl.stream.Backlog;
import in.tradesmartonline.sdk.impl.stream.Protocol;
import in.tradesmartonline.sdk.models.StreamMessage;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * {@code stream_backlog.json}: the delivery buffer's backpressure merge rule (sdk-behaviour.md
 * §9.7). Each {@code put} is handed to the buffer exactly as received (the wire object as a frame,
 * parsed by the stream protocol); each {@code take} takes that many entries as the consumer would;
 * the rest is drained at the end. The delivered wire objects, the merge count and the two WARNINGs
 * are compared.
 */
class StreamBacklogVectorsTest {

  static Stream<Arguments> cases() {
    return VectorFiles.load("stream_backlog.json").cases().stream()
        .map(c -> Arguments.of(c.name(), c));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("cases")
  void vector(String name, VectorFiles.VectorCase c) throws Exception {
    Map<?, ?> input = (Map<?, ?>) c.input();
    Map<?, ?> expected = (Map<?, ?>) c.expected();
    assertThat(input).isNotNull();
    assertThat(expected).isNotNull();
    CapturedLog log = CapturedLog.create("tradesmart.stream");
    int limit = number(input.get("limit"));
    Backlog<String> backlog = new Backlog<>(limit, log.log());

    List<Map<String, @Nullable Object>> delivered = new ArrayList<>();
    for (Object item : (List<?>) input.get("ops")) {
      Map<?, ?> op = (Map<?, ?>) item;
      if (op.containsKey("put")) {
        Protocol.Inbound inbound = Protocol.parse(frame((Map<?, ?>) op.get("put")), log.log());
        backlog.put(inbound.message(), inbound.wire());
      } else {
        int n = number(op.get("take"));
        for (int i = 0; i < n; i++) {
          delivered.add(wire(backlog.poll()));
        }
      }
    }
    for (Backlog.Item<String> item : backlog.drain()) {
      delivered.add(wire(item));
    }

    assertThat(delivered).isEqualTo(expected.get("delivered"));
    assertThat(backlog.merged()).isEqualTo((long) number(expected.get("merged")));
    List<String> warnings = new ArrayList<>();
    for (String message : log.messages("WARN")) {
      if (message.startsWith("Stream consumer is falling behind")) {
        warnings.add("merging_started");
      } else if (message.startsWith("Stream consumer caught up")) {
        warnings.add("caught_up");
      } else {
        warnings.add(message);
      }
    }
    assertThat(warnings).isEqualTo(expected.get("warnings"));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("cases")
  void mergedEntriesAreDeliveredAsRebuiltMessages(String name, VectorFiles.VectorCase c) {
    Map<?, ?> input = (Map<?, ?>) c.input();
    assertThat(input).isNotNull();
    CapturedLog log = CapturedLog.create("tradesmart.stream");
    Backlog<String> backlog = new Backlog<>(number(input.get("limit")), log.log());
    for (Object item : (List<?>) input.get("ops")) {
      Map<?, ?> op = (Map<?, ?>) item;
      if (op.containsKey("put")) {
        Protocol.Inbound inbound = Protocol.parse(frame((Map<?, ?>) op.get("put")), log.log());
        backlog.put(inbound.message(), inbound.wire());
      }
    }
    for (Backlog.Item<String> item : backlog.drain()) {
      Backlog.Delivery<String> delivery = (Backlog.Delivery<String>) item;
      StreamMessage message = delivery.message();
      Map<String, @Nullable Object> wire = delivery.wire();
      assertThat(wire).isNotNull();
      // The typed message carries every merged field: its raw() is the delivered wire object.
      assertThat(message.t()).isEqualTo(wire.get("t"));
      assertThat(message.raw()).isEqualTo(wire);
    }
  }

  private static int number(@Nullable Object value) {
    assertThat(value).isInstanceOf(JsonNumber.class);
    return Integer.parseInt(((JsonNumber) value).text());
  }

  private static String frame(Map<?, ?> wire) {
    Map<String, Object> out = new LinkedHashMap<>();
    wire.forEach((k, v) -> out.put((String) k, v));
    return JsonWriter.write(out);
  }

  private static Map<String, @Nullable Object> wire(Backlog.@Nullable Item<String> item) {
    assertThat(item).isInstanceOf(Backlog.Delivery.class);
    Map<String, @Nullable Object> wire = ((Backlog.Delivery<String>) item).wire();
    assertThat(wire).isNotNull();
    return new LinkedHashMap<>(wire);
  }
}
