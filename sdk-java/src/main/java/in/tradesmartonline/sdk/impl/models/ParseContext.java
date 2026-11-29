package in.tradesmartonline.sdk.impl.models;

import in.tradesmartonline.sdk.impl.types.UnknownShapes;
import java.util.List;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import org.jspecify.annotations.Nullable;

/**
 * The hooks of one model parse. Every hook receives names only (wire keys, shapes, field paths),
 * never a value. The defaults report nothing; the client and stream layers add their logging.
 *
 * @param endpoint the endpoint named in failures and reports ({@code null}: the model name)
 * @param shapes the registry of unrecognised date-time shapes already reported
 * @param onUnknownShape called once per unrecognised date-time shape (digits shown as {@code 9})
 * @param onLenientFields called once per record whose lenient fields failed and became {@code
 *     null}: the endpoint (or model) name and the sorted wire keys
 * @param onStreamFailure called when a stream message fails its model and is delivered as {@code
 *     UnknownMessage}
 */
public record ParseContext(
    @Nullable String endpoint,
    UnknownShapes shapes,
    Consumer<String> onUnknownShape,
    BiConsumer<String, List<String>> onLenientFields,
    Consumer<ModelParseException> onStreamFailure) {

  private static final ParseContext DEFAULTS =
      new ParseContext(null, UnknownShapes.DEFAULT, shape -> {}, (name, keys) -> {}, e -> {});

  /** No endpoint, the JVM-wide shape registry, and hooks that report nothing. */
  public static ParseContext defaults() {
    return DEFAULTS;
  }

  /** This context naming {@code endpoint} in failures and reports. */
  public ParseContext withEndpoint(String endpoint) {
    return new ParseContext(endpoint, shapes, onUnknownShape, onLenientFields, onStreamFailure);
  }

  /** This context with another shape registry and shape hook. */
  public ParseContext withShapes(UnknownShapes shapes, Consumer<String> onUnknownShape) {
    return new ParseContext(endpoint, shapes, onUnknownShape, onLenientFields, onStreamFailure);
  }

  /** This context with another lenient-field hook. */
  public ParseContext withLenientFields(BiConsumer<String, List<String>> onLenientFields) {
    return new ParseContext(endpoint, shapes, onUnknownShape, onLenientFields, onStreamFailure);
  }

  /** This context with another stream-failure hook. */
  public ParseContext withStreamFailures(Consumer<ModelParseException> onStreamFailure) {
    return new ParseContext(endpoint, shapes, onUnknownShape, onLenientFields, onStreamFailure);
  }

  /** The name used in failures and reports: the endpoint, or else {@code model}. */
  String subject(String model) {
    return endpoint != null ? endpoint : model;
  }
}
