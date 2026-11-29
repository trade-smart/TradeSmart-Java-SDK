package in.tradesmartonline.sdk.impl.auth;

import in.tradesmartonline.sdk.AccessToken;
import in.tradesmartonline.sdk.Secret;
import in.tradesmartonline.sdk.Version;
import in.tradesmartonline.sdk.errors.AuthenticationException;
import in.tradesmartonline.sdk.errors.ConfigurationException;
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

  /**
   * How to log in: this SDK's login command, or the Python or JavaScript one (all three save the
   * same login).
   */
  public static final String LOGIN_HINT =
      "log in with `java -jar tradesmart-"
          + Version.VERSION
          + ".jar login` (or the Python SDK's `python -m tradesmart login`, or the JavaScript"
          + " SDK's `npx tradesmart login`)";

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
    boolean client = kind == Kind.CLIENT;
    String clientId = TokenFile.value(env, "TRADESMART_CLIENT_ID");
    String envToken = TokenFile.value(env, "TRADESMART_ACCESS_TOKEN");
    String appKey = client ? TokenFile.value(env, "TRADESMART_APP_KEY") : null;
    String secretKey = client ? TokenFile.value(env, "TRADESMART_SECRET_KEY") : null;
    if (envToken != null && clientId == null) {
      // Never pair a token from the environment with the saved login's client id.
      throw new ConfigurationException(
          "TRADESMART_ACCESS_TOKEN is set but TRADESMART_CLIENT_ID is not; set both, or unset"
              + " TRADESMART_ACCESS_TOKEN and "
              + LOGIN_HINT
              + " to use the saved login");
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
          locationIfKnown(env, platform, cwd),
          null);
    }

    Path tokenFile = TokenFile.resolvePath(env, platform, cwd);
    StoredLogin saved = null;
    String problem = "there is no saved login at " + tokenFile;
    try {
      saved = TokenFile.read(tokenFile, clock).orElse(null);
    } catch (ConfigurationException e) {
      // The token file's own message: it names the file and the problem, never the contents.
      problem = Objects.requireNonNullElse(e.getMessage(), "the saved login cannot be used");
    }
    if (clientId == null) {
      if (saved == null) {
        throw new ConfigurationException(
            "TRADESMART_CLIENT_ID is not set and " + problem + "; " + LOGIN_HINT);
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
            "No usable access token: " + problem + "; " + LOGIN_HINT, "", null, null, null, null);
      }
      throw new ConfigurationException(
          "No access token: TRADESMART_ACCESS_TOKEN is not set and " + problem + "; " + LOGIN_HINT);
    }
    return new ResolvedCredentials(
        clientId,
        null,
        savedToken,
        secret(appKey),
        secret(secretKey),
        tokenFile,
        savedToken != null ? null : problem);
  }

  private static @Nullable Secret secret(@Nullable String value) {
    return value == null ? null : Secret.of(value);
  }

  /** The token file's location, or {@code null} when the home folder it needs is unknown. */
  private static @Nullable Path locationIfKnown(
      Function<String, @Nullable String> env, Platform platform, Path cwd) {
    try {
      return TokenFile.resolvePath(env, platform, cwd);
    } catch (ConfigurationException e) {
      return null;
    }
  }
}
