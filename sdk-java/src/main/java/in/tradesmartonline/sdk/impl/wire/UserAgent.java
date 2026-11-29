package in.tradesmartonline.sdk.impl.wire;

import in.tradesmartonline.sdk.ClientConfig;
import in.tradesmartonline.sdk.Version;

/**
 * The {@code User-Agent} sent on every request and on the WebSocket handshake (§3.1): the
 * configured {@code user_agent}, with the SDK token {@code tradesmart-java/<version>} appended
 * after a space unless it already contains it.
 */
public final class UserAgent {

  /** The SDK's own token, {@code tradesmart-java/<version>}. */
  static final String SDK_TOKEN = "tradesmart-java/" + Version.VERSION;

  private UserAgent() {}

  /**
   * The header value.
   *
   * @param config the client configuration
   * @return the configured user agent plus the SDK token
   */
  public static String of(ClientConfig config) {
    String configured = config.userAgent();
    return configured.contains(SDK_TOKEN) ? configured : (configured + " " + SDK_TOKEN).strip();
  }
}
