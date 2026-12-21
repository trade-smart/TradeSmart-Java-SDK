package in.tradesmartonline.sdk;

import in.tradesmartonline.sdk.impl.call.ClientCore;

/**
 * Test access to the clients' package-private seams: a client wired to a test transport, clocks and
 * loggers, and the client's core (the call engine every method uses).
 */
@SuppressWarnings("exports") // the seams take and return internal types; tests only
public final class TestClients {

  private TestClients() {}

  /** A blocking client wired to {@code wiring}. */
  public static TradeSmart sync(
      String clientId, TradeSmart.Options options, ClientCore.Wiring wiring) {
    return new TradeSmart(clientId, options, wiring);
  }

  /** An async client wired to {@code wiring}. */
  public static AsyncTradeSmart async(
      String clientId, TradeSmart.Options options, ClientCore.Wiring wiring) {
    return new AsyncTradeSmart(clientId, options, wiring);
  }

  /**
   * A blocking client from the environment ({@code config.environment()}), wired to {@code wiring}.
   */
  public static TradeSmart fromEnv(ClientConfig config, ClientCore.Wiring wiring) {
    return new TradeSmart(ClientCore.fromEnv(config, false, wiring));
  }

  /** The core of a blocking client. */
  public static ClientCore core(TradeSmart client) {
    return client.core();
  }

  /** The core of an async client. */
  public static ClientCore core(AsyncTradeSmart client) {
    return client.core();
  }
}
