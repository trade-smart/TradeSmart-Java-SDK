package in.tradesmartonline.sdk.impl.models;

import in.tradesmartonline.sdk.errors.ResponseParseException;
import in.tradesmartonline.sdk.impl.log.Redactor;
import java.math.BigDecimal;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/**
 * A wire record that its model cannot accept (§7.2): not a JSON object, a missing required field, a
 * failing protected key, or a failing field of a strict model. It is the contract's {@link
 * ResponseParseException} (users catch that public type by name), with the failing field paths and
 * the protected-key flag added for the SDK's own use. The message names the endpoint (or model) and
 * the failing field paths only, never a value; {@link #body()} is the redacted record; no cause is
 * ever chained. The stream layer delivers an {@code UnknownMessage} instead.
 */
public final class ModelParseException extends ResponseParseException {

  private static final long serialVersionUID = 1L;

  private final String model;
  private final String[] fields;
  private final boolean protectedKey;

  /**
   * Creates the exception.
   *
   * @param model the model name
   * @param subject the endpoint (or model) named in the message and in {@link #endpoint()}
   * @param fields the failing field paths, sorted (empty: the value is not a JSON object)
   * @param protectedKey whether a protected key failed
   * @param wire the failing record, shown redacted and cut in {@link #body()}
   */
  public ModelParseException(
      String model,
      String subject,
      List<String> fields,
      boolean protectedKey,
      @Nullable Object wire) {
    super(
        fields.isEmpty()
            ? "Could not parse " + subject + " response (expected a JSON object)"
            : "Could not parse "
                + subject
                + " response (fields: "
                + String.join(", ", fields)
                + ")",
        subject,
        null,
        redactedBody(wire));
    this.model = model;
    this.fields = fields.toArray(new String[0]);
    this.protectedKey = protectedKey;
  }

  /** The model name. */
  public String model() {
    return model;
  }

  /** The failing field paths (wire keys, dotted below a list or nested model), sorted. */
  public List<String> fields() {
    return List.of(fields);
  }

  /** Whether a protected key ({@code norenordno}, {@code status}, {@code al_id}) failed. */
  public boolean protectedKey() {
    return protectedKey;
  }

  /**
   * The record as redacted JSON text (Python: {@code json.dumps(redact(payload))}), for diagnosis
   * only. Not {@code JsonWriter}: its plain decimal text (needed on the request path) expands a
   * number such as {@code 1e2147483647} into billions of digits. Here a number is written by {@code
   * BigDecimal.toString()} (an exponent stays an exponent; still valid JSON), and writing stops at
   * {@value #BODY_WRITE_LIMIT} characters, since the exception keeps 2000 of them anyway. Also the
   * body of the read decoders' own {@code ResponseParseException}s.
   *
   * @param wire the parsed JSON value
   * @return the redacted text
   */
  public static String redactedBody(@Nullable Object wire) {
    StringBuilder out = new StringBuilder();
    write(out, Redactor.redactValue(wire));
    return out.length() > BODY_WRITE_LIMIT ? out.substring(0, BODY_WRITE_LIMIT) : out.toString();
  }

  /** The most characters of a body written; above {@code Redactor.BODY_LIMIT}, which cuts last. */
  private static final int BODY_WRITE_LIMIT = 2 * Redactor.BODY_LIMIT;

  private static void write(StringBuilder out, @Nullable Object value) {
    if (out.length() > BODY_WRITE_LIMIT) {
      return;
    }
    if (value instanceof Map<?, ?> map) {
      out.append('{');
      boolean first = true;
      for (Map.Entry<?, ?> entry : map.entrySet()) {
        if (!first) {
          out.append(',');
        }
        first = false;
        writeString(out, String.valueOf(entry.getKey()));
        out.append(':');
        write(out, entry.getValue());
        if (out.length() > BODY_WRITE_LIMIT) {
          return;
        }
      }
      out.append('}');
    } else if (value instanceof List<?> list) {
      out.append('[');
      for (int i = 0; i < list.size() && out.length() <= BODY_WRITE_LIMIT; i++) {
        if (i > 0) {
          out.append(',');
        }
        write(out, list.get(i));
      }
      out.append(']');
    } else if (value == null
        || value instanceof Boolean
        || value instanceof BigDecimal
        || value instanceof Long
        || value instanceof Integer) {
      out.append(value); // BigDecimal.toString(): never expands the exponent
    } else {
      writeString(out, value.toString());
    }
  }

  private static void writeString(StringBuilder out, String text) {
    out.append('"');
    for (int i = 0; i < text.length() && out.length() <= BODY_WRITE_LIMIT; i++) {
      char c = text.charAt(i);
      if (c == '"' || c == '\\') {
        out.append('\\').append(c);
      } else if (c < 0x20) {
        out.append(String.format(Locale.ROOT, "\\u%04x", (int) c));
      } else {
        out.append(c);
      }
    }
    out.append('"');
  }
}
