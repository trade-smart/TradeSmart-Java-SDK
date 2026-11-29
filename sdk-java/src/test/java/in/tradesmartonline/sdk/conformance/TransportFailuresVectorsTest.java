package in.tradesmartonline.sdk.conformance;

import static org.assertj.core.api.Assertions.assertThat;

import in.tradesmartonline.sdk.AsyncTradeSmart;
import in.tradesmartonline.sdk.TestClients;
import in.tradesmartonline.sdk.TradeSmart;
import in.tradesmartonline.sdk.errors.OrderStatusUnknownException;
import in.tradesmartonline.sdk.support.Harness;
import in.tradesmartonline.sdk.support.InMemoryTransport;
import in.tradesmartonline.sdk.support.VectorCalls;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * {@code transport_failures.json} (§5.1, §5.2): a failure while sending, per kind and per call, on
 * both clients: the error and how many requests were sent (a write is never retried; a read is
 * retried for {@code NetworkError} and {@code RequestTimeoutError}, three attempts with an instant
 * back-off; an error from the caller's own hook is never retried). {@code keyboard_interrupt} is
 * mapped as in {@link OutcomeWordsVectorsTest}. The order, GTT and OCO writes run through the typed
 * methods ({@link VectorCalls}).
 */
class TransportFailuresVectorsTest {

  static Stream<Arguments> cases() {
    List<Arguments> out = new ArrayList<>();
    for (VectorFiles.VectorCase c : VectorFiles.load("transport_failures.json").cases()) {
      for (OutcomeWordsVectorsTest.Client client : OutcomeWordsVectorsTest.Client.values()) {
        out.add(Arguments.of(c.name(), client, c));
      }
    }
    return out.stream();
  }

  @ParameterizedTest(name = "{0} [{1}]")
  @MethodSource("cases")
  void vector(String name, OutcomeWordsVectorsTest.Client client, VectorFiles.VectorCase c)
      throws Exception {
    Map<?, ?> input = (Map<?, ?>) c.input();
    Map<?, ?> expected = (Map<?, ?>) c.expected();
    assertThat(input).isNotNull();
    assertThat(expected).isNotNull();
    String call = (String) input.get("call");
    String failure = (String) input.get("failure");
    boolean interrupt = failure.equals("keyboard_interrupt");

    Harness h = new Harness();
    // Enough replies for every attempt: a call that retries wrongly shows in the request count.
    for (int i = 0; i < 3; i++) {
      h.transport.reply(interrupt ? InMemoryTransport.hang() : InMemoryTransport.failure(failure));
    }
    TradeSmart.Options options =
        TradeSmart.Options.builder().accessToken("synthetic-token").build();

    Throwable error;
    if (client == OutcomeWordsVectorsTest.Client.SYNC) {
      try (TradeSmart ts = TestClients.sync(VectorCalls.CLIENT_ID, options, h.wiring())) {
        if (interrupt) {
          h.transport.afterSent(() -> Thread.currentThread().interrupt());
        }
        error = OutcomeWordsVectorsTest.syncError(() -> VectorCalls.run(ts, call));
        if (interrupt) {
          assertThat(Thread.interrupted()).as("interrupt flag set afterwards").isTrue();
        }
      }
    } else {
      try (AsyncTradeSmart ts = TestClients.async(VectorCalls.CLIENT_ID, options, h.wiring())) {
        AtomicReference<@Nullable CompletableFuture<Object>> pending = new AtomicReference<>();
        if (interrupt) {
          h.transport.afterSent(() -> OutcomeWordsVectorsTest.awaitSet(pending).cancel(true));
        }
        CompletableFuture<Object> future = VectorCalls.run(ts, call);
        pending.set(future);
        error = OutcomeWordsVectorsTest.asyncError(future);
      }
    }

    assertThat(error).as("the call failed").isNotNull();
    assertThat(VectorCalls.errorName(error)).isEqualTo(expected.get("error"));
    assertThat(h.transport.count())
        .as("requests")
        .isEqualTo((int) OutcomeWordsVectorsTest.number(expected.get("requests")));
    if (error instanceof OrderStatusUnknownException unknown) {
      assertThat(unknown.getMessage())
          .contains(call.contains("gtt") ? "check pending_gtts()" : "check orders()")
          .doesNotContain("synthetic-token");
      assertThat(unknown.getCause()).isNull();
    }
  }
}
