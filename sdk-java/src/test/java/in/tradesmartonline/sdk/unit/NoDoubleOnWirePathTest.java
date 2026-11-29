package in.tradesmartonline.sdk.unit;

import static org.assertj.core.api.Assertions.assertThat;

import in.tradesmartonline.sdk.support.CompiledClasses;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.GenericArrayType;
import java.lang.reflect.Method;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.RecordComponent;
import java.lang.reflect.Type;
import java.lang.reflect.WildcardType;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

/**
 * No binary floating point on the wire path (a rule of this SDK): no field, record component,
 * parameter or return type of {@code double}, {@code float}, {@code Double} or {@code Float} (also
 * inside arrays and type arguments) in {@code impl.wire}, {@code impl.transport}, {@code
 * impl.endpoints}, {@code impl.json}, {@code impl.models} or the response models, by reflection
 * over the compiled classes (nested, anonymous and lambda bodies included). The only exceptions are
 * {@link #EXEMPT} and the whole packages of {@link #EXEMPT_PACKAGES}, which are not scanned.
 */
class NoDoubleOnWirePathTest {

  private static final String ROOT = "in.tradesmartonline.sdk";

  /** The scanned packages. The models package is scanned whole: every component is checked. */
  private static final List<String> PACKAGES =
      List.of(
          "impl.wire", "impl.transport", "impl.endpoints", "impl.json", "impl.models", "models");

  /** {@code <class>#<member>(<parameter types>)} allowed to carry a double, with the reason. */
  private static final Map<String, String> EXEMPT =
      Map.of(
          "impl.wire.PriceText#fromDouble(double)",
          "the builders' double price input at the edge (the exemption the plan gives PriceText.of,"
              + " whose double input moved here): it returns the shortest decimal as a BigDecimal"
              + " or the NOT_FINITE marker, never a Double, so no double is held or sent",
          "impl.transport.JdkTransport#duration(double)",
          "a ClientConfig timeout in seconds (the contract types durations as float) converted to"
              + " a java.time.Duration for the HTTP client: not a price, money or volume, never"
              + " written to a request");

  /** Packages exempt as a whole (relative to the root), never in {@link #PACKAGES}, with why. */
  private static final Map<String, String> EXEMPT_PACKAGES =
      Map.of(
          "greeks",
          "option Greeks and implied volatility are model maths on double by design"
              + " (sdk-behaviour.md §10: floats in, floats or null out); nothing in the package"
              + " reaches the wire, and prices sent to the API stay BigDecimal");

  @Test
  void theExemptPackagesAreNotScannedAndStillCarryDoubles() {
    for (Map.Entry<String, String> exempt : EXEMPT_PACKAGES.entrySet()) {
      assertThat(PACKAGES).doesNotContain(exempt.getKey());
      assertThat(exempt.getValue()).as("reason").isNotBlank();
      List<Class<?>> classes = CompiledClasses.inPackage(ROOT + "." + exempt.getKey());
      assertThat(classes).as("classes in %s", exempt.getKey()).isNotEmpty();
      Set<String> found = new TreeSet<>();
      for (Class<?> type : classes) {
        scan(type, found);
      }
      assertThat(found).as("the exemption of %s is still needed", exempt.getKey()).isNotEmpty();
    }
  }

  @Test
  void noDoubleOrFloatOnTheWirePath() {
    Set<String> found = new TreeSet<>();
    for (String pkg : PACKAGES) {
      List<Class<?>> classes = CompiledClasses.inPackage(ROOT + "." + pkg);
      assertThat(classes).as("classes in %s", pkg).isNotEmpty();
      for (Class<?> type : classes) {
        scan(type, found);
      }
    }
    assertThat(found).isEqualTo(new TreeSet<>(EXEMPT.keySet()));
  }

  private static void scan(Class<?> type, Set<String> found) {
    String owner = type.getName().substring(ROOT.length() + 1);
    for (Field field : type.getDeclaredFields()) {
      if (floating(field.getGenericType())) {
        found.add(owner + "#" + field.getName());
      }
    }
    if (type.isRecord()) {
      for (RecordComponent component : type.getRecordComponents()) {
        if (floating(component.getGenericType())) {
          found.add(owner + "#" + component.getName() + "()");
        }
      }
    }
    for (Method method : type.getDeclaredMethods()) {
      if (floating(method.getGenericReturnType())
          || Arrays.stream(method.getGenericParameterTypes()).anyMatch(t -> floating(t))) {
        found.add(owner + "#" + method.getName() + signature(method.getParameterTypes()));
      }
    }
    for (Constructor<?> constructor : type.getDeclaredConstructors()) {
      if (Arrays.stream(constructor.getGenericParameterTypes()).anyMatch(t -> floating(t))) {
        found.add(owner + "#<init>" + signature(constructor.getParameterTypes()));
      }
    }
  }

  private static String signature(Class<?>[] parameters) {
    return Arrays.stream(parameters)
        .map(Class::getSimpleName)
        .collect(Collectors.joining(", ", "(", ")"));
  }

  private static boolean floating(Type type) {
    if (type instanceof Class<?> c) {
      if (c.isArray()) {
        return floating(c.getComponentType());
      }
      return c == double.class || c == float.class || c == Double.class || c == Float.class;
    }
    if (type instanceof ParameterizedType p) {
      return Arrays.stream(p.getActualTypeArguments()).anyMatch(t -> floating(t));
    }
    if (type instanceof GenericArrayType a) {
      return floating(a.getGenericComponentType());
    }
    if (type instanceof WildcardType w) {
      return Arrays.stream(w.getUpperBounds()).anyMatch(t -> floating(t))
          || Arrays.stream(w.getLowerBounds()).anyMatch(t -> floating(t));
    }
    return false;
  }
}
