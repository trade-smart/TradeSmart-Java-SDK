package in.tradesmartonline.sdk.impl.auth;

import in.tradesmartonline.sdk.AccessToken;
import in.tradesmartonline.sdk.ApiEnvironment;
import in.tradesmartonline.sdk.Secret;
import in.tradesmartonline.sdk.errors.AuthenticationException;
import in.tradesmartonline.sdk.errors.ConfigurationException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.Objects;
import java.util.function.Function;
import org.jspecify.annotations.Nullable;

/**
 * The {@code fromEnv} resolution (sdk-behaviour.md §6.4): the client id, token, keys and token file
 * from the {@code TRADESMART_*} variables and the saved login. Every value is stripped of
 * surrounding whitespace and a blank one counts as unset. Errors name the problem and the login
 * command, never a token, a key or the token file's contents.
 */
public final class EnvResolver {

  /** Who the values are for: a client reads the App Key and Secret Key, a stream does not. */
  public enum Kind {
    /** {@code TradeSmart} / {@code AsyncTradeSmart}. */
    CLIENT,
    /** The stream classes (they ignore the App Key). */
    STREAM
  }

  private EnvResolver() {}

  /**
   * Resolves as §6.4 says: client id from {@code TRADESMART_CLIENT_ID}, else the saved login's;
   * token from {@code TRADESMART_ACCESS_TOKEN} (only with {@code TRADESMART_CLIENT_ID}), else the
   * saved login when its client id matches (ignoring case) and, with {@code checkTokenExpiry}, it
   * has not expired. Without a token and without an App Key this fails; with an App Key the reason
   * is returned for the first authenticated call.
   *
   * <p>The token's characters are not checked here: as in the Python SDK, the REST client checks
   * the token when it is set (§6.3), and the stream classes do not apply that check.
   *
   * <p>The token file is read only when a value is still missing. When both {@code
   * TRADESMART_CLIENT_ID} and {@code TRADESMART_ACCESS_TOKEN} are set, an unknown home folder is
   * not an error ({@link ResolvedCredentials#tokenFile()} is then {@code null}).
   *
   * @param env the environment ({@code ClientConfig.environment()})
   * @param platform whose token-file location rules apply
   * @param cwd the current folder (for a relative {@code TRADESMART_TOKEN_FILE})
   * @param clock this computer's clock
   * @param kind a client or a stream (a stream ignores the App Key and Secret Key)
   * @param checkTokenExpiry {@code ClientConfig.checkTokenExpiry()}: an expired saved login is not
   *     used
   * @return the values
   * @throws ConfigurationException without a usable token and without an App Key, for a token
   *     without a client id, or when the token file is needed and its location is unknown
   * @throws AuthenticationException when the saved login has expired and there is no App Key
   */
  public static ResolvedCredentials resolve(
      Function<String, @Nullable String> env,
      Platform platform,
      Path cwd,
      Clock clock,
      Kind kind,
      boolean checkTokenExpiry) {
    return resolve(env, platform, cwd, clock, kind, ApiEnvironment.PRODUCTION, checkTokenExpiry);
  }

  /**
   * As {@link #resolve(Function, Platform, Path, Clock, Kind, boolean)} for {@code environment}
   * (§6.8): the sandbox reads only its own {@code TRADESMART_SANDBOX_*} variables and its own saved
   * login, production only {@code TRADESMART_*} and its own; the messages name that environment's
   * variables and login command.
   *
   * @param env the environment variables
   * @param platform whose token-file location rules apply
   * @param cwd the current folder
   * @param clock this computer's clock
   * @param kind a client or a stream
   * @param environment the effective environment of the client or stream
   * @param checkTokenExpiry whether an expired saved login is not used
   * @return the values
   * @throws ConfigurationException as above
   * @throws AuthenticationException when the saved login has expired and there is no App Key
   */
  public static ResolvedCredentials resolve(
      Function<String, @Nullable String> env,
      Platform platform,
      Path cwd,
      Clock clock,
      Kind kind,
      ApiEnvironment environment,
      boolean checkTokenExpiry) {
    return resolve(
        env,
        platform,
        cwd,
        clock,
        kind,
        environment,
        Environments.Source.DEFAULT,
        checkTokenExpiry);
  }

  /**
   * As {@link #resolve(Function, Platform, Path, Clock, Kind, ApiEnvironment, boolean)}, knowing
   * what decided the environment (§6.8): when {@code TRADESMART_ENVIRONMENT} chose the sandbox,
   * every error (and the delayed one) ends with the variable note; in production, when no saved
   * login exists and the per-user default sandbox login does (existence only, never read), the
   * error points at it, naming only the configuration when the configuration set production.
   *
   * @param env the environment variables
   * @param platform whose token-file location rules apply
   * @param cwd the current folder
   * @param clock this computer's clock
   * @param kind a client or a stream
   * @param environment the effective environment of the client or stream
   * @param source what decided {@code environment}
   * @param checkTokenExpiry whether an expired saved login is not used
   * @return the values
   * @throws ConfigurationException as above
   * @throws AuthenticationException when the saved login has expired and there is no App Key
   */
  public static ResolvedCredentials resolve(
      Function<String, @Nullable String> env,
      Platform platform,
      Path cwd,
      Clock clock,
      Kind kind,
      ApiEnvironment environment,
      Environments.Source source,
      boolean checkTokenExpiry) {
    boolean client = kind == Kind.CLIENT;
    Environments.Variables names = Environments.variables(environment);
    String hint = Environments.loginHint(environment);
    String note =
        source == Environments.Source.VARIABLE && environment == ApiEnvironment.SANDBOX
            ? " " + Environments.VARIABLE_NOTE
            : "";
    String clientId = TokenFile.value(env, names.clientId());
    String envToken = TokenFile.value(env, names.accessToken());
    String appKey = client ? TokenFile.value(env, names.appKey()) : null;
    String secretKey = client ? TokenFile.value(env, names.secretKey()) : null;
    if (envToken != null && clientId == null) {
      // Never pair a token from the environment with the saved login's client id.
      throw new ConfigurationException(
          names.accessToken()
              + " is set but "
              + names.clientId()
              + " is not; set both, or unset "
              + names.accessToken()
              + " and "
              + hint
              + " to use the saved login"
              + note);
    }

    if (clientId != null && envToken != null) {
      // Everything comes from the environment: the token file is not read, so its location is
      // only informative and an unknown home folder is not an error.
      return new ResolvedCredentials(
          clientId,
          Secret.of(envToken),
          null,
          secret(appKey),
          secret(secretKey),
          locationIfKnown(env, platform, cwd, environment),
          null,
          null);
    }

    Path tokenFile = TokenFile.resolvePath(env, platform, cwd, environment);
    StoredLogin saved = null;
    String problem = "there is no saved login at " + tokenFile;
    // "; <hint>", or nothing when the problem already names the login command (§6.8).
    String tail = "; " + hint;
    try {
      saved = TokenFile.read(tokenFile, clock, environment).orElse(null);
      if (saved == null && environment == ApiEnvironment.PRODUCTION) {
        note = sandboxLoginNote(env, platform, cwd, source == Environments.Source.CONFIG);
      }
    } catch (TokenFile.OtherEnvironmentLoginException e) {
      problem = Objects.requireNonNullElse(e.getMessage(), "the saved login cannot be used");
      tail = "";
    } catch (ConfigurationException e) {
      // The token file's own message: it names the file and the problem, never the contents.
      problem = Objects.requireNonNullElse(e.getMessage(), "the saved login cannot be used");
    }
    if (clientId == null) {
      if (saved == null) {
        throw new ConfigurationException(
            names.clientId() + " is not set and " + problem + tail + note);
      }
      clientId = saved.clientId();
    }

    AccessToken savedToken = null;
    boolean expired = false;
    if (saved != null) {
      AccessToken candidate = saved.toAccessToken();
      if (!saved.clientId().equalsIgnoreCase(clientId)) {
        problem = "the saved login at " + tokenFile + " is for a different client id";
      } else if (checkTokenExpiry && candidate.isExpired(clock)) {
        expired = true;
        problem =
            "the saved login at "
                + tokenFile
                + " expired at "
                + TokenFile.formatTimestamp(candidate.expiresAt())
                + " (tokens are valid until 06:00 IST)";
      } else {
        savedToken = candidate;
      }
    }

    if (savedToken == null && appKey == null) {
      if (expired) {
        throw new AuthenticationException(
            "No usable access token: " + problem + tail + note, "", null, null, null, null);
      }
      throw new ConfigurationException(
          "No access token: " + names.accessToken() + " is not set and " + problem + tail + note);
    }
    return new ResolvedCredentials(
        clientId,
        null,
        savedToken,
        secret(appKey),
        secret(secretKey),
        tokenFile,
        savedToken != null ? null : problem,
        savedToken != null
            ? null
            : "No access token set: " + problem + tail + " or call generateSession()" + note);
  }

  private static @Nullable Secret secret(@Nullable String value) {
    return value == null ? null : Secret.of(value);
  }

  /**
   * For a production {@code fromEnv} that found no saved login: a pointer to the per-user default
   * sandbox login when that file exists (never read; never a path from {@code
   * TRADESMART_SANDBOX_TOKEN_FILE}, which production does not read); else empty.
   *
   * @param inConfig the configuration itself set production (the variable would conflict), so the
   *     pointer names only the configuration
   */
  private static String sandboxLoginNote(
      Function<String, @Nullable String> env, Platform platform, Path cwd, boolean inConfig) {
    Path path;
    try {
      path = TokenFile.defaultPath(env, platform, cwd, ApiEnvironment.SANDBOX);
    } catch (ConfigurationException e) {
      return "";
    }
    boolean exists;
    try {
      exists = Files.exists(path);
    } catch (SecurityException e) {
      exists = false;
    }
    if (!exists) {
      return "";
    }
    return " (a sandbox login exists at "
        + path
        + "; for the sandbox set environment sandbox "
        + (inConfig ? "in the config" : "or " + Environments.VARIABLE + "=sandbox")
        + ")";
  }

  /** The token file's location, or {@code null} when the home folder it needs is unknown. */
  private static @Nullable Path locationIfKnown(
      Function<String, @Nullable String> env,
      Platform platform,
      Path cwd,
      ApiEnvironment environment) {
    try {
      return TokenFile.resolvePath(env, platform, cwd, environment);
    } catch (ConfigurationException e) {
      return null;
    }
  }
}
