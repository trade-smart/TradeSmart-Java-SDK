package in.tradesmartonline.sdk.unit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import in.tradesmartonline.sdk.ApiEnvironment;
import in.tradesmartonline.sdk.AsyncTradeSmart;
import in.tradesmartonline.sdk.ClientConfig;
import in.tradesmartonline.sdk.Secret;
import in.tradesmartonline.sdk.TradeSmart;
import in.tradesmartonline.sdk.errors.ConfigurationException;
import in.tradesmartonline.sdk.impl.auth.EnvResolver;
import in.tradesmartonline.sdk.impl.auth.Environments;
import in.tradesmartonline.sdk.impl.auth.Expiry;
import in.tradesmartonline.sdk.impl.auth.KeyFile;
import in.tradesmartonline.sdk.impl.auth.Platform;
import in.tradesmartonline.sdk.impl.auth.ResolvedCredentials;
import in.tradesmartonline.sdk.impl.auth.StoredLogin;
import in.tradesmartonline.sdk.impl.auth.TokenFile;
import in.tradesmartonline.sdk.impl.call.ClientCore;
import in.tradesmartonline.sdk.impl.call.ClientCores;
import in.tradesmartonline.sdk.impl.call.ClientFactories;
import in.tradesmartonline.sdk.impl.log.CapturedLog;
import in.tradesmartonline.sdk.impl.stream.StreamEngine;
import in.tradesmartonline.sdk.stream.AsyncTradeSmartStream;
import in.tradesmartonline.sdk.stream.StreamListener;
import in.tradesmartonline.sdk.stream.TestStreams;
import in.tradesmartonline.sdk.stream.TradeSmartStream;
import in.tradesmartonline.sdk.support.Harness;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** The environment switch (sdk-behaviour.md §6.8) beyond the shared vectors. */
class EnvironmentsTest {

  private static final OffsetDateTime ISSUED = OffsetDateTime.parse("2026-11-10T09:15:30+05:30");
  private static final String PRODUCTION_BASE =
      "https://v2api.tradesmartonline.in/NorenWClientAPIv2";

  @TempDir Path dir;

  private final Harness harness = new Harness();

  private static String sandboxHost() {
    return URI.create(ClientConfig.SANDBOX_BASE_URL).getHost();
  }

  private static ClientConfig sandbox() {
    return ClientConfig.builder().apiEnvironment(ApiEnvironment.SANDBOX).build();
  }

  private TradeSmart client(ClientConfig config) {
    return ClientFactories.sync(
        "X", TradeSmart.Options.builder().config(config).build(), harness.wiring());
  }

  private static TradeSmart tokened(TradeSmart client) {
    client.setAccessToken("token");
    return client;
  }

  private static AsyncTradeSmart tokened(AsyncTradeSmart client) {
    client.setAccessToken("token");
    return client;
  }

  private AsyncTradeSmart asyncClient(ClientConfig config) {
    return ClientFactories.async(
        "X", TradeSmart.Options.builder().config(config).build(), harness.wiring());
  }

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

  private ClientConfig withEnv(Map<String, String> env) {
    return ClientConfig.builder().environment(env::get).build();
  }

  private ClientCore fromEnv(ClientConfig config) {
    return ClientCore.fromEnv(config, false, harness.wiring());
  }

  private static void saveLogin(Path file, String clientId, ApiEnvironment environment)
      throws IOException {
    Files.createDirectories(file.getParent());
    TokenFile.write(
        file,
        new StoredLogin(clientId, Secret.of("saved-token"), ISSUED, Expiry.next(ISSUED)),
        environment);
  }

  // ------------------------------------------------------------------ resolution

  @Test
  void defaultNotSetResolvesProduction() {
    ClientConfig plain = ClientConfig.defaults();
    assertThat(plain.apiEnvironment()).isNull();
    ClientConfig resolved = Environments.resolve(plain, false);
    assertThat(resolved.apiEnvironment()).isEqualTo(ApiEnvironment.PRODUCTION);
    assertThat(resolved.baseUrl()).isEqualTo(plain.baseUrl());
    assertThat(resolved.wsUrl()).isEqualTo(plain.wsUrl());
  }

  @Test
  void sandboxReplacesTheDefaults() {
    ClientConfig resolved = Environments.resolve(sandbox(), false);
    assertThat(resolved.baseUrl()).isEqualTo(ClientConfig.SANDBOX_BASE_URL);
    assertThat(resolved.wsUrl()).isEqualTo(ClientConfig.SANDBOX_WS_URL);
    assertThat(resolved.authorizeUrl()).isEqualTo(ClientConfig.SANDBOX_AUTHORIZE_URL);
    assertThat(resolved.scriptMasterBaseUrl())
        .isEqualTo(ClientConfig.SANDBOX_SCRIPT_MASTER_BASE_URL);
    assertThat(resolved.apiEnvironment()).isEqualTo(ApiEnvironment.SANDBOX);
  }

  @Test
  void sandboxConstantsAreThePublishedAddresses() {
    String host = sandboxHost();
    assertThat(ClientConfig.SANDBOX_BASE_URL).isEqualTo("https://" + host + "/NorenWClientAPIV2");
    assertThat(ClientConfig.SANDBOX_WS_URL).isEqualTo("wss://" + host + "/NorenWSAPIExtra/");
    assertThat(ClientConfig.SANDBOX_AUTHORIZE_URL)
        .isEqualTo("https://" + host + "/OAuthlogin/authorize/oauth");
    assertThat(ClientConfig.SANDBOX_SCRIPT_MASTER_BASE_URL)
        .isEqualTo("https://v2api.tradesmartonline.in");
  }

  @Test
  void aPlainConfigKeepsTheProductionDefaults() {
    ClientConfig plain = ClientConfig.defaults();
    assertThat(plain.baseUrl()).isEqualTo(PRODUCTION_BASE);
    assertThat(plain.wsUrl()).isEqualTo("wss://v2api.tradesmartonline.in/NorenWSAPI/");
    assertThat(plain.authorizeUrl())
        .isEqualTo("https://v2api.tradesmartonline.in/OAuthlogin/authorize/oauth");
  }

  @Test
  void sandboxKeepsAHandSetProxy() {
    ClientConfig config =
        ClientConfig.builder()
            .apiEnvironment(ApiEnvironment.SANDBOX)
            .baseUrl("https://proxy.example/api")
            .build();
    ClientConfig resolved = Environments.resolve(config, false);
    assertThat(resolved.baseUrl()).isEqualTo("https://proxy.example/api");
    assertThat(resolved.wsUrl()).isEqualTo(ClientConfig.SANDBOX_WS_URL);
  }

  @Test
  void aTrailingSlashOnTheProductionBaseUrlCountsAsLeftAtDefault() {
    ClientConfig config =
        ClientConfig.builder()
            .apiEnvironment(ApiEnvironment.SANDBOX)
            .baseUrl(PRODUCTION_BASE + "/")
            .build();
    assertThat(Environments.resolve(config, false).baseUrl())
        .isEqualTo(ClientConfig.SANDBOX_BASE_URL);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "https://V2API.tradesmartonline.in/NorenWClientAPIv2",
        "https://v2api.tradesmartonline.in/NorenWClientAPIv2/x",
        "https://v2api.tradesmartonline.in./NorenWClientAPIv2",
        "https://v2api.tradesmartonline.in:443/NorenWClientAPIv2",
        "https://user@v2api.tradesmartonline.in/NorenWClientAPIv2"
      })
  void sandboxRefusesTheProductionHost(String url) {
    ClientConfig config =
        ClientConfig.builder().apiEnvironment(ApiEnvironment.SANDBOX).baseUrl(url).build();
    assertThatThrownBy(() -> Environments.resolve(config, false))
        .isExactlyInstanceOf(ConfigurationException.class)
        .hasMessage("environment 'sandbox' cannot use the production host in base_url");
  }

  @Test
  void sandboxRefusesTheProductionHostInTheWebSocketAndAuthorizeAddresses() {
    ClientConfig ws =
        ClientConfig.builder()
            .apiEnvironment(ApiEnvironment.SANDBOX)
            .wsUrl("wss://V2API.tradesmartonline.in/NorenWSAPI/")
            .build();
    assertThatThrownBy(() -> Environments.resolve(ws, false))
        .hasMessage("environment 'sandbox' cannot use the production host in ws_url");
    ClientConfig authorize =
        ClientConfig.builder()
            .apiEnvironment(ApiEnvironment.SANDBOX)
            .authorizeUrl("https://v2api.tradesmartonline.in/OAuthlogin/authorize/oauth?x=1")
            .build();
    assertThatThrownBy(() -> Environments.resolve(authorize, false))
        .hasMessage("environment 'sandbox' cannot use the production host in authorize_url");
  }

  @ParameterizedTest
  @ValueSource(strings = {"。", "．", "｡"})
  void sandboxRefusesALookAlikeFullStopInTheHost(String dot) {
    String host = "v2api" + dot + "tradesmartonline" + dot + "in";
    for (String field : new String[] {"base_url", "ws_url", "authorize_url"}) {
      ClientConfig.Builder builder = ClientConfig.builder().apiEnvironment(ApiEnvironment.SANDBOX);
      switch (field) {
        case "base_url" -> builder.baseUrl("https://" + host + "/NorenWClientAPIv2");
        case "ws_url" -> builder.wsUrl("wss://" + host + "/NorenWSAPI/");
        default -> builder.authorizeUrl("https://" + host + "/OAuthlogin/authorize/oauth");
      }
      ClientConfig config = builder.build();
      assertThatThrownBy(() -> Environments.resolve(config, false))
          .as(field)
          .isExactlyInstanceOf(ConfigurationException.class)
          .hasMessage("environment 'sandbox' cannot use a non-ASCII host in " + field);
      assertThatThrownBy(() -> client(config)).as(field).isInstanceOf(ConfigurationException.class);
      assertThatThrownBy(() -> new TradeSmartStream("X", "token", config, new StreamListener() {}))
          .as(field)
          .isInstanceOf(ConfigurationException.class);
    }
  }

  @Test
  void sandboxRefusesANonAsciiProxyHost() {
    ClientConfig config =
        ClientConfig.builder()
            .apiEnvironment(ApiEnvironment.SANDBOX)
            .baseUrl("https://próxy.example/api")
            .build();
    assertThatThrownBy(() -> Environments.resolve(config, false))
        .hasMessage("environment 'sandbox' cannot use a non-ASCII host in base_url");
  }

  @Test
  void aNonAsciiHostThatUriRefusesIsStillRefused() {
    ClientConfig config =
        ClientConfig.builder()
            .apiEnvironment(ApiEnvironment.SANDBOX)
            .baseUrl("https://proxy.example／api")
            .build();
    assertThatThrownBy(() -> Environments.resolve(config, false))
        .hasMessage("environment 'sandbox' cannot use a non-ASCII host in base_url");
  }

  @Test
  void anAsciiUrlThatUriRefusesIsNotJudged() {
    ClientConfig config =
        ClientConfig.builder()
            .apiEnvironment(ApiEnvironment.SANDBOX)
            .baseUrl("https://[::1/api")
            .build();
    assertThat(Environments.resolve(config, false).baseUrl()).isEqualTo("https://[::1/api");
  }

  @Test
  void theNonAsciiCheckComesBeforeTheProductionHostCheck() {
    ClientConfig config =
        ClientConfig.builder()
            .apiEnvironment(ApiEnvironment.SANDBOX)
            .baseUrl("https://v2api.tradesmartonline.in/NorenWClientAPIv2/x")
            .wsUrl("wss://próxy.example/ws")
            .build();
    assertThatThrownBy(() -> Environments.resolve(config, false))
        .hasMessage("environment 'sandbox' cannot use a non-ASCII host in ws_url");
  }

  private static ClientConfig sandboxWith(String field, String url) {
    ClientConfig.Builder builder = ClientConfig.builder().apiEnvironment(ApiEnvironment.SANDBOX);
    switch (field) {
      case "base_url" -> builder.baseUrl(url);
      case "ws_url" -> builder.wsUrl(url);
      default -> builder.authorizeUrl(url);
    }
    return builder.build();
  }

  @Test
  void sandboxRefusesAKelvinSignHost() {
    for (String field : new String[] {"base_url", "ws_url", "authorize_url"}) {
      String scheme = field.equals("ws_url") ? "wss" : "https";
      ClientConfig config = sandboxWith(field, scheme + "://proKy.example/x");
      assertThatThrownBy(() -> Environments.resolve(config, false))
          .as(field)
          .hasMessage("environment 'sandbox' cannot use a non-ASCII host in " + field);
    }
  }

  @Test
  void sandboxRefusesAnEncodedHost() {
    String[] forms = {
      "://v2api%2Etradesmartonline.in/x",
      "://v2api.tradesmartonline.in\\@x.example/x",
      "://proxy%2Dsandbox.example/x",
      "://user%40@proxy.example/x",
      "://proxy.example\\x/y",
    };
    for (String field : new String[] {"base_url", "ws_url", "authorize_url"}) {
      String scheme = field.equals("ws_url") ? "wss" : "https";
      for (String form : forms) {
        ClientConfig config = sandboxWith(field, scheme + form);
        assertThatThrownBy(() -> Environments.resolve(config, false))
            .as(field + " " + form)
            .isExactlyInstanceOf(ConfigurationException.class)
            .hasMessage("environment 'sandbox' cannot use an encoded host in " + field);
        assertThatThrownBy(
                () -> new TradeSmartStream("X", "token", config, new StreamListener() {}))
            .as(field + " " + form)
            .hasMessage("environment 'sandbox' cannot use an encoded host in " + field);
      }
    }
  }

  @Test
  void theEncodedHostCheckComesBetweenTheNonAsciiAndProductionHostChecks() {
    ClientConfig afterProduction =
        ClientConfig.builder()
            .apiEnvironment(ApiEnvironment.SANDBOX)
            .baseUrl("https://v2api.tradesmartonline.in/NorenWClientAPIv2")
            .authorizeUrl("https://proxy%2Eexample/login")
            .build();
    assertThatThrownBy(() -> Environments.resolve(afterProduction, false))
        .hasMessage("environment 'sandbox' cannot use an encoded host in authorize_url");
    ClientConfig beforeNonAscii =
        ClientConfig.builder()
            .apiEnvironment(ApiEnvironment.SANDBOX)
            .baseUrl("https://proxy%2Eexample/api")
            .authorizeUrl("https://próxy.example/login")
            .build();
    assertThatThrownBy(() -> Environments.resolve(beforeNonAscii, false))
        .hasMessage("environment 'sandbox' cannot use a non-ASCII host in authorize_url");
  }

  @Test
  void aPercentOrBackslashOutsideTheAuthorityIsNotJudged() {
    ClientConfig config = sandboxWith("base_url", "https://proxy.example/a%2Fb\\c?q=%41#%42");
    assertThat(Environments.resolve(config, false).baseUrl())
        .isEqualTo("https://proxy.example/a%2Fb\\c?q=%41#%42");
    ClientConfig production =
        ClientConfig.builder()
            .apiEnvironment(ApiEnvironment.PRODUCTION)
            .baseUrl("https://proxy%2Eexample/api")
            .build();
    assertThat(Environments.resolve(production, false).baseUrl())
        .isEqualTo("https://proxy%2Eexample/api");
  }

  @Test
  void aNonAsciiHostStaysAllowedInProduction() {
    ClientConfig config =
        ClientConfig.builder()
            .apiEnvironment(ApiEnvironment.PRODUCTION)
            .baseUrl("https://próxy.example/api")
            .build();
    assertThat(Environments.resolve(config, false).baseUrl())
        .isEqualTo("https://próxy.example/api");
  }

  @Test
  void nonAsciiOutsideTheHostIsNotJudged() {
    ClientConfig config =
        ClientConfig.builder()
            .apiEnvironment(ApiEnvironment.SANDBOX)
            .baseUrl("https://proxy.example/apió")
            .build();
    assertThat(Environments.resolve(config, false).baseUrl())
        .isEqualTo("https://proxy.example/apió");
  }

  @Test
  void theProductionHostCheckIsOnTheHostOnly() {
    ClientConfig config =
        ClientConfig.builder()
            .apiEnvironment(ApiEnvironment.SANDBOX)
            .baseUrl("https://proxy.example/v2api.tradesmartonline.in")
            .build();
    assertThat(Environments.resolve(config, false).baseUrl())
        .isEqualTo("https://proxy.example/v2api.tradesmartonline.in");
  }

  @Test
  void theScriptMasterProductionHostIsAllowedInSandbox() {
    ClientConfig resolved = Environments.resolve(sandbox(), false);
    assertThat(resolved.scriptMasterBaseUrl()).contains("v2api.tradesmartonline.in");
  }

  @Test
  void sandboxAddressesByHandStayProduction() {
    ClientConfig config =
        ClientConfig.builder()
            .baseUrl(ClientConfig.SANDBOX_BASE_URL)
            .wsUrl(ClientConfig.SANDBOX_WS_URL)
            .build();
    ClientConfig resolved = Environments.resolve(config, false);
    assertThat(resolved.apiEnvironment()).isEqualTo(ApiEnvironment.PRODUCTION);
    assertThat(resolved.baseUrl()).isEqualTo(ClientConfig.SANDBOX_BASE_URL);
  }

  @ParameterizedTest
  @ValueSource(strings = {"uat", "Sandbox", " sandbox", "prod", "", "SANDBOX"})
  void aBadConfigValueIsRefused(String value) {
    Map<String, @Nullable Object> settings = new LinkedHashMap<>();
    settings.put("environment", value);
    assertThatThrownBy(() -> ClientConfig.fromMap(settings))
        .isExactlyInstanceOf(ConfigurationException.class)
        .hasMessage("environment must be 'production' or 'sandbox'");
  }

  @Test
  void aNonStringConfigValueIsRefusedAndTheExactWordsAreAccepted() {
    for (Object bad : new Object[] {Boolean.TRUE, 1}) {
      Map<String, @Nullable Object> settings = new LinkedHashMap<>();
      settings.put("environment", bad);
      assertThatThrownBy(() -> ClientConfig.fromMap(settings))
          .hasMessage("environment must be 'production' or 'sandbox'");
    }
    Map<String, @Nullable Object> sandbox = Map.of("environment", "sandbox");
    assertThat(ClientConfig.fromMap(sandbox).apiEnvironment()).isEqualTo(ApiEnvironment.SANDBOX);
    Map<String, @Nullable Object> unset = new LinkedHashMap<>();
    unset.put("environment", null);
    assertThat(ClientConfig.fromMap(unset).apiEnvironment()).isNull();
  }

  @Test
  void theConfigKeepsItsEnvironmentThroughToBuilderEqualsAndToString() {
    ClientConfig config = sandbox();
    assertThat(config.toBuilder().build()).isEqualTo(config).hasSameHashCodeAs(config);
    assertThat(config.toBuilder().build().apiEnvironment()).isEqualTo(ApiEnvironment.SANDBOX);
    assertThat(config).isNotEqualTo(ClientConfig.defaults());
    assertThat(config.toString()).contains("environment");
    assertThat(config.toBuilder().apiEnvironment(null).build().apiEnvironment()).isNull();
  }

  // ------------------------------------------------------------------ the variable

  @Test
  void theConstructorIgnoresTheVariable() {
    Map<String, String> env = env(Environments.VARIABLE, "sandbox");
    try (TradeSmart client = client(withEnv(env))) {
      assertThat(client.apiEnvironment()).isEqualTo(ApiEnvironment.PRODUCTION);
    }
    Map<String, String> bad = env(Environments.VARIABLE, "uat");
    try (TradeSmart client = client(withEnv(bad))) {
      assertThat(client.apiEnvironment()).isEqualTo(ApiEnvironment.PRODUCTION);
    }
  }

  @Test
  void fromEnvVariableSelectsSandbox() {
    Map<String, String> env =
        env(
            Environments.VARIABLE,
            " Sandbox ",
            "TRADESMART_SANDBOX_CLIENT_ID",
            "SANDID1",
            "TRADESMART_SANDBOX_ACCESS_TOKEN",
            "sandbox-token-1");
    ClientCore core = fromEnv(withEnv(env));
    assertThat(core.config().apiEnvironment()).isEqualTo(ApiEnvironment.SANDBOX);
    assertThat(core.config().baseUrl()).isEqualTo(ClientConfig.SANDBOX_BASE_URL);
    assertThat(core.clientId()).isEqualTo("SANDID1");
    assertThat(core.bearer()).isEqualTo("sandbox-token-1");
  }

  @ParameterizedTest
  @ValueSource(strings = {"uat", "sandbox1", "prod", "ſandbox", "productıon"})
  void aBadVariableIsRefused(String value) {
    Map<String, String> env = env(Environments.VARIABLE, value);
    assertThatThrownBy(() -> fromEnv(withEnv(env)))
        .isExactlyInstanceOf(ConfigurationException.class)
        .hasMessage("TRADESMART_ENVIRONMENT must be 'production' or 'sandbox'");
  }

  @Test
  void aZeroWidthSpaceAfterTheWordIsRefused() {
    Map<String, String> env = env(Environments.VARIABLE, "SANDBOX​");
    assertThatThrownBy(() -> fromEnv(withEnv(env)))
        .hasMessage("TRADESMART_ENVIRONMENT must be 'production' or 'sandbox'");
  }

  @Test
  void aBadVariableIsRefusedEvenWhenTheConfigSetsTheEnvironment() {
    Map<String, String> env = env(Environments.VARIABLE, "uat");
    ClientConfig config =
        ClientConfig.builder().environment(env::get).apiEnvironment(ApiEnvironment.SANDBOX).build();
    assertThatThrownBy(() -> fromEnv(config))
        .hasMessage("TRADESMART_ENVIRONMENT must be 'production' or 'sandbox'");
  }

  @Test
  void aBlankVariableIsUnset() {
    Map<String, String> env =
        env(
            Environments.VARIABLE,
            "  ",
            "TRADESMART_CLIENT_ID",
            "PRODID1",
            "TRADESMART_ACCESS_TOKEN",
            "production-token-1");
    assertThat(fromEnv(withEnv(env)).config().apiEnvironment())
        .isEqualTo(ApiEnvironment.PRODUCTION);
  }

  @Test
  void theVariableConflictsWithTheConfig() {
    Map<String, String> env = env(Environments.VARIABLE, " Sandbox ");
    ClientConfig config =
        ClientConfig.builder()
            .environment(env::get)
            .apiEnvironment(ApiEnvironment.PRODUCTION)
            .build();
    assertThatThrownBy(() -> fromEnv(config))
        .isExactlyInstanceOf(ConfigurationException.class)
        .hasMessage(
            "TRADESMART_ENVIRONMENT=sandbox conflicts with the config's environment"
                + " 'production'; remove one");
  }

  @Test
  void theVariableMatchingTheConfigIsFine() {
    Map<String, String> env =
        env(
            Environments.VARIABLE,
            "SANDBOX",
            "TRADESMART_SANDBOX_CLIENT_ID",
            "SANDID1",
            "TRADESMART_SANDBOX_ACCESS_TOKEN",
            "sandbox-token-1");
    ClientConfig config =
        ClientConfig.builder().environment(env::get).apiEnvironment(ApiEnvironment.SANDBOX).build();
    assertThat(fromEnv(config).config().apiEnvironment()).isEqualTo(ApiEnvironment.SANDBOX);
  }

  @Test
  void aReusedProductionConfigConflictsWithTheSandboxVariable() {
    Map<String, String> env =
        env("TRADESMART_CLIENT_ID", "PRODID1", "TRADESMART_ACCESS_TOKEN", "production-token-1");
    ClientCore first = fromEnv(withEnv(env));
    ClientConfig resolved = first.config();
    Map<String, String> other = new HashMap<>(env);
    other.put(Environments.VARIABLE, "sandbox");
    ClientConfig reused = resolved.toBuilder().environment(other::get).build();
    assertThatThrownBy(() -> fromEnv(reused))
        .hasMessageContaining("conflicts with the config's environment 'production'");
  }

  // ------------------------------------------------------------------ variables and files

  private static final Map<String, String> BOTH =
      Map.of(
          "TRADESMART_CLIENT_ID", "PRODID1",
          "TRADESMART_ACCESS_TOKEN", "production-token-1",
          "TRADESMART_APP_KEY", "production-app-key-1",
          "TRADESMART_SECRET_KEY", "production-secret-1");

  @Test
  void sandboxIgnoresProductionVariables() throws IOException {
    // A production saved login in the production token file: never read in sandbox.
    Path productionFile = dir.resolve("prod").resolve("token.json");
    saveLogin(productionFile, "PRODID1", ApiEnvironment.PRODUCTION);
    harness.wallClock = Clock.fixed(ISSUED.toInstant().plusSeconds(60), ZoneOffset.UTC);
    Map<String, String> env = env();
    env.putAll(BOTH);
    env.put("TRADESMART_TOKEN_FILE", productionFile.toString());
    env.put("TRADESMART_SANDBOX_CLIENT_ID", "SANDID1");
    env.put("TRADESMART_SANDBOX_ACCESS_TOKEN", "sandbox-token-1");
    env.put("TRADESMART_SANDBOX_APP_KEY", "sandbox-app-key-1");
    env.put("TRADESMART_SANDBOX_SECRET_KEY", "sandbox-secret-1");
    env.put(Environments.VARIABLE, "sandbox");

    ClientCore core = fromEnv(withEnv(env));
    assertThat(core.clientId()).isEqualTo("SANDID1");
    assertThat(core.bearer()).isEqualTo("sandbox-token-1");
    assertThat(core.config().baseUrl()).isEqualTo(ClientConfig.SANDBOX_BASE_URL);
    ResolvedCredentials keys =
        EnvResolver.resolve(
            env::get,
            Platform.current(),
            dir,
            harness.wallClock,
            EnvResolver.Kind.CLIENT,
            ApiEnvironment.SANDBOX,
            true);
    assertThat(keys.appKey().reveal()).isEqualTo("sandbox-app-key-1");
    assertThat(keys.secretKey().reveal()).isEqualTo("sandbox-secret-1");

    env.remove("TRADESMART_SANDBOX_CLIENT_ID");
    env.remove("TRADESMART_SANDBOX_ACCESS_TOKEN");
    env.remove("TRADESMART_SANDBOX_APP_KEY");
    env.remove("TRADESMART_SANDBOX_SECRET_KEY");
    assertThatThrownBy(() -> fromEnv(withEnv(env)))
        .isExactlyInstanceOf(ConfigurationException.class)
        .satisfies(
            e -> {
              String message = e.getMessage();
              assertThat(message)
                  .contains("TRADESMART_SANDBOX_CLIENT_ID")
                  .contains(Environments.loginCommand(ApiEnvironment.SANDBOX))
                  .doesNotContain("PRODID1", "production-token-1", "production-app-key-1")
                  .doesNotContain("production-secret-1")
                  .doesNotContain("TRADESMART_CLIENT_ID")
                  .doesNotContain("TRADESMART_APP_KEY")
                  .doesNotContain("TRADESMART_ACCESS_TOKEN")
                  .doesNotContain("TRADESMART_SECRET_KEY")
                  .doesNotContain("TRADESMART_TOKEN_FILE");
              assertThat(message.replace("sandbox-token.json", "")).doesNotContain("token.json");
            });
  }

  @Test
  void productionIgnoresTheSandboxVariables() {
    Map<String, String> env =
        env(
            "TRADESMART_SANDBOX_CLIENT_ID",
            "SANDID1",
            "TRADESMART_SANDBOX_ACCESS_TOKEN",
            "sandbox-token-1");
    assertThatThrownBy(() -> fromEnv(withEnv(env)))
        .isExactlyInstanceOf(ConfigurationException.class)
        .satisfies(
            e ->
                assertThat(e.getMessage())
                    .doesNotContain("SANDID1", "sandbox-token-1")
                    .doesNotContain("TRADESMART_SANDBOX"));
  }

  @Test
  void sandboxUsesItsOwnSavedLoginAndNotTheProductionOne() throws IOException {
    Path sandboxFile = dir.resolve("tradesmart").resolve("sandbox-token.json");
    saveLogin(sandboxFile, "SANDID1", ApiEnvironment.SANDBOX);
    saveLogin(
        dir.resolve("tradesmart").resolve("token.json"), "PRODID1", ApiEnvironment.PRODUCTION);
    harness.wallClock = Clock.fixed(ISSUED.toInstant().plusSeconds(60), ZoneOffset.UTC);
    Map<String, String> env = env(Environments.VARIABLE, "sandbox");
    ClientCore core = fromEnv(withEnv(env));
    assertThat(core.clientId()).isEqualTo("SANDID1");
    assertThat(core.bearer()).isEqualTo("saved-token");
    assertThat(sandboxFile.getFileName().toString()).isEqualTo("sandbox-token.json");
  }

  @Test
  void aSandboxAccessTokenNeedsTheSandboxClientId() {
    Map<String, String> env =
        env(
            Environments.VARIABLE,
            "sandbox",
            "TRADESMART_SANDBOX_ACCESS_TOKEN",
            "sandbox-token-1",
            "TRADESMART_CLIENT_ID",
            "PRODID1");
    assertThatThrownBy(() -> fromEnv(withEnv(env)))
        .hasMessageContaining("TRADESMART_SANDBOX_ACCESS_TOKEN is set but")
        .hasMessageContaining("TRADESMART_SANDBOX_CLIENT_ID is not");
  }

  @Test
  void copiedProductionFileRefusedInSandbox() throws IOException {
    Path file = dir.resolve("copied.json");
    saveLogin(file, "PRODID1", ApiEnvironment.PRODUCTION);
    Map<String, String> env =
        env(Environments.VARIABLE, "sandbox", "TRADESMART_SANDBOX_TOKEN_FILE", file.toString());
    assertThatThrownBy(() -> fromEnv(withEnv(env)))
        .isExactlyInstanceOf(ConfigurationException.class)
        .hasMessageContaining(
            "the saved login at "
                + file
                + " is for production; log in with: "
                + Environments.loginCommand(ApiEnvironment.SANDBOX));
  }

  @Test
  void aSandboxFileIsRefusedInProduction() throws IOException {
    Path file = dir.resolve("sb.json");
    saveLogin(file, "SANDID1", ApiEnvironment.SANDBOX);
    Map<String, String> env = env("TRADESMART_TOKEN_FILE", file.toString());
    assertThatThrownBy(() -> fromEnv(withEnv(env)))
        .hasMessageContaining(
            "the saved login at "
                + file
                + " is for the sandbox; log in with: "
                + Environments.loginCommand(ApiEnvironment.PRODUCTION));
  }

  @Test
  void aSandboxAppKeyWithoutATokenBuildsAClient() {
    Map<String, String> env =
        env(
            Environments.VARIABLE,
            "sandbox",
            "TRADESMART_SANDBOX_CLIENT_ID",
            "SANDID1",
            "TRADESMART_SANDBOX_APP_KEY",
            "sandbox-app-key-1");
    ClientCore core = fromEnv(withEnv(env));
    assertThatThrownBy(core::bearer)
        .hasMessageContaining(Environments.loginCommand(ApiEnvironment.SANDBOX))
        .hasMessageNotContaining("TRADESMART_ACCESS_TOKEN");
  }

  @Test
  void theDefaultSandboxFileLivesBesideTheProductionOne() {
    Path production =
        TokenFile.resolvePath(env()::get, in.tradesmartonline.sdk.impl.auth.Platform.POSIX, dir);
    Path sandbox =
        TokenFile.resolvePath(
            env()::get,
            in.tradesmartonline.sdk.impl.auth.Platform.POSIX,
            dir,
            ApiEnvironment.SANDBOX);
    assertThat(production.getFileName().toString()).isEqualTo("token.json");
    assertThat(sandbox.getFileName().toString()).isEqualTo("sandbox-token.json");
    assertThat(sandbox.getParent()).isEqualTo(production.getParent());
    assertThat(KeyFile.pathFor(sandbox, ApiEnvironment.SANDBOX).getFileName().toString())
        .isEqualTo("sandbox-credentials.json");
    assertThat(KeyFile.pathFor(production, ApiEnvironment.PRODUCTION).getFileName().toString())
        .isEqualTo("credentials.json");
  }

  @Test
  void variablesPerEnvironment() {
    Environments.Variables production = Environments.variables(ApiEnvironment.PRODUCTION);
    assertThat(production.clientId()).isEqualTo("TRADESMART_CLIENT_ID");
    assertThat(production.accessToken()).isEqualTo("TRADESMART_ACCESS_TOKEN");
    assertThat(production.appKey()).isEqualTo("TRADESMART_APP_KEY");
    assertThat(production.secretKey()).isEqualTo("TRADESMART_SECRET_KEY");
    assertThat(production.tokenFile()).isEqualTo("TRADESMART_TOKEN_FILE");
    Environments.Variables sandbox = Environments.variables(ApiEnvironment.SANDBOX);
    assertThat(sandbox.clientId()).isEqualTo("TRADESMART_SANDBOX_CLIENT_ID");
    assertThat(sandbox.accessToken()).isEqualTo("TRADESMART_SANDBOX_ACCESS_TOKEN");
    assertThat(sandbox.appKey()).isEqualTo("TRADESMART_SANDBOX_APP_KEY");
    assertThat(sandbox.secretKey()).isEqualTo("TRADESMART_SANDBOX_SECRET_KEY");
    assertThat(sandbox.tokenFile()).isEqualTo("TRADESMART_SANDBOX_TOKEN_FILE");
  }

  @Test
  void loginCommandsAndDescriptions() {
    String production = Environments.loginCommand(ApiEnvironment.PRODUCTION);
    assertThat(production).startsWith("java -jar tradesmart-").endsWith(".jar login");
    assertThat(Environments.loginCommand(ApiEnvironment.SANDBOX))
        .isEqualTo(production + " --sandbox");
    assertThat(Environments.describe(ApiEnvironment.SANDBOX)).isEqualTo("the sandbox");
    assertThat(Environments.describe(ApiEnvironment.PRODUCTION)).isEqualTo("production");
  }

  @Test
  void refusalTexts() {
    Path path = Path.of("a", "token.json");
    String logout = Environments.logoutCommand(ApiEnvironment.PRODUCTION);
    assertThat(logout).startsWith("java -jar tradesmart-").endsWith(".jar logout");
    assertThat(Environments.logoutCommand(ApiEnvironment.SANDBOX)).isEqualTo(logout + " --sandbox");
    assertThat(Environments.saveRefusal(path, ApiEnvironment.SANDBOX, "'a/token.json'", false))
        .isEqualTo(
            path
                + " holds a sandbox login; use another --token-file, or remove it with: "
                + logout
                + " --sandbox --token-file 'a/token.json'");
    assertThat(Environments.logoutRefusal(path, ApiEnvironment.PRODUCTION, "'a b'", true))
        .isEqualTo(
            path
                + " holds a production login; not removed; remove it with: "
                + logout
                + " --token-file 'a b' (unset TRADESMART_ENVIRONMENT first)");
  }

  // ------------------------------------------------------------------ resolve is idempotent

  @Test
  void resolveIsIdempotent() {
    ClientConfig once = Environments.resolve(sandbox(), false);
    assertThat(Environments.resolve(once, false)).isSameAs(once);
    ClientConfig production = Environments.resolve(ClientConfig.defaults(), false);
    assertThat(Environments.resolve(production, false)).isSameAs(production);
  }

  @Test
  void resolvedConfigReusedStaysSandbox() {
    ClientConfig resolved;
    try (TradeSmart first = client(sandbox())) {
      resolved = first.config();
    }
    ClientConfig reused = resolved.toBuilder().readTimeout(20).build();
    try (TradeSmart second = client(reused)) {
      assertThat(second.apiEnvironment()).isEqualTo(ApiEnvironment.SANDBOX);
      assertThat(second.config().baseUrl()).isEqualTo(ClientConfig.SANDBOX_BASE_URL);
    }
    try (AsyncTradeSmart async = asyncClient(reused)) {
      assertThat(async.apiEnvironment()).isEqualTo(ApiEnvironment.SANDBOX);
      assertThat(async.config().baseUrl()).isEqualTo(ClientConfig.SANDBOX_BASE_URL);
    }
  }

  @Test
  void aSandboxClientsConfigReusedByAnAsyncClientStaysSandbox() {
    try (AsyncTradeSmart first = asyncClient(sandbox())) {
      ClientConfig reused = first.config().toBuilder().build();
      try (TradeSmart second = client(reused)) {
        assertThat(second.apiEnvironment()).isEqualTo(ApiEnvironment.SANDBOX);
      }
    }
  }

  // ------------------------------------------------------------------ streams

  private static final StreamListener LISTENER = new StreamListener() {};

  private TradeSmartStream stream(ClientConfig config, CapturedLog root) {
    StreamEngine.Seams seams =
        new StreamEngine.Seams(harness.root.log(), () -> 1.0, Clock.systemUTC())
            .withRootLog(root.log());
    return TestStreams.sync("X", "token", config, LISTENER, seams);
  }

  @Test
  void streamsKnowTheirEnvironmentAndAddress() {
    try (TradeSmartStream production =
        new TradeSmartStream("X", "token", ClientConfig.defaults(), LISTENER)) {
      assertThat(production.apiEnvironment()).isEqualTo(ApiEnvironment.PRODUCTION);
      assertThat(production.toString()).contains("environment=production");
    }
    try (TradeSmartStream stream = new TradeSmartStream("X", "token", sandbox(), LISTENER)) {
      assertThat(stream.apiEnvironment()).isEqualTo(ApiEnvironment.SANDBOX);
      assertThat(TestStreams.config(stream).wsUrl()).isEqualTo(ClientConfig.SANDBOX_WS_URL);
      assertThat(stream.toString())
          .isEqualTo("TradeSmartStream(client_id=X, environment=sandbox, state=DISCONNECTED)");
    }
    AsyncTradeSmartStream async =
        new AsyncTradeSmartStream(
            "X", "token", AsyncTradeSmartStream.Options.builder().config(sandbox()).build());
    try {
      assertThat(async.apiEnvironment()).isEqualTo(ApiEnvironment.SANDBOX);
      assertThat(async.toString()).contains("environment=sandbox");
    } finally {
      async.close().join();
    }
  }

  @Test
  void streamFromSandboxClientUsesSandboxWs() {
    TradeSmart.Options options =
        TradeSmart.Options.builder().config(sandbox()).accessToken("sandbox-token-1").build();
    try (TradeSmart client = ClientFactories.sync("SANDID1", options, harness.wiring());
        TradeSmartStream stream = TradeSmartStream.fromClient(client, LISTENER)) {
      assertThat(stream.apiEnvironment()).isEqualTo(ApiEnvironment.SANDBOX);
      assertThat(TestStreams.config(stream).wsUrl()).isEqualTo(ClientConfig.SANDBOX_WS_URL);
      StreamEngine.Credentials sent = TestStreams.credentials(stream);
      assertThat(sent.clientId()).isEqualTo("SANDID1");
      assertThat(sent.token().reveal()).isEqualTo("sandbox-token-1");
      assertThat(stream.toString())
          .isEqualTo(
              "TradeSmartStream(client_id=SANDID1, environment=sandbox, state=DISCONNECTED)");
    }
    try (AsyncTradeSmart client = ClientFactories.async("SANDID1", options, harness.wiring())) {
      TradeSmartStream stream = TradeSmartStream.fromClient(client, LISTENER);
      try {
        assertThat(stream.apiEnvironment()).isEqualTo(ApiEnvironment.SANDBOX);
        assertThat(TestStreams.config(stream).wsUrl()).isEqualTo(ClientConfig.SANDBOX_WS_URL);
        assertThat(TestStreams.credentials(stream).token().reveal()).isEqualTo("sandbox-token-1");
      } finally {
        stream.close();
      }
      AsyncTradeSmartStream async =
          AsyncTradeSmartStream.fromClient(client, AsyncTradeSmartStream.Options.builder().build());
      try {
        assertThat(async.apiEnvironment()).isEqualTo(ApiEnvironment.SANDBOX);
        assertThat(TestStreams.config(async).wsUrl()).isEqualTo(ClientConfig.SANDBOX_WS_URL);
        StreamEngine.Credentials sent = TestStreams.credentials(async);
        assertThat(sent.clientId()).isEqualTo("SANDID1");
        assertThat(sent.token().reveal()).isEqualTo("sandbox-token-1");
        assertThat(async.toString())
            .isEqualTo(
                "AsyncTradeSmartStream(client_id=SANDID1, environment=sandbox,"
                    + " state=DISCONNECTED)");
      } finally {
        async.close().join();
      }
    }
  }

  @Test
  void anAsyncStreamFromAClientResolvesAPassedConfigInTheClientsEnvironment() {
    try (TradeSmart client = tokened(client(sandbox()))) {
      AsyncTradeSmartStream stream =
          AsyncTradeSmartStream.fromClient(
              client,
              AsyncTradeSmartStream.Options.builder()
                  .config(ClientConfig.builder().readTimeout(20).build())
                  .build());
      try {
        assertThat(stream.apiEnvironment()).isEqualTo(ApiEnvironment.SANDBOX);
        assertThat(TestStreams.config(stream).wsUrl()).isEqualTo(ClientConfig.SANDBOX_WS_URL);
      } finally {
        stream.close().join();
      }
    }
  }

  @Test
  void anAsyncStreamFromAClientRefusesAnotherEnvironment() {
    try (TradeSmart client = tokened(client(sandbox()))) {
      AsyncTradeSmartStream.Options other =
          AsyncTradeSmartStream.Options.builder()
              .config(ClientConfig.builder().apiEnvironment(ApiEnvironment.PRODUCTION).build())
              .build();
      assertThatThrownBy(() -> AsyncTradeSmartStream.fromClient(client, other))
          .isExactlyInstanceOf(ConfigurationException.class)
          .hasMessage(
              "the config's environment 'production' differs from the client's 'sandbox'; leave"
                  + " apiEnvironment unset in the stream's config (or pass no config) and the"
                  + " stream takes the client's");
    }
  }

  @Test
  void streamConstructorAndFromEnvInSandbox() {
    Map<String, String> env =
        env(
            Environments.VARIABLE,
            "sandbox",
            "TRADESMART_SANDBOX_CLIENT_ID",
            "SANDID1",
            "TRADESMART_SANDBOX_ACCESS_TOKEN",
            "sandbox-token-1",
            "TRADESMART_CLIENT_ID",
            "PRODID1",
            "TRADESMART_ACCESS_TOKEN",
            "production-token-1");
    try (TradeSmartStream stream = TradeSmartStream.fromEnv(withEnv(env), LISTENER)) {
      assertThat(stream.apiEnvironment()).isEqualTo(ApiEnvironment.SANDBOX);
      assertThat(stream.toString()).contains("client_id=SANDID1");
    }
    AsyncTradeSmartStream async =
        AsyncTradeSmartStream.fromEnv(
            AsyncTradeSmartStream.Options.builder().config(withEnv(env)).build());
    try {
      assertThat(async.apiEnvironment()).isEqualTo(ApiEnvironment.SANDBOX);
    } finally {
      async.close().join();
    }
  }

  @Test
  void aStreamRefusesTheProductionHostInSandbox() {
    ClientConfig config =
        ClientConfig.builder()
            .apiEnvironment(ApiEnvironment.SANDBOX)
            .wsUrl("wss://v2api.tradesmartonline.in/NorenWSAPI/x")
            .build();
    assertThatThrownBy(() -> new TradeSmartStream("X", "token", config, LISTENER))
        .hasMessage("environment 'sandbox' cannot use the production host in ws_url");
  }

  // ------------------------------------------------------------------ the INFO line

  private static String infoLine(String host) {
    return "sandbox environment: REST host " + host;
  }

  @Test
  void theInfoLineIsLoggedOncePerSandboxClientAndStream() {
    client(sandbox()).close();
    assertThat(harness.root.messages("INFO")).containsExactly(infoLine(sandboxHost()));
    asyncClient(sandbox()).close();
    assertThat(harness.root.messages("INFO"))
        .containsExactly(infoLine(sandboxHost()), infoLine(sandboxHost()));
    CapturedLog root = CapturedLog.create("tradesmart");
    stream(sandbox(), root).close();
    assertThat(root.messages("INFO")).containsExactly(infoLine(sandboxHost()));
  }

  @Test
  void noInfoLineInProduction() {
    client(ClientConfig.defaults()).close();
    assertThat(harness.root.messages("INFO")).isEmpty();
    CapturedLog root = CapturedLog.create("tradesmart");
    stream(ClientConfig.defaults(), root).close();
    assertThat(root.messages("INFO")).isEmpty();
  }

  @Test
  void theInfoLineIsLoggedOnceFromEnv() {
    Map<String, String> env =
        env(
            Environments.VARIABLE,
            "sandbox",
            "TRADESMART_SANDBOX_CLIENT_ID",
            "SANDID1",
            "TRADESMART_SANDBOX_ACCESS_TOKEN",
            "sandbox-token-1");
    fromEnv(withEnv(env));
    assertThat(harness.root.messages("INFO")).containsExactly(infoLine(sandboxHost()));
  }

  @Test
  void theInfoLineHostHasNoPortAndIsLowerCase() {
    ClientConfig config =
        ClientConfig.builder()
            .apiEnvironment(ApiEnvironment.SANDBOX)
            .baseUrl("https://Proxy.Example:8443/api")
            .build();
    client(config).close();
    assertThat(harness.root.messages("INFO")).containsExactly(infoLine("proxy.example"));
  }

  // ------------------------------------------------------------------ representation

  @Test
  void clientsShowTheirEnvironment() {
    try (TradeSmart client = client(ClientConfig.defaults())) {
      assertThat(client.toString()).isEqualTo("TradeSmart(client_id=X, environment=production)");
    }
    try (TradeSmart client = client(sandbox())) {
      assertThat(client.toString()).isEqualTo("TradeSmart(client_id=X, environment=sandbox)");
    }
    try (AsyncTradeSmart client = asyncClient(sandbox())) {
      assertThat(client.toString()).isEqualTo("AsyncTradeSmart(client_id=X, environment=sandbox)");
    }
  }

  @Test
  void theRawCoreOfAClientHoldsTheResolvedConfig() {
    try (TradeSmart client = client(sandbox())) {
      assertThat(ClientCores.of(client).config().apiEnvironment())
          .isEqualTo(ApiEnvironment.SANDBOX);
    }
  }

  @Test
  void aTokenFileIsWrittenWithItsEnvironmentLast() throws IOException {
    Path file = dir.resolve("t.json");
    saveLogin(file, "SANDID1", ApiEnvironment.SANDBOX);
    String text = Files.readString(file, StandardCharsets.UTF_8);
    assertThat(text).contains("\"environment\"").contains("sandbox");
    assertThat(text.indexOf("\"environment\"")).isGreaterThan(text.indexOf("\"expires_at\""));
    Path production = dir.resolve("p.json");
    saveLogin(production, "PRODID1", ApiEnvironment.PRODUCTION);
    assertThat(Files.readString(production, StandardCharsets.UTF_8)).doesNotContain("environment");
  }
}
