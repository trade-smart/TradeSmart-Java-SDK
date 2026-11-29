package in.tradesmartonline.sdk.support;

import in.tradesmartonline.sdk.TradeSmart;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.lang.module.ModuleDescriptor;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;

/**
 * The SDK's compiled main classes, read from the output folder of the build that runs the tests
 * ({@code target/classes}, or a JDK profile's own folder): the module descriptor and the classes of
 * one package, loaded without initialising them.
 */
public final class CompiledClasses {

  private CompiledClasses() {}

  /** The folder holding {@code module-info.class} and the SDK's packages. */
  public static Path root() {
    try {
      return Path.of(TradeSmart.class.getProtectionDomain().getCodeSource().getLocation().toURI());
    } catch (URISyntaxException e) {
      throw new IllegalStateException(e);
    }
  }

  /** The compiled {@code module-info}. */
  public static ModuleDescriptor module() {
    try (InputStream in = Files.newInputStream(root().resolve("module-info.class"))) {
      return ModuleDescriptor.read(in);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  /**
   * Every class compiled into {@code packageName} (nested, local and anonymous classes included;
   * sub-packages excluded), sorted by name.
   */
  public static List<Class<?>> inPackage(String packageName) {
    Path folder = root().resolve(packageName.replace('.', '/'));
    try (Stream<Path> files = Files.list(folder)) {
      return files
          .map(p -> p.getFileName().toString())
          .filter(n -> n.endsWith(".class") && !n.equals("package-info.class"))
          .map(n -> packageName + "." + n.substring(0, n.length() - ".class".length()))
          .sorted()
          .<Class<?>>map(CompiledClasses::load)
          .toList();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private static Class<?> load(String name) {
    try {
      return Class.forName(name, false, CompiledClasses.class.getClassLoader());
    } catch (ClassNotFoundException e) {
      throw new IllegalStateException(e);
    }
  }
}
