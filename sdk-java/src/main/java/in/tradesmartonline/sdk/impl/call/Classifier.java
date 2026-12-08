package in.tradesmartonline.sdk.impl.call;

import in.tradesmartonline.sdk.Rejections;
import in.tradesmartonline.sdk.errors.APIException;
import in.tradesmartonline.sdk.errors.AuthenticationException;
import in.tradesmartonline.sdk.errors.NotFoundException;
import in.tradesmartonline.sdk.errors.OrderRejectedException;
import in.tradesmartonline.sdk.errors.OrderStatusUnknownException;
import in.tradesmartonline.sdk.errors.PriceBandException;
import in.tradesmartonline.sdk.errors.RateLimitException;
import in.tradesmartonline.sdk.errors.ResponseParseException;
import in.tradesmartonline.sdk.errors.ServerException;
import in.tradesmartonline.sdk.errors.TradeSmartException;
import in.tradesmartonline.sdk.impl.json.JsonParseException;
import in.tradesmartonline.sdk.impl.json.JsonReader;
import in.tradesmartonline.sdk.impl.log.ServerText;
import in.tradesmartonline.sdk.impl.types.Whitespace;
import in.tradesmartonline.sdk.params.Expect;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * Response classification (sdk-behaviour.md §4.2, §4.2.1, §4.3), the sans-IO part shared by both
 * clients. Not API.
 *
 * <p>The body is parsed whatever the HTTP status; {@code stat} and {@code emsg} decide. On a
 * state-changing call a body that neither confirms nor definitely rejects the request is an {@link
 * OrderStatusUnknownException}, never a success or a rejection. Errors never chain the parser's
 * exception (its message could hold body text).
 */
public final class Classifier {

  /** The outcome of {@link #classify}. */
  public sealed interface Classified permits Ok, Empty, Failed {}

  /**
   * A success: the parsed body.
   *
   * @param body a {@code Map<String, Object>} or a {@code List<Object>} as {@link JsonReader} gives
   *     it
   */
  public record Ok(Object body) implements Classified {}

  /** The empty signal: a {@code Not_Ok} "no data" reply on an endpoint that allows empty. */
  public record Empty() implements Classified {}

  /**
   * A failure.
   *
   * @param error the exception to throw
   */
  public record Failed(TradeSmartException error) implements Classified {}

  /**
   * A response body parsed once ({@link #parse}): what {@link #classify} reads and what the DEBUG
   * response line takes its {@code stat} from.
   *
   * @param text the body as text
   * @param json whether the text is valid JSON (a body too deep to parse counts as not valid)
   * @param data the parsed value when {@code json} (a {@code Map}, a {@code List}, a scalar or
   *     {@code null}); {@code null} otherwise
   */
  public record Body(String text, boolean json, @Nullable Object data) {

    /**
     * The {@code stat} word.
     *
     * @return the top-level {@code stat} when the body is a JSON object whose {@code stat} is a
     *     string, else {@code null}
     */
    public @Nullable String stat() {
      return data instanceof Map<?, ?> object && object.get("stat") instanceof String word
          ? word
          : null;
    }
  }

  /**
   * Parses a body once.
   *
   * @param text the body as text
   * @return the parsed body, or one marked not JSON
   */
  public static Body parse(String text) {
    try {
      return new Body(text, true, JsonReader.parse(text));
    } catch (JsonParseException e) {
      return new Body(text, false, null);
    }
  }

  // Python re.IGNORECASE on a str pattern; UNICODE_CASE makes the dotless and dotted i, the long s
  // and the Kelvin sign match i, s and k as Python does.
  private static final Pattern AUTH_EMSG =
      Pattern.compile(
          "session expired|invalid access token|invalid session|invalid user id|invalid acct id",
          Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);

  private static final String NOT_OK = "Not_Ok";
  private static final String ICEBERG_FAILURE = "false";
  private static final List<String> EMSG_KEYS = List.of("emsg");
  private static final List<String> ICEBERG_REASON_KEYS = List.of("rejreason", "emsg");

  /** The endpoints whose price-band refusal is a {@link PriceBandException} (§4.2.2). */
  private static final Set<String> PRICE_BAND_ENDPOINTS =
      Set.of("PlaceOrder", "PlaceMultiOrder", "ModifyOrder", "ExitSNOOrder");

  private Classifier() {}

  /**
   * Classifies a body on an endpoint that never allows empty, with no {@code Retry-After} put on a
   * {@link RateLimitException}. For a body without response headers (the vectors); the call path,
   * {@code request()} included, uses the full form with the parsed {@code Retry-After}.
   *
   * @see #classify(String, int, String, boolean, Expect, boolean, Duration)
   */
  public static Classified classify(
      String endpoint, int httpStatus, String bodyText, boolean stateChanging, Expect expect) {
    return classify(endpoint, httpStatus, bodyText, stateChanging, expect, false, null);
  }

  /**
   * Classifies one response (§4.2, rows 1 to 18, with the success words of §4.2.1).
   *
   * @param endpoint the canonical endpoint name, such as {@code PlaceGTTOrder}
   * @param httpStatus the HTTP status (a 3xx is classified like a 2xx)
   * @param bodyText the response body as text
   * @param stateChanging whether the call is never retried (an ambiguous answer is unknown)
   * @param expect the shape the caller asked for
   * @param allowEmpty whether a {@code Not_Ok} "no data" reply (or a bare {@code []}) is an empty
   *     list (§4.3); ignored on the GTT, OCO and iceberg writes
   * @param retryAfter a finite {@code Retry-After} from the response headers, put on a {@link
   *     RateLimitException}
   * @return the parsed body, the empty signal, or the exception to throw
   */
  public static Classified classify(
      String endpoint,
      int httpStatus,
      String bodyText,
      boolean stateChanging,
      Expect expect,
      boolean allowEmpty,
      @Nullable Duration retryAfter) {
    return classify(
        endpoint, httpStatus, parse(bodyText), stateChanging, expect, allowEmpty, retryAfter);
  }

  /**
   * Classifies one response already parsed by {@link #parse} (the call path parses each body once).
   *
   * @param endpoint the canonical endpoint name
   * @param httpStatus the HTTP status
   * @param body the parsed body
   * @param stateChanging whether the call is never retried
   * @param expect the shape the caller asked for
   * @param allowEmpty whether a "no data" reply is an empty list
   * @param retryAfter a finite {@code Retry-After}, put on a {@link RateLimitException}
   * @return the parsed body, the empty signal, or the exception to throw
   * @see #classify(String, int, String, boolean, Expect, boolean, Duration)
   */
  public static Classified classify(
      String endpoint,
      int httpStatus,
      Body body,
      boolean stateChanging,
      Expect expect,
      boolean allowEmpty,
      @Nullable Duration retryAfter) {
    return new Call(endpoint, httpStatus, body.text(), stateChanging, retryAfter)
        .classify(body, expect, allowEmpty);
  }

  /** One response being classified. */
  private static final class Call {
    private final String endpoint;
    private final int status;
    private final String text;
    private final boolean stateChanging;
    private final @Nullable Duration retryAfter;

    Call(
        String endpoint,
        int status,
        String text,
        boolean stateChanging,
        @Nullable Duration retryAfter) {
      this.endpoint = endpoint;
      this.status = status;
      this.text = text;
      this.stateChanging = stateChanging;
      this.retryAfter = retryAfter;
    }

    Classified classify(Body body, Expect expect, boolean allowEmpty) {
      if (!body.json()) {
        // Rows 1-3 (a body too deep to parse counts as not valid JSON). Not chained.
        return unexpected("response is not valid JSON");
      }
      Object data = body.data();
      boolean ownWords = SuccessWords.hasOwnWords(endpoint);

      if (data instanceof List<?> list) {
        // Rows 4-7. An endpoint with its own success words acknowledges with an object.
        if (ownWords || (stateChanging && (status >= 400 || expect == Expect.OBJECT))) {
          return unknown("expected a JSON object but received a list");
        }
        if (status >= 400) {
          Kind kind = statusClass();
          return failed(
              kind != null ? kind : status == 404 ? Kind.NOT_FOUND : Kind.API,
              endpoint + " failed: HTTP " + status,
              null,
              null,
              list);
        }
        if (expect == Expect.LIST || (allowEmpty && list.isEmpty())) {
          return new Ok(list);
        }
        return parseError("expected a JSON object but received a list");
      }

      String what = "unexpected response shape";
      if (data instanceof Map<?, ?> object) {
        Object stat = object.get("stat");
        if (stat instanceof String word && SuccessWords.isFailureWord(endpoint, word)) {
          // §4.2.1: Invalid Oi is a definite failure, decided by the stat alone (al_id, emsg and
          // the HTTP status do not matter), before the success check.
          Object requestTime = object.get("request_time");
          return failed(
              Kind.REJECTED,
              SuccessWords.INVALID_OI,
              word,
              requestTime instanceof String time ? time : null,
              object);
        }
        boolean success = SuccessWords.isSuccess(endpoint, stat);
        String ackField = SuccessWords.ackField(endpoint);
        if (success && ackField != null) {
          String problem = ackProblem(object, ackField);
          if (problem != null) {
            success = false;
            what = "success word " + problem;
          }
        }
        if (success) {
          // Rows 8-9.
          if (expect == Expect.OBJECT) {
            return new Ok(object);
          }
          String wrong = "expected a JSON list but received an object";
          return stateChanging ? unknown(wrong) : parseError(wrong);
        }
        if (NOT_OK.equals(stat)) {
          return notOk(object, EMSG_KEYS, allowEmpty && !ownWords);
        }
        if (ICEBERG_FAILURE.equals(stat) && SuccessWords.isIcebergWrite(endpoint)) {
          return notOk(object, ICEBERG_REASON_KEYS, false);
        }
      }
      // Rows 17-18: any other JSON (an object without a valid stat, a scalar).
      return unexpected(what);
    }

    /** Rows 10-16: a definite failure; the text is the first non-blank string of {@code keys}. */
    private Classified notOk(Map<?, ?> object, List<String> keys, boolean allowEmpty) {
      String emsg = reason(object, keys);
      if (allowEmpty && emsg != null && emsg.toLowerCase(Locale.ROOT).contains("no data")) {
        return new Empty();
      }
      Kind kind;
      if (status == 401 || status == 403 || (emsg != null && AUTH_EMSG.matcher(emsg).find())) {
        kind = Kind.AUTHENTICATION;
      } else if (status == 429) {
        kind = Kind.RATE_LIMIT;
      } else if (status >= 500) {
        // A JSON Not_Ok is a definitive answer: the order was not accepted.
        kind = stateChanging ? Kind.REJECTED : Kind.SERVER;
      } else if (status == 404) {
        kind = Kind.NOT_FOUND;
      } else if (stateChanging) {
        kind = Kind.REJECTED;
      } else {
        kind = Kind.API;
      }
      if (kind == Kind.REJECTED && PRICE_BAND_ENDPOINTS.contains(endpoint)) {
        // §4.2.2: an observed price-band text on one of the four order endpoints.
        if (Rejections.PRICE_BAND.equals(Rejections.kind(emsg))) {
          kind = Kind.PRICE_BAND;
        }
      }
      String message =
          emsg != null && !Whitespace.isBlank(emsg)
              ? endpoint + " failed: " + ServerText.redactAndClean(emsg, ServerText.MESSAGE_LIMIT)
              : endpoint + " failed (no error message from the server)";
      Object requestTime = object.get("request_time");
      return failed(kind, message, emsg, requestTime instanceof String time ? time : null, object);
    }

    /** Rows 1-3 and 17-18: unknown on a write; on a read the status class, else a parse error. */
    private Classified unexpected(String what) {
      if (stateChanging) {
        return unknown(what);
      }
      Kind kind = statusClass();
      if (kind != null) {
        return failed(kind, endpoint + " failed: HTTP " + status, null, null, text);
      }
      return parseError(what);
    }

    private Classified unknown(String what) {
      return new Failed(
          new OrderStatusUnknownException(
              endpoint,
              what
                  + " (HTTP "
                  + status
                  + "); the request may have been executed, check "
                  + SuccessWords.checkHint(endpoint)
                  + " before retrying",
              status,
              text));
    }

    private Classified parseError(String what) {
      return new Failed(new ResponseParseException(endpoint + ": " + what, endpoint, status, text));
    }

    /** 429, 401/403 and 5xx; {@code null} for any other status (404 and 3xx included). */
    private @Nullable Kind statusClass() {
      if (status == 429) {
        return Kind.RATE_LIMIT;
      }
      if (status == 401 || status == 403) {
        return Kind.AUTHENTICATION;
      }
      if (status >= 500) {
        return Kind.SERVER;
      }
      return null;
    }

    private Classified failed(
        Kind kind,
        String message,
        @Nullable String emsg,
        @Nullable String requestTime,
        Object raw) {
      APIException error =
          switch (kind) {
            case AUTHENTICATION ->
                new AuthenticationException(message, endpoint, status, emsg, requestTime, raw);
            case RATE_LIMIT ->
                new RateLimitException(
                    message, endpoint, status, emsg, requestTime, raw, retryAfter);
            case SERVER -> new ServerException(message, endpoint, status, emsg, requestTime, raw);
            case NOT_FOUND ->
                new NotFoundException(message, endpoint, status, emsg, requestTime, raw);
            case REJECTED ->
                new OrderRejectedException(message, endpoint, status, emsg, requestTime, raw);
            case PRICE_BAND ->
                new PriceBandException(message, endpoint, status, emsg, requestTime, raw);
            case API -> new APIException(message, endpoint, status, emsg, requestTime, raw);
          };
      return new Failed(error);
    }
  }

  /** The API error classes a response can map to. */
  private enum Kind {
    AUTHENTICATION,
    RATE_LIMIT,
    SERVER,
    NOT_FOUND,
    REJECTED,
    PRICE_BAND,
    API
  }

  /** Why a success word is not a success, or {@code null} when it is (§4.2.1). */
  private static @Nullable String ackProblem(Map<?, ?> object, String ackField) {
    Object ack = object.get(ackField);
    if (!(ack instanceof String id) || Whitespace.isBlank(id)) {
      return "without a non-blank " + ackField;
    }
    Object emsg = object.get("emsg");
    if (emsg != null && !(emsg instanceof String text && Whitespace.isBlank(text))) {
      return "with an error message";
    }
    return null;
  }

  /** The first non-blank string among {@code keys}, else the first string, else {@code null}. */
  private static @Nullable String reason(Map<?, ?> object, List<String> keys) {
    String first = null;
    for (String key : keys) {
      if (object.get(key) instanceof String text) {
        if (!Whitespace.isBlank(text)) {
          return text;
        }
        if (first == null) {
          first = text;
        }
      }
    }
    return first;
  }
}
