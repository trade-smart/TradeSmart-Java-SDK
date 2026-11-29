package in.tradesmartonline.sdk.impl.models;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * The parsed field values of one record, by field index, as the generated factories read them. The
 * engine has already checked every value against its field type.
 */
public final class Values {

  private final @Nullable Object[] values;
  private final Map<String, Object> raw;
  private final Map<String, Object> extra;

  Values(@Nullable Object[] values, Map<String, Object> raw, Map<String, Object> extra) {
    this.values = values;
    this.raw = raw;
    this.extra = extra;
  }

  /** A {@code str} field. */
  public @Nullable String str(int index) {
    return (String) values[index];
  }

  /** A {@code str} field that is never {@code null} (it has a default). */
  public String text(int index) {
    return Objects.requireNonNull((String) values[index]);
  }

  /** A {@code Price}, {@code StreamPrice} or {@code Volume} field. */
  public @Nullable BigDecimal decimal(int index) {
    return (BigDecimal) values[index];
  }

  /** A {@code Quantity} field. */
  public @Nullable Long quantity(int index) {
    return (Long) values[index];
  }

  /** An {@code EpochTime} or {@code ISTDateTime} field. */
  public @Nullable OffsetDateTime time(int index) {
    return (OffsetDateTime) values[index];
  }

  /** An enum or nested-model field. */
  public <T> @Nullable T get(int index, Class<T> type) {
    return type.cast(values[index]);
  }

  /** A {@code list[X]} field: empty when absent or {@code null}, never {@code null}. */
  @SuppressWarnings("unchecked") // the engine built the list from items of the field's item type
  public <T> List<T> list(int index, Class<T> item) {
    Object value = values[index];
    return value == null ? List.of() : (List<T>) value;
  }

  /** A {@code list[object]} field: empty when absent or {@code null}, never {@code null}. */
  @SuppressWarnings("unchecked") // the engine built the list from unmodifiable string-keyed maps
  public List<Map<String, Object>> objects(int index) {
    Object value = values[index];
    return value == null ? List.of() : (List<Map<String, Object>>) value;
  }

  /** The redacted wire object. */
  public Map<String, Object> raw() {
    return raw;
  }

  /** The wire keys the model does not name. */
  public Map<String, Object> extra() {
    return extra;
  }
}
