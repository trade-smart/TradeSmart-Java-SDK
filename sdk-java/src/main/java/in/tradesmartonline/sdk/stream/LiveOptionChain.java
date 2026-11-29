package in.tradesmartonline.sdk.stream;

import in.tradesmartonline.sdk.analytics.ChainRow;
import in.tradesmartonline.sdk.analytics.OptionChainSnapshot;
import in.tradesmartonline.sdk.impl.options.ChainWindow;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Objects;
import java.util.function.BiConsumer;
import org.jspecify.annotations.Nullable;

/**
 * One option series watched on a {@link TradeSmartStream} ({@link TradeSmartStream#optionChain};
 * sdk-behaviour.md §9.9): its contracts come from the script master, its prices and open interest
 * from touchline ticks. No REST request is sent, ever; the script-master download is the only HTTP
 * traffic.
 *
 * <p>The window is the {@code count} listed strikes at or below the centre's nearest listed strike
 * (the pivot, {@link #centre()}) and the {@code count} above it, each with its CE and PE. {@link
 * #rows()} and {@link #snapshot()} read the stream's latest merged values. {@code onUpdate(chain,
 * row)} runs on the {@code tradesmart-callbacks} thread like every other stream callback: after the
 * client's own {@code onTouchline} when the same tick also reaches the client; for a contract only
 * chains hold, its update is queued when the tick is read and, while the callbacks lag behind,
 * merged (only the latest row of each contract is passed on). Its exceptions are logged and passed
 * to {@code onError}; an {@link Error} stops the stream. A first window or automatic recentre
 * refused by the subscription limit passes the {@code SubscriptionLimitException} to {@code
 * onError}.
 *
 * <p>{@link #close()} (also by try-with-resources) releases every key the chain holds; {@link
 * TradeSmartStream#stop()} closes the stream's chains without sending {@code u}. A closed chain
 * still reads its last values. Thread-safe; {@link #recenter} and {@link #close} also work inside a
 * stream callback.
 *
 * @since 2.1.0
 */
public final class LiveOptionChain implements AutoCloseable {

  /**
   * The options of {@link TradeSmartStream#optionChain}: at least a strike or an underlying.
   * Checked by the factory, before anything is downloaded or subscribed.
   */
  public static final class Options {
    private final @Nullable LocalDate expiry;
    private final @Nullable Object strike;
    private final int count;
    private final @Nullable Object underlying;
    private final boolean autoRecenter;
    private final @Nullable BiConsumer<LiveOptionChain, ChainRow> onUpdate;

    private Options(Builder builder) {
      this.expiry = builder.expiry;
      this.strike = builder.strike;
      this.count = builder.count;
      this.underlying = builder.underlying;
      this.autoRecenter = builder.autoRecenter;
      this.onUpdate = builder.onUpdate;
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

    @Nullable BiConsumer<LiveOptionChain, ChainRow> onUpdate() {
      return onUpdate;
    }

    @Override
    public String toString() {
      return "LiveOptionChain.Options(expiry="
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
          + (onUpdate != null)
          + ")";
    }

    /** Builds {@link Options}. */
    public static final class Builder {
      private @Nullable LocalDate expiry;
      private @Nullable Object strike;
      private int count = ChainCore.DEFAULT_COUNT;
      private @Nullable Object underlying;
      private boolean autoRecenter;
      private @Nullable BiConsumer<LiveOptionChain, ChainRow> onUpdate;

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
       * The centre as decimal text (checked by the factory: not a finite decimal is {@code
       * IllegalArgumentException}).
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
       * Called with the chain and the changed row after each merged tick of one of its contracts,
       * on the {@code tradesmart-callbacks} thread.
       *
       * @param value the callback, or {@code null}
       * @return this builder
       */
      public Builder onUpdate(@Nullable BiConsumer<LiveOptionChain, ChainRow> value) {
        this.onUpdate = value;
        return this;
      }

      /** {@return the options} */
      public Options build() {
        return new Options(this);
      }
    }
  }

  private final ChainCore core;

  /** A chain over {@code series}; {@link #core()}'s {@code start} makes it live. */
  LiveOptionChain(
      ChainHost host,
      ChainCore.Arguments arguments,
      ChainWindow.Series series,
      @Nullable BiConsumer<LiveOptionChain, ChainRow> onUpdate) {
    this.core =
        new ChainCore(
            host, arguments, series, onUpdate == null ? null : row -> notify(onUpdate, row));
  }

  private void notify(BiConsumer<LiveOptionChain, ChainRow> onUpdate, ChainRow row) {
    onUpdate.accept(this, row);
  }

  ChainCore core() {
    return core;
  }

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

  /** {@return whether {@link #close()} was called or the stream stopped} */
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

  /**
   * Moves the window to {@code strike}'s nearest listed strike. It first reads the current script
   * master (the same download, refresh and cache as the chain's creation), so strikes listed since
   * then are used; new contracts are subscribed first, dropped ones released after, and contracts
   * in both windows keep their values. Blocks until done.
   *
   * @param strike the new centre
   * @throws IllegalArgumentException when the expiry is no longer listed (the chain is unchanged)
   * @throws in.tradesmartonline.sdk.errors.SubscriptionLimitException beyond 1000 subscriptions
   *     (unchanged)
   * @throws in.tradesmartonline.sdk.errors.TradeSmartException once the chain is closed, or the
   *     script-master download's error (unchanged)
   */
  public void recenter(BigDecimal strike) {
    core.recenter(Objects.requireNonNull(strike, "strike"));
  }

  /**
   * As {@link #recenter(BigDecimal)} with decimal text.
   *
   * @param strike the new centre
   * @throws IllegalArgumentException when it is not a finite decimal
   */
  public void recenter(String strike) {
    core.recenter(ChainCore.decimal(Objects.requireNonNull(strike, "strike"), "strike"));
  }

  /**
   * As {@link #recenter(BigDecimal)} with a whole number.
   *
   * @param strike the new centre
   */
  public void recenter(long strike) {
    core.recenter(BigDecimal.valueOf(strike));
  }

  /**
   * Stops the chain at once (no further {@code onUpdate}), then, after a window change in progress,
   * releases every key it holds ({@code u} only for keys no one else holds). Idempotent; also
   * inside {@code onUpdate}. A {@link #recenter} that had not moved the window yet fails with
   * {@code TradeSmartException}.
   */
  @Override
  public void close() {
    core.close();
  }

  @Override
  public String toString() {
    return "LiveOptionChain(" + core.describe() + ")";
  }
}
