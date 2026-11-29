package in.tradesmartonline.sdk.impl.models;

import in.tradesmartonline.sdk.impl.json.JsonNumber;
import in.tradesmartonline.sdk.impl.log.Redactor;
import in.tradesmartonline.sdk.impl.models.FieldType.EnumOf;
import in.tradesmartonline.sdk.impl.models.FieldType.ListOf;
import in.tradesmartonline.sdk.impl.models.FieldType.ModelOf;
import in.tradesmartonline.sdk.impl.models.FieldType.Scalar;
import in.tradesmartonline.sdk.impl.types.FieldParseException;
import in.tradesmartonline.sdk.impl.types.FieldTypes;
import in.tradesmartonline.sdk.impl.types.Whitespace;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import org.jspecify.annotations.Nullable;

/**
 * The one model engine (§7.1–7.2): the generated specifications hand their fields to {@link
 * #parse}, which applies the field types, required fields, leniency, protected keys, nested models
 * and lists, and builds the record with its redacted {@code raw} and its {@code extra}.
 */
public final class ModelSupport {

  /** The deepest nesting copied into {@code raw} and {@code extra}. */
  private static final int MAX_DEPTH = 100;

  private ModelSupport() {}

  /**
   * Parses one wire record by its specification.
   *
   * @param spec the model's specification
   * @param wire the wire value (a JSON object as {@code Map<String, ?>})
   * @param ctx the parse hooks
   * @return the model
   * @throws ModelParseException when {@code wire} is not a JSON object, a required field is
   *     missing, a protected key fails, or a strict field fails (never with a value)
   */
  public static <T> T parse(ModelSpec<T> spec, @Nullable Object wire, ParseContext ctx) {
    try {
      return record(spec, wire, ctx, false);
    } catch (RecordFailure f) {
      // Only the outermost failure becomes the public exception (and serializes its body);
      // nested failures stay cheap RecordFailures that the owner turns into field paths.
      throw new ModelParseException(
          spec.name(), ctx.subject(spec.name()), f.fields, f.protectedKey, wire);
    }
  }

  /**
   * One record. Leniency applies to the top-level record only ({@code models.json}: "a top-level
   * field that fails validation becomes null"): a {@code nested} record (a model field or a list
   * item) whose field fails fails as a whole, so its owner's field is nulled (lenient owner) or
   * fails (§2.9: a failing leg is {@code null} as a whole, not field by field).
   */
  private static <T> T record(
      ModelSpec<T> spec, @Nullable Object wire, ParseContext ctx, boolean nested) {
    String subject = ctx.subject(spec.name());
    if (!(wire instanceof Map<?, ?> map)) {
      throw new RecordFailure(List.of(), false);
    }
    List<FieldSpec> fields = spec.fields();
    @Nullable Object[] values = new Object[fields.size()];
    Set<String> failed = new TreeSet<>();
    Set<String> nulled = new TreeSet<>();
    boolean protectedFailed = false;
    for (int i = 0; i < values.length; i++) {
      FieldSpec field = fields.get(i);
      String key = presentKey(map, field);
      if (key == null) {
        if (field.required()) {
          failed.add(field.wire());
        }
        values[i] = field.defaultValue();
        continue;
      }
      List<String> paths = null;
      try {
        values[i] = value(field.type(), map.get(key), ctx);
        if (values[i] == null && !field.nullable()) {
          paths = List.of(key);
        }
      } catch (RuntimeException e) {
        paths = subPaths(key, e);
      }
      if (paths == null) {
        continue;
      }
      values[i] = null;
      if (field.protectedKey()) {
        protectedFailed = true;
        failed.addAll(paths);
      } else if (field.lenient() && field.nullable() && !nested) {
        nulled.add(key);
      } else {
        failed.addAll(paths);
      }
    }
    if (!failed.isEmpty()) {
      throw new RecordFailure(List.copyOf(failed), protectedFailed);
    }
    if (!nulled.isEmpty()) {
      ctx.onLenientFields().accept(subject, List.copyOf(nulled));
    }
    return spec.create(new Values(values, raw(map), extra(map, spec.wires())));
  }

  /**
   * The redacted {@code raw} of a wire object: an unmodifiable copy in wire order, in which the
   * value of every redacted key (§13, any case, any depth) is {@code ***}, JSON numbers are exact
   * {@code BigDecimal}s (a number outside the range every supported JDK's {@code BigDecimal} holds,
   * such as {@code 1e2147483648}, is kept as its exact text {@code String}: {@link
   * JsonNumber#exactValue}), and nested objects and arrays are unmodifiable copies.
   */
  public static Map<String, Object> raw(Map<?, ?> wire) {
    return copyMap(wire, true, 0);
  }

  /**
   * The {@code extra} of a wire object: the keys not in {@code known}, with their values as
   * received (JSON numbers as exact {@code BigDecimal}s, or their text {@code String} when the
   * exponent is out of range, as in {@link #raw}; unmodifiable copies), in wire order.
   */
  public static Map<String, Object> extra(Map<?, ?> wire, Set<String> known) {
    Map<String, Object> out = new LinkedHashMap<>();
    for (Map.Entry<?, ?> entry : wire.entrySet()) {
      String key = String.valueOf(entry.getKey());
      if (!known.contains(key)) {
        out.put(key, copy(entry.getValue(), false, 1));
      }
    }
    return Collections.unmodifiableMap(out);
  }

  /**
   * The lookup key of an open-enum value: trimmed as Python's {@code str.strip()} does (Unicode
   * whitespace) and upper-cased.
   */
  public static String enumKey(String value) {
    return Whitespace.strip(value).toUpperCase(Locale.ROOT);
  }

  /**
   * A list component as the generated records store it: {@code null} becomes an empty list,
   * anything else an unmodifiable copy ({@code List.copyOf}: a {@code null} item is refused with
   * {@code NullPointerException}).
   */
  public static <T> List<T> list(@Nullable List<T> list) {
    return list == null ? List.of() : List.copyOf(list);
  }

  /**
   * A {@code raw} or {@code extra} component as the generated records store it: {@code null}
   * becomes an empty map, anything else an unmodifiable copy in the same order that keeps JSON
   * {@code null} values (never {@code Map.copyOf}, which refuses them). The copy is shallow.
   */
  public static Map<String, Object> map(@Nullable Map<String, Object> map) {
    return map == null ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(map));
  }

  /**
   * The key {@code field} is read from: its wire key when present, else its first present alias
   * (Python's {@code AliasChoices} order), else {@code null}.
   */
  private static @Nullable String presentKey(Map<?, ?> map, FieldSpec field) {
    if (map.containsKey(field.wire())) {
      return field.wire();
    }
    for (String alias : field.aliases()) {
      if (map.containsKey(alias)) {
        return alias;
      }
    }
    return null;
  }

  private static @Nullable Object value(FieldType type, @Nullable Object value, ParseContext ctx) {
    if (type instanceof Scalar scalar) {
      return switch (scalar) {
        case PRICE -> FieldTypes.price(value);
        case STREAM_PRICE -> FieldTypes.streamPrice(value);
        case VOLUME -> FieldTypes.volume(value);
        case QUANTITY -> FieldTypes.quantity(value);
        case EPOCH_TIME -> FieldTypes.epochTime(value);
        case IST_DATE_TIME -> FieldTypes.istDateTime(value, ctx.shapes(), ctx.onUnknownShape());
        case STR -> FieldTypes.str(value);
        case OBJECT -> object(value);
      };
    }
    if (type instanceof EnumOf e) {
      return enumValue(e, value);
    }
    if (type instanceof ListOf list) {
      return list(list.item(), value, ctx);
    }
    if (type instanceof ModelOf model) {
      return value == null ? null : record(model.spec(), value, ctx, true);
    }
    throw new IllegalStateException("unknown field type");
  }

  /** Python's {@code _enum_or_str}: blank is null, a number is its text, unknown is kept. */
  private static @Nullable Object enumValue(EnumOf type, @Nullable Object value) {
    String text = FieldTypes.str(value);
    if (text == null || Whitespace.isBlank(text)) {
      return null;
    }
    return type.lookup().apply(text);
  }

  private static @Nullable Object object(@Nullable Object value) {
    if (value == null) {
      return null;
    }
    if (!(value instanceof Map<?, ?> map)) {
      throw new FieldFailure(List.of());
    }
    return copyMap(map, false, 1);
  }

  private static @Nullable Object list(FieldType item, @Nullable Object value, ParseContext ctx) {
    if (value == null) {
      return null;
    }
    if (!(value instanceof List<?> items)) {
      throw new FieldFailure(List.of());
    }
    List<Object> out = new ArrayList<>(items.size());
    for (int i = 0; i < items.size(); i++) {
      Object parsed;
      try {
        parsed = value(item, items.get(i), ctx);
      } catch (RuntimeException e) {
        throw new FieldFailure(subPaths(String.valueOf(i), e));
      }
      if (parsed == null) {
        throw new FieldFailure(List.of(String.valueOf(i)));
      }
      out.add(parsed);
    }
    return Collections.unmodifiableList(out);
  }

  /**
   * The dotted paths below {@code prefix} named by a nested failure; anything but a field failure
   * propagates (it is a bug, not bad data).
   */
  private static List<String> subPaths(String prefix, RuntimeException error) {
    List<String> inner;
    if (error instanceof FieldFailure f) {
      inner = f.paths;
    } else if (error instanceof RecordFailure r) {
      inner = r.fields;
    } else if (error instanceof FieldParseException) {
      inner = List.of();
    } else {
      throw error;
    }
    if (inner.isEmpty()) {
      return List.of(prefix);
    }
    List<String> out = new ArrayList<>(inner.size());
    for (String path : inner) {
      out.add(prefix + "." + path);
    }
    return out;
  }

  private static Map<String, Object> copyMap(Map<?, ?> map, boolean mask, int depth) {
    Map<String, Object> out = new LinkedHashMap<>();
    for (Map.Entry<?, ?> entry : map.entrySet()) {
      String key = String.valueOf(entry.getKey());
      boolean secret = mask && Redactor.isSensitiveKey(key);
      out.put(key, secret ? Redactor.MASK : copy(entry.getValue(), mask, depth + 1));
    }
    return Collections.unmodifiableMap(out);
  }

  private static @Nullable Object copy(@Nullable Object value, boolean mask, int depth) {
    if (value instanceof JsonNumber number) {
      return number.exactValue();
    }
    if (!(value instanceof Map<?, ?>) && !(value instanceof List<?>)) {
      return value;
    }
    if (depth >= MAX_DEPTH) {
      return Redactor.TOO_DEEP;
    }
    if (value instanceof Map<?, ?> map) {
      return copyMap(map, mask, depth);
    }
    List<?> items = (List<?>) value;
    List<@Nullable Object> out = new ArrayList<>(items.size());
    for (Object item : items) {
      out.add(copy(item, mask, depth + 1));
    }
    return Collections.unmodifiableList(out);
  }

  /**
   * A record that failed (§7.2): its sorted failing paths (empty: not a JSON object) and whether a
   * protected key failed. Internal and cheap (no stack trace): {@link #parse} turns the outermost
   * one into the public {@link ModelParseException}.
   */
  private static final class RecordFailure extends RuntimeException {

    private static final long serialVersionUID = 1L;

    @SuppressWarnings("serial") // never serialized: caught inside this class
    private final List<String> fields;

    private final boolean protectedKey;

    RecordFailure(List<String> fields, boolean protectedKey) {
      super(null, null, false, false);
      this.fields = fields;
      this.protectedKey = protectedKey;
    }
  }

  /** A field value that failed below a list or object; carries the failing paths only. */
  private static final class FieldFailure extends RuntimeException {

    private static final long serialVersionUID = 1L;

    @SuppressWarnings("serial") // never serialized: caught inside this class
    private final List<String> paths;

    FieldFailure(List<String> paths) {
      super(null, null, false, false);
      this.paths = paths;
    }
  }
}
