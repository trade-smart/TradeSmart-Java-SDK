package in.tradesmartonline.sdk.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import in.tradesmartonline.sdk.AsyncTradeSmart;
import in.tradesmartonline.sdk.ClientConfig;
import in.tradesmartonline.sdk.TestClients;
import in.tradesmartonline.sdk.TradeSmart;
import in.tradesmartonline.sdk.enums.Exchange;
import in.tradesmartonline.sdk.enums.GttValidity;
import in.tradesmartonline.sdk.enums.OrderType;
import in.tradesmartonline.sdk.enums.Product;
import in.tradesmartonline.sdk.enums.TransactionType;
import in.tradesmartonline.sdk.enums.Validity;
import in.tradesmartonline.sdk.errors.OrderRejectedException;
import in.tradesmartonline.sdk.errors.OrderStatusUnknownException;
import in.tradesmartonline.sdk.errors.RequestValidationException;
import in.tradesmartonline.sdk.impl.call.ClientCore;
import in.tradesmartonline.sdk.impl.call.RateLimiter;
import in.tradesmartonline.sdk.impl.call.Sleeper;
import in.tradesmartonline.sdk.params.ModifyOcoParams;
import in.tradesmartonline.sdk.params.OcoLeg;
import in.tradesmartonline.sdk.params.PlaceOcoParams;
import in.tradesmartonline.sdk.support.Harness;
import in.tradesmartonline.sdk.support.InMemoryTransport;
import in.tradesmartonline.sdk.support.LoopbackServer;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The OCO writes end to end (§2.9, §4.2.1, §5.6): both clients against a loopback server that
 * answers each endpoint with its {@code specifications/test-fixtures/*_oco_*.json}; never resent;
 * numerically equal triggers refused whatever their text; a cancellation after sending is an
 * unknown outcome; {@code modifyOco} has no default validities.
 */
@Timeout(60)
class OcoTest {

  private static final Path FIXTURES = Path.of("..", "specifications", "test-fixtures");

  private static final String ALERT_ID = "26111800000001";

  /** The endpoint each fixture answers. */
  private static final Map<String, String> FIXTURE_OF =
      Map.of(
          "PlaceOCOOrder", "place_oco_success.json",
          "ModifyOCOOrder", "modify_oco_success.json",
          "CancelOCOOrder", "cancel_oco_success.json");

  /** What the server answers instead of the fixture ({@code null}: the fixture). */
  private volatile LoopbackServer.@Nullable Answer override;

  private final Harness h = new Harness();
  private LoopbackServer server;
  private TradeSmart sync;
  private AsyncTradeSmart async;

  @BeforeEach
  void start() throws IOException {
    server =
        new LoopbackServer(
            request -> {
              LoopbackServer.Answer answer = override;
              if (answer != null) {
                return answer;
              }
              String endpoint = request.path().substring(request.path().lastIndexOf('/') + 1);
              return new LoopbackServer.Answer(200, fixture(FIXTURE_OF.get(endpoint)));
            });
    ClientConfig config = ClientConfig.builder().baseUrl(server.baseUrl()).build();
    TradeSmart.Options options =
        TradeSmart.Options.builder().accessToken("synthetic-token").config(config).build();
    ClientCore.Wiring wiring =
        new ClientCore.Wiring(
            null,
            Clock.systemUTC(),
            RateLimiter.monotonicClock(),
            Sleeper.system(),
            h.orders.log(),
            h.transportLog.log(),
            h.root.log());
    sync = TestClients.sync("TEST123", options, wiring);
    async = TestClients.async("TEST123", options, wiring);
  }

  @AfterEach
  void stop() {
    sync.close();
    async.close();
    server.close();
  }

  private static String fixture(String name) throws IOException {
    return Files.readString(FIXTURES.resolve(name), StandardCharsets.UTF_8);
  }

  /** Runs one call on both clients; asserts equal results and returns the blocking one. */
  private <T> T both(
      Function<TradeSmart, T> blocking, Function<AsyncTradeSmart, CompletableFuture<T>> future)
      throws Exception {
    T a = blocking.apply(sync);
    T b = future.apply(async).get(10, TimeUnit.SECONDS);
    assertThat(b).as("async equals sync").isEqualTo(a);
    return a;
  }

  private static OcoLeg leg(String trigger, String price) {
    return OcoLeg.builder().triggerValue(trigger).price(price).build();
  }

  /** A BUY OCO closing a short: stop-loss 1430 above target 1170. */
  private static PlaceOcoParams.Builder buy(OcoLeg stopLoss, OcoLeg target) {
    return PlaceOcoParams.builder()
        .exchange(Exchange.NSE)
        .tradingsymbol("RELIANCE-EQ")
        .transactionType(TransactionType.BUY)
        .quantity(1)
        .product(Product.CNC)
        .stopLoss(stopLoss)
        .target(target);
  }

  private static ModifyOcoParams.Builder modifyBuy() {
    return ModifyOcoParams.builder()
        .exchange(Exchange.NSE)
        .tradingsymbol("RELIANCE-EQ")
        .transactionType(TransactionType.BUY)
        .quantity(1)
        .product(Product.CNC)
        .stopLoss(leg("1430", "1440"))
        .target(leg("1170", "1160"));
  }

  private static List<List<Object>> locs(Throwable e) {
    return ((RequestValidationException) e).errors().stream().map(x -> x.loc()).toList();
  }

  @Test
  void theOcoWritesReturnTheServersAlertIdOnBothClients() throws Exception {
    PlaceOcoParams place = buy(leg("1430", "1440"), leg("1170", "1160")).build();
    assertThat(this.<String>both(c -> c.placeOco(place), c -> c.placeOco(place)))
        .isEqualTo(ALERT_ID);
    ModifyOcoParams modify =
        modifyBuy().validity(Validity.DAY).alertValidity(GttValidity.GTT).build();
    assertThat(
            this.<String>both(
                c -> c.modifyOco(ALERT_ID, modify), c -> c.modifyOco(ALERT_ID, modify)))
        .isEqualTo(ALERT_ID);
    assertThat(this.<String>both(c -> c.cancelOco(ALERT_ID), c -> c.cancelOco(ALERT_ID)))
        .isEqualTo(ALERT_ID);
    assertThat(server.seen).hasSize(6);
    assertThat(h.outcomeLines())
        .containsExactly(
            "PlaceOCOOrder accepted al_id=" + ALERT_ID,
            "PlaceOCOOrder accepted al_id=" + ALERT_ID,
            "ModifyOCOOrder accepted al_id=" + ALERT_ID,
            "ModifyOCOOrder accepted al_id=" + ALERT_ID,
            "CancelOCOOrder accepted al_id=" + ALERT_ID,
            "CancelOCOOrder accepted al_id=" + ALERT_ID);
    assertThat(h.outcomeWarnings()).isEmpty();
  }

  @Test
  void aModifyAnsweredInvalidOiIsRejected() throws Exception {
    override = new LoopbackServer.Answer(200, fixture("modify_oco_invalid.json"));
    ModifyOcoParams modify =
        modifyBuy().validity(Validity.DAY).alertValidity(GttValidity.GTT).build();
    assertThatThrownBy(() -> sync.modifyOco(ALERT_ID, modify))
        .isInstanceOf(OrderRejectedException.class)
        .hasMessage("Invalid Oi");
    assertThatThrownBy(() -> async.modifyOco(ALERT_ID, modify).get(10, TimeUnit.SECONDS))
        .isInstanceOf(ExecutionException.class)
        .cause()
        .isInstanceOf(OrderRejectedException.class)
        .hasMessage("Invalid Oi");
    assertThat(server.seen).hasSize(2);
  }

  @Test
  void a503IsUnknownAndNeverResent() {
    override = new LoopbackServer.Answer(503, "<html><body>503 Service Unavailable</body></html>");
    PlaceOcoParams place = buy(leg("1430", "1440"), leg("1170", "1160")).build();
    assertThatThrownBy(() -> sync.placeOco(place)).isInstanceOf(OrderStatusUnknownException.class);
    assertThat(server.seen).hasSize(1);
    assertThatThrownBy(() -> async.cancelOco(ALERT_ID).get(10, TimeUnit.SECONDS))
        .isInstanceOf(ExecutionException.class)
        .cause()
        .isInstanceOf(OrderStatusUnknownException.class);
    assertThat(server.seen).as("never resent").hasSize(2);
    assertThat(h.outcomeLines())
        .containsExactly(
            "PlaceOCOOrder unknown al_id=-", "CancelOCOOrder unknown al_id=" + ALERT_ID);
    assertThat(h.outcomeWarnings())
        .containsExactly(
            "PlaceOCOOrder: order status unknown; check pending_gtts() before acting",
            "CancelOCOOrder: order status unknown; check pending_gtts() before acting");
  }

  @Test
  void aConnectionResetAfterSendingIsUnknownWithOneRequest() {
    Harness reset = new Harness();
    reset.transport.reply(
        InMemoryTransport.failure("connection_reset"), InMemoryTransport.ok("{}"));
    TradeSmart.Options options =
        TradeSmart.Options.builder().accessToken("synthetic-token").build();
    try (TradeSmart ts = TestClients.sync("TEST123", options, reset.wiring())) {
      assertThatThrownBy(() -> ts.placeOco(buy(leg("1430", "1440"), leg("1170", "1160")).build()))
          .isInstanceOf(OrderStatusUnknownException.class);
    }
    assertThat(reset.transport.count()).isOne();
  }

  // --- trigger values: compared as numbers, sent as written --------------------------------------

  @Test
  void numericallyEqualTriggersWrittenDifferentlyAreRefused() {
    PlaceOcoParams decimalAndText =
        buy(
                OcoLeg.builder().triggerValue(new BigDecimal("1430.0")).price("1440").build(),
                OcoLeg.builder().triggerValue("1430").price("1420").build())
            .build();
    assertThatThrownBy(() -> sync.placeOco(decimalAndText))
        .isInstanceOf(RequestValidationException.class)
        .satisfies(e -> assertThat(locs(e)).containsExactly(List.of("oivariable")));
    PlaceOcoParams doubleAndText =
        buy(
                OcoLeg.builder().triggerValue(1430.1).price("1440").build(),
                OcoLeg.builder().triggerValue("1430.10").price("1420").build())
            .build();
    assertThatThrownBy(() -> async.placeOco(doubleAndText).get(10, TimeUnit.SECONDS))
        .isInstanceOf(ExecutionException.class)
        .cause()
        .isInstanceOf(RequestValidationException.class)
        .satisfies(e -> assertThat(locs(e)).containsExactly(List.of("oivariable")));
    assertThat(server.seen).as("nothing sent").isEmpty();
    assertThat(h.outcomeLines()).isEmpty();
  }

  @Test
  void eachTriggerIsSentAsWritten() throws Exception {
    PlaceOcoParams place =
        buy(
                OcoLeg.builder().triggerValue(new BigDecimal("1430.0")).price("1440").build(),
                OcoLeg.builder().triggerValue("1170").price("1160").build())
            .build();
    sync.placeOco(place);
    assertThat(server.seen).hasSize(1);
    String body = server.seen.get(0).body();
    assertThat(body).contains("\"d\":\"1430.0\"").contains("\"d\":\"1170\"");
  }

  // --- cancelled after sending: unknown, never resent --------------------------------------------

  @Test
  void anAsyncPlaceCancelledAfterSendingIsUnknownAndNeverResent() throws Exception {
    Harness hh = new Harness();
    AtomicReference<@Nullable CompletableFuture<String>> pending = new AtomicReference<>();
    hh.transport.reply(InMemoryTransport.hang()).afterSent(() -> awaitSet(pending).cancel(true));
    TradeSmart.Options options =
        TradeSmart.Options.builder().accessToken("synthetic-token").build();
    try (AsyncTradeSmart ts = TestClients.async("TEST123", options, hh.wiring())) {
      CompletableFuture<String> future =
          ts.placeOco(buy(leg("1430", "1440"), leg("1170", "1160")).build());
      pending.set(future);
      assertThatThrownBy(() -> future.get(10, TimeUnit.SECONDS))
          .isInstanceOf(CancellationException.class);
      Thread.sleep(200); // a resend would have happened by now
    }
    assertThat(hh.transport.count()).isOne();
    assertThat(hh.outcomeLines()).containsExactly("PlaceOCOOrder unknown al_id=-");
    // Contract §5.6 (interruptions): the outcome-unknown WARNING, pointing to pending_gtts().
    assertThat(hh.outcomeWarnings())
        .containsExactly("PlaceOCOOrder: outcome unknown - check pending_gtts()");
  }

  @Test
  void aBlockingCancelInterruptedAfterSendingKeepsTheFlag() {
    Harness hh = new Harness();
    hh.transport
        .reply(InMemoryTransport.hang())
        .afterSent(() -> Thread.currentThread().interrupt());
    TradeSmart.Options options =
        TradeSmart.Options.builder().accessToken("synthetic-token").build();
    try (TradeSmart ts = TestClients.sync("TEST123", options, hh.wiring())) {
      try {
        assertThatThrownBy(() -> ts.cancelOco(ALERT_ID)).isInstanceOf(CancellationException.class);
        assertThat(Thread.currentThread().isInterrupted()).as("interrupt flag set").isTrue();
      } finally {
        Thread.interrupted();
      }
    }
    assertThat(hh.transport.count()).isOne();
    assertThat(hh.outcomeLines()).containsExactly("CancelOCOOrder unknown al_id=" + ALERT_ID);
    assertThat(hh.outcomeWarnings())
        .containsExactly("CancelOCOOrder: outcome unknown - check pending_gtts()");
  }

  // --- modify parameters -------------------------------------------------------------------------

  @Test
  void modifyOcoWithoutValidityOrAlertValidityIsRefusedOnTheWireKey() {
    ModifyOcoParams noValidity = modifyBuy().alertValidity(GttValidity.GTT).build();
    assertThatThrownBy(() -> sync.modifyOco(ALERT_ID, noValidity))
        .isInstanceOf(RequestValidationException.class)
        .satisfies(
            e -> {
              assertThat(locs(e)).containsExactly(List.of("ret"));
              RequestValidationException.FieldError f =
                  ((RequestValidationException) e).errors().get(0);
              assertThat(f.type()).isEqualTo("missing");
              assertThat(f.msg()).isEqualTo("is required");
            });
    ModifyOcoParams noAlertValidity = modifyBuy().validity(Validity.DAY).build();
    assertThatThrownBy(() -> async.modifyOco(ALERT_ID, noAlertValidity).get(10, TimeUnit.SECONDS))
        .cause()
        .isInstanceOf(RequestValidationException.class)
        .satisfies(
            e -> {
              assertThat(locs(e)).containsExactly(List.of("validity"));
              assertThat(((RequestValidationException) e).errors().get(0).type())
                  .isEqualTo("missing");
            });
    assertThat(server.seen).as("nothing sent").isEmpty();
  }

  @Test
  void oneModifyOcoParamsIsReusable() throws Exception {
    ModifyOcoParams modify =
        modifyBuy().validity(Validity.DAY).alertValidity(GttValidity.DAY).build();
    sync.modifyOco(ALERT_ID, modify);
    sync.modifyOco(ALERT_ID, modify);
    assertThat(server.seen).hasSize(2);
    assertThat(server.seen.get(1).body()).isEqualTo(server.seen.get(0).body());
  }

  // ------------------------------------------------------------------ builders

  @Test
  void theParamsNeverShowAPriceOrSymbol() {
    OcoLeg leg =
        OcoLeg.builder()
            .triggerValue(1234.5)
            .price(new BigDecimal("1239.75"))
            .orderType(OrderType.SL)
            .triggerPrice(1236L)
            .build();
    PlaceOcoParams place = buy(leg, leg).tag("secret-tag").build();
    ModifyOcoParams modify = modifyBuy().stopLoss(leg).tag("secret-tag").build();
    for (String text : List.of(leg.toString(), place.toString(), modify.toString())) {
      assertThat(text)
          .doesNotContain("1234")
          .doesNotContain("1239")
          .doesNotContain("1236")
          .doesNotContain("RELIANCE")
          .doesNotContain("secret-tag");
    }
    assertThat(leg.triggerValue()).isEqualTo(new BigDecimal("1234.5"));
    assertThat(leg.orderType()).isEqualTo(OrderType.SL);
    assertThat(OcoLeg.builder().build().orderType()).isEqualTo(OrderType.LIMIT);
  }

  private static <T> T awaitSet(AtomicReference<@Nullable T> ref) {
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
}
