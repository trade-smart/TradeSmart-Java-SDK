package in.tradesmartonline.sdk.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import in.tradesmartonline.sdk.AsyncTradeSmart;
import in.tradesmartonline.sdk.ClientConfig;
import in.tradesmartonline.sdk.TestClients;
import in.tradesmartonline.sdk.TradeSmart;
import in.tradesmartonline.sdk.enums.Exchange;
import in.tradesmartonline.sdk.errors.ConfigurationException;
import in.tradesmartonline.sdk.errors.OrderRejectedException;
import in.tradesmartonline.sdk.errors.OrderStatusUnknownException;
import in.tradesmartonline.sdk.errors.PriceBandException;
import in.tradesmartonline.sdk.errors.RateLimitException;
import in.tradesmartonline.sdk.models.SlicedOrderResult;
import in.tradesmartonline.sdk.params.PlaceOrderParams;
import in.tradesmartonline.sdk.params.PlaceSlicedOrderParams;
import in.tradesmartonline.sdk.support.Harness;
import in.tradesmartonline.sdk.support.InMemoryTransport;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * {@code placeSlicedOrder} end to end through the in-memory transport (sdk-behaviour.md §5.7): the
 * script-master row, {@code GetSecurityInfo}, the plan, then one {@code PlaceOrder} per slice in
 * order; stop at the first failure (a definite one is returned, an unknown one is raised with the
 * partial result, an interrupt passes through with a note); the refusals before any order.
 */
@Timeout(60)
class SlicedOrdersTest {

  private static final Instant NOW = Instant.parse("2026-11-10T04:30:00Z");
  private static final Map<String, List<String>> LAST_MODIFIED =
      Map.of("Last-Modified", List.of("Tue, 10 Nov 2026 01:30:00 GMT"));
  private static final String SYMBOL = "NIFTY26NOV24000CE";
  private static final String SCRIPT_MASTER =
      "Exchange,Token,LotSize,Symbol,TradingSymbol,Instrument,TickSize,\n"
          + "NFO,35001,65,NIFTY,"
          + SYMBOL
          + ",OPTIDX,0.05,\n";
  private static final String SECURITY_INFO =
      "{\"stat\":\"Ok\",\"exch\":\"NFO\",\"tsym\":\""
          + SYMBOL
          + "\",\"token\":\"35001\",\"ls\":\"65\",\"frzqty\":\"1801\"}";
  private static final String REJECTED =
      "{\"stat\":\"Not_Ok\",\"emsg\":\"synthetic rejection\",\"request_time\":\"10:00:00 10-11-2026\"}";

  @TempDir Path dir;

  private final Harness h = new Harness();

  private ClientConfig.Builder configBuilder() {
    return ClientConfig.builder().instrumentsDir(dir.toString()).algoId("ALGO7");
  }

  private TradeSmart.Options options(ClientConfig config) {
    return TradeSmart.Options.builder().accessToken("synthetic-token").config(config).build();
  }

  private TradeSmart sync() {
    return sync(configBuilder().build());
  }

  private TradeSmart sync(ClientConfig config) {
    h.wallClock = Clock.fixed(NOW, ZoneOffset.UTC);
    return TestClients.sync("TEST123", options(config), h.wiring());
  }

  private AsyncTradeSmart async() {
    h.wallClock = Clock.fixed(NOW, ZoneOffset.UTC);
    return TestClients.async("TEST123", options(configBuilder().build()), h.wiring());
  }

  private static PlaceSlicedOrderParams order(long quantity) {
    return PlaceSlicedOrderParams.builder()
        .exchange(Exchange.NFO)
        .tradingsymbol(SYMBOL)
        .quantity(quantity)
        .transactionType("BUY")
        .product("NRML")
        .orderType("LIMIT")
        .price("101.5")
        .tag("slices")
        .build();
  }

  private static String placed(String id) {
    return "{\"stat\":\"Ok\",\"norenordno\":\""
        + id
        + "\",\"request_time\":\"10:00:00 10-11-2026\"}";
  }

  /** The script master, the security info, then {@code orders}. */
  private void replies(InMemoryTransport.Reply... orders) throws IOException {
    h.transport.reply(
        InMemoryTransport.binary(200, zip("NFO_symbols.txt", SCRIPT_MASTER), LAST_MODIFIED),
        InMemoryTransport.ok(SECURITY_INFO));
    h.transport.reply(orders);
  }

  private static byte[] zip(String name, String text) throws IOException {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    try (ZipOutputStream zip = new ZipOutputStream(out)) {
      zip.putNextEntry(new ZipEntry(name));
      zip.write(text.getBytes(StandardCharsets.UTF_8));
      zip.closeEntry();
    }
    return out.toByteArray();
  }

  /** The endpoint names the transport saw, in order (the script master as {@code zip}). */
  private List<String> endpoints() {
    List<String> out = new ArrayList<>();
    for (var request : h.transport.requests()) {
      String path = request.uri().getPath();
      out.add(path.endsWith(".zip") ? "zip" : path.substring(path.lastIndexOf('/') + 1));
    }
    return out;
  }

  /** The body of each {@code PlaceOrder} request, in order. */
  private List<String> placeOrderBodies() {
    List<String> out = new ArrayList<>();
    List<String> names = endpoints();
    for (int i = 0; i < names.size(); i++) {
      if (names.get(i).equals("PlaceOrder")) {
        out.add(h.transport.body(i));
      }
    }
    return out;
  }

  // ------------------------------------------------------------------ complete

  @Test
  void threeSlicesArePlacedInOrderWithTheSameArguments() throws IOException {
    replies(
        InMemoryTransport.ok(placed("1001")),
        InMemoryTransport.ok(placed("1002")),
        InMemoryTransport.ok(placed("1003")));
    try (TradeSmart ts = sync()) {
      SlicedOrderResult result = ts.placeSlicedOrder(order(3965));

      assertThat(result.requestedQuantity()).isEqualTo(3965);
      assertThat(result.sliceQuantities()).containsExactly(1755L, 1755L, 455L);
      assertThat(result.orderIds()).containsExactly("1001", "1002", "1003");
      assertThat(result.placedQuantity()).isEqualTo(3965);
      assertThat(result.unsentQuantity()).isZero();
      assertThat(result.complete()).isTrue();
      assertThat(result.error()).isNull();
    }
    assertThat(endpoints())
        .containsExactly("zip", "GetSecurityInfo", "PlaceOrder", "PlaceOrder", "PlaceOrder");
    List<String> bodies = placeOrderBodies();
    assertThat(bodies.get(0)).contains("\"qty\":\"1755\"");
    assertThat(bodies.get(1)).contains("\"qty\":\"1755\"");
    assertThat(bodies.get(2)).contains("\"qty\":\"455\"");
    for (String body : bodies) {
      assertThat(body)
          .contains("\"tsym\":\"" + SYMBOL + "\"")
          .contains("\"prc\":\"101.5\"")
          .contains("\"remarks\":\"slices\"")
          .contains("\"algo_id\":\"ALGO7\"");
    }
    assertThat(h.orders.messages("INFO"))
        .contains("place_sliced_order complete: 3/3 slices placed, quantity 3965 placed, 0 unsent");
  }

  /** A {@code double} price reaches every slice as its shortest text (on every JDK). */
  @Test
  void aDoublePriceIsSentOnEverySliceAsItsShortestText() throws IOException {
    replies(
        InMemoryTransport.ok(placed("1001")),
        InMemoryTransport.ok(placed("1002")),
        InMemoryTransport.ok(placed("1003")));
    PlaceSlicedOrderParams params =
        PlaceSlicedOrderParams.builder()
            .exchange(Exchange.NFO)
            .tradingsymbol(SYMBOL)
            .quantity(3965)
            .transactionType("BUY")
            .product("NRML")
            .orderType("SL")
            .price(0.1 + 0.2)
            .triggerPrice(2.0E-3)
            .tag("slices")
            .build();
    try (TradeSmart ts = sync()) {
      assertThat(ts.placeSlicedOrder(params).complete()).isTrue();
    }
    List<String> bodies = placeOrderBodies();
    assertThat(bodies).hasSize(3);
    for (String body : bodies) {
      assertThat(body).contains("\"prc\":\"0.30000000000000004\"").contains("\"trgprc\":\"0.002\"");
    }
  }

  @Test
  void theAsyncClientPlacesTheSameSlices() throws Exception {
    replies(
        InMemoryTransport.ok(placed("1001")),
        InMemoryTransport.ok(placed("1002")),
        InMemoryTransport.ok(placed("1003")));
    try (AsyncTradeSmart ts = async()) {
      SlicedOrderResult result = ts.placeSlicedOrder(order(3965)).get(30, TimeUnit.SECONDS);
      assertThat(result.orderIds()).containsExactly("1001", "1002", "1003");
      assertThat(result.complete()).isTrue();
    }
    assertThat(endpoints())
        .containsExactly("zip", "GetSecurityInfo", "PlaceOrder", "PlaceOrder", "PlaceOrder");
  }

  @Test
  void aSmallOrderIsOneSlice() throws IOException {
    replies(InMemoryTransport.ok(placed("1001")));
    try (TradeSmart ts = sync()) {
      SlicedOrderResult result = ts.placeSlicedOrder(order(130));
      assertThat(result.sliceQuantities()).containsExactly(130L);
      assertThat(result.complete()).isTrue();
    }
  }

  // ------------------------------------------------------------------ stops

  @Test
  void aRejectedSecondSliceStopsTheRun() throws IOException {
    replies(InMemoryTransport.ok(placed("1001")), InMemoryTransport.ok(REJECTED));
    try (TradeSmart ts = sync()) {
      SlicedOrderResult result = ts.placeSlicedOrder(order(3965));

      assertThat(result.complete()).isFalse();
      assertThat(result.orderIds()).containsExactly("1001");
      assertThat(result.placedQuantity()).isEqualTo(1755);
      assertThat(result.unsentQuantity()).isEqualTo(2210); // the rejected 1755 and the unsent 455
      assertThat(result.sliceQuantities()).containsExactly(1755L, 1755L, 455L);
      assertThat(result.error()).isExactlyInstanceOf(OrderRejectedException.class);
    }
    assertThat(endpoints()).containsExactly("zip", "GetSecurityInfo", "PlaceOrder", "PlaceOrder");
    assertThat(h.orders.messages("WARN"))
        .contains(
            "place_sliced_order stopped (OrderRejectedException): 1/3 slices placed, quantity"
                + " 1755 placed, 2210 unsent");
  }

  private static final String LPP_REFUSED =
      "{\"stat\":\"Not_Ok\",\"emsg\":\"17070: The Price is out of the current LPP range.\","
          + "\"request_time\":\"10:00:00 10-11-2026\"}";

  @Test
  void aPriceBandSliceIsRecordedAsAPriceBandExceptionAndNothingMoreIsSent() throws IOException {
    replies(InMemoryTransport.ok(placed("1001")), InMemoryTransport.ok(LPP_REFUSED));
    try (TradeSmart ts = sync()) {
      SlicedOrderResult result = ts.placeSlicedOrder(order(3965));

      assertThat(result.complete()).isFalse();
      assertThat(result.orderIds()).containsExactly("1001");
      assertThat(result.sliceQuantities()).containsExactly(1755L, 1755L, 455L);
      assertThat(result.error()).isExactlyInstanceOf(PriceBandException.class);
      assertThat(result.error()).isInstanceOf(OrderRejectedException.class);
    }
    assertThat(endpoints()).containsExactly("zip", "GetSecurityInfo", "PlaceOrder", "PlaceOrder");
    assertThat(placeOrderBodies()).hasSize(2);
  }

  @Test
  void aPriceBandSliceIsRecordedOnTheAsyncClientToo() throws Exception {
    replies(InMemoryTransport.ok(placed("1001")), InMemoryTransport.ok(LPP_REFUSED));
    try (AsyncTradeSmart ts = async()) {
      SlicedOrderResult result = ts.placeSlicedOrder(order(3965)).get(30, TimeUnit.SECONDS);

      assertThat(result.orderIds()).containsExactly("1001");
      assertThat(result.error()).isExactlyInstanceOf(PriceBandException.class);
    }
    assertThat(endpoints()).containsExactly("zip", "GetSecurityInfo", "PlaceOrder", "PlaceOrder");
  }

  @Test
  void anUnknownSliceOutcomeStopsTheRunAndCarriesThePartialResult() throws IOException {
    replies(InMemoryTransport.ok(placed("1001")), InMemoryTransport.failure("read_timeout"));
    try (TradeSmart ts = sync()) {
      assertThatThrownBy(() -> ts.placeSlicedOrder(order(3965)))
          .isInstanceOfSatisfying(
              OrderStatusUnknownException.class,
              e -> {
                assertThat(e.endpoint()).isEqualTo("PlaceOrder");
                assertThat(e.getMessage())
                    .contains("slice 2 of 3 has an unknown outcome")
                    .contains("Check orders() before sending anything again");
                SlicedOrderResult partial = e.slicedResult();
                assertThat(partial).isNotNull();
                assertThat(partial.orderIds()).containsExactly("1001");
                assertThat(partial.placedQuantity()).isEqualTo(1755);
                assertThat(partial.unsentQuantity()).isEqualTo(2210);
                assertThat(partial.complete()).isFalse();
                assertThat(partial.error()).isNull();
              });
    }
    assertThat(endpoints()).containsExactly("zip", "GetSecurityInfo", "PlaceOrder", "PlaceOrder");
    assertThat(h.orders.messages("WARN"))
        .contains(
            "place_sliced_order unknown: 1/3 slices placed, quantity 1755 placed, 2210 unsent");
  }

  @Test
  void anInterruptBetweenSlicesStopsFurtherSlices() throws IOException {
    replies(
        InMemoryTransport.ok(placed("1001")),
        InMemoryTransport.ok(placed("1002")),
        InMemoryTransport.ok(placed("1003")));
    // The interrupt lands while the first slice is answered: it is placed, nothing more is sent.
    h.transport.afterSent(
        () -> {
          if (h.transport.count() == 3) {
            Thread.currentThread().interrupt();
          }
        });
    try (TradeSmart ts = sync()) {
      assertThatThrownBy(() -> ts.placeSlicedOrder(order(3965)))
          .isInstanceOfSatisfying(
              CancellationException.class,
              e ->
                  assertThat(e.getSuppressed())
                      .singleElement()
                      .satisfies(
                          note ->
                              assertThat(note.getMessage())
                                  .contains("placeSlicedOrder interrupted (CancellationException)")
                                  .contains("1 slice(s) placed (order ids: 1001)")
                                  .contains("quantity 1755 of 3965 placed, 2210 unsent")));
      assertThat(Thread.interrupted()).as("the interrupt flag stays set").isTrue();
    }
    assertThat(endpoints()).containsExactly("zip", "GetSecurityInfo", "PlaceOrder");
    assertThat(h.orders.messages("WARN"))
        .contains(
            "place_sliced_order interrupted (CancellationException): 1/3 slices placed, quantity"
                + " 1755 placed, 2210 unsent");
  }

  @Test
  void cancellingTheAsyncFutureStopsFurtherSlices() throws Exception {
    replies(
        InMemoryTransport.ok(placed("1001")),
        InMemoryTransport.ok(placed("1002")),
        InMemoryTransport.ok(placed("1003")));
    AtomicReference<CompletableFuture<SlicedOrderResult>> future = new AtomicReference<>();
    CountDownLatch started = new CountDownLatch(1);
    h.transport.afterSent(
        () -> {
          if (h.transport.count() == 3) {
            try {
              started.await();
            } catch (InterruptedException e) {
              Thread.currentThread().interrupt();
            }
            future.get().cancel(true);
          }
        });
    try (AsyncTradeSmart ts = async()) {
      future.set(ts.placeSlicedOrder(order(3965)));
      started.countDown();
      assertThatThrownBy(() -> future.get().get(30, TimeUnit.SECONDS))
          .isInstanceOf(CancellationException.class);
      long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
      while (h.orders.messages("WARN").stream().noneMatch(m -> m.contains("interrupted"))
          && System.nanoTime() < deadline) {
        Thread.onSpinWait();
      }
    }
    assertThat(endpoints()).containsExactly("zip", "GetSecurityInfo", "PlaceOrder");
    assertThat(h.orders.messages("WARN"))
        .anyMatch(m -> m.startsWith("place_sliced_order interrupted (CancellationException)"));
  }

  @Test
  void completingTheAsyncFutureFromOutsideStopsFurtherSlices() throws Exception {
    assertAnOutsideCompletionStopsFurtherSlices(
        future -> future.completeExceptionally(new TimeoutException("caller's timeout")));
  }

  @Test
  void anOrTimeoutOnTheAsyncFutureStopsFurtherSlices() throws Exception {
    assertAnOutsideCompletionStopsFurtherSlices(
        future -> {
          future.orTimeout(100, TimeUnit.MILLISECONDS);
          long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
          while (!future.isDone() && System.nanoTime() < deadline) {
            Thread.onSpinWait();
          }
        });
  }

  /**
   * The timeout's completion is visible ({@code isDone()}, a caller's {@code get()} returns) before
   * the future's dependent stages run, and a caller's own stage registered later runs first: the
   * stop must not depend on a dependent stage. The caller's stage holds the timeout thread until a
   * second slice is sent or the run has logged its summary (at most 3 s), while the run goes on as
   * soon as the future is done.
   */
  @Test
  void anOrTimeoutStopsFurtherSlicesBeforeAnyDependentStageRuns() throws Exception {
    assertAnOutsideCompletionStopsFurtherSlices(
        future -> {
          CompletableFuture<SlicedOrderResult> unused =
              future.whenComplete(
                  (result, error) -> {
                    long until = System.nanoTime() + Duration.ofSeconds(3).toNanos();
                    while (h.transport.count() < 4
                        && !summaryLogged()
                        && System.nanoTime() < until) {
                      Thread.onSpinWait();
                    }
                  });
          future.orTimeout(50, TimeUnit.MILLISECONDS);
          long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
          while (!future.isDone() && System.nanoTime() < deadline) {
            Thread.onSpinWait();
          }
        });
  }

  /**
   * {@code completeAsync} with a supplier that throws completes the future from outside too: the
   * interrupt must come first on that path as well.
   */
  @Test
  void aCompleteAsyncWhoseSupplierThrowsStopsFurtherSlices() throws Exception {
    assertAnOutsideCompletionStopsFurtherSlices(
        future -> {
          CompletableFuture<SlicedOrderResult> unused =
              future.completeAsync(
                  () -> {
                    throw new IllegalStateException("caller's supplier failed");
                  },
                  Runnable::run);
        },
        IllegalStateException.class);
  }

  /**
   * Work that throws a checked exception (sneaky-thrown: no SDK code declares one) still completes
   * the future, exceptionally, and the client's thread is released.
   */
  @Test
  void workThatThrowsACheckedExceptionCompletesTheFuture() throws Exception {
    replies(InMemoryTransport.ok(placed("1001")));
    h.transport.afterSent(
        () -> {
          if (h.transport.count() == 3) {
            SlicedOrdersTest.<RuntimeException>sneakyThrow(new IOException("checked"));
          }
        });
    try (AsyncTradeSmart ts = async()) {
      CompletableFuture<SlicedOrderResult> future = ts.placeSlicedOrder(order(3965));
      assertThatThrownBy(() -> future.get(30, TimeUnit.SECONDS))
          .isInstanceOf(ExecutionException.class)
          .hasCauseInstanceOf(IOException.class);
      // A later outside completion has no running work to interrupt, and the client still works.
      assertThat(future.cancel(true)).isFalse();
      h.transport.reply(InMemoryTransport.ok(placed("2001")));
      assertThat(
              ts.placeOrder(
                      PlaceOrderParams.builder()
                          .exchange("NSE")
                          .tradingsymbol("ACC-EQ")
                          .quantity(1)
                          .transactionType("BUY")
                          .product("CNC")
                          .orderType("MARKET")
                          .build())
                  .get(30, TimeUnit.SECONDS))
          .isEqualTo("2001");
    }
    assertThat(endpoints()).containsExactly("zip", "GetSecurityInfo", "PlaceOrder", "PlaceOrder");
  }

  @SuppressWarnings("unchecked")
  private static <E extends Throwable> void sneakyThrow(Throwable e) throws E {
    throw (E) e;
  }

  /** Whether the run has logged its summary line. */
  private boolean summaryLogged() {
    return h.orders.messages("WARN").stream().anyMatch(m -> m.contains("place_sliced_order"))
        || h.orders.messages("INFO").stream().anyMatch(m -> m.contains("place_sliced_order"));
  }

  /**
   * {@code stop} completes the future (a caller's timeout) while slice 1 is answered: slice 1 is
   * placed, no other slice is sent, and the run logs {@code interrupted}.
   */
  private void assertAnOutsideCompletionStopsFurtherSlices(
      Consumer<CompletableFuture<SlicedOrderResult>> stop) throws Exception {
    assertAnOutsideCompletionStopsFurtherSlices(stop, TimeoutException.class);
  }

  /** As above; the future fails with {@code cause}. */
  private void assertAnOutsideCompletionStopsFurtherSlices(
      Consumer<CompletableFuture<SlicedOrderResult>> stop, Class<? extends Throwable> cause)
      throws Exception {
    replies(
        InMemoryTransport.ok(placed("1001")),
        InMemoryTransport.ok(placed("1002")),
        InMemoryTransport.ok(placed("1003")));
    AtomicReference<CompletableFuture<SlicedOrderResult>> future = new AtomicReference<>();
    CountDownLatch started = new CountDownLatch(1);
    h.transport.afterSent(
        () -> {
          if (h.transport.count() == 3) {
            try {
              started.await();
            } catch (InterruptedException e) {
              Thread.currentThread().interrupt();
            }
            stop.accept(future.get());
          }
        });
    try (AsyncTradeSmart ts = async()) {
      future.set(ts.placeSlicedOrder(order(3965)));
      started.countDown();
      // The run's summary line first, the future after: a thread waiting in get() helps run the
      // future's dependent stages, so waiting on it first would hide a stop that relies on them.
      long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
      while (!summaryLogged() && System.nanoTime() < deadline) {
        Thread.onSpinWait();
      }
      assertThatThrownBy(() -> future.get().get(30, TimeUnit.SECONDS))
          .isInstanceOf(ExecutionException.class)
          .hasCauseInstanceOf(cause);
    }
    assertThat(endpoints()).containsExactly("zip", "GetSecurityInfo", "PlaceOrder");
    assertThat(h.orders.messages("WARN"))
        .anyMatch(m -> m.startsWith("place_sliced_order interrupted (CancellationException)"));
  }

  // ------------------------------------------------------------------ refused before any order

  @Test
  void anUnknownSymbolIsRefusedBeforeAnyOrder() throws IOException {
    h.transport.reply(
        InMemoryTransport.binary(200, zip("NFO_symbols.txt", SCRIPT_MASTER), LAST_MODIFIED));
    try (TradeSmart ts = sync()) {
      PlaceSlicedOrderParams params =
          PlaceSlicedOrderParams.builder()
              .exchange("NFO")
              .tradingsymbol("NOSUCHSYMBOL")
              .quantity(65)
              .transactionType("BUY")
              .product("NRML")
              .orderType("MARKET")
              .build();
      assertThatThrownBy(() -> ts.placeSlicedOrder(params))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageNotContaining("NOSUCHSYMBOL");
    }
    assertThat(endpoints()).containsExactly("zip");
  }

  @Test
  void aLotSizeThatDiffersFromTheScriptMasterIsRefused() throws IOException {
    h.transport.reply(
        InMemoryTransport.binary(200, zip("NFO_symbols.txt", SCRIPT_MASTER), LAST_MODIFIED),
        InMemoryTransport.ok(SECURITY_INFO.replace("\"ls\":\"65\"", "\"ls\":\"75\"")));
    try (TradeSmart ts = sync()) {
      assertThatThrownBy(() -> ts.placeSlicedOrder(order(130)))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("lot size");
    }
    assertThat(endpoints()).containsExactly("zip", "GetSecurityInfo");
  }

  @Test
  void moreSlicesThanThePerSecondLimitInRaiseModeAreAConfigurationError() throws IOException {
    replies();
    ClientConfig config = configBuilder().rateLimitMode("raise").build();
    try (TradeSmart ts = sync(config)) {
      // 11 slices of 1755 with the default 10 per second.
      assertThatThrownBy(() -> ts.placeSlicedOrder(order(1755L * 11)))
          .isInstanceOf(ConfigurationException.class)
          .hasMessageContaining("order_rate_limit_per_second=10")
          .hasMessageContaining("nothing was sent");
    }
    assertThat(endpoints()).containsExactly("zip", "GetSecurityInfo");
  }

  @Test
  void noRoomInTheCurrentMinuteIsARateLimitErrorBeforeAnyOrder() throws IOException {
    ClientConfig config =
        configBuilder().orderRateLimitPerSecond(3).orderRateLimitPerMinute(3).build();
    h.transport.reply(InMemoryTransport.ok(placed("9001")));
    replies();
    try (TradeSmart ts = sync(config)) {
      ts.placeOrder(
          PlaceOrderParams.builder()
              .exchange("NSE")
              .tradingsymbol("ACC-EQ")
              .quantity(1)
              .transactionType("BUY")
              .product("CNC")
              .orderType("MARKET")
              .build());
      // Three slices, but one of the three slots of the minute is taken (the clock stands still).
      assertThatThrownBy(() -> ts.placeSlicedOrder(order(3965)))
          .isInstanceOfSatisfying(
              RateLimitException.class,
              e -> {
                assertThat(e.endpoint()).isEqualTo("PlaceOrder");
                assertThat(e.httpStatus()).isNull();
                assertThat(e.retryAfter()).isEqualTo(Duration.ofSeconds(60));
                assertThat(e.getMessage())
                    .contains("client-side rate limit for orders (3 per minute)");
              });
    }
    assertThat(endpoints()).containsExactly("PlaceOrder", "zip", "GetSecurityInfo");
  }

  /**
   * Cancels share the orders window (sdk-behaviour.md §3.4): 590 cancels leave 10 slots of 600, so
   * a 20-slice order is refused before its first slice. The 10th-oldest cancel leaves the minute at
   * 60.45 s; now is 58.5 s, so the wait is 1.95 s, more than the 1 s cap.
   */
  @Test
  void theUpFrontRoomCountsCancels() throws IOException {
    for (int i = 0; i < 590; i++) {
      h.transport.reply(
          InMemoryTransport.ok("{\"stat\":\"Ok\",\"request_time\":\"10:00:00 10-11-2026\"}"));
    }
    replies();
    Instant start = h.limiterClock.instant();
    try (TradeSmart ts = sync()) {
      for (int i = 0; i < 590; i++) { // 10 a second, each second's 10 within its first half
        h.limiterClock.set(start.plusMillis((i / 10) * 1000L + (i % 10) * 50L));
        ts.cancelOrder("26120500000001");
      }
      h.limiterClock.set(start.plusMillis(58_500));
      assertThatThrownBy(() -> ts.placeSlicedOrder(order(20 * 1755L)))
          .isInstanceOfSatisfying(
              RateLimitException.class,
              e -> {
                assertThat(e.getMessage())
                    .contains("client-side rate limit for orders (600 per minute)");
                assertThat(e.endpoint()).isEqualTo("PlaceOrder");
                assertThat(e.httpStatus()).isNull();
                assertThat(e.retryAfter()).isEqualTo(Duration.ofMillis(1950));
              });
    }
    List<String> names = endpoints();
    assertThat(names).hasSize(592);
    assertThat(names.subList(590, 592)).containsExactly("zip", "GetSecurityInfo");
    assertThat(names).doesNotContain("PlaceOrder");
  }

  @Test
  void theAsyncClientFailsTheFutureForARefusal() {
    try (AsyncTradeSmart ts = async()) {
      CompletableFuture<SlicedOrderResult> future =
          ts.placeSlicedOrder(PlaceSlicedOrderParams.builder().exchange("NFO").build());
      assertThatThrownBy(() -> future.get(30, TimeUnit.SECONDS))
          .isInstanceOf(ExecutionException.class)
          .hasCauseInstanceOf(IllegalArgumentException.class);
    }
    assertThat(h.transport.count()).isZero();
  }
}
