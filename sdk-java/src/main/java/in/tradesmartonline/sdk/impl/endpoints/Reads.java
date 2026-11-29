package in.tradesmartonline.sdk.impl.endpoints;

import in.tradesmartonline.sdk.TimeInput;
import in.tradesmartonline.sdk.enums.Exchange;
import in.tradesmartonline.sdk.errors.RequestValidationException;
import in.tradesmartonline.sdk.errors.ResponseParseException;
import in.tradesmartonline.sdk.impl.call.CallSpec;
import in.tradesmartonline.sdk.impl.call.Classifier;
import in.tradesmartonline.sdk.impl.call.ClientCore;
import in.tradesmartonline.sdk.impl.models.ModelParseException;
import in.tradesmartonline.sdk.impl.models.ModelSpec;
import in.tradesmartonline.sdk.impl.models.ModelSupport;
import in.tradesmartonline.sdk.params.Expect;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/**
 * The pieces every read endpoint shares (sdk-behaviour.md §2.3, §4.3; Python {@code
 * endpoints/base.py}): the read call spec, the argument checks and the decoders of an object, a
 * list and a {@code values} list. Not API.
 */
public final class Reads {

  private static final String TIME_RULE =
      "must be a timezone-aware datetime, a date or an integer epoch in seconds";

  private Reads() {}

  // ------------------------------------------------------------------ call specs

  /**
   * A read: not state-changing, authenticated, retried by the call path (§5.1); a known name keeps
   * its own rate group ({@code GetQuotes}, {@code TPSeries}).
   *
   * @param endpoint the endpoint
   * @param payload the wire payload in wire key order
   * @param expect the success shape
   * @param allowEmpty whether "no data" is an empty list (§4.3)
   * @param decoder the result decoder
   * @param <T> the result type
   * @return the spec
   */
  static <T> CallSpec<T> read(
      String endpoint,
      Map<String, String> payload,
      Expect expect,
      boolean allowEmpty,
      CallSpec.Decoder<T> decoder) {
    return CallSpec.builder(endpoint, payload, decoder)
        .expect(expect)
        .allowEmpty(allowEmpty)
        .build();
  }

  /** A payload from key, value pairs, in their order. */
  static Map<String, String> payload(String... pairs) {
    Map<String, String> out = new LinkedHashMap<>();
    for (int i = 0; i < pairs.length; i += 2) {
      out.put(pairs[i], pairs[i + 1]);
    }
    return out;
  }

  // ------------------------------------------------------------------ arguments (§2.3, §7.3)

  /**
   * The upper-case wire code of an exchange: an {@link Exchange} or its code in any case, trimmed.
   *
   * @param exchange an {@code Exchange} or {@code String} ({@code null} is refused)
   * @return the code
   * @throws RequestValidationException on field {@code exch} for an exchange that is not one of
   *     {@link Exchange}'s members
   */
  public static String exchange(@Nullable Object exchange) {
    Exchange resolved =
        exchange instanceof Exchange e ? e : exchange instanceof String s ? Exchange.of(s) : null;
    if (resolved == null || !resolved.isKnown()) {
      throw RequestValidationException.of("exch", "enum", "unknown exchange");
    }
    return resolved.wire();
  }

  /**
   * {@code value} when it is a string; {@code null} is refused (Python {@code require_str}).
   *
   * @param value the argument
   * @param field the wire key
   * @return the value, unchanged
   * @throws RequestValidationException on {@code field}
   */
  static String text(@Nullable String value, String field) {
    if (value == null) {
      throw invalid(field, "must be a string");
    }
    return value;
  }

  /**
   * The wire text of a request time (§2.3).
   *
   * @param time the time ({@code null} is refused: a time is required here)
   * @return the epoch seconds as text
   * @throws RequestValidationException on field {@code time}
   */
  static String epoch(@Nullable TimeInput time) {
    if (time == null) {
      throw invalid("time", TIME_RULE);
    }
    return Long.toString(time.toEpochSecond());
  }

  /** Python {@code invalid_field}: one field, its message after the field name. */
  static RequestValidationException invalid(String field, String message) {
    return new RequestValidationException(
        List.of(new RequestValidationException.FieldError(List.of(field), message, "value_error")),
        message);
  }

  // ------------------------------------------------------------------ decoders (§4.3)

  /**
   * Decodes a success object into one model.
   *
   * @param core the client core (its parse context logs lenient fields)
   * @param endpoint the endpoint
   * @param spec the model
   * @param <T> the model type
   * @return the decoder
   */
  static <T> CallSpec.Decoder<T> object(ClientCore core, String endpoint, ModelSpec<T> spec) {
    return result -> ModelSupport.parse(spec, body(result), core.parseContext(endpoint));
  }

  /**
   * Decodes a success list into models; the empty signal and {@code []} are an empty list, an item
   * that is not an object is a {@code ResponseParseException}.
   *
   * @param core the client core
   * @param endpoint the endpoint
   * @param spec the item model
   * @param <T> the model type
   * @return the decoder
   */
  static <T> CallSpec.Decoder<List<T>> list(ClientCore core, String endpoint, ModelSpec<T> spec) {
    return result -> {
      if (result instanceof Classifier.Empty) {
        return List.of();
      }
      Object body = body(result);
      if (!(body instanceof List<?> items)) {
        throw parseError(endpoint, "expected a JSON list", body);
      }
      return models(core, endpoint, spec, items);
    };
  }

  /**
   * Decodes {@code {"stat":"Ok","values":[...]}} into models ({@code SearchScrip}, {@code
   * GetOptionChain}); the empty signal and {@code []} are an empty list; a missing {@code values}
   * list is a {@code ResponseParseException}.
   *
   * @param core the client core
   * @param endpoint the endpoint
   * @param spec the row model
   * @param <T> the model type
   * @return the decoder
   */
  static <T> CallSpec.Decoder<List<T>> values(ClientCore core, String endpoint, ModelSpec<T> spec) {
    return result -> {
      if (result instanceof Classifier.Empty) {
        return List.of();
      }
      Object body = body(result);
      if (body instanceof List<?> list && list.isEmpty()) {
        return List.of();
      }
      Object values = body instanceof Map<?, ?> map ? map.get("values") : null;
      if (!(values instanceof List<?> items)) {
        throw parseError(endpoint, "response has no 'values' list", body);
      }
      return models(core, endpoint, spec, items);
    };
  }

  /** Each item parsed by {@code spec}, in order; unmodifiable. */
  static <T> List<T> models(ClientCore core, String endpoint, ModelSpec<T> spec, List<?> items) {
    List<T> out = new ArrayList<>(items.size());
    for (Object item : items) {
      out.add(ModelSupport.parse(spec, item, core.parseContext(endpoint)));
    }
    return Collections.unmodifiableList(out);
  }

  /** The body of a success ({@link Classifier.Ok}). */
  static @Nullable Object body(Classifier.Classified result) {
    return result instanceof Classifier.Ok ok ? ok.body() : null;
  }

  /**
   * {@code "<Endpoint>: <what>"} with the redacted value as the body.
   *
   * @param endpoint the endpoint
   * @param what what is wrong
   * @param value the failing value
   * @return the exception
   */
  static ResponseParseException parseError(String endpoint, String what, @Nullable Object value) {
    return new ResponseParseException(
        endpoint + ": " + what, endpoint, null, ModelParseException.redactedBody(value));
  }
}
