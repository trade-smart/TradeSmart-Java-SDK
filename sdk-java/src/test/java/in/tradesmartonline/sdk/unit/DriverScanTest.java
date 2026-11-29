package in.tradesmartonline.sdk.unit;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

import in.tradesmartonline.sdk.liveorders.Driver;
import in.tradesmartonline.sdk.liveorders.DriverProtocol;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.io.StringReader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * The driver's start-up refusal (specifications/live-driver.md, "Start-up refusal"): without the
 * harness's per-run nonce ({@code TRADESMART_LIVE_DRIVER_RUN}) and both order opt-ins ({@code
 * TRADESMART_LIVE_TESTS=1}, {@code TRADESMART_LIVE_ORDER_TESTS=1}) it exits 2 before any client
 * exists, writing one line to stderr and nothing to stdout. Checked by behaviour (the builder is
 * never called; the real {@code main} in a child JVM with an empty environment) and by a crude scan
 * of the driver's source, as {@code LiveScanTest} scans the read-only suite.
 */
class DriverScanTest {

  private static final Path FOLDER = Path.of("src/test/java/in/tradesmartonline/sdk/liveorders");
  private static final Path DRIVER = FOLDER.resolve("Driver.java");
  private static final String NONCE = "nonce-scan-test-fedcba9876543210";

  static Stream<Arguments> refusedEnvironments() {
    Map<String, String> all =
        Map.of(
            Driver.NONCE_ENV,
            NONCE,
            "TRADESMART_LIVE_TESTS",
            "1",
            "TRADESMART_LIVE_ORDER_TESTS",
            "1");
    List<Arguments> cases = new ArrayList<>();
    cases.add(Arguments.of("nothing set", Map.of()));
    cases.add(Arguments.of("no nonce", without(all, Driver.NONCE_ENV)));
    cases.add(Arguments.of("a blank nonce", with(all, Driver.NONCE_ENV, "  ")));
    cases.add(Arguments.of("no live opt-in", without(all, "TRADESMART_LIVE_TESTS")));
    cases.add(Arguments.of("live opt-in true", with(all, "TRADESMART_LIVE_TESTS", "true")));
    cases.add(Arguments.of("live opt-in padded", with(all, "TRADESMART_LIVE_TESTS", " 1")));
    cases.add(Arguments.of("no order opt-in", without(all, "TRADESMART_LIVE_ORDER_TESTS")));
    cases.add(Arguments.of("order opt-in 0", with(all, "TRADESMART_LIVE_ORDER_TESTS", "0")));
    cases.add(Arguments.of("order opt-in yes", with(all, "TRADESMART_LIVE_ORDER_TESTS", "yes")));
    return cases.stream();
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("refusedEnvironments")
  void withoutTheNonceAndBothOptInsTheDriverExits2BeforeAnyClientIsBuilt(
      String name, Map<String, String> env) {
    AtomicInteger built = new AtomicInteger();
    Outcome outcome =
        run(
            env,
            given -> {
              built.incrementAndGet();
              throw new AssertionError("no client may be built");
            });
    assertThat(outcome.status()).isEqualTo(2);
    assertThat(built).hasValue(0);
    assertThat(outcome.stdout()).isEmpty();
    assertThat(outcome.stderr().lines()).hasSize(1);
    assertThat(outcome.stderr()).startsWith("refusing to start: ").doesNotContain(NONCE);
  }

  @Test
  void withTheNonceAndBothOptInsTheClientIsBuiltOnce() {
    AtomicInteger built = new AtomicInteger();
    Map<String, String> env = new HashMap<>(allSet());
    env.put("TRADESMART_ACCESS_TOKEN", "synthetic-token-scan-0001");
    Outcome outcome =
        run(
            env,
            given -> {
              built.incrementAndGet();
              throw new IllegalStateException("stop here: token synthetic-token-scan-0001");
            });
    assertThat(built).hasValue(1);
    assertThat(outcome.status()).isEqualTo(2);
    assertThat(outcome.stdout()).isEmpty(); // no handshake without a client
    assertThat(outcome.stderr())
        .startsWith("could not build the client: IllegalStateException: stop here")
        .doesNotContain("synthetic-token-scan-0001");
  }

  @Test
  void theRealMainRefusesAnEmptyEnvironmentWithNothingOnStdout(@TempDir Path home)
      throws Exception {
    DriverTest.Child child =
        DriverTest.runChild(
            List.of("-Xlog:disable", "-Xlog:all=warning:stderr"),
            DriverTest.classPath(false),
            Driver.class.getName(),
            Map.of("HOME", home.toString()),
            "");
    assertThat(child.exit()).isEqualTo(2);
    assertThat(child.stdout()).isEmpty();
    assertThat(child.stderr()).contains("refusing to start: " + Driver.NONCE_ENV);
  }

  @Test
  void theRealMainWithFakeOptInsButNoLoginExits2AndSendsNothing(@TempDir Path home)
      throws Exception {
    Map<String, String> env = new HashMap<>(allSet());
    env.put("HOME", home.toString());
    env.put("XDG_CONFIG_HOME", home.resolve("config").toString());
    env.put("TRADESMART_CLIENT_ID", "TEST01");
    DriverTest.Child child =
        DriverTest.runChild(
            List.of("-Xlog:disable", "-Xlog:all=warning:stderr"),
            DriverTest.classPath(false),
            Driver.class.getName(),
            env,
            "{\"id\":1,\"method\":\"place_order\",\"args\":{}}\n");
    assertThat(child.exit()).isEqualTo(2);
    assertThat(child.stdout()).isEmpty();
    assertThat(child.stderr()).contains("could not build the client").doesNotContain(NONCE);
  }

  // ------------------------------------------------------------------ the source scan

  @Test
  void runChecksTheRefusalBeforeTheBuilderIsCalled() throws IOException {
    String run = body(source(DRIVER), "public static int run(");
    int refusal = run.indexOf("startRefusal(");
    int build = run.indexOf("builder.build(");
    assertThat(refusal).isNotNegative();
    assertThat(build).isGreaterThan(refusal);
    assertThat(run.indexOf("serve(")).isGreaterThan(build);
  }

  @Test
  void mainOnlyLaunchesTheDriverAndExitsWithItsStatus() throws IOException {
    String main = body(source(DRIVER), "public static void main(");
    assertThat(main).contains("System.exit(").contains("launch(");
  }

  @Test
  void theProtocolStreamIsCapturedBeforeStdoutAndStderrAreRedirected() throws IOException {
    String launch = body(source(DRIVER), "public static int launch(");
    int capture = launch.indexOf("= System.out;");
    assertThat(capture).isNotNegative();
    assertThat(launch.indexOf("System.setOut(")).isGreaterThan(capture);
    assertThat(launch.indexOf("System.setErr(")).isGreaterThan(capture);
    assertThat(launch.indexOf("run(")).isGreaterThan(launch.indexOf("System.setOut("));
  }

  @Test
  void stdoutIsNamedOnlyWhereTheProtocolStreamIsCaptured() throws IOException {
    int named = 0;
    for (Path file : driverFiles()) {
      Matcher m = Pattern.compile("System\\.out\\b").matcher(source(file));
      while (m.find()) {
        named++;
      }
    }
    assertThat(named).isEqualTo(1);
  }

  @Test
  void everyMethodOfTheCallTableMakesExactlyOneClientCall() throws IOException {
    String source = source(DRIVER);
    int start = source.indexOf("// ---- the call table");
    int end = source.indexOf("// ---- end of the call table");
    assertThat(start).isNotNegative();
    assertThat(end).isGreaterThan(start);
    String table = source.substring(start, end);
    Matcher entry = Pattern.compile("\\b(write|read|sliced)\\(\\s*\"([a-z_]+)\"").matcher(table);
    List<String> names = new ArrayList<>();
    List<Integer> starts = new ArrayList<>();
    while (entry.find()) {
      names.add(entry.group(2));
      starts.add(entry.start());
    }
    starts.add(table.length());
    for (int i = 0; i < names.size(); i++) {
      // One entry: from its name to the next entry (it may span several lines).
      String statement = table.substring(starts.get(i), starts.get(i + 1));
      Matcher calls = Pattern.compile("\\bc\\s*\\.\\s*[a-zA-Z]+\\s*\\(").matcher(statement);
      int count = 0;
      while (calls.find()) {
        count++;
      }
      assertThat(count).as(names.get(i)).isEqualTo(1);
    }
    assertThat(names).containsExactlyInAnyOrderElementsOf(Driver.methods());
  }

  @Test
  void theDriverFilesNeverSleepRetryOrLoopOverACall() throws IOException {
    for (Path file : driverFiles()) {
      String text = source(file);
      assertThat(text)
          .as(file.toString())
          .doesNotContain("Thread.sleep")
          .doesNotContainIgnoringCase("retry(");
    }
  }

  @Test
  void theDriverProfileBuildsTheDriverPackageAloneOnTheRuntimeJars() throws IOException {
    String pom = Files.readString(Path.of("pom.xml"), UTF_8);
    String profile = body(pom, "<id>driver</id>");
    assertThat(profile)
        .contains("<outputDirectory>${project.build.directory}/driver-classes</outputDirectory>")
        .contains("<include>in/tradesmartonline/sdk/liveorders/**/*.java</include>")
        .contains("<goal>build-classpath</goal>")
        .contains("<includeScope>runtime</includeScope>")
        .contains("<outputFile>${project.build.directory}/driver.classpath</outputFile>");
    String compose = Files.readString(Path.of("compose.yaml"), UTF_8);
    assertThat(compose).contains("-Perrorprone,driver,release dependency:go-offline");
  }

  // ------------------------------------------------------------------ helpers

  record Outcome(int status, String stdout, String stderr) {}

  private static Outcome run(Map<String, String> env, Driver.Builder builder) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    ByteArrayOutputStream err = new ByteArrayOutputStream();
    DriverProtocol.Masker masker = new DriverProtocol.Masker(DriverProtocol.Masker.envSecrets(env));
    int status =
        Driver.run(
            env,
            new BufferedReader(new StringReader("{\"id\":1,\"method\":\"orders\",\"args\":{}}\n")),
            new PrintStream(out, true, UTF_8),
            new DriverProtocol.Log(new PrintStream(err, true, UTF_8), masker),
            builder);
    return new Outcome(status, out.toString(UTF_8), err.toString(UTF_8));
  }

  private static Map<String, String> allSet() {
    return Map.of(
        Driver.NONCE_ENV, NONCE, "TRADESMART_LIVE_TESTS", "1", "TRADESMART_LIVE_ORDER_TESTS", "1");
  }

  private static Map<String, String> without(Map<String, String> env, String name) {
    Map<String, String> copy = new HashMap<>(env);
    copy.remove(name);
    return copy;
  }

  private static Map<String, String> with(Map<String, String> env, String name, String value) {
    Map<String, String> copy = new HashMap<>(env);
    copy.put(name, value);
    return copy;
  }

  private static List<Path> driverFiles() throws IOException {
    try (Stream<Path> walk = Files.walk(FOLDER)) {
      return walk.filter(Files::isRegularFile).sorted().toList();
    }
  }

  private static String source(Path file) throws IOException {
    return Files.readString(file, UTF_8);
  }

  /** The text from {@code start} to the end of the block it opens (braces or an XML element). */
  static String body(String source, String start) {
    int at = source.indexOf(start);
    assertThat(at).as(start).isNotNegative();
    if (start.startsWith("<")) {
      int end = source.indexOf("</profile>", at);
      return source.substring(at, end);
    }
    int open = source.indexOf('{', at);
    int depth = 0;
    for (int i = open; i < source.length(); i++) {
      char c = source.charAt(i);
      if (c == '{') {
        depth++;
      } else if (c == '}' && --depth == 0) {
        return source.substring(at, i + 1);
      }
    }
    throw new AssertionError("unbalanced braces after " + start);
  }
}
