package in.tradesmartonline.sdk.unit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import in.tradesmartonline.sdk.AccessToken;
import in.tradesmartonline.sdk.ApiEnvironment;
import in.tradesmartonline.sdk.AsyncTradeSmart;
import in.tradesmartonline.sdk.ClientConfig;
import in.tradesmartonline.sdk.TestClients;
import in.tradesmartonline.sdk.TradeSmart;
import in.tradesmartonline.sdk.enums.Exchange;
import in.tradesmartonline.sdk.enums.OrderType;
import in.tradesmartonline.sdk.enums.Product;
import in.tradesmartonline.sdk.enums.TransactionType;
import in.tradesmartonline.sdk.errors.AuthenticationException;
import in.tradesmartonline.sdk.errors.ConfigurationException;
import in.tradesmartonline.sdk.errors.OrderRejectedException;
import in.tradesmartonline.sdk.errors.OrderStatusUnknownException;
import in.tradesmartonline.sdk.impl.call.ClientCore;
import in.tradesmartonline.sdk.impl.call.Sleeper;
import in.tradesmartonline.sdk.impl.json.JsonReader;
import in.tradesmartonline.sdk.impl.json.JsonWriter;
import in.tradesmartonline.sdk.impl.transport.PreparedRequest;
import in.tradesmartonline.sdk.impl.transport.RawResponse;
import in.tradesmartonline.sdk.impl.transport.Transport;
import in.tradesmartonline.sdk.params.PlaceOrderParams;
import in.tradesmartonline.sdk.params.RequestParams;
import in.tradesmartonline.sdk.support.Harness;
import in.tradesmartonline.sdk.support.InMemoryTransport;
import in.tradesmartonline.sdk.support.LoopbackServer;
import in.tradesmartonline.sdk.support.Poll;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledForJreRange;
import org.junit.jupiter.api.condition.JRE;
import org.junit.jupiter.api.parallel.Isolated;

/**
 * {@code AsyncTradeSmart}'s core (docs/threads-and-cancellation.md): the {@link ClientCoreTest}
 * cases through futures; a validation error completes the future and is never thrown; {@code get()}
 * fails with the SDK exception itself as the cause; futures complete on {@code tradesmart-async-*}
 * threads; cancellation before sending sends nothing, after sending logs {@code unknown} and never
 * resends. Isolated: the thread checks look at every live thread.
 */
@Isolated
class AsyncClientCoreTest {

  private static final String ID = "TEST123";
  private static final String TOKEN = "synthetic-token";
  private static final RequestParams READ = RequestParams.builder().stateChanging(false).build();
  private static final RequestParams WRITE = RequestParams.builder().stateChanging(true).build();
  private static final String ACK =
      "{\"stat\":\"Ok\",\"norenordno\":\"26111000000001\",\"request_time\":\"10:00:00 10-11-2026\"}";

  private static AsyncTradeSmart client(Harness h) {
    return client(h, TradeSmart.Options.builder().accessToken(TOKEN));
  }

  private static AsyncTradeSmart client(Harness h, TradeSmart.Options.Builder options) {
    return TestClients.async(ID, options.build(), h.wiring());
  }

  private static Map<String, Object> exch() {
    return Map.of("exch", "NSE");
  }

  /** The cause {@code get()} fails with (never a {@code CompletionException} wrapper). */
  private static Throwable failure(CompletableFuture<?> future) throws Exception {
    try {
      future.get(10, TimeUnit.SECONDS);
    } catch (ExecutionException e) {
      Throwable cause = e.getCause();
      assertThat(cause).isNotNull();
      return cause;
    }
    throw new AssertionError("the future completed normally");
  }

  // ---------------------------------------------------------------- construction, token

  @Test
  void constructionErrorsAreThrownAtOnce() {
    assertThatThrownBy(() -> new AsyncTradeSmart(""))
        .isInstanceOf(ConfigurationException.class)
        .hasMessage("client_id must not be empty");
    Harness h = new Harness();
    try (AsyncTradeSmart ts = client(h)) {
      assertThatThrownBy(() -> ts.setAccessToken("bad token"))
          .isInstanceOf(ConfigurationException.class)
          .hasMessageNotContaining("bad token");
      assertThat(ts.toString())
          .isEqualTo("AsyncTradeSmart(client_id=TEST123, environment=production)");
      assertThat(ts.clientId()).isEqualTo(ID);
      assertThat(ts.config())
          .isEqualTo(
              ClientConfig.defaults().toBuilder()
                  .apiEnvironment(ApiEnvironment.PRODUCTION)
                  .build());
    }
  }

  @Test
  void anExpiredAccessTokenFailsTheFutureWithTheExceptionItselfAndSendsNothing() throws Exception {
    Harness h = new Harness();
    AccessToken expired = AccessToken.of(TOKEN, OffsetDateTime.now().minusDays(3));
    try (AsyncTradeSmart ts = client(h, TradeSmart.Options.builder().accessToken(expired))) {
      assertThat(failure(ts.request("UserDetails", Map.of(), READ)))
          .isExactlyInstanceOf(AuthenticationException.class)
          .hasMessageContaining("Access token expired at");
    }
    assertThat(h.transport.count()).isZero();
  }

  @Test
  void getFailsWithTheSdkExceptionItselfAsTheCause() throws Exception {
    Harness h = new Harness();
    h.transport.reply(InMemoryTransport.ok("{\"stat\":\"Not_Ok\",\"emsg\":\"RMS:Blocked\"}"));
    try (AsyncTradeSmart ts = client(h)) {
      Throwable cause = failure(ts.request("PlaceOrder", exch(), WRITE));
      assertThat(cause)
          .isExactlyInstanceOf(OrderRejectedException.class)
          .hasMessage("PlaceOrder failed: RMS:Blocked");
    }
    assertThat(h.outcomeLines()).containsExactly("PlaceOrder rejected order_id=-");
  }

  // ---------------------------------------------------------------- validation never throws

  @Test
  void validationErrorsCompleteTheFutureAndAreNeverThrown() throws Exception {
    Harness h = new Harness();
    Map<String, @Nullable Object> withNull = new HashMap<>();
    withNull.put("actid", null);
    try (AsyncTradeSmart ts = client(h)) {
      List<CompletableFuture<Object>> futures =
          List.of(
              ts.request("PlaceOrder", Map.of("prc", 101.5d), WRITE),
              ts.request("PlaceOrder", withNull, WRITE),
              ts.request("Limits", Map.of("legs", Arrays.asList("a", null)), READ),
              ts.request("Limits", Map.of(), RequestParams.builder().build()));
      for (CompletableFuture<Object> f : futures) {
        assertThat(failure(f)).isInstanceOf(IllegalArgumentException.class);
      }
      assertThat(failure(ts.request("Place.Order", Map.of(), WRITE)))
          .isInstanceOf(ConfigurationException.class);
      assertThat(failure(ts.generateSession("auth-code")))
          .isInstanceOf(ConfigurationException.class)
          .hasMessage("app_key and secret_key are required to generate an access token");
    }
    assertThat(h.transport.count()).isZero();
    assertThat(h.orders.lines()).isEmpty();
  }

  // ---------------------------------------------------------------- threads of completion

  @Test
  void aReturnedFutureCompletesOnAnSdkAsyncThread() throws Exception {
    Harness h = new Harness();
    h.transport.holdAsyncAnswers().reply(InMemoryTransport.ok("{\"stat\":\"Ok\"}"));
    try (AsyncTradeSmart ts = client(h)) {
      CompletableFuture<String> thread =
          ts.request("Limits", Map.of(), READ).thenApply(x -> Thread.currentThread().getName());
      h.transport.release();
      assertThat(thread.get(10, TimeUnit.SECONDS)).startsWith("tradesmart-async-");
    }
  }

  @Test
  void aFailedFutureCompletesOnAnSdkAsyncThreadToo() throws Exception {
    Harness h = new Harness();
    h.transport.holdAsyncAnswers().reply(InMemoryTransport.status(404, "{\"stat\":\"Not_Ok\"}"));
    try (AsyncTradeSmart ts = client(h)) {
      CompletableFuture<String> thread =
          ts.request("Limits", Map.of(), READ).handle((x, e) -> Thread.currentThread().getName());
      h.transport.release();
      assertThat(thread.get(10, TimeUnit.SECONDS)).startsWith("tradesmart-async-");
    }
  }

  // ---------------------------------------------------------------- closing

  @Test
  void afterCloseTheFutureFailsNothingIsSentAndAnOrderLogsNotSent() throws Exception {
    Harness h = new Harness();
    AsyncTradeSmart ts = client(h);
    ts.close();
    ts.close();
    assertThat(failure(ts.request("Limits", Map.of(), READ)))
        .isInstanceOf(ConfigurationException.class)
        .hasMessage("client is closed; create a new client");
    assertThat(failure(ts.request("PlaceOrder", exch(), WRITE)))
        .hasMessage("client is closed; create a new client");
    assertThat(h.transport.count()).isZero();
    assertThat(h.outcomeLines()).containsExactly("PlaceOrder not_sent order_id=-");
  }

  @Test
  void tryWithResourcesAndCloseAsyncClose() throws Exception {
    Harness h = new Harness();
    AsyncTradeSmart outside;
    try (AsyncTradeSmart ts = client(h)) {
      outside = ts;
    }
    assertThat(h.transport.isClosed()).isTrue();
    assertThat(failure(outside.request("Limits", Map.of(), READ)))
        .hasMessage("client is closed; create a new client");

    Harness h2 = new Harness();
    AsyncTradeSmart other = client(h2);
    other.closeAsync().get(10, TimeUnit.SECONDS);
    assertThat(h2.transport.isClosed()).isTrue();
    other.closeAsync().get(10, TimeUnit.SECONDS);
  }

  @Test
  void closingFromAStageOnAnSdkThreadDoesNotWaitForItself() throws Exception {
    Harness h = new Harness();
    h.transport.holdAsyncAnswers().reply(InMemoryTransport.ok("{\"stat\":\"Ok\"}"));
    AsyncTradeSmart ts = client(h);
    CompletableFuture<Void> closed = ts.request("Limits", Map.of(), READ).thenRun(ts::close);
    h.transport.release();
    long start = System.nanoTime();
    closed.get(10, TimeUnit.SECONDS);
    assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(4));
    assertThat(h.transport.isClosed()).isTrue();
  }

  // ---------------------------------------------------------------- request()

  @Test
  void requestCanonicalisesAnOrderNameAndNeverRetriesIt() throws Exception {
    Harness h = new Harness();
    h.transport.reply(
        InMemoryTransport.status(503, "Service Unavailable"),
        InMemoryTransport.status(503, "Service Unavailable"));
    try (AsyncTradeSmart ts = client(h)) {
      assertThat(failure(ts.request("placeorder", exch(), READ)))
          .isInstanceOf(OrderStatusUnknownException.class);
    }
    assertThat(h.transport.count()).isOne();
    assertThat(h.transport.requests().get(0).uri().getPath())
        .isEqualTo("/NorenWClientAPIv2/PlaceOrder");
    assertThat(h.outcomeLines()).containsExactly("PlaceOrder unknown order_id=-");
    assertThat(h.outcomeWarnings())
        .containsExactly("PlaceOrder: order status unknown; check orders() before acting");
  }

  @Test
  void requestReturnsTheBody() throws Exception {
    Harness h = new Harness();
    h.transport.reply(InMemoryTransport.ok(ACK));
    try (AsyncTradeSmart ts = client(h)) {
      Object body = ts.request("PlaceOrder", exch(), WRITE).get(10, TimeUnit.SECONDS);
      assertThat(((Map<?, ?>) body).get("norenordno")).isEqualTo("26111000000001");
    }
    assertThat(h.outcomeLines()).containsExactly("PlaceOrder accepted order_id=26111000000001");
    assertThat(h.transport.body(0)).isEqualTo("jData={\"exch\":\"NSE\",\"uid\":\"TEST123\"}");
  }

  @Test
  void aTransportRefusalBeforeTheHandOverLogsNotSent() throws Exception {
    Harness h = new Harness();
    h.transport.reply(
        InMemoryTransport.refuse(
            new ConfigurationException(ClientCoreTest.ALL_METHOD_RETRY_REFUSAL)),
        InMemoryTransport.ok(ACK));
    try (AsyncTradeSmart ts = client(h)) {
      assertThat(failure(ts.request("PlaceOrder", exch(), WRITE)))
          .isExactlyInstanceOf(ConfigurationException.class)
          .hasMessage(ClientCoreTest.ALL_METHOD_RETRY_REFUSAL);
    }
    assertThat(h.transport.count()).isOne();
    assertThat(h.outcomeLines()).containsExactly("PlaceOrder not_sent order_id=-");
    assertThat(h.outcomeWarnings()).isEmpty();
  }

  /**
   * An {@code Error} thrown synchronously by the transport's {@code sendAsync} fails the future
   * like any other send-time failure: the future never hangs and nothing is resent.
   */
  @Test
  void anErrorThrownBySendAsyncFailsTheFutureAndIsNeverResent() throws Exception {
    Harness h = new Harness();
    AtomicInteger sends = new AtomicInteger();
    Transport throwing =
        new Transport() {
          @Override
          public RawResponse send(PreparedRequest request, SendOptions options) {
            throw new AssertionError("synthetic send failure");
          }

          @Override
          public CompletableFuture<RawResponse> sendAsync(
              PreparedRequest request, SendOptions options) {
            sends.incrementAndGet();
            throw new AssertionError("synthetic send failure");
          }

          @Override
          public boolean isClosed() {
            return false;
          }

          @Override
          public void close() {}
        };
    ClientCore.Wiring wiring =
        new ClientCore.Wiring(
            throwing,
            h.wallClock,
            h.limiterClock,
            h.sleeper,
            h.orders.log(),
            h.transportLog.log(),
            h.root.log(),
            h.wiring().instrumentsLog());
    try (AsyncTradeSmart ts =
        TestClients.async(ID, TradeSmart.Options.builder().accessToken(TOKEN).build(), wiring)) {
      assertThat(failure(ts.request("PlaceOrder", exch(), WRITE)))
          .isExactlyInstanceOf(AssertionError.class);
      assertThat(failure(ts.request("UserDetails", Map.of(), READ)))
          .isExactlyInstanceOf(AssertionError.class);
    }
    assertThat(sends).hasValue(2);
  }

  /**
   * A {@code RuntimeException} thrown synchronously by {@code sendAsync} after {@code onSent} ran:
   * the order may be live, so the future fails with {@code OrderStatusUnknownException} (never the
   * raw throwable), the outcome line says {@code unknown}, and nothing is resent.
   */
  @Test
  void aThrowFromSendAsyncAfterTheHandOverFailsAnOrderAsUnknownAndIsNeverResent() throws Exception {
    Harness h = new Harness();
    AtomicInteger sends = new AtomicInteger();
    Transport throwing =
        new Transport() {
          @Override
          public RawResponse send(PreparedRequest request, SendOptions options) {
            throw new AssertionError("the async client never sends blocking");
          }

          @Override
          public CompletableFuture<RawResponse> sendAsync(
              PreparedRequest request, SendOptions options) {
            sends.incrementAndGet();
            options.onSent().run();
            throw new IllegalStateException("synthetic failure after the hand-over");
          }

          @Override
          public boolean isClosed() {
            return false;
          }

          @Override
          public void close() {}
        };
    ClientCore.Wiring wiring =
        new ClientCore.Wiring(
            throwing,
            h.wallClock,
            h.limiterClock,
            h.sleeper,
            h.orders.log(),
            h.transportLog.log(),
            h.root.log(),
            h.wiring().instrumentsLog());
    PlaceOrderParams params =
        PlaceOrderParams.builder()
            .exchange(Exchange.NSE)
            .tradingsymbol("INFY-EQ")
            .quantity(1)
            .transactionType(TransactionType.BUY)
            .product(Product.CNC)
            .orderType(OrderType.LIMIT)
            .price("1500")
            .build();
    try (AsyncTradeSmart ts =
        TestClients.async(ID, TradeSmart.Options.builder().accessToken(TOKEN).build(), wiring)) {
      assertThat(failure(ts.placeOrder(params)))
          .isExactlyInstanceOf(OrderStatusUnknownException.class)
          .hasMessageContaining("IllegalStateException")
          .hasMessageNotContaining("synthetic");
      awaitLines(h, 1, 1);
      Thread.sleep(200); // a resend would have happened by now
    }
    assertThat(sends).hasValue(1);
    assertThat(h.outcomeLines()).containsExactly("PlaceOrder unknown order_id=-");
    assertThat(h.outcomeWarnings()).hasSize(1);
  }

  /**
   * An {@code Error} thrown synchronously by {@code sendAsync} after {@code onSent} ran passes
   * through unchanged (the Transport contract, sdk-behaviour.md §5.2): the future fails with the
   * raw {@code Error}, the order still logs {@code unknown} (it may be live), and nothing is
   * resent.
   */
  @Test
  void anErrorFromSendAsyncAfterTheHandOverPassesThroughAndLogsTheOrderUnknown() throws Exception {
    Harness h = new Harness();
    AtomicInteger sends = new AtomicInteger();
    Transport throwing =
        new Transport() {
          @Override
          public RawResponse send(PreparedRequest request, SendOptions options) {
            throw new AssertionError("the async client never sends blocking");
          }

          @Override
          public CompletableFuture<RawResponse> sendAsync(
              PreparedRequest request, SendOptions options) {
            sends.incrementAndGet();
            options.onSent().run();
            throw new StackOverflowError("synthetic error after the hand-over");
          }

          @Override
          public boolean isClosed() {
            return false;
          }

          @Override
          public void close() {}
        };
    ClientCore.Wiring wiring =
        new ClientCore.Wiring(
            throwing,
            h.wallClock,
            h.limiterClock,
            h.sleeper,
            h.orders.log(),
            h.transportLog.log(),
            h.root.log(),
            h.wiring().instrumentsLog());
    PlaceOrderParams params =
        PlaceOrderParams.builder()
            .exchange(Exchange.NSE)
            .tradingsymbol("INFY-EQ")
            .quantity(1)
            .transactionType(TransactionType.BUY)
            .product(Product.CNC)
            .orderType(OrderType.LIMIT)
            .price("1500")
            .build();
    try (AsyncTradeSmart ts =
        TestClients.async(ID, TradeSmart.Options.builder().accessToken(TOKEN).build(), wiring)) {
      assertThat(failure(ts.placeOrder(params)))
          .isExactlyInstanceOf(StackOverflowError.class)
          .hasMessage("synthetic error after the hand-over");
      awaitLines(h, 1, 1);
      Thread.sleep(200); // a resend would have happened by now
    }
    assertThat(sends).hasValue(1);
    assertThat(h.outcomeLines()).containsExactly("PlaceOrder unknown order_id=-");
    assertThat(h.outcomeWarnings()).hasSize(1);
  }

  // ---------------------------------------------------------------- cancellation

  /** Async: cancelled after {@code onSent}. */
  @Test
  void aWriteCancelledAfterItWasSentLogsUnknownAndIsNeverResent() throws Exception {
    Harness h = new Harness();
    AtomicReference<@Nullable CompletableFuture<Object>> pending = new AtomicReference<>();
    // Completed on the transport thread once cancel() has returned (after the future is done).
    CompletableFuture<Boolean> cancelled = new CompletableFuture<>();
    h.transport
        .reply(InMemoryTransport.hang(), InMemoryTransport.ok(ACK))
        .afterSent(() -> cancelled.complete(awaitSet(pending).cancel(true)));
    try (AsyncTradeSmart ts = client(h)) {
      CompletableFuture<Object> future = ts.request("PlaceOrder", exch(), WRITE);
      pending.set(future);
      assertThatThrownBy(() -> future.get(10, TimeUnit.SECONDS))
          .isInstanceOf(CancellationException.class);
      assertThat(future.isCancelled()).isTrue();
      assertThat(cancelled.get(10, TimeUnit.SECONDS)).as("cancel(true) returned true").isTrue();
      // The lines are written before the cancellation becomes visible.
      assertThat(h.outcomeLines()).containsExactly("PlaceOrder unknown order_id=-");
      assertThat(h.outcomeWarnings())
          .containsExactly("PlaceOrder: outcome unknown - check orders()");
      Thread.sleep(200); // a resend would have happened by now
    }
    assertThat(h.transport.count()).isOne();
  }

  @Test
  void aGttWriteCancelledAfterItWasSentPointsToPendingGtts() throws Exception {
    Harness h = new Harness();
    AtomicReference<@Nullable CompletableFuture<Object>> pending = new AtomicReference<>();
    h.transport.reply(InMemoryTransport.hang()).afterSent(() -> awaitSet(pending).cancel(true));
    try (AsyncTradeSmart ts = client(h)) {
      CompletableFuture<Object> future =
          ts.request("CancelGTTOrder", Map.of("al_id", "26111200000099"), WRITE);
      pending.set(future);
      assertThatThrownBy(() -> future.get(10, TimeUnit.SECONDS))
          .isInstanceOf(CancellationException.class);
    }
    assertThat(h.outcomeLines()).containsExactly("CancelGTTOrder unknown al_id=26111200000099");
    assertThat(h.outcomeWarnings())
        .containsExactly("CancelGTTOrder: outcome unknown - check pending_gtts()");
  }

  /** Async: cancelled while the order waits for the rate limiter. */
  @Test
  void cancellingBeforeSendingSendsNothingAndLogsNothing() throws Exception {
    Harness h = new Harness();
    CountDownLatch waiting = new CountDownLatch(1);
    CountDownLatch woken = new CountDownLatch(1);
    h.sleeper =
        duration -> {
          waiting.countDown();
          try {
            Sleeper.system().sleep(Duration.ofSeconds(30));
          } catch (InterruptedException e) {
            woken.countDown();
            throw e;
          }
        };
    for (int i = 0; i < 11; i++) {
      h.transport.reply(InMemoryTransport.ok(ACK));
    }
    try (AsyncTradeSmart ts = client(h)) {
      for (int i = 0; i < 10; i++) {
        ts.request("PlaceOrder", exch(), WRITE).get(10, TimeUnit.SECONDS);
      }
      h.orders.clear();
      h.transport.clearRequests();
      CompletableFuture<Object> future = ts.request("PlaceOrder", exch(), WRITE);
      assertThat(waiting.await(10, TimeUnit.SECONDS)).as("the order waits").isTrue();
      assertThat(future.cancel(true)).isTrue();
      assertThat(woken.await(10, TimeUnit.SECONDS)).as("the wait was interrupted").isTrue();
      Thread.sleep(200); // a send after the cancellation would have happened by now
      assertThat(h.transport.count()).isZero();
      assertThat(h.orders.lines()).isEmpty();
      // The SDK thread was released clean: another call works.
      h.transport.reply(InMemoryTransport.ok("{\"stat\":\"Ok\"}"));
      ts.request("Limits", Map.of(), READ).get(10, TimeUnit.SECONDS);
    }
  }

  /**
   * A cancel that lands after the order rate limiter's last interrupt check (so the limiter returns
   * normally) but before the hand-over: the call stops, nothing reaches the transport (not even a
   * cancelled hand-over), no line is written, and the SDK thread goes back clean.
   */
  @Test
  void aCancelBetweenTheRateLimitAndTheSendSendsNothing() throws Exception {
    Harness h = new Harness();
    AtomicReference<@Nullable CompletableFuture<Object>> pending = new AtomicReference<>();
    AtomicBoolean armed = new AtomicBoolean();
    Clock limiterClock =
        new Clock() {
          @Override
          public Instant instant() {
            if (armed.compareAndSet(true, false)) {
              // On the SDK thread, inside the limiter's last check: it still records and returns.
              awaitSet(pending).cancel(true);
            }
            return h.limiterClock.instant();
          }

          @Override
          public ZoneId getZone() {
            return ZoneOffset.UTC;
          }

          @Override
          public Clock withZone(ZoneId zone) {
            throw new UnsupportedOperationException();
          }
        };
    ClientCore.Wiring wiring =
        new ClientCore.Wiring(
            h.transport,
            h.wallClock,
            limiterClock,
            h.sleeper,
            h.orders.log(),
            h.transportLog.log(),
            h.root.log());
    h.transport.reply(InMemoryTransport.ok("{\"stat\":\"Ok\"}"));
    try (AsyncTradeSmart ts =
        TestClients.async(ID, TradeSmart.Options.builder().accessToken(TOKEN).build(), wiring)) {
      armed.set(true);
      CompletableFuture<Object> future = ts.request("PlaceOrder", exch(), WRITE);
      pending.set(future);
      assertThatThrownBy(() -> future.get(10, TimeUnit.SECONDS))
          .isInstanceOf(CancellationException.class);
      Thread.sleep(200); // a hand-over after the cancellation would have happened by now
      assertThat(h.transport.calls()).as("never handed to the transport").isZero();
      assertThat(h.orders.lines()).isEmpty();
      ts.request("Limits", Map.of(), READ).get(10, TimeUnit.SECONDS);
    }
    assertThat(h.transport.calls()).isOne();
  }

  @Test
  void cancellingDuringTheBackOffStopsTheRetries() throws Exception {
    Harness h = new Harness();
    CountDownLatch waiting = new CountDownLatch(1);
    h.sleeper =
        duration -> {
          waiting.countDown();
          Sleeper.system().sleep(Duration.ofSeconds(30));
        };
    h.transport.reply(InMemoryTransport.status(503, "busy"), InMemoryTransport.ok("{}"));
    try (AsyncTradeSmart ts = client(h)) {
      CompletableFuture<Object> future = ts.request("Limits", Map.of(), READ);
      assertThat(waiting.await(10, TimeUnit.SECONDS)).isTrue();
      future.cancel(true);
      Thread.sleep(200);
    }
    assertThat(h.transport.count()).isOne();
  }

  @Test
  void aFutureCompletedByTheCallerAfterSendingIsTreatedAsCancelled() throws Exception {
    Harness h = new Harness();
    AtomicReference<@Nullable CompletableFuture<Object>> pending = new AtomicReference<>();
    h.transport
        .reply(InMemoryTransport.hang())
        .afterSent(() -> awaitSet(pending).completeExceptionally(new TimeoutException()));
    try (AsyncTradeSmart ts = client(h)) {
      CompletableFuture<Object> future = ts.request("PlaceOrder", exch(), WRITE);
      pending.set(future);
      assertThat(failure(future)).isInstanceOf(TimeoutException.class);
      awaitLines(h, 1, 1);
    }
    assertThat(h.outcomeLines()).containsExactly("PlaceOrder unknown order_id=-");
    assertThat(h.outcomeWarnings()).containsExactly("PlaceOrder: outcome unknown - check orders()");
    assertThat(h.transport.count()).isOne();
  }

  // ---------------------------------------------------------------- generateSession

  @Test
  void generateSessionStoresTheTokenAndMapsErrors() throws Exception {
    Harness h = new Harness();
    h.transport.reply(
        InMemoryTransport.ok("{\"stat\":\"Ok\",\"access_token\":\"new-token\"}"),
        InMemoryTransport.ok("{\"stat\":\"Not_Ok\",\"emsg\":\"Invalid code\"}"),
        InMemoryTransport.failure("read_timeout"));
    try (AsyncTradeSmart ts =
        client(
            h,
            TradeSmart.Options.builder().appKey("synthetic-app").secretKey("synthetic-secret"))) {
      AccessToken token = ts.generateSession("auth-code").get(10, TimeUnit.SECONDS);
      assertThat(ts.accessToken()).isSameAs(token);
      assertThat(failure(ts.generateSession("auth-code")))
          .isExactlyInstanceOf(AuthenticationException.class)
          .hasMessage(
              "GenAcsTok failed: Invalid code (this client: production, v2api.tradesmartonline.in)");
      assertThat(failure(ts.generateSession("auth-code")))
          .isExactlyInstanceOf(AuthenticationException.class)
          .hasMessageContaining("restart the login");
      assertThat(ts.loginUrl()).endsWith("?client_id=synthetic-app");
    }
    assertThat(h.transport.requests().get(0).headers()).doesNotContainKey("Authorization");
    assertThat(h.transport.count()).isEqualTo(3);
  }

  /** A file of the shared {@code specifications/test-fixtures}. */
  static String sharedFixture(String name) {
    try {
      return Files.readString(
          Path.of("..", "specifications", "test-fixtures", name), StandardCharsets.UTF_8);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  @Test
  void generateSessionReadsTheSharedGenAcsTokFixtureAndSendsItsToken() throws Exception {
    Harness h = new Harness();
    h.transport.reply(
        InMemoryTransport.ok(sharedFixture("gen_acs_tok_success.json")),
        InMemoryTransport.ok("{\"stat\":\"Ok\"}"));
    try (AsyncTradeSmart ts =
        client(
            h,
            TradeSmart.Options.builder().appKey("synthetic-app").secretKey("synthetic-secret"))) {
      AccessToken token = ts.generateSession("x1y2z3").get(10, TimeUnit.SECONDS);
      assertThat(token.userId()).isEqualTo("TEST123");
      assertThat(token.accessToken().reveal()).isEqualTo("test-access-token");
      ts.request("Limits", Map.of(), READ).get(10, TimeUnit.SECONDS);
    }
    assertThat(h.transport.requests().get(1).headers())
        .containsEntry("Authorization", "Bearer test-access-token");
  }

  @Test
  void generateSessionAnsweredTheSharedNoDataErrorIsAnAuthenticationError() throws Exception {
    Harness h = new Harness();
    Map<?, ?> noData =
        (Map<?, ?>) ((Map<?, ?>) JsonReader.parse(sharedFixture("errors.json"))).get("no_data");
    h.transport.reply(InMemoryTransport.ok(JsonWriter.write(noData)));
    try (AsyncTradeSmart ts =
        client(
            h,
            TradeSmart.Options.builder().appKey("synthetic-app").secretKey("synthetic-secret"))) {
      assertThat(failure(ts.generateSession("used-code")))
          .isExactlyInstanceOf(AuthenticationException.class)
          .satisfies(
              e -> {
                AuthenticationException error = (AuthenticationException) e;
                assertThat(error.emsg()).isEqualTo(noData.get("emsg"));
                assertThat(error.httpStatus()).isEqualTo(200);
                assertThat(error.getMessage()).doesNotContain("used-code");
              });
    }
    assertThat(h.transport.count()).as("GenAcsTok is never retried").isOne();
  }

  // ---------------------------------------------------------------- the real transport, threads

  private static AsyncTradeSmart realClient(Harness h, ClientConfig config) {
    return TestClients.async(
        ID,
        TradeSmart.Options.builder().accessToken(TOKEN).config(config).build(),
        ClientCoreTest.realWiring(h));
  }

  /** §2.2: a call after the caller closed its injected HTTP client fails as closed. */
  @Test
  @EnabledForJreRange(min = JRE.JAVA_21) // HttpClient can be closed from JDK 21
  void aCallerClosedInjectedHttpClientFailsEveryCallAsClosed() throws Exception {
    try (LoopbackServer server = LoopbackServer.answering(200, "{\"stat\":\"Ok\"}")) {
      Harness h = new Harness();
      HttpClient injected =
          HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
      ClientConfig config = ClientConfig.builder().baseUrl(server.baseUrl()).build();
      try (AsyncTradeSmart ts =
          TestClients.async(
              ID,
              TradeSmart.Options.builder()
                  .accessToken(TOKEN)
                  .config(config)
                  .httpClient(injected)
                  .build(),
              ClientCoreTest.realWiring(h))) {
        ts.request("UserDetails", Map.of(), READ).get(10, TimeUnit.SECONDS);
        ClientCoreTest.closeHttpClient(injected);
        assertThat(failure(ts.request("PlaceOrder", exch(), WRITE)))
            .isExactlyInstanceOf(ConfigurationException.class)
            .hasMessage("client is closed; create a new client");
      }
      assertThat(server.seen).as("nothing sent after the close").hasSize(1);
      assertThat(h.outcomeLines()).containsExactly("PlaceOrder not_sent order_id=-");
    }
  }

  @Test
  void aRealClientAnswersOnAnSdkThreadAndRefusesCallsOnceClosed() throws Exception {
    try (LoopbackServer server = LoopbackServer.answering(200, "{\"stat\":\"Ok\"}")) {
      Harness h = new Harness();
      AsyncTradeSmart ts = realClient(h, ClientConfig.builder().baseUrl(server.baseUrl()).build());
      CompletableFuture<Object> first = ts.request("UserDetails", Map.of(), READ);
      assertThat(first.get(10, TimeUnit.SECONDS)).isEqualTo(Map.of("stat", "Ok"));
      ts.close();
      assertThat(failure(ts.request("PlaceOrder", exch(), WRITE)))
          .hasMessage("client is closed; create a new client");
      assertThat(server.seen).hasSize(1);
      assertThat(h.outcomeLines()).containsExactly("PlaceOrder not_sent order_id=-");
    }
  }

  @Test
  @EnabledForJreRange(min = JRE.JAVA_21)
  void afterCloseNoSdkThreadIsLeft() throws Exception {
    Set<Thread> before = ClientCoreTest.sdkThreads();
    try (LoopbackServer server = LoopbackServer.answering(200, "{\"stat\":\"Ok\"}")) {
      Harness h = new Harness();
      AsyncTradeSmart ts = realClient(h, ClientConfig.builder().baseUrl(server.baseUrl()).build());
      ts.request("UserDetails", Map.of(), READ).get(10, TimeUnit.SECONDS);
      assertThat(ClientCoreTest.newSdkThreads(before))
          .anyMatch(name -> name.startsWith("tradesmart-async-"))
          .anyMatch(name -> name.startsWith("tradesmart-http-"));
      ts.close();
      ClientCoreTest.awaitNoNewSdkThreads(before);
    }
  }

  /**
   * The real timer (docs/threads-and-cancellation.md): no {@code tradesmart-timer-N} thread until
   * the first wait; the wait runs it, a daemon; {@code close()} ends it.
   */
  @Test
  void theTimerThreadIsADaemonStartedByTheFirstWaitAndEndedByClose() throws Exception {
    Set<Thread> before = timerThreads();
    try (LoopbackServer server = LoopbackServer.answering(200, ACK)) {
      Harness h = new Harness();
      AsyncTradeSmart ts =
          realClient(
              h,
              ClientConfig.builder()
                  .baseUrl(server.baseUrl())
                  .orderRateLimitPerSecond(1)
                  .orderRateLimitMaxWait(5)
                  .build());
      ts.request("PlaceOrder", exch(), WRITE).get(10, TimeUnit.SECONDS); // no wait
      assertThat(newThreads(before)).as("no timer thread before the first wait").isEmpty();

      ts.request("PlaceOrder", exch(), WRITE).get(10, TimeUnit.SECONDS); // waits about 1 s
      List<Thread> timers = newThreads(before);
      assertThat(timers).hasSize(1);
      assertThat(timers.get(0).isDaemon()).isTrue();
      assertThat(server.seen).hasSize(2);

      ts.close();
      Poll.until(
          () -> !timers.get(0).isAlive(),
          Duration.ofSeconds(10),
          () -> "the timer thread is still alive after close()");
    }
  }

  private static Set<Thread> timerThreads() {
    return Thread.getAllStackTraces().keySet().stream()
        .filter(t -> t.getName().startsWith("tradesmart-timer-"))
        .collect(Collectors.toSet());
  }

  private static List<Thread> newThreads(Set<Thread> before) {
    return timerThreads().stream().filter(t -> !before.contains(t) && t.isAlive()).toList();
  }

  @Test
  void closeReturnsWhileACallWaitsForTheRateLimiter() throws Exception {
    Harness h = new Harness();
    CountDownLatch waiting = new CountDownLatch(1);
    h.sleeper =
        duration -> {
          waiting.countDown();
          Sleeper.system().sleep(Duration.ofSeconds(30));
        };
    for (int i = 0; i < 10; i++) {
      h.transport.reply(InMemoryTransport.ok(ACK));
    }
    AsyncTradeSmart ts = client(h);
    for (int i = 0; i < 10; i++) {
      ts.request("PlaceOrder", exch(), WRITE).get(10, TimeUnit.SECONDS);
    }
    h.orders.clear();
    h.transport.clearRequests();
    CompletableFuture<Object> future = ts.request("PlaceOrder", exch(), WRITE);
    assertThat(waiting.await(10, TimeUnit.SECONDS)).isTrue();
    long start = System.nanoTime();
    assertThatCode(ts::close).doesNotThrowAnyException();
    assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(4));
    assertThat(failure(future)).hasMessage("client is closed; create a new client");
    assertThat(h.transport.count()).isZero();
    assertThat(h.outcomeLines()).containsExactly("PlaceOrder not_sent order_id=-");
  }

  /**
   * After {@code close()} the client's work runs on the caller's thread (the pool is shut down):
   * the SDK must not clear that thread's interrupt flag, which belongs to the caller.
   */
  @Test
  void closeKeepsCallersInterruptFlag() throws Exception {
    Harness h = new Harness();
    AsyncTradeSmart ts = client(h);
    ts.close();
    CompletableFuture<?> instruments;
    CompletableFuture<?> read;
    boolean kept;
    Thread.currentThread().interrupt();
    try {
      instruments = ts.instruments(Exchange.NSE); // blocking work, run inline after close()
      read = ts.request("Limits", Map.of(), READ); // a call, run inline after close()
    } finally {
      kept = Thread.interrupted();
    }
    assertThat(kept).as("the caller's interrupt flag is still set").isTrue();
    assertThat(failure(instruments)).hasMessage("client is closed; create a new client");
    assertThat(failure(read)).hasMessage("client is closed; create a new client");
    assertThat(h.transport.count()).isZero();
  }

  // ---------------------------------------------------------------- helpers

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

  /**
   * Waits for {@code infos} INFO and {@code warnings} WARN lines: an external completion writes
   * them after it becomes visible, the WARN after the INFO.
   */
  private static void awaitLines(Harness h, int infos, int warnings) throws InterruptedException {
    Poll.until(
        () ->
            h.orders.messages("INFO").size() >= infos
                && h.orders.messages("WARN").size() >= warnings,
        Duration.ofSeconds(10),
        () -> "outcome lines: " + h.orders.lines());
  }
}
