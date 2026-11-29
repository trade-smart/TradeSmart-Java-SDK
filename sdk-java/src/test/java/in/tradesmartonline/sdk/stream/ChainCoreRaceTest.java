package in.tradesmartonline.sdk.stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import in.tradesmartonline.sdk.analytics.ChainRow;
import in.tradesmartonline.sdk.enums.Exchange;
import in.tradesmartonline.sdk.impl.call.Scheduler;
import in.tradesmartonline.sdk.impl.instruments.RowCache;
import in.tradesmartonline.sdk.impl.log.CapturedLog;
import in.tradesmartonline.sdk.impl.log.SdkLog;
import in.tradesmartonline.sdk.impl.options.ChainContract;
import in.tradesmartonline.sdk.impl.options.ChainWindow;
import in.tradesmartonline.sdk.impl.stream.ChainFeed;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;

/**
 * {@link ChainCore} against a fake {@link ChainHost}, single-threaded: an acknowledgement that
 * arrives between a move's {@code acquire} and its window commit still produces its update.
 */
class ChainCoreRaceTest {

  private static final Instant NOW = Instant.parse("2026-11-18T09:15:00Z");

  /** The hosts' scheduler, shared and shut down after the class. */
  private static final Scheduler SCHEDULER = Scheduler.system("test-chain-host");

  private static final LocalDate EXPIRY = LocalDate.of(2026, 11, 24);

  @AfterAll
  static void shutDownScheduler() {
    SCHEDULER.shutdown();
  }

  /**
   * A host whose {@code acquire} feeds each new key at once (its ack arrives before the commit),
   * and whose {@code pending} runs the waiting rows straight away, as a marker would.
   */
  private static final class AckingHost implements ChainHost {
    final CapturedLog log = CapturedLog.create("tradesmart.stream");
    final Map<String, Map<String, String>> snapshots = new HashMap<>();
    final Set<String> held = new HashSet<>();
    final List<String> delivered = new ArrayList<>();
    @Nullable ChainCore chain;
    @Nullable ChainFeed feed;
    boolean deliveredToClient;
    boolean notifyInAcquire;
    boolean ackOnAcquire = true;
    @Nullable Error releaseError;

    @Override
    public SdkLog log() {
      return log.log();
    }

    @Override
    public void acquire(Object holder, Collection<String> keys) {
      held.addAll(keys);
      if (!ackOnAcquire) {
        return; // no ack yet: the test feeds the keys itself
      }
      ChainFeed f = feed;
      for (String key : keys) {
        snapshots.put(key, Map.of("lp", "7.00"));
        if (f != null) {
          f.touchline(
              key, snapshots.get(key), NOW, deliveredToClient); // the ack, before the commit
        }
        ChainCore c = chain;
        if (notifyInAcquire && c != null) {
          c.notifyDelivered(key); // the client's handlers ran, still before the commit
        }
      }
    }

    @Override
    public void release(Object holder, Collection<String> keys) {
      Error error = releaseError;
      if (error != null) {
        throw error;
      }
      held.removeAll(keys);
    }

    @Override
    public boolean isHeld(String key) {
      return held.contains(key);
    }

    @Override
    public Set<String> heldBy(Object holder) {
      return new HashSet<>(held);
    }

    @Override
    public @Nullable Map<String, String> snapshot(String key) {
      return snapshots.get(key);
    }

    @Override
    public RowCache.Index index(String exchange) {
      throw new UnsupportedOperationException("not read in this test");
    }

    @Override
    public Instant now() {
      return NOW;
    }

    @Override
    public long ticks() {
      return 0;
    }

    @Override
    public Scheduler scheduler() {
      return SCHEDULER; // one for the class: a sync chain never waits on it
    }

    @Override
    public void register(ChainCore core, ChainFeed chainFeed) {
      this.chain = core;
      this.feed = chainFeed;
    }

    @Override
    public void unregister(ChainCore core) {
      this.feed = null;
    }

    @Override
    public void drop(ChainCore core) {
      this.feed = null;
      held.clear();
    }

    @Override
    public void pending(ChainCore core) {
      for (ChainRow row : core.takePending()) {
        core.deliver(row);
      }
    }

    @Override
    public void receivePathError(Throwable error) {}

    @Override
    public Executor moves() {
      return Runnable::run;
    }
  }

  private static ChainWindow.Series series() {
    List<ChainContract> contracts = new ArrayList<>();
    for (int strike = 24900; strike <= 25100; strike += 50) {
      for (String type : List.of("CE", "PE")) {
        String token = (type.equals("CE") ? "1" : "2") + strike;
        contracts.add(
            new ChainContract(
                "NFO", token, "NIFTY" + strike + type, BigDecimal.valueOf(strike), type));
      }
    }
    return new ChainWindow.Series(EXPIRY, contracts);
  }

  private static ChainCore core(AckingHost host, boolean everyTick) {
    ChainCore.Arguments arguments =
        ChainCore.check(Exchange.NFO, "NIFTY", null, BigDecimal.valueOf(25000), 1, null, false);
    return new ChainCore(
        host,
        arguments,
        series(),
        row -> host.delivered.add(row.tradingsymbol() + ":" + row.lastPrice()),
        everyTick);
  }

  @Test
  void ackBetweenAcquireAndCommitStillGivesItsUpdate() {
    AckingHost host = new AckingHost();
    ChainCore chain = core(host, false);

    chain.start(BigDecimal.valueOf(25000)); // acquire feeds the acks, then the window commits

    assertThat(host.delivered)
        .containsExactlyInAnyOrder(
            "NIFTY25000CE:7.00", "NIFTY25000PE:7.00", "NIFTY25050CE:7.00", "NIFTY25050PE:7.00");
  }

  @Test
  void ackDeliveredToTheClientBeforeTheCommitStillGivesItsUpdate() {
    AckingHost host = new AckingHost();
    host.deliveredToClient = true; // the client holds the keys too
    host.notifyInAcquire = true;
    ChainCore chain = core(host, false);

    chain.start(BigDecimal.valueOf(25000));

    assertThat(host.delivered).hasSize(4).contains("NIFTY25000CE:7.00");
  }

  @Test
  void everyTickModeQueuesTicksTheClientAlsoGets() {
    AckingHost host = new AckingHost();
    host.deliveredToClient = true;
    ChainCore chain = core(host, true); // the async stream: the chain is fed on its own

    chain.start(BigDecimal.valueOf(25000));

    assertThat(host.delivered).hasSize(4);
  }

  private static ChainRow rowOf(List<ChainRow> rows, String tradingsymbol) {
    return rows.stream()
        .filter(r -> r.tradingsymbol().equals(tradingsymbol))
        .findFirst()
        .orElseThrow();
  }

  /**
   * The engine merges a tick into the stream's snapshot and then feeds the chain (both under its
   * lock); a reader of {@code rows()} or {@code snapshot()} does not take that lock and may land in
   * between. Its row must still be one tick's values with that tick's {@code updatedAt}, never the
   * next tick's prices with the previous tick's time.
   */
  @Test
  void aRowReadBetweenTheSnapshotUpdateAndTheFeedHasOneTicksValuesAndTime() {
    AckingHost host = new AckingHost();
    ChainCore chain = core(host, false);
    chain.start(BigDecimal.valueOf(25000)); // the acks: lp 7.00 at NOW
    ChainFeed feed = java.util.Objects.requireNonNull(host.feed);
    String key = "NFO|125000";
    Instant later = NOW.plusSeconds(60);

    host.snapshots.put(key, Map.of("lp", "8.00")); // the next tick, merged first
    ChainRow between = rowOf(chain.rows(), "NIFTY25000CE"); // the barrier: a reader here
    ChainRow inSnapshot = rowOf(chain.snapshot().rows(), "NIFTY25000CE");
    feed.touchline(key, host.snapshots.get(key), later, false); // then the feed of that tick
    ChainRow after = rowOf(chain.rows(), "NIFTY25000CE");

    for (ChainRow row : List.of(between, inSnapshot)) {
      assertThat(row.lastPrice()).isEqualByComparingTo("7.00");
      assertThat(row.updatedAt())
          .isEqualTo(NOW.atOffset(java.time.ZoneOffset.ofHoursMinutes(5, 30)));
    }
    assertThat(after.lastPrice()).isEqualByComparingTo("8.00");
    assertThat(after.updatedAt())
        .isEqualTo(later.atOffset(java.time.ZoneOffset.ofHoursMinutes(5, 30)));
  }

  /**
   * As above for a key's first tick: a reader between the snapshot update and the first feed sees
   * no values yet (not the tick's prices with no {@code updatedAt}).
   */
  @Test
  void aRowReadBetweenAKeysFirstSnapshotAndItsFirstFeedHasNoValuesYet() {
    AckingHost host = new AckingHost();
    host.ackOnAcquire = false; // no ack yet
    ChainCore chain = core(host, false);
    chain.start(BigDecimal.valueOf(25000));
    ChainFeed feed = java.util.Objects.requireNonNull(host.feed);
    String key = "NFO|125000";

    host.snapshots.put(key, Map.of("lp", "8.00")); // the first tick, merged first
    ChainRow between = rowOf(chain.rows(), "NIFTY25000CE"); // the barrier: a reader here
    List<String> missing = chain.snapshot().missing();
    feed.touchline(key, host.snapshots.get(key), NOW, false); // then the feed of that tick
    ChainRow after = rowOf(chain.rows(), "NIFTY25000CE");

    assertThat(between.lastPrice()).isNull();
    assertThat(between.updatedAt()).isNull();
    assertThat(missing).hasSize(4);
    assertThat(after.lastPrice()).isEqualByComparingTo("8.00");
    assertThat(after.updatedAt())
        .isEqualTo(NOW.atOffset(java.time.ZoneOffset.ofHoursMinutes(5, 30)));
  }

  /**
   * A depth message of a fed key changes the row's values (they come from the merged snapshot,
   * §9.9) but not its {@code updatedAt} (the last touchline message's instant).
   */
  @Test
  void aDepthMergeChangesTheValuesNotTheTime() {
    AckingHost host = new AckingHost();
    ChainCore chain = core(host, false);
    chain.start(BigDecimal.valueOf(25000));
    ChainFeed feed = java.util.Objects.requireNonNull(host.feed);

    feed.merged("NFO|125000", Map.of("lp", "7.00", "bp1", "6.95"));

    ChainRow row = rowOf(chain.rows(), "NIFTY25000CE");
    assertThat(row.bid()).isEqualByComparingTo("6.95");
    assertThat(row.updatedAt()).isEqualTo(NOW.atOffset(java.time.ZoneOffset.ofHoursMinutes(5, 30)));
  }

  @Test
  void asyncCloseCompletesWhenTheReleaseThrowsAnError() throws Exception {
    AckingHost host = new AckingHost();
    ChainCore.Arguments arguments =
        ChainCore.check(Exchange.NFO, "NIFTY", null, BigDecimal.valueOf(25000), 1, null, false);
    ExecutorService async =
        Executors.newSingleThreadExecutor(
            r -> {
              Thread thread = new Thread(r, "test-async");
              thread.setDaemon(true);
              return thread;
            });
    try {
      AsyncLiveOptionChain chain =
          new AsyncLiveOptionChain(host, arguments, series(), null, null, async);
      chain.core().start(BigDecimal.valueOf(25000));
      host.releaseError = new StackOverflowError("synthetic");

      CompletableFuture<Void> closed = chain.close();

      assertThatThrownBy(() -> closed.get(10, TimeUnit.SECONDS))
          .isInstanceOf(ExecutionException.class)
          .cause()
          .isInstanceOf(StackOverflowError.class);
    } finally {
      async.shutdownNow();
    }
  }
}
