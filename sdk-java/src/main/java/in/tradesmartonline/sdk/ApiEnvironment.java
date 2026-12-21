package in.tradesmartonline.sdk;

import org.jspecify.annotations.Nullable;

/**
 * The environment a client or stream talks to (sdk-behaviour.md §6.8): {@link #PRODUCTION}, the
 * live TradeSmart servers (the default), or {@link #SANDBOX}, TradeSmart's test server (UAT) with
 * its own login, variables and saved files. Select it with {@link
 * ClientConfig.Builder#apiEnvironment(ApiEnvironment)} or, for {@code fromEnv}, with the variable
 * {@code TRADESMART_ENVIRONMENT}.
 *
 * @since 2.3.0
 */
public enum ApiEnvironment {

  /** The live servers. */
  PRODUCTION("production"),

  /** TradeSmart's test server (UAT): not your live account. */
  SANDBOX("sandbox");

  private final String wire;

  ApiEnvironment(String wire) {
    this.wire = wire;
  }

  /**
   * The contract's word for this environment.
   *
   * @return {@code production} or {@code sandbox} (lower case)
   */
  public String wire() {
    return wire;
  }

  /**
   * The environment named by {@code text}, exactly (no trimming, no case folding).
   *
   * @param text {@code production} or {@code sandbox}
   * @return the environment, or {@code null} for any other text
   */
  public static @Nullable ApiEnvironment ofWire(@Nullable String text) {
    if ("production".equals(text)) {
      return PRODUCTION;
    }
    if ("sandbox".equals(text)) {
      return SANDBOX;
    }
    return null;
  }
}
