package in.tradesmartonline.sdk.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import in.tradesmartonline.sdk.ClientConfig;
import in.tradesmartonline.sdk.analytics.ChainRow;
import in.tradesmartonline.sdk.enums.Exchange;
import in.tradesmartonline.sdk.errors.ConfigurationException;
import in.tradesmartonline.sdk.errors.SubscriptionLimitException;
import in.tradesmartonline.sdk.errors.TradeSmartException;
import in.tradesmartonline.sdk.impl.json.JsonReader;
import in.tradesmartonline.sdk.impl.log.CapturedLog;
import in.tradesmartonline.sdk.impl.transport.PreparedRequest;
import in.tradesmartonline.sdk.models.StreamMessage;
import in.tradesmartonline.sdk.stream.AsyncLiveOptionChain;
import in.tradesmartonline.sdk.stream.AsyncTradeSmartStream;
import in.tradesmartonline.sdk.stream.StreamState;
import in.tradesmartonline.sdk.stream.TestStreams;
import in.tradesmartonline.sdk.support.InMemoryTransport;
import in.tradesmartonline.sdk.support.MutableClock;
import in.tradesmartonline.sdk.support.Poll;
import in.tradesmartonline.sdk.support.TestWebSocketServer;
import in.tradesmartonline.sdk.support.TestWebSocketServer.Peer;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * The live option chain on the async stream (sdk-behaviour.md §9.9): the factory's future (failed
 * for argument errors, the script master read on an SDK thread, before {@code connect()}), chains
 * fed with no message consumer, {@code onUpdate} on the {@code tradesmart-chain-callbacks} thread,
 * async stages started and never awaited, errors and limit refusals logged, and the bounded close.
 */
@Timeout(60)
class LiveChainAsyncTest {

  private static final String CLIENT = "TEST1";
  private static final String TOKEN = "tok-SECRET-0123456789";
  private static final Duration WAIT = Duration.ofSeconds(20);
  private static final long SECOND = 1_000_000_000L;
  private static final String CALLBACK_THREAD = "tradesmart-chain-callbacks";

  /** 2026-11-18 14:45 IST. */
  private static final Instant START = Instant.parse("2026-11-18T09:15:00Z");

  private static final LocalDate E1 = LocalDate.of(2026, 11, 24);
  private static final String UNDERLYING = "NSE|26000";

  @TempDir Path dir;

  private final TestWebSocketServer server = TestWebSocketServer.start();
  private final CapturedLog log = CapturedLog.create("tradesmart.stream");
  private final MutableClock clock = new MutableClock(START);
  private final AtomicLong ticks = new AtomicLong();
  private final InMemoryTransport transport = new InMemoryTransport();
  private final List<AsyncTradeSmartStream> streams = new ArrayList<>();
  private final List<CompletableFuture<?>> stages = new CopyOnWriteArrayList<>();

  /** The {@code lp} of each key's acknowledgement (default {@code 100.00}). */
  private final Map<String, String> prices = new ConcurrentHashMap<>();

  /** Keys the server does not acknowledge. */
  private final Set<String> noAck = ConcurrentHashMap.newKeySet();

  private final List<Seen> seen = new CopyOnWriteArrayList<>();

  /** One callback, and the thread it ran on. */
  private record Seen(String what, String thread) {}

  @AfterEach
  void tearDown() throws Exception {
    for (CompletableFuture<?> stage : stages) {
      stage.complete(null);
    }
    for (AsyncTradeSmartStream stream : streams) {
      stream.close().get(10, TimeUnit.SECONDS);
    }
    server.close();
    assertThat(server.protocolErrors()).as("unmasked client frames").isZero();
    assertThat(String.join("\n", log.messages("ERROR"))).doesNotContain(TOKEN);
  }

  // --- the script master (as LiveChainSyncTest) --------------------------------------------------

  private static String token(int strike, String type) {
    return String.valueOf(50000 + (type.equals("CE") ? 0 : 1000) + (strike - 24000) / 50);
  }

  private static String key(int strike, String type) {
    return "NFO|" + token(strike, type);
  }

  private static String master() {
    StringBuilder text =
        new StringBuilder(
            "Exchange,Token,LotSize,Symbol,TradingSymbol,Expiry,Instrument,OptionType,"
                + "StrikePrice,TickSize,\n");
    for (int strike = 24000; strike <= 26000; strike += 50) {
      for (String type : List.of("CE", "PE")) {
        text.append("NFO,")
            .append(token(strike, type))
            .append(",65,NIFTY,NIFTY24NOV")
            .append(strike)
            .append(type)
            .append(",24-NOV-2026,OPTIDX,")
            .append(type)
            .append(',')
            .append(strike)
            .append(",0.05,\n");
      }
    }
    return text.toString();
  }

  private void serveMaster() {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    try (ZipOutputStream zip = new ZipOutputStream(out)) {
      zip.putNextEntry(new ZipEntry("NFO_symbols.txt"));
      zip.write(master().getBytes(StandardCharsets.UTF_8));
      zip.closeEntry();
    } catch (IOException e) {
      throw new AssertionError(e);
    }
    transport.reply(
        InMemoryTransport.binary(
            200,
            out.toByteArray(),
            Map.of("Last-Modified", List.of("Sun, 15 Nov 2026 01:30:00 GMT"))));
  }

  private void onlyScriptMasterRequests(int count) {
    assertThat(transport.requests()).hasSize(count);
    for (PreparedRequest request : transport.requests()) {
      assertThat(request.body()).as("a GET").isNull();
      assertThat(request.uri().getPath()).endsWith("/NFO_symbols.txt.zip");
    }
  }

  // --- the stream --------------------------------------------------------------------------------

  private ClientConfig config() {
    return ClientConfig.builder()
        .wsUrl(server.url())
        .wsAuthTimeout(15.0)
        .heartbeatInterval(30.0)
        .reconnectBackoffBase(0.01)
        .reconnectBackoffCap(0.02)
        .instrumentsDir(dir.toString())
        .scriptMasterRecheckMinutes(1)
        .build();
  }

  private BiConsumer<Peer, String> answering() {
    BiConsumer<Peer, String> acks = TestWebSocketServer.autoAck();
    return (peer, text) -> {
      acks.accept(peer, text);
      String type = TestWebSocketServer.typeOf(text);
      if ("t".equals(type)) {
        for (String k : keysOf(text)) {
          if (!k.startsWith("BSE|") && !noAck.contains(k)) {
            peer.send(tick("tk", k, prices.getOrDefault(k, "100.00")));
          }
        }
      } else if ("u".equals(type)) {
        peer.send("{\"t\":\"uk\",\"k\":\"" + String.join("#", keysOf(text)) + "\"}");
      }
    };
  }

  private static List<String> keysOf(String frame) {
    Map<?, ?> map = (Map<?, ?>) JsonReader.parse(frame);
    return Arrays.asList(((String) map.get("k")).split("#"));
  }

  private static String tick(String type, String key, String lastPrice) {
    String[] parts = key.split("\\|");
    return "{\"t\":\""
        + type
        + "\",\"e\":\""
        + parts[0]
        + "\",\"tk\":\""
        + parts[1]
        + "\",\"lp\":\""
        + lastPrice
        + "\",\"oi\":\"1000\"}";
  }

  /** A stream with no message consumer. */
  private AsyncTradeSmartStream stream() {
    return stream(null);
  }

  private AsyncTradeSmartStream stream(@Nullable Consumer<StreamMessage> onMessage) {
    server.onText(answering());
    AsyncTradeSmartStream stream =
        TestStreams.async(
            CLIENT,
            TOKEN,
            AsyncTradeSmartStream.Options.builder().config(config()).onMessage(onMessage).build(),
            TestStreams.seams(log.log(), clock, ticks::get, transport));
    streams.add(stream);
    return stream;
  }

  private AsyncTradeSmartStream connected() throws Exception {
    AsyncTradeSmartStream stream = stream();
    stream.connect().get(WAIT.toSeconds(), TimeUnit.SECONDS);
    assertThat(stream.state()).isEqualTo(StreamState.CONNECTED);
    return stream;
  }

  private static AsyncLiveOptionChain.Options.Builder options() {
    return AsyncLiveOptionChain.Options.builder();
  }

  private static <T> T get(CompletableFuture<T> future) throws Exception {
    return future.get(WAIT.toSeconds(), TimeUnit.SECONDS);
  }

  private Peer peer() {
    return server.peer(0, WAIT);
  }

  private void record(String what) {
    seen.add(new Seen(what, Thread.currentThread().getName()));
  }

  private static String plain(@Nullable BigDecimal value) {
    return value == null ? "null" : value.toPlainString();
  }

  private BiConsumer<AsyncLiveOptionChain, ChainRow> updates() {
    return (chain, row) -> record("update:NFO|" + row.token() + ":" + plain(row.lastPrice()));
  }

  private boolean saw(String what) {
    return seen.stream().anyMatch(s -> s.what().equals(what));
  }

  private void await(BooleanSupplier condition, String what) {
    Poll.untilUninterruptibly(
        condition,
        WAIT,
        () -> "timed out waiting for " + what + "; seen " + seen + ", log " + log.lines());
  }

  private static boolean filled(AsyncLiveOptionChain chain) {
    return !chain.rows().isEmpty() && chain.rows().stream().allMatch(r -> r.lastPrice() != null);
  }

  private static Set<String> window(int from, int to) {
    Set<String> out = new HashSet<>();
    for (int strike = from; strike <= to; strike += 50) {
      out.add(key(strike, "CE"));
      out.add(key(strike, "PE"));
    }
    return out;
  }

  private static List<BigDecimal> strikes(int from, int to) {
    List<BigDecimal> out = new ArrayList<>();
    for (int strike = from; strike <= to; strike += 50) {
      out.add(BigDecimal.valueOf(strike));
    }
    return out;
  }

  /** 985 BSE keys (never acknowledged): with a 13-key chain, a 2-strike move goes over 1000. */
  private static List<String> filler() {
    List<String> out = new ArrayList<>();
    for (int i = 1; i <= 1000 - 13 - 2; i++) {
      out.add("BSE|" + i);
    }
    return out;
  }

  /** Every frame the client queued before this call has reached the server. */
  private void marker(AsyncTradeSmartStream stream) throws Exception {
    int before = peer().textsOfType("d").size();
    get(stream.subscribeDepth("NSE|7"));
    server.await(() -> peer().textsOfType("d").size() > before, WAIT, "the marker");
  }

  // --- building ----------------------------------------------------------------------------------

  @Test
  void asyncChainBuildsWithNoRestCall() throws Exception {
    serveMaster();
    List<String> downloadThreads = new CopyOnWriteArrayList<>();
    transport.afterSent(() -> downloadThreads.add(Thread.currentThread().getName()));
    AsyncTradeSmartStream stream = connected();

    AsyncLiveOptionChain chain =
        get(stream.optionChain(Exchange.NFO, " NIFTY ", options().strike(25000).count(2).build()));

    await(() -> filled(chain), "the acks");
    assertThat(chain.exchange()).isEqualTo("NFO");
    assertThat(chain.symbol()).isEqualTo("NIFTY");
    assertThat(chain.expiry()).isEqualTo(E1);
    assertThat(chain.centre()).isEqualByComparingTo("25000");
    assertThat(chain.strikes()).containsExactlyElementsOf(strikes(24950, 25100));
    assertThat(chain.snapshot().rows()).hasSize(8);
    assertThat(downloadThreads).hasSize(1).allMatch(name -> name.startsWith("tradesmart-async"));

    get(chain.recenter(25100));
    assertThat(chain.centre()).isEqualByComparingTo("25100");
    get(chain.recenter("25200"));
    get(chain.recenter(new BigDecimal("25300")));
    assertThat(chain.centre()).isEqualByComparingTo("25300");
    get(chain.close());
    assertThat(chain.isClosed()).isTrue();
    assertThat(chain.toString()).contains("AsyncLiveOptionChain(", "NFO", "closed=true");

    onlyScriptMasterRequests(1);
  }

  @Test
  void asyncInvalidArgumentsGiveAFailedFuture() throws Exception {
    AsyncTradeSmartStream stream = connected();
    List<AsyncLiveOptionChain.Options> bad =
        List.of(
            options().strike(25000).count(0).build(),
            options().strike(25000).count(51).build(),
            options().strike(25000).autoRecenter(true).build(),
            options().build(),
            options().underlying("NSE").build(),
            options().strike("abc").build());
    for (AsyncLiveOptionChain.Options o : bad) {
      CompletableFuture<AsyncLiveOptionChain> future = stream.optionChain(Exchange.NFO, "NIFTY", o);
      assertThat(future).as(o.toString()).isCompletedExceptionally();
      assertThatThrownBy(future::join).cause().isInstanceOf(IllegalArgumentException.class);
    }
    assertThat(stream.optionChain(Exchange.NFO, "NIFTY")).isCompletedExceptionally();
    CompletableFuture<AsyncLiveOptionChain> nse =
        stream.optionChain(Exchange.NSE, "NIFTY", options().strike(25000).build());
    assertThat(nse).isCompletedExceptionally();
    assertThatThrownBy(nse::join)
        .cause()
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("NSE");
    assertThat(transport.calls()).isZero();
  }

  @Test
  void asyncBothOnUpdateFormsRefused() {
    AsyncLiveOptionChain.Options.Builder builder =
        options()
            .strike(25000)
            .onUpdate((chain, row) -> {})
            .onUpdateAsync((chain, row) -> CompletableFuture.completedFuture(null));
    assertThatThrownBy(builder::build)
        .isInstanceOf(ConfigurationException.class)
        .hasMessageContaining("onUpdate");
    assertThat(options().onUpdate(updates()).build().toString()).contains("onUpdate=true");
    assertThat(options().build().toString()).contains("onUpdate=false");
  }

  // --- updates -----------------------------------------------------------------------------------

  @Test
  void chainFedWithoutAnyMessageConsumer() throws Exception {
    serveMaster();
    AsyncTradeSmartStream stream = connected(); // no onMessage, no messages() subscriber
    AsyncLiveOptionChain chain =
        get(
            stream.optionChain(
                Exchange.NFO,
                "NIFTY",
                options().strike(25000).count(1).onUpdate(updates()).build()));
    await(() -> filled(chain), "the acks");

    String ce = key(25000, "CE");
    peer().send(tick("tf", ce, "123.45"));
    await(() -> saw("update:" + ce + ":123.45"), "the update");
    assertThat(chain.rows().get(0).lastPrice()).isEqualByComparingTo("123.45");
  }

  @Test
  void plainOnUpdateRunsOnTheChainCallbackThread() throws Exception {
    serveMaster();
    List<String> messageThreads = new CopyOnWriteArrayList<>();
    AsyncTradeSmartStream stream =
        stream(m -> messageThreads.add(Thread.currentThread().getName()));
    get(stream.connect());
    String ce = key(25000, "CE");
    get(stream.subscribeTouchline(ce)); // the client holds one key too
    AsyncLiveOptionChain chain =
        get(
            stream.optionChain(
                Exchange.NFO,
                "NIFTY",
                options().strike(25000).count(1).onUpdate(updates()).build()));
    await(() -> filled(chain), "the acks");

    peer().send(tick("tf", ce, "11.00"));
    peer().send(tick("tf", key(25050, "PE"), "22.00"));
    await(() -> saw("update:" + ce + ":11.00"), "the shared key's update");
    await(() -> saw("update:" + key(25050, "PE") + ":22.00"), "the chain-only update");
    assertThat(seen).isNotEmpty().allMatch(s -> s.thread().equals(CALLBACK_THREAD));
    assertThat(messageThreads).isNotEmpty().noneMatch(name -> name.equals(CALLBACK_THREAD));
  }

  @Test
  void asyncOnUpdateStageIsNotAwaited() throws Exception {
    serveMaster();
    AsyncTradeSmartStream stream = connected();
    AtomicInteger calls = new AtomicInteger();
    AsyncLiveOptionChain chain =
        get(
            stream.optionChain(
                Exchange.NFO,
                "NIFTY",
                options()
                    .strike(25000)
                    .count(1)
                    .onUpdateAsync(
                        (c, row) -> {
                          calls.incrementAndGet();
                          record("update:NFO|" + row.token() + ":" + plain(row.lastPrice()));
                          CompletableFuture<Void> never = new CompletableFuture<>();
                          stages.add(never);
                          return never; // never completes (until tearDown)
                        })
                    .build()));
    await(() -> filled(chain), "the acks");

    String ce = key(25000, "CE");
    for (int i = 1; i <= 3; i++) {
      String lp = i + ".00";
      peer().send(tick("tf", ce, lp));
      await(() -> saw("update:" + ce + ":" + lp), "update " + lp);
    }
    assertThat(calls.get()).isGreaterThanOrEqualTo(3);
    assertThat(seen).allMatch(s -> s.thread().equals(CALLBACK_THREAD));
  }

  @Test
  void onUpdateErrorsAreLoggedAtError() throws Exception {
    serveMaster();
    AsyncTradeSmartStream stream = connected();
    AsyncLiveOptionChain plain =
        get(
            stream.optionChain(
                Exchange.NFO,
                "NIFTY",
                options()
                    .strike(25000)
                    .count(1)
                    .onUpdate(
                        (c, row) -> {
                          record("plain:" + plain(row.lastPrice()));
                          throw new IllegalStateException("synthetic onUpdate failure");
                        })
                    .build()));
    AsyncLiveOptionChain staged =
        get(
            stream.optionChain(
                Exchange.NFO,
                "NIFTY",
                options()
                    .strike(25000)
                    .count(1)
                    .onUpdateAsync(
                        (c, row) -> {
                          record("staged:" + plain(row.lastPrice()));
                          return CompletableFuture.failedFuture(
                              new ArithmeticException("synthetic stage failure"));
                        })
                    .build()));
    await(() -> filled(plain) && filled(staged), "the acks");

    peer().send(tick("tf", key(25000, "CE"), "200.00"));
    await(() -> saw("plain:200.00") && saw("staged:200.00"), "both updates after errors");
    await(
        () ->
            log.messages("ERROR").stream()
                    .anyMatch(
                        m ->
                            m.equals(
                                "live option chain onUpdate callback raised: IllegalStateException"))
                && log.messages("ERROR").stream()
                    .anyMatch(
                        m ->
                            m.equals(
                                "live option chain onUpdate callback raised: ArithmeticException")),
        "both errors logged");
    assertThat(String.join("\n", log.messages("ERROR"))).doesNotContain("synthetic");
  }

  @Test
  void receivePathLimitRefusalIsLoggedAtWarning() throws Exception {
    serveMaster();
    prices.put(UNDERLYING, "25000.00");
    AsyncTradeSmartStream stream = connected();
    AsyncLiveOptionChain chain =
        get(
            stream.optionChain(
                Exchange.NFO,
                "NIFTY",
                options()
                    .strike(25000)
                    .count(3)
                    .underlying(UNDERLYING)
                    .autoRecenter(true)
                    .build()));
    await(() -> filled(chain) && stream.snapshot(UNDERLYING) != null, "the acks");
    get(stream.subscribeTouchline(filler()));

    peer().send(tick("tf", UNDERLYING, "25100.00")); // 2 strikes away: over the limit
    await(() -> log.anyContains("window not moved"), "the refusal");
    TestStreams.flushChainMoves(stream);

    assertThat(log.messages("WARN"))
        .anyMatch(m -> m.startsWith("live option chain NFO NIFTY: window not moved"));
    assertThat(log.messages("ERROR")).isEmpty();
    assertThat(chain.centre()).isEqualByComparingTo("25000");
    assertThat(chain.strikes()).containsExactlyElementsOf(strikes(24900, 25150));
  }

  @Test
  void asyncRecenterOverLimitFailsTheFuture() throws Exception {
    serveMaster();
    AsyncTradeSmartStream stream = connected();
    AsyncLiveOptionChain chain =
        get(
            stream.optionChain(
                Exchange.NFO,
                "NIFTY",
                options().strike(25000).count(3).underlying(UNDERLYING).build()));
    await(() -> filled(chain), "the acks");
    get(stream.subscribeTouchline(filler()));
    marker(stream);
    int subscribes = peer().textsOfType("t").size();

    CompletableFuture<Void> recenter = chain.recenter(25100);

    assertThatThrownBy(() -> get(recenter))
        .isInstanceOf(ExecutionException.class)
        .cause()
        .isInstanceOf(SubscriptionLimitException.class);
    assertThat(chain.centre()).isEqualByComparingTo("25000");
    assertThat(chain.strikes()).containsExactlyElementsOf(strikes(24900, 25150));
    marker(stream);
    assertThat(peer().textsOfType("t")).hasSize(subscribes);
    assertThat(peer().textsOfType("u")).isEmpty();
  }

  // --- close -------------------------------------------------------------------------------------

  @Test
  void asyncCloseWaitsAtMostCloseTimeoutForStages() throws Exception {
    serveMaster();
    AsyncTradeSmartStream stream = connected();
    AtomicInteger calls = new AtomicInteger();
    AsyncLiveOptionChain chain =
        get(
            stream.optionChain(
                Exchange.NFO,
                "NIFTY",
                options()
                    .strike(25000)
                    .count(1)
                    .onUpdateAsync(
                        (c, row) -> {
                          calls.incrementAndGet();
                          CompletableFuture<Void> never = new CompletableFuture<>();
                          stages.add(never);
                          return never;
                        })
                    .build()));
    await(() -> calls.get() > 0, "a running stage");

    long started = System.nanoTime();
    CompletableFuture<Void> closed = chain.close();
    assertThat(chain.isClosed()).isTrue(); // step 1 at once
    get(closed);
    long tookMillis = (System.nanoTime() - started) / 1_000_000;

    assertThat(tookMillis).isBetween(1_900L, 8_000L);
    assertThat(log.messages("WARN"))
        .filteredOn(m -> m.contains("onUpdate callback(s) still running 2.0s after close()"))
        .hasSize(1);
    assertThat(chain.close()).isCompleted(); // idempotent: a copy of the first
    marker(stream);
    assertThat(new HashSet<>(keysOf(peer().textsOfType("u").get(0))))
        .isEqualTo(window(25000, 25050));
  }

  @Test
  void asyncCloseFromInsideOnUpdateDoesNotWaitForItself() throws Exception {
    serveMaster();
    AsyncTradeSmartStream stream = connected();
    AtomicBoolean armed = new AtomicBoolean();
    AtomicInteger calls = new AtomicInteger();
    AtomicLong tookMillis = new AtomicLong(-1);
    AtomicReference<@Nullable Throwable> failure = new AtomicReference<>();
    AsyncLiveOptionChain chain =
        get(
            stream.optionChain(
                Exchange.NFO,
                "NIFTY",
                options()
                    .strike(25000)
                    .count(1)
                    .onUpdate(
                        (c, row) -> {
                          if (!armed.get()) {
                            return; // the acks of the first window
                          }
                          calls.incrementAndGet();
                          long started = System.nanoTime();
                          try {
                            c.close().get(10, TimeUnit.SECONDS); // waits, but not for itself
                          } catch (Exception e) {
                            failure.set(e);
                          }
                          tookMillis.set((System.nanoTime() - started) / 1_000_000);
                          record("closed");
                        })
                    .build()));
    await(() -> filled(chain), "the acks");
    TestStreams.flushChainCallbacks(stream); // the acks' updates have run
    armed.set(true);

    peer().send(tick("tf", key(25050, "PE"), "55.00"));
    await(() -> saw("closed"), "the close inside onUpdate");

    assertThat(failure.get()).isNull();
    assertThat(tookMillis.get()).isBetween(0L, 1_900L);
    assertThat(log.messages("WARN")).noneMatch(m -> m.contains("still running"));
    server.await(() -> peer().textsOfType("u").size() == 1, WAIT, "the u");
    assertThat(new HashSet<>(keysOf(peer().textsOfType("u").get(0))))
        .isEqualTo(window(25000, 25050));
    peer().send(tick("tf", key(25000, "CE"), "300.00"));
    marker(stream);
    TestStreams.flushChainCallbacks(stream);
    assertThat(calls).hasValue(1);
  }

  @Test
  void streamCloseFromInsideOnUpdateDoesNotWaitForItself() throws Exception {
    serveMaster();
    AsyncTradeSmartStream stream = connected();
    AtomicBoolean armed = new AtomicBoolean();
    AtomicLong tookMillis = new AtomicLong(-1);
    AsyncLiveOptionChain chain =
        get(
            stream.optionChain(
                Exchange.NFO,
                "NIFTY",
                options()
                    .strike(25000)
                    .count(1)
                    .onUpdate(
                        (c, row) -> {
                          if (armed.compareAndSet(true, false)) {
                            long started = System.nanoTime();
                            stream.close().join();
                            tookMillis.set((System.nanoTime() - started) / 1_000_000);
                          }
                        })
                    .build()));
    await(() -> filled(chain), "the acks");
    TestStreams.flushChainCallbacks(stream);
    armed.set(true);

    peer().send(tick("tf", key(25000, "CE"), "1.00"));
    await(() -> tookMillis.get() >= 0, "the stream close inside onUpdate");

    // No wall-clock bound: the time includes the WebSocket closing handshake. Waiting for itself
    // would have logged the "still running" WARNING after CLOSE_TIMEOUT (checked below).
    assertThat(chain.isClosed()).isTrue();
    assertThat(log.messages("WARN")).noneMatch(m -> m.contains("still running"));
    peer().awaitEnded();
    assertThat(peer().textsOfType("u")).isEmpty();
  }

  @Test
  void streamCloseClosesChainsWithoutU() throws Exception {
    serveMaster();
    AsyncTradeSmartStream stream = connected();
    AsyncLiveOptionChain chain =
        get(
            stream.optionChain(
                Exchange.NFO,
                "NIFTY",
                options().strike(25000).count(1).underlying(UNDERLYING).build()));
    await(() -> filled(chain), "the acks");

    get(stream.close());

    assertThat(chain.isClosed()).isTrue();
    peer().awaitEnded();
    assertThat(peer().textsOfType("u")).isEmpty();
    assertThat(chain.rows()).hasSize(4).allMatch(r -> r.lastPrice() != null);
    get(chain.close()); // nothing left to release
    assertThatThrownBy(() -> get(chain.recenter(25100)))
        .cause()
        .isInstanceOf(TradeSmartException.class)
        .hasMessage("live option chain is closed");
  }

  @Test
  void streamCloseWhileTheFactoryWaitsForItsFirstWindowFailsTheFactory() throws Exception {
    serveMaster();
    prices.put(UNDERLYING, "25000.00");
    AsyncTradeSmartStream stream = connected();
    get(stream.subscribeTouchline(UNDERLYING));
    await(() -> stream.snapshot(UNDERLYING) != null, "the underlying's ack");
    CountDownLatch blocker = new CountDownLatch(1);
    try {
      TestStreams.blockChainMoves(stream, blocker); // the first window waits in the queue
      CompletableFuture<AsyncLiveOptionChain> factory =
          stream.optionChain(
              Exchange.NFO, "NIFTY", options().underlying(UNDERLYING).count(3).build());
      await(() -> TestStreams.queuedChainMoves(stream) == 1, "the queued first window");

      CompletableFuture<Void> closed = stream.close(); // drops the queued move without running it

      assertThatThrownBy(() -> get(factory))
          .isInstanceOf(ExecutionException.class)
          .cause()
          .isInstanceOf(TradeSmartException.class)
          .hasMessage("live option chain is closed");
      get(closed);
    } finally {
      blocker.countDown();
    }
  }

  @Test
  void streamEndingOnItsOwnDropsTheChainsAndFailsAWaitingFactory() throws Exception {
    serveMaster();
    prices.put(UNDERLYING, "25000.00");
    server.onText(answering());
    AsyncTradeSmartStream stream =
        TestStreams.async(
            CLIENT,
            TOKEN,
            AsyncTradeSmartStream.Options.builder()
                .config(config().toBuilder().reconnectMaxAttempts(0).build())
                .build(),
            TestStreams.seams(log.log(), clock, ticks::get, transport));
    streams.add(stream);
    get(stream.connect());
    AsyncLiveOptionChain chain =
        get(stream.optionChain(Exchange.NFO, "NIFTY", options().strike(25000).count(1).build()));
    await(() -> filled(chain), "the acks");
    get(stream.subscribeTouchline(UNDERLYING));
    await(() -> stream.snapshot(UNDERLYING) != null, "the underlying's ack");
    CountDownLatch blocker = new CountDownLatch(1);
    try {
      TestStreams.blockChainMoves(stream, blocker); // the second chain's first window waits
      CompletableFuture<AsyncLiveOptionChain> factory =
          stream.optionChain(
              Exchange.NFO, "NIFTY", options().underlying(UNDERLYING).count(3).build());
      await(() -> TestStreams.queuedChainMoves(stream) == 1, "the queued first window");

      peer().sendClose(1001); // no reconnect allowed: the stream ends without close()
      await(() -> stream.state() == StreamState.CLOSED, "CLOSED");

      assertThatThrownBy(() -> get(factory))
          .isInstanceOf(ExecutionException.class)
          .cause()
          .isInstanceOf(TradeSmartException.class)
          .hasMessage("live option chain is closed");
      await(chain::isClosed, "the chain dropped");
      get(chain.close()); // completes: nothing left to release
      assertThat(peer().textsOfType("u")).isEmpty();
      get(stream.close());
    } finally {
      blocker.countDown();
    }
  }

  @Test
  void strikeNullWithKnownUnderlyingPriceCompletesFilled() throws Exception {
    serveMaster();
    prices.put(UNDERLYING, "24990.00");
    AsyncTradeSmartStream stream = connected();
    get(stream.subscribeTouchline(UNDERLYING));
    await(() -> stream.snapshot(UNDERLYING) != null, "the underlying's ack");

    AsyncLiveOptionChain chain =
        get(
            stream.optionChain(
                Exchange.NFO, "NIFTY", options().underlying(UNDERLYING).count(3).build()));

    assertThat(chain.rows()).hasSize(12);
    assertThat(chain.centre()).isEqualByComparingTo("25000");
  }

  @Test
  void strikeNullTakesCentreFromFirstUnderlyingTickWithCooldown() throws Exception {
    serveMaster();
    noAck.add(UNDERLYING);
    AsyncTradeSmartStream stream = connected();
    AsyncLiveOptionChain chain =
        get(
            stream.optionChain(
                Exchange.NFO,
                "NIFTY",
                options().underlying(UNDERLYING).count(3).autoRecenter(true).build()));
    assertThat(chain.rows()).isEmpty();

    peer().send(tick("tk", UNDERLYING, "25010.00"));
    await(() -> chain.centre() != null, "the first window");
    assertThat(chain.centre()).isEqualByComparingTo("25000");

    ticks.set(3 * SECOND);
    peer().send(tick("tf", UNDERLYING, "25200.00")); // inside the wait
    await(() -> stream.snapshot(UNDERLYING).get("lp").equals("25200.00"), "the tick");
    TestStreams.flushChainMoves(stream);
    assertThat(chain.centre()).isEqualByComparingTo("25000");

    ticks.set(5 * SECOND);
    peer().send(tick("tf", UNDERLYING, "25210.00"));
    await(() -> "25200".equals(plain(chain.centre())), "the automatic recentre");
  }

  // --- before connect, after close ---------------------------------------------------------------

  @Test
  void optionChainBeforeConnectSubscribesOnConnect() throws Exception {
    serveMaster();
    AsyncTradeSmartStream stream = stream();

    AsyncLiveOptionChain chain =
        get(stream.optionChain(Exchange.NFO, "NIFTY", options().strike(25000).count(1).build()));
    assertThat(chain.strikes()).containsExactlyElementsOf(strikes(25000, 25050));
    assertThat(chain.rows()).allMatch(r -> r.lastPrice() == null);

    get(stream.connect());
    server.await(() -> !peer().textsOfType("t").isEmpty(), WAIT, "the replay");
    assertThat(new HashSet<>(keysOf(peer().textsOfType("t").get(0))))
        .isEqualTo(window(25000, 25050));
    await(() -> filled(chain), "the acks");
  }

  @Test
  void optionChainAfterCloseFails() throws Exception {
    serveMaster();
    AsyncTradeSmartStream stream = connected();
    get(stream.close());

    CompletableFuture<AsyncLiveOptionChain> future =
        stream.optionChain(Exchange.NFO, "NIFTY", options().strike(25000).build());

    assertThatThrownBy(() -> get(future))
        .isInstanceOf(ExecutionException.class)
        .cause()
        .isExactlyInstanceOf(TradeSmartException.class)
        .hasMessage("stream is closed; create a new stream");
    assertThat(transport.calls()).isZero();
  }

  /** A stage type check: {@code onUpdateAsync} takes any {@link CompletionStage}. */
  @Test
  void onUpdateAsyncAcceptsANullStage() throws Exception {
    serveMaster();
    AsyncTradeSmartStream stream = connected();
    AtomicInteger calls = new AtomicInteger();
    AsyncLiveOptionChain chain =
        get(
            stream.optionChain(
                Exchange.NFO,
                "NIFTY",
                options()
                    .strike(25000)
                    .count(1)
                    .onUpdateAsync(
                        (c, row) -> {
                          calls.incrementAndGet();
                          return (CompletionStage<?>) null;
                        })
                    .build()));
    await(() -> filled(chain) && calls.get() > 0, "the acks' updates");
    long started = System.nanoTime();
    get(chain.close());
    assertThat((System.nanoTime() - started) / 1_000_000).isLessThan(1_900L);
  }
}
