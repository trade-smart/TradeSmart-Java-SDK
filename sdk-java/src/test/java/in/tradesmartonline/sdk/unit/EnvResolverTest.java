package in.tradesmartonline.sdk.unit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import in.tradesmartonline.sdk.AccessToken;
import in.tradesmartonline.sdk.ApiEnvironment;
import in.tradesmartonline.sdk.Secret;
import in.tradesmartonline.sdk.errors.AuthenticationException;
import in.tradesmartonline.sdk.errors.ConfigurationException;
import in.tradesmartonline.sdk.impl.auth.EnvResolver;
import in.tradesmartonline.sdk.impl.auth.Environments;
import in.tradesmartonline.sdk.impl.auth.Expiry;
import in.tradesmartonline.sdk.impl.auth.Platform;
import in.tradesmartonline.sdk.impl.auth.ResolvedCredentials;
import in.tradesmartonline.sdk.impl.auth.StoredLogin;
import in.tradesmartonline.sdk.impl.auth.TokenFile;
import in.tradesmartonline.sdk.impl.auth.TokenText;
import in.tradesmartonline.sdk.support.TestEnvironment;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The {@code fromEnv} precedence of sdk-behaviour.md §6.4, with an injected environment. */
class EnvResolverTest {

  /** The production login hint (6.8). */
  private static final String LOGIN_HINT = Environments.loginHint(ApiEnvironment.PRODUCTION);

  private static final OffsetDateTime ISSUED = OffsetDateTime.parse("2026-11-10T09:15:30+05:30");

  /** Before the saved login expires (2026-11-11T06:00+05:30). */
  private static final Clock VALID =
      Clock.fixed(ISSUED.toInstant().plusSeconds(60), ZoneOffset.UTC);

  /** After it. */
  private static final Clock EXPIRED =
      Clock.fixed(Expiry.next(ISSUED).toInstant().plusSeconds(1), ZoneOffset.UTC);

  @TempDir Path dir;

  private Path tokenFile() {
    return Path.of(TestEnvironment.current().get("TRADESMART_TOKEN_FILE"));
  }

  /** The token folder is shared by the methods of this class: each test starts without a file. */
  @AfterEach
  void removeTheTokenFile() throws IOException {
    Files.deleteIfExists(tokenFile());
  }

  private void saveLogin(String clientId) throws IOException {
    TokenFile.write(
        tokenFile(),
        new StoredLogin(clientId, Secret.of("saved-token"), ISSUED, Expiry.next(ISSUED)));
  }

  /** The isolated test environment (its token file is empty) with {@code pairs} added. */
  private static Function<String, @Nullable String> env(String... pairs) {
    Map<String, String> map = new HashMap<>(TestEnvironment.current());
    for (int i = 0; i < pairs.length; i += 2) {
      map.put(pairs[i], pairs[i + 1]);
    }
    return map::get;
  }

  /** {@code env} without the variables {@code names}. */
  private static Function<String, @Nullable String> without(
      Function<String, @Nullable String> env, String... names) {
    Set<String> removed = Set.of(names);
    return name -> removed.contains(name) ? null : env.apply(name);
  }

  private ResolvedCredentials resolve(Function<String, @Nullable String> env, Clock clock) {
    return EnvResolver.resolve(env, Platform.current(), dir, clock, EnvResolver.Kind.CLIENT, true);
  }

  @Test
  void clientIdAndTokenFromTheEnvironmentAreUsedAsIsWithoutReadingTheFile() throws IOException {
    Files.writeString(tokenFile(), "not JSON", StandardCharsets.UTF_8);
    ResolvedCredentials got =
        resolve(
            env("TRADESMART_CLIENT_ID", " ABC123 ", "TRADESMART_ACCESS_TOKEN", "env-token\n"),
            VALID);
    assertThat(got.clientId()).isEqualTo("ABC123");
    assertThat(got.envToken()).isEqualTo(Secret.of("env-token"));
    assertThat(got.savedToken()).isNull();
    assertThat(got.hasToken()).isTrue();
    assertThat(got.missingTokenReason()).isNull();
    assertThat(got.tokenFile()).isEqualTo(tokenFile());
  }

  @Test
  void aTokenWithoutAClientIdIsAConfigurationError() throws IOException {
    saveLogin("ABC123");
    assertThatThrownBy(() -> resolve(env("TRADESMART_ACCESS_TOKEN", "env-token"), VALID))
        .isExactlyInstanceOf(ConfigurationException.class)
        .hasMessage(
            "TRADESMART_ACCESS_TOKEN is set but TRADESMART_CLIENT_ID is not; set both, or unset"
                + " TRADESMART_ACCESS_TOKEN and "
                + LOGIN_HINT
                + " to use the saved login");
  }

  /**
   * §6.3: the token's characters are checked by the REST client when it is set, not by the
   * resolution, and the stream classes do not apply that check (as Python and JavaScript).
   */
  @Test
  void theResolutionDoesNotCheckTheTokenCharacters() throws IOException {
    for (EnvResolver.Kind kind : EnvResolver.Kind.values()) {
      for (String token : new String[] {"zqxévw", "zq xv"}) {
        ResolvedCredentials got =
            EnvResolver.resolve(
                env("TRADESMART_CLIENT_ID", "ABC123", "TRADESMART_ACCESS_TOKEN", token),
                Platform.current(),
                dir,
                VALID,
                kind,
                true);
        assertThat(got.envToken()).isEqualTo(Secret.of(token));
      }
    }
    TokenFile.write(
        tokenFile(), new StoredLogin("ABC123", Secret.of("zq xvé"), ISSUED, Expiry.next(ISSUED)));
    ResolvedCredentials stream =
        EnvResolver.resolve(env(), Platform.current(), dir, VALID, EnvResolver.Kind.STREAM, true);
    AccessToken saved = stream.savedToken();
    assertThat(saved).isNotNull();
    assertThat(saved.accessToken().reveal()).isEqualTo("zq xvé");
    // The REST client's rule, for its constructor and setAccessToken.
    assertThatThrownBy(() -> TokenText.requireSendable("zqxévw"))
        .isExactlyInstanceOf(ConfigurationException.class)
        .hasMessage(TokenText.UNSENDABLE)
        .hasMessageNotContaining("zqx");
  }

  @Test
  void aMissingHomeIsNoErrorWhenTheEnvironmentHasTheClientIdAndToken() {
    for (Platform platform : Platform.values()) {
      Function<String, @Nullable String> environment =
          without(
              env("TRADESMART_CLIENT_ID", "ABC123", "TRADESMART_ACCESS_TOKEN", "env-token"),
              "TRADESMART_TOKEN_FILE",
              "HOME",
              "XDG_CONFIG_HOME",
              "USERPROFILE",
              "APPDATA",
              "HOMEDRIVE",
              "HOMEPATH");
      ResolvedCredentials got =
          EnvResolver.resolve(environment, platform, dir, VALID, EnvResolver.Kind.CLIENT, true);
      assertThat(got.clientId()).isEqualTo("ABC123");
      assertThat(got.envToken()).isEqualTo(Secret.of("env-token"));
      assertThat(got.tokenFile()).isNull();
    }
  }

  /** A quoted (invalid) token file path does not break a full environment. */
  @Test
  void anInvalidTokenFilePathIsNoErrorWhenTheEnvironmentHasTheClientIdAndToken() {
    for (Platform platform : Platform.values()) {
      ResolvedCredentials got =
          EnvResolver.resolve(
              env(
                  "TRADESMART_CLIENT_ID",
                  "ABC123",
                  "TRADESMART_ACCESS_TOKEN",
                  "env-token",
                  "TRADESMART_TOKEN_FILE",
                  "zq\u0000x.json"),
              platform,
              dir,
              VALID,
              EnvResolver.Kind.CLIENT,
              true);
      assertThat(got.clientId()).isEqualTo("ABC123");
      assertThat(got.tokenFile()).isNull();
    }
    assertThatThrownBy(
            () ->
                resolve(
                    env("TRADESMART_CLIENT_ID", "ABC123", "TRADESMART_TOKEN_FILE", "zq\u0000x"),
                    VALID))
        .isExactlyInstanceOf(ConfigurationException.class)
        .hasMessageStartingWith("TRADESMART_TOKEN_FILE is not a valid path")
        .hasMessageNotContaining("zq");
  }

  @Test
  void environmentValuesAreStrippedOfPythonWhitespace() {
    ResolvedCredentials got =
        resolve(
            env("TRADESMART_CLIENT_ID", " ABC123 ", "TRADESMART_ACCESS_TOKEN", " env-token\u0085"),
            VALID);
    assertThat(got.clientId()).isEqualTo("ABC123");
    assertThat(got.envToken()).isEqualTo(Secret.of("env-token"));
  }

  @Test
  void aMissingHomeIsAnErrorWhenTheTokenFileIsNeeded() {
    Function<String, @Nullable String> environment =
        without(
            env("TRADESMART_CLIENT_ID", "ABC123", "TRADESMART_APP_KEY", "app"),
            "TRADESMART_TOKEN_FILE",
            "HOME",
            "XDG_CONFIG_HOME");
    assertThatThrownBy(
            () ->
                EnvResolver.resolve(
                    environment, Platform.POSIX, dir, VALID, EnvResolver.Kind.CLIENT, true))
        .isExactlyInstanceOf(ConfigurationException.class)
        .hasMessageStartingWith("cannot find the home folder: HOME is not set");
  }

  @Test
  void theSavedLoginGivesTheClientIdAndTheToken() throws IOException {
    saveLogin("ABC123");
    ResolvedCredentials got = resolve(env(), VALID);
    assertThat(got.clientId()).isEqualTo("ABC123");
    assertThat(got.envToken()).isNull();
    AccessToken token = got.savedToken();
    assertThat(token).isNotNull();
    assertThat(token.accessToken().reveal()).isEqualTo("saved-token");
    assertThat(token.expiresAt()).isEqualTo(Expiry.next(ISSUED));
    assertThat(got.toString()).doesNotContain("saved-token");
  }

  @Test
  void aSavedLoginMatchesTheClientIdIgnoringCaseAndWhitespace() throws IOException {
    saveLogin("ABC123");
    ResolvedCredentials got = resolve(env("TRADESMART_CLIENT_ID", " abc123\t"), VALID);
    assertThat(got.clientId()).isEqualTo("abc123");
    assertThat(got.savedToken()).isNotNull();
  }

  @Test
  void noClientIdAndNoSavedLoginIsAConfigurationErrorNamingTheLoginCommand() {
    assertThatThrownBy(() -> resolve(env("TRADESMART_APP_KEY", "app"), VALID))
        .isExactlyInstanceOf(ConfigurationException.class)
        .hasMessage(
            "TRADESMART_CLIENT_ID is not set and there is no saved login at "
                + tokenFile()
                + "; "
                + LOGIN_HINT);
  }

  @Test
  void aSavedLoginForAnotherClientIdIsNotUsed() throws IOException {
    saveLogin("OTHER9");
    assertThatThrownBy(() -> resolve(env("TRADESMART_CLIENT_ID", "ABC123"), VALID))
        .isExactlyInstanceOf(ConfigurationException.class)
        .hasMessage(
            "No access token: TRADESMART_ACCESS_TOKEN is not set and the saved login at "
                + tokenFile()
                + " is for a different client id; "
                + LOGIN_HINT);
    ResolvedCredentials withKey =
        resolve(env("TRADESMART_CLIENT_ID", "ABC123", "TRADESMART_APP_KEY", "app"), VALID);
    assertThat(withKey.hasToken()).isFalse();
    assertThat(withKey.missingTokenReason())
        .isEqualTo("the saved login at " + tokenFile() + " is for a different client id");
  }

  @Test
  void anExpiredSavedLoginIsAnAuthenticationErrorWithoutAnAppKey() throws IOException {
    saveLogin("ABC123");
    assertThatThrownBy(() -> resolve(env(), EXPIRED))
        .isExactlyInstanceOf(AuthenticationException.class)
        .hasMessage(
            "No usable access token: the saved login at "
                + tokenFile()
                + " expired at 2026-11-11T06:00:00+05:30 (tokens are valid until 06:00 IST); "
                + LOGIN_HINT);
    ResolvedCredentials withKey = resolve(env("TRADESMART_APP_KEY", "app"), EXPIRED);
    assertThat(withKey.hasToken()).isFalse();
    assertThat(withKey.clientId()).isEqualTo("ABC123");
    assertThat(withKey.missingTokenReason()).contains("expired at");
  }

  @Test
  void anExpiredSavedLoginIsUsedWhenTheExpiryCheckIsOff() throws IOException {
    saveLogin("ABC123");
    ResolvedCredentials got =
        EnvResolver.resolve(
            env(), Platform.current(), dir, EXPIRED, EnvResolver.Kind.CLIENT, false);
    assertThat(got.savedToken()).isNotNull();
  }

  @Test
  void appAndSecretKeysAreStrippedAndBlankCountsAsUnset() {
    ResolvedCredentials got =
        resolve(
            env(
                "TRADESMART_CLIENT_ID", "ABC123",
                "TRADESMART_APP_KEY", " app-key ",
                "TRADESMART_SECRET_KEY", " \n"),
            VALID);
    assertThat(got.appKey()).isEqualTo(Secret.of("app-key"));
    assertThat(got.secretKey()).isNull();
    assertThat(got.hasToken()).isFalse();
    assertThat(got.missingTokenReason()).isEqualTo("there is no saved login at " + tokenFile());
    assertThat(got.toString()).doesNotContain("app-key");
  }

  @Test
  void aStreamIgnoresTheAppKey() {
    Function<String, @Nullable String> environment =
        env("TRADESMART_CLIENT_ID", "ABC123", "TRADESMART_APP_KEY", "app-key");
    assertThatThrownBy(
            () ->
                EnvResolver.resolve(
                    environment, Platform.current(), dir, VALID, EnvResolver.Kind.STREAM, true))
        .isExactlyInstanceOf(ConfigurationException.class)
        .hasMessageStartingWith("No access token");
  }

  @Test
  void theTokenFileVariableIsUsedAndABlankOneMeansTheDefault() throws IOException {
    Path custom = dir.resolve("custom.json");
    TokenFile.write(
        custom, new StoredLogin("ABC123", Secret.of("saved-token"), ISSUED, Expiry.next(ISSUED)));
    ResolvedCredentials got = resolve(env("TRADESMART_TOKEN_FILE", " " + custom + " "), VALID);
    assertThat(got.tokenFile()).isEqualTo(custom);
    assertThat(got.savedToken()).isNotNull();
    ResolvedCredentials blank =
        EnvResolver.resolve(
            env(
                "TRADESMART_TOKEN_FILE",
                " ",
                "TRADESMART_CLIENT_ID",
                "X",
                "TRADESMART_APP_KEY",
                "k"),
            Platform.POSIX,
            dir,
            VALID,
            EnvResolver.Kind.CLIENT,
            true);
    assertThat(blank.tokenFile())
        .isEqualTo(
            Path.of(TestEnvironment.current().get("XDG_CONFIG_HOME"), "tradesmart", "token.json"));
  }

  @Test
  void anUnusableTokenFileIsReportedAsTheReasonWithoutItsContent() throws IOException {
    Files.writeString(tokenFile(), "{\"access_token\": \"secret-in-file\"", StandardCharsets.UTF_8);
    assertThatThrownBy(() -> resolve(env(), VALID))
        .isExactlyInstanceOf(ConfigurationException.class)
        .hasMessageContaining("the saved login at " + tokenFile())
        .hasMessageNotContaining("secret-in-file");
  }
}
