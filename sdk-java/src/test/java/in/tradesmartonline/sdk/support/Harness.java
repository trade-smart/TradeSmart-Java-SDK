package in.tradesmartonline.sdk.support;

import in.tradesmartonline.sdk.impl.call.ClientCore;
import in.tradesmartonline.sdk.impl.call.Sleeper;
import in.tradesmartonline.sdk.impl.log.CapturedLog;
import java.time.Clock;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Everything a client test wires in instead of the real thing: the in-memory transport, a frozen
 * rate-limiter clock with a sleeper that never sleeps (conformance README: "the limiter clock is
 * frozen while the prior orders and the call run"; read retries with "an instant back-off"), the
 * system wall clock (token expiry) and capturing loggers. Mutable fields may be replaced before
 * {@link #wiring()} is called.
 */
public final class Harness {

  private static final Pattern TIME = Pattern.compile(" in \\d+ ms$");

  /** The transport every request reaches. */
  public final InMemoryTransport transport = new InMemoryTransport();

  /** {@code tradesmart.orders}: the outcome lines. */
  public final CapturedLog orders = CapturedLog.create("tradesmart.orders");

  /** {@code tradesmart.transport}. */
  public final CapturedLog transportLog = CapturedLog.create("tradesmart.transport");

  /** {@code tradesmart}. */
  public final CapturedLog root = CapturedLog.create("tradesmart");

  /** The rate limiter's clock: stands still unless a sleep moves it. */
  public final MutableClock limiterClock = new MutableClock();

  /** How the client waits (rate limit, back-off). */
  public Sleeper sleeper = new FakeSleeper(limiterClock);

  /** The clock token expiry is checked against. */
  public Clock wallClock = Clock.systemUTC();

  /**
   * The wiring for a test client. The async client's timers wait through {@link #sleeper} too
   * ({@link SleeperTimer}), so both clients see the same time. A test that builds its own async
   * {@code ClientCore.Wiring} (the 7- or 8-argument constructor) gets the real timer, whose time
   * does not move a frozen {@link #limiterClock}: it must add {@code .withTimer(new
   * SleeperTimer(sleeper))} (or a fake-time scheduler whose clock the limiter reads) whenever its
   * async calls can wait.
   */
  public ClientCore.Wiring wiring() {
    return new ClientCore.Wiring(
            transport,
            wallClock,
            limiterClock,
            sleeper,
            orders.log(),
            transportLog.log(),
            root.log())
        .withTimer(new SleeperTimer(sleeper));
  }

  /**
   * The INFO outcome lines without their time ({@code " in <ms> ms"}), each checked to end with
   * one.
   */
  public List<String> outcomeLines() {
    return orders.messages("INFO").stream()
        .map(
            line -> {
              if (!TIME.matcher(line).find()) {
                throw new AssertionError("outcome line without its time: " + line);
              }
              return TIME.matcher(line).replaceFirst("");
            })
        .toList();
  }

  /** The WARNING lines of {@code tradesmart.orders}. */
  public List<String> outcomeWarnings() {
    return orders.messages("WARN");
  }
}
