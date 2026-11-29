package in.tradesmartonline.sdk.support;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Map;
import java.util.stream.Stream;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.extension.AfterEachCallback;
import org.junit.jupiter.api.extension.BeforeAllCallback;
import org.junit.jupiter.api.extension.BeforeEachCallback;
import org.junit.jupiter.api.extension.ExtensionContext;

/**
 * The environment a test hands to SDK code (saved-login isolation), never the real process
 * environment: a copy of it without any {@code TRADESMART_*} value, in which {@code
 * TRADESMART_TOKEN_FILE}, {@code HOME}, {@code USERPROFILE}, {@code APPDATA}, {@code LOCALAPPDATA},
 * {@code XDG_CONFIG_HOME} and {@code XDG_CACHE_HOME} point into a fresh temporary folder created
 * for each test class (and deleted after it). The token file's folder exists and is empty.
 *
 * <p>Registered for every test class through {@code META-INF/services}. SDK code reads the
 * environment through an injectable {@code Function<String,String>}: pass {@code
 * TestEnvironment.current()::get}.
 */
public final class TestEnvironment
    implements BeforeAllCallback, BeforeEachCallback, AfterEachCallback {

  /** The token file variable; its folder is created empty. */
  static final String TOKEN_FILE = "TRADESMART_TOKEN_FILE";

  private static final ExtensionContext.Namespace NAMESPACE =
      ExtensionContext.Namespace.create(TestEnvironment.class);
  private static final ThreadLocal<@Nullable Map<String, String>> CURRENT = new ThreadLocal<>();

  /** Created by JUnit's extension auto-detection. */
  public TestEnvironment() {}

  /**
   * The isolated environment of the running test (immutable).
   *
   * @throws IllegalStateException outside a test method's thread
   */
  public static Map<String, String> current() {
    Map<String, String> env = CURRENT.get();
    if (env == null) {
      throw new IllegalStateException("TestEnvironment.current() is only available inside a test");
    }
    return env;
  }

  @Override
  public void beforeAll(ExtensionContext context) throws IOException {
    context.getStore(NAMESPACE).put(Folder.class, Folder.create());
  }

  @Override
  public void beforeEach(ExtensionContext context) {
    Folder folder = context.getStore(NAMESPACE).get(Folder.class, Folder.class);
    if (folder == null) {
      throw new IllegalStateException("TestEnvironment: no folder for " + context.getUniqueId());
    }
    CURRENT.set(folder.env());
  }

  @Override
  public void afterEach(ExtensionContext context) {
    CURRENT.remove();
  }

  /** One test class's temporary folder and environment; closed (deleted) by the JUnit store. */
  private record Folder(Path root, Map<String, String> env) implements AutoCloseable {

    static Folder create() throws IOException {
      Path root = Files.createTempDirectory("tradesmart-test-");
      Path tokenFolder = Files.createDirectory(root.resolve("token"));
      Map<String, String> env = new HashMap<>();
      System.getenv()
          .forEach(
              (name, value) -> {
                if (!name.startsWith("TRADESMART_")) {
                  env.put(name, value);
                }
              });
      env.put(TOKEN_FILE, tokenFolder.resolve("token.json").toString());
      env.put("HOME", folder(root, "home"));
      env.put("USERPROFILE", folder(root, "userprofile"));
      env.put("APPDATA", folder(root, "appdata"));
      env.put("LOCALAPPDATA", folder(root, "localappdata"));
      env.put("XDG_CONFIG_HOME", folder(root, "xdg-config"));
      env.put("XDG_CACHE_HOME", folder(root, "xdg-cache"));
      return new Folder(root, Map.copyOf(env));
    }

    private static String folder(Path root, String name) throws IOException {
      return Files.createDirectory(root.resolve(name)).toString();
    }

    @Override
    public void close() {
      try (Stream<Path> walk = Files.walk(root)) {
        for (Path path : walk.sorted(Comparator.reverseOrder()).toList()) {
          Files.deleteIfExists(path);
        }
      } catch (IOException e) {
        throw new UncheckedIOException(e);
      }
    }
  }
}
