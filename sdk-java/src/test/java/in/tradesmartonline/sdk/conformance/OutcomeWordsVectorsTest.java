package in.tradesmartonline.sdk.conformance;

import static org.assertj.core.api.Assertions.assertThat;

import in.tradesmartonline.sdk.AccessToken;
import in.tradesmartonline.sdk.AsyncTradeSmart;
import in.tradesmartonline.sdk.ClientConfig;
import in.tradesmartonline.sdk.TestClients;
import in.tradesmartonline.sdk.TradeSmart;
import in.tradesmartonline.sdk.impl.json.JsonNumber;
import in.tradesmartonline.sdk.params.RequestParams;
import in.tradesmartonline.sdk.support.Harness;
import in.tradesmartonline.sdk.support.InMemoryTransport;
import in.tradesmartonline.sdk.support.VectorCalls;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * {@code outcome_words.json} (§5.6): the order outcome line, the WARNING, the error and the number
 * of requests of one call, on both clients, through the in-memory transport.
 *
 * <p>{@code keyboard_interrupt} (an interruption after the request was handed over) is Java's
 * nearest form (docs/threads-and-cancellation.md): the blocking client's calling thread is
 * interrupted from {@code onSent} while it waits for the answer; the async client's future is
 * cancelled from {@code onSent}. Either way the call ends with {@link CancellationException}, the
 * line is {@code unknown} with the outcome WARNING, and the order is never resent. The order, GTT
 * and OCO writes run through the typed methods ({@link VectorCalls}).
 */
class OutcomeWordsVectorsTest {

  /** Which client runs a case. */
  enum Client {
    SYNC,
    ASYNC
  }

  private static final String ACK =
      "{\"stat\":\"Ok\",\"norenordno\":\"26111000000001\",\"request_time\":\"10:00:00 10-11-2026\"}";

  static Stream<Arguments> cases() {
    List<Arguments> out = new ArrayList<>();
    for (VectorFiles.VectorCase c : VectorFiles.load("outcome_words.json").cases()) {
      for (Client client : Client.values()) {
        out.add(Arguments.of(c.name(), client, c));
      }
    }
    return out.stream();
  }

  @ParameterizedTest(name = "{0} [{1}]")
  @MethodSource("cases")
  @SuppressWarnings("try") // a case closes the client inside its try block
  void vector(String name, Client client, VectorFiles.VectorCase c) throws Exception {
    Map<?, ?> input = (Map<?, ?>) c.input();
    Map<?, ?> expected = (Map<?, ?>) c.expected();
    assertThat(input).isNotNull();
    assertThat(expected).isNotNull();

    Harness h = new Harness();
    ClientConfig config =
        ClientConfig.builder()
            .rateLimitMode((String) input.get("rate_limit_mode"))
            .orderRateLimitMaxWait(number(input.get("order_rate_limit_max_wait")))
            .orderRateLimitPerMinute((int) number(input.get("order_rate_limit_per_minute")))
            .build();
    TradeSmart.Options.Builder options = TradeSmart.Options.builder().config(config);
    switch ((String) input.get("token")) {
      case "valid" -> options.accessToken("synthetic-token");
      case "expired" ->
          options.accessToken(AccessToken.of("synthetic-token", OffsetDateTime.now().minusDays(3)));
      case "none" -> {}
      default -> throw new AssertionError("unknown token kind");
    }
    int prior = (int) number(input.get("prior_orders"));
    for (int i = 0; i < prior; i++) {
      h.transport.reply(InMemoryTransport.ok(ACK));
    }
    boolean interrupt = false;
    for (Object item : (List<?>) input.get("replies")) {
      Map<?, ?> reply = (Map<?, ?>) item;
      Object failure = reply.get("failure");
      if ("keyboard_interrupt".equals(failure)) {
        interrupt = true;
        h.transport.reply(InMemoryTransport.hang());
      } else if (failure != null) {
        h.transport.reply(InMemoryTransport.failure((String) failure));
      } else {
        Object status = reply.get("status");
        h.transport.reply(
            InMemoryTransport.status(
                status == null ? 200 : (int) number(status), (String) reply.get("body")));
      }
    }
    String call =
        Boolean.TRUE.equals(input.get("invalid_parameters"))
            ? "place_order_invalid"
            : (String) input.get("call");

    Throwable error;
    if (client == Client.SYNC) {
      try (TradeSmart ts = TestClients.sync(VectorCalls.CLIENT_ID, options.build(), h.wiring())) {
        for (int i = 0; i < prior; i++) {
          ts.request("PlaceOrder", Map.of("exch", "NSE"), placeOrderFlag());
        }
        reset(h);
        moveClock(h, input);
        if (Boolean.TRUE.equals(input.get("closed"))) {
          ts.close();
        }
        if (interrupt) {
          h.transport.afterSent(() -> Thread.currentThread().interrupt());
        }
        error = syncError(() -> VectorCalls.run(ts, call));
        if (interrupt) {
          assertThat(Thread.interrupted()).as("interrupt flag set afterwards").isTrue();
        }
      }
    } else {
      try (AsyncTradeSmart ts =
          TestClients.async(VectorCalls.CLIENT_ID, options.build(), h.wiring())) {
        for (int i = 0; i < prior; i++) {
          ts.request("PlaceOrder", Map.of("exch", "NSE"), placeOrderFlag())
              .get(10, TimeUnit.SECONDS);
        }
        reset(h);
        moveClock(h, input);
        if (Boolean.TRUE.equals(input.get("closed"))) {
          ts.close();
        }
        AtomicReference<@Nullable CompletableFuture<Object>> pending = new AtomicReference<>();
        if (interrupt) {
          h.transport.afterSent(() -> awaitSet(pending).cancel(true));
        }
        CompletableFuture<Object> future = VectorCalls.run(ts, call);
        pending.set(future);
        error = asyncError(future);
      }
    }

    Object expectedError = expected.get("error");
    if (expectedError == null) {
      assertThat(error).as("the call returned").isNull();
    } else {
      assertThat(error).as("the call failed").isNotNull();
      assertThat(VectorCalls.errorName(error)).isEqualTo(expectedError);
    }
    assertThat(h.transport.count())
        .as("requests")
        .isEqualTo((int) number(expected.get("requests")));
    Object info = expected.get("info");
    assertThat(h.outcomeLines()).isEqualTo(info == null ? List.of() : List.of(info));
    Object message = expected.get("message");
    if (message != null) {
      assertThat(error).as("the refusal").isNotNull();
      assertThat(error).hasMessage((String) message);
    }
    Object warning = expected.get("warning");
    assertThat(h.outcomeWarnings()).isEqualTo(warning == null ? List.of() : List.of(warning));
  }

  private static RequestParams placeOrderFlag() {
    return RequestParams.builder().stateChanging(true).build();
  }

  /**
   * Moves the frozen limiter clock to the case's {@code call_at} seconds (prior orders ran at 0).
   */
  private static void moveClock(Harness h, Map<?, ?> input) {
    h.limiterClock.advance(Duration.ofSeconds((long) number(input.get("call_at"))));
  }

  private static void reset(Harness h) {
    h.orders.clear();
    h.transport.clearRequests();
  }

  /** What a blocking call threw, or {@code null} when it returned. */
  static @Nullable Throwable syncError(Runnable call) {
    try {
      call.run();
      return null;
    } catch (RuntimeException e) {
      return e;
    }
  }

  /** What an async call's future failed with, or {@code null} when it completed normally. */
  static @Nullable Throwable asyncError(CompletableFuture<?> future) throws Exception {
    try {
      future.get(10, TimeUnit.SECONDS);
      return null;
    } catch (CancellationException e) {
      return e;
    } catch (ExecutionException e) {
      Throwable cause = e.getCause();
      assertThat(cause).isNotNull();
      return cause;
    }
  }

  static <T> T awaitSet(AtomicReference<@Nullable T> ref) {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
    while (true) {
      T value = ref.get();
      if (value != null) {
        return value;
      }
      if (System.nanoTime() - deadline > 0) {
        throw new AssertionError("the future was never handed to the test");
      }
      Thread.onSpinWait();
    }
  }

  static double number(Object value) {
    return Double.parseDouble(((JsonNumber) value).text());
  }
}
