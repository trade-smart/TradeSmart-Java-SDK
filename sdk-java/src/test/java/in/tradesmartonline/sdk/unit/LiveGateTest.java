package in.tradesmartonline.sdk.unit;

import static org.assertj.core.api.Assertions.assertThat;

import in.tradesmartonline.sdk.live.LiveGate;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * When the read-only live suite runs (sdk-behaviour.md §14): only with {@code
 * TRADESMART_LIVE_TESTS=1} (otherwise it is skipped), and never with JUnit parallel execution on or
 * outside the live profile (it refuses: fails with the reason).
 */
class LiveGateTest {

  @Test
  void theSuiteIsSkippedUnlessTheOptInIsExactlyOne() {
    assertThat(LiveGate.skipReason(Map.<String, String>of()::get))
        .contains("TRADESMART_LIVE_TESTS");
    assertThat(LiveGate.skipReason(Map.of("TRADESMART_LIVE_TESTS", "0")::get)).isNotNull();
    assertThat(LiveGate.skipReason(Map.of("TRADESMART_LIVE_TESTS", "true")::get)).isNotNull();
    assertThat(LiveGate.skipReason(Map.of("TRADESMART_LIVE_TESTS", "1")::get)).isNull();
  }

  @Test
  void itRefusesParallelExecution() {
    assertThat(LiveGate.refusal(true, true)).contains("parallel").contains("-Plive");
  }

  @Test
  void itRefusesARunOutsideTheLiveProfile() {
    assertThat(LiveGate.refusal(false, false)).contains("-Plive");
  }

  @Test
  void aSerialRunInTheLiveProfileMayGoAhead() {
    assertThat(LiveGate.refusal(false, true)).isNull();
  }
}
