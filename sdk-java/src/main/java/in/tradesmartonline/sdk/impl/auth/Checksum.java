package in.tradesmartonline.sdk.impl.auth;

import in.tradesmartonline.sdk.errors.ConfigurationException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import org.jspecify.annotations.Nullable;

/** The {@code GenAcsTok} checksum (sdk-behaviour.md §6.2). */
public final class Checksum {

  private Checksum() {}

  /**
   * The lowercase hex SHA-256 of the UTF-8 bytes of {@code appKey + secretKey + code} (plain
   * concatenation, no separators).
   *
   * @param appKey the App Key (the API Dashboard's App ID)
   * @param secretKey the Secret Key
   * @param code the single-use authorisation code
   * @return the checksum
   * @throws ConfigurationException when any part is empty; the message never shows a value
   */
  public static String compute(
      @Nullable String appKey, @Nullable String secretKey, @Nullable String code) {
    if (appKey == null
        || appKey.isEmpty()
        || secretKey == null
        || secretKey.isEmpty()
        || code == null
        || code.isEmpty()) {
      throw new ConfigurationException("app_key, secret_key and code must all be non-empty");
    }
    MessageDigest sha256;
    try {
      sha256 = MessageDigest.getInstance("SHA-256");
    } catch (NoSuchAlgorithmException e) {
      // Every Java platform must support SHA-256 (MessageDigest's documentation).
      throw new IllegalStateException("SHA-256 is not available");
    }
    byte[] digest = sha256.digest((appKey + secretKey + code).getBytes(StandardCharsets.UTF_8));
    return HexFormat.of().formatHex(digest);
  }
}
