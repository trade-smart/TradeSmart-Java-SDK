package in.tradesmartonline.sdk.unit;

import static org.assertj.core.api.Assertions.assertThat;

import in.tradesmartonline.sdk.cli.CallbackServer;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * The login callback server and the JDK HTTP server's own logger, in a child JVM per case: the JDK
 * server logs each request line (which carries the login code) at {@code DEBUG} through the {@code
 * System.Logger} {@code com.sun.net.httpserver}. With {@code java.logging} the SDK turns that
 * logger off; without it (a runtime image that leaves the module out, simulated with {@code
 * --limit-modules}) the JDK's console logger follows {@code -Djdk.system.logger.level}, so the
 * server is not started when that logger would write a {@code DEBUG} line. The code never reaches
 * any output.
 */
class CallbackServerLoggingTest {

  private static final String CODE = "synthetic-login-code-4417";

  /** The child: starts the callback server, sends the redirect with the code, reports. */
  public static final class Probe {

    private Probe() {}

    public static void main(String[] args) throws Exception {
      CallbackServer server;
      try {
        server = CallbackServer.start(InetAddress.getByAddress(new byte[] {127, 0, 0, 1}), 0);
      } catch (CallbackServer.LoggerNotSilencedException e) {
        System.out.println("refused: " + e.getMessage());
        return;
      }
      try (server;
          Socket socket =
              new Socket(InetAddress.getByAddress(new byte[] {127, 0, 0, 1}), server.port())) {
        OutputStream out = socket.getOutputStream();
        out.write(
            ("GET /callback?code="
                    + CODE
                    + " HTTP/1.1\r\nHost: 127.0.0.1\r\nConnection: close\r\n\r\n")
                .getBytes(StandardCharsets.US_ASCII));
        out.flush();
        BufferedReader in =
            new BufferedReader(
                new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII));
        String status = in.readLine();
        System.out.println("started: " + status);
        // The JDK server logs the reply after writing the headers, on its own thread, then writes
        // the body and (Connection: close) closes the socket: reading to the end of the stream
        // waits for that log line, however slow the machine, instead of a fixed 300 ms sleep.
        // close() (try-with-resources) then stops the server's thread before the JVM exits.
        while (in.readLine() != null) {
          // the rest of the reply
        }
      }
    }
  }

  private static DriverTest.Child probe(List<String> jvm) throws Exception {
    return DriverTest.runChild(
        jvm, DriverTest.classPath(false), Probe.class.getName(), Map.of(), "");
  }

  private static void assertNoCode(DriverTest.Child child) {
    assertThat(child.stdout()).doesNotContain(CODE);
    assertThat(child.stderr()).doesNotContain(CODE);
  }

  @Test
  void withoutJavaLoggingAndItsConsoleLoggerAtDebugTheServerIsNotStarted() throws Exception {
    DriverTest.Child child =
        probe(
            List.of(
                "--limit-modules", "java.base,jdk.httpserver", "-Djdk.system.logger.level=DEBUG"));
    assertThat(child.exit()).as("stderr: %s", child.stderr().replace(CODE, "<code>")).isZero();
    assertThat(child.stdout()).startsWith("refused: the JDK HTTP server would log the login code");
    assertNoCode(child);
  }

  @Test
  void withoutJavaLoggingAtTheDefaultLevelTheServerRunsAndLogsNothing() throws Exception {
    DriverTest.Child child = probe(List.of("--limit-modules", "java.base,jdk.httpserver"));
    assertThat(child.exit()).as("stderr: %s", child.stderr().replace(CODE, "<code>")).isZero();
    assertThat(child.stdout()).startsWith("started: HTTP/1.1 200 ");
    assertNoCode(child);
  }

  @Test
  void withJavaLoggingTheServerRunsSilencedEvenWithTheConsoleLevelAtDebug() throws Exception {
    DriverTest.Child child = probe(List.of("-Djdk.system.logger.level=ALL"));
    assertThat(child.exit()).as("stderr: %s", child.stderr().replace(CODE, "<code>")).isZero();
    assertThat(child.stdout()).startsWith("started: HTTP/1.1 200 ");
    assertNoCode(child);
  }
}
