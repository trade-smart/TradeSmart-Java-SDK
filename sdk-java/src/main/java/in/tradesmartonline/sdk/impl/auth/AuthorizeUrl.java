package in.tradesmartonline.sdk.impl.auth;

import in.tradesmartonline.sdk.ClientConfig;
import in.tradesmartonline.sdk.errors.ConfigurationException;
import java.nio.charset.StandardCharsets;
import org.jspecify.annotations.Nullable;

/** The authorize URL the user opens in a browser (sdk-behaviour.md §6.1). */
public final class AuthorizeUrl {

  private static final char[] HEX = "0123456789ABCDEF".toCharArray();

  private AuthorizeUrl() {}

  /**
   * {@code <authorize_url>?client_id=<app key>}, the App Key percent-encoded: every byte of its
   * UTF-8 form except the unreserved characters {@code A-Z a-z 0-9 - . _ ~} (as Python's {@code
   * quote(app_key, safe="")}).
   *
   * @param config the configuration holding {@code authorize_url}
   * @param appKey the App Key
   * @return the URL
   * @throws ConfigurationException when the App Key is empty
   */
  public static String build(ClientConfig config, @Nullable String appKey) {
    if (appKey == null || appKey.isEmpty()) {
      throw new ConfigurationException("app_key must not be empty");
    }
    return config.authorizeUrl() + "?client_id=" + percentEncode(appKey);
  }

  private static String percentEncode(String text) {
    StringBuilder out = new StringBuilder();
    for (byte b : text.getBytes(StandardCharsets.UTF_8)) {
      int c = b & 0xff;
      if ((c >= 'A' && c <= 'Z')
          || (c >= 'a' && c <= 'z')
          || (c >= '0' && c <= '9')
          || c == '-'
          || c == '.'
          || c == '_'
          || c == '~') {
        out.append((char) c);
      } else {
        out.append('%').append(HEX[c >> 4]).append(HEX[c & 0xf]);
      }
    }
    return out.toString();
  }
}
