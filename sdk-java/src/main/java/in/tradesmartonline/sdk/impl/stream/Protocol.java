package in.tradesmartonline.sdk.impl.stream;

import in.tradesmartonline.sdk.impl.json.JsonParseException;
import in.tradesmartonline.sdk.impl.json.JsonReader;
import in.tradesmartonline.sdk.impl.json.JsonWriter;
import in.tradesmartonline.sdk.impl.log.SdkLog;
import in.tradesmartonline.sdk.impl.models.ParseContext;
import in.tradesmartonline.sdk.impl.models.StreamMessages;
import in.tradesmartonline.sdk.impl.types.UnknownShapes;
import in.tradesmartonline.sdk.impl.types.Whitespace;
import in.tradesmartonline.sdk.models.StreamMessage;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/**
 * The sans-IO stream protocol (sdk-behaviour.md §9.1, §9.2): the outbound requests as JSON text,
 * the acceptance of the connect acknowledgement, the {@code User-Agent} of the handshake and the
 * parsing of inbound frames. Nothing here does I/O, and no frame is ever logged (the connect frame
 * carries the token, §13).
 */
public final class Protocol {

  /** The closing-handshake timeout ({@code CLOSE_TIMEOUT}, §9.7, §12): 2 s. */
  public static final Duration CLOSE_TIMEOUT = Duration.ofSeconds(2);

  private Protocol() {}

  /** The connect frame (§9.1 step 3). It carries the token: never log it. */
  public static String connect(String uid, String accessToken) {
    Map<String, Object> frame = new LinkedHashMap<>();
    frame.put("t", "a");
    frame.put("uid", uid);
    frame.put("actid", uid);
    frame.put("source", "API");
    frame.put("accesstoken", accessToken);
    return JsonWriter.write(frame);
  }

  /** Subscribe to touchline: {@code {"t":"t","k":"EXCH|TOKEN#..."}}. */
  public static String touchline(List<String> keys) {
    return keyed("t", keys);
  }

  /** Unsubscribe from touchline: {@code {"t":"u","k":...}}. */
  public static String unsubscribeTouchline(List<String> keys) {
    return keyed("u", keys);
  }

  /** Subscribe to depth: {@code {"t":"d","k":...}}. */
  public static String depth(List<String> keys) {
    return keyed("d", keys);
  }

  /** Unsubscribe from depth: {@code {"t":"ud","k":...}}. */
  public static String unsubscribeDepth(List<String> keys) {
    return keyed("ud", keys);
  }

  /** Subscribe to order updates: {@code {"t":"o","actid":<id>}}. */
  public static String orders(String actid) {
    return pair("o", "actid", actid);
  }

  /** Unsubscribe from order updates: {@code {"t":"uo"}}. */
  public static String unsubscribeOrders() {
    return "{\"t\":\"uo\"}";
  }

  /** Subscribe to position updates: {@code {"t":"p","uid":<id>}}. */
  public static String positions(String uid) {
    return pair("p", "uid", uid);
  }

  /** Unsubscribe from position updates: {@code {"t":"up"}}. */
  public static String unsubscribePositions() {
    return "{\"t\":\"up\"}";
  }

  /** The heartbeat: {@code {"t":"h"}}. */
  public static String heartbeat() {
    return "{\"t\":\"h\"}";
  }

  /**
   * Whether the {@code s} of an {@code ak} accepts the connection (§9.1 step 5, {@code
   * ws_connect_ack.json}): trimmed, it equals {@code ok} in any case. The docs say {@code Ok}; the
   * live server sends {@code OK} (F18).
   */
  public static boolean ackAccepted(@Nullable String status) {
    return status != null && Whitespace.strip(status).equalsIgnoreCase("ok");
  }

  /**
   * One parsed inbound frame.
   *
   * @param message the typed message ({@code UnknownMessage} when it could not be typed)
   * @param wire the frame's JSON object (numbers as exact text), or {@code null} when the frame is
   *     not a JSON object
   */
  public record Inbound(StreamMessage message, @Nullable Map<String, @Nullable Object> wire) {}

  /**
   * Parses one inbound frame (§9.2). Never throws: text that is not JSON, or JSON that is not an
   * object, is an {@code UnknownMessage} whose {@code raw} is {@code {"text": <frame>}}; an object
   * with an unknown or missing {@code t} is an {@code UnknownMessage} holding it; a model failure
   * is an {@code UnknownMessage} too, with one WARNING naming the failing fields only; any other
   * failure while typing the message (a bug) is an {@code UnknownMessage} with one WARNING naming
   * the exception's type only.
   *
   * @param text the frame's text
   * @param log where the model warnings go ({@code tradesmart.stream})
   * @return the message and the frame's JSON object
   */
  public static Inbound parse(String text, SdkLog log) {
    return parse(text, log, StreamMessages::parse);
  }

  /** The models of {@link #parse(String, SdkLog)}; a seam for the never-throws test. */
  interface Models {
    StreamMessage parse(Map<String, @Nullable Object> wire, ParseContext ctx);
  }

  /** {@link #parse(String, SdkLog)} with the given models. */
  static Inbound parse(String text, SdkLog log, Models models) {
    Object data;
    try {
      data = JsonReader.parse(text);
    } catch (JsonParseException e) {
      return new Inbound(StreamMessages.unknown(Map.of("text", text)), null);
    } catch (RuntimeException e) {
      log.warn("Unparseable stream message delivered as UnknownMessage: {}", typeName(e));
      return new Inbound(StreamMessages.unknown(Map.of("text", text)), null);
    }
    if (!(data instanceof Map<?, ?>)) {
      return new Inbound(StreamMessages.unknown(Map.of("text", text)), null);
    }
    @SuppressWarnings("unchecked") // the reader's objects are Map<String, @Nullable Object>
    Map<String, @Nullable Object> wire = (Map<String, @Nullable Object>) data;
    Object t = wire.get("t");
    String type = t instanceof String s ? s : "";
    try {
      return new Inbound(models.parse(wire, context(type, log)), wire);
    } catch (RuntimeException e) {
      // Defensive (§9.2: parsing never throws): a frame must never stop the reader.
      log.warn(
          "Unparseable \"{}\" stream message delivered as UnknownMessage: {}", type, typeName(e));
      return new Inbound(StreamMessages.unknown(wire), wire);
    }
  }

  /**
   * Rebuilds a message of the backlog (§9.7) from the merged wire fields of its entry. Never
   * throws: when the merged object cannot be typed as {@code latest}'s model, one WARNING names the
   * type and {@code latest} (the newest merged update) is delivered instead, as Python does.
   *
   * @param latest the newest message merged into the entry
   * @param wire the entry's merged wire object
   * @param log where the warnings go ({@code tradesmart.stream})
   * @return the rebuilt message
   */
  public static StreamMessage rebuild(
      StreamMessage latest, Map<String, @Nullable Object> wire, SdkLog log) {
    boolean[] failed = {false};
    StreamMessage rebuilt = null;
    try {
      rebuilt =
          StreamMessages.parse(
              wire, context(latest.t(), log).withStreamFailures(e -> failed[0] = true));
    } catch (RuntimeException e) {
      failed[0] = true;
    }
    if (failed[0] || rebuilt == null || rebuilt.getClass() != latest.getClass()) {
      log.warn("Could not rebuild a merged \"{}\" stream message", latest.t());
      return latest;
    }
    return rebuilt;
  }

  private static String typeName(Throwable error) {
    return error.getClass().getSimpleName();
  }

  /** The model hooks for one frame: field names and shapes only, never a value. */
  private static ParseContext context(String type, SdkLog log) {
    return ParseContext.defaults()
        .withShapes(
            UnknownShapes.DEFAULT,
            shape -> log.warn("Unrecognised timestamp format \"{}\"; value left as null", shape))
        .withLenientFields(
            (model, keys) ->
                log.warn(
                    "Could not parse field(s) {} of a {} record; set to null (original value kept"
                        + " in raw())",
                    String.join(", ", keys),
                    model))
        .withStreamFailures(
            e ->
                log.warn(
                    "Unparseable \"{}\" stream message delivered as UnknownMessage: {}",
                    type,
                    e.getMessage()));
  }

  private static String keyed(String type, List<String> keys) {
    return pair(type, "k", String.join("#", keys));
  }

  private static String pair(String type, String key, String value) {
    Map<String, Object> frame = new LinkedHashMap<>();
    frame.put("t", type);
    frame.put(key, value);
    return JsonWriter.write(frame);
  }
}
