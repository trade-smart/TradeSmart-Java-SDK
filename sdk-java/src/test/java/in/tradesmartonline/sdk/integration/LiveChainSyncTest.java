package in.tradesmartonline.sdk.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import in.tradesmartonline.sdk.ClientConfig;
import in.tradesmartonline.sdk.analytics.ChainRow;
import in.tradesmartonline.sdk.analytics.OptionChainSnapshot;
import in.tradesmartonline.sdk.enums.Exchange;
import in.tradesmartonline.sdk.errors.SubscriptionLimitException;
import in.tradesmartonline.sdk.errors.TradeSmartException;
import in.tradesmartonline.sdk.impl.json.JsonReader;
import in.tradesmartonline.sdk.impl.log.CapturedLog;
import in.tradesmartonline.sdk.impl.transport.PreparedRequest;
import in.tradesmartonline.sdk.models.StreamMessage;
import in.tradesmartonline.sdk.models.TouchlineAck;
import in.tradesmartonline.sdk.models.TouchlineFeed;
import in.tradesmartonline.sdk.stream.LiveOptionChain;
import in.tradesmartonline.sdk.stream.StreamListener;
import in.tradesmartonline.sdk.stream.StreamState;
import in.tradesmartonline.sdk.stream.TestStreams;
import in.tradesmartonline.sdk.stream.TradeSmartStream;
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
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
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
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * The live option chain on the blocking stream (sdk-behaviour.md §9.9): contracts from the script
 * master (the only HTTP traffic), the window, rows and snapshot from ticks, recentres (explicit and
 * automatic, with the 2-strike distance and the 5 s wait on an injected ticker), {@code onUpdate}
 * on the callback thread, the bounded backlog of chain-only ticks, close and stop.
 */
@Timeout(60)
class LiveChainSyncTest {

  private static final String CLIENT = "TEST1";
  private static final String TOKEN = "tok-SECRET-0123456789";
  private static final Duration WAIT = Duration.ofSeconds(20);
  private static final long SECOND = 1_000_000_000L;

  /** 2026-11-18 14:45 IST. */
  private static final Instant START = Instant.parse("2026-11-18T09:15:00Z");

  private static final ZoneOffset IST = ZoneOffset.ofHoursMinutes(5, 30);
  private static final LocalDate E1 = LocalDate.of(2026, 11, 24);
  private static final LocalDate E2 = LocalDate.of(2026, 12, 1);
  private static final String UNDERLYING = "NSE|26000";
  private static final String BARRIER = "NSE|1";

  @TempDir Path dir;

  private final TestWebSocketServer server = TestWebSocketServer.start();
  private final CapturedLog log = CapturedLog.create("tradesmart.stream");
  private final MutableClock clock = new MutableClock(START);
  private final AtomicLong ticks = new AtomicLong();
  private final InMemoryTransport transport = new InMemoryTransport();
  private final List<TradeSmartStream> streams = new ArrayList<>();

  /** Keys the server does not acknowledge. */
  private final Set<String> noAck = ConcurrentHashMap.newKeySet();

  /** Whether the server acknowledges option keys at all. */
  private volatile boolean ackOptions = true;

  /** The {@code lp} of each key's acknowledgement (default {@code 100.00}). */
  private final Map<String, String> prices = new ConcurrentHashMap<>();

  private final List<Seen> seen = new CopyOnWriteArrayList<>();
  private final List<Throwable> errors = new CopyOnWriteArrayList<>();
  private final AtomicInteger barriers = new AtomicInteger();
  private volatile @Nullable CountDownLatch connectGate;

  /** The stream's backlog limit, or 0 for the default. */
  private volatile int backlogLimit;

  /** One callback, and the thread it ran on. */
  private record Seen(String what, String thread) {}

  @AfterEach
  void tearDown() {
    CountDownLatch gate = connectGate;
    if (gate != null) {
      gate.countDown();
    }
    for (TradeSmartStream stream : streams) {
      stream.stop(Duration.ofSeconds(5));
    }
    server.close();
    assertThat(server.protocolErrors()).as("unmasked client frames").isZero();
    assertThat(String.join("\n", log.messages("ERROR"))).doesNotContain(TOKEN);
  }

  // --- the script master -------------------------------------------------------------------------

  private static String token(LocalDate expiry, int strike, String type) {
    int index = (strike - 24000) / 50;
    int base = expiry.equals(E1) ? 50000 : 52000;
    return String.valueOf(base + (type.equals("CE") ? 0 : 1000) + index);
  }

  /** The stream key of a contract of the nearest expiry. */
  private static String key(int strike, String type) {
    return "NFO|" + token(E1, strike, type);
  }

  private static String symbolOf(LocalDate expiry, int strike, String type) {
    return "NIFTY" + (expiry.equals(E1) ? "24NOV" : "01DEC") + strike + type;
  }

  /** NIFTY options from 24000 to {@code top} (step 50) of E2, and of E1 when {@code withE1}. */
  private static String master(int top, boolean withE1) {
    StringBuilder text =
        new StringBuilder(
            "Exchange,Token,LotSize,Symbol,TradingSymbol,Expiry,Instrument,OptionType,"
                + "StrikePrice,TickSize,\n");
    for (LocalDate expiry : withE1 ? List.of(E1, E2) : List.of(E2)) {
      String date = expiry.equals(E1) ? "24-NOV-2026" : "01-DEC-2026";
      for (int strike = 24000; strike <= top; strike += 50) {
        for (String type : List.of("CE", "PE")) {
          text.append("NFO,")
              .append(token(expiry, strike, type))
              .append(",65,NIFTY,")
              .append(symbolOf(expiry, strike, type))
              .append(',')
              .append(date)
              .append(",OPTIDX,")
              .append(type)
              .append(',')
              .append(strike)
              .append(",0.05,\n");
        }
      }
    }
    text.append("NFO,35010,65,NIFTY,NIFTY26NOVFUT,24-NOV-2026,FUTIDX,XX,-1,0.10,\n");
    return text.toString();
  }

  /** The script master as the server sends it, last modified {@code day} November 2026. */
  private static InMemoryTransport.Reply zip(String text, int day) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    try (ZipOutputStream zip = new ZipOutputStream(out)) {
      zip.putNextEntry(new ZipEntry("NFO_symbols.txt"));
      zip.write(text.getBytes(StandardCharsets.UTF_8));
      zip.closeEntry();
    } catch (IOException e) {
      throw new AssertionError(e);
    }
    String modified = String.format("%s, %02d Nov 2026 01:30:00 GMT", weekday(day), day);
    return InMemoryTransport.binary(
        200, out.toByteArray(), Map.of("Last-Modified", List.of(modified)));
  }

  private static String weekday(int day) {
    String name = LocalDate.of(2026, 11, day).getDayOfWeek().name();
    return name.charAt(0) + name.substring(1, 3).toLowerCase(java.util.Locale.ROOT);
  }

  private void serveMaster() {
    transport.reply(zip(master(26000, true), 15));
  }

  // --- the stream --------------------------------------------------------------------------------

  private ClientConfig config() {
    ClientConfig.Builder builder =
        ClientConfig.builder()
            .wsUrl(server.url())
            .wsAuthTimeout(15.0)
            .heartbeatInterval(30.0)
            .reconnectBackoffBase(0.01)
            .reconnectBackoffCap(0.02)
            .instrumentsDir(dir.toString())
            .scriptMasterRecheckMinutes(1);
    if (backlogLimit > 0) {
      builder.streamBacklogLimit(backlogLimit);
    }
    return builder.build();
  }

  /**
   * Connect and heartbeat answers, a {@code tk} per acknowledged key of a {@code t}, a {@code uk}.
   */
  private BiConsumer<Peer, String> answering() {
    BiConsumer<Peer, String> acks = TestWebSocketServer.autoAck();
    return (peer, text) -> {
      acks.accept(peer, text);
      String type = TestWebSocketServer.typeOf(text);
      if ("t".equals(type)) {
        for (String key : keysOf(text)) {
          boolean option = key.startsWith("NFO|");
          if (noAck.contains(key) || key.startsWith("BSE|") || (option && !ackOptions)) {
            continue;
          }
          peer.send(tick("tk", key, prices.getOrDefault(key, "100.00")));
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
        + "\",\"bp1\":\"99.50\",\"sp1\":\"100.50\",\"oi\":\"1000\",\"poi\":\"900\",\"v\":\"10\"}";
  }

  private void record(String what) {
    seen.add(new Seen(what, Thread.currentThread().getName()));
  }

  private static String plain(@Nullable BigDecimal value) {
    return value == null ? "null" : value.toPlainString();
  }

  /** Records touchline callbacks ({@code touchline:KEY:LP}) and errors. */
  private final class Recorder implements StreamListener {
    @Override
    public void onTouchline(StreamMessage message) {
      if (message instanceof TouchlineAck ack) {
        record("touchline:" + ack.exchange() + "|" + ack.token() + ":" + plain(ack.lastPrice()));
      } else if (message instanceof TouchlineFeed feed) {
        record("touchline:" + feed.exchange() + "|" + feed.token() + ":" + plain(feed.lastPrice()));
      }
    }

    @Override
    public void onConnect() {
      CountDownLatch gate = connectGate;
      if (gate != null) {
        try {
          gate.await(WAIT.toSeconds(), TimeUnit.SECONDS);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
        }
      }
    }

    @Override
    public void onError(Throwable error) {
      errors.add(error);
    }
  }

  /** Records {@code update:KEY:LP}. */
  private BiConsumer<LiveOptionChain, ChainRow> updates() {
    return (chain, row) -> record("update:NFO|" + row.token() + ":" + plain(row.lastPrice()));
  }

  private TradeSmartStream stream() {
    server.onText(answering());
    TradeSmartStream stream =
        TestStreams.sync(
            CLIENT,
            TOKEN,
            config(),
            new Recorder(),
            TestStreams.seams(log.log(), clock, ticks::get, transport));
    streams.add(stream);
    return stream;
  }

  private TradeSmartStream started() {
    TradeSmartStream stream = stream();
    stream.start();
    assertThat(stream.state()).isEqualTo(StreamState.CONNECTED);
    return stream;
  }

  private static LiveOptionChain.Options.Builder options() {
    return LiveOptionChain.Options.builder();
  }

  private Peer peer() {
    return server.peer(0, WAIT);
  }

  private void await(BooleanSupplier condition, String what) {
    Poll.untilUninterruptibly(
        condition,
        WAIT,
        () -> "timed out waiting for " + what + "; seen " + seen + ", log " + log.lines());
  }

  private boolean saw(String what) {
    return seen.stream().anyMatch(s -> s.what().equals(what));
  }

  /** The option keys of every {@code t} the server got (frames with an NFO key). */
  private List<Set<String>> optionSubscribes(Peer peer) {
    List<Set<String>> out = new ArrayList<>();
    for (String text : peer.textsOfType("t")) {
      Set<String> keys = new HashSet<>(keysOf(text));
      if (keys.stream().anyMatch(k -> k.startsWith("NFO|"))) {
        out.add(keys);
      }
    }
    return out;
  }

  private static Set<String> window(int from, int to) {
    Set<String> out = new HashSet<>();
    for (int strike = from; strike <= to; strike += 50) {
      out.add(key(strike, "CE"));
      out.add(key(strike, "PE"));
    }
    return out;
  }

  /** The client holds {@link #BARRIER} (for {@link #barrier}). */
  private void holdBarrier(TradeSmartStream stream) {
    stream.subscribeTouchline(BARRIER);
    await(() -> saw("touchline:" + BARRIER + ":100.00"), "the barrier ack");
  }

  /** Every frame the server sent before this one has been read and its callbacks have run. */
  private void barrier() {
    String lp = barriers.incrementAndGet() + ".00";
    peer().send(tick("tf", BARRIER, lp));
    await(() -> saw("touchline:" + BARRIER + ":" + lp), "barrier " + lp);
  }

  /** Every frame read so far was fed and every chain move it queued has ended. */
  private void settle(TradeSmartStream stream) throws Exception {
    barrier();
    TestStreams.flushChainMoves(stream);
    barrier();
  }

  private static BigDecimal bd(String text) {
    return new BigDecimal(text);
  }

  private static List<BigDecimal> strikes(int from, int to) {
    List<BigDecimal> out = new ArrayList<>();
    for (int strike = from; strike <= to; strike += 50) {
      out.add(BigDecimal.valueOf(strike));
    }
    return out;
  }

  private void onlyScriptMasterRequests(int count) {
    assertThat(transport.requests()).hasSize(count);
    for (PreparedRequest request : transport.requests()) {
      assertThat(request.body()).as("a GET").isNull();
      assertThat(request.uri().getPath()).endsWith("/NFO_symbols.txt.zip");
    }
  }

  // --- building ----------------------------------------------------------------------------------

  @Test
  void chainBuildsFromScriptMasterWithNoRestCall() throws Exception {
    serveMaster();
    TradeSmartStream stream = started();
    LiveOptionChain chain =
        stream.optionChain(Exchange.NFO, " NIFTY ", options().strike(25000).count(2).build());
    await(() -> chain.rows().stream().allMatch(r -> r.lastPrice() != null), "the acks");
    assertThat(chain.exchange()).isEqualTo("NFO");
    assertThat(chain.symbol()).isEqualTo("NIFTY");
    assertThat(chain.expiry()).isEqualTo(E1);
    assertThat(chain.centre()).isEqualByComparingTo("25000");

    peer().send(tick("tf", key(25000, "CE"), "101.00"));
    chain.recenter(25100);
    assertThat(chain.centre()).isEqualByComparingTo("25100");
    chain.close();

    onlyScriptMasterRequests(1);
  }

  @Test
  void windowSizeIsFourTimesCount() {
    serveMaster();
    TradeSmartStream stream = started();
    LiveOptionChain chain =
        stream.optionChain(Exchange.NFO, "NIFTY", options().strike("25000").count(3).build());

    assertThat(chain.strikes()).containsExactlyElementsOf(strikes(24900, 25150));
    assertThat(chain.rows()).hasSize(12);
    server.await(() -> peer().textsOfType("t").size() == 1, WAIT, "the chain's t");
    assertThat(new HashSet<>(keysOf(peer().textsOfType("t").get(0))))
        .isEqualTo(window(24900, 25150));
    assertThat(chain.rows())
        .extracting(r -> r.strike().toPlainString() + r.optionType())
        .startsWith("24900CE", "24900PE", "24950CE");
  }

  @Test
  void rowsFollowTicksAndSnapshotHasMissing() {
    serveMaster();
    ackOptions = false;
    TradeSmartStream stream = started();
    LiveOptionChain chain =
        stream.optionChain(Exchange.NFO, "NIFTY", options().strike(25000).count(1).build());
    assertThat(chain.snapshot().missing()).hasSize(4);

    clock.advance(Duration.ofSeconds(7));
    peer().send(tick("tf", key(25000, "CE"), "101.25"));
    peer()
        .send(
            "{\"t\":\"tf\",\"e\":\"NFO\",\"tk\":\""
                + token(E1, 25000, "PE")
                + "\",\"lp\":\"88.00\",\"oi\":\"1500\"}");
    await(() -> chain.rows().stream().filter(r -> r.lastPrice() != null).count() == 2, "two ticks");

    ChainRow ce = chain.rows().get(0);
    assertThat(ce.optionType()).isEqualTo("CE");
    assertThat(ce.tradingsymbol()).isEqualTo(symbolOf(E1, 25000, "CE"));
    assertThat(ce.lastPrice()).isEqualByComparingTo("101.25");
    assertThat(ce.bid()).isEqualByComparingTo("99.50");
    assertThat(ce.ask()).isEqualByComparingTo("100.50");
    assertThat(ce.openInterest()).isEqualByComparingTo("1000");
    assertThat(ce.previousOpenInterest()).isEqualByComparingTo("900");
    assertThat(ce.volume()).isEqualByComparingTo("10");
    assertThat(ce.updatedAt()).isEqualTo(START.plusSeconds(7).atOffset(IST));
    assertThat(chain.rows().get(2).updatedAt()).isNull();

    OptionChainSnapshot snapshot = chain.snapshot();
    assertThat(snapshot.exchange()).isEqualTo("NFO");
    assertThat(snapshot.tradingsymbol()).isEqualTo("NIFTY");
    assertThat(snapshot.fetchedAt()).isEqualTo(START.plusSeconds(7).atOffset(IST));
    assertThat(snapshot.rows()).hasSize(2);
    assertThat(snapshot.missing())
        .containsExactly(symbolOf(E1, 25050, "CE"), symbolOf(E1, 25050, "PE"));
    assertThat(snapshot.pcr()).isEqualByComparingTo("1.5");
  }

  @Test
  void recenterSubscribesBeforeReleasingAndKeepsValues() {
    serveMaster();
    TradeSmartStream stream = started();
    LiveOptionChain chain =
        stream.optionChain(Exchange.NFO, "NIFTY", options().strike(25000).count(3).build());
    await(() -> chain.rows().stream().allMatch(r -> r.lastPrice() != null), "the acks");
    peer().send(tick("tf", key(25100, "CE"), "77.00"));
    await(
        () ->
            chain.rows().stream()
                .anyMatch(r -> "77.00".equals(plain(r.lastPrice())) && r.updatedAt() != null),
        "the tick");

    chain.recenter(bd("25210"));

    assertThat(chain.centre()).isEqualByComparingTo("25200");
    assertThat(chain.strikes()).containsExactlyElementsOf(strikes(25100, 25350));
    server.await(() -> peer().textsOfType("u").size() == 1, WAIT, "the u");
    List<String> frames = new ArrayList<>();
    for (String text : peer().texts()) {
      String type = TestWebSocketServer.typeOf(text);
      if ("t".equals(type) || "u".equals(type)) {
        frames.add(text);
      }
    }
    assertThat(frames).hasSize(3);
    assertThat(TestWebSocketServer.typeOf(frames.get(1))).isEqualTo("t");
    assertThat(new HashSet<>(keysOf(frames.get(1)))).isEqualTo(window(25200, 25350));
    assertThat(TestWebSocketServer.typeOf(frames.get(2))).isEqualTo("u");
    assertThat(new HashSet<>(keysOf(frames.get(2)))).isEqualTo(window(24900, 25050));
    ChainRow kept = chain.rows().get(0);
    assertThat(kept.strike()).isEqualByComparingTo("25100");
    assertThat(kept.lastPrice()).isEqualByComparingTo("77.00");
    assertThat(kept.updatedAt()).isNotNull();
  }

  // --- automatic recentre ------------------------------------------------------------------------

  private LiveOptionChain autoChain(TradeSmartStream stream) {
    prices.put(UNDERLYING, "25000.00");
    LiveOptionChain chain =
        stream.optionChain(
            Exchange.NFO,
            "NIFTY",
            options().strike(25000).count(3).underlying(UNDERLYING).autoRecenter(true).build());
    await(
        () ->
            stream.snapshot(UNDERLYING) != null
                && chain.rows().stream().allMatch(r -> r.lastPrice() != null),
        "the acks");
    return chain;
  }

  @Test
  void autoRecenterHysteresisAndCooldown() throws Exception {
    serveMaster();
    TradeSmartStream stream = started();
    holdBarrier(stream);
    LiveOptionChain chain = autoChain(stream);
    settle(stream);

    peer().send(tick("tf", UNDERLYING, "25060.00")); // 1 listed strike away
    settle(stream);
    assertThat(chain.centre()).isEqualByComparingTo("25000");

    peer().send(tick("tf", UNDERLYING, "25100.00")); // 2 away: moves, the wait starts
    settle(stream);
    assertThat(chain.centre()).isEqualByComparingTo("25100");

    ticks.set(3 * SECOND);
    peer().send(tick("tf", UNDERLYING, "25200.00")); // 2 away again, inside the wait
    settle(stream);
    assertThat(chain.centre()).isEqualByComparingTo("25100");

    ticks.set(5 * SECOND);
    peer().send(tick("tf", UNDERLYING, "25200.00"));
    settle(stream);
    assertThat(chain.centre()).isEqualByComparingTo("25200");
    // The move's t is queued when the centre changes, but reaches the server later: under load
    // it once had not arrived yet. A marker sent after it, once received, means it has.
    stream.subscribeDepth("NSE|7");
    server.await(() -> !peer().textsOfType("d").isEmpty(), WAIT, "the marker");
    assertThat(optionSubscribes(peer())).hasSize(3);
  }

  @Test
  void refusedAutoRecenterStartsCooldown() throws Exception {
    serveMaster();
    TradeSmartStream stream = started();
    holdBarrier(stream);
    LiveOptionChain chain = autoChain(stream); // 12 options + the underlying
    List<String> filler = new ArrayList<>();
    for (int i = 1; i <= 1000 - 13 - 1 - 2; i++) {
      filler.add("BSE|" + i);
    }
    stream.subscribeTouchline(filler); // 998 keys: a 2-strike move needs 4 more
    settle(stream);

    peer().send(tick("tf", UNDERLYING, "25100.00"));
    settle(stream);
    assertThat(errors).hasSize(1);
    assertThat(errors.get(0)).isInstanceOf(SubscriptionLimitException.class);
    assertThat(log.messages("WARN")).anyMatch(m -> m.contains("window not moved"));
    assertThat(chain.centre()).isEqualByComparingTo("25000");
    assertThat(chain.strikes()).containsExactlyElementsOf(strikes(24900, 25150));

    ticks.set(SECOND);
    peer().send(tick("tf", UNDERLYING, "25100.00")); // inside the wait: no retry
    settle(stream);
    assertThat(errors).hasSize(1);

    stream.unsubscribeTouchline(filler.subList(0, 10));
    ticks.set(5 * SECOND);
    peer().send(tick("tf", UNDERLYING, "25100.00"));
    settle(stream);
    assertThat(errors).hasSize(1);
    assertThat(chain.centre()).isEqualByComparingTo("25100");
  }

  @Test
  void strikeNullTakesCentreFromFirstUnderlyingTick() throws Exception {
    serveMaster();
    noAck.add(UNDERLYING);
    TradeSmartStream stream = started();
    LiveOptionChain chain =
        stream.optionChain(
            Exchange.NFO, "NIFTY", options().underlying(UNDERLYING).count(3).build());

    assertThat(chain.rows()).isEmpty();
    assertThat(chain.strikes()).isEmpty();
    assertThat(chain.centre()).isNull();
    server.await(() -> peer().textsOfType("t").size() == 1, WAIT, "the underlying's t");
    assertThat(keysOf(peer().textsOfType("t").get(0))).containsExactly(UNDERLYING);
    assertThat(optionSubscribes(peer())).isEmpty();

    peer().send(tick("tk", UNDERLYING, "25010.00"));
    await(() -> !chain.rows().isEmpty(), "the first window");
    assertThat(chain.centre()).isEqualByComparingTo("25000");
    // The window commits after its t is sent, but the server may not have read it yet.
    server.await(() -> !optionSubscribes(peer()).isEmpty(), WAIT, "the window's t");
    assertThat(optionSubscribes(peer())).containsExactly(window(24900, 25150));
  }

  @Test
  void strikeNullWithKnownUnderlyingPriceReturnsFilled() {
    serveMaster();
    prices.put(UNDERLYING, "24990.00");
    TradeSmartStream stream = started();
    stream.subscribeTouchline(UNDERLYING);
    await(() -> stream.snapshot(UNDERLYING) != null, "the underlying's ack");

    LiveOptionChain chain =
        stream.optionChain(
            Exchange.NFO, "NIFTY", options().underlying(UNDERLYING).count(3).build());

    assertThat(chain.rows()).hasSize(12);
    assertThat(chain.centre()).isEqualByComparingTo("25000");
  }

  @Test
  void stopWhileTheFactoryWaitsForItsFirstWindowFailsTheFactory() throws Exception {
    serveMaster();
    TradeSmartStream stream = started();
    stream.subscribeTouchline(UNDERLYING);
    await(() -> stream.snapshot(UNDERLYING) != null, "the underlying's ack");
    CountDownLatch blocker = new CountDownLatch(1);
    try {
      TestStreams.blockChainMoves(stream, blocker); // the first window waits in the queue
      CompletableFuture<LiveOptionChain> factory =
          CompletableFuture.supplyAsync(
              () ->
                  stream.optionChain(
                      Exchange.NFO, "NIFTY", options().underlying(UNDERLYING).count(3).build()));
      await(() -> TestStreams.queuedChainMoves(stream) == 1, "the queued first window");

      stream.stop(); // drops the queued move without running it

      assertThatThrownBy(() -> factory.get(WAIT.toSeconds(), TimeUnit.SECONDS))
          .isInstanceOf(ExecutionException.class)
          .cause()
          .isInstanceOf(TradeSmartException.class)
          .hasMessage("live option chain is closed");
    } finally {
      blocker.countDown();
    }
  }

  // --- refusals ----------------------------------------------------------------------------------

  @Test
  void invalidArgumentsRefusedBeforeDownload() {
    TradeSmartStream stream = started();
    List<LiveOptionChain.Options> bad =
        List.of(
            options().strike(25000).count(0).build(),
            options().strike(25000).count(51).build(),
            options().strike(25000).autoRecenter(true).build(),
            options().build(),
            options().underlying("NSE").build(),
            options().strike("abc").build());
    for (LiveOptionChain.Options o : bad) {
      assertThatThrownBy(() -> stream.optionChain(Exchange.NFO, "NIFTY", o))
          .as(o.toString())
          .isInstanceOf(IllegalArgumentException.class);
    }
    assertThatThrownBy(
            () -> stream.optionChain(Exchange.NSE, "NIFTY", options().strike(25000).build()))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("NSE");
    assertThatThrownBy(
            () -> stream.optionChain(Exchange.NFO, "  ", options().strike(25000).build()))
        .isInstanceOf(IllegalArgumentException.class);
    assertThat(transport.calls()).isZero();
  }

  @Test
  void noMatchingSeriesRefusedBeforeSubscribing() {
    serveMaster();
    TradeSmartStream stream = started();
    assertThatThrownBy(
            () -> stream.optionChain(Exchange.NFO, "SENSEX", options().strike(25000).build()))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("SENSEX")
        .hasMessageContaining("NFO");
    stream.subscribeDepth("NSE|7"); // a marker: every frame queued before it has been sent
    server.await(() -> !peer().textsOfType("d").isEmpty(), WAIT, "the marker");
    assertThat(peer().textsOfType("t")).isEmpty();
  }

  @Test
  void scriptMasterFailureSubscribesNothing() {
    transport.reply(InMemoryTransport.status(404, "not found"));
    TradeSmartStream stream = started();
    assertThatThrownBy(
            () -> stream.optionChain(Exchange.NFO, "NIFTY", options().strike(25000).build()))
        .isInstanceOf(TradeSmartException.class)
        .isNotInstanceOf(IllegalArgumentException.class);
    stream.subscribeTouchline(BARRIER);
    server.await(() -> peer().textsOfType("t").size() == 1, WAIT, "the client's t");
    assertThat(keysOf(peer().textsOfType("t").get(0))).containsExactly(BARRIER);
  }

  @Test
  void optionChainBeforeStartRefused() {
    TradeSmartStream stream = stream();
    assertThatThrownBy(
            () -> stream.optionChain(Exchange.NFO, "NIFTY", options().strike(25000).build()))
        .isInstanceOf(TradeSmartException.class)
        .hasMessage("stream is not running; call start() first");
    assertThat(transport.calls()).isZero();
  }

  // --- updates -----------------------------------------------------------------------------------

  @Test
  void onUpdateRunsOnTheCallbackThreadAfterOnTouchline() {
    serveMaster();
    TradeSmartStream stream = started();
    String ce = key(25000, "CE");
    stream.subscribeTouchline(ce);
    await(() -> saw("touchline:" + ce + ":100.00"), "the client's ack");
    LiveOptionChain chain =
        stream.optionChain(
            Exchange.NFO, "NIFTY", options().strike(25000).count(1).onUpdate(updates()).build());

    peer().send(tick("tf", ce, "123.45"));
    await(() -> saw("update:" + ce + ":123.45"), "the update");

    int at = -1;
    for (int i = 0; i < seen.size(); i++) {
      if (seen.get(i).what().equals("update:" + ce + ":123.45")) {
        at = i;
      }
    }
    assertThat(seen.get(at - 1).what()).isEqualTo("touchline:" + ce + ":123.45");
    assertThat(seen.get(at).thread()).isEqualTo("tradesmart-callbacks");
    assertThat(seen.get(at - 1).thread()).isEqualTo("tradesmart-callbacks");
    assertThat(seen).filteredOn(s -> s.what().startsWith("update:")).isNotEmpty();
    assertThat(seen)
        .filteredOn(s -> s.what().startsWith("update:"))
        .allMatch(s -> s.thread().equals("tradesmart-callbacks"));
    chain.close();
  }

  @Test
  void onUpdateErrorGoesToOnError() {
    serveMaster();
    TradeSmartStream stream = started();
    AtomicBoolean thrown = new AtomicBoolean();
    BiConsumer<LiveOptionChain, ChainRow> failing =
        (chain, row) -> {
          if (thrown.compareAndSet(false, true)) {
            throw new IllegalStateException("synthetic onUpdate failure");
          }
          record("update:NFO|" + row.token() + ":" + plain(row.lastPrice()));
        };
    LiveOptionChain chain =
        stream.optionChain(
            Exchange.NFO, "NIFTY", options().strike(25000).count(1).onUpdate(failing).build());
    await(() -> chain.rows().stream().allMatch(r -> r.lastPrice() != null), "the acks");
    await(() -> !errors.isEmpty(), "the error");
    assertThat(errors.get(0)).isInstanceOf(IllegalStateException.class);
    assertThat(log.messages("ERROR")).anyMatch(m -> m.contains("onUpdate"));

    String ce = key(25000, "CE");
    peer().send(tick("tf", ce, "200.00"));
    await(() -> saw("update:" + ce + ":200.00"), "a later update");
    assertThat(chain.rows().get(0).lastPrice()).isEqualByComparingTo("200.00");
    assertThat(errors).hasSize(1);
  }

  @Test
  void chainOnlyTicksDoNotGrowTheBacklog() {
    serveMaster();
    connectGate = new CountDownLatch(1);
    TradeSmartStream stream = started(); // the callback thread now waits in onConnect
    String ce = key(25000, "CE");
    LiveOptionChain chain =
        stream.optionChain(
            Exchange.NFO, "NIFTY", options().strike(25000).count(1).onUpdate(updates()).build());
    await(() -> chain.rows().stream().allMatch(r -> r.lastPrice() != null), "the acks");
    for (int i = 1; i <= 5000; i++) {
      peer().send(tick("tf", ce, i + ".00"));
    }
    await(
        () -> {
          Map<String, String> values = stream.snapshot(ce);
          return values != null && "5000.00".equals(values.get("lp"));
        },
        "every tick read");
    assertThat(seen).isEmpty();

    connectGate.countDown();
    await(() -> saw("update:" + ce + ":5000.00"), "the update");
    assertThat(seen).filteredOn(s -> s.what().startsWith("update:" + ce + ":")).hasSize(1);
    assertThat(seen).noneMatch(s -> s.what().startsWith("touchline:" + ce));
    assertThat(chain.rows().get(0).lastPrice()).isEqualByComparingTo("5000.00");
  }

  @Test
  void aChainUpdateWaitingDoesNotStopTheClientsFeedsMerging() {
    serveMaster();
    backlogLimit = 2;
    connectGate = new CountDownLatch(1);
    TradeSmartStream stream = started(); // the callback thread now waits in onConnect
    String mine = "NSE|7";
    stream.subscribeTouchline(mine); // its ack waits: 1 entry
    await(
        () -> {
          Map<String, String> values = stream.snapshot(mine);
          return values != null && "100.00".equals(values.get("lp"));
        },
        "the client's ack read");
    peer().send(tick("tf", mine, "1.00")); // 2 entries: the limit
    String ce = key(25000, "CE");
    // The first window's acks are chain-only: a chain update now waits behind the client's feed.
    LiveOptionChain chain =
        stream.optionChain(
            Exchange.NFO, "NIFTY", options().strike(25000).count(1).onUpdate(updates()).build());
    await(() -> chain.rows().stream().allMatch(r -> r.lastPrice() != null), "the acks");

    peer().send(tick("tf", mine, "2.00")); // at the limit: merges into the waiting 1.00 feed
    peer().send(tick("tf", ce, "7.00")); // read after it, so the 2.00 feed is in the backlog
    await(() -> plain(chain.rows().get(0).lastPrice()).equals("7.00"), "the chain tick read");

    connectGate.countDown();
    await(() -> saw("update:" + ce + ":7.00"), "the chain update");
    await(() -> saw("touchline:" + mine + ":2.00"), "the client's merged feed");
    assertThat(seen)
        .filteredOn(s -> s.what().startsWith("touchline:" + mine + ":"))
        .extracting(Seen::what)
        .containsExactly("touchline:" + mine + ":100.00", "touchline:" + mine + ":2.00");
    chain.close();
  }

  // --- close, stop, reconnect --------------------------------------------------------------------

  @Test
  void closeReleasesKeysAndIsIdempotent() {
    serveMaster();
    TradeSmartStream stream = started();
    LiveOptionChain chain =
        stream.optionChain(
            Exchange.NFO, "NIFTY", options().strike(25000).count(1).underlying(UNDERLYING).build());
    await(() -> chain.rows().stream().allMatch(r -> r.lastPrice() != null), "the acks");

    chain.close();
    chain.close();

    assertThat(chain.isClosed()).isTrue();
    stream.subscribeDepth("NSE|7"); // a marker: every frame queued before it has been sent
    server.await(() -> !peer().textsOfType("d").isEmpty(), WAIT, "the marker");
    assertThat(peer().textsOfType("u")).hasSize(1);
    Set<String> released = new HashSet<>(keysOf(peer().textsOfType("u").get(0)));
    Set<String> expected = window(25000, 25050);
    expected.add(UNDERLYING);
    assertThat(released).isEqualTo(expected);
    assertThat(chain.rows()).hasSize(4).allMatch(r -> r.lastPrice() != null);
    assertThatThrownBy(() -> chain.recenter(25100))
        .isInstanceOf(TradeSmartException.class)
        .hasMessage("live option chain is closed");
    assertThat(chain.toString()).contains("NFO", "NIFTY", "closed=true");
  }

  @Test
  void closeFromInsideOnUpdate() {
    serveMaster();
    TradeSmartStream stream = started();
    holdBarrier(stream);
    AtomicInteger calls = new AtomicInteger();
    AtomicBoolean armed = new AtomicBoolean();
    BiConsumer<LiveOptionChain, ChainRow> closing =
        (chain, row) -> {
          if (!armed.get()) {
            return; // the acks of the first window
          }
          calls.incrementAndGet();
          chain.close();
          record("closed");
        };
    LiveOptionChain chain =
        stream.optionChain(
            Exchange.NFO, "NIFTY", options().strike(25000).count(1).onUpdate(closing).build());
    await(() -> chain.rows().stream().allMatch(r -> r.lastPrice() != null), "the acks");
    barrier(); // the acks' updates have run
    armed.set(true);
    peer().send(tick("tf", key(25050, "PE"), "55.00"));
    await(() -> saw("closed"), "the close inside onUpdate");
    server.await(() -> peer().textsOfType("u").size() == 1, WAIT, "the u");
    assertThat(new HashSet<>(keysOf(peer().textsOfType("u").get(0))))
        .isEqualTo(window(25000, 25050));

    String ce = key(25000, "CE");
    peer().send(tick("tf", ce, "300.00")); // no holder now: the client gets it
    await(() -> saw("touchline:" + ce + ":300.00"), "the late tick");
    assertThat(calls).hasValue(1);
    assertThat(chain.isClosed()).isTrue();
  }

  @Test
  void stopDropsChainsWithoutU() {
    serveMaster();
    TradeSmartStream stream = started();
    LiveOptionChain chain =
        stream.optionChain(
            Exchange.NFO, "NIFTY", options().strike(25000).count(1).underlying(UNDERLYING).build());
    await(() -> chain.rows().stream().allMatch(r -> r.lastPrice() != null), "the acks");

    stream.stop();

    assertThat(chain.isClosed()).isTrue();
    peer().awaitEnded();
    assertThat(peer().textsOfType("u")).isEmpty();
    assertThat(chain.rows()).hasSize(4).allMatch(r -> r.lastPrice() != null);
    chain.close(); // nothing left to release
  }

  @Test
  void reconnectKeepsRowsAndMakesNoRestCall() {
    serveMaster();
    TradeSmartStream stream = started();
    LiveOptionChain chain =
        stream.optionChain(Exchange.NFO, "NIFTY", options().strike(25000).count(1).build());
    await(() -> chain.rows().stream().allMatch(r -> r.lastPrice() != null), "the acks");
    ChainRow before = chain.rows().get(0);
    assertThat(before.updatedAt()).isEqualTo(START.atOffset(IST));

    ackOptions = false;
    clock.advance(Duration.ofMinutes(1));
    // A close frame, not a bare TCP drop: the JDK WebSocket sometimes misses a drop on a loaded
    // host, and then only the liveness check (2 x the 30 s heartbeat) finds it, after this
    // test's wait (seen in a stress run: no second connection within 20 s).
    peer().sendClose(1001);
    Peer second = server.peer(1, WAIT);
    server.await(() -> optionSubscribes(second).size() == 1, WAIT, "the replay");
    assertThat(optionSubscribes(second).get(0)).isEqualTo(window(25000, 25050));
    assertThat(chain.rows().get(0)).isEqualTo(before);

    second.send(tick("tk", key(25000, "CE"), "150.00"));
    // One row read for both fields: the price and its receive instant come from the same tick.
    java.util.concurrent.atomic.AtomicReference<@Nullable ChainRow> seenRow =
        new java.util.concurrent.atomic.AtomicReference<>();
    await(
        () -> {
          ChainRow row = chain.rows().get(0);
          seenRow.set(row);
          return "150.00".equals(plain(row.lastPrice()));
        },
        "the new ack");
    assertThat(java.util.Objects.requireNonNull(seenRow.get()).updatedAt())
        .isEqualTo(START.plus(Duration.ofMinutes(1)).atOffset(IST));
    onlyScriptMasterRequests(1);
  }

  @Test
  void explicitRecenterRereadsScriptMaster() {
    transport.reply(
        zip(master(26000, true), 15), zip(master(26050, true), 16), zip(master(26050, false), 17));
    TradeSmartStream stream = started();
    LiveOptionChain chain =
        stream.optionChain(Exchange.NFO, "NIFTY", options().strike(26000).count(1).build());
    assertThat(chain.strikes()).containsExactly(bd("26000"));

    clock.advance(Duration.ofMinutes(2));
    chain.recenter(26050);
    assertThat(chain.centre()).isEqualByComparingTo("26050");
    assertThat(chain.strikes()).containsExactly(bd("26050"));
    assertThat(chain.rows()).extracting(ChainRow::token).contains(token(E1, 26050, "CE"));

    clock.advance(Duration.ofMinutes(2));
    assertThatThrownBy(() -> chain.recenter(25000))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("2026-11-24");
    assertThat(chain.centre()).isEqualByComparingTo("26050");
    assertThat(chain.strikes()).containsExactly(bd("26050"));
    onlyScriptMasterRequests(3);
    stream.subscribeDepth("NSE|7"); // a marker: every frame queued before it has been sent
    server.await(() -> !peer().textsOfType("d").isEmpty(), WAIT, "the marker");
    assertThat(optionSubscribes(peer())).hasSize(2);
  }

  @Test
  void closeDuringRecenterDownloadFailsTheRecenter() {
    transport.reply(zip(master(26000, true), 15), zip(master(26050, true), 16));
    TradeSmartStream stream = started();
    LiveOptionChain chain =
        stream.optionChain(Exchange.NFO, "NIFTY", options().strike(25000).count(1).build());
    AtomicReference<LiveOptionChain> target = new AtomicReference<>(chain);
    transport.afterSent(() -> target.get().close());

    clock.advance(Duration.ofMinutes(2));
    assertThatThrownBy(() -> chain.recenter(25100))
        .isInstanceOf(TradeSmartException.class)
        .hasMessage("live option chain is closed");
    assertThat(chain.isClosed()).isTrue();
    assertThat(chain.centre()).isEqualByComparingTo("25000");
    server.await(() -> peer().textsOfType("u").size() == 1, WAIT, "the u");
    assertThat(optionSubscribes(peer())).hasSize(1);
  }
}
