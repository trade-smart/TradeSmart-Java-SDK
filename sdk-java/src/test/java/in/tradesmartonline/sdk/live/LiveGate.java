package in.tradesmartonline.sdk.live;

import in.tradesmartonline.sdk.support.NetworkGuard;
import java.util.function.Function;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.extension.BeforeAllCallback;
import org.junit.jupiter.api.extension.ExtensionConfigurationException;
import org.junit.jupiter.api.extension.ExtensionContext;

/**
 * Decides whether the read-only live suite runs (sdk-behaviour.md §14): it is skipped unless {@code
 * TRADESMART_LIVE_TESTS=1}, and once opted in it refuses (fails) when JUnit runs tests in parallel
 * or outside the live profile ({@code ./mvnw -o test -Plive}, the {@code live} service). Register
 * it with {@code @ExtendWith(LiveGate.class)}.
 */
public final class LiveGate implements BeforeAllCallback {

  /** The opt-in variable; the suite runs only when it is exactly {@code 1}. */
  public static final String OPT_IN = "TRADESMART_LIVE_TESTS";

  private static final String PARALLEL = "junit.jupiter.execution.parallel.enabled";

  /** Created by JUnit. */
  public LiveGate() {}

  /** {@return why the suite is skipped, or {@code null} when the owner opted in} */
  public static @Nullable String skipReason(Function<String, @Nullable String> env) {
    return "1".equals(env.apply(OPT_IN))
        ? null
        : OPT_IN + " is not 1: the read-only live suite is opt-in";
  }

  /**
   * {@return why an opted-in run must not go ahead, or {@code null} when it may}
   *
   * @param parallel whether JUnit parallel execution is on
   * @param liveRun whether the test JVM was started by the live profile ({@link
   *     NetworkGuard#liveRun()})
   */
  public static @Nullable String refusal(boolean parallel, boolean liveRun) {
    if (parallel) {
      return "the live suite runs serially and refuses JUnit parallel execution:"
          + " run it with ./mvnw -o test -Plive";
    }
    if (!liveRun) {
      return "the live suite runs only in the live profile: ./mvnw -o test -Plive"
          + " (the live service)";
    }
    return null;
  }

  @Override
  public void beforeAll(ExtensionContext context) {
    String skip = skipReason(System::getenv);
    Assumptions.assumeTrue(skip == null, skip);
    boolean parallel =
        context.getConfigurationParameter(PARALLEL).map(Boolean::parseBoolean).orElse(false);
    String refusal = refusal(parallel, NetworkGuard.liveRun());
    if (refusal != null) {
      throw new ExtensionConfigurationException(refusal);
    }
  }
}
