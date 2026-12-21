package in.tradesmartonline.sdk.unit;

import static org.assertj.core.api.Assertions.assertThat;

import in.tradesmartonline.sdk.ApiEnvironment;
import in.tradesmartonline.sdk.Version;
import in.tradesmartonline.sdk.cli.Args;
import in.tradesmartonline.sdk.cli.BrowserOpener;
import in.tradesmartonline.sdk.cli.CallbackServer;
import in.tradesmartonline.sdk.cli.Cli;
import in.tradesmartonline.sdk.cli.CliIo;
import in.tradesmartonline.sdk.cli.Login;
import in.tradesmartonline.sdk.cli.Main;
import in.tradesmartonline.sdk.impl.auth.Environments;
import in.tradesmartonline.sdk.impl.auth.Platform;
import in.tradesmartonline.sdk.support.Poll;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * The pure parts of the login command (sdk-behaviour.md §6.6): the command line, the browser
 * command, the shell hints, the pasted code and the line prompts.
 */
class CliArgsTest {

  private static Args parse(String... argv) throws Args.UsageException {
    return Args.parse(List.of(argv));
  }

  private static String usage(String... argv) {
    try {
      Args.parse(List.of(argv));
    } catch (Args.UsageException e) {
      return e.getMessage();
    }
    throw new AssertionError("no usage error for " + List.of(argv));
  }

  // ---------------------------------------------------------------- commands

  @Test
  void theProgramNameCarriesTheVersion() {
    assertThat(Cli.PROG).isEqualTo("java -jar tradesmart-" + Version.VERSION + ".jar");
  }

  @Test
  void sandboxIsAFlagOfEveryCommand() throws Exception {
    assertThat(parse("login").sandbox()).isFalse();
    for (String command : List.of("login", "token-path", "logout")) {
      assertThat(parse(command, "--sandbox").sandbox()).as(command).isTrue();
    }
    assertThat(parse("--sandbox").command()).isEqualTo("login");
    assertThat(parse("--sandbox").sandbox()).isTrue();
    assertThat(usage("login", "--sandbox=1")).isEqualTo("--sandbox takes no value");
    assertThat(parse("logout", "--sandbox", "--forget-keys").forgetKeys()).isTrue();
  }

  @Test
  void theHelpTextNamesTheSandbox() {
    assertThat(Args.helpText())
        .contains("--sandbox", "TRADESMART_SANDBOX_TOKEN_FILE", "TRADESMART_SANDBOX_CLIENT_ID")
        .contains("TRADESMART_SANDBOX_SECRET_KEY", "TRADESMART_ENVIRONMENT=sandbox");
  }

  @Test
  void theLoginHintNamesAllThreeLoginCommands() {
    assertThat(Environments.loginHint(ApiEnvironment.PRODUCTION))
        .contains(Cli.PROG + " login", "python -m tradesmart login", "npx tradesmart login");
  }

  @Test
  void noArgumentsIsALoginWithTheDefaults() throws Exception {
    Args args = parse();
    assertThat(args.command()).isEqualTo("login");
    assertThat(args.port()).isEqualTo(8080);
    assertThat(args.listenHost()).isEqualTo("127.0.0.1");
    assertThat(args.tokenFile()).isNull();
    assertThat(args.clientId()).isNull();
    assertThat(args.appKey()).isNull();
    assertThat(args.noBrowser()).isFalse();
    assertThat(args.noSaveKeys()).isFalse();
    assertThat(args.forgetKeys()).isFalse();
  }

  @Test
  void eachCommandIsRecognised() throws Exception {
    assertThat(parse("login").command()).isEqualTo("login");
    assertThat(parse("token-path").command()).isEqualTo("token-path");
    assertThat(parse("logout").command()).isEqualTo("logout");
  }

  @Test
  void aFirstArgumentThatIsNoCommandMeansLogin() throws Exception {
    Args args = parse("--client-id", "TEST123", "--port=9000", "--no-browser", "--no-save-keys");
    assertThat(args.command()).isEqualTo("login");
    assertThat(args.clientId()).isEqualTo("TEST123");
    assertThat(args.port()).isEqualTo(9000);
    assertThat(args.noBrowser()).isTrue();
    assertThat(args.noSaveKeys()).isTrue();
    assertThat(usage("foo")).isEqualTo("unexpected argument: foo");
  }

  @Test
  void helpIsRecognisedAnywhere() throws Exception {
    assertThat(parse("--help").command()).isEqualTo(Args.HELP);
    assertThat(parse("-h").command()).isEqualTo(Args.HELP);
    assertThat(parse("login", "--help").command()).isEqualTo(Args.HELP);
    assertThat(parse("logout", "-h").command()).isEqualTo(Args.HELP);
    assertThat(Args.helpText())
        .startsWith("Usage: " + Cli.PROG + " [login|token-path|logout] [options]")
        .contains("--listen-host IP", "--forget-keys", "--no-save-keys", "TradeSmart.fromEnv()");
  }

  @Test
  void optionsTakeTheirValueEitherWay() throws Exception {
    assertThat(parse("token-path", "--token-file", "a.json").tokenFile()).isEqualTo("a.json");
    assertThat(parse("token-path", "--token-file=b.json").tokenFile()).isEqualTo("b.json");
    assertThat(parse("--app-key=k1", "--app-key", "k2").appKey()).as("last wins").isEqualTo("k2");
    assertThat(usage("--port")).isEqualTo("--port needs a value");
    assertThat(usage("--client-id", "--port", "1")).isEqualTo("--client-id needs a value");
    assertThat(usage("--no-browser=yes")).isEqualTo("--no-browser takes no value");
    assertThat(usage("--bogus")).isEqualTo("unrecognised option for login: --bogus");
    assertThat(usage("token-path", "--port", "1"))
        .isEqualTo("unrecognised option for token-path: --port");
    assertThat(usage("logout", "--no-browser"))
        .isEqualTo("unrecognised option for logout: --no-browser");
  }

  // ---------------------------------------------------------------- --port

  @Test
  void portIsOneTo65535() throws Exception {
    assertThat(parse("--port", "1").port()).isEqualTo(1);
    assertThat(parse("--port", "65535").port()).isEqualTo(65535);
    assertThat(parse("--port", " +8081 ").port()).isEqualTo(8081);
    assertThat(usage("--port", "0")).isEqualTo("--port: port must be 1-65535, not 0");
    assertThat(usage("--port", "65536")).isEqualTo("--port: port must be 1-65535, not 65536");
    assertThat(usage("--port", "99999999999999999999"))
        .isEqualTo("--port: port must be 1-65535, not 99999999999999999999");
    assertThat(usage("--port", "-1")).isEqualTo("--port: not a port number: '-1'");
    assertThat(usage("--port", "80.0")).isEqualTo("--port: not a port number: '80.0'");
    assertThat(usage("--port", "abc")).isEqualTo("--port: not a port number: 'abc'");
  }

  // ---------------------------------------------------------------- --listen-host

  @Test
  void listenHostAcceptsIpv4Literals() throws Exception {
    assertThat(parse("--listen-host", "0.0.0.0").listenHost()).isEqualTo("0.0.0.0");
    assertThat(parse("--listen-host", " 127.0.0.2 ").listenHost()).isEqualTo("127.0.0.2");
    assertThat(parse("--listen-host=10.1.2.255").listenHost()).isEqualTo("10.1.2.255");
  }

  @ParameterizedTest
  @ValueSource(strings = {"::1", "::", "fe80::1", "[::1]", "::ffff:127.0.0.1"})
  void listenHostRefusesIpv6(String host) {
    assertThat(usage("--listen-host", host))
        .isEqualTo(
            "--listen-host: '"
                + host
                + "' is an IPv6 address; --listen-host accepts IPv4 addresses only");
  }

  @ParameterizedTest
  @ValueSource(
      strings = {"localhost", "256.1.1.1", "01.2.3.4", "1.2.3", "1.2.3.4.5", "", "1.2.3.-4"})
  void listenHostRefusesNamesAndBadAddresses(String host) {
    assertThat(usage("--listen-host", host))
        .isEqualTo(
            "--listen-host: '"
                + host
                + "' is not an IPv4 address; --listen-host accepts IPv4 addresses only");
  }

  @Test
  void loopbackIsTheWhole127Block() {
    assertThat(Args.isLoopback("127.0.0.1")).isTrue();
    assertThat(Args.isLoopback("127.255.0.9")).isTrue();
    assertThat(Args.isLoopback("0.0.0.0")).isFalse();
    assertThat(Args.isLoopback("10.0.0.1")).isFalse();
  }

  // ---------------------------------------------------------------- logout

  @Test
  void logoutClientIdNeedsForgetKeysAndMustNotBeBlank() throws Exception {
    Args args = parse("logout", "--forget-keys", "--client-id", "TEST123");
    assertThat(args.forgetKeys()).isTrue();
    assertThat(args.clientId()).isEqualTo("TEST123");
    assertThat(parse("logout", "--forget-keys").clientId()).isNull();
    assertThat(usage("logout", "--client-id", "TEST123"))
        .isEqualTo(
            "--client-id is used only with --forget-keys (logout always removes the token file)");
    assertThat(usage("logout", "--forget-keys", "--client-id", "  "))
        .isEqualTo(
            "--client-id must not be blank; leave it out to forget the keys of every client id");
    assertThat(usage("logout", "--forget-keys", "--client-id="))
        .isEqualTo(
            "--client-id must not be blank; leave it out to forget the keys of every client id");
  }

  // ---------------------------------------------------------------- the browser

  @Test
  void theBrowserIsOpenedWithAnArgumentArrayPerSystem() {
    URI url = URI.create("https://example.test/OAuthlogin/authorize/oauth?client_id=a%26b");
    assertThat(BrowserOpener.command(url, "Windows 11"))
        .containsExactly("rundll32", "url.dll,FileProtocolHandler", url.toString());
    assertThat(BrowserOpener.command(url, "Mac OS X")).containsExactly("open", url.toString());
    assertThat(BrowserOpener.command(url, "Linux")).containsExactly("xdg-open", url.toString());
    assertThat(BrowserOpener.command(URI.create("file:///etc/passwd"), "Linux")).isNull();
    assertThat(BrowserOpener.command(URI.create("javascript:alert(1)"), "Linux")).isNull();
  }

  // ---------------------------------------------------------------- the pasted code

  @Test
  void aPastedCodeOrRedirectUrlGivesTheCode() {
    assertThat(CallbackServer.extractCode("  abc123  ")).isEqualTo("abc123");
    assertThat(CallbackServer.extractCode("http://127.0.0.1:8080/callback?code=xyz&state=1"))
        .isEqualTo("xyz");
    assertThat(CallbackServer.extractCode("/callback?code=a%2Bb#frag")).isEqualTo("a+b");
    assertThat(CallbackServer.extractCode("?code=q+r")).isEqualTo("q r");
    assertThat(CallbackServer.extractCode("code=plain")).isEqualTo("plain");
    assertThat(CallbackServer.extractCode("http://127.0.0.1:8080/callback?code=&code=second"))
        .isEqualTo("second");
    assertThat(CallbackServer.extractCode("http://127.0.0.1:8080/callback")).isNull();
    assertThat(CallbackServer.extractCode("http://127.0.0.1:8080/callback?code=%20")).isNull();
    assertThat(CallbackServer.extractCode("   ")).isNull();
    assertThat(CallbackServer.extractCode("?code=50%")).isEqualTo("50%");
  }

  // ---------------------------------------------------------------- shell hints

  @Test
  void posixHintsAreSingleQuoted() {
    assertThat(Login.envHints("/home/u/it's.json", Platform.POSIX))
        .containsExactly("export TRADESMART_TOKEN_FILE='/home/u/it'\\''s.json'");
    assertThat(Login.commandArg("/tmp/t.json", Platform.POSIX)).isEqualTo("'/tmp/t.json'");
    assertThat(Login.powershellOnly("/tmp/t.json", Platform.POSIX)).isFalse();
  }

  @Test
  void windowsHintsNameBothShells() {
    assertThat(Login.envHints("C:\\Users\\u\\tok.json", Platform.WINDOWS))
        .containsExactly(
            "PowerShell: $env:TRADESMART_TOKEN_FILE = 'C:\\Users\\u\\tok.json'",
            "cmd:        set \"TRADESMART_TOKEN_FILE=C:\\Users\\u\\tok.json\"");
    assertThat(Login.commandArg("C:\\Users\\u\\tok.json", Platform.WINDOWS))
        .isEqualTo("\"C:\\Users\\u\\tok.json\"");
    assertThat(Login.envHints("C:\\100%\\o'k.json", Platform.WINDOWS))
        .containsExactly(
            "PowerShell: $env:TRADESMART_TOKEN_FILE = 'C:\\100%\\o''k.json'",
            "cmd:        (this path cannot be quoted safely for cmd; use PowerShell)");
    assertThat(Login.commandArg("C:\\a$b\\t.json", Platform.WINDOWS))
        .isEqualTo("'C:\\a$b\\t.json'");
    assertThat(Login.powershellOnly("C:\\a$b\\t.json", Platform.WINDOWS)).isTrue();
    assertThat(Login.commandArg("C:\\\u2018q\u2019.json", Platform.WINDOWS))
        .isEqualTo("\"C:\\\u2018q\u2019.json\"");
    assertThat(Login.commandArg("C:\\\u201cq.json", Platform.WINDOWS))
        .isEqualTo("'C:\\\u201cq.json'");
  }

  @Test
  void aPlainClientIdIsNotQuoted() {
    assertThat(Login.quotedArg("TEST-1_2.3", Platform.POSIX)).isEqualTo("TEST-1_2.3");
    assertThat(Login.quotedArg("a b", Platform.POSIX)).isEqualTo("'a b'");
    assertThat(Login.quotedArg("\u00e9", Platform.WINDOWS)).isEqualTo("\"\u00e9\"");
  }

  // ---------------------------------------------------------------- line prompts

  @Test
  void withoutATerminalLinesAreReadAndAHiddenAnswerWarnsOnce() {
    ByteArrayOutputStream outBytes = new ByteArrayOutputStream();
    ByteArrayOutputStream errBytes = new ByteArrayOutputStream();
    PrintStream out = new PrintStream(outBytes, true, StandardCharsets.UTF_8);
    PrintStream err = new PrintStream(errBytes, true, StandardCharsets.UTF_8);
    CliIo.Prompter prompter =
        CliIo.linePrompter(
            new ByteArrayInputStream("one\r\ntwo\nthree".getBytes(StandardCharsets.UTF_8)),
            out,
            err,
            null);
    assertThat(prompter.prompt("Client id: ", true)).isEqualTo("one");
    assertThat(prompter.prompt("App key: ", false)).isEqualTo("two");
    assertThat(prompter.prompt("Secret key: ", false)).isEqualTo("three");
    assertThat(prompter.prompt("code or URL: ", true)).isNull();
    assertThat(outBytes.toString(StandardCharsets.UTF_8))
        .isEqualTo("Client id: App key: Secret key: code or URL: ");
    assertThat(errBytes.toString(StandardCharsets.UTF_8))
        .isEqualTo(
            "Warning: this input is not a terminal, so what you type is not hidden.\n"
                .replace("\n", System.lineSeparator()));
  }

  @Test
  void onlyHttpUrlsAreOpened() {
    assertThat(BrowserOpener.open(URI.create("file:///etc/passwd"))).isFalse();
  }

  // ---------------------------------------------------------------- Ctrl-C

  /** Holds {@code lock} on its own thread until {@link #release()}. */
  private static final class Holder {
    private final CountDownLatch held = new CountDownLatch(1);
    private final CountDownLatch release = new CountDownLatch(1);
    private final Thread thread;

    Holder(ReentrantLock lock) throws InterruptedException {
      thread =
          new Thread(
              () -> {
                lock.lock();
                try {
                  held.countDown();
                  release.await();
                } catch (InterruptedException e) {
                  Thread.currentThread().interrupt();
                } finally {
                  lock.unlock();
                }
              });
      thread.setDaemon(true);
      thread.start();
      assertThat(held.await(10, TimeUnit.SECONDS)).isTrue();
    }

    void release() throws InterruptedException {
      release.countDown();
      thread.join(10_000);
    }
  }

  /**
   * Waits until {@code hook} is queued on {@code lock}: it has passed its first status check and is
   * waiting for the save (no timing assumption).
   */
  private static void awaitWaiting(ReentrantLock lock, Thread hook) throws InterruptedException {
    Poll.until(
        () -> lock.hasQueuedThread(hook),
        Duration.ofSeconds(10),
        () -> "the hook never waited for the save");
  }

  @Test
  void ctrlCWaitsForASaveInProgressThenExitsOne() throws Exception {
    ReentrantLock lock = new ReentrantLock();
    ByteArrayOutputStream errBytes = new ByteArrayOutputStream();
    List<Integer> halts = new CopyOnWriteArrayList<>();
    Main.CancelHook hook =
        new Main.CancelHook(
            lock, new PrintStream(errBytes, true, StandardCharsets.UTF_8), halts::add);
    Holder save = new Holder(lock);
    Thread shutdown = new Thread(hook);
    try {
      shutdown.start();
      awaitWaiting(lock, shutdown);
      assertThat(shutdown.isAlive()).as("waits for the save").isTrue();
      assertThat(halts).isEmpty();
    } finally {
      save.release();
    }
    shutdown.join(10_000);
    assertThat(shutdown.isAlive()).isFalse();
    assertThat(halts).containsExactly(1);
    assertThat(errBytes.toString(StandardCharsets.UTF_8).lines().toList())
        .containsExactly("", "Cancelled.");
  }

  @Test
  void afterTheRunFinishedTheHookDoesNothing() {
    ByteArrayOutputStream errBytes = new ByteArrayOutputStream();
    List<Integer> halts = new CopyOnWriteArrayList<>();
    Main.CancelHook hook =
        new Main.CancelHook(
            new ReentrantLock(),
            new PrintStream(errBytes, true, StandardCharsets.UTF_8),
            halts::add);
    hook.finish(0);
    hook.run();
    assertThat(halts).isEmpty();
    assertThat(errBytes.size()).isZero();
  }

  @Test
  void aRunThatFinishesWhileTheHookWaitsKeepsItsExitCode() throws Exception {
    ReentrantLock lock = new ReentrantLock();
    ByteArrayOutputStream errBytes = new ByteArrayOutputStream();
    List<Integer> halts = new CopyOnWriteArrayList<>();
    Main.CancelHook hook =
        new Main.CancelHook(
            lock, new PrintStream(errBytes, true, StandardCharsets.UTF_8), halts::add);
    Holder save = new Holder(lock);
    Thread shutdown = new Thread(hook);
    try {
      shutdown.start();
      awaitWaiting(lock, shutdown); // the hook read RUNNING and waits: the finish lands after
      hook.finish(0);
    } finally {
      save.release();
    }
    shutdown.join(10_000);
    assertThat(halts).containsExactly(0);
    assertThat(errBytes.size()).isZero();
  }
}
