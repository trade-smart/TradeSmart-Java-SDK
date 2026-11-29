package in.tradesmartonline.sdk.impl.log;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

/** A failing logging backend never reaches the call that logged (an order call above all). */
class SdkLogFailingSinkTest {

  @Test
  void anExceptionFromTheBackendIsDropped() {
    assertNeverThrows(new IllegalStateException("backend down"));
  }

  @Test
  void aLinkageErrorFromAnIncompatibleSlf4jIsDropped() {
    assertNeverThrows(new NoSuchMethodError("basicArrayFormat"));
  }

  @Test
  void anAssertionErrorFromTheBackendIsDropped() {
    assertNeverThrows(new AssertionError("backend assertion"));
  }

  @Test
  void aStackOverflowErrorFromTheBackendIsDropped() {
    assertNeverThrows(new StackOverflowError());
  }

  /** Only a {@code VirtualMachineError} (out of memory, an internal JVM error) still propagates. */
  @Test
  void anOutOfMemoryErrorIsNotSwallowed() {
    SdkLog.Sink sink =
        new SdkLog.Sink() {
          @Override
          public boolean enabled(SdkLog.Level level) {
            return true;
          }

          @Override
          public void write(SdkLog.Level level, String format, @Nullable Object[] args) {
            throw new OutOfMemoryError("synthetic");
          }
        };
    SdkLog log = new SdkLog("tradesmart.orders", sink);
    assertThatThrownBy(() -> log.info("a {}", "b")).isExactlyInstanceOf(OutOfMemoryError.class);
  }

  @Test
  void aCheckedExceptionThrownSneakilyIsDropped() {
    assertNeverThrows(new java.io.IOException("disk full"));
  }

  @Test
  void aFailingLevelCheckIsDropped() {
    SdkLog.Sink sink =
        new SdkLog.Sink() {
          @Override
          public boolean enabled(SdkLog.Level level) {
            throw new IllegalStateException("broken");
          }

          @Override
          public void write(SdkLog.Level level, String format, @Nullable Object[] args) {}
        };
    SdkLog log = new SdkLog("tradesmart.orders", sink);
    assertThatCode(() -> log.info("x {}", 1)).doesNotThrowAnyException();
    assertThat(log.isDebugEnabled()).isFalse();
  }

  @Test
  void aWorkingSinkStillGetsRedactedArguments() {
    AtomicInteger calls = new AtomicInteger();
    Object[][] seen = new Object[1][];
    SdkLog.Sink sink =
        new SdkLog.Sink() {
          @Override
          public boolean enabled(SdkLog.Level level) {
            return true;
          }

          @Override
          public void write(SdkLog.Level level, String format, @Nullable Object[] args) {
            calls.incrementAndGet();
            seen[0] = args;
          }
        };
    new SdkLog("tradesmart.orders", sink).warn("{} {}", "Bearer abc", Map.of("susertoken", "x"));
    assertThat(calls).hasValue(1);
    assertThat(List.of(seen[0])).containsExactly("Bearer ***", Map.of("susertoken", "***"));
  }

  private static void assertNeverThrows(Throwable failure) {
    SdkLog.Sink sink =
        new SdkLog.Sink() {
          @Override
          public boolean enabled(SdkLog.Level level) {
            return true;
          }

          @Override
          public void write(SdkLog.Level level, String format, @Nullable Object[] args) {
            SdkLogFailingSinkTest.<RuntimeException>sneakyThrow(failure);
          }
        };
    SdkLog log = new SdkLog("tradesmart.orders", sink);
    assertThatCode(
            () -> {
              log.debug("a {}", "b");
              log.info("a {}", "b");
              log.warn("a {}", "b");
              log.error("a {}", new IllegalStateException("c"));
            })
        .doesNotThrowAnyException();
    assertThat(log.isDebugEnabled()).isTrue();
  }

  @SuppressWarnings("unchecked")
  private static <T extends Throwable> void sneakyThrow(Throwable t) throws T {
    throw (T) t;
  }
}
