package in.tradesmartonline.sdk.impl.auth;

import in.tradesmartonline.sdk.Secret;
import org.jspecify.annotations.Nullable;

/**
 * The keys saved for one client id in the saved-keys file (sdk-behaviour.md §6.7); either may be
 * {@code null} (not saved). {@link #toString()} never shows them.
 *
 * @param appKey the App Key, or {@code null}
 * @param secretKey the Secret key, or {@code null}
 */
public record SavedKeys(@Nullable String appKey, @Nullable Secret secretKey) {

  /** {@return the keys shown as {@code ***} (or {@code null} when not saved)} */
  @Override
  public String toString() {
    return "SavedKeys[appKey="
        + (appKey == null ? "null" : "***")
        + ", secretKey="
        + (secretKey == null ? "null" : "***")
        + "]";
  }
}
