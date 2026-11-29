package in.tradesmartonline.sdk.unit;

import static org.assertj.core.api.Assertions.assertThat;

import in.tradesmartonline.sdk.support.NetworkGuard;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/**
 * The live suite is read-only (sdk-behaviour.md §14 "Live read-only suite"): no file under {@code
 * src/test/java/.../sdk/live/} may name a state-changing client method, {@code generateSession} or
 * the raw {@code request} escape hatch. The scan is deliberately crude (any mention counts,
 * comments included), so a forbidden call cannot hide behind formatting, a method reference or a
 * name passed to reflection.
 */
class LiveScanTest {

  private static final Path LIVE_DIR = Path.of("src/test/java/in/tradesmartonline/sdk/live");

  private static final List<String> FORBIDDEN_METHODS =
      List.of(
          "placeOrder",
          "placeSlicedOrder",
          "modifyOrder",
          "cancelOrder",
          "exitOrder",
          "placeGtt",
          "modifyGtt",
          "cancelGtt",
          "placeOco",
          "modifyOco",
          "cancelOco",
          "generateSession");

  /** The live-order driver (specifications/live-driver.md): its files and nothing else. */
  private static final Path DRIVER_DIR =
      Path.of("src/test/java/in/tradesmartonline/sdk/liveorders");

  private static final List<String> DRIVER_FILES =
      List.of("Driver.java", "DriverOffline.java", "DriverProtocol.java");

  /** A call ({@code .request (}), a method reference ({@code ::request}) or the quoted name. */
  private static final Pattern REQUEST =
      Pattern.compile("\\brequest\\s*\\(|::\\s*request\\b|\"request\"");

  /** Every forbidden construct in {@code source}, as readable labels. */
  static List<String> forbiddenIn(String source) {
    List<String> found = new ArrayList<>();
    for (String name : FORBIDDEN_METHODS) {
      if (Pattern.compile("\\b" + name + "\\b").matcher(source).find()) {
        found.add(name);
      }
    }
    if (REQUEST.matcher(source).find()) {
      found.add("request(");
    }
    return found;
  }

  private static List<Path> liveFiles() throws IOException {
    try (Stream<Path> walk = Files.walk(LIVE_DIR)) {
      return walk.filter(Files::isRegularFile).sorted().toList();
    }
  }

  @Test
  void theScannerFlagsEachForbiddenCall() {
    assertThat(forbiddenIn("client.placeOrder(params)")).containsExactly("placeOrder");
    assertThat(forbiddenIn("client . modifyOrder (id, p)")).containsExactly("modifyOrder");
    assertThat(forbiddenIn("c.cancelOrder(id)")).containsExactly("cancelOrder");
    assertThat(forbiddenIn("c.exitOrder(id, Product.MIS)")).containsExactly("exitOrder");
    assertThat(forbiddenIn("c.placeSlicedOrder(p)")).containsExactly("placeSlicedOrder");
    assertThat(forbiddenIn("c.placeGtt(p)")).containsExactly("placeGtt");
    assertThat(forbiddenIn("c.modifyGtt(id, p)")).containsExactly("modifyGtt");
    assertThat(forbiddenIn("c.cancelGtt(id)")).containsExactly("cancelGtt");
    assertThat(forbiddenIn("c.placeOco(p)")).containsExactly("placeOco");
    assertThat(forbiddenIn("c.modifyOco(id, p)")).containsExactly("modifyOco");
    assertThat(forbiddenIn("c.cancelOco(id)")).containsExactly("cancelOco");
    assertThat(forbiddenIn("c.generateSession(code)")).containsExactly("generateSession");
    assertThat(forbiddenIn("Function<P, String> f = TradeSmart::placeOrder;"))
        .containsExactly("placeOrder");
    assertThat(forbiddenIn("type.getMethod(\"cancelGtt\", String.class)"))
        .containsExactly("cancelGtt");
    assertThat(forbiddenIn("c.request(\"PlaceOrder\", Map.of(), p)")).containsExactly("request(");
    assertThat(forbiddenIn("c.request\n  (\"X\", m, p)")).containsExactly("request(");
    assertThat(forbiddenIn("call(TradeSmart::request)")).containsExactly("request(");
    assertThat(forbiddenIn("type.getMethod(\"request\")")).containsExactly("request(");
  }

  @Test
  void theScannerPassesTheReadMethodsAndSimilarWords() {
    assertThat(
            forbiddenIn(
                "c.orders(); c.profile(); c.margins(); c.orderHistory(id); c.orderMargin(p);"
                    + " long requestTime = 1; // one read request per method"))
        .isEmpty();
  }

  @Test
  void theLiveFolderHoldsTheSuiteAndTheRecorder() throws IOException {
    assertThat(liveFiles())
        .extracting(p -> p.getFileName().toString())
        .contains("ReadOnlyLiveTest.java", "LiveRecorder.java");
  }

  @Test
  void noLiveFileMakesAStateChangingCall() throws IOException {
    List<String> problems = new ArrayList<>();
    for (Path file : liveFiles()) {
      List<String> found = forbiddenIn(Files.readString(file, StandardCharsets.UTF_8));
      if (!found.isEmpty()) {
        problems.add(LIVE_DIR.relativize(file) + ": " + found);
      }
    }
    assertThat(problems).isEmpty();
  }

  @Test
  void theSuiteIsTaggedLiveAndTheDefaultRunLeavesTheTagOut() throws IOException {
    String suite =
        Files.readString(LIVE_DIR.resolve("ReadOnlyLiveTest.java"), StandardCharsets.UTF_8);
    assertThat(suite).contains("@Tag(\"live\")");
    String pom = Files.readString(Path.of("pom.xml"), StandardCharsets.UTF_8);
    assertThat(pom).contains("<ts.excludedGroups>live,live_orders</ts.excludedGroups>");
  }

  @Test
  void theLiveOrdersFolderHoldsOnlyTheDriverFiles() throws IOException {
    try (Stream<Path> walk = Files.walk(DRIVER_DIR)) {
      List<String> files =
          walk.filter(Files::isRegularFile)
              .map(p -> DRIVER_DIR.relativize(p).toString().replace('\\', '/'))
              .sorted()
              .toList();
      assertThat(files).containsExactlyElementsOf(DRIVER_FILES);
    }
  }

  @Test
  void theReadOnlySuiteNeverUsesTheLiveOrderDriver() throws IOException {
    for (Path file : liveFiles()) {
      assertThat(Files.readString(file, StandardCharsets.UTF_8))
          .as(file.toString())
          .doesNotContain("liveorders");
    }
  }

  @Test
  void theDefaultRunLeavesTheDriverFolderOut() throws IOException {
    String pom = Files.readString(Path.of("pom.xml"), StandardCharsets.UTF_8);
    assertThat(pom).contains("<exclude>in/tradesmartonline/sdk/liveorders/**</exclude>");
  }

  @Test
  void theDefaultRunKeepsTheNetworkGuardOn() {
    // The live profile alone sets tradesmart.test.live=true (pom.xml), which lets the JDK 18+
    // resolver guard pass real host names through; every other run has it false.
    assertThat(System.getProperty("tradesmart.test.live")).isEqualTo("false");
    assertThat(NetworkGuard.liveRun()).isFalse();
  }
}
