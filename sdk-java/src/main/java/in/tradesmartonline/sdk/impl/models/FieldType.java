package in.tradesmartonline.sdk.impl.models;

import java.util.function.Function;

/** The type of one model field: the closed vocabulary of {@code models.json} (§7.1). */
public sealed interface FieldType {

  /** The scalar field types. */
  enum Scalar implements FieldType {
    /** {@code Price}: {@code BigDecimal}. */
    PRICE,
    /** {@code StreamPrice}: {@code BigDecimal}, the ATO sentinel is {@code null}. */
    STREAM_PRICE,
    /** {@code Volume}: {@code BigDecimal}. */
    VOLUME,
    /** {@code Quantity}: {@code Long}. */
    QUANTITY,
    /** {@code EpochTime}: {@code OffsetDateTime} at UTC. */
    EPOCH_TIME,
    /** {@code ISTDateTime}: {@code OffsetDateTime} at +05:30. */
    IST_DATE_TIME,
    /** {@code str}: {@code String} (a JSON number keeps its exact text). */
    STR,
    /** {@code object}: an unmodifiable {@code Map<String, Object>}. */
    OBJECT
  }

  /**
   * {@code enum X}: an open enum, looked up by its {@code of(String)}.
   *
   * @param lookup the enum's {@code of} method
   */
  record EnumOf(Function<String, ?> lookup) implements FieldType {}

  /**
   * {@code list[X]}: an unmodifiable list whose items are never {@code null}.
   *
   * @param item the item type
   */
  record ListOf(FieldType item) implements FieldType {}

  /**
   * A nested model.
   *
   * @param spec the nested model's specification
   */
  record ModelOf(ModelSpec<?> spec) implements FieldType {}

  /** {@code enum X}, looked up by {@code lookup}. */
  static FieldType enumOf(Function<String, ?> lookup) {
    return new EnumOf(lookup);
  }

  /** {@code list[item]}. */
  static FieldType listOf(FieldType item) {
    return new ListOf(item);
  }

  /** A nested model. */
  static FieldType modelOf(ModelSpec<?> spec) {
    return new ModelOf(spec);
  }
}
