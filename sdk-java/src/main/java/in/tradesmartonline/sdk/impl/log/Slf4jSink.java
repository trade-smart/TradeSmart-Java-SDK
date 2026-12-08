package in.tradesmartonline.sdk.impl.log;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.helpers.MessageFormatter;

/**
 * The SLF4J side of {@link SdkLog}. Loaded only when SLF4J is on the class or module path, so no
 * other SDK class needs SLF4J at run time.
 */
final class Slf4jSink implements SdkLog.Sink {

  private final Logger logger;

  private Slf4jSink(Logger logger) {
    this.logger = logger;
  }

  /** A sink writing to the SLF4J logger called {@code name}. */
  static SdkLog.Sink create(String name) {
    return new Slf4jSink(LoggerFactory.getLogger(name));
  }

  @Override
  public boolean enabled(SdkLog.Level level) {
    return switch (level) {
      case DEBUG -> logger.isDebugEnabled();
      case INFO -> logger.isInfoEnabled();
      case WARN -> logger.isWarnEnabled();
      case ERROR -> logger.isErrorEnabled();
    };
  }

  /**
   * The text written for one call: the message formatted with the already redacted {@code args},
   * redacted again as text, cleaned of control and bidi control characters ({@link
   * ServerText#clean(String)}, no cut) and redacted once more. A value may carry server text, so a
   * log line never holds a line break, an escape sequence or a text-direction override. Shared with
   * {@code CapturedLog}, so a test sees what SLF4J gets.
   */
  static String format(String format, @Nullable Object[] args) {
    return ServerText.redactAndClean(MessageFormatter.basicArrayFormat(format, args));
  }

  @Override
  public void write(SdkLog.Level level, String format, @Nullable Object[] args) {
    // The arguments hold no Throwable any more (redacted to text), so nothing is taken as one.
    String message = format(format, args);
    switch (level) {
      case DEBUG -> logger.debug(message);
      case INFO -> logger.info(message);
      case WARN -> logger.warn(message);
      case ERROR -> logger.error(message);
    }
  }
}
