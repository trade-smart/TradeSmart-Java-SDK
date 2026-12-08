package in.tradesmartonline.sdk.impl.log;

import java.util.Set;
import org.jspecify.annotations.Nullable;

/**
 * The SDK's logger: one of the logger names of sdk-behaviour.md §13 over SLF4J, redacting
 * everything.
 *
 * <p>Each argument is redacted first ({@link Redactor#redactValue}: maps and lists by key, strings
 * by pattern, a {@code Throwable} as its type name and redacted message, so a stack trace is never
 * logged), the message is formatted with SLF4J's {@code {}} placeholders, and the formatted text is
 * redacted again, cleaned of control and bidi control characters and redacted once more before it
 * reaches SLF4J as a plain message. The SDK never configures logging. A logger never throws:
 * whatever the backend throws is dropped.
 *
 * <p>When {@code org.slf4j.LoggerFactory} cannot be loaded (checked once) every logger is a no-op,
 * so the SDK runs from its single jar without SLF4J on the class path. This class names no SLF4J
 * type; only {@link Slf4jSink} does, and it is loaded only when SLF4J is present.
 */
public final class SdkLog {

  /** The logger names of §13: the root and its four children. */
  private static final Set<String> NAMES =
      Set.of(
          "tradesmart",
          "tradesmart.transport",
          "tradesmart.orders",
          "tradesmart.stream",
          "tradesmart.instruments");

  private static final boolean SLF4J = detectSlf4j();

  private final String name;
  private final @Nullable Sink sink;

  /** A logger writing to {@code sink} ({@code null}: a no-op); {@link #of} is the public way. */
  SdkLog(String name, @Nullable Sink sink) {
    this.name = name;
    this.sink = sink;
  }

  /**
   * The logger called {@code name}.
   *
   * @throws IllegalArgumentException when {@code name} is not one of the §13 logger names
   */
  public static SdkLog of(String name) {
    if (!NAMES.contains(name)) {
      throw new IllegalArgumentException("not an SDK logger name: " + name);
    }
    return new SdkLog(name, SLF4J ? createSink(name) : null);
  }

  /** The SLF4J sink, or {@code null} (a no-op) when the SLF4J setup fails. */
  private static @Nullable Sink createSink(String name) {
    try {
      return Slf4jSink.create(name);
    } catch (Exception | LinkageError ignored) {
      return null;
    }
  }

  /** Whether SLF4J was found when this class was loaded; without it every logger is a no-op. */
  public static boolean slf4jAvailable() {
    return SLF4J;
  }

  /** The logger's name. */
  public String name() {
    return name;
  }

  /** Whether DEBUG messages are written (false without SLF4J). */
  public boolean isDebugEnabled() {
    Sink s = sink;
    if (s == null) {
      return false;
    }
    try {
      return s.enabled(Level.DEBUG);
    } catch (Throwable t) {
      rethrowIfFatal(t);
      return false;
    }
  }

  /** Logs at DEBUG; {@code args} fill the {@code {}} placeholders after redaction. */
  public void debug(String format, @Nullable Object... args) {
    log(Level.DEBUG, format, args);
  }

  /** Logs at INFO; {@code args} fill the {@code {}} placeholders after redaction. */
  public void info(String format, @Nullable Object... args) {
    log(Level.INFO, format, args);
  }

  /** Logs at WARN; {@code args} fill the {@code {}} placeholders after redaction. */
  public void warn(String format, @Nullable Object... args) {
    log(Level.WARN, format, args);
  }

  /** Logs at ERROR; {@code args} fill the {@code {}} placeholders after redaction. */
  public void error(String format, @Nullable Object... args) {
    log(Level.ERROR, format, args);
  }

  @Override
  public String toString() {
    return "SdkLog[" + name + "]";
  }

  /**
   * Redacts and writes one message. Anything the redaction, the formatting or the SLF4J backend
   * throws (an exception, a {@code LinkageError} from an incompatible slf4j-api, or any other
   * {@code Error} such as a {@code StackOverflowError} or an {@code AssertionError}) is dropped: a
   * failing logger must never disturb the call that logged, an order call above all. Only a {@code
   * VirtualMachineError} other than a stack overflow (out of memory, an internal JVM error) still
   * propagates.
   */
  private void log(Level level, String format, @Nullable Object[] args) {
    Sink s = sink;
    if (s == null) {
      return;
    }
    try {
      if (!s.enabled(level)) {
        return;
      }
      @Nullable Object[] safe = new @Nullable Object[args.length];
      for (int i = 0; i < args.length; i++) {
        safe[i] = Redactor.redactValue(args[i]);
      }
      s.write(level, format, safe);
    } catch (Throwable t) {
      // Dropped on purpose (see above); there is nowhere safe to report it.
      rethrowIfFatal(t);
    }
  }

  /**
   * Rethrows {@code t} when it is a {@code VirtualMachineError} other than a {@code
   * StackOverflowError} (out of memory, an internal JVM error): the JVM is then unusable. A stack
   * overflow inside the backend is local to the log call and is unwound by the time it is caught.
   */
  private static void rethrowIfFatal(Throwable t) {
    if (t instanceof VirtualMachineError e && !(t instanceof StackOverflowError)) {
      throw e;
    }
  }

  private static boolean detectSlf4j() {
    try {
      Class.forName("org.slf4j.LoggerFactory", false, SdkLog.class.getClassLoader());
      return true;
    } catch (ClassNotFoundException | LinkageError e) {
      return false;
    }
  }

  /** The log levels the SDK uses. */
  enum Level {
    DEBUG,
    INFO,
    WARN,
    ERROR
  }

  /** Where formatted messages go; the only implementation is {@link Slf4jSink}. */
  interface Sink {
    boolean enabled(Level level);

    /**
     * Formats {@code format} with the already redacted {@code args}, redacts it, cleans control and
     * bidi control characters, and writes it.
     */
    void write(Level level, String format, @Nullable Object[] args);
  }
}
