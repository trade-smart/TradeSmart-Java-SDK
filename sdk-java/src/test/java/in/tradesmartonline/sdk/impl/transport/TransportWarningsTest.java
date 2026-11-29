package in.tradesmartonline.sdk.impl.transport;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import in.tradesmartonline.sdk.ClientConfig;
import in.tradesmartonline.sdk.errors.ConfigurationException;
import in.tradesmartonline.sdk.impl.log.CapturedLog;
import in.tradesmartonline.sdk.impl.stream.StreamEngine;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The WARNs about JVM settings that can print the access token and about plaintext URLs
 * (docs/security.md). The methods of one class run on one thread, so the once-per-JVM guards reset
 * here are not raced by this class; other classes never trip them, because the test JVM sets none
 * of the properties and every plaintext URL here uses {@link #HOST} or an address that only this
 * class uses.
 */
class TransportWarningsTest {

  private static final String HTTP_CLIENT_LOG = "jdk.httpclient.HttpClient.log";
  private static final String JAVAX_NET_DEBUG = "javax.net.debug";
  private static final String INTERNAL_DEBUG = "jdk.internal.httpclient.debug";
  private static final String INTERNAL_WS_DEBUG = "jdk.internal.httpclient.websocket.debug";

  /** The synthetic token the child JVM's stream holds; no WARN may contain it. */
  private static final String SYNTHETIC_TOKEN = "synthetic-stream-token";

  private static final String HTTP_CLIENT_LOG_WARNING =
      "the JVM property jdk.httpclient.HttpClient.log is set to log request headers or frames:"
          + " the JDK HTTP client may print the access token; remove it outside debugging";

  private static final String NET_DEBUG_WARNING =
      "the JVM property javax.net.debug is set: TLS debugging may print the access token and"
          + " other secrets; remove it outside debugging";

  private static String internalDebugWarning(String property) {
    return "the JVM property "
        + property
        + " is set to true: the JDK HTTP client's debug output may print the access token;"
        + " remove it outside debugging";
  }

  private static final String BASE_URL_WARNING =
      "base_url uses plaintext http:// to a host that is not loopback: the access token, orders"
          + " and login codes would be sent unencrypted; use https://";

  private static final String WS_URL_WARNING =
      "ws_url uses plaintext ws:// to a host that is not loopback: the access token, market data"
          + " and order updates would be sent unencrypted and could be read or changed; use"
          + " wss://";

  private static final String AUTHORIZE_URL_WARNING =
      "authorize_url uses plaintext http:// to a host that is not loopback: the login page would"
          + " load unencrypted and could be read or changed; use https://";

  private static final String SCRIPT_MASTER_WARNING =
      "script_master_base_url uses plaintext http:// to a host that is not loopback: the"
          + " instrument lists would be downloaded unencrypted and could be changed in transit;"
          + " use https://";

  /** A host no other test class uses, so the JVM-wide once-per-URL set is never raced. */
  private static final String HOST = "warn-check.transport-warnings.test";

  @BeforeEach
  void resetGuards() {
    TransportWarnings.resetForTests();
  }

  private static Function<String, @Nullable String> props(Map<String, String> values) {
    return values::get;
  }

  // ----------------------------------------------------------------
  // jdk.httpclient.HttpClient.log

  @Test
  void warnsOnceWhenJdkHttpClientLogIncludesHeaders() {
    for (String value : List.of("headers", "all", "errors,Headers", " requests , ALL ")) {
      TransportWarnings.resetForTests();
      CapturedLog captured = CapturedLog.create("tradesmart.transport");
      for (int i = 0; i < 3; i++) {
        TransportWarnings.checkJvmDiagnostics(
            captured.log(), props(Map.of(HTTP_CLIENT_LOG, value)));
      }
      assertThat(captured.messages("WARN")).as(value).containsExactly(HTTP_CLIENT_LOG_WARNING);
      assertThat(captured.lines()).as(value).hasSize(1);
    }
  }

  @Test
  void theHttpClientLogValuesThatPrintHeadersOrBodiesAreRecognised() {
    for (String on :
        List.of("headers", "HEADERS", "all", "frames", "frames:headers", "content", "a,headers")) {
      assertThat(TransportWarnings.httpClientLogPrintsSecrets(on)).as(on).isTrue();
    }
    for (String off : List.of("", "errors", "requests", "ssl", "trace", "channel", "errors,ssl")) {
      assertThat(TransportWarnings.httpClientLogPrintsSecrets(off)).as(off).isFalse();
    }
    assertThat(TransportWarnings.httpClientLogPrintsSecrets(null)).isFalse();
  }

  @Test
  void noWarningWhenHttpClientLogOnlyLogsErrorsOrRequests() {
    CapturedLog captured = CapturedLog.create("tradesmart.transport");
    TransportWarnings.checkJvmDiagnostics(
        captured.log(), props(Map.of(HTTP_CLIENT_LOG, "errors,requests")));
    TransportWarnings.checkJvmDiagnostics(captured.log(), props(Map.of()));
    assertThat(captured.lines()).isEmpty();
  }

  // ----------------------------------------------------------------
  // javax.net.debug

  @Test
  void warnsOnceWhenJavaxNetDebugSet() {
    for (String value : List.of("all", "ssl:record:plaintext", "ssl", "")) {
      TransportWarnings.resetForTests();
      CapturedLog captured = CapturedLog.create("tradesmart.transport");
      for (int i = 0; i < 3; i++) {
        TransportWarnings.checkJvmDiagnostics(
            captured.log(), props(Map.of(JAVAX_NET_DEBUG, value)));
      }
      assertThat(captured.messages("WARN")).as(value).containsExactly(NET_DEBUG_WARNING);
      assertThat(captured.lines()).as(value).hasSize(1);
    }
  }

  @Test
  void bothPropertiesGiveOneWarningEach() {
    CapturedLog captured = CapturedLog.create("tradesmart.transport");
    Map<String, String> both = Map.of(HTTP_CLIENT_LOG, "all", JAVAX_NET_DEBUG, "all");
    TransportWarnings.checkJvmDiagnostics(captured.log(), props(both));
    TransportWarnings.checkJvmDiagnostics(captured.log(), props(both));
    assertThat(captured.messages("WARN"))
        .containsExactly(HTTP_CLIENT_LOG_WARNING, NET_DEBUG_WARNING);
  }

  @Test
  void aPropertyThatCannotBeReadIsTakenAsUnset() {
    CapturedLog captured = CapturedLog.create("tradesmart.transport");
    TransportWarnings.checkJvmDiagnostics(
        captured.log(),
        name -> {
          throw new SecurityException("denied");
        });
    assertThat(captured.lines()).isEmpty();
  }

  // ----------------------------------------------------------------
  // jdk.internal.httpclient.debug and jdk.internal.httpclient.websocket.debug

  @Test
  void warnsOnceWhenAJdkInternalDebugSwitchIsTrue() {
    for (String name : List.of(INTERNAL_DEBUG, INTERNAL_WS_DEBUG)) {
      for (String value : List.of("true", "TRUE", " True ")) {
        TransportWarnings.resetForTests();
        CapturedLog captured = CapturedLog.create("tradesmart.transport");
        for (int i = 0; i < 3; i++) {
          TransportWarnings.checkJvmDiagnostics(captured.log(), props(Map.of(name, value)));
        }
        assertThat(captured.messages("WARN"))
            .as(name + "=" + value)
            .containsExactly(internalDebugWarning(name));
      }
    }
  }

  @Test
  void aJdkInternalDebugSwitchThatIsNotTrueGivesNoWarning() {
    CapturedLog captured = CapturedLog.create("tradesmart.transport");
    for (String value : List.of("false", "", "1", "yes")) {
      TransportWarnings.checkJvmDiagnostics(
          captured.log(), props(Map.of(INTERNAL_DEBUG, value, INTERNAL_WS_DEBUG, value)));
    }
    assertThat(captured.lines()).isEmpty();
  }

  @Test
  void everyDiagnosticsPropertyGivesOneWarningEach() {
    CapturedLog captured = CapturedLog.create("tradesmart.transport");
    Map<String, String> all =
        Map.of(
            HTTP_CLIENT_LOG,
            "all",
            JAVAX_NET_DEBUG,
            "all",
            INTERNAL_DEBUG,
            "true",
            INTERNAL_WS_DEBUG,
            "true");
    TransportWarnings.checkJvmDiagnostics(captured.log(), props(all));
    TransportWarnings.checkJvmDiagnostics(captured.log(), props(all));
    assertThat(captured.messages("WARN"))
        .containsExactly(
            HTTP_CLIENT_LOG_WARNING,
            NET_DEBUG_WARNING,
            internalDebugWarning(INTERNAL_DEBUG),
            internalDebugWarning(INTERNAL_WS_DEBUG));
  }

  // ----------------------------------------------------------------
  // plaintext URLs

  @Test
  void warnsForPlaintextNonLoopbackBaseUrl() {
    CapturedLog captured = CapturedLog.create("tradesmart.transport");
    TransportWarnings.checkPlaintextUrl(captured.log(), "base_url", "http://" + HOST);
    assertThat(captured.messages("WARN")).containsExactly(BASE_URL_WARNING);
    // Once per setting and URL.
    TransportWarnings.checkPlaintextUrl(captured.log(), "base_url", "http://" + HOST);
    assertThat(captured.lines()).hasSize(1);

    captured.clear();
    for (String quiet :
        List.of(
            "http://127.0.0.1:8080",
            "http://127.0.0.1:8080/NorenWClientAPIv2",
            "http://127.255.3.4",
            "http://localhost",
            "http://LOCALHOST:9000/x",
            "http://[::1]",
            "http://[::1]:8080/x",
            "https://" + HOST,
            "https://v2api.tradesmartonline.in/NorenWClientAPIv2")) {
      TransportWarnings.checkPlaintextUrl(captured.log(), "base_url", quiet);
    }
    assertThat(captured.lines()).isEmpty();

    for (String loud :
        List.of(
            "http://128.0.0.77",
            "http://127.0.0.256",
            "http://localhost.transport-warnings.test",
            "http://10.77.0.5:8080",
            "http://[::77]",
            "http://bad host.transport-warnings")) {
      captured.clear();
      TransportWarnings.checkPlaintextUrl(captured.log(), "script_master_base_url", loud);
      assertThat(captured.messages("WARN")).as(loud).hasSize(1);
      assertThat(captured.messages("WARN").get(0))
          .as(loud)
          .startsWith("script_master_base_url uses plaintext http://")
          .doesNotContain(loud.substring("http://".length()));
    }
  }

  @Test
  void theStreamUrlGetsTheSameCheck() {
    CapturedLog captured = CapturedLog.create("tradesmart.transport");
    TransportWarnings.checkPlaintextUrl(captured.log(), "ws_url", "ws://" + HOST + "/NorenWSAPI/");
    assertThat(captured.messages("WARN")).containsExactly(WS_URL_WARNING);
    captured.clear();
    for (String quiet :
        List.of(
            "ws://127.0.0.1:9000/",
            "ws://localhost/NorenWSAPI/",
            "ws://[::1]:9000/",
            "wss://" + HOST + "/NorenWSAPI/")) {
      TransportWarnings.checkPlaintextUrl(captured.log(), "ws_url", quiet);
    }
    assertThat(captured.lines()).isEmpty();
  }

  @Test
  void eachSettingNamesWhatItWouldExpose() {
    CapturedLog captured = CapturedLog.create("tradesmart.transport");
    String url = "http://" + HOST + "/each";
    TransportWarnings.checkPlaintextUrl(captured.log(), "base_url", url);
    TransportWarnings.checkPlaintextUrl(captured.log(), "authorize_url", url);
    TransportWarnings.checkPlaintextUrl(captured.log(), "script_master_base_url", url);
    TransportWarnings.checkPlaintextUrl(captured.log(), "other_url", url);
    assertThat(captured.messages("WARN"))
        .containsExactly(
            BASE_URL_WARNING,
            AUTHORIZE_URL_WARNING,
            SCRIPT_MASTER_WARNING,
            "other_url uses plaintext http:// to a host that is not loopback: traffic to it is"
                + " unencrypted and can be read or changed; use https://");
  }

  @Test
  void aConfigurationThatFailsValidationLogsNothing() {
    String url = "http://" + HOST + "/invalid-config";
    assertThatThrownBy(() -> ClientConfig.builder().baseUrl(url).connectTimeout(-1).build())
        .isInstanceOf(ConfigurationException.class);
    // Had the failed build warned, the URL would be recorded and this check would stay silent.
    CapturedLog captured = CapturedLog.create("tradesmart.transport");
    TransportWarnings.checkPlaintextUrl(captured.log(), "base_url", url);
    assertThat(captured.messages("WARN")).containsExactly(BASE_URL_WARNING);
  }

  @Test
  void loopbackIsTheLiteralHostsOnly() {
    for (String host :
        List.of("localhost", "LocalHost", "127.0.0.1", "127.1.2.3", "::1", "[::1]")) {
      assertThat(TransportWarnings.loopbackHost(host)).as(host).isTrue();
    }
    for (String host :
        List.of("", "127.0.0", "127.0.0.1.5", "127.0.0.999", "0.0.0.0", "::2", "localhost.")) {
      assertThat(TransportWarnings.loopbackHost(host)).as(host).isFalse();
    }
  }

  // ----------------------------------------------------------------
  // End to end, in a child JVM (the properties are read from the real system properties)

  @Test
  void aTransportAndAStreamWarnOncePerJvmWithoutTheToken() throws Exception {
    for (String mode : List.of("transport", "stream")) {
      Child child =
          runChild(
              mode, "-D" + HTTP_CLIENT_LOG + "=headers", "-D" + JAVAX_NET_DEBUG + "=ssl:handshake");
      List<String> warns = warnLines(child.stderr());
      // The configuration is built (twice) first, then the two transports or streams.
      assertThat(warns)
          .as(mode + "; stderr: " + child.stderr())
          .containsExactly(
              BASE_URL_WARNING, WS_URL_WARNING, HTTP_CLIENT_LOG_WARNING, NET_DEBUG_WARNING);
      assertThat(warns).as(mode).noneMatch(line -> line.contains(SYNTHETIC_TOKEN));
    }
    Child quiet = runChild("stream");
    assertThat(warnLines(quiet.stderr()))
        .as(quiet.stderr())
        .containsExactly(BASE_URL_WARNING, WS_URL_WARNING);
  }

  /** The messages of the {@code tradesmart.transport} WARN lines (slf4j-simple's format). */
  private static List<String> warnLines(String stderr) {
    String marker = "WARN tradesmart.transport - ";
    List<String> out = new ArrayList<>();
    for (String line : stderr.split("\\R")) {
      int at = line.indexOf(marker);
      if (at >= 0) {
        out.add(line.substring(at + marker.length()));
      }
    }
    return out;
  }

  private record Child(String stdout, String stderr) {}

  private static Child runChild(String mode, String... flags) throws Exception {
    List<String> command = new ArrayList<>();
    command.add(Path.of(System.getProperty("java.home"), "bin", "java").toString());
    command.add("-Xmx128m");
    command.addAll(List.of(flags));
    command.add("-cp");
    command.add(System.getProperty("java.class.path"));
    command.add(WarningsChild.class.getName());
    command.add(mode);
    Process process = new ProcessBuilder(command).start();
    CompletableFuture<String> out = readAll(process.getInputStream());
    CompletableFuture<String> err = readAll(process.getErrorStream());
    if (!process.waitFor(180, TimeUnit.SECONDS)) {
      process.destroyForcibly();
      throw new AssertionError("child JVM did not finish: " + err.getNow(""));
    }
    Child child = new Child(out.get(10, TimeUnit.SECONDS), err.get(10, TimeUnit.SECONDS));
    assertThat(process.exitValue()).as("child exit; stderr: %s", child.stderr()).isZero();
    return child;
  }

  private static CompletableFuture<String> readAll(InputStream in) {
    CompletableFuture<String> text = new CompletableFuture<>();
    Thread t =
        new Thread(
            () -> {
              try (in) {
                text.complete(new String(in.readAllBytes(), StandardCharsets.UTF_8));
              } catch (IOException e) {
                text.completeExceptionally(e);
              }
            },
            "test-child-output");
    t.setDaemon(true);
    t.start();
    return text;
  }

  /**
   * Runs in a child JVM: builds a plaintext configuration twice and then two transports ({@code
   * transport}) or two streams ({@code stream}); nothing is sent and nothing connects.
   */
  public static final class WarningsChild {

    private WarningsChild() {}

    public static void main(String[] args) throws Exception {
      Map<String, Object> settings = new HashMap<>();
      settings.put("base_url", "http://" + HOST + "/NorenWClientAPIv2");
      settings.put("ws_url", "ws://" + HOST + "/NorenWSAPI/");
      ClientConfig config = ClientConfig.fromMap(settings);
      ClientConfig.fromMap(settings);
      if (args[0].equals("transport")) {
        new JdkTransport(config, null).close();
        new JdkTransport(config, null).close();
      } else {
        for (int i = 0; i < 2; i++) {
          StreamEngine engine =
              new StreamEngine(
                  StreamEngine.Credentials.of("SYNTH01", SYNTHETIC_TOKEN), config, event -> {});
          engine.close().get(30, TimeUnit.SECONDS);
        }
      }
    }
  }
}
