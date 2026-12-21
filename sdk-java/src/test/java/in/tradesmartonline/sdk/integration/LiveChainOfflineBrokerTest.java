package in.tradesmartonline.sdk.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import in.tradesmartonline.sdk.ClientConfig;
import in.tradesmartonline.sdk.analytics.ChainRow;
import in.tradesmartonline.sdk.enums.Exchange;
import in.tradesmartonline.sdk.errors.SubscriptionLimitException;
import in.tradesmartonline.sdk.models.StreamMessage;
import in.tradesmartonline.sdk.models.TouchlineFeed;
import in.tradesmartonline.sdk.stream.AsyncLiveOptionChain;
import in.tradesmartonline.sdk.stream.AsyncTradeSmartStream;
import in.tradesmartonline.sdk.stream.LiveOptionChain;
import in.tradesmartonline.sdk.stream.StreamListener;
import in.tradesmartonline.sdk.stream.StreamState;
import in.tradesmartonline.sdk.stream.TradeSmartStream;
import in.tradesmartonline.sdk.testing.OfflineBroker;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Live option chains against the offline broker (sdk-behaviour.md §9.4, §9.9, §16): the broker's
 * stream reads the series from the broker's own script master, the chain sends no REST request,
 * chains and the client share keys as holders, and a reconnect or a new strike reaches the chain.
 *
 * <p>A stream from {@code broker.stream} sends a heartbeat every 0.5 s and reconnects after a stall
 * of about a second; a tick pushed during that reconnect is not replayed. So every wait for a tick
 * pushes it again until it arrives ({@link #untilSeen}).
 */
@Timeout(120)
class LiveChainOfflineBrokerTest {

  private static final Duration WAIT = Duration.ofSeconds(20);
  private static final String UNDERLYING = "NSE|26000";
  private static final String SENTINEL = "NSE|22"; // only the client holds it
  private static final LocalDate EXPIRY = LocalDate.now(ZoneId.of("Asia/Kolkata")).plusDays(7);
  private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("ddMMMyy", Locale.ROOT);
  private static final ClientConfig STEADY = ClientConfig.builder().heartbeatInterval(60).build();

  private final List<AutoCloseable> open = new ArrayList<>();

  /** The keys of every {@code tf} the client's handlers received, in order. */
  private final List<String> clientFeeds = new CopyOnWriteArrayList<>();

  @AfterEach
  void closeAll() throws Exception {
    @Nullable Exception failure = null;
    for (int i = open.size() - 1; i >= 0; i--) {
      try {
        open.get(i).close();
      } catch (Exception e) { // close the rest, then report every failure
        if (failure == null) {
          failure = e;
        } else {
          failure.addSuppressed(e);
        }
      }
    }
    if (failure != null) {
      throw failure;
    }
  }

  // --- the broker --------------------------------------------------------------------------------

  private static String token(int strike, String type) {
    return String.valueOf(50000 + (type.equals("CE") ? 0 : 1000) + (strike - 24000) / 50);
  }

  private static String key(int strike, String type) {
    return "NFO|" + token(strike, type);
  }

  private static void addStrike(OfflineBroker broker, int strike) {
    for (String type : List.of("CE", "PE")) {
      broker.addInstrument(
          OfflineBroker.Instrument.builder(
                  "NFO",
                  token(strike, type),
                  ("NIFTY" + EXPIRY.format(DAY) + type.charAt(0) + strike).toUpperCase(Locale.ROOT))
              .lotSize(75)
              .instrument("OPTIDX")
              .expiry(EXPIRY)
              .strike(strike)
              .optionType(type)
              .underlying("NIFTY")
              .build());
    }
  }

  /** NIFTY options 24000..26000 every 50, the index and an equity. */
  private OfflineBroker broker() {
    OfflineBroker broker = new OfflineBroker();
    open.add(broker);
    for (int strike = 24000; strike <= 26000; strike += 50) {
      addStrike(broker, strike);
    }
    broker.addInstrument(
        OfflineBroker.Instrument.builder("NSE", "26000", "Nifty 50").instrument("INDEX").build());
    broker.addInstrument("NSE", "22", "ACC-EQ");
    return broker;
  }

  private StreamListener recording() {
    return new StreamListener() {
      @Override
      public void onTouchline(StreamMessage message) {
        if (message instanceof TouchlineFeed feed) {
          clientFeeds.add(feed.exchange() + "|" + feed.token());
        }
      }
    };
  }

  private TradeSmartStream started(OfflineBroker broker) {
    TradeSmartStream stream = broker.stream(recording());
    open.add(stream);
    stream.start();
    assertThat(stream.state()).isEqualTo(StreamState.CONNECTED);
    return stream;
  }

  private AsyncTradeSmartStream connected(OfflineBroker broker) throws Exception {
    AsyncTradeSmartStream stream =
        broker.asyncStream(AsyncTradeSmartStream.Options.builder().config(STEADY).build());
    open.add(() -> stream.close().get(10, TimeUnit.SECONDS));
    get(stream.connect());
    return stream;
  }

  private static <T> T get(CompletableFuture<T> future) throws Exception {
    return future.get(WAIT.toSeconds(), TimeUnit.SECONDS);
  }

  private static void push(OfflineBroker broker, String key, Map<String, ?> fields) {
    String[] parts = key.split("\\|");
    broker.tick(parts[0], parts[1], fields);
  }

  private static void await(BooleanSupplier condition, String what) {
    long deadline = System.nanoTime() + WAIT.toNanos();
    while (!condition.getAsBoolean()) {
      if (System.nanoTime() > deadline) {
        throw new AssertionError("timed out waiting for " + what);
      }
      pause(10);
    }
  }

  /** Runs {@code push} every 0.5 s until {@code condition} holds (a reconnect can lose a tick). */
  private static void untilSeen(Runnable push, BooleanSupplier condition, String what) {
    long deadline = System.nanoTime() + WAIT.toNanos();
    while (true) {
      push.run();
      long round = System.nanoTime() + 500_000_000L;
      while (System.nanoTime() < round) {
        if (condition.getAsBoolean()) {
          return;
        }
        pause(10);
      }
      if (System.nanoTime() > deadline) {
        throw new AssertionError("timed out waiting for " + what);
      }
    }
  }

  private static void pause(long millis) {
    try {
      Thread.sleep(millis);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new AssertionError(e);
    }
  }

  private static @Nullable ChainRow row(List<ChainRow> rows, int strike, String type) {
    for (ChainRow row : rows) {
      if (row.strike().compareTo(BigDecimal.valueOf(strike)) == 0
          && row.optionType().equals(type)) {
        return row;
      }
    }
    return null;
  }

  private static boolean priced(Supplier<List<ChainRow>> rows, int strike, String type, String lp) {
    ChainRow row = row(rows.get(), strike, type);
    return row != null
        && row.lastPrice() != null
        && row.lastPrice().compareTo(new BigDecimal(lp)) == 0;
  }

  private static boolean acked(List<ChainRow> rows) {
    return acked(rows, Set.of());
  }

  /**
   * Every row but those of {@code already} has been fed. A key some holder had before the chain
   * sends no {@code t}, so its row waits for the next tick.
   */
  private static boolean acked(List<ChainRow> rows, Set<String> already) {
    return !rows.isEmpty()
        && rows.stream()
            .allMatch(r -> r.updatedAt() != null || already.contains("NFO|" + r.token()));
  }

  /**
   * The strikes {@code from..to} every 50, as plain text (the script master gives {@code
   * 25000.00}).
   */
  private static List<String> strikes(int from, int to) {
    List<String> out = new ArrayList<>();
    for (int strike = from; strike <= to; strike += 50) {
      out.add(String.valueOf(strike));
    }
    return out;
  }

  private static List<String> plain(List<BigDecimal> strikes) {
    List<String> out = new ArrayList<>();
    for (BigDecimal strike : strikes) {
      out.add(strike.stripTrailingZeros().toPlainString());
    }
    return out;
  }

  private static LiveOptionChain.Options.Builder options() {
    return LiveOptionChain.Options.builder();
  }

  /**
   * Pushes a tick on each of {@code released} and then on the sentinel, round after round, until a
   * round in which the client saw none of the released keys (ticks pushed before the server read
   * the {@code u} still arrive), then checks two more rounds stay clean.
   */
  private void noFeedsBeyondLateTicks(OfflineBroker broker, Set<String> released) {
    int clean = 0;
    for (int round = 0; clean < 3; round++) {
      assertThat(round).as("rounds until the released keys go quiet").isLessThan(100);
      int before = clientFeeds.size();
      long sentinels = clientFeeds.stream().filter(SENTINEL::equals).count();
      String price = String.valueOf(100 + round);
      for (String key : released) {
        push(broker, key, Map.of("lastPrice", price));
      }
      untilSeen(
          () -> push(broker, SENTINEL, Map.of("lastPrice", price)),
          () -> clientFeeds.stream().filter(SENTINEL::equals).count() > sentinels,
          "the sentinel's tick");
      boolean quiet =
          clientFeeds.subList(before, clientFeeds.size()).stream().noneMatch(released::contains);
      if (quiet) {
        clean++;
      } else {
        assertThat(clean).as("a released key fed again after a quiet round").isZero();
      }
    }
  }

  // --- the tests ---------------------------------------------------------------------------------

  @Test
  void brokerStreamChainHasRowsAndNoRestCalls() {
    OfflineBroker broker = broker();
    TradeSmartStream stream = started(broker);

    LiveOptionChain chain =
        stream.optionChain(
            Exchange.NFO, "NIFTY", options().strike(25000).count(2).underlying(UNDERLYING).build());
    assertThat(chain.expiry()).isEqualTo(EXPIRY);
    assertThat(plain(chain.strikes())).isEqualTo(strikes(24950, 25100));
    await(() -> acked(chain.rows()), "the acks");

    untilSeen(
        () ->
            push(
                broker,
                key(25000, "CE"),
                Map.of("lastPrice", "120", "oi", "150000", "bid", "119.5", "ask", "120.5")),
        () -> priced(chain::rows, 25000, "CE", "120"),
        "the tick");
    ChainRow ce = Objects.requireNonNull(row(chain.rows(), 25000, "CE"));
    assertThat(ce.openInterest()).isEqualByComparingTo("150000");
    assertThat(ce.bid()).isEqualByComparingTo("119.5");
    assertThat(ce.ask()).isEqualByComparingTo("120.5");
    assertThat(chain.snapshot().rows()).hasSize(8);

    chain.recenter(25300);
    assertThat(plain(chain.strikes())).isEqualTo(strikes(25250, 25400));
    await(() -> acked(chain.rows()), "the new window's acks");
    chain.close();

    assertThat(broker.requests()).as("REST calls").isEmpty();
  }

  @Test
  void asyncBrokerStreamChainHasRowsAndNoRestCalls() throws Exception {
    OfflineBroker broker = broker();
    AsyncTradeSmartStream stream = connected(broker);

    AsyncLiveOptionChain chain =
        get(
            stream.optionChain(
                Exchange.NFO,
                "NIFTY",
                AsyncLiveOptionChain.Options.builder()
                    .strike(25000)
                    .count(2)
                    .underlying(UNDERLYING)
                    .build()));
    assertThat(plain(chain.strikes())).isEqualTo(strikes(24950, 25100));
    await(() -> acked(chain.rows()), "the acks");

    untilSeen(
        () -> push(broker, key(25050, "PE"), Map.of("lastPrice", "95", "oi", "210000")),
        () -> priced(chain::rows, 25050, "PE", "95"),
        "the tick");
    assertThat(chain.snapshot().rows()).hasSize(8);

    get(chain.recenter(25300));
    assertThat(plain(chain.strikes())).isEqualTo(strikes(25250, 25400));
    await(() -> acked(chain.rows()), "the new window's acks");
    get(chain.close());

    assertThat(broker.requests()).as("REST calls").isEmpty();
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void twoChainsAndClientShareKeys(boolean firstClosesFirst) {
    OfflineBroker broker = broker();
    TradeSmartStream stream = started(broker);
    String shared = key(25050, "CE"); // in both windows and held by the client
    stream.subscribeTouchline(List.of(shared, SENTINEL));

    LiveOptionChain a =
        stream.optionChain(
            Exchange.NFO, "NIFTY", options().strike(25000).count(2).underlying(UNDERLYING).build());
    LiveOptionChain b =
        stream.optionChain(
            Exchange.NFO, "NIFTY", options().strike(25100).count(2).underlying(UNDERLYING).build());
    Set<String> heldBefore = Set.of(shared, key(25050, "PE"), key(25100, "CE"), key(25100, "PE"));
    await(
        () -> acked(a.rows(), Set.of(shared)) && acked(b.rows(), heldBefore), "both chains' acks");

    LiveOptionChain first = firstClosesFirst ? a : b;
    LiveOptionChain second = firstClosesFirst ? b : a;
    first.close();
    // The other chain still gets the keys the two shared.
    untilSeen(
        () -> push(broker, key(25100, "PE"), Map.of("lastPrice", "77")),
        () -> priced(second::rows, 25100, "PE", "77"),
        "the remaining chain's tick");
    second.close();

    // The client keeps its own keys, the one both chains held included.
    long before = clientFeeds.stream().filter(shared::equals).count();
    untilSeen(
        () -> push(broker, shared, Map.of("lastPrice", "55")),
        () -> clientFeeds.stream().filter(shared::equals).count() > before,
        "the client's tick on the shared key");
    noFeedsBeyondLateTicks(
        broker,
        Set.of(key(24950, "CE"), key(25000, "PE"), key(25100, "CE"), key(25200, "PE"), UNDERLYING));
  }

  @Test
  void chainAtSubscriptionLimit() {
    OfflineBroker broker = broker();
    TradeSmartStream stream = started(broker);
    List<String> client = new ArrayList<>();
    for (int i = 0; i < 994; i++) {
      client.add("NFO|" + (90000 + i));
    }
    client.add(SENTINEL); // 995 client keys
    stream.subscribeTouchline(client);

    assertThatThrownBy(
            () ->
                stream.optionChain(
                    Exchange.NFO, "NIFTY", options().strike(25000).count(2).build())) // 8 keys
        .isInstanceOf(SubscriptionLimitException.class);

    // The client is unaffected and a chain that fits (4 keys, 999 in all) opens.
    long before = clientFeeds.stream().filter(SENTINEL::equals).count();
    untilSeen(
        () -> push(broker, SENTINEL, Map.of("lastPrice", "101")),
        () -> clientFeeds.stream().filter(SENTINEL::equals).count() > before,
        "the client's tick");
    LiveOptionChain chain =
        stream.optionChain(Exchange.NFO, "NIFTY", options().strike(25000).count(1).build());
    await(() -> acked(chain.rows()), "the fitting chain's acks");
    chain.close();
    assertThat(broker.requests()).isEmpty();
  }

  @Test
  void reconnectAfterDropStreamKeepsTheChain() throws Exception {
    OfflineBroker broker = broker();
    AsyncTradeSmartStream stream = connected(broker);
    AsyncLiveOptionChain chain =
        get(
            stream.optionChain(
                Exchange.NFO,
                "NIFTY",
                AsyncLiveOptionChain.Options.builder().strike(25000).count(1).build()));
    await(() -> acked(chain.rows()), "the acks");
    int reconnects = stream.reconnectCount();

    broker.setQuote("NFO", token(25050, "CE"), Map.of("lastPrice", "321")); // no tick: the re-ack
    broker.dropStream();

    await(() -> stream.reconnectCount() > reconnects, "the reconnect");
    await(() -> priced(chain::rows, 25050, "CE", "321"), "the re-ack's price");
    assertThat(chain.isClosed()).isFalse();
    assertThat(plain(chain.strikes())).isEqualTo(strikes(25000, 25050));
    untilSeen(
        () -> push(broker, key(25000, "PE"), Map.of("lastPrice", "88")),
        () -> priced(chain::rows, 25000, "PE", "88"),
        "a tick after the reconnect");
    get(chain.close());
  }

  /** SENSEX options 83900..84100 as BFO files them: the {@code Symbol} is {@code BSXOPT}. */
  private OfflineBroker sensexBroker() {
    OfflineBroker broker = new OfflineBroker();
    open.add(broker);
    DateTimeFormatter month = DateTimeFormatter.ofPattern("yyMMM", Locale.ROOT);
    int token = 70000;
    for (int strike = 83900; strike <= 84100; strike += 100) {
      for (String type : List.of("CE", "PE")) {
        broker.addInstrument(
            OfflineBroker.Instrument.builder(
                    "BFO",
                    String.valueOf(token++),
                    ("SENSEX" + EXPIRY.format(month) + strike + type).toUpperCase(Locale.ROOT))
                .lotSize(20)
                .instrument("OPTIDX")
                .expiry(EXPIRY)
                .strike(strike)
                .optionType(type)
                .underlying("BSXOPT")
                .build());
      }
    }
    return broker;
  }

  @Test
  void bfoChainOpensByItsCommonNameAndRecentres() {
    TradeSmartStream stream = started(sensexBroker());
    LiveOptionChain chain =
        stream.optionChain(Exchange.BFO, " sensex ", options().strike(84000).count(1).build());
    assertThat(chain.symbol()).isEqualTo("sensex");
    assertThat(plain(chain.strikes())).isEqualTo(List.of("84000", "84100"));

    chain.recenter(83900);

    assertThat(chain.rows())
        .extracting(ChainRow::token)
        .containsExactly("70000", "70001", "70002", "70003");
    assertThat(chain.snapshot().tradingsymbol()).isEqualTo("sensex");
    chain.close();
  }

  @Test
  void asyncBfoChainOpensByItsCommonNameAndRecentres() throws Exception {
    AsyncTradeSmartStream stream = connected(sensexBroker());
    AsyncLiveOptionChain chain =
        get(
            stream.optionChain(
                Exchange.BFO,
                " sensex ",
                AsyncLiveOptionChain.Options.builder().strike(84000).count(1).build()));
    assertThat(chain.symbol()).isEqualTo("sensex");

    get(chain.recenter(83900));

    assertThat(chain.rows())
        .extracting(ChainRow::token)
        .containsExactly("70000", "70001", "70002", "70003");
    get(chain.close());
  }

  @Test
  void addInstrumentThenRecenterSeesTheNewStrike() {
    OfflineBroker broker = broker();
    TradeSmartStream stream = started(broker);
    LiveOptionChain chain =
        stream.optionChain(Exchange.NFO, "NIFTY", options().strike(25950).count(2).build());
    assertThat(plain(chain.strikes())).isEqualTo(strikes(25900, 26000)); // 26000 is the last listed

    addStrike(broker, 26050);
    chain.recenter(26050);

    assertThat(chain.centre()).isEqualByComparingTo("26050");
    assertThat(plain(chain.strikes())).isEqualTo(strikes(26000, 26050));
    await(() -> acked(chain.rows()), "the new strike's acks");
    assertThat(row(chain.rows(), 26050, "CE")).isNotNull();
    chain.close();
  }
}
