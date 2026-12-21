package in.tradesmartonline.sdk.cli;

import in.tradesmartonline.sdk.impl.types.Whitespace;
import java.math.BigInteger;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * The command line of the login command (sdk-behaviour.md §6.6), parsed without running anything.
 * The first argument names the command ({@code login}, {@code token-path}, {@code logout}); any
 * other first argument means {@code login}. Options take their value as {@code --opt VALUE} or
 * {@code --opt=VALUE}; the last one given wins. {@code -h} or {@code --help} anywhere asks for the
 * help text.
 *
 * @param command {@code login}, {@code token-path}, {@code logout} or {@link #HELP}
 * @param tokenFile {@code --token-file}, as given
 * @param clientId {@code --client-id}, as given ({@code login}, and {@code logout} with {@code
 *     --forget-keys})
 * @param appKey {@code --app-key}, as given
 * @param port {@code --port}, 1-65535 (default 8080)
 * @param noBrowser {@code --no-browser}
 * @param listenHost {@code --listen-host}, an IPv4 literal (default {@code 127.0.0.1})
 * @param noSaveKeys {@code --no-save-keys}
 * @param forgetKeys {@code --forget-keys}
 * @param sandbox {@code --sandbox}: the TradeSmart sandbox (UAT) instead of production (§6.8)
 */
public record Args(
    String command,
    @Nullable String tokenFile,
    @Nullable String clientId,
    @Nullable String appKey,
    int port,
    boolean noBrowser,
    String listenHost,
    boolean noSaveKeys,
    boolean forgetKeys,
    boolean sandbox) {

  /** The command of {@code -h} / {@code --help}. */
  public static final String HELP = "help";

  /** The default port of the redirect URL. */
  public static final int DEFAULT_PORT = 8080;

  /** The default listening address, and the host of the redirect URL. */
  public static final String LOOPBACK = "127.0.0.1";

  private static final List<String> COMMANDS = List.of("login", "token-path", "logout");

  /** Options taking a value, per command. */
  private static final Map<String, Set<String>> VALUED =
      Map.of(
          "login", Set.of("--token-file", "--client-id", "--app-key", "--port", "--listen-host"),
          "token-path", Set.of("--token-file"),
          "logout", Set.of("--token-file", "--client-id"));

  /** Options without a value, per command. */
  private static final Map<String, Set<String>> FLAGS =
      Map.of(
          "login", Set.of("--no-browser", "--no-save-keys", "--sandbox"),
          "token-path", Set.of("--sandbox"),
          "logout", Set.of("--forget-keys", "--sandbox"));

  private static final Pattern PORT = Pattern.compile("\\+?[0-9]+");
  private static final String OCTET = "(?:25[0-5]|2[0-4][0-9]|1[0-9][0-9]|[1-9]?[0-9])";
  private static final Pattern IPV4 = Pattern.compile(OCTET + "(?:\\." + OCTET + "){3}");

  /** A command line the command refuses (exit code 2); the message names the problem. */
  public static final class UsageException extends Exception {
    private static final long serialVersionUID = 1L;

    UsageException(String message) {
      super(message);
    }
  }

  /**
   * Parses a command line.
   *
   * @param argv the arguments after the program name
   * @return the parsed command line ({@link #HELP} for {@code -h} / {@code --help})
   * @throws UsageException for an unknown option, a missing value, a bad port or listening address,
   *     or a {@code logout --client-id} without {@code --forget-keys} or blank
   */
  public static Args parse(List<String> argv) throws UsageException {
    String command = "login";
    int start = 0;
    if (!argv.isEmpty() && COMMANDS.contains(argv.get(0))) {
      command = argv.get(0);
      start = 1;
    }
    if (argv.contains("-h") || argv.contains("--help")) {
      return new Args(HELP, null, null, null, DEFAULT_PORT, false, LOOPBACK, false, false, false);
    }
    Set<String> valued = VALUED.getOrDefault(command, Set.of());
    Set<String> flags = FLAGS.getOrDefault(command, Set.of());
    String tokenFile = null;
    String clientId = null;
    String appKey = null;
    String portText = null;
    String hostText = null;
    boolean noBrowser = false;
    boolean noSaveKeys = false;
    boolean forgetKeys = false;
    boolean sandbox = false;
    for (int i = start; i < argv.size(); i++) {
      String arg = argv.get(i);
      if (!arg.startsWith("--") || arg.equals("--")) {
        throw new UsageException("unexpected argument: " + arg);
      }
      int equals = arg.indexOf('=');
      String name = equals < 0 ? arg : arg.substring(0, equals);
      String value;
      if (flags.contains(name)) {
        if (equals >= 0) {
          throw new UsageException(name + " takes no value");
        }
        switch (name) {
          case "--no-browser" -> noBrowser = true;
          case "--no-save-keys" -> noSaveKeys = true;
          case "--sandbox" -> sandbox = true;
          default -> forgetKeys = true;
        }
        continue;
      }
      if (!valued.contains(name)) {
        throw new UsageException("unrecognised option for " + command + ": " + name);
      }
      if (equals >= 0) {
        value = arg.substring(equals + 1);
      } else if (i + 1 < argv.size() && !argv.get(i + 1).startsWith("--")) {
        value = argv.get(++i);
      } else {
        throw new UsageException(name + " needs a value");
      }
      switch (name) {
        case "--token-file" -> tokenFile = value;
        case "--client-id" -> clientId = value;
        case "--app-key" -> appKey = value;
        case "--port" -> portText = value;
        default -> hostText = value;
      }
    }
    if (command.equals("logout") && clientId != null) {
      if (!forgetKeys) {
        throw new UsageException(
            "--client-id is used only with --forget-keys (logout always removes the token file)");
      }
      if (Whitespace.isBlank(clientId)) {
        throw new UsageException(
            "--client-id must not be blank; leave it out to forget the keys of every client id");
      }
    }
    int port = portText == null ? DEFAULT_PORT : port(portText);
    String listenHost = hostText == null ? LOOPBACK : ipv4(hostText);
    return new Args(
        command,
        tokenFile,
        clientId,
        appKey,
        port,
        noBrowser,
        listenHost,
        noSaveKeys,
        forgetKeys,
        sandbox);
  }

  private static int port(String text) throws UsageException {
    String value = Whitespace.strip(text);
    if (!PORT.matcher(value).matches()) {
      throw new UsageException("--port: not a port number: '" + text + "'");
    }
    BigInteger number = new BigInteger(value.startsWith("+") ? value.substring(1) : value);
    if (number.signum() <= 0 || number.compareTo(BigInteger.valueOf(65535)) > 0) {
      throw new UsageException("--port: port must be 1-65535, not " + number);
    }
    return number.intValueExact();
  }

  /** An IPv4 literal (never resolved: a name is refused, not looked up). */
  private static String ipv4(String text) throws UsageException {
    String value = Whitespace.strip(text);
    if (IPV4.matcher(value).matches()) {
      return value;
    }
    String kind = value.contains(":") ? "an IPv6 address" : "not an IPv4 address";
    throw new UsageException(
        "--listen-host: '" + text + "' is " + kind + "; --listen-host accepts IPv4 addresses only");
  }

  /**
   * Whether an IPv4 literal is a loopback address ({@code 127.0.0.0/8}).
   *
   * @param ipv4 a literal accepted by {@code --listen-host}
   * @return whether it is loopback
   */
  public static boolean isLoopback(String ipv4) {
    return ipv4.startsWith("127.");
  }

  /**
   * The help text.
   *
   * @return the lines of {@code --help}
   */
  public static String helpText() {
    String prog = Cli.PROG;
    return String.join(
        "\n",
        "Usage: " + prog + " [login|token-path|logout] [options]",
        "",
        "Log in to TradeSmart and save the day's access token for TradeSmart.fromEnv().",
        "Without a command, runs `login`.",
        "",
        "Commands:",
        "  login        log in in the browser and save the access token (default)",
        "  token-path   print the token file path",
        "  logout       delete the saved token file (and, with --forget-keys, the saved keys)",
        "",
        "All commands:",
        "  --token-file PATH   token file to use instead of TRADESMART_TOKEN_FILE or the per-user"
            + " default",
        "                      (TRADESMART_SANDBOX_TOKEN_FILE with --sandbox)",
        "  --sandbox           use the TradeSmart sandbox (UAT), not your live account: its login"
            + " page,",
        "                      sandbox-token.json, sandbox-credentials.json and only the"
            + " TRADESMART_SANDBOX_*",
        "                      variables (also selected by TRADESMART_ENVIRONMENT=sandbox)",
        "",
        "login:",
        "  --client-id ID      your TradeSmart client id (else TRADESMART_CLIENT_ID; with --sandbox"
            + " TRADESMART_SANDBOX_CLIENT_ID)",
        "  --app-key KEY       your app's App Key; prefer TRADESMART_APP_KEY (with --sandbox",
        "                      TRADESMART_SANDBOX_APP_KEY) or the prompt",
        "                      (command-line arguments are visible to other local users)",
        "  --port PORT         local port of the redirect URL http://"
            + LOOPBACK
            + ":PORT/callback; must",
        "                      match the Redirect URL registered with TradeSmart (default "
            + DEFAULT_PORT
            + ")",
        "  --listen-host IP    IPv4 address the local redirect server binds (default "
            + LOOPBACK
            + "). In a",
        "                      container use 0.0.0.0 with the port published to the host's"
            + " loopback only",
        "                      (-p 127.0.0.1:8080:8080); the redirect URL stays",
        "                      http://" + LOOPBACK + ":PORT/callback",
        "  --no-browser        do not open a browser or listen; print the URL and ask for the code",
        "  --no-save-keys      do not save the App Key and Secret key typed at the prompt (or given"
            + " with",
        "                      --app-key); keys from environment variables are never saved",
        "",
        "logout:",
        "  --forget-keys       also remove the saved App Key and Secret key: of --client-id only,"
            + " or of",
        "                      every client id when --client-id is not given",
        "  --client-id ID      with --forget-keys: forget only the keys of this client id",
        "",
        "The secret key is read from TRADESMART_SECRET_KEY (TRADESMART_SANDBOX_SECRET_KEY with"
            + " --sandbox), the saved keys or a prompt without echo.",
        "Exit codes: 0 success, 1 login failed or cancelled, 2 usage or configuration error.");
  }
}
