package in.tradesmartonline.sdk.impl.call;

import in.tradesmartonline.sdk.ClientConfig;
import in.tradesmartonline.sdk.errors.RateLimitException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.locks.ReentrantLock;
import org.jspecify.annotations.Nullable;

/**
 * The client-side rate limits of one client (sdk-behaviour.md §3.4): a sliding window per group,
 * shared by every thread that uses the client. Not API.
 *
 * <table>
 *   <caption>Groups (the names are the contract's rate groups)</caption>
 *   <tr><th>Group</th><th>Endpoints</th><th>Limits</th></tr>
 *   <tr><td>{@code orders}</td><td>{@code PlaceOrder}, {@code PlaceMultiOrder}, {@code
 *       ModifyOrder}, {@code CancelOrder}, {@code ExitSNOOrder}</td>
 *       <td>{@code order_rate_limit_per_second} / 1 s and {@code order_rate_limit_per_minute} /
 *       60 s</td></tr>
 *   <tr><td>{@code quotes}</td><td>{@code GetQuotes}, {@code GetQuotesMultiple}</td>
 *       <td>100 / 1 s and 1000 / 60 s</td></tr>
 *   <tr><td>{@code tpseries}</td><td>{@code TPSeries}</td><td>100 / 1 s and 500 / 60 s</td></tr>
 *   <tr><td>{@code option_chain}</td><td>{@code GetOptionChain}</td><td>5 / 1 s and 60 / 60 s
 *       (fixed, not a setting)</td></tr>
 * </table>
 *
 * <p>A call is recorded only when it is allowed. In {@code wait} mode the caller sleeps until the
 * window allows it; for the orders group the total wait of one call is capped at {@code
 * order_rate_limit_max_wait}, beyond which {@link RateLimitException} is thrown and nothing is
 * recorded. In {@code raise} mode the exception is thrown at once. The async client never sleeps
 * here: it takes a {@link Turn} and tries again from a timer. The lock is held only while the
 * window is checked, never while sleeping.
 *
 * <p>Interruption (docs/threads-and-cancellation.md): an interrupted caller, before or while
 * waiting, gets {@link CancellationException} with its interrupt flag set, and takes no slot.
 */
public final class RateLimiter {

  /** The orders group: the only one whose wait is capped. */
  private static final String ORDERS = "orders";

  private static final long SECOND = 1_000_000_000L;
  private static final long MINUTE = 60 * SECOND;

  private final Map<String, Group> groups;
  private final boolean raise;
  private final long ordersMaxWaitNanos;
  private final Clock clock;
  private final Sleeper sleeper;

  /**
   * A limiter for one client.
   *
   * @param config the order limits, the mode and the orders' maximum wait
   * @param clock the time source; use {@link #monotonicClock()} outside tests, since a wall clock
   *     that steps back would hold calls back
   * @param sleeper how to wait
   */
  public RateLimiter(ClientConfig config, Clock clock, Sleeper sleeper) {
    this.raise = "raise".equals(config.rateLimitMode());
    this.ordersMaxWaitNanos = RetryPolicy.nanos(config.orderRateLimitMaxWait());
    this.clock = clock;
    this.sleeper = sleeper;
    List<Window> quotes = List.of(new Window(100, SECOND), new Window(1000, MINUTE));
    List<Window> tpseries = List.of(new Window(100, SECOND), new Window(500, MINUTE));
    this.groups =
        Map.of(
            ORDERS,
            new Group(
                ORDERS,
                List.of(
                    new Window(config.orderRateLimitPerSecond(), SECOND),
                    new Window(config.orderRateLimitPerMinute(), MINUTE))),
            "quotes",
            new Group("quotes", quotes),
            "tpseries",
            new Group("tpseries", tpseries),
            "option_chain",
            new Group("option_chain", List.of(new Window(5, SECOND), new Window(60, MINUTE))));
  }

  /**
   * Takes a slot in {@code rateGroup}, waiting for it in {@code wait} mode. Called before every
   * attempt, retries included.
   *
   * @param rateGroup {@code orders}, {@code quotes}, {@code tpseries} or {@code option_chain};
   *     {@code null} for an endpoint without a limit (then this returns at once)
   * @param endpoint the endpoint name, such as {@code PlaceOrder}, for the exception
   * @throws RateLimitException in {@code raise} mode, or when an order would wait longer than
   *     {@code order_rate_limit_max_wait} in total; nothing is recorded
   * @throws CancellationException when the thread is interrupted before or while waiting; the
   *     interrupt flag stays set and nothing is recorded
   * @throws IllegalArgumentException for an unknown group
   */
  public void acquire(@Nullable String rateGroup, String endpoint) {
    if (rateGroup == null) {
      return;
    }
    Turn turn = turn(rateGroup, endpoint);
    while (true) {
      if (Thread.currentThread().isInterrupted()) {
        throw cancelled();
      }
      long wait = turn.tryTake();
      if (wait == 0) {
        return;
      }
      try {
        sleeper.sleep(Duration.ofNanos(wait));
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw cancelled();
      }
    }
  }

  /**
   * One call's turn at {@code rateGroup}'s limits, for a caller that never sleeps (the async client
   * re-tries from a timer): the same rules as {@link #acquire}, one check at a time.
   *
   * @param rateGroup the group, or {@code null} for an endpoint without a limit (every try then
   *     takes a slot at once)
   * @param endpoint the endpoint name, for the exception
   * @return the turn; one per attempt (the orders' wait cap counts from its first refusal)
   * @throws IllegalArgumentException for an unknown group
   */
  public Turn turn(@Nullable String rateGroup, String endpoint) {
    if (rateGroup == null) {
      return new Turn(null, false, endpoint);
    }
    Group group = groups.get(rateGroup);
    if (group == null) {
      throw new IllegalArgumentException("unknown rate limit group: " + rateGroup);
    }
    return new Turn(group, ORDERS.equals(rateGroup), endpoint);
  }

  /**
   * One call's tries at a group's limits. Not thread-safe: one caller at a time (a call's tries
   * follow each other).
   */
  public final class Turn {
    private final @Nullable Group group;
    private final boolean capped;
    private final String endpoint;
    private boolean refused;
    private long deadline;

    private Turn(@Nullable Group group, boolean capped, String endpoint) {
      this.group = group;
      this.capped = capped;
      this.endpoint = endpoint;
    }

    /**
     * Takes a slot now, or says how long to wait before the next try; records nothing then.
     *
     * @return zero when a slot was taken, else the nanoseconds to wait (positive)
     * @throws RateLimitException in {@code raise} mode, or when an order would wait longer than
     *     {@code order_rate_limit_max_wait} in total since its first refusal; nothing is recorded
     */
    public long tryTake() {
      Group g = group;
      if (g == null) {
        return 0;
      }
      Refusal refusal = g.tryAcquire(clock);
      if (refusal == null) {
        return 0;
      }
      if (!refused) {
        deadline = saturatedAdd(refusal.now(), ordersMaxWaitNanos);
        refused = true;
      }
      if (raise || (capped && refusal.waitNanos() > deadline - refusal.now())) {
        throw new RateLimitException(
            "client-side rate limit for " + g.name + refusal.window().describe(),
            endpoint,
            null,
            null,
            null,
            null,
            Duration.ofNanos(refusal.waitNanos()));
      }
      return refusal.waitNanos();
    }
  }

  /**
   * How long until {@code n} more calls fit the {@code window}-long limit of {@code rateGroup}
   * (sdk-behaviour.md §5.7: {@code placeSlicedOrder} checks the per-minute window before its first
   * slice; Python {@code RateLimiter.wait_for}). Read only: nothing is recorded and nothing waits.
   *
   * @param rateGroup the group; {@code null} for an endpoint without a limit (then zero)
   * @param n how many calls
   * @param window the length of one of the group's windows, such as 60 seconds
   * @return zero when they fit now, the wait otherwise, or {@code null} when {@code n} is more than
   *     the window allows (they never fit)
   * @throws IllegalArgumentException for an unknown group, or a window the group does not have
   */
  public @Nullable Duration waitFor(@Nullable String rateGroup, int n, Duration window) {
    if (rateGroup == null) {
      return Duration.ZERO;
    }
    Group group = groups.get(rateGroup);
    if (group == null) {
      throw new IllegalArgumentException("unknown rate limit group: " + rateGroup);
    }
    long windowNanos = window.toNanos();
    Window limit = null;
    for (Window w : group.windows) {
      if (w.nanos() == windowNanos) {
        limit = w;
        break;
      }
    }
    if (limit == null) {
      throw new IllegalArgumentException("no rate limit with a window of " + window);
    }
    if (n > limit.count()) {
      return null;
    }
    return Duration.ofNanos(group.waitFor(clock, n, limit));
  }

  /**
   * A clock that never steps back ({@link System#nanoTime()}), for the limiter outside tests. Its
   * instants count from an arbitrary origin and are not wall-clock times.
   *
   * @return the monotonic clock
   */
  public static Clock monotonicClock() {
    return MonotonicClock.INSTANCE;
  }

  private static CancellationException cancelled() {
    return new CancellationException("interrupted while waiting for the client-side rate limit");
  }

  private static long saturatedAdd(long a, long b) {
    long sum = a + b;
    // Overflow only when both have the same sign and the sum's sign differs.
    if (((a ^ sum) & (b ^ sum)) < 0) {
      return a < 0 ? Long.MIN_VALUE : Long.MAX_VALUE;
    }
    return sum;
  }

  private static long nanos(Instant instant) {
    return Math.addExact(Math.multiplyExact(instant.getEpochSecond(), SECOND), instant.getNano());
  }

  /** At most {@code count} calls in any {@code nanos}-long window. */
  private record Window(int count, long nanos) {
    /** The message suffix that names the window, such as {@code " (10 per second)"}. */
    String describe() {
      return " (" + count + " per " + (nanos == SECOND ? "second" : "minute") + ")";
    }
  }

  /** Why a call must wait: how long, which window refused, and when the check ran. */
  private record Refusal(long now, long waitNanos, Window window) {}

  /** One group: its windows and the instants of its most recent calls. */
  private static final class Group {
    private final String name;
    private final List<Window> windows;
    private final ReentrantLock lock = new ReentrantLock();
    // A ring of the most recent call instants (nanoseconds), as long as the largest window count.
    private final long[] stamps;
    private int next;
    private int size;

    Group(String name, List<Window> windows) {
      this.name = name;
      this.windows = windows;
      this.stamps = new long[windows.stream().mapToInt(Window::count).max().orElse(0)];
    }

    /**
     * Records a call now and returns {@code null}, or returns how long to wait (recording nothing).
     * Reads the clock once, under the lock, so the recorded instants are in order.
     */
    @Nullable Refusal tryAcquire(Clock clock) {
      lock.lock();
      try {
        long now = nanos(clock.instant());
        long wait = 0;
        Window refusing = null;
        for (Window window : windows) {
          if (size < window.count()) {
            continue;
          }
          long oldest = stamps[(next - window.count() + stamps.length) % stamps.length];
          if (now - oldest < window.nanos()) {
            long needed = oldest + window.nanos() - now;
            if (needed > wait) {
              wait = needed;
              refusing = window;
            }
          }
        }
        if (refusing != null) {
          return new Refusal(now, wait, refusing);
        }
        stamps[next] = now;
        next = (next + 1) % stamps.length;
        if (size < stamps.length) {
          size++;
        }
        return null;
      } finally {
        lock.unlock();
      }
    }

    /**
     * Nanoseconds until {@code n} (at most {@code window.count()}) more calls fit {@code window};
     * records nothing. Of the calls still inside the window, oldest first, the first {@code active
     * - (count - n)} must leave it.
     */
    long waitFor(Clock clock, int n, Window window) {
      lock.lock();
      try {
        long now = nanos(clock.instant());
        long[] active = new long[size];
        int count = 0;
        for (int i = 0; i < size; i++) {
          long stamp = stamps[(next - size + i + stamps.length) % stamps.length];
          if (now - stamp < window.nanos()) {
            active[count++] = stamp;
          }
        }
        int mustExpire = count - (window.count() - n);
        if (mustExpire <= 0) {
          return 0;
        }
        return Math.max(0, active[mustExpire - 1] + window.nanos() - now);
      } finally {
        lock.unlock();
      }
    }
  }

  /** {@link System#nanoTime()} as a {@link Clock}, counted from the first use. */
  private static final class MonotonicClock extends Clock {
    static final MonotonicClock INSTANCE = new MonotonicClock();
    private final long origin = System.nanoTime();

    @Override
    public Instant instant() {
      return Instant.EPOCH.plusNanos(System.nanoTime() - origin);
    }

    @Override
    public ZoneId getZone() {
      return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(ZoneId zone) {
      if (zone.equals(ZoneOffset.UTC)) {
        return this;
      }
      throw new UnsupportedOperationException("the monotonic clock has no time zone");
    }
  }
}
