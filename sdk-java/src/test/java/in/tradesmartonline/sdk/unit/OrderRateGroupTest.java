package in.tradesmartonline.sdk.unit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import in.tradesmartonline.sdk.AsyncTradeSmart;
import in.tradesmartonline.sdk.ClientConfig;
import in.tradesmartonline.sdk.TestClients;
import in.tradesmartonline.sdk.TradeSmart;
import in.tradesmartonline.sdk.errors.RateLimitException;
import in.tradesmartonline.sdk.impl.wire.RequestNames;
import in.tradesmartonline.sdk.params.RequestParams;
import in.tradesmartonline.sdk.support.FakeSleeper;
import in.tradesmartonline.sdk.support.Harness;
import in.tradesmartonline.sdk.support.InMemoryTransport;
import in.tradesmartonline.sdk.support.VectorCalls;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * The {@code orders} rate group: place, modify, cancel and exit share one client-side order limit
 * (sdk-behaviour.md §3.4; TradeSmart, 2026-12-05: 600 order calls per user per minute,
 * modifications and cancellations included). Runs the real clients on a frozen limiter clock
 * against an in-memory transport that acknowledges every call.
 */
class OrderRateGroupTest {

  private static final String ORDER_OK =
      "{\"stat\":\"Ok\",\"norenordno\":\"26120500000001\",\"request_time\":\"10:00:00 05-12-2026\"}";
  private static final String CANCEL_OK =
      "{\"stat\":\"Ok\",\"request_time\":\"10:00:00 05-12-2026\"}";
  private static final String GTT_DELETED =
      "{\"stat\":\"OI deleted\",\"al_id\":\"26120500000002\"}";
  private static final String OCO_REPLACED =
      "{\"stat\":\"OI replaced\",\"al_id\":\"26120500000003\"}";
  private static final String OCO_DELETED =
      "{\"stat\":\"OI deleted\",\"al_id\":\"26120500000003\"}";

  private final Harness h = new Harness();
  private final FakeSleeper sleeper = new FakeSleeper(h.limiterClock);

  @BeforeEach
  void wireTheSleeper() {
    h.sleeper = sleeper;
  }

  private static String ack(String call) {
    return "cancel_order".equals(call) ? CANCEL_OK : ORDER_OK;
  }

  private void replies(String body, int n) {
    for (int i = 0; i < n; i++) {
      h.transport.reply(InMemoryTransport.ok(body));
    }
  }

  private static TradeSmart.Options options(ClientConfig config) {
    return TradeSmart.Options.builder().accessToken("synthetic-token").config(config).build();
  }

  private TradeSmart sync(ClientConfig config) {
    return TestClients.sync(VectorCalls.CLIENT_ID, options(config), h.wiring());
  }

  private AsyncTradeSmart async(ClientConfig config) {
    return TestClients.async(VectorCalls.CLIENT_ID, options(config), h.wiring());
  }

  private static ClientConfig raise() {
    return ClientConfig.builder().rateLimitMode("raise").build();
  }

  @Test
  void theDefaultPerMinuteIs600() {
    assertThat(ClientConfig.defaults().orderRateLimitPerMinute()).isEqualTo(600);
  }

  @Test
  void theFiveCountedEndpointsShareTheOrdersGroupAndTheOthersAreUnchanged() {
    assertThat(RequestNames.ORDERS_GROUP).isEqualTo("orders");
    for (String name :
        Set.of("PlaceOrder", "PlaceMultiOrder", "ModifyOrder", "CancelOrder", "ExitSNOOrder")) {
      assertThat(RequestNames.canonical(name).rateGroup()).as(name).isEqualTo("orders");
    }
    for (String name :
        Set.of(
            "PlaceGTTOrder",
            "ModifyGTTOrder",
            "CancelGTTOrder",
            "PlaceOCOOrder",
            "ModifyOCOOrder",
            "CancelOCOOrder",
            "PlaceIceBergOrder",
            "ModifyIceBergOrder",
            "CancelIceBergOrder")) {
      assertThat(RequestNames.canonical(name).rateGroup()).as(name).isNull();
    }
    assertThat(RequestNames.canonical("GetQuotes").rateGroup()).isEqualTo("quotes");
    assertThat(RequestNames.canonical("GetQuotesMultiple").rateGroup()).isEqualTo("quotes");
    assertThat(RequestNames.canonical("TPSeries").rateGroup()).isEqualTo("tpseries");
    assertThat(RequestNames.canonical("GetOptionChain").rateGroup()).isEqualTo("option_chain");
  }

  @ParameterizedTest
  @ValueSource(strings = {"modify_order", "cancel_order", "exit_order"})
  void aCallCountsPerSecondAndIsRefusedWithoutSendingOnTheBlockingClient(String call) {
    replies(ack(call), 10);
    try (TradeSmart ts = sync(raise())) {
      for (int i = 0; i < 10; i++) {
        VectorCalls.run(ts, call);
      }
      assertThatThrownBy(() -> VectorCalls.run(ts, call))
          .isInstanceOfSatisfying(
              RateLimitException.class,
              e -> {
                assertThat(e).hasMessage("client-side rate limit for orders (10 per second)");
                assertThat(e.httpStatus()).isNull();
                assertThat(e.retryAfter()).isEqualTo(Duration.ofSeconds(1));
                assertThat(e.endpoint())
                    .isEqualTo(
                        Map.of(
                                "modify_order", "ModifyOrder",
                                "cancel_order", "CancelOrder",
                                "exit_order", "ExitSNOOrder")
                            .get(call));
              });
    }
    assertThat(h.transport.count()).isEqualTo(10);
  }

  @ParameterizedTest
  @ValueSource(strings = {"modify_order", "cancel_order", "exit_order"})
  void aCallCountsPerSecondAndIsRefusedWithoutSendingOnTheAsyncClient(String call)
      throws Exception {
    replies(ack(call), 10);
    try (AsyncTradeSmart ts = async(raise())) {
      for (int i = 0; i < 10; i++) {
        VectorCalls.run(ts, call).get(10, TimeUnit.SECONDS);
      }
      assertThatThrownBy(() -> VectorCalls.run(ts, call).get(10, TimeUnit.SECONDS))
          .isInstanceOf(ExecutionException.class)
          .cause()
          .isInstanceOfSatisfying(
              RateLimitException.class,
              e -> {
                assertThat(e).hasMessage("client-side rate limit for orders (10 per second)");
                assertThat(e.httpStatus()).isNull();
              });
    }
    assertThat(h.transport.count()).isEqualTo(10);
  }

  @ParameterizedTest
  @ValueSource(strings = {"modify_order", "cancel_order", "exit_order"})
  void aCallWaitsThenSendsOnTheBlockingClient(String call) {
    replies(ack(call), 11);
    try (TradeSmart ts = sync(ClientConfig.defaults())) {
      for (int i = 0; i < 11; i++) {
        VectorCalls.run(ts, call);
      }
    }
    assertThat(sleeper.sleeps()).hasSize(1);
    assertThat(sleeper.sleeps().get(0)).isPositive().isLessThanOrEqualTo(Duration.ofSeconds(1));
    assertThat(h.transport.count()).isEqualTo(11);
  }

  @ParameterizedTest
  @ValueSource(strings = {"modify_order", "cancel_order", "exit_order"})
  void aCallWaitsThenSendsOnTheAsyncClient(String call) throws Exception {
    replies(ack(call), 11);
    try (AsyncTradeSmart ts = async(ClientConfig.defaults())) {
      for (int i = 0; i < 11; i++) {
        VectorCalls.run(ts, call).get(10, TimeUnit.SECONDS);
      }
    }
    assertThat(sleeper.sleeps()).hasSize(1);
    assertThat(sleeper.sleeps().get(0)).isPositive().isLessThanOrEqualTo(Duration.ofSeconds(1));
    assertThat(h.transport.count()).isEqualTo(11);
  }

  @Test
  void modifyAndExitCountPerMinuteAndTheNextCancelIsRefusedByTheMinuteWindow() {
    replies(ORDER_OK, 600);
    ClientConfig config =
        ClientConfig.builder()
            .rateLimitMode("raise")
            .algoId("111111")
            .orderRateLimitPerSecond(30)
            .build();
    Instant start = h.limiterClock.instant();
    try (TradeSmart ts = sync(config)) {
      for (int i = 0; i < 600; i++) { // 20 a second: 300 places, 200 modifies, 100 exits
        h.limiterClock.set(start.plusMillis(i * 50L));
        VectorCalls.run(ts, i < 300 ? "place_order" : i < 500 ? "modify_order" : "exit_order");
      }
      assertThat(h.transport.count()).isEqualTo(600);
      h.limiterClock.set(start.plusMillis(59_950));
      assertThatThrownBy(() -> VectorCalls.run(ts, "cancel_order"))
          .isInstanceOfSatisfying(
              RateLimitException.class,
              e -> {
                assertThat(e).hasMessage("client-side rate limit for orders (600 per minute)");
                assertThat(e.endpoint()).isEqualTo("CancelOrder");
              });
    }
    assertThat(h.transport.count()).isEqualTo(600);
  }

  @ParameterizedTest
  @ValueSource(strings = {"cancelorder", " ModifyOrder/ ", "EXITSNOORDER"})
  void theRequestEscapeHatchCountsInTheSameWindow(String endpoint) {
    replies(ORDER_OK, 10);
    RequestParams flag = RequestParams.builder().stateChanging(true).build();
    try (TradeSmart ts = sync(raise())) {
      for (int i = 0; i < 10; i++) {
        ts.request(endpoint, Map.of("norenordno", "26120500000001"), flag);
      }
      assertThatThrownBy(() -> ts.request(endpoint, Map.of("norenordno", "1"), flag))
          .isInstanceOf(RateLimitException.class)
          .hasMessage("client-side rate limit for orders (10 per second)");
      assertThatThrownBy(() -> VectorCalls.run(ts, "cancel_order"))
          .isInstanceOf(RateLimitException.class); // the same window as the typed calls
    }
    assertThat(h.transport.count()).isEqualTo(10);
  }

  @Test
  void gttAndOcoWritesAreNotCountedAndAreSentWithTheWindowFull() {
    replies(CANCEL_OK, 10);
    h.transport.reply(
        InMemoryTransport.ok(GTT_DELETED),
        InMemoryTransport.ok(OCO_REPLACED),
        InMemoryTransport.ok(OCO_DELETED));
    try (TradeSmart ts = sync(raise())) {
      for (int i = 0; i < 10; i++) {
        VectorCalls.run(ts, "cancel_order");
      }
      assertThatThrownBy(() -> VectorCalls.run(ts, "cancel_order"))
          .isInstanceOf(RateLimitException.class);
      VectorCalls.run(ts, "cancel_gtt");
      VectorCalls.run(ts, "modify_oco");
      VectorCalls.run(ts, "cancel_oco");
    }
    assertThat(h.transport.count()).isEqualTo(13);
  }

  @Test
  void theMinuteWindowIsNamedWhenItAloneRefuses() {
    replies(CANCEL_OK, 10);
    ClientConfig config =
        ClientConfig.builder().rateLimitMode("raise").orderRateLimitPerMinute(10).build();
    try (TradeSmart ts = sync(config)) {
      for (int i = 0; i < 10; i++) {
        h.limiterClock.advance(Duration.ofSeconds(1)); // the second window never refuses
        VectorCalls.run(ts, "cancel_order");
      }
      assertThatThrownBy(() -> VectorCalls.run(ts, "cancel_order"))
          .isInstanceOf(RateLimitException.class)
          .hasMessage("client-side rate limit for orders (10 per minute)");
    }
  }
}
