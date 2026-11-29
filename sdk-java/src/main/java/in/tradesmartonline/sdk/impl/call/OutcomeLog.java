package in.tradesmartonline.sdk.impl.call;

import in.tradesmartonline.sdk.errors.OrderStatusUnknownException;
import in.tradesmartonline.sdk.errors.TradeSmartException;
import in.tradesmartonline.sdk.impl.log.SdkLog;
import in.tradesmartonline.sdk.impl.types.Whitespace;
import in.tradesmartonline.sdk.impl.wire.RequestNames;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/**
 * The order outcome log (sdk-behaviour.md §5.6; logger {@code tradesmart.orders}). Not API.
 *
 * <p>Only the order endpoints are logged, by name, also through {@code request()}: the
 * state-changing names of {@code RequestNames} ({@code PlaceOrder}, {@code PlaceMultiOrder}, {@code
 * ModifyOrder}, {@code CancelOrder}, {@code ExitSNOOrder}, the GTT, OCO and iceberg writes) except
 * {@code GenAcsTok}; not another endpoint a caller marks state-changing. A line names the endpoint,
 * one of four words, the id (the acknowledged field, {@code al_id}, for the writes that have one;
 * else {@code order_id}) and the time: never a payload, price, symbol or token.
 */
public final class OutcomeLog {

  /** The result words, decided in this order: accepted, unknown, not_sent, rejected. */
  public enum Outcome {
    /** The call returned: an {@code Ok} acknowledgement. */
    ACCEPTED("accepted"),
    /** {@code OrderStatusUnknownException}, or an interruption after sending. */
    UNKNOWN("unknown"),
    /** The request provably never reached the server. */
    NOT_SENT("not_sent"),
    /** Any other SDK error after the request was sent. */
    REJECTED("rejected");

    private final String word;

    Outcome(String word) {
      this.word = word;
    }

    /**
     * The word in the line.
     *
     * @return such as {@code not_sent}
     */
    public String word() {
      return word;
    }
  }

  /** The state-changing name that is not an order: a login. */
  private static final String GEN_ACS_TOK = "GenAcsTok";

  /** The id key of every line whose endpoint acknowledges no alert id. */
  private static final String ORDER_ID = "order_id";

  /** The payload key that holds the order id when the acknowledgement has none. */
  private static final String NORENORDNO = "norenordno";

  private static final double NANOS_PER_MILLI = 1_000_000.0;

  private final SdkLog log;

  /**
   * An outcome log writing to {@code log}.
   *
   * @param log the {@code tradesmart.orders} logger
   */
  public OutcomeLog(SdkLog log) {
    this.log = log;
  }

  /**
   * The logger the lines go to.
   *
   * @return {@code tradesmart.orders}
   */
  SdkLog log() {
    return log;
  }

  /**
   * Whether {@code endpoint}'s outcome is logged: every name the safety rules know as
   * state-changing ({@link RequestNames#isStateChanging}) except {@code GenAcsTok}, which is not an
   * order. By name only: another endpoint marked state-changing by a caller gets no line.
   *
   * @param endpoint a canonical endpoint name
   * @return true for the order endpoints
   */
  public static boolean isLogged(String endpoint) {
    return RequestNames.isStateChanging(endpoint) && !GEN_ACS_TOK.equals(endpoint);
  }

  /**
   * The id key of the endpoint's lines: the field its acknowledgement must carry ({@code al_id} for
   * the GTT and OCO writes, {@link SuccessWords#ackField}), else {@code order_id}.
   */
  private static String idKey(String endpoint) {
    String ackField = SuccessWords.ackField(endpoint);
    return ackField != null ? ackField : ORDER_ID;
  }

  /**
   * The word for a failed call: {@code unknown} for {@link OrderStatusUnknownException} whatever
   * the send progress, else {@code not_sent} when nothing reached the server, else {@code
   * rejected}.
   *
   * @param error the SDK exception the call ends with
   * @param sent whether the request may have reached the server
   * @return the word
   */
  public static Outcome outcomeOf(TradeSmartException error, boolean sent) {
    if (error instanceof OrderStatusUnknownException) {
      return Outcome.UNKNOWN;
    }
    return sent ? Outcome.REJECTED : Outcome.NOT_SENT;
  }

  /**
   * The id a line names: the acknowledgement's id when it is a non-blank string (stripped), else
   * the payload's {@code norenordno} ({@code al_id} for the GTT and OCO writes) when not empty,
   * else {@code -}.
   *
   * @param endpoint the canonical endpoint name
   * @param payload the wire payload
   * @param ackId the acknowledged id, or {@code null}
   * @return the id text
   */
  public static String id(String endpoint, Map<String, ?> payload, @Nullable Object ackId) {
    if (ackId instanceof String text && !Whitespace.isBlank(text)) {
      return Whitespace.strip(text);
    }
    String ackField = SuccessWords.ackField(endpoint);
    Object fromPayload = payload.get(ackField != null ? ackField : NORENORDNO);
    return fromPayload instanceof String text && !text.isEmpty() ? text : "-";
  }

  /**
   * One INFO line: {@code <Endpoint> <word> order_id=<id> in <ms> ms} ({@code al_id=} for the GTT
   * writes).
   *
   * @param endpoint the canonical endpoint name
   * @param outcome the word
   * @param id the id ({@link #id})
   * @param elapsedNanos the time the line reports
   */
  public void log(String endpoint, Outcome outcome, String id, long elapsedNanos) {
    log.info(
        "{} {} {}={} in {} ms",
        endpoint,
        outcome.word(),
        idKey(endpoint),
        id,
        Math.round(Math.max(0, elapsedNanos) / NANOS_PER_MILLI));
  }

  /**
   * A failed call's line; {@link OrderStatusUnknownException} adds its WARNING ({@code <Endpoint>:
   * order status unknown; check orders() before acting}). {@code not_sent} has no WARNING.
   *
   * @param endpoint the canonical endpoint name
   * @param error the SDK exception the call ends with
   * @param sent whether the request may have reached the server
   * @param id the id ({@link #id})
   * @param elapsedNanos the time since the call started
   */
  public void failure(
      String endpoint, TradeSmartException error, boolean sent, String id, long elapsedNanos) {
    Outcome outcome = outcomeOf(error, sent);
    log(endpoint, outcome, id, elapsedNanos);
    if (outcome == Outcome.UNKNOWN) {
      log.warn(
          "{}: order status unknown; check {} before acting",
          endpoint,
          SuccessWords.checkHint(endpoint));
    }
  }

  /**
   * An interruption after the request was handed to the HTTP client (a cancelled future, an
   * interrupted thread, any non-SDK error): {@code unknown} plus the WARNING {@code <Endpoint>:
   * outcome unknown - check orders()} ({@code pending_gtts()} for the GTT and OCO writes).
   *
   * @param endpoint the canonical endpoint name
   * @param id the id ({@link #id})
   * @param elapsedNanos the time the line reports
   */
  public void interrupted(String endpoint, String id, long elapsedNanos) {
    log(endpoint, Outcome.UNKNOWN, id, elapsedNanos);
    log.warn("{}: outcome unknown - check {}", endpoint, SuccessWords.checkHint(endpoint));
  }
}
