package in.tradesmartonline.sdk.testing;

import in.tradesmartonline.sdk.ClientConfig;
import in.tradesmartonline.sdk.TradeSmart;
import in.tradesmartonline.sdk.impl.call.Sleeper;
import in.tradesmartonline.sdk.impl.testing.BrokerState;
import java.time.Clock;

/**
 * Test access to an offline broker's internals: its state (the stream seam), and a client whose
 * rate-limit clock the test holds.
 */
@SuppressWarnings("exports") // takes and returns internal types; tests only
public final class OfflineBrokerAccess {

  private OfflineBrokerAccess() {}

  /** The state behind {@code broker}. */
  public static BrokerState state(OfflineBroker broker) {
    return broker.state();
  }

  /**
   * {@code broker.client(config)}, built the same way, except that its rate limiter reads {@code
   * limiterClock} and waits through {@code sleeper}: the test, not the machine's speed, decides
   * when a second has passed (Python's tests do the same with the client transport's {@code
   * use_time}). The caller closes it.
   */
  public static TradeSmart client(
      OfflineBroker broker, ClientConfig config, Clock limiterClock, Sleeper sleeper) {
    return broker.client(config, limiterClock, sleeper);
  }
}
