package in.tradesmartonline.sdk.testing;

import java.time.Duration;
import java.util.Locale;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * One armed REST failure (sdk-behaviour.md §16 "REST drills"); build it with {@link Drills} and arm
 * it with {@link OfflineBroker#failNext(String, Drill)}. It fires once, on the next call of that
 * endpoint, at once (no test waits for a real timeout). Immutable.
 *
 * @since 2.1.0
 */
public final class Drill {

  /** What an armed drill does when its endpoint is called. */
  public enum Kind {
    /** {@code Not_Ok} with the drill's message as {@code emsg}. */
    REJECT,
    /** The call takes effect, then the client gets a read timeout. */
    TIMEOUT_AFTER_SEND,
    /** The connection fails before anything is sent; nothing takes effect or is recorded. */
    CONNECT_ERROR,
    /** HTTP 429 with a JSON {@code Not_Ok} body (assumed shape). */
    RATE_LIMIT,
    /** An HTTP server error: an HTML gateway page, or a JSON {@code Not_Ok} body. */
    SERVER_ERROR,
    /** A reply body that is not JSON. */
    BAD_BODY,
    /** {@code Not_Ok} "Session Expired". */
    SESSION_EXPIRED
  }

  private final Kind kind;
  private final String message;
  private final int status;
  private final @Nullable Duration retryAfter;
  private final boolean json;

  Drill(Kind kind, String message, int status, @Nullable Duration retryAfter, boolean json) {
    this.kind = Objects.requireNonNull(kind, "kind");
    this.message = Objects.requireNonNull(message, "message");
    this.status = status;
    this.retryAfter = retryAfter;
    this.json = json;
  }

  /** {@return what the drill does} */
  public Kind kind() {
    return kind;
  }

  /** {@return the {@code emsg} of a {@code REJECT} drill; empty for the others} */
  public String message() {
    return message;
  }

  /** {@return the HTTP status of a {@code SERVER_ERROR} drill; 0 for the others} */
  public int status() {
    return status;
  }

  /** {@return the {@code Retry-After} of a {@code RATE_LIMIT} drill, or {@code null}} */
  public @Nullable Duration retryAfter() {
    return retryAfter;
  }

  /** {@return whether a {@code SERVER_ERROR} drill sends a JSON {@code Not_Ok} body} */
  public boolean json() {
    return json;
  }

  @Override
  public String toString() {
    return "Drill(" + kind.name().toLowerCase(Locale.ROOT) + ")";
  }
}
