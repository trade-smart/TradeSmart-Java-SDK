package in.tradesmartonline.sdk.unit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * The SDK runs from its single jar without SLF4J: {@code SdkLog} loaded where {@code org.slf4j}
 * cannot be found becomes a no-op instead of failing.
 */
class SdkLogNoSlf4jTest {

  private static final String SDK_LOG = "in.tradesmartonline.sdk.impl.log.SdkLog";

  @Test
  void logsWithoutThrowingWhenSlf4jIsMissing() throws Exception {
    ClassLoader loader = new HidingLoader(SdkLogNoSlf4jTest.class.getClassLoader());
    assertThatThrownBy(() -> loader.loadClass("org.slf4j.LoggerFactory"))
        .isInstanceOf(ClassNotFoundException.class);

    Class<?> sdkLog = loader.loadClass(SDK_LOG);
    assertThat(sdkLog.getClassLoader()).isSameAs(loader);
    assertThat(sdkLog.getMethod("slf4jAvailable").invoke(null)).isEqualTo(false);

    Object log = sdkLog.getMethod("of", String.class).invoke(null, "tradesmart.orders");
    for (String level : new String[] {"debug", "info", "warn", "error"}) {
      Method method = sdkLog.getMethod(level, String.class, Object[].class);
      method.invoke(log, "token {}", new Object[] {"Bearer abc", Map.of("code", "x")});
    }
    assertThat(sdkLog.getMethod("isDebugEnabled").invoke(log)).isEqualTo(false);
    assertThat(sdkLog.getMethod("name").invoke(log)).isEqualTo("tradesmart.orders");
  }

  /** Defines the SDK's classes itself (child first) and hides every {@code org.slf4j} class. */
  private static final class HidingLoader extends ClassLoader {

    HidingLoader(ClassLoader parent) {
      super(parent);
    }

    @Override
    protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
      if (name.startsWith("org.slf4j.")) {
        throw new ClassNotFoundException(name);
      }
      if (!name.startsWith("in.tradesmartonline.sdk.")) {
        return super.loadClass(name, resolve);
      }
      synchronized (getClassLoadingLock(name)) {
        Class<?> loaded = findLoadedClass(name);
        if (loaded == null) {
          loaded = define(name);
        }
        if (resolve) {
          resolveClass(loaded);
        }
        return loaded;
      }
    }

    private Class<?> define(String name) throws ClassNotFoundException {
      String resource = name.replace('.', '/') + ".class";
      try (InputStream in = getParent().getResourceAsStream(resource)) {
        if (in == null) {
          throw new ClassNotFoundException(name);
        }
        byte[] bytes = in.readAllBytes();
        return defineClass(name, bytes, 0, bytes.length);
      } catch (IOException e) {
        throw new ClassNotFoundException(name, e);
      }
    }
  }
}
