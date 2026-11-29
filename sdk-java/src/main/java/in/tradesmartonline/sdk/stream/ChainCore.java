package in.tradesmartonline.sdk.stream;

import in.tradesmartonline.sdk.analytics.ChainRow;
import in.tradesmartonline.sdk.analytics.OptionChainSnapshot;
import in.tradesmartonline.sdk.enums.Exchange;
import in.tradesmartonline.sdk.errors.RequestValidationException;
import in.tradesmartonline.sdk.errors.SubscriptionLimitException;
import in.tradesmartonline.sdk.errors.TradeSmartException;
import in.tradesmartonline.sdk.impl.endpoints.MarketEndpoints;
import in.tradesmartonline.sdk.impl.instruments.RowCache;
import in.tradesmartonline.sdk.impl.options.ChainContract;
import in.tradesmartonline.sdk.impl.options.ChainRows;
import in.tradesmartonline.sdk.impl.options.ChainWindow;
import in.tradesmartonline.sdk.impl.options.ExpiryInstants;
import in.tradesmartonline.sdk.impl.stream.ChainFeed;
import in.tradesmartonline.sdk.impl.stream.ScripKeys;
import in.tradesmartonline.sdk.impl.types.FieldTypes;
import in.tradesmartonline.sdk.impl.types.Whitespace;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import org.jspecify.annotations.Nullable;

/**
 * One live option chain (sdk-behaviour.md §9.9), shared by the blocking and the async chain: its
 * contract list, window, held keys, receive times, waiting updates and recentres.
 *
 * <p>Threads and locks. {@code op} orders the window changes (the factory's first window, explicit
 * and automatic recentres, the release in {@link #close}); it is taken before the engine's lock and
 * never inside it. {@code state} guards the fields below; it is taken inside the engine's lock (the
 * feed runs on the reader thread under it) and never held while calling the engine's holder
 * methods. The feed only records, marks keys as waiting and queues a move on {@link
 * ChainHost#moves()}; {@code onUpdate} runs only where the stream calls {@link #notifyDelivered} or
 * {@link #deliver}.
 */
final class ChainCore {

  /**
   * At most one automatic try (first window or recentre) per 5 s, from the previous try's start.
   */
  static final long RECENTER_COOLDOWN_NANOS = 5_000_000_000L;

  /** The default number of listed strikes on each side of the centre. */
  static final int DEFAULT_COUNT = 25;

  private static final String CLOSED = "live option chain is closed";

  /**
   * The checked factory arguments.
   *
   * @param exchange the exchange code
   * @param symbol the symbol as passed, trimmed
   * @param expiry the expiry, or {@code null} for the nearest unexpired one
   * @param strike the centre, or {@code null} for the underlying's price
   * @param count listed strikes per side
   * @param underlying the underlying's {@code EXCH|TOKEN}, or {@code null}
   * @param autoRecenter whether to follow the underlying
   */
  record Arguments(
      String exchange,
      String symbol,
      @Nullable LocalDate expiry,
      @Nullable BigDecimal strike,
      int count,
      @Nullable String underlying,
      boolean autoRecenter) {}

  private final ChainHost host;
  private final String exchange;
  private final String symbol;
  private final LocalDate expiry;
  private final int count;
  private final @Nullable String underlying;
  private final boolean autoRecenter;

  /** Whether the first centre comes from the underlying (no strike given). */
  private final boolean centreFromUnderlying;

  private final @Nullable Consumer<ChainRow> onUpdate;

  /**
   * Every fed tick waits for {@link #takePending} (the async stream, whose client delivery is
   * separate), not only those withheld from the client's handlers (the blocking stream).
   */
  private final boolean everyTick;

  private final ReentrantLock op = new ReentrantLock();
  private final Object state = new Object();

  // Guarded by state.
  private List<ChainContract> series;
  private List<BigDecimal> listed;
  private @Nullable BigDecimal centre;
  private List<BigDecimal> strikes = List.of();
  private List<ChainContract> contracts = List.of();
  private Map<String, ChainContract> byKey = Map.of();

  /**
   * Each fed key's merged values and the receive instant of its last touchline message, kept
   * together: a row is built from one pair, never from the stream's snapshot of a later tick with
   * an earlier instant. A key not fed yet has no entry and so no values (the chain seeds a key's
   * values when it takes the key, with no instant).
   */
  private final Map<String, Fed> fed = new HashMap<>();

  private final Set<String> pending = new HashSet<>();

  /** A {@code CHAIN} marker for this chain waits in the stream's backlog. */
  private boolean markerWaiting;

  private boolean moveQueued;
  private @Nullable Long lastTry;
  private @Nullable CompletableFuture<Void> move;

  /** Written under state. */
  private volatile boolean closed;

  ChainCore(
      ChainHost host,
      Arguments arguments,
      ChainWindow.Series series,
      @Nullable Consumer<ChainRow> onUpdate) {
    this(host, arguments, series, onUpdate, false);
  }

  /**
   * A chain whose updates all go through {@link #takePending} when {@code everyTick} (the async
   * stream: {@link ChainHost#pending} is called for every fed tick, delivered to the client or
   * not).
   */
  ChainCore(
      ChainHost host,
      Arguments arguments,
      ChainWindow.Series series,
      @Nullable Consumer<ChainRow> onUpdate,
      boolean everyTick) {
    this.everyTick = everyTick;
    this.host = host;
    this.exchange = arguments.exchange();
    this.symbol = arguments.symbol();
    this.expiry = series.expiry();
    this.count = arguments.count();
    this.underlying = arguments.underlying();
    this.autoRecenter = arguments.autoRecenter();
    this.centreFromUnderlying = arguments.strike() == null;
    this.onUpdate = onUpdate;
    this.series = series.contracts();
    this.listed = listedOf(series.contracts());
  }

  // --- the factory -------------------------------------------------------------------------------

  /**
   * The factory's checks (§9.9), before anything is downloaded or subscribed.
   *
   * @throws IllegalArgumentException for an exchange without options, a blank symbol, a count
   *     outside 1..50, {@code autoRecenter} without an underlying, neither strike nor underlying,
   *     an underlying that is not one instrument key, or a strike that is not a finite decimal
   * @throws NullPointerException for a null exchange or symbol
   */
  static Arguments check(
      Exchange exchange,
      String symbol,
      @Nullable LocalDate expiry,
      @Nullable Object strike,
      int count,
      @Nullable Object underlying,
      boolean autoRecenter) {
    Objects.requireNonNull(exchange, "exchange");
    Objects.requireNonNull(symbol, "symbol");
    String code = exchange.wire().toUpperCase(java.util.Locale.ROOT);
    if (!ExpiryInstants.EXPIRY_CLOSE.containsKey(code)) {
      throw new IllegalArgumentException(
          "exchange "
              + exchange.wire()
              + " has no options in the script master; use one of "
              + String.join(", ", new TreeSet<>(ExpiryInstants.EXPIRY_CLOSE.keySet())));
    }
    String name = Whitespace.strip(symbol);
    if (name.isEmpty()) {
      throw new IllegalArgumentException("symbol must be a non-empty string");
    }
    int max = MarketEndpoints.MAX_OPTION_CHAIN_COUNT;
    if (count < 1 || count > max) {
      throw new IllegalArgumentException("count must be from 1 to " + max + ", got " + count);
    }
    if (autoRecenter && underlying == null) {
      throw new IllegalArgumentException("autoRecenter needs underlying");
    }
    if (strike == null && underlying == null) {
      throw new IllegalArgumentException("give strike, underlying or both");
    }
    BigDecimal centre = strike == null ? null : decimal(strike, "strike");
    String key = null;
    if (underlying != null) {
      try {
        key = ScripKeys.one(underlying).toString();
      } catch (RequestValidationException e) {
        throw new IllegalArgumentException(
            "underlying must be one instrument key, e.g. 'NSE|26000'", e);
      }
    }
    return new Arguments(code, name, expiry, centre, count, key, autoRecenter);
  }

  /**
   * A strike or price: a {@link BigDecimal}, a whole number, or decimal text.
   *
   * @throws IllegalArgumentException when it is not a finite decimal
   */
  static BigDecimal decimal(Object value, String name) {
    if (value instanceof BigDecimal d) {
      return d;
    }
    if (value instanceof Long || value instanceof Integer) {
      return BigDecimal.valueOf(((Number) value).longValue());
    }
    if (value instanceof String text) {
      try {
        return new BigDecimal(Whitespace.strip(text));
      } catch (NumberFormatException e) {
        throw new IllegalArgumentException(name + " must be a finite decimal, got '" + text + "'");
      }
    }
    throw new IllegalArgumentException(name + " must be a finite decimal");
  }

  /**
   * The series from the stream's script master.
   *
   * @throws IllegalArgumentException when no contract matches
   */
  static ChainWindow.Series load(ChainHost host, Arguments arguments) {
    RowCache.Index index = host.index(arguments.exchange());
    return ChainWindow.seriesContracts(
        index, arguments.exchange(), arguments.symbol(), arguments.expiry(), host.now());
  }

  /**
   * Registers with the stream and holds the first window, or only the underlying (no strike). With
   * no strike and an underlying someone already held (no new acknowledgement comes), its cached
   * price (if positive) makes the first window, waited for here. On failure the chain is closed and
   * the error rethrown.
   *
   * @throws in.tradesmartonline.sdk.errors.SubscriptionLimitException over the limit
   * @throws TradeSmartException when the chain or its stream was closed meanwhile
   */
  void start(@Nullable BigDecimal strike) {
    try {
      host.register(
          this,
          new ChainFeed() {
            @Override
            public void touchline(
                String key, Map<String, String> values, Instant receivedAt, boolean delivered) {
              ChainCore.this.touchline(key, values, receivedAt, delivered);
            }

            @Override
            public void merged(String key, Map<String, String> values) {
              ChainCore.this.merged(key, values);
            }
          });
      boolean known = false;
      op.lock();
      try {
        if (strike != null) {
          moveTo(strike, null);
        } else if (underlying != null) {
          known = host.isHeld(underlying);
          host.acquire(this, List.of(underlying));
        }
      } finally {
        op.unlock();
      }
      ensureOpen();
      if (strike == null && known) {
        CompletableFuture<Void> first;
        boolean queue;
        synchronized (state) {
          first = dueMoveLocked();
          queue = first != null;
          if (first == null && moveQueued) {
            first = move;
          }
        }
        if (first != null) {
          if (queue) {
            launch(first);
          }
          try {
            first.join();
          } catch (CompletionException e) {
            ensureOpen(); // abandoned while waiting: the closed error
            throw e;
          }
        }
        ensureOpen();
      }
    } catch (RuntimeException | Error e) {
      try {
        close();
      } catch (RuntimeException suppressed) {
        e.addSuppressed(suppressed);
      }
      throw e;
    }
  }

  // --- reading -----------------------------------------------------------------------------------

  String exchange() {
    return exchange;
  }

  String symbol() {
    return symbol;
  }

  LocalDate expiry() {
    return expiry;
  }

  @Nullable BigDecimal centre() {
    synchronized (state) {
      return centre;
    }
  }

  List<BigDecimal> strikes() {
    synchronized (state) {
      return strikes;
    }
  }

  boolean isClosed() {
    return closed;
  }

  /** {@return the window's rows, by strike then CE before PE} */
  List<ChainRow> rows() {
    List<ChainRow> out = new ArrayList<>();
    synchronized (state) {
      for (ChainContract contract : contracts) {
        out.add(row(contract, values(contract.key())));
      }
    }
    out.sort(ChainRows.ORDER);
    return Collections.unmodifiableList(out);
  }

  /** {@return the current values: contracts never seen go to {@code missing}} */
  OptionChainSnapshot snapshot() {
    List<ChainRow> rows = new ArrayList<>();
    List<String> missing = new ArrayList<>();
    synchronized (state) {
      for (ChainContract c : contracts) {
        Map<String, String> values = values(c.key());
        if (values == null) {
          missing.add(
              ChainRows.missingName(c.tradingsymbol(), c.token(), c.strike(), c.optionType()));
        } else {
          rows.add(row(c, values));
        }
      }
    }
    rows.sort(ChainRows.ORDER);
    return new OptionChainSnapshot(
        exchange, symbol, OffsetDateTime.ofInstant(host.now(), FieldTypes.IST), rows, missing);
  }

  /** The fields of {@link #toString} after the class name. */
  String describe() {
    return "exchange="
        + exchange
        + ", symbol="
        + symbol
        + ", expiry="
        + expiry
        + ", centre="
        + (centre() == null ? "null" : Objects.requireNonNull(centre()).toPlainString())
        + ", closed="
        + closed;
  }

  /**
   * One fed key: its merged values and the receive instant of its last touchline message ({@code
   * null}: values the stream already had when the chain acquired the key, no touchline since).
   */
  private record Fed(Map<String, String> values, @Nullable Instant at) {}

  /** The values of {@code key} its feed gave, or {@code null} (state is held). */
  private @Nullable Map<String, String> values(String key) {
    Fed pair = fed.get(key);
    return pair == null ? null : pair.values();
  }

  // Guarded by state (the caller holds it).
  private ChainRow row(ChainContract contract, @Nullable Map<String, String> values) {
    Map<String, String> v = values == null ? Map.of() : values;
    Fed pair = fed.get(contract.key());
    Instant at = pair == null ? null : pair.at();
    return new ChainRow(
        contract.strike(),
        contract.optionType(),
        contract.tradingsymbol(),
        contract.token(),
        price(v.get("lp")),
        amount(v.get("oi")),
        amount(v.get("v")),
        price(v.get("c")),
        price(v.get("bp1")),
        price(v.get("sp1")),
        amount(v.get("poi")),
        at == null ? null : OffsetDateTime.ofInstant(at, FieldTypes.IST));
  }

  private static @Nullable BigDecimal price(@Nullable String text) {
    try {
      return FieldTypes.streamPrice(text);
    } catch (RuntimeException e) {
      return null; // unparsable
    }
  }

  private static @Nullable BigDecimal amount(@Nullable String text) {
    try {
      return FieldTypes.volume(text);
    } catch (RuntimeException e) {
      return null; // unparsable
    }
  }

  // --- updates -----------------------------------------------------------------------------------

  /**
   * The rows of the window keys whose chain-only updates wait (latest values, window order); they
   * leave the set. A waiting key a move acquired but has not committed yet stays: the commit posts
   * a new marker for it. Empty once closed.
   */
  List<ChainRow> takePending() {
    synchronized (state) {
      markerWaiting = false;
      if (closed) {
        pending.clear();
        return List.of();
      }
      List<ChainRow> out = new ArrayList<>();
      for (ChainContract contract : contracts) {
        if (pending.remove(contract.key())) {
          out.add(row(contract, values(contract.key())));
        }
      }
      return out;
    }
  }

  /**
   * A message of {@code key} reached the client's handlers: runs {@code onUpdate} for its row, on
   * the calling thread (its exceptions propagate), unless the chain is closed or lacks the key. A
   * key a move acquired but has not committed yet waits like a chain-only update (the commit posts
   * its marker).
   */
  void notifyDelivered(String key) {
    ChainRow row;
    synchronized (state) {
      ChainContract contract = byKey.get(key);
      if (closed || onUpdate == null) {
        return;
      }
      if (contract == null) {
        Fed pair = fed.get(key);
        if (pair != null && pair.at() != null && !key.equals(underlying)) {
          pending.add(key); // fed while held, not in the window yet
        }
        return;
      }
      row = row(contract, values(key));
    }
    deliver(row);
  }

  /** Runs {@code onUpdate} for {@code row} on the calling thread, unless the chain is closed. */
  void deliver(ChainRow row) {
    Consumer<ChainRow> callback = onUpdate;
    if (callback != null && !closed) {
      callback.accept(row);
    }
  }

  /** The feed (reader thread, engine lock held): record, mark waiting, queue a move. */
  private void touchline(
      String key, Map<String, String> values, Instant receivedAt, boolean deliveredToClient) {
    boolean signal = false;
    CompletableFuture<Void> queued = null;
    synchronized (state) {
      if (closed) {
        return;
      }
      if (key.equals(underlying)) {
        queued = dueMoveLocked();
      } else {
        // A window key, or one a move has just acquired and not committed yet (its ack may come
        // first); a dropped key's entries go when it is released.
        fed.put(key, new Fed(values, receivedAt));
        if ((everyTick || !deliveredToClient) && onUpdate != null) {
          pending.add(key);
          signal = !markerWaiting;
          markerWaiting = true;
        }
      }
    }
    if (signal) {
      host.pending(this);
    }
    if (queued != null) {
      launch(queued);
    }
  }

  /**
   * A held key's merged values changed without a touchline message (a depth message), or the stream
   * already had values for a key the chain just acquired (reader or acquiring thread, engine lock
   * held): the new values, with the key's last touchline receive instant (or none yet).
   */
  private void merged(String key, Map<String, String> values) {
    synchronized (state) {
      if (!closed) {
        Fed pair = fed.get(key);
        fed.put(key, new Fed(values, pair == null ? null : pair.at()));
      }
    }
  }

  // --- moves -------------------------------------------------------------------------------------

  /**
   * An automatic try is due (no window yet, or an automatic recentre by 2 listed strikes) outside
   * the cooldown: records its start and returns the future of the move to queue, else {@code null}.
   */
  private @Nullable CompletableFuture<Void> dueMoveLocked() {
    if (closed || underlying == null || moveQueued) {
      return null;
    }
    if (centre == null && !centreFromUnderlying) {
      return null; // the factory makes the first window from the strike
    }
    BigDecimal price = underlyingPrice();
    if (price == null) {
      return null;
    }
    BigDecimal current = centre;
    if (current != null
        && !(autoRecenter && ChainWindow.recenterTarget(listed, current, price) != null)) {
      return null;
    }
    long now = host.ticks();
    Long last = lastTry;
    if (last != null && now - last < RECENTER_COOLDOWN_NANOS) {
      return null;
    }
    lastTry = now;
    moveQueued = true;
    CompletableFuture<Void> next = new CompletableFuture<>();
    move = next;
    return next;
  }

  private void launch(CompletableFuture<Void> done) {
    try {
      host.moves().execute(() -> automaticMove(done));
    } catch (RejectedExecutionException e) { // the stream is closing
      synchronized (state) {
        moveQueued = false;
      }
      done.complete(null);
    }
  }

  /** The first window or an automatic recentre, on the moves thread; nothing is thrown. */
  private void automaticMove(CompletableFuture<Void> done) {
    try {
      op.lock();
      try {
        BigDecimal price = closed ? null : underlyingPrice();
        BigDecimal target = null;
        if (price != null) {
          synchronized (state) {
            BigDecimal current = centre;
            if (current == null) {
              target = price;
            } else if (autoRecenter) {
              target = ChainWindow.recenterTarget(listed, current, price);
            }
          }
        }
        if (target != null) {
          moveTo(target, null);
        }
      } finally {
        op.unlock();
      }
    } catch (SubscriptionLimitException e) {
      host.log()
          .warn(
              "live option chain {} {}: window not moved (old window kept): {}",
              exchange,
              symbol,
              e.getMessage());
      host.receivePathError(e);
    } catch (TradeSmartException e) { // the chain or the stream closed meanwhile
      host.log().debug("live option chain {} {}: {}", exchange, symbol, e.getMessage());
    } catch (RuntimeException e) {
      host.log()
          .error(
              "live option chain {} {}: recentre failed: {}: {}",
              exchange,
              symbol,
              e.getClass().getSimpleName(),
              e.getMessage());
    } finally {
      synchronized (state) {
        moveQueued = false;
      }
      done.complete(null);
    }
  }

  /** The underlying's last price; {@code null} while unknown or not positive. */
  private @Nullable BigDecimal underlyingPrice() {
    String key = underlying;
    if (key == null) {
      return null;
    }
    Map<String, String> values = host.snapshot(key);
    BigDecimal value = values == null ? null : price(values.get("lp"));
    return value != null && value.signum() > 0 ? value : null;
  }

  /**
   * Moves the window to {@code target}'s nearest listed strike (op is held): acquire the new keys
   * (throws, changing nothing), commit, release the dropped keys. {@code fresh}: a contract list
   * just read from the script master, else the current one.
   */
  private void moveTo(BigDecimal target, ChainWindow.@Nullable Series fresh) {
    List<ChainContract> all;
    List<BigDecimal> listedNow;
    synchronized (state) {
      all = fresh != null ? fresh.contracts() : series;
      listedNow = fresh != null ? listedOf(all) : listed;
    }
    List<BigDecimal> window = ChainWindow.selectWindow(listedNow, target, count);
    BigDecimal pivot = listedNow.get(ChainWindow.nearestIndex(listedNow, target));
    TreeSet<BigDecimal> chosen = new TreeSet<>(window);
    List<ChainContract> picked = new ArrayList<>();
    for (ChainContract contract : all) {
      if (chosen.contains(contract.strike())) {
        picked.add(contract);
      }
    }
    Set<String> keys = new LinkedHashSet<>();
    for (ChainContract contract : picked) {
      keys.add(contract.key());
    }
    String held = underlying;
    if (held != null) {
      keys.add(held);
    }
    Set<String> before = host.heldBy(this);
    List<String> added = new ArrayList<>();
    for (String key : keys) {
      if (!before.contains(key)) {
        added.add(key);
      }
    }
    host.acquire(this, added); // over the limit: throws, nothing changed
    ensureOpen(); // closed meanwhile: whoever closed it releases what it holds
    boolean signal;
    Map<String, ChainContract> index = new LinkedHashMap<>();
    for (ChainContract contract : picked) {
      index.put(contract.key(), contract);
    }
    synchronized (state) {
      if (fresh != null) {
        series = fresh.contracts();
        listed = listedNow;
      }
      centre = pivot;
      strikes = window;
      contracts = List.copyOf(picked);
      byKey = Collections.unmodifiableMap(index);
      signal = !pending.isEmpty() && !markerWaiting;
      markerWaiting |= signal;
    }
    if (signal) {
      host.pending(this); // updates that came in before the commit
    }
    List<String> dropped = new ArrayList<>();
    for (String key : new TreeSet<>(host.heldBy(this))) {
      if (!keys.contains(key)) {
        dropped.add(key);
      }
    }
    if (!dropped.isEmpty()) {
      host.release(this, dropped);
      synchronized (state) {
        dropped.forEach(fed::remove); // their feed has ended: no later instant comes
        dropped.forEach(pending::remove);
      }
    }
  }

  // --- recentre and close ------------------------------------------------------------------------

  /**
   * Re-reads the script master for the chain's series, then moves the window to {@code strike}.
   *
   * @throws IllegalArgumentException when the expiry is no longer listed (chain unchanged)
   * @throws in.tradesmartonline.sdk.errors.SubscriptionLimitException over the limit (unchanged)
   * @throws TradeSmartException once closed, or the download's error (unchanged)
   */
  void recenter(BigDecimal strike) {
    Objects.requireNonNull(strike, "strike");
    ensureOpen();
    RowCache.Index index;
    try {
      index = host.index(exchange);
    } catch (RuntimeException e) {
      ensureOpen(); // closed meanwhile: that is the error to report
      throw e;
    }
    ensureOpen();
    ChainWindow.Series fresh =
        ChainWindow.seriesContracts(index, exchange, symbol, expiry, host.now());
    op.lock();
    try {
      ensureOpen();
      moveTo(strike, fresh);
    } finally {
      op.unlock();
    }
  }

  /**
   * Stops the chain (no further update, its feed unregistered, queued moves do nothing), then,
   * after the move in progress, releases every key it holds. Idempotent.
   */
  void close() {
    stop();
    releaseHeld();
  }

  /**
   * The first step of {@link #close}: no further update, the feed unregistered, a waiting first
   * window failed. Never blocks beyond the engine's brief lock. Idempotent.
   */
  void stop() {
    boolean first;
    CompletableFuture<Void> waiting;
    synchronized (state) {
      first = !closed;
      closed = true;
      pending.clear();
      waiting = move;
    }
    if (first) {
      host.unregister(this);
    }
    failWaiting(waiting);
  }

  /**
   * The last step of {@link #close}: after the window change in progress, every key the chain holds
   * is released.
   */
  void releaseHeld() {
    op.lock();
    try {
      Set<String> held = host.heldBy(this);
      if (!held.isEmpty()) {
        host.release(this, new TreeSet<>(held));
      }
    } finally {
      op.unlock();
    }
  }

  /**
   * The stream is closing: stop, and drop the holdings without a {@code u}. Never blocks beyond the
   * engine's brief lock (it may be called under it).
   */
  void abandon() {
    CompletableFuture<Void> waiting;
    synchronized (state) {
      closed = true;
      pending.clear();
      waiting = move;
    }
    host.drop(this);
    failWaiting(waiting);
  }

  /**
   * The chain is closed: whoever waits for its queued move (the factory's first window) is told so
   * now, as the moves thread may drop that move without running it ({@code shutdownNow} when the
   * stream ends). A move that already ended is unaffected.
   */
  private static void failWaiting(@Nullable CompletableFuture<Void> waiting) {
    if (waiting != null) {
      waiting.completeExceptionally(new TradeSmartException(CLOSED));
    }
  }

  private void ensureOpen() {
    if (closed) {
      throw new TradeSmartException(CLOSED);
    }
  }

  private static List<BigDecimal> listedOf(List<ChainContract> contracts) {
    List<BigDecimal> strikes = new ArrayList<>(contracts.size());
    for (ChainContract contract : contracts) {
      strikes.add(contract.strike());
    }
    return ChainWindow.listedStrikes(strikes);
  }
}
