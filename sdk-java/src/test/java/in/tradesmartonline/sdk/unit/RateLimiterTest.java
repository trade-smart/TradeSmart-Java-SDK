package in.tradesmartonline.sdk.unit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import in.tradesmartonline.sdk.ClientConfig;
import in.tradesmartonline.sdk.errors.RateLimitException;
import in.tradesmartonline.sdk.impl.call.RateLimiter;
import in.tradesmartonline.sdk.impl.call.Sleeper;
import in.tradesmartonline.sdk.support.FakeSleeper;
import in.tradesmartonline.sdk.support.MutableClock;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/**
 * The client-side rate limits (sdk-behaviour.md §3.4) and interruption
 * (docs/threads-and-cancellation.md).
 */
class RateLimiterTest {

  private static final String ORDERS = "orders";
  private static final Duration SECOND = Duration.ofSeconds(1);

  private final MutableClock clock = new MutableClock();
  private final Instant start = clock.instant();
  private final FakeSleeper sleeper = new FakeSleeper(clock);

  private RateLimiter limiter(ClientConfig config) {
    return new RateLimiter(config, clock, sleeper);
  }

  private static void times(int n, Runnable call) {
    for (int i = 0; i < n; i++) {
      call.run();
    }
  }

  // ---- the per-minute room check of placeSlicedOrder (§5.7; Python wait_for)

  private static final Duration MINUTE = Duration.ofSeconds(60);

  @Test
  void roomForNCallsIsNowWhenTheWindowHasThatManyFreeSlots() {
    RateLimiter limiter =
        limiter(
            ClientConfig.builder().orderRateLimitPerSecond(1).orderRateLimitPerMinute(5).build());
    times(2, () -> limiter.acquire(ORDERS, "PlaceOrder"));

    assertThat(limiter.waitFor(ORDERS, 3, MINUTE)).isEqualTo(Duration.ZERO);
  }

  @Test
  void roomWaitsUntilEnoughOfTheOldestCallsLeaveTheWindowAndRecordsNothing() {
    RateLimiter limiter =
        limiter(
            ClientConfig.builder().orderRateLimitPerSecond(1).orderRateLimitPerMinute(5).build());
    for (int i = 0; i < 4; i++) {
      limiter.acquire(ORDERS, "PlaceOrder");
      clock.advance(Duration.ofSeconds(10));
    }
    // now = start + 40 s; calls at 0, 10, 20, 30 s. Four slots needed: one is free, so the calls
    // at 0, 10 and 20 s must leave (the last of them at 80 s).
    assertThat(limiter.waitFor(ORDERS, 4, MINUTE)).isEqualTo(Duration.ofSeconds(40));
    assertThat(limiter.waitFor(ORDERS, 4, MINUTE)).isEqualTo(Duration.ofSeconds(40));
    // Nothing was recorded: the fifth slot is still free.
    limiter.acquire(ORDERS, "PlaceOrder");
    assertThat(sleeper.sleeps()).isEmpty();
  }

  @Test
  void roomForMoreCallsThanTheWindowAllowsIsNever() {
    RateLimiter limiter =
        limiter(
            ClientConfig.builder().orderRateLimitPerSecond(1).orderRateLimitPerMinute(5).build());
    assertThat(limiter.waitFor(ORDERS, 6, MINUTE)).isNull();
  }

  @Test
  void roomOfAnUnlimitedGroupIsNowAndAnUnknownWindowIsRefused() {
    RateLimiter limiter = limiter(ClientConfig.defaults());
    assertThat(limiter.waitFor(null, 1000, MINUTE)).isEqualTo(Duration.ZERO);
    assertThatThrownBy(() -> limiter.waitFor(ORDERS, 1, Duration.ofSeconds(5)))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void tenOrdersInOneSecondPassAndTheEleventhWaitsOneSecond() {
    RateLimiter limiter = limiter(ClientConfig.defaults());
    times(10, () -> limiter.acquire(ORDERS, "PlaceOrder"));
    assertThat(sleeper.sleeps()).isEmpty();

    limiter.acquire(ORDERS, "PlaceOrder");

    assertThat(sleeper.sleeps()).containsExactly(SECOND);
    assertThat(clock.instant()).isEqualTo(start.plus(SECOND));
  }

  @Test
  void theWaitEndsWhenTheOldestCallLeavesTheWindow() {
    RateLimiter limiter = limiter(ClientConfig.defaults());
    for (int i = 0; i < 10; i++) {
      limiter.acquire(ORDERS, "PlaceOrder");
      clock.advance(Duration.ofMillis(100));
    }
    clock.set(start.plusMillis(950));

    limiter.acquire(ORDERS, "PlaceOrder");

    assertThat(sleeper.sleeps()).containsExactly(Duration.ofMillis(50));
  }

  @Test
  void aCallExactlyOneWindowLaterPasses() {
    RateLimiter limiter = limiter(ClientConfig.defaults());
    times(10, () -> limiter.acquire(ORDERS, "PlaceOrder"));
    clock.advance(SECOND);

    limiter.acquire(ORDERS, "PlaceOrder");

    assertThat(sleeper.sleeps()).isEmpty();
  }

  @Test
  void sixHundredOrdersPerMinuteHoldAndTheRefusalRecordsNothing() {
    RateLimiter limiter =
        limiter(ClientConfig.builder().algoId("111111").orderRateLimitPerSecond(30).build());
    for (int i = 0; i < 600; i++) {
      limiter.acquire(ORDERS, "PlaceOrder");
      clock.advance(Duration.ofMillis(50));
    }
    assertThat(sleeper.sleeps()).isEmpty();
    assertThat(clock.instant()).isEqualTo(start.plusSeconds(30));

    RateLimitException e =
        catchThrowableOfType(RateLimitException.class, () -> limiter.acquire(ORDERS, "PlaceOrder"));

    assertThat(e).hasMessage("client-side rate limit for orders (600 per minute)");
    assertThat(e.retryAfter()).isEqualTo(Duration.ofSeconds(30));
    assertThat(e.httpStatus()).isNull();
    assertThat(e.endpoint()).isEqualTo("PlaceOrder");
    assertThat(sleeper.sleeps()).isEmpty();

    // Had the refused call been recorded, the 600-call window would now start at 0.05 s.
    clock.set(start.plusSeconds(60));
    limiter.acquire(ORDERS, "PlaceOrder");
    assertThat(sleeper.sleeps()).isEmpty();
  }

  @Test
  void theMinuteWindowIsWaitedForWhenTheMaxWaitAllowsIt() {
    RateLimiter limiter =
        limiter(
            ClientConfig.builder()
                .algoId("111111")
                .orderRateLimitPerSecond(30)
                .orderRateLimitMaxWait(60)
                .build());
    for (int i = 0; i < 600; i++) {
      limiter.acquire(ORDERS, "PlaceOrder");
      clock.advance(Duration.ofMillis(50));
    }

    limiter.acquire(ORDERS, "PlaceOrder");

    assertThat(sleeper.sleeps()).containsExactly(Duration.ofSeconds(30));
  }

  @Test
  void theOrderLimitsComeFromTheConfiguration() {
    RateLimiter limiter =
        limiter(
            ClientConfig.builder().orderRateLimitPerSecond(5).orderRateLimitPerMinute(7).build());
    times(5, () -> limiter.acquire(ORDERS, "PlaceMultiOrder"));
    assertThat(sleeper.sleeps()).isEmpty();
    times(2, () -> limiter.acquire(ORDERS, "PlaceMultiOrder"));
    assertThat(sleeper.sleeps()).containsExactly(SECOND);

    RateLimitException e =
        catchThrowableOfType(
            RateLimitException.class, () -> limiter.acquire(ORDERS, "PlaceMultiOrder"));
    assertThat(e).hasMessage("client-side rate limit for orders (7 per minute)");
    assertThat(e.retryAfter()).isEqualTo(Duration.ofSeconds(59));
    assertThat(e.endpoint()).isEqualTo("PlaceMultiOrder");
  }

  @Test
  void raiseModeThrowsAtOnceWithRetryAfter() {
    RateLimiter limiter = limiter(ClientConfig.builder().rateLimitMode("raise").build());
    times(10, () -> limiter.acquire(ORDERS, "PlaceOrder"));
    clock.advance(Duration.ofMillis(250));

    RateLimitException e =
        catchThrowableOfType(RateLimitException.class, () -> limiter.acquire(ORDERS, "PlaceOrder"));

    assertThat(e).hasMessage("client-side rate limit for orders (10 per second)");
    assertThat(e.retryAfter()).isEqualTo(Duration.ofMillis(750));
    assertThat(e.httpStatus()).isNull();
    assertThat(e.endpoint()).isEqualTo("PlaceOrder");
    assertThat(sleeper.sleeps()).isEmpty();
  }

  @Test
  void raiseModeAppliesToTheQuoteGroups() {
    RateLimiter limiter = limiter(ClientConfig.builder().rateLimitMode("raise").build());
    times(100, () -> limiter.acquire("quotes", "GetQuotes"));

    RateLimitException e =
        catchThrowableOfType(
            RateLimitException.class, () -> limiter.acquire("quotes", "GetQuotesMultiple"));

    assertThat(e).hasMessage("client-side rate limit for quotes (100 per second)");
    assertThat(e.endpoint()).isEqualTo("GetQuotesMultiple");
    assertThat(e.retryAfter()).isEqualTo(SECOND);
  }

  @Test
  void aMaxWaitOfZeroRefusesAnyOrderWait() {
    RateLimiter limiter = limiter(ClientConfig.builder().orderRateLimitMaxWait(0).build());
    times(10, () -> limiter.acquire(ORDERS, "PlaceOrder"));

    assertThatThrownBy(() -> limiter.acquire(ORDERS, "PlaceOrder"))
        .isInstanceOf(RateLimitException.class)
        .hasMessage("client-side rate limit for orders (10 per second)");
    assertThat(sleeper.sleeps()).isEmpty();
  }

  @Test
  void theOrderMaxWaitCapsTheTotalWaitOfOneCall() {
    RateLimiter limiter = limiter(ClientConfig.builder().orderRateLimitMaxWait(1.5).build());
    times(10, () -> limiter.acquire(ORDERS, "PlaceOrder"));
    AtomicBoolean once = new AtomicBoolean();
    // While the 11th call sleeps its 1 s, other callers take the 10 new slots.
    sleeper.during(
        requested -> {
          if (once.compareAndSet(false, true)) {
            times(10, () -> limiter.acquire(ORDERS, "PlaceOrder"));
          }
        });

    RateLimitException e =
        catchThrowableOfType(RateLimitException.class, () -> limiter.acquire(ORDERS, "PlaceOrder"));

    assertThat(sleeper.sleeps()).containsExactly(SECOND);
    assertThat(e.retryAfter()).isEqualTo(SECOND);
  }

  @Test
  void quotesWaitWithoutTheOrderCap() {
    RateLimiter limiter = limiter(ClientConfig.builder().orderRateLimitMaxWait(0).build());
    times(100, () -> limiter.acquire("quotes", "GetQuotes"));
    assertThat(sleeper.sleeps()).isEmpty();

    limiter.acquire("quotes", "GetQuotes");

    assertThat(sleeper.sleeps()).containsExactly(SECOND);
  }

  @Test
  void tpseriesWaitsWithoutTheOrderCap() {
    RateLimiter limiter = limiter(ClientConfig.builder().orderRateLimitMaxWait(0).build());
    times(100, () -> limiter.acquire("tpseries", "TPSeries"));
    assertThat(sleeper.sleeps()).isEmpty();

    limiter.acquire("tpseries", "TPSeries");

    assertThat(sleeper.sleeps()).containsExactly(SECOND);
  }

  @Test
  void tpseriesHoldFiveHundredPerMinuteAndRefuseTheNext() {
    RateLimiter limiter = limiter(ClientConfig.builder().rateLimitMode("raise").build());
    for (int second = 0; second < 5; second++) {
      times(100, () -> limiter.acquire("tpseries", "TPSeries"));
      clock.advance(SECOND);
    }
    assertThat(sleeper.sleeps()).isEmpty();

    RateLimitException e =
        catchThrowableOfType(
            RateLimitException.class, () -> limiter.acquire("tpseries", "TPSeries"));

    assertThat(e).hasMessage("client-side rate limit for tpseries (500 per minute)");
    assertThat(e.endpoint()).isEqualTo("TPSeries");
  }

  @Test
  void quotesHoldOneThousandPerMinute() {
    RateLimiter limiter = limiter(ClientConfig.defaults());
    for (int i = 0; i < 1000; i++) {
      limiter.acquire("quotes", "GetQuotes");
      clock.advance(Duration.ofMillis(10));
    }
    assertThat(sleeper.sleeps()).isEmpty();

    limiter.acquire("quotes", "GetQuotes");

    assertThat(sleeper.sleeps()).containsExactly(Duration.ofSeconds(50));
  }

  @Test
  void theGroupsAreIndependent() {
    RateLimiter limiter = limiter(ClientConfig.defaults());
    times(10, () -> limiter.acquire(ORDERS, "PlaceOrder"));
    times(100, () -> limiter.acquire("quotes", "GetQuotes"));
    times(100, () -> limiter.acquire("tpseries", "TPSeries"));

    assertThat(sleeper.sleeps()).isEmpty();
  }

  @Test
  void noGroupMeansNoLimit() {
    RateLimiter limiter = limiter(ClientConfig.builder().rateLimitMode("raise").build());
    times(1000, () -> limiter.acquire(null, "ModifyOrder"));
    assertThat(sleeper.sleeps()).isEmpty();
  }

  @Test
  void anUnknownGroupIsAProgrammingError() {
    RateLimiter limiter = limiter(ClientConfig.defaults());
    assertThatThrownBy(() -> limiter.acquire("place_order", "PlaceOrder"))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void anInterruptDuringTheWaitCancelsKeepsTheFlagAndConsumesNoSlot() throws Exception {
    CountDownLatch sleeping = new CountDownLatch(1);
    AtomicInteger sleeps = new AtomicInteger();
    // Blocks (for real) only on the first wait, after moving the clock to +30 s: a slot the
    // cancelled call took would be stamped there. Any later wait is a failure, not a sleep.
    Sleeper blocking =
        duration -> {
          if (sleeps.incrementAndGet() > 1) {
            throw new AssertionError("unexpected wait");
          }
          clock.advance(Duration.ofSeconds(30));
          sleeping.countDown();
          TimeUnit.NANOSECONDS.sleep(duration.toNanos());
        };
    // 10 per second and 10 per minute: a slot stamped at +30 s would still count at +60 s.
    // The 11th call waits 60 s (the minute window), within the max wait.
    RateLimiter limiter =
        new RateLimiter(
            ClientConfig.builder()
                .orderRateLimitPerSecond(10)
                .orderRateLimitPerMinute(10)
                .orderRateLimitMaxWait(120)
                .build(),
            clock,
            blocking);
    times(10, () -> limiter.acquire(ORDERS, "PlaceOrder"));

    AtomicReference<Throwable> thrown = new AtomicReference<>();
    AtomicBoolean flagAfterwards = new AtomicBoolean();
    Thread caller =
        new Thread(
            () -> {
              try {
                limiter.acquire(ORDERS, "PlaceOrder");
              } catch (Throwable t) {
                thrown.set(t);
              }
              flagAfterwards.set(Thread.interrupted());
            });
    caller.setDaemon(true);
    caller.start();
    assertThat(sleeping.await(10, TimeUnit.SECONDS)).isTrue();
    caller.interrupt();
    caller.join(10_000);

    assertThat(caller.isAlive()).isFalse();
    assertThat(thrown.get()).isInstanceOf(CancellationException.class);
    assertThat(flagAfterwards.get()).isTrue();

    // Now +60 s: the first 10 calls' minute has passed, so all 10 slots are free again.
    clock.advance(Duration.ofSeconds(30));
    assertThat(clock.instant()).isEqualTo(start.plusSeconds(60));
    times(10, () -> limiter.acquire(ORDERS, "PlaceOrder"));
    assertThat(sleeps.get()).isEqualTo(1);
  }

  @Test
  void theLockIsReleasedWhileACallerSleeps() {
    RateLimiter limiter = limiter(ClientConfig.defaults());
    times(10, () -> limiter.acquire(ORDERS, "PlaceOrder"));
    AtomicReference<Throwable> otherFailed = new AtomicReference<>();
    AtomicBoolean otherDone = new AtomicBoolean();
    AtomicBoolean once = new AtomicBoolean();
    // While the 11th call sleeps (the clock has already moved past its 1 s wait), another thread
    // takes a slot in the same group. A lock held across the sleep would block it.
    sleeper.during(
        requested -> {
          if (!once.compareAndSet(false, true)) {
            return;
          }
          Thread other =
              new Thread(
                  () -> {
                    try {
                      limiter.acquire(ORDERS, "PlaceOrder");
                      otherDone.set(true);
                    } catch (Throwable t) {
                      otherFailed.set(t);
                    }
                  });
          other.setDaemon(true);
          other.start();
          other.join(5_000);
          if (other.isAlive()) {
            throw new AssertionError("another thread was blocked while a caller slept");
          }
        });

    limiter.acquire(ORDERS, "PlaceOrder");

    assertThat(otherFailed.get()).isNull();
    assertThat(otherDone.get()).isTrue();
    assertThat(sleeper.sleeps()).containsExactly(SECOND);
  }

  @Test
  void anAlreadyInterruptedCallerIsCancelledBeforeTakingASlot() {
    RateLimiter limiter =
        limiter(
            ClientConfig.builder().orderRateLimitPerSecond(10).orderRateLimitPerMinute(10).build());

    Thread.currentThread().interrupt();
    try {
      assertThatThrownBy(() -> limiter.acquire(ORDERS, "PlaceOrder"))
          .isInstanceOf(CancellationException.class);
    } finally {
      assertThat(Thread.interrupted()).isTrue();
    }

    times(10, () -> limiter.acquire(ORDERS, "PlaceOrder"));
    assertThat(sleeper.sleeps()).isEmpty();
  }

  @Test
  void eightThreadsAtOnceInRaiseModeGetExactlyTheLimit() throws Exception {
    RateLimiter limiter = limiter(ClientConfig.builder().rateLimitMode("raise").build());
    AtomicInteger passed = new AtomicInteger();
    AtomicInteger refused = new AtomicInteger();
    runOnEightThreads(
        () -> {
          for (int i = 0; i < 20; i++) {
            try {
              limiter.acquire(ORDERS, "PlaceOrder");
              passed.incrementAndGet();
            } catch (RateLimitException e) {
              refused.incrementAndGet();
            }
          }
        });

    assertThat(passed.get()).isEqualTo(10);
    assertThat(refused.get()).isEqualTo(150);
  }

  @Test
  void eightThreadsWaitingNeverExceedTheRate() throws Exception {
    RateLimiter limiter = limiter(ClientConfig.builder().orderRateLimitMaxWait(600).build());
    List<Instant> recorded = Collections.synchronizedList(new ArrayList<>());
    runOnEightThreads(
        () -> {
          for (int i = 0; i < 5; i++) {
            limiter.acquire(ORDERS, "PlaceOrder");
            // The limiter's last clock read on this thread is the instant it recorded.
            recorded.add(clock.lastReadByThisThread());
          }
        });

    List<Instant> sorted = new ArrayList<>(recorded);
    Collections.sort(sorted);
    assertThat(sorted).hasSize(40);
    for (int i = 0; i + 10 < sorted.size(); i++) {
      assertThat(Duration.between(sorted.get(i), sorted.get(i + 10)))
          .as("calls %d and %d", i, i + 10)
          .isGreaterThanOrEqualTo(SECOND);
    }
  }

  @Test
  void theSystemSleeperSleepsAndIsInterruptible() throws Exception {
    long before = System.nanoTime();
    Sleeper.system().sleep(Duration.ofMillis(20));
    assertThat(System.nanoTime() - before).isGreaterThanOrEqualTo(20_000_000L);

    Thread.currentThread().interrupt();
    assertThatThrownBy(() -> Sleeper.system().sleep(Duration.ofSeconds(10)))
        .isInstanceOf(InterruptedException.class);
    assertThat(Thread.currentThread().isInterrupted()).isFalse();
  }

  @Test
  void theMonotonicClockNeverGoesBack() {
    Clock monotonic = RateLimiter.monotonicClock();
    Instant previous = monotonic.instant();
    for (int i = 0; i < 1000; i++) {
      Instant next = monotonic.instant();
      assertThat(next).isAfterOrEqualTo(previous);
      previous = next;
    }
  }

  private static void runOnEightThreads(Runnable work) throws Exception {
    ExecutorService pool = Executors.newFixedThreadPool(8);
    try {
      CyclicBarrier barrier = new CyclicBarrier(8);
      List<Future<?>> futures = new ArrayList<>();
      for (int t = 0; t < 8; t++) {
        futures.add(
            pool.submit(
                () -> {
                  barrier.await();
                  work.run();
                  return null;
                }));
      }
      for (Future<?> future : futures) {
        future.get(30, TimeUnit.SECONDS);
      }
    } finally {
      pool.shutdownNow();
    }
  }
}
