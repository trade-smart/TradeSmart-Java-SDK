package in.tradesmartonline.sdk.unit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import in.tradesmartonline.sdk.ApiEnvironment;
import in.tradesmartonline.sdk.AsyncTradeSmart;
import in.tradesmartonline.sdk.ClientConfig;
import in.tradesmartonline.sdk.Secret;
import in.tradesmartonline.sdk.TradeSmart;
import in.tradesmartonline.sdk.errors.AuthenticationException;
import in.tradesmartonline.sdk.errors.ConfigurationException;
import in.tradesmartonline.sdk.impl.auth.Environments;
import in.tradesmartonline.sdk.impl.auth.Expiry;
import in.tradesmartonline.sdk.impl.auth.Platform;
import in.tradesmartonline.sdk.impl.auth.StoredLogin;
import in.tradesmartonline.sdk.impl.auth.TokenFile;
import in.tradesmartonline.sdk.impl.call.ClientCore;
import in.tradesmartonline.sdk.impl.call.ClientFactories;
import in.tradesmartonline.sdk.support.Harness;
import in.tradesmartonline.sdk.support.InMemoryTransport;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CompletionException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Telling production and the sandbox apart (sdk-behaviour.md §6.8, §4.2) beyond the shared vectors:
 * the delayed error of a token-less {@code fromEnv} client, the token-file messages of the sandbox,
 * and the environment note of the async token exchange.
 */
class EnvironmentGuidanceTest {

  private static final OffsetDateTime ISSUED = OffsetDateTime.parse("2026-11-10T09:15:30+05:30");
  private static final String NOTE =
      " (selected by TRADESMART_ENVIRONMENT=sandbox; unset it, or set it to production, for your"
          + " live account)";

  @TempDir Path dir;

  private final Harness harness = new Harness();

  private Map<String, String> env(String... pairs) {
    Map<String, String> map = new HashMap<>();
    map.put("HOME", dir.toString());
    map.put("USERPROFILE", dir.toString());
    map.put("XDG_CONFIG_HOME", dir.toString());
    map.put("APPDATA", dir.toString());
    for (int i = 0; i < pairs.length; i += 2) {
      map.put(pairs[i], pairs[i + 1]);
    }
    return map;
  }

  private ClientCore fromEnv(Map<String, String> env) {
    return ClientCore.fromEnv(
        ClientConfig.builder().environment(env::get).build(), false, harness.wiring());
  }

  private static int count(String text, String part) {
    int n = 0;
    for (int at = text.indexOf(part); at >= 0; at = text.indexOf(part, at + 1)) {
      n++;
    }
    return n;
  }

  // ---------------------------------------------------------------- the delayed error

  @Test
  void theDelayedErrorOfASandboxClientChosenByTheVariableEndsWithTheNote() {
    ClientCore core =
        fromEnv(
            env(
                Environments.VARIABLE,
                "sandbox",
                "TRADESMART_SANDBOX_CLIENT_ID",
                "SANDID1",
                "TRADESMART_SANDBOX_APP_KEY",
                "sandbox-app-key-1"));
    Path file = dir.resolve("tradesmart").resolve("sandbox-token.json");

    assertThatThrownBy(core::bearer)
        .isExactlyInstanceOf(AuthenticationException.class)
        .hasMessage(
            "No access token set: there is no saved login at "
                + file
                + "; "
                + Environments.loginHint(ApiEnvironment.SANDBOX)
                + " or call generateSession()"
                + NOTE);
  }

  @Test
  void theDelayedErrorNamesTheLoginCommandOnceAfterTheReadRefusal() throws IOException {
    Path file = dir.resolve("tradesmart").resolve("sandbox-token.json");
    Files.createDirectories(file.getParent());
    TokenFile.write(
        file,
        new StoredLogin("PRODID1", Secret.of("saved-token"), ISSUED, Expiry.next(ISSUED)),
        ApiEnvironment.PRODUCTION);
    ClientCore core =
        fromEnv(
            env(
                Environments.VARIABLE,
                "sandbox",
                "TRADESMART_SANDBOX_CLIENT_ID",
                "SANDID1",
                "TRADESMART_SANDBOX_APP_KEY",
                "sandbox-app-key-1"));

    assertThatThrownBy(core::bearer)
        .hasMessage(
            "No access token set: the saved login at "
                + file
                + " is for production; log in with: "
                + Environments.loginCommand(ApiEnvironment.SANDBOX)
                + " or call generateSession()"
                + NOTE);
  }

  @Test
  void theReadRefusalInFromEnvAddsNoSecondLoginHint() throws IOException {
    Path file = dir.resolve("tradesmart").resolve("token.json");
    Files.createDirectories(file.getParent());
    TokenFile.write(
        file,
        new StoredLogin("SANDID1", Secret.of("saved-token"), ISSUED, Expiry.next(ISSUED)),
        ApiEnvironment.SANDBOX);

    assertThatThrownBy(() -> fromEnv(env()))
        .isExactlyInstanceOf(ConfigurationException.class)
        .hasMessage(
            "TRADESMART_CLIENT_ID is not set and the saved login at "
                + file
                + " is for the sandbox; log in with: "
                + Environments.loginCommand(ApiEnvironment.PRODUCTION))
        .satisfies(
            e ->
                assertThat(count(e.getMessage(), "python -m tradesmart login"))
                    .as("no other SDK's command either")
                    .isZero());
  }

  @Test
  void theDelayedErrorOfAProductionClientPointsAtTheDefaultSandboxLogin() throws IOException {
    Path sandboxFile = dir.resolve("tradesmart").resolve("sandbox-token.json");
    Files.createDirectories(sandboxFile.getParent());
    Files.writeString(sandboxFile, "{not json");
    ClientCore core =
        fromEnv(
            env("TRADESMART_CLIENT_ID", "PRODID1", "TRADESMART_APP_KEY", "production-app-key-1"));

    assertThatThrownBy(core::bearer)
        .hasMessageEndingWith(
            " or call generateSession() (a sandbox login exists at "
                + sandboxFile
                + "; for the sandbox set environment sandbox or TRADESMART_ENVIRONMENT=sandbox)");
  }

  // ---------------------------------------------------------------- token-file messages

  @Test
  void sandboxMessagesAboutTheTokenFileNameOnlyTheSandboxVariable() {
    Map<String, String> noHome = new HashMap<>();
    assertThatThrownBy(
            () -> TokenFile.resolvePath(noHome::get, Platform.POSIX, dir, ApiEnvironment.SANDBOX))
        .isInstanceOf(ConfigurationException.class)
        .hasMessage(
            "cannot find the home folder: HOME is not set; set it, or set"
                + " TRADESMART_SANDBOX_TOKEN_FILE to the token file's path");
    Map<String, String> badFolder = Map.of("XDG_CONFIG_HOME", "bad\0folder");
    assertThatThrownBy(
            () ->
                TokenFile.resolvePath(badFolder::get, Platform.POSIX, dir, ApiEnvironment.SANDBOX))
        .hasMessage(
            "XDG_CONFIG_HOME is not a valid path; fix it, or set TRADESMART_SANDBOX_TOKEN_FILE to"
                + " the token file's full path");
    assertThatThrownBy(() -> TokenFile.resolvePath(noHome::get, Platform.POSIX, dir))
        .hasMessageContaining("set TRADESMART_TOKEN_FILE to");
  }

  // ---------------------------------------------------------------- the async token exchange

  @Test
  void theAsyncTokenExchangeNamesTheClientEnvironmentWhenRefused() {
    harness.transport.reply(
        InMemoryTransport.ok("{\"stat\":\"Not_Ok\",\"emsg\":\"Invalid Input\"}"));
    ClientConfig sandbox = ClientConfig.builder().apiEnvironment(ApiEnvironment.SANDBOX).build();
    try (AsyncTradeSmart client =
        ClientFactories.async(
            "TEST123",
            TradeSmart.Options.builder()
                .appKey("APPKEY-SYNTH")
                .secretKey("SECRET-SYNTH")
                .config(sandbox)
                .build(),
            harness.wiring())) {
      assertThatThrownBy(() -> client.generateSession("synthetic-code").join())
          .isInstanceOf(CompletionException.class)
          .cause()
          .isExactlyInstanceOf(AuthenticationException.class)
          .hasMessage(
              "GenAcsTok failed: Invalid Input (this client: sandbox, "
                  + URI.create(ClientConfig.SANDBOX_BASE_URL).getHost()
                  + ")");
    }
  }
}
