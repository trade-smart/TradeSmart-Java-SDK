package in.tradesmartonline.sdk.stream;

import in.tradesmartonline.sdk.analytics.ChainRow;
import in.tradesmartonline.sdk.analytics.OptionChainSnapshot;
import in.tradesmartonline.sdk.errors.ConfigurationException;
import in.tradesmartonline.sdk.impl.call.Scheduler;
import in.tradesmartonline.sdk.impl.log.SdkLog;
import in.tradesmartonline.sdk.impl.options.ChainWindow;
import in.tradesmartonline.sdk.impl.stream.Protocol;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import org.jspecify.annotations.Nullable;

/**
 * One option series watched on an {@link AsyncTradeSmartStream} ({@link
 * AsyncTradeSmartStream#optionChain}; sdk-behaviour.md §9.9): its contracts come from the script
 * master, its prices and open interest from touchline ticks. No REST request is sent, ever; the
 * script-master download is the only HTTP traffic.
 *
 * <p>The window is the {@code count} listed strikes at or below the centre's nearest listed strike
 * (the pivot, {@link #centre()}) and the {@code count} above it, each with its CE and PE. {@link
 * #rows()} and {@link #snapshot()} read the stream's latest merged values.
 *
 * <p><b>Updates.</b> The chain is fed as ticks are read, whether or not the client consumes
 * messages ({@code onMessage} or {@link AsyncTradeSmartStream#messages()}). Its updates run on the
 * stream's {@code tradesmart-chain-callbacks} daemon thread, never on the reader: a plain {@code
 * onUpdate(chain, row)} runs there, one call at a time; an {@code onUpdateAsync} is called there
 * and its stage is not waited for (it is tracked until it completes), so a slow stage never holds
 * up the next update. While the thread lags behind, the waiting updates of a contract merge (only
 * its latest row is passed on). A callback that throws, or whose stage fails, is logged at ERROR on
 * {@code tradesmart.stream} (its type only). A first window or automatic recentre refused by the
 * subscription limit is logged at WARNING (the old window is kept).
 *
 * <p>{@link #close()} releases every key the chain holds; {@link AsyncTradeSmartStream#close()}
 * closes the stream's chains without sending {@code u}. A closed chain still reads its last values.
 * Thread-safe; {@link #recenter} and {@link #close} also work inside {@code onUpdate}. Not {@link
 * AutoCloseable}: {@link #close()} returns a future, like {@link AsyncTradeSmartStream#close()}.
 *
 * @since 2.1.0
 */
public final class AsyncLiveOptionChain {

  /**
   * The options of {@link AsyncTradeSmartStream#optionChain}: at least a strike or an underlying.
   * Checked by the factory, before anything is downloaded or subscribed.
   */
  public static final class Options {
    private final @Nullable LocalDate expiry;
    private final @Nullable Object strike;
    private final int count;
    private final @Nullable Object underlying;
    private final boolean autoRecenter;
    private final @Nullable BiConsumer<AsyncLiveOptionChain, ChainRow> onUpdate;
    private final @Nullable
        BiFunction<AsyncLiveOptionChain, ChainRow, ? extends @Nullable CompletionStage<?>>
        onUpdateAsync;

    private Options(Builder builder) {
      this.expiry = builder.expiry;
      this.strike = builder.strike;
      this.count = builder.count;
      this.underlying = builder.underlying;
      this.autoRecenter = builder.autoRecenter;
      this.onUpdate = builder.onUpdate;
      this.onUpdateAsync = builder.onUpdateAsync;
    }

    /** {@return a new builder: nearest expiry, no strike, 25 strikes a side, no underlying} */
    public static Builder builder() {
      return new Builder();
    }

    /** {@return the default options (they name neither strike nor underlying: set one)} */
    public static Options defaults() {
      return builder().build();
    }

    @Nullable LocalDate expiry() {
      return expiry;
    }

    @Nullable Object strike() {
      return strike;
    }

    int count() {
      return count;
    }

    @Nullable Object underlying() {
      return underlying;
    }

    boolean autoRecenter() {
      return autoRecenter;
    }

    @Nullable BiConsumer<AsyncLiveOptionChain, ChainRow> onUpdate() {
      return onUpdate;
    }

    @Nullable BiFunction<AsyncLiveOptionChain, ChainRow, ? extends @Nullable CompletionStage<?>>
        onUpdateAsync() {
      return onUpdateAsync;
    }

    @Override
    public String toString() {
      return "AsyncLiveOptionChain.Options(expiry="
          + expiry
          + ", strike="
          + strike
          + ", count="
          + count
          + ", underlying="
          + underlying
          + ", autoRecenter="
          + autoRecenter
          + ", onUpdate="
          + (onUpdate != null || onUpdateAsync != null)
          + ")";
    }

    /** Builds {@link Options}. */
    public static final class Builder {
      private @Nullable LocalDate expiry;
      private @Nullable Object strike;
      private int count = ChainCore.DEFAULT_COUNT;
      private @Nullable Object underlying;
      private boolean autoRecenter;
      private @Nullable BiConsumer<AsyncLiveOptionChain, ChainRow> onUpdate;
      private @Nullable
          BiFunction<AsyncLiveOptionChain, ChainRow, ? extends @Nullable CompletionStage<?>>
          onUpdateAsync;

      private Builder() {}

      /**
       * The expiry; {@code null} (the default) takes the nearest listed expiry not yet past its
       * close.
       *
       * @param value the expiry date
       * @return this builder
       */
      public Builder expiry(@Nullable LocalDate value) {
        this.expiry = value;
        return this;
      }

      /**
       * The centre; left unset (the default), or set to a {@code null} {@code BigDecimal}, it takes
       * the underlying's price once known. A bare {@code strike(null)} does not compile: it matches
       * more than one overload.
       *
       * @param value the strike
       * @return this builder
       */
      public Builder strike(@Nullable BigDecimal value) {
        this.strike = value;
        return this;
      }

      /**
       * The centre as decimal text (checked by the factory: not a finite decimal fails its future
       * with {@code IllegalArgumentException}).
       *
       * @param value the strike
       * @return this builder
       */
      public Builder strike(String value) {
        this.strike = Objects.requireNonNull(value, "strike");
        return this;
      }

      /**
       * The centre as a whole number.
       *
       * @param value the strike
       * @return this builder
       */
      public Builder strike(long value) {
        this.strike = BigDecimal.valueOf(value);
        return this;
      }

      /**
       * Listed strikes on each side of the centre, 1 to 50 (default 25).
       *
       * @param value the count
       * @return this builder
       */
      public Builder count(int value) {
        this.count = value;
        return this;
      }

      /**
       * The underlying's instrument key, such as {@code "NSE|26000"}, held for the chain's whole
       * life.
       *
       * @param value the key, or a {@code null} {@code String} for none (the default; a bare {@code
       *     underlying(null)} does not compile: it matches more than one overload)
       * @return this builder
       */
      public Builder underlying(@Nullable String value) {
        this.underlying = value;
        return this;
      }

      /**
       * The underlying as a {@link ScripKey}.
       *
       * @param value the key, or a {@code null} {@code ScripKey} for none (the default)
       * @return this builder
       */
      public Builder underlying(@Nullable ScripKey value) {
        this.underlying = value;
        return this;
      }

      /**
       * Whether the window follows the underlying (needs {@link #underlying}): it recentres when
       * the listed strike nearest the underlying's price is at least 2 listed strikes from the
       * pivot, at most once per 5 seconds.
       *
       * @param value whether to recentre automatically
       * @return this builder
       */
      public Builder autoRecenter(boolean value) {
        this.autoRecenter = value;
        return this;
      }

      /**
       * A plain callback with the chain and the changed row after each merged tick of one of its
       * contracts, on the {@code tradesmart-chain-callbacks} thread, one call at a time.
       *
       * @param value the callback, or {@code null}
       * @return this builder
       */
      public Builder onUpdate(@Nullable BiConsumer<AsyncLiveOptionChain, ChainRow> value) {
        this.onUpdate = value;
        return this;
      }

      /**
       * An async callback, called as {@link #onUpdate} is: its stage is not waited for (the next
       * update may run before it completes; {@code null} counts as complete), it is tracked until
       * it completes and its failure is logged at ERROR. {@link AsyncLiveOptionChain#close()} gives
       * the running stages up to {@code CLOSE_TIMEOUT} (2 s).
       *
       * @param value the callback, or {@code null}
       * @return this builder
       */
      public Builder onUpdateAsync(
          @Nullable
              BiFunction<AsyncLiveOptionChain, ChainRow, ? extends @Nullable CompletionStage<?>>
              value) {
        this.onUpdateAsync = value;
        return this;
      }

      /**
       * The options.
       *
       * @return the options
       * @throws ConfigurationException when both {@code onUpdate} and {@code onUpdateAsync} are set
       */
      public Options build() {
        if (onUpdate != null && onUpdateAsync != null) {
          throw new ConfigurationException("set onUpdate or onUpdateAsync, not both");
        }
        return new Options(this);
      }
    }
  }

  private static final long CLOSE_TIMEOUT_NANOS = Protocol.CLOSE_TIMEOUT.toNanos();

  /**
   * The id of the callback running on this thread (inside an {@code onUpdate}), or {@code null}.
   */
  private static final ThreadLocal<@Nullable Long> CURRENT = new ThreadLocal<>();

  /** The callbacks' ids, unique across chains (a stream waits for several chains' at once). */
  private static final AtomicLong IDS = new AtomicLong();

  private final @Nullable BiConsumer<AsyncLiveOptionChain, ChainRow> onUpdate;
  private final @Nullable
      BiFunction<AsyncLiveOptionChain, ChainRow, ? extends @Nullable CompletionStage<?>>
      onUpdateAsync;
  private final SdkLog log;
  private final Executor async;
  private final ChainCore core;

  /** The engine's scheduler: the close wait is measured on its time. */
  private final Scheduler time;

  private final AtomicReference<@Nullable CompletableFuture<Void>> closing =
      new AtomicReference<>();

  private final Object tracking = new Object();

  // Guarded by tracking.
  private boolean stopped;
  private final Map<Long, CompletableFuture<Void>> running = new HashMap<>();

  /**
   * A chain over {@code series}; {@link #core()}'s {@code start} makes it live. {@code async} runs
   * the futures' work ({@code tradesmart-async}).
   */
  AsyncLiveOptionChain(
      ChainHost host,
      ChainCore.Arguments arguments,
      ChainWindow.Series series,
      @Nullable BiConsumer<AsyncLiveOptionChain, ChainRow> onUpdate,
      @Nullable BiFunction<AsyncLiveOptionChain, ChainRow, ? extends @Nullable CompletionStage<?>>
          onUpdateAsync,
      Executor async) {
    this.onUpdate = onUpdate;
    this.onUpdateAsync = onUpdateAsync;
    this.log = host.log();
    this.time = host.scheduler();
    this.async = async;
    boolean any = onUpdate != null || onUpdateAsync != null;
    this.core = new ChainCore(host, arguments, series, any ? this::invoke : null, true);
  }

  ChainCore core() {
    return core;
  }

  // --- updates (the tradesmart-chain-callbacks thread) -------------------------------------------

  /** The updates that wait, one {@code onUpdate} each (on the chain callback thread). */
  void deliverPending() {
    for (ChainRow row : core.takePending()) {
      core.deliver(row);
    }
  }

  /** Runs the callback for {@code row}; never throws (errors are logged). */
  private void invoke(ChainRow row) {
    CompletableFuture<Void> task = new CompletableFuture<>();
    long id = IDS.incrementAndGet();
    synchronized (tracking) {
      if (stopped) {
        return;
      }
      running.put(id, task);
    }
    CompletableFuture<?> unused =
        task.whenComplete(
            (v, e) -> {
              synchronized (tracking) {
                running.remove(id);
              }
            });
    Long outer = CURRENT.get();
    CURRENT.set(id);
    try {
      BiConsumer<AsyncLiveOptionChain, ChainRow> plain = onUpdate;
      BiFunction<AsyncLiveOptionChain, ChainRow, ? extends @Nullable CompletionStage<?>> staged =
          onUpdateAsync;
      if (plain != null) {
        plain.accept(this, row);
        task.complete(null);
      } else if (staged != null) {
        CompletionStage<?> stage = staged.apply(this, row);
        if (stage == null) {
          task.complete(null);
        } else {
          // whenComplete only: a third-party stage may not support toCompletableFuture().
          CompletionStage<?> unusedStage =
              stage.whenComplete(
                  (v, e) -> {
                    if (e != null) {
                      failed(e);
                    }
                    task.complete(null);
                  });
        }
      } else {
        task.complete(null);
      }
    } catch (Throwable e) { // user code, an Error included: logged (type only), updates go on
      failed(e);
      task.complete(null);
    } finally {
      CURRENT.set(outer);
    }
  }

  private void failed(Throwable error) {
    log.error(
        "live option chain onUpdate callback raised: {}", unwrap(error).getClass().getSimpleName());
  }

  /** Removes the chain callback running on this thread (if any) from {@code waits}. */
  static void removeCurrent(Map<Long, CompletableFuture<Void>> waits) {
    Long self = CURRENT.get();
    if (self != null) {
      waits.remove(self);
    }
  }

  /** No callback starts from now on: {@return those still running} */
  private Map<Long, CompletableFuture<Void>> stopCallbacks() {
    synchronized (tracking) {
      stopped = true;
      return new HashMap<>(running);
    }
  }

  /**
   * The stream is closing: stop at once and drop the holdings without {@code u} (never blocks
   * beyond the engine's brief lock). {@return the callbacks still running, for the stream to wait}
   */
  Map<Long, CompletableFuture<Void>> abandon() {
    Map<Long, CompletableFuture<Void>> waits = stopCallbacks();
    core.abandon();
    return waits;
  }

  /**
   * Waits until every one of {@code waits} has completed or the deadline (on {@code time}'s clock)
   * passed; {@return how many are still running}
   */
  static int awaitCallbacks(
      Scheduler time, Collection<CompletableFuture<Void>> waits, long deadline) {
    try {
      // Counted below either way; the callbacks never fail their tasks.
      boolean unused =
          time.await(
              CompletableFuture.allOf(waits.toArray(new CompletableFuture<?>[0])),
              deadline - time.nanoTime());
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
    int left = 0;
    for (CompletableFuture<Void> wait : waits) {
      if (!wait.isDone()) {
        left++;
      }
    }
    return left;
  }

  // --- reading -----------------------------------------------------------------------------------

  /** {@return the exchange code, such as {@code NFO}} */
  public String exchange() {
    return core.exchange();
  }

  /** {@return the symbol as passed, trimmed (the script master's {@code Symbol})} */
  public String symbol() {
    return core.symbol();
  }

  /** {@return the series' expiry} */
  public LocalDate expiry() {
    return core.expiry();
  }

  /** {@return the pivot: the listed strike nearest the centre, or {@code null} until known} */
  public @Nullable BigDecimal centre() {
    return core.centre();
  }

  /** {@return the window's strikes, ascending (empty until the first window)} */
  public List<BigDecimal> strikes() {
    return core.strikes();
  }

  /** {@return whether {@link #close()} was called or the stream closed} */
  public boolean isClosed() {
    return core.isClosed();
  }

  /**
   * The window's rows from the stream's merged values: sorted by strike, then CE before PE; values
   * {@code null} until known. {@code updatedAt} is when the last touchline message of the contract
   * was received while the chain held it.
   *
   * @return the rows (unmodifiable)
   */
  public List<ChainRow> rows() {
    return core.rows();
  }

  /**
   * The current values as an {@link OptionChainSnapshot} ({@code pcr()}, {@code maxPain()} work
   * unchanged): {@code tradingsymbol} is the symbol, {@code fetchedAt} now (IST), and contracts
   * with no value yet are named in {@code missing}.
   *
   * @return the snapshot
   */
  public OptionChainSnapshot snapshot() {
    return core.snapshot();
  }

  // --- recentre and close ------------------------------------------------------------------------

  /**
   * Moves the window to {@code strike}'s nearest listed strike, on an SDK thread ({@code
   * tradesmart-async}). It first reads the current script master (the same download, refresh and
   * cache as the chain's creation), so strikes listed since then are used; new contracts are
   * subscribed first, dropped ones released after, and contracts in both windows keep their values.
   *
   * @param strike the new centre
   * @return completes once the window has moved; fails with {@code IllegalArgumentException} when
   *     the expiry is no longer listed, {@code SubscriptionLimitException} beyond 1000
   *     subscriptions, or {@code TradeSmartException} once the chain is closed or for the
   *     script-master download's error (in each case the chain is unchanged)
   */
  public CompletableFuture<Void> recenter(BigDecimal strike) {
    return later(() -> core.recenter(Objects.requireNonNull(strike, "strike")));
  }

  /**
   * As {@link #recenter(BigDecimal)} with decimal text.
   *
   * @param strike the new centre
   * @return as {@link #recenter(BigDecimal)}; failed with {@code IllegalArgumentException} when it
   *     is not a finite decimal
   */
  public CompletableFuture<Void> recenter(String strike) {
    try {
      return recenter(ChainCore.decimal(Objects.requireNonNull(strike, "strike"), "strike"));
    } catch (RuntimeException e) {
      return CompletableFuture.failedFuture(e);
    }
  }

  /**
   * As {@link #recenter(BigDecimal)} with a whole number.
   *
   * @param strike the new centre
   * @return as {@link #recenter(BigDecimal)}
   */
  public CompletableFuture<Void> recenter(long strike) {
    return recenter(BigDecimal.valueOf(strike));
  }

  /**
   * Stops the chain at once (no further {@code onUpdate}), then, after a window change in progress,
   * releases every key it holds ({@code u} only for keys no one else holds); the running callbacks
   * and stages get up to {@code CLOSE_TIMEOUT} (2 s) to finish, then are given up on with one
   * WARNING. Called on the chain callback thread (inside {@code onUpdate}, or the synchronous part
   * of {@code onUpdateAsync}) it does not wait for that call. A {@link #recenter} that had not
   * moved the window yet fails with {@code TradeSmartException}. Idempotent: later calls return a
   * copy of the first call's future.
   *
   * @return completes once the keys are released and the waits above are over
   */
  public CompletableFuture<Void> close() {
    CompletableFuture<Void> result = new CompletableFuture<>();
    if (!closing.compareAndSet(null, result)) {
      return Objects.requireNonNull(closing.get()).copy();
    }
    long deadline = time.nanoTime() + CLOSE_TIMEOUT_NANOS;
    Map<Long, CompletableFuture<Void>> waits = stopCallbacks();
    removeCurrent(waits); // never wait for ourselves
    core.stop();
    Runnable rest =
        () -> {
          Throwable failure = null;
          try {
            core.releaseHeld();
          } catch (Throwable e) { // an Error included: the future still completes
            failure = e;
          }
          int left = awaitCallbacks(time, waits.values(), deadline);
          if (left > 0) {
            log.warn(
                "{} live option chain onUpdate callback(s) still running 2.0s after close();"
                    + " abandoned",
                left);
          }
          if (failure != null) {
            result.completeExceptionally(failure);
          } else {
            result.complete(null);
          }
        };
    try {
      async.execute(rest);
    } catch (RejectedExecutionException e) {
      rest.run();
    }
    return result.copy();
  }

  private CompletableFuture<Void> later(Runnable work) {
    try {
      return CompletableFuture.runAsync(work, async);
    } catch (RejectedExecutionException e) {
      return CompletableFuture.failedFuture(e);
    }
  }

  private static Throwable unwrap(Throwable error) {
    Throwable current = error;
    while ((current instanceof CompletionException || current instanceof ExecutionException)
        && current.getCause() != null) {
      current = current.getCause();
    }
    return current;
  }

  @Override
  public String toString() {
    return "AsyncLiveOptionChain(" + core.describe() + ")";
  }
}
