package in.tradesmartonline.sdk;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * A secret text value: an access token or a key (the contract's {@code secret str}). {@link
 * #toString()} is always {@code ***}; {@link #reveal()} returns the value; {@link #equals} runs in
 * constant time for values of the same length.
 *
 * @since 2.1.0
 */
public final class Secret {

  private final String value;

  private Secret(String value) {
    this.value = value;
  }

  /**
   * Wraps a secret value.
   *
   * @param value the value (not {@code null})
   * @return the secret
   */
  public static Secret of(String value) {
    return new Secret(Objects.requireNonNull(value, "value"));
  }

  /**
   * The secret value itself. Never log it or put it in a message.
   *
   * @return the value
   */
  public String reveal() {
    return value;
  }

  /** Equal when the values are equal (compared in constant time). */
  @Override
  public boolean equals(@Nullable Object other) {
    return other instanceof Secret that
        && MessageDigest.isEqual(
            value.getBytes(StandardCharsets.UTF_8), that.value.getBytes(StandardCharsets.UTF_8));
  }

  @Override
  public int hashCode() {
    return value.hashCode();
  }

  /** {@return {@code ***}, never the value} */
  @Override
  public String toString() {
    return "***";
  }
}
