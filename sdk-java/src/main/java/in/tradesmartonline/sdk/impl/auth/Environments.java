package in.tradesmartonline.sdk.impl.auth;

import in.tradesmartonline.sdk.ApiEnvironment;
import in.tradesmartonline.sdk.ClientConfig;
import in.tradesmartonline.sdk.Version;
import in.tradesmartonline.sdk.errors.ConfigurationException;
import in.tradesmartonline.sdk.impl.log.SdkLog;
import java.net.URI;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.function.Function;
import org.jspecify.annotations.Nullable;

/**
 * Environments: production and the sandbox (TradeSmart's UAT server), sdk-behaviour.md §6.8. Not
 * API.
 *
 * <p>The effective environment is decided when a client or stream is built: the configuration's
 * {@code apiEnvironment} when set; else, in {@code fromEnv} only, {@code TRADESMART_ENVIRONMENT};
 * else production. In the sandbox every address left at its production default is replaced by the
 * sandbox address, and the production host is refused in the three other addresses. Each
 * environment reads only its own variables and its own token and key files.
 */
public final class Environments {

  /** The production host (the sandbox refuses it in the REST, WebSocket and login addresses). */
  public static final String PRODUCTION_HOST = "v2api.tradesmartonline.in";

  /** The variable that selects the environment for {@code fromEnv} and the login command. */
  public static final String VARIABLE = "TRADESMART_ENVIRONMENT";

  /**
   * Added to a sandbox {@code fromEnv} error, and printed by the login command, when {@code
   * TRADESMART_ENVIRONMENT} chose the sandbox (neither the configuration nor {@code --sandbox}),
   * §6.6 and §6.8.
   */
  public static final String VARIABLE_NOTE =
      "(selected by "
          + VARIABLE
          + "=sandbox; unset it, or set it to production, for your live account)";

  /**
   * Added to the save and logout refusals while {@code TRADESMART_ENVIRONMENT} is set: the command
   * they name is the other environment's and cannot run while it is set (§6.8).
   */
  public static final String UNSET_VARIABLE_FIRST = " (unset " + VARIABLE + " first)";

  /**
   * The addresses the sandbox never lets name the production host (the script master is shared).
   */
  private static final List<String> GUARDED = List.of("base_url", "ws_url", "authorize_url");

  /** What decided a {@code fromEnv} environment (the notes of §6.8 depend on it). */
  public enum Source {
    /** The configuration's {@code apiEnvironment}. */
    CONFIG,
    /** {@code TRADESMART_ENVIRONMENT}. */
    VARIABLE,
    /** Neither: production by default. */
    DEFAULT
  }

  private Environments() {}

  /**
   * The names of the variables one environment reads (and never the other's).
   *
   * @param clientId the client id
   * @param accessToken the access token
   * @param appKey the App Key
   * @param secretKey the Secret Key
   * @param tokenFile the saved-login file's path
   */
  public record Variables(
      String clientId, String accessToken, String appKey, String secretKey, String tokenFile) {}

  private static final Variables PRODUCTION_VARIABLES =
      new Variables(
          "TRADESMART_CLIENT_ID",
          "TRADESMART_ACCESS_TOKEN",
          "TRADESMART_APP_KEY",
          "TRADESMART_SECRET_KEY",
          "TRADESMART_TOKEN_FILE");

  private static final Variables SANDBOX_VARIABLES =
      new Variables(
          "TRADESMART_SANDBOX_CLIENT_ID",
          "TRADESMART_SANDBOX_ACCESS_TOKEN",
          "TRADESMART_SANDBOX_APP_KEY",
          "TRADESMART_SANDBOX_SECRET_KEY",
          "TRADESMART_SANDBOX_TOKEN_FILE");

  /**
   * The variable names of {@code environment}.
   *
   * @param environment the environment
   * @return its names
   */
  public static Variables variables(ApiEnvironment environment) {
    return environment == ApiEnvironment.SANDBOX ? SANDBOX_VARIABLES : PRODUCTION_VARIABLES;
  }

  /**
   * The login command of {@code environment}: this SDK's, with {@code --sandbox} for the sandbox.
   *
   * @param environment the environment
   * @return the command
   */
  public static String loginCommand(ApiEnvironment environment) {
    String command = "java -jar tradesmart-" + Version.VERSION + ".jar login";
    return environment == ApiEnvironment.SANDBOX ? command + " --sandbox" : command;
  }

  /**
   * The logout command of {@code environment}: this SDK's, with {@code --sandbox} for the sandbox.
   *
   * @param environment the environment
   * @return the command
   */
  public static String logoutCommand(ApiEnvironment environment) {
    String command = "java -jar tradesmart-" + Version.VERSION + ".jar logout";
    return environment == ApiEnvironment.SANDBOX ? command + " --sandbox" : command;
  }

  /**
   * How to log in to {@code environment}: this SDK's command, or the Python or JavaScript one (all
   * three save the same login).
   *
   * @param environment the environment
   * @return the hint, for example {@code log in with `...` (or ...)}
   */
  public static String loginHint(ApiEnvironment environment) {
    String suffix = environment == ApiEnvironment.SANDBOX ? " --sandbox" : "";
    return "log in with `"
        + loginCommand(environment)
        + "` (or the Python SDK's `python -m tradesmart login"
        + suffix
        + "`, or the JavaScript SDK's `npx tradesmart login"
        + suffix
        + "`)";
  }

  /**
   * {@code the sandbox} or {@code production}, as the token-file refusals name an environment.
   *
   * @param environment the environment
   * @return the words
   */
  public static String describe(ApiEnvironment environment) {
    return environment == ApiEnvironment.SANDBOX ? "the sandbox" : "production";
  }

  /**
   * {@code TRADESMART_ENVIRONMENT}: trimmed, ASCII case ignored, blank is unset.
   *
   * @param env the environment variables
   * @return the environment it names, or {@code null} when it is unset or blank
   * @throws ConfigurationException for any other value (never a fall-back to production)
   */
  public static @Nullable ApiEnvironment selectedByVariable(
      Function<String, @Nullable String> env) {
    String value = env.apply(VARIABLE);
    if (value == null) {
      return null;
    }
    value = in.tradesmartonline.sdk.impl.types.Whitespace.strip(value);
    if (value.isEmpty()) {
      return null;
    }
    // ASCII-only case folding: a look-alike such as U+017F (long s) is refused, never folded.
    boolean ascii = value.chars().allMatch(c -> c < 0x80);
    ApiEnvironment chosen = ApiEnvironment.ofWire(ascii ? value.toLowerCase(Locale.ROOT) : value);
    if (chosen == null) {
      throw new ConfigurationException(VARIABLE + " must be 'production' or 'sandbox'");
    }
    return chosen;
  }

  /**
   * The host of {@code url} as written: the text between {@code ://} and the next {@code /}, {@code
   * \}, {@code ?} or {@code #}, without user information, port and the brackets of an IPv6 address.
   * Read from the text, not through {@link URI}, which refuses some netlocs, so the non-ASCII test
   * still sees them. Not lower-cased.
   */
  private static @Nullable String rawHost(String url) {
    int at = url.indexOf("://");
    if (at < 0) {
      return null;
    }
    String authority = url.substring(at + 3);
    for (int i = 0; i < authority.length(); i++) {
      char c = authority.charAt(i);
      if (c == '/' || c == '\\' || c == '?' || c == '#') {
        authority = authority.substring(0, i);
        break;
      }
    }
    authority = authority.substring(authority.lastIndexOf('@') + 1);
    String host;
    int close = authority.indexOf(']');
    if (authority.startsWith("[") && close > 0) {
      host = authority.substring(1, close);
    } else {
      int colon = authority.indexOf(':');
      host = colon >= 0 ? authority.substring(0, colon) : authority;
    }
    return host.isEmpty() ? null : host;
  }

  private static boolean hasNonAsciiHost(String url) {
    String host = rawHost(url);
    return host != null && host.chars().anyMatch(c -> c >= 0x80);
  }

  /**
   * Whether the authority of {@code url} (the raw text between the first {@code //} and the next
   * {@code /}, {@code ?} or {@code #}; the whole value without {@code //}) holds a {@code %} or a
   * backslash.
   */
  private static boolean hasEncodedHost(String url) {
    int start = url.indexOf("//");
    String authority = start < 0 ? url : url.substring(start + 2);
    for (int i = 0; i < authority.length(); i++) {
      char c = authority.charAt(i);
      if (c == '/' || c == '?' || c == '#') {
        return false;
      }
      if (c == '%' || c == '\\') {
        return true;
      }
    }
    return false;
  }

  private static String stripDot(String host) {
    String lower = host.toLowerCase(Locale.ROOT);
    return lower.endsWith(".") ? lower.substring(0, lower.length() - 1) : lower;
  }

  /** Whether the host of {@code url} is {@code expected} (case and one trailing dot ignored). */
  private static boolean isHost(String url, String expected) {
    String host = rawHost(url);
    if (host != null && stripDot(host).equals(expected)) {
      return true;
    }
    try {
      // Fail safe: what the JDK's own parser connects to.
      String parsed = URI.create(url).getHost();
      return parsed != null && stripDot(parsed).equals(expected);
    } catch (IllegalArgumentException e) {
      return false;
    }
  }

  /** Whether the host of {@code url} is the production host (case and one trailing dot ignored). */
  private static boolean isProductionHost(String url) {
    return isHost(url, PRODUCTION_HOST);
  }

  /**
   * The sandbox host, derived from the published constant (never written on its own): a production
   * client warns when an address names it.
   */
  private static final String SANDBOX_HOST = restHost(ClientConfig.SANDBOX_BASE_URL);

  /**
   * The host of {@code url} as the authentication note names it (§4.2): lower case, without user
   * information, path or scheme; {@code :<port>} only when the URL names a port other than its
   * scheme's default (443 for https and wss, 80 for http and ws); an IPv6 address in brackets.
   *
   * @param url the address
   * @return the host
   */
  public static String displayHost(String url) {
    try {
      URI uri = new URI(url);
      String host = uri.getHost();
      if (host != null) {
        host = host.toLowerCase(Locale.ROOT);
        if (host.indexOf(':') >= 0 && !host.startsWith("[")) {
          host = "[" + host + "]";
        }
        int port = uri.getPort();
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        return port >= 0 && port != defaultPort(scheme) ? host + ":" + port : host;
      }
    } catch (java.net.URISyntaxException e) {
      // read from the text below
    }
    int at = url.indexOf("://");
    String authority = at < 0 ? url : url.substring(at + 3);
    for (int i = 0; i < authority.length(); i++) {
      char c = authority.charAt(i);
      if (c == '/' || c == '\\' || c == '?' || c == '#') {
        authority = authority.substring(0, i);
        break;
      }
    }
    return authority.substring(authority.lastIndexOf('@') + 1).toLowerCase(Locale.ROOT);
  }

  private static int defaultPort(String scheme) {
    return switch (scheme) {
      case "https", "wss" -> 443;
      case "http", "ws" -> 80;
      default -> -1;
    };
  }

  /**
   * {@code " (this client: <environment>, <REST host>)"} or {@code " (this stream: <environment>,
   * <WebSocket host>)"}: added to an authentication refusal the server sent (§4.2).
   *
   * @param config the resolved configuration
   * @param stream whether for a stream (its WebSocket address) rather than a client
   * @return the note, with its leading space
   */
  public static String authNote(ClientConfig config, boolean stream) {
    String url = stream ? config.wsUrl() : config.baseUrl();
    return " (this "
        + (stream ? "stream" : "client")
        + ": "
        + effective(config).wire()
        + ", "
        + displayHost(url)
        + ")";
  }

  /** The lower-case host of the REST address, for the INFO line (no port, no user). */
  private static String restHost(String url) {
    String host = rawHost(url);
    return host == null ? "" : host.toLowerCase(Locale.ROOT);
  }

  private static String address(ClientConfig config, String name) {
    return switch (name) {
      case "base_url" -> config.baseUrl();
      case "ws_url" -> config.wsUrl();
      case "authorize_url" -> config.authorizeUrl();
      default -> config.scriptMasterBaseUrl();
    };
  }

  /**
   * {@code config} with its effective environment set and its final addresses.
   *
   * <p>{@code fromEnv} reads {@code TRADESMART_ENVIRONMENT} through {@code config.environment()}
   * (validated even when the configuration sets the environment; a value naming the other
   * environment is a conflict). The plain constructors pass {@code false} and never read it.
   * Returns {@code config} itself when nothing changes, so a resolved configuration resolves to
   * itself.
   *
   * @param config the configuration
   * @param fromEnv whether the variable is read
   * @return the resolved configuration; its {@code apiEnvironment()} is never {@code null}
   * @throws ConfigurationException for a bad variable, a conflict, or an address the sandbox
   *     refuses
   */
  public static ClientConfig resolve(ClientConfig config, boolean fromEnv) {
    ApiEnvironment variable = fromEnv ? selectedByVariable(config.environment()) : null;
    ApiEnvironment environment = config.apiEnvironment();
    if (environment == null) {
      environment = variable != null ? variable : ApiEnvironment.PRODUCTION;
    } else if (variable != null && variable != environment) {
      throw new ConfigurationException(
          VARIABLE
              + "="
              + variable.wire()
              + " conflicts with the config's environment '"
              + environment.wire()
              + "'; remove one");
    }
    ClientConfig defaults = ClientConfig.defaults();
    String base = config.baseUrl();
    String ws = config.wsUrl();
    String authorize = config.authorizeUrl();
    String script = config.scriptMasterBaseUrl();
    boolean changed = false;
    if (environment == ApiEnvironment.SANDBOX) {
      if (base.equals(defaults.baseUrl()) && !base.equals(ClientConfig.SANDBOX_BASE_URL)) {
        base = ClientConfig.SANDBOX_BASE_URL;
        changed = true;
      }
      if (ws.equals(defaults.wsUrl()) && !ws.equals(ClientConfig.SANDBOX_WS_URL)) {
        ws = ClientConfig.SANDBOX_WS_URL;
        changed = true;
      }
      if (authorize.equals(defaults.authorizeUrl())
          && !authorize.equals(ClientConfig.SANDBOX_AUTHORIZE_URL)) {
        authorize = ClientConfig.SANDBOX_AUTHORIZE_URL;
        changed = true;
      }
      if (script.equals(defaults.scriptMasterBaseUrl())
          && !script.equals(ClientConfig.SANDBOX_SCRIPT_MASTER_BASE_URL)) {
        script = ClientConfig.SANDBOX_SCRIPT_MASTER_BASE_URL;
        changed = true;
      }
      List<String> finals = List.of(base, ws, authorize);
      for (int i = 0; i < finals.size(); i++) { // every field's non-ASCII test first
        if (hasNonAsciiHost(finals.get(i))) {
          throw new ConfigurationException(
              "environment 'sandbox' cannot use a non-ASCII host in " + GUARDED.get(i));
        }
      }
      // Then every field's encoded-host test: a browser decodes "%2E" and reads "\" as "/".
      for (int i = 0; i < finals.size(); i++) {
        if (hasEncodedHost(finals.get(i))) {
          throw new ConfigurationException(
              "environment 'sandbox' cannot use an encoded host in " + GUARDED.get(i));
        }
      }
      for (int i = 0; i < finals.size(); i++) {
        if (isProductionHost(finals.get(i))) {
          throw new ConfigurationException(
              "environment 'sandbox' cannot use the production host in " + GUARDED.get(i));
        }
      }
    }
    if (config.apiEnvironment() == environment && !changed) {
      return config;
    }
    return config.toBuilder()
        .apiEnvironment(environment)
        .baseUrl(base)
        .wsUrl(ws)
        .authorizeUrl(authorize)
        .scriptMasterBaseUrl(script)
        .build();
  }

  /**
   * The environment of a resolved {@code config} (production when, unresolved, it is unset).
   *
   * @param config the configuration
   * @return the environment
   */
  public static ApiEnvironment effective(ClientConfig config) {
    ApiEnvironment environment = config.apiEnvironment();
    return environment == null ? ApiEnvironment.PRODUCTION : environment;
  }

  /**
   * What decided the environment of a {@code fromEnv} built from {@code config} (not resolved): its
   * {@code apiEnvironment}, else {@code TRADESMART_ENVIRONMENT}, else neither.
   *
   * @param config the configuration as given (its {@code environment()} is read)
   * @return the source
   * @throws ConfigurationException for a bad variable
   */
  public static Source source(ClientConfig config) {
    if (config.apiEnvironment() != null) {
      return Source.CONFIG;
    }
    return selectedByVariable(config.environment()) != null ? Source.VARIABLE : Source.DEFAULT;
  }

  /**
   * Logs what a client or stream built from the resolved {@code config} says once: in the sandbox
   * one INFO line; in production one WARN per address on the sandbox host (a sandbox client's
   * configuration reused for production keeps the sandbox addresses).
   *
   * @param config the resolved configuration
   * @param log the {@code tradesmart} logger
   */
  public static void announce(ClientConfig config, SdkLog log) {
    if (config.apiEnvironment() == ApiEnvironment.SANDBOX) {
      log.info("sandbox environment: REST host {}", restHost(config.baseUrl()));
      return;
    }
    for (String name : GUARDED) {
      if (isHost(address(config, name), SANDBOX_HOST)) {
        log.warn(
            "environment 'production' uses the sandbox host in {}; for the sandbox set environment"
                + " sandbox; for production build the client from a default config, not from a"
                + " sandbox client's config",
            name);
      }
    }
  }

  /**
   * Why the login command does not save over {@code path}, a login of {@code fileEnvironment}.
   *
   * @param path the token file
   * @param fileEnvironment the environment the file holds
   * @param pathArg {@code path} as one command-line argument (with the PowerShell mark when its
   *     quoting works only there)
   * @param variableSet whether {@code TRADESMART_ENVIRONMENT} is set (not blank)
   * @return the message
   */
  public static String saveRefusal(
      Path path, ApiEnvironment fileEnvironment, String pathArg, boolean variableSet) {
    return path
        + " holds a "
        + fileEnvironment.wire()
        + " login; use another --token-file, or remove it with: "
        + logoutCommand(fileEnvironment)
        + " --token-file "
        + pathArg
        + (variableSet ? UNSET_VARIABLE_FIRST : "");
  }

  /**
   * Why {@code logout} does not remove {@code path}, a login of {@code fileEnvironment}.
   *
   * @param path the token file
   * @param fileEnvironment the environment the file holds
   * @param pathArg {@code path} as one command-line argument
   * @param variableSet whether {@code TRADESMART_ENVIRONMENT} is set (not blank)
   * @return the message
   */
  public static String logoutRefusal(
      Path path, ApiEnvironment fileEnvironment, String pathArg, boolean variableSet) {
    return path
        + " holds a "
        + fileEnvironment.wire()
        + " login; not removed; remove it with: "
        + logoutCommand(fileEnvironment)
        + " --token-file "
        + pathArg
        + (variableSet ? UNSET_VARIABLE_FIRST : "");
  }
}
