package in.tradesmartonline.sdk.impl.log;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.jspecify.annotations.Nullable;
import org.slf4j.helpers.MessageFormatter;

/**
 * An {@link SdkLog} whose lines are kept in memory for a test (every level enabled). The lines are
 * formatted and redacted exactly as {@link Slf4jSink} writes them. Thread-safe; one per test, so
 * tests running in parallel never see each other's lines.
 */
public final class CapturedLog {

  /**
   * One line.
   *
   * @param level {@code DEBUG}, {@code INFO}, {@code WARN} or {@code ERROR}
   * @param message the formatted, redacted message
   */
  public record Line(String level, String message) {}

  private final List<Line> lines = new CopyOnWriteArrayList<>();
  private final SdkLog log;

  private CapturedLog(String name) {
    this.log =
        new SdkLog(
            name,
            new SdkLog.Sink() {
              @Override
              public boolean enabled(SdkLog.Level level) {
                return true;
              }

              @Override
              public void write(SdkLog.Level level, String format, @Nullable Object[] args) {
                String message = Redactor.redact(MessageFormatter.basicArrayFormat(format, args));
                lines.add(new Line(level.name(), message));
              }
            });
  }

  /** A capturing logger called {@code name} (one of the §13 names). */
  public static CapturedLog create(String name) {
    SdkLog.of(name); // validates the name
    return new CapturedLog(name);
  }

  /** The logger to hand to the code under test. */
  public SdkLog log() {
    return log;
  }

  /** Every line so far, in order. */
  public List<Line> lines() {
    return List.copyOf(lines);
  }

  /** The messages at {@code level} ({@code DEBUG}, {@code INFO}, ...) so far. */
  public List<String> messages(String level) {
    return lines.stream().filter(l -> l.level().equals(level)).map(Line::message).toList();
  }

  /** Whether any line contains {@code needle}. */
  public boolean anyContains(String needle) {
    return lines.stream().anyMatch(l -> l.message().contains(needle));
  }

  /** Forgets the lines so far. */
  public void clear() {
    lines.clear();
  }
}
