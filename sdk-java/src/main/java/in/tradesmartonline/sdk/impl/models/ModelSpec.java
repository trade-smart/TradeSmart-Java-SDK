package in.tradesmartonline.sdk.impl.models;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Function;

/**
 * The specification of one generated model: its name, its fields in definition order, and the
 * factory that builds the record from the parsed values.
 *
 * @param <T> the model type
 */
public final class ModelSpec<T> {

  private final String name;
  private final List<FieldSpec> fields;
  private final Set<String> wires;
  private final Function<Values, T> factory;

  private ModelSpec(String name, Function<Values, T> factory, List<FieldSpec> fields) {
    this.name = name;
    this.factory = factory;
    this.fields = fields;
    Set<String> keys = new HashSet<>();
    for (FieldSpec field : fields) {
      List<String> own = new ArrayList<>(field.aliases());
      own.add(0, field.wire());
      for (String key : own) {
        if (!keys.add(key)) {
          throw new IllegalArgumentException(name + ": duplicate wire key " + key);
        }
      }
    }
    this.wires = Set.copyOf(keys);
  }

  /** A model named {@code name}, built by {@code factory}, with {@code fields} in order. */
  public static <T> ModelSpec<T> of(String name, Function<Values, T> factory, FieldSpec... fields) {
    return new ModelSpec<>(name, factory, List.of(fields));
  }

  /** The model name. */
  public String name() {
    return name;
  }

  /** The fields in definition order. */
  public List<FieldSpec> fields() {
    return fields;
  }

  /** The wire keys the model names, aliases included. */
  public Set<String> wires() {
    return wires;
  }

  T create(Values values) {
    return factory.apply(values);
  }
}
