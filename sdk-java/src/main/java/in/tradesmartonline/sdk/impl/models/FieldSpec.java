package in.tradesmartonline.sdk.impl.models;

import java.util.ArrayList;
import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * One field of a model ({@code models.json} {@code fields[]}).
 *
 * @param wire the wire key
 * @param aliases further wire keys read, in order, when {@code wire} is absent (Python's {@code
 *     AliasChoices}); they are known keys, so they never appear in {@code extra}
 * @param type the field type
 * @param required whether a missing key fails the record
 * @param nullable whether the parsed value may be {@code null}
 * @param lenient whether a failure nulls the field (in a lenient record) instead of failing it
 * @param protectedKey whether a failure always fails the record (identity keys)
 * @param defaultValue the value when the key is absent ({@code null}: none)
 */
public record FieldSpec(
    String wire,
    List<String> aliases,
    FieldType type,
    boolean required,
    boolean nullable,
    boolean lenient,
    boolean protectedKey,
    @Nullable String defaultValue) {

  /** Copies {@code aliases}. */
  public FieldSpec {
    aliases = List.copyOf(aliases);
  }

  /** An optional, nullable, strict field. */
  public static FieldSpec field(String wire, FieldType type) {
    return new FieldSpec(wire, List.of(), type, false, true, false, false, null);
  }

  /** This field, also read from {@code alias} when its wire key is absent. */
  public FieldSpec orKey(String alias) {
    List<String> more = new ArrayList<>(aliases);
    more.add(alias);
    return new FieldSpec(wire, more, type, required, nullable, lenient, protectedKey, defaultValue);
  }

  /** This field, required. */
  public FieldSpec asRequired() {
    return new FieldSpec(wire, aliases, type, true, nullable, lenient, protectedKey, defaultValue);
  }

  /** This field, lenient. */
  public FieldSpec asLenient() {
    return new FieldSpec(wire, aliases, type, required, nullable, true, protectedKey, defaultValue);
  }

  /** This field, protected. */
  public FieldSpec asProtected() {
    return new FieldSpec(wire, aliases, type, required, nullable, lenient, true, defaultValue);
  }

  /** This field, never {@code null}, with {@code defaultValue} when the key is absent. */
  public FieldSpec notNull(String defaultValue) {
    return new FieldSpec(wire, aliases, type, required, false, lenient, protectedKey, defaultValue);
  }
}
